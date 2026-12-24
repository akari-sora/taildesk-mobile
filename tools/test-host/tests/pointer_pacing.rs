//! How often the pointer moves on the host when the network is slow. The numbers are printed: `cargo test -- --nocapture`.

use std::net::{Ipv4Addr, SocketAddr};
use std::sync::mpsc::{self, Receiver};
use std::thread;
use std::time::{Duration, Instant};
use test_host::input::{Input, Received};
use test_host::net::Impairment;
use test_host::session::{FromPeer, Session, ToPeer};
use tr_proto::control::InboundHostMessage;
use tr_proto::video::ParsedAccessUnit;
use tr_proto::wire::MouseButton;
use tr_rtc::engine::{EngineCommand, PreparedRtcSession, RunningRtcHandle, SessionCallbacks};

struct Silent;

impl SessionCallbacks for Silent {
    fn on_video_frame(&mut self, _: &[u8], _: &ParsedAccessUnit<'_>, _: u64) {}
    fn on_host_message(&mut self, _: InboundHostMessage) {}
    fn on_connection_state(&mut self, _: bool) {}
    fn on_error(&mut self, reason: String) {
        eprintln!("client: {reason}");
    }
}

fn connect(how: Impairment) -> (RunningRtcHandle, Session, Receiver<FromPeer>) {
    let ip = Ipv4Addr::LOCALHOST;
    let socket = std::net::UdpSocket::bind((ip, 0)).unwrap();
    socket.set_nonblocking(true).unwrap();
    let address = socket.local_addr().unwrap();
    let prepared =
        PreparedRtcSession::create(mio::net::UdpSocket::from_std(socket), &[address], None, false).unwrap();
    let (events_tx, events) = mpsc::channel();
    let host = Session::answer(&prepared.offer_sdp, SocketAddr::from((ip, 0)), how, events_tx).unwrap();
    let client = prepared.start_with_answer(&host.answer_sdp, Silent).unwrap();
    let deadline = Instant::now() + Duration::from_secs(20);
    loop {
        match events.recv_timeout(deadline.saturating_duration_since(Instant::now())).expect("no connection") {
            FromPeer::InputOpen => break,
            FromPeer::Ended => panic!("the host ended the session"),
            _ => {}
        }
    }
    // The mouse channel opens right after the input channel
    thread::sleep(Duration::from_millis(300));
    (client, host, events)
}

fn received(events: &Receiver<FromPeer>, for_: Duration) -> Vec<Received> {
    let deadline = Instant::now() + for_;
    let mut out = Vec::new();
    while let Ok(event) = events.recv_timeout(deadline.saturating_duration_since(Instant::now())) {
        if let FromPeer::Received(r) = event {
            out.push(r);
        }
    }
    out
}

/// 250 moves a second for two seconds, as a gaming mouse or a 240 Hz screen produces them
fn moves_per_second(round_trip: Duration) -> f64 {
    let (client, _host, events) = connect(Impairment { one_way_delay: round_trip / 2, ..Default::default() });
    let start = Instant::now();
    let steps = 500;
    for i in 0..steps {
        client.send_cmd(EngineCommand::PointerMove { x: i as f32 / steps as f32, y: 0.5 });
        let next = start + Duration::from_millis(4) * (i + 1);
        thread::sleep(next.saturating_duration_since(Instant::now()));
    }
    let took = start.elapsed();
    let moves = received(&events, round_trip + Duration::from_millis(200))
        .iter()
        .filter(|r| matches!(r.input, Input::Move { .. }) && r.channel == "mouse")
        .count();
    let rate = moves as f64 / took.as_secs_f64();
    println!("POINTER round trip {:>3} ms: {rate:.0} moves a second reach the host", round_trip.as_millis());
    client.shutdown();
    rate
}

#[test]
fn the_pointer_does_not_wait_for_the_round_trip() {
    for ms in [2, 40, 120] {
        let rate = moves_per_second(Duration::from_millis(ms));
        assert!(rate >= 100.0, "{rate:.0} moves a second at {ms} ms round trip");
    }
}

#[test]
fn a_click_arrives_where_the_pointer_was_even_when_moves_are_lost() {
    let mut how = Impairment { one_way_delay: Duration::from_millis(20), ..Default::default() };
    let (client, host, events) = connect(how);
    // Only now: a handshake that loses a fifth of its packets takes up to half a minute, and is not the question
    how.loss = 0.2;
    host.send(ToPeer::Network(how));
    for i in 0..50 {
        client.send_cmd(EngineCommand::PointerMove { x: i as f32 / 100.0, y: 0.25 });
        thread::sleep(Duration::from_millis(4));
    }
    client.send_cmd(EngineCommand::MouseButton { down: true, btn: MouseButton::Left, x: 0.5, y: 0.25 });
    client.send_cmd(EngineCommand::MouseButton { down: false, btn: MouseButton::Left, x: 0.5, y: 0.25 });
    // Retransmits are allowed to take their time; order and place are what counts
    let mut buttons = Vec::new();
    let deadline = Instant::now() + Duration::from_secs(15);
    while buttons.len() < 2 {
        let event = events.recv_timeout(deadline.saturating_duration_since(Instant::now()));
        let event = event.expect("the click never arrived");
        if let FromPeer::Received(Received { input: Input::Button { down, x, .. }, .. }) = event {
            buttons.push((down, (x * 100.0).round() as i32));
        }
    }
    assert_eq!(buttons, [(true, 50), (false, 50)]);
    client.shutdown();
}
