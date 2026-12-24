//! Text in both directions over a real connection: what the app's "Paste" sends, and what a host reports when text
//! is copied there, in the form of 2.4.0 (binary) and of the hosts before it (JSON).

use std::net::{Ipv4Addr, SocketAddr};
use std::sync::mpsc::{self, Receiver, Sender};
use std::time::{Duration, Instant};
use test_host::input::Input;
use test_host::net::Impairment;
use test_host::session::{FromPeer, Session, ToPeer};
use tr_proto::control::InboundHostMessage;
use tr_proto::video::ParsedAccessUnit;
use tr_rtc::engine::{EngineCommand, PreparedRtcSession, RunningRtcHandle, SessionCallbacks};

const TEXT: &str = "hello 你好";

struct Messages(Sender<InboundHostMessage>);

impl SessionCallbacks for Messages {
    fn on_video_frame(&mut self, _: &[u8], _: &ParsedAccessUnit<'_>, _: u64) {}
    fn on_host_message(&mut self, message: InboundHostMessage) {
        let _ = self.0.send(message);
    }
    fn on_connection_state(&mut self, _: bool) {}
    fn on_error(&mut self, reason: String) {
        eprintln!("client: {reason}");
    }
}

struct Connection {
    client: RunningRtcHandle,
    host: Session,
    at_host: Receiver<FromPeer>,
    at_client: Receiver<InboundHostMessage>,
}

fn connect() -> Connection {
    let ip = Ipv4Addr::LOCALHOST;
    let socket = std::net::UdpSocket::bind((ip, 0)).unwrap();
    socket.set_nonblocking(true).unwrap();
    let address = socket.local_addr().unwrap();
    let prepared =
        PreparedRtcSession::create(mio::net::UdpSocket::from_std(socket), &[address], None, false).unwrap();
    let (host_events, at_host) = mpsc::channel();
    let host = Session::answer(&prepared.offer_sdp, SocketAddr::from((ip, 0)), Impairment::default(), host_events).unwrap();
    let (messages, at_client) = mpsc::channel();
    let client = prepared.start_with_answer(&host.answer_sdp, Messages(messages)).unwrap();
    loop {
        match at_host.recv_timeout(Duration::from_secs(20)).expect("no connection") {
            FromPeer::InputOpen => return Connection { client, host, at_host, at_client },
            FromPeer::Ended => panic!("the host ended the session"),
            _ => {}
        }
    }
}

#[test]
fn pasted_text_arrives_whole() {
    let c = connect();
    // 40,000 characters: many frames, more than the app sends at once
    let long = "你好 hello\n".repeat(4_445);
    for text in [TEXT, &long] {
        c.client.send_cmd(EngineCommand::TextInput { text: text.to_string() });
        let deadline = Instant::now() + Duration::from_secs(20);
        let mut arrived = String::new();
        while arrived.len() < text.len() {
            match c.at_host.recv_timeout(deadline.saturating_duration_since(Instant::now())).expect("text is missing") {
                FromPeer::Received(r) => {
                    if let Input::Text(part) = r.input {
                        arrived.push_str(&part);
                    }
                }
                FromPeer::Ended => panic!("the session ended"),
                _ => {}
            }
        }
        assert!(arrived == text, "the text changed on the way");
    }
    c.client.shutdown();
}

#[test]
fn text_copied_on_the_host_reaches_the_app() {
    let c = connect();
    let mut frame = vec![0x12, 0];
    frame.extend_from_slice(&(TEXT.len() as u32).to_le_bytes());
    frame.extend_from_slice(TEXT.as_bytes());
    let text = InboundHostMessage::ClipboardText(TEXT.into());
    let changed = InboundHostMessage::ClipboardChanged;
    for (sent, wanted) in [
        (ToPeer::Binary(frame), &text),
        (ToPeer::Text(format!(r#"{{"type":"clipboard-text","text":"{TEXT}"}}"#)), &text),
        (ToPeer::Binary(vec![0x12, 1, 0, 0, 0, 0]), &changed),
        (ToPeer::Text(r#"{"type":"clipboard-text","fetch":true}"#.into()), &changed),
        (ToPeer::Text(r#"{"type":"clipboard-rich"}"#.into()), &changed),
    ] {
        assert!(c.host.send(sent));
        assert_eq!(&c.at_client.recv_timeout(Duration::from_secs(10)).expect("nothing arrived"), wanted);
    }
    c.client.shutdown();
}
