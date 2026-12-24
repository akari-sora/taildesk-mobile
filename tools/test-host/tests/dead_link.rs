//! What the app notices when the network disappears under a running session. A second str0m peer plays the host.

use std::net::{Ipv4Addr, SocketAddr};
use std::sync::mpsc::{self, Receiver, Sender};
use std::thread;
use std::time::{Duration, Instant};
use test_host::input::Input;
use test_host::net::Impairment;
use test_host::session::{FromPeer, Session, ToPeer};
use tr_proto::control::InboundHostMessage;
use tr_proto::video::ParsedAccessUnit;
use tr_proto::wire::MouseButton;
use tr_rtc::engine::{EngineCommand, PreparedRtcSession, RunningRtcHandle, SessionCallbacks, SessionEndReason};

#[derive(Debug, PartialEq)]
enum Seen {
    Connection(bool),
    Picture,
    Ended(SessionEndReason),
}

struct Watcher(Sender<(Instant, Seen)>);

impl Watcher {
    fn tell(&self, seen: Seen) {
        let _ = self.0.send((Instant::now(), seen));
    }
}

impl SessionCallbacks for Watcher {
    fn on_video_frame(&mut self, _: &[u8], _: &ParsedAccessUnit<'_>, _: u64) {
        self.tell(Seen::Picture);
    }
    fn on_host_message(&mut self, _: InboundHostMessage) {}
    fn on_connection_state(&mut self, connected: bool) {
        self.tell(Seen::Connection(connected));
    }
    fn on_error(&mut self, reason: String) {
        eprintln!("client: {reason}");
    }
    fn on_session_ended(&mut self, reason: SessionEndReason) {
        self.tell(Seen::Ended(reason));
    }
}

/// SPS and PPS of a 640x480 baseline picture and the start of an IDR slice: enough for everything before the decoder
const KEYFRAME: &[u8] = &[
    0, 0, 0, 1, 0x67, 0x42, 0xC0, 0x1E, 0xD9, 0x00, 0xA0, 0x3D, 0xA1, 0x00, 0x00, 0x03, 0x00, 0x01, 0x00, 0x00, 0x03,
    0x00, 0x3C, 0x0F, 0x16, 0x2E, 0x48, 0, 0, 0, 1, 0x68, 0xCB, 0x83, 0xCB, 0x20, 0, 0, 0, 1, 0x65, 0x88, 0x84, 0x0A,
];

struct Running {
    client: RunningRtcHandle,
    host: Session,
    from_client: Receiver<FromPeer>,
    seen: Receiver<(Instant, Seen)>,
}

/// Connected, input channel open, first picture received
fn connected() -> Running {
    let ip = Ipv4Addr::LOCALHOST;
    let socket = std::net::UdpSocket::bind((ip, 0)).unwrap();
    socket.set_nonblocking(true).unwrap();
    let address = socket.local_addr().unwrap();
    let prepared =
        PreparedRtcSession::create(mio::net::UdpSocket::from_std(socket), &[address], None, false).unwrap();
    let (events_tx, from_client) = mpsc::channel();
    let host =
        Session::answer(&prepared.offer_sdp, SocketAddr::from((ip, 0)), Impairment::default(), events_tx).unwrap();
    let (tx, seen) = mpsc::channel();
    let client = prepared.start_with_answer(&host.answer_sdp, Watcher(tx)).unwrap();
    let deadline = Instant::now() + Duration::from_secs(20);
    loop {
        match from_client.recv_timeout(deadline.saturating_duration_since(Instant::now())).expect("no connection") {
            FromPeer::InputOpen => break,
            FromPeer::Ended => panic!("the host ended the session"),
            _ => {}
        }
    }
    host.send(ToPeer::Frame { annexb: KEYFRAME.into(), rtp_time: 90_000 });
    let running = Running { client, host, from_client, seen };
    running.expect(Seen::Connection(true), Duration::from_secs(5));
    running.expect(Seen::Picture, Duration::from_secs(5));
    running
}

impl Running {
    /// The next thing seen has to be this; the picture may repeat
    fn expect(&self, wanted: Seen, within: Duration) -> Instant {
        let deadline = Instant::now() + within;
        loop {
            let (at, seen) = self
                .seen
                .recv_timeout(deadline.saturating_duration_since(Instant::now()))
                .unwrap_or_else(|_| panic!("no {wanted:?} within {within:?}"));
            if seen == wanted {
                return at;
            }
            assert_eq!(seen, Seen::Picture, "while waiting for {wanted:?}");
        }
    }

    /// Real hosts send a report every 500 ms; a frame does the same here
    fn stay_busy(&self, for_: Duration) {
        let end = Instant::now() + for_;
        let mut rtp_time = 180_000;
        while Instant::now() < end {
            self.host.send(ToPeer::Frame { annexb: KEYFRAME.into(), rtp_time });
            rtp_time += 45_000;
            thread::sleep(Duration::from_millis(500));
        }
    }

    fn key(&self, down: bool) {
        self.client.send_cmd(EngineCommand::Key { down, repeat: false, code: "KeyA".into() });
    }

    fn keys_at_host(&self, for_: Duration) -> Vec<bool> {
        let deadline = Instant::now() + for_;
        let mut keys = Vec::new();
        while let Ok(event) = self.from_client.recv_timeout(deadline.saturating_duration_since(Instant::now())) {
            if let FromPeer::Received(r) = event
                && let Input::Key { down, .. } = r.input
            {
                keys.push(down);
            }
        }
        keys
    }
}

fn near(at: Instant, since: Instant, wanted: f64) {
    let took = at.duration_since(since).as_secs_f64();
    println!("DEAD LINK expected after {wanted} s, seen after {took:.2} s");
    // The last packet before the silence can be up to half a second old
    assert!((wanted - 0.7..wanted + 0.5).contains(&took), "expected after {wanted} s, seen after {took:.2} s");
}

#[test]
fn a_dead_link_is_unstable_after_two_seconds_and_lost_after_six() {
    let running = connected();
    running.stay_busy(Duration::from_secs(1));
    running.host.send(ToPeer::Silence(true));
    let silence = Instant::now();
    near(running.expect(Seen::Connection(false), Duration::from_secs(4)), silence, 2.0);
    near(running.expect(Seen::Ended(SessionEndReason::ConnectionLost), Duration::from_secs(6)), silence, 6.0);
}

#[test]
fn a_short_gap_recovers_without_replaying_what_was_typed_meanwhile() {
    let running = connected();
    running.key(true);
    running.stay_busy(Duration::from_millis(600));
    assert_eq!(running.keys_at_host(Duration::from_millis(100)), [true]);
    running.host.send(ToPeer::Silence(true));
    running.expect(Seen::Connection(false), Duration::from_secs(4));
    // Typed and clicked into a frozen picture: must never arrive
    for _ in 0..5 {
        running.key(false);
        running.key(true);
    }
    running.client.send_cmd(EngineCommand::MouseButton { down: true, btn: MouseButton::Left, x: 0.5, y: 0.5 });
    thread::sleep(Duration::from_millis(300));
    running.host.send(ToPeer::Silence(false));
    running.host.send(ToPeer::Frame { annexb: KEYFRAME.into(), rtp_time: 900_000 });
    running.expect(Seen::Connection(true), Duration::from_secs(3));
    // Only the key that was down before the gap comes up
    assert_eq!(running.keys_at_host(Duration::from_secs(2)), [false]);
    running.client.shutdown();
}

#[test]
fn coming_back_to_a_dead_session_is_noticed_at_once() {
    let running = connected();
    running.host.send(ToPeer::Silence(true));
    thread::sleep(Duration::from_millis(200));
    let back = Instant::now();
    running.client.send_cmd(EngineCommand::CheckAlive);
    let at = running.expect(Seen::Ended(SessionEndReason::NoAnswer), Duration::from_secs(3));
    let took = at.duration_since(back).as_secs_f64();
    println!("DEAD LINK coming back: noticed after {took:.2} s");
    assert!((1.1..1.6).contains(&took), "{took}");
}

#[test]
fn coming_back_to_a_live_session_keeps_it() {
    let running = connected();
    running.client.send_cmd(EngineCommand::CheckAlive);
    running.stay_busy(Duration::from_secs(3));
    let seen: Vec<Seen> = running.seen.try_iter().map(|(_, s)| s).filter(|s| *s != Seen::Picture).collect();
    assert_eq!(seen, []);
    running.client.shutdown();
}

#[test]
fn a_host_that_udp_cannot_reach_is_reported_as_never_connected() {
    let ip = Ipv4Addr::LOCALHOST;
    let socket = std::net::UdpSocket::bind((ip, 0)).unwrap();
    socket.set_nonblocking(true).unwrap();
    let address = socket.local_addr().unwrap();
    let prepared =
        PreparedRtcSession::create(mio::net::UdpSocket::from_std(socket), &[address], None, false).unwrap();
    let (events_tx, _events) = mpsc::channel();
    let blocked = Impairment { loss: 1.0, ..Default::default() };
    let host = Session::answer(&prepared.offer_sdp, SocketAddr::from((ip, 0)), blocked, events_tx).unwrap();
    let (tx, seen) = mpsc::channel();
    let start = Instant::now();
    let _client = prepared.start_with_answer(&host.answer_sdp, Watcher(tx)).unwrap();
    let ended = loop {
        let (at, seen) = seen.recv_timeout(Duration::from_secs(20)).unwrap();
        if let Seen::Ended(reason) = seen {
            assert_eq!(reason, SessionEndReason::NeverConnected);
            break at;
        }
    };
    let took = ended.duration_since(start).as_secs_f64();
    println!("DEAD LINK blocked UDP: given up after {took:.1} s");
    assert!((11.5..13.0).contains(&took), "{took}");
}
