//! A UDP socket with an artificial delay and loss in both directions.

use std::cmp::Reverse;
use std::collections::BinaryHeap;
use std::io;
use std::net::{SocketAddr, UdpSocket};
use std::time::{Duration, Instant};

#[derive(Debug, Clone, Copy, Default, PartialEq)]
pub struct Impairment {
    /// Added to every packet in each direction, so the round trip grows by twice this
    pub one_way_delay: Duration,
    /// Up to this much more, different for every packet
    pub jitter: Duration,
    /// Share of the packets that disappear, 0.0 to 1.0, in each direction
    pub loss: f64,
}

/// Small and repeatable; a test must not depend on luck
struct XorShift(u64);

impl XorShift {
    fn next_unit(&mut self) -> f64 {
        self.0 ^= self.0 << 13;
        self.0 ^= self.0 >> 7;
        self.0 ^= self.0 << 17;
        (self.0 >> 11) as f64 / (1u64 << 53) as f64
    }
}

#[derive(PartialEq, Eq, PartialOrd, Ord)]
struct Held {
    due: Instant,
    order: u64,
    peer: SocketAddr,
    data: Vec<u8>,
}

pub struct ImpairedSocket {
    /// Every packet disappears, in both directions
    pub silent: bool,
    /// May change on the way
    pub how: Impairment,
    socket: UdpSocket,
    random: XorShift,
    order: u64,
    outgoing: BinaryHeap<Reverse<Held>>,
    incoming: BinaryHeap<Reverse<Held>>,
}

impl ImpairedSocket {
    pub fn bind(address: SocketAddr, how: Impairment) -> io::Result<Self> {
        let socket = UdpSocket::bind(address)?;
        Ok(Self {
            silent: false,
            socket,
            how,
            random: XorShift(0x9E37_79B9_7F4A_7C15),
            order: 0,
            outgoing: BinaryHeap::new(),
            incoming: BinaryHeap::new(),
        })
    }

    pub fn local_addr(&self) -> io::Result<SocketAddr> {
        self.socket.local_addr()
    }

    fn hold(&mut self, now: Instant, peer: SocketAddr, data: &[u8]) -> Option<Held> {
        if self.silent || (self.how.loss > 0.0 && self.random.next_unit() < self.how.loss) {
            return None;
        }
        let extra = self.how.jitter.mul_f64(self.random.next_unit());
        self.order += 1;
        Some(Held { due: now + self.how.one_way_delay + extra, order: self.order, peer, data: data.to_vec() })
    }

    pub fn send_to(&mut self, now: Instant, data: &[u8], peer: SocketAddr) {
        if let Some(held) = self.hold(now, peer, data) {
            self.outgoing.push(Reverse(held));
        }
        self.release(now);
    }

    fn release(&mut self, now: Instant) {
        while self.outgoing.peek().is_some_and(|Reverse(h)| h.due <= now) {
            if let Some(Reverse(held)) = self.outgoing.pop() {
                let _ = self.socket.send_to(&held.data, held.peer);
            }
        }
    }

    /// Waits until a packet is due, at most until `deadline`. A waiting outgoing packet is sent on the way.
    pub fn receive(&mut self, deadline: Instant) -> io::Result<Option<(Vec<u8>, SocketAddr)>> {
        let mut buffer = [0u8; 2048];
        loop {
            let now = Instant::now();
            self.release(now);
            if self.incoming.peek().is_some_and(|Reverse(h)| h.due <= now) {
                return Ok(self.incoming.pop().map(|Reverse(h)| (h.data, h.peer)));
            }
            if now >= deadline {
                return Ok(None);
            }
            let next = [self.outgoing.peek(), self.incoming.peek()]
                .into_iter()
                .flatten()
                .map(|Reverse(h)| h.due)
                .fold(deadline, Instant::min);
            // A zero timeout means "for ever" to the socket
            let wait = next.saturating_duration_since(now).max(Duration::from_micros(100));
            self.socket.set_read_timeout(Some(wait))?;
            match self.socket.recv_from(&mut buffer) {
                Ok((n, peer)) => {
                    if let Some(held) = self.hold(Instant::now(), peer, &buffer[..n]) {
                        self.incoming.push(Reverse(held));
                    }
                }
                Err(e) if matches!(e.kind(), io::ErrorKind::WouldBlock | io::ErrorKind::TimedOut) => {}
                // An earlier packet reached a closed port; that is the peer's affair
                Err(e) if e.kind() == io::ErrorKind::ConnectionReset => {}
                Err(e) => return Err(e),
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::net::Ipv4Addr;

    fn pair(how: Impairment) -> (ImpairedSocket, UdpSocket) {
        let any = SocketAddr::from((Ipv4Addr::LOCALHOST, 0));
        (ImpairedSocket::bind(any, how).unwrap(), UdpSocket::bind(any).unwrap())
    }

    #[test]
    fn a_packet_arrives_after_the_delay_and_not_before() {
        let delay = Duration::from_millis(30);
        let (mut slow, plain) = pair(Impairment { one_way_delay: delay, ..Default::default() });
        let start = Instant::now();
        plain.send_to(b"in", slow.local_addr().unwrap()).unwrap();
        assert!(slow.receive(start + Duration::from_millis(20)).unwrap().is_none());
        let (data, _) = slow.receive(start + Duration::from_secs(2)).unwrap().unwrap();
        assert_eq!(data, b"in");
        assert!(start.elapsed() >= delay);
    }

    #[test]
    fn full_loss_loses_everything_and_no_loss_nothing() {
        for (loss, expected) in [(1.0, 0), (0.0, 20)] {
            let (mut socket, plain) = pair(Impairment { loss, ..Default::default() });
            plain.set_read_timeout(Some(Duration::from_millis(50))).unwrap();
            for _ in 0..20 {
                socket.send_to(Instant::now(), b"x", plain.local_addr().unwrap());
            }
            let mut buffer = [0u8; 8];
            let got = (0..20).take_while(|_| plain.recv(&mut buffer).is_ok()).count();
            assert_eq!(got, expected);
        }
    }
}
