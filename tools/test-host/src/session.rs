//! The host's end of one WebRTC session: sends video, receives input. One thread per session.

use crate::input::{Input, Received, parse_binary};
use crate::net::{ImpairedSocket, Impairment};
use std::net::{Ipv4Addr, SocketAddr};
use std::sync::Arc;
use std::sync::mpsc::{self, Receiver, Sender, TryRecvError};
use std::thread::{self, JoinHandle};
use std::time::{Duration, Instant};
use str0m::change::SdpOffer;
use str0m::channel::ChannelId;
use str0m::format::Codec;
use str0m::media::{Frequency, MediaKind, MediaTime, Mid};
use str0m::net::{Protocol, Receive};
use str0m::{Candidate, Event, IceConnectionState, Input as RtcInput, Output, Rtc, RtcError};

/// How long the thread may sleep while a frame or a message could be waiting for it
const TICK: Duration = Duration::from_millis(1);

pub enum ToPeer {
    /// One coded picture as Annex B. `rtp_time` counts at 90 kHz.
    Frame { annexb: Arc<[u8]>, rtp_time: u64 },
    /// One Opus packet, for a client that asked for sound. `rtp_time` counts at 48 kHz.
    Sound { opus: Arc<[u8]>, rtp_time: u64 },
    Binary(Vec<u8>),
    Text(String),
    /// A new offer on the same connection, as when the client turns the sound on later. The answer goes to `reply`
    Offer { sdp: String, reply: Sender<Result<String, String>> },
    /// True: the network is gone, nothing goes out or comes in any more. False: it is back
    Silence(bool),
    /// From now on the network is like this
    Network(Impairment),
    /// Ends the session as a host does that shuts down
    Stop,
}

#[derive(Debug, Clone, PartialEq)]
pub enum FromPeer {
    Connected,
    InputOpen,
    KeyframeWanted,
    Received(Received),
    /// The last message of a session
    Ended,
}

pub struct Session {
    pub answer_sdp: String,
    to_peer: Sender<ToPeer>,
    thread: Option<JoinHandle<()>>,
}

impl Session {
    /// Answers an offer and starts the thread. `bind` is the address the peer can reach. It need not be one of this
    /// computer: an Android emulator reaches it at 10.0.2.2 and hands the packets to the loopback interface.
    pub fn answer(offer_sdp: &str, bind: SocketAddr, how: Impairment, events: Sender<FromPeer>) -> Result<Self, String> {
        let socket = match ImpairedSocket::bind(bind, how) {
            Err(e) if e.kind() == std::io::ErrorKind::AddrNotAvailable => {
                ImpairedSocket::bind(SocketAddr::from((Ipv4Addr::UNSPECIFIED, bind.port())), how)
            }
            bound => bound,
        }
        .map_err(|e| format!("bind {bind}: {e}"))?;
        let port = socket.local_addr().map_err(|e| e.to_string())?.port();
        let local = SocketAddr::new(bind.ip(), port);
        let mut config = Rtc::builder()
            .set_crypto_provider(Arc::new(str0m::crypto::from_feature_flags()))
            .clear_codecs();
        config.codec_config().add_h264(96.into(), Some(97.into()), true, 0x42e01f);
        // Only answered when the offer has a sound track
        config.codec_config().enable_opus(true, false);
        let mut rtc = config.build(Instant::now());
        let candidate = Candidate::host(local, "udp").map_err(|e| e.to_string())?;
        rtc.add_local_candidate(candidate).ok_or("str0m refused the local address")?;
        let offer = SdpOffer::from_sdp_string(offer_sdp).map_err(|e| format!("offer: {e}"))?;
        let answer = rtc.sdp_api().accept_offer(offer).map_err(|e| format!("offer: {e}"))?;

        let (to_peer, commands) = mpsc::channel();
        let mut worker = Worker { rtc, socket, local, events, video: None, sound: None, input: None, mouse: None };
        let thread = thread::Builder::new()
            .name("test-host-session".into())
            .spawn(move || {
                let result = worker.run(&commands);
                if let Err(e) = result {
                    eprintln!("session ended with an error: {e}");
                }
                let _ = worker.events.send(FromPeer::Ended);
            })
            .map_err(|e| e.to_string())?;
        Ok(Self { answer_sdp: answer.to_sdp_string(), to_peer, thread: Some(thread) })
    }

    /// Answers a new offer without ending the session
    pub fn renegotiate(&self, offer_sdp: &str) -> Result<String, String> {
        let (reply, answer) = mpsc::channel();
        self.send(ToPeer::Offer { sdp: offer_sdp.to_string(), reply });
        answer.recv_timeout(Duration::from_secs(5)).map_err(|e| e.to_string())?
    }

    /// False when the session is over
    pub fn send(&self, message: ToPeer) -> bool {
        self.to_peer.send(message).is_ok()
    }
}

impl Drop for Session {
    fn drop(&mut self) {
        let _ = self.to_peer.send(ToPeer::Stop);
        if let Some(thread) = self.thread.take() {
            let _ = thread.join();
        }
    }
}

struct Worker {
    rtc: Rtc,
    socket: ImpairedSocket,
    local: SocketAddr,
    events: Sender<FromPeer>,
    video: Option<Mid>,
    sound: Option<Mid>,
    input: Option<ChannelId>,
    mouse: Option<ChannelId>,
}

impl Worker {
    fn run(&mut self, commands: &Receiver<ToPeer>) -> Result<(), RtcError> {
        while self.rtc.is_alive() {
            let mut deadline = self.drain()?;
            loop {
                match commands.try_recv() {
                    Ok(ToPeer::Stop) | Err(TryRecvError::Disconnected) => {
                        self.rtc.disconnect();
                        self.drain()?;
                        return Ok(());
                    }
                    Ok(message) => self.transmit(message)?,
                    Err(TryRecvError::Empty) => break,
                }
                deadline = self.drain()?;
            }
            let packet = match self.socket.receive(deadline.min(Instant::now() + TICK)) {
                Ok(packet) => packet,
                Err(e) => {
                    eprintln!("socket: {e}");
                    return Ok(());
                }
            };
            match packet {
                Some((data, peer)) => {
                    if let Ok(received) = Receive::new(Protocol::Udp, peer, self.local, &data) {
                        self.rtc.handle_input(RtcInput::Receive(Instant::now(), received))?;
                    }
                }
                None => self.rtc.handle_input(RtcInput::Timeout(Instant::now()))?,
            }
        }
        Ok(())
    }

    fn transmit(&mut self, message: ToPeer) -> Result<(), RtcError> {
        match message {
            ToPeer::Frame { annexb, rtp_time } => {
                let Some(writer) = self.video.and_then(|mid| self.rtc.writer(mid)) else { return Ok(()) };
                let pt = writer.payload_params().find(|p| p.spec().codec == Codec::H264).map(|p| p.pt());
                if let Some(pt) = pt {
                    writer.write(pt, Instant::now(), MediaTime::from_90khz(rtp_time), annexb)?;
                }
            }
            ToPeer::Sound { opus, rtp_time } => {
                let Some(writer) = self.sound.and_then(|mid| self.rtc.writer(mid)) else { return Ok(()) };
                let pt = writer.payload_params().find(|p| p.spec().codec == Codec::Opus).map(|p| p.pt());
                if let Some(pt) = pt {
                    writer.write(pt, Instant::now(), MediaTime::new(rtp_time, Frequency::FORTY_EIGHT_KHZ), opus)?;
                }
            }
            ToPeer::Binary(bytes) => self.write_input(true, &bytes)?,
            ToPeer::Text(text) => self.write_input(false, text.as_bytes())?,
            ToPeer::Offer { sdp, reply } => {
                let answer = SdpOffer::from_sdp_string(&sdp)
                    .map_err(|e| e.to_string())
                    .and_then(|offer| self.rtc.sdp_api().accept_offer(offer).map_err(|e| e.to_string()));
                let _ = reply.send(answer.map(|a| a.to_sdp_string()));
            }
            ToPeer::Silence(on) => self.socket.silent = on,
            ToPeer::Network(how) => self.socket.how = how,
            ToPeer::Stop => {}
        }
        Ok(())
    }

    fn write_input(&mut self, binary: bool, bytes: &[u8]) -> Result<(), RtcError> {
        if let Some(mut channel) = self.input.and_then(|id| self.rtc.channel(id)) {
            channel.write(binary, bytes)?;
        }
        Ok(())
    }

    fn drain(&mut self) -> Result<Instant, RtcError> {
        loop {
            match self.rtc.poll_output()? {
                Output::Timeout(at) => return Ok(at),
                Output::Transmit(packet) => self.socket.send_to(Instant::now(), &packet.contents, packet.destination),
                Output::Event(event) => self.on_event(event),
            }
        }
    }

    fn on_event(&mut self, event: Event) {
        match event {
            Event::Connected => self.tell(FromPeer::Connected),
            Event::IceConnectionStateChange(IceConnectionState::Disconnected) => self.rtc.disconnect(),
            Event::MediaAdded(media) => match media.kind {
                MediaKind::Video => self.video = Some(media.mid),
                MediaKind::Audio => self.sound = Some(media.mid),
            },
            Event::ChannelOpen(id, label) => {
                if label == "mouse" {
                    self.mouse = Some(id);
                } else if label == "input" {
                    self.input = Some(id);
                    self.tell(FromPeer::InputOpen);
                }
            }
            Event::KeyframeRequest(_) => self.tell(FromPeer::KeyframeWanted),
            Event::ChannelData(data) => {
                let input = if data.binary {
                    parse_binary(&data.data)
                } else {
                    Input::Plain(String::from_utf8_lossy(&data.data).into_owned())
                };
                if input == Input::Plain("request-keyframe".into()) {
                    self.tell(FromPeer::KeyframeWanted);
                }
                let channel = if Some(data.id) == self.mouse { "mouse" } else { "input" };
                self.tell(FromPeer::Received(Received { at: Instant::now(), channel, input }));
            }
            _ => {}
        }
    }

    fn tell(&self, event: FromPeer) {
        let _ = self.events.send(event);
    }
}
