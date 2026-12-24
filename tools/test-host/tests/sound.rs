//! The host's sound: nothing of it without the switch, and with it every packet at once and in order.

use std::net::{Ipv4Addr, SocketAddr};
use std::sync::Arc;
use std::sync::mpsc::{self, Receiver, Sender};
use std::thread;
use std::time::{Duration, Instant};
use test_host::net::Impairment;
use test_host::session::{FromPeer, Session, ToPeer};
use tr_proto::control::InboundHostMessage;
use tr_proto::video::ParsedAccessUnit;
use tr_rtc::engine::{PreparedRtcSession, RunningRtcHandle, SessionCallbacks};

struct Ear(Sender<(Instant, Vec<u8>)>);

impl SessionCallbacks for Ear {
    fn on_video_frame(&mut self, _: &[u8], _: &ParsedAccessUnit<'_>, _: u64) {}
    fn on_host_message(&mut self, _: InboundHostMessage) {}
    fn on_connection_state(&mut self, _: bool) {}
    fn on_error(&mut self, reason: String) {
        eprintln!("client: {reason}");
    }
    fn on_sound(&mut self, opus: &[u8]) {
        let _ = self.0.send((Instant::now(), opus.to_vec()));
    }
}

const PACKET: Duration = Duration::from_millis(20);

fn prepare(sound: bool) -> PreparedRtcSession {
    let socket = std::net::UdpSocket::bind((Ipv4Addr::LOCALHOST, 0)).unwrap();
    socket.set_nonblocking(true).unwrap();
    let address = socket.local_addr().unwrap();
    PreparedRtcSession::create(mio::net::UdpSocket::from_std(socket), &[address], Some(153), sound).unwrap()
}

fn connected(sound: bool, how: Impairment) -> (RunningRtcHandle, Session, Receiver<(Instant, Vec<u8>)>) {
    let prepared = prepare(sound);
    let (events_tx, events) = mpsc::channel();
    let host =
        Session::answer(&prepared.offer_sdp, SocketAddr::from((Ipv4Addr::LOCALHOST, 0)), how, events_tx).unwrap();
    let (tx, heard) = mpsc::channel();
    let client = prepared.start_with_answer(&host.answer_sdp, Ear(tx)).unwrap();
    while events.recv_timeout(Duration::from_secs(20)).expect("no connection") != FromPeer::InputOpen {}
    (client, host, heard)
}

/// Sends `count` packets as a host does, one every 20 ms, and returns when each one went out
fn play(host: &Session, count: u16) -> Vec<Instant> {
    let start = Instant::now();
    (0..count)
        .map(|n| {
            thread::sleep((start + PACKET * u32::from(n)).saturating_duration_since(Instant::now()));
            // 0xFC: 20 ms, stereo, one frame. The number behind it says which packet it is
            let opus: Arc<[u8]> = [&[0xFC][..], &n.to_be_bytes(), &[0x55; 300]].concat().into();
            let at = Instant::now();
            host.send(ToPeer::Sound { opus, rtp_time: u64::from(n) * 960 });
            at
        })
        .collect()
}

fn number(opus: &[u8]) -> usize {
    assert_eq!((opus[0], opus.len()), (0xFC, 303));
    usize::from(u16::from_be_bytes([opus[1], opus[2]]))
}

/// What the offer says, without the parts that are drawn anew for every session
fn shape(sdp: &str) -> Vec<String> {
    const DRAWN: [&str; 8] =
        ["o=", "a=candidate:", "a=ice-ufrag:", "a=ice-pwd:", "a=fingerprint:", "a=mid:", "a=group:", "a=msid"];
    let line = |l: &str| match DRAWN.iter().find(|d| l.starts_with(**d)) {
        Some(d) => (*d).to_string(),
        None if l.starts_with("a=ssrc") => "a=ssrc".to_string(),
        None => l.to_string(),
    };
    sdp.lines().map(line).collect()
}

#[test]
fn without_the_switch_the_offer_is_the_one_it_always_was() {
    let offer = shape(&prepare(false).offer_sdp);
    assert_eq!(offer, include_str!("offer_without_sound.txt").lines().collect::<Vec<_>>());
}

#[test]
fn with_the_switch_the_offer_asks_for_stereo_and_leaves_the_rest_alone() {
    let (without, with) = (shape(&prepare(false).offer_sdp), shape(&prepare(true).offer_sdp));
    let audio: Vec<&String> = with.iter().skip_while(|l| !l.starts_with("m=audio")).collect();
    assert!(!audio.is_empty(), "no sound track: {with:#?}");
    assert!(with.iter().any(|l| l.starts_with("a=rtpmap:") && l.ends_with("opus/48000/2")), "{with:#?}");
    assert!(with.iter().any(|l| l.starts_with("a=fmtp:") && l.contains("stereo=1")), "{with:#?}");
    for line in &without {
        assert!(with.contains(line), "missing with sound: {line}");
    }
}

#[test]
fn sound_arrives_complete_in_order_and_at_once() {
    let (_client, host, heard) = connected(true, Impairment::default());
    let sent = play(&host, 100);
    let mut waits = Vec::new();
    for (expected, sent) in sent.iter().enumerate() {
        let (at, opus) = heard.recv_timeout(Duration::from_secs(1)).expect("a packet is missing");
        assert_eq!(number(&opus), expected);
        waits.push(at.saturating_duration_since(*sent));
    }
    waits.sort();
    println!("SOUND in the engine: median {:?}, longest {:?}", waits[50], waits[99]);
    assert!(waits[50] < Duration::from_millis(5), "{:?}", waits[50]);
}

/// Nobody sends a lost packet again. Waiting for it longer than one or two packets would turn 20 ms of silence into 300.
#[test]
fn a_lost_packet_holds_up_the_next_ones_for_two_packets_at_most() {
    let (_client, host, heard) = connected(true, Impairment { loss: 0.05, ..Impairment::default() });
    let sent = play(&host, 300);
    let mut waits = Vec::new();
    let mut last = None;
    while let Ok((at, opus)) = heard.recv_timeout(Duration::from_millis(300)) {
        let n = number(&opus);
        assert!(last < Some(n), "{n} after {last:?}");
        last = Some(n);
        waits.push(at.saturating_duration_since(sent[n]));
    }
    let longest = waits.iter().max().unwrap();
    println!("SOUND with 5 % loss: {} of 300 arrived, longest wait {longest:?}", waits.len());
    assert!(waits.len() < 300 && waits.len() > 250, "{}", waits.len());
    assert!(*longest < Duration::from_millis(75), "{longest:?}");
}
