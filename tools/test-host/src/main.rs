//! A stand-in for a TailRemote host. It answers the part of the HTTP API that TailDesk uses, streams a synthetic
//! picture and writes every input message to a log. Nothing of the computer it runs on is shown or controlled.
//!
//!   cargo run --release -p test-host --features picture -- --ip 100.64.0.7 --token test --log input.jsonl
//!
//! For tests from the outside:
//!   GET  /test/log?from=N      the log from entry N on, one JSON object per line
//!   GET  /test/state           sessions, frames sent, keyframes asked for
//!   POST /test/send            {"text": "..."} or {"binary": [0x11, 4, ...]}: a message on the `input` channel
//!   POST /test/network         {"delayMs", "jitterMs", "loss"}: for the sessions that start afterwards; with
//!                              "running": true for the running one as well. A loss of 1 is a link that died silently
//!   POST /test/refuse          {"status": 503, "error": "..."}: the answer to the next offer;
//!                              {"changes": true}: answer /display, /stream and /audio with 500 from now on
//!   POST /test/copy            {"files": [{"name": "a.pdf", "size": 1000}]}: as if these files were copied on the
//!                              computer. The content is made up. {"files": [], "bytesPerSecond": N}: how fast files move
//!   POST /test/drop            ends the session without a word, as when a host disappears

mod http;
mod picture;

use http::Request;
use openh264::OpenH264API;
use openh264::encoder::{BitRate, Encoder, EncoderConfig, FrameRate, IntraFramePeriod, RateControlMode, UsageType};
use picture::{Painter, Scene};
use serde_json::{Value, json};
use std::collections::VecDeque;
use std::fs::File;
use std::io::Write;
use std::net::{IpAddr, SocketAddr, TcpListener, TcpStream};
use std::sync::mpsc::{self, Receiver};
use std::sync::{Arc, Mutex, MutexGuard};
use std::thread;
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};
use test_host::input::{Input, Received};
use test_host::net::Impairment;
use test_host::session::{FromPeer, Session, ToPeer};
use test_host::tone;

const USAGE: &str = "test-host [--ip ADDRESS] [--port 8443] [--token TOKEN] [--platform macos|windows|linux] [--name NAME]
          [--size 1920x1080] [--hz 60] [--fps 60] [--mbps 12] [--still] [--log FILE] [--delay-ms N] [--jitter-ms N] [--loss 0.01]
          [--version 2.4.0] [--view-only]
  --ip      the address the client reaches this computer at (default: the one the request came in on)
  --size    the first display's pixels; a second (1280x800) and a third, upright one (1200x1920) are always there
  --hz      the refresh rate the first display reports
  --still   leave the clock out: the picture then changes only when input arrives, like a desktop at rest
  --view-only  report a Mac without the Accessibility permission
A client that asks for sound gets a tone, half a second on and half a second off.";

#[derive(Clone)]
struct Display {
    id: &'static str,
    name: &'static str,
    size: (usize, usize),
    hz: u32,
}

/// Scaled down in proportion to fit the size the client asked for, as the real hosts do
fn fitted(size: (usize, usize), most: (usize, usize)) -> (usize, usize) {
    let scale = (most.0 as f64 / size.0 as f64).min(most.1 as f64 / size.1 as f64).min(1.0);
    let even = |v: usize| ((v as f64 * scale).round() as usize).max(2) & !1;
    (even(size.0), even(size.1))
}

struct Options {
    ip: Option<IpAddr>,
    port: u16,
    token: String,
    platform: String,
    name: String,
    displays: Vec<Display>,
    mbps: u32,
    still: bool,
    version: String,
    view_only: bool,
}

/// What the picture shows and what the test asks for; shared by the HTTP threads and the video thread
struct State {
    start: Instant,
    network: Impairment,
    session: Option<(String, Session)>,
    sessions: u32,
    display: usize,
    /// What the client asked for in its offer; it holds for the whole session
    most: (usize, usize),
    refuse_changes: bool,
    fps: u32,
    connected: bool,
    keyframe_wanted: bool,
    keyframe_requests: u32,
    frames: u64,
    changed: bool,
    pointer: (f32, f32),
    button_down: bool,
    lines: VecDeque<String>,
    log: Vec<Value>,
    file: Option<File>,
    clipboard: String,
    requests: Vec<Value>,
    /// Who holds the session: another client ID takes it over
    client: Value,
    refusal: Option<(u16, Value)>,
    /// Files copied here, by their token: name and size
    offered: Vec<(String, String, u64)>,
    /// What arrived: name, destination, size, checksum
    uploads: Vec<Value>,
    clipboard_files: Value,
    file_pace: Option<u64>,
}

type Shared = Arc<Mutex<State>>;

fn lock(state: &Shared) -> MutexGuard<'_, State> {
    state.lock().unwrap_or_else(|e| e.into_inner())
}

impl State {
    fn record(&mut self, received: &Received) {
        match &received.input {
            Input::Move { x, y, .. } => self.pointer = (*x, *y),
            Input::Button { down, x, y, .. } => {
                self.pointer = (*x, *y);
                self.button_down = *down;
            }
            _ => {}
        }
        // Asking for a keyframe changes nothing on a real screen, so it is only in the log
        if received.input != Input::Plain("request-keyframe".into()) {
            self.changed = true;
            if self.lines.len() == 40 {
                self.lines.pop_front();
            }
            self.lines.push_back(received.summary());
        }
        let line = received.to_json(self.start);
        if let Some(file) = &mut self.file {
            let _ = writeln!(file, "{line}");
        }
        self.log.push(line);
    }
}

fn main() {
    let (options, state) = match parse_arguments() {
        Ok(ok) => ok,
        Err(message) => {
            eprintln!("{message}\n{USAGE}");
            std::process::exit(2);
        }
    };
    let options = Arc::new(options);
    let state: Shared = Arc::new(Mutex::new(state));
    let listener = TcpListener::bind(("0.0.0.0", options.port)).unwrap_or_else(|e| {
        eprintln!("port {}: {e}", options.port);
        std::process::exit(1);
    });
    println!("test host on port {}, {} {:?}", options.port, options.platform, options.displays[0].size);
    {
        let (options, state) = (options.clone(), state.clone());
        thread::spawn(move || stream_video(&options, &state));
    }
    for stream in listener.incoming().flatten() {
        let (options, state) = (options.clone(), state.clone());
        thread::spawn(move || {
            let _ = stream.set_read_timeout(Some(Duration::from_secs(10)));
            let pace = lock(&state).file_pace;
            let Ok(request) = http::read(&stream, pace) else { return };
            let (status, headers, body) = respond(&options, &state, &request, &stream);
            println!("{} {} {status}", request.method, request.path);
            let pace = pace.filter(|_| request.path == "/api/files/download");
            let _ = http::write(&stream, status, &headers, &body, pace);
        });
    }
}

fn parse_arguments() -> Result<(Options, State), String> {
    let mut o = Options {
        ip: None,
        port: 8443,
        token: String::new(),
        platform: "macos".into(),
        name: "Test host".into(),
        displays: vec![
            Display { id: "1", name: "Synthetic display", size: (1920, 1080), hz: 60 },
            Display { id: "2", name: "Second display", size: (1280, 800), hz: 60 },
            Display { id: "3", name: "Upright display", size: (1200, 1920), hz: 60 },
        ],
        mbps: 12,
        still: false,
        version: "2.4.0".into(),
        view_only: false,
    };
    let mut s = State {
        start: Instant::now(),
        network: Impairment::default(),
        session: None,
        sessions: 0,
        display: 0,
        most: (usize::MAX, usize::MAX),
        refuse_changes: false,
        fps: 60,
        connected: false,
        keyframe_wanted: true,
        keyframe_requests: 0,
        frames: 0,
        changed: true,
        pointer: (0.5, 0.5),
        button_down: false,
        lines: VecDeque::new(),
        log: Vec::new(),
        file: None,
        clipboard: String::new(),
        requests: Vec::new(),
        client: Value::Null,
        refusal: None,
        offered: Vec::new(),
        uploads: Vec::new(),
        clipboard_files: Value::Null,
        file_pace: None,
    };
    let mut args = std::env::args().skip(1);
    while let Some(name) = args.next() {
        if name == "--still" {
            o.still = true;
            continue;
        }
        if name == "--view-only" {
            o.view_only = true;
            continue;
        }
        let value = args.next().ok_or(format!("{name} needs a value"))?;
        let number = || value.parse::<f64>().map_err(|_| format!("{name} needs a number"));
        match name.as_str() {
            "--ip" => o.ip = Some(value.parse().map_err(|_| "--ip needs an address".to_string())?),
            "--port" => o.port = number()? as u16,
            "--token" => o.token = value,
            "--platform" => o.platform = value,
            "--name" => o.name = value,
            "--version" => o.version = value,
            "--size" => {
                let (w, h) = value.split_once('x').ok_or("--size needs WxH")?;
                let (w, h): (usize, usize) = w.parse().ok().zip(h.parse().ok()).ok_or("--size needs WxH")?;
                o.displays[0].size = (w & !1, h & !1);
            }
            "--hz" => o.displays[0].hz = number()? as u32,
            "--fps" => s.fps = number()? as u32,
            "--mbps" => o.mbps = number()? as u32,
            "--log" => s.file = Some(File::create(&value).map_err(|e| format!("{value}: {e}"))?),
            "--delay-ms" => s.network.one_way_delay = Duration::from_secs_f64(number()? / 1e3),
            "--jitter-ms" => s.network.jitter = Duration::from_secs_f64(number()? / 1e3),
            "--loss" => s.network.loss = number()?,
            _ => return Err(format!("unknown argument {name}")),
        }
    }
    Ok((o, s))
}

type Response = (u16, Vec<(&'static str, String)>, Vec<u8>);

fn respond(o: &Options, state: &Shared, r: &Request, stream: &TcpStream) -> Response {
    let json = |v: Value| (200, vec![("Content-Type", "application/json".to_string())], v.to_string().into_bytes());
    let status = |code: u16| (code, vec![], vec![]);
    let body: Value = serde_json::from_slice(&r.body).unwrap_or(Value::Null);
    let route = (r.method.as_str(), r.path.as_str());

    match route {
        ("GET", "/api/auth-info") => {
            return json(json!({"methods": ["code", "credential"]}));
        }
        ("POST", "/api/auth") => {
            let presented = if body["method"] == "code" { &body["code"] } else { &body["token"] };
            return if o.token.is_empty() || *presented == o.token.as_str() {
                (200, vec![("Set-Cookie", format!("tailremote_token={}; HttpOnly; Path=/", o.token))], vec![])
            } else {
                status(401)
            };
        }
        ("GET", "/test/log") => {
            let from = r.query.strip_prefix("from=").and_then(|n| n.parse().ok()).unwrap_or(0);
            let s = lock(state);
            let lines: Vec<String> = s.log.iter().skip(from).map(Value::to_string).collect();
            return (200, vec![], (lines.join("\n") + "\n").into_bytes());
        }
        ("GET", "/test/state") => {
            let s = lock(state);
            return json(json!({
                "ms": s.start.elapsed().as_secs_f64() * 1e3, "sessions": s.sessions, "connected": s.connected,
                "frames": s.frames, "keyframeRequests": s.keyframe_requests, "log": s.log.len(),
                "display": o.displays[s.display].id, "size": fitted(o.displays[s.display].size, s.most), "fps": s.fps, "clipboard": s.clipboard, "requests": s.requests,
                "uploads": s.uploads, "clipboardFiles": s.clipboard_files,
            }));
        }
        ("POST", "/test/send") => {
            let message = match (&body["text"], &body["binary"]) {
                (Value::String(text), _) => ToPeer::Text(text.clone()),
                (_, Value::Array(bytes)) => ToPeer::Binary(bytes.iter().map(|b| b.as_u64().unwrap_or(0) as u8).collect()),
                _ => return status(400),
            };
            let sent = lock(state).session.as_ref().is_some_and(|(_, session)| session.send(message));
            return status(if sent { 200 } else { 409 });
        }
        ("POST", "/test/copy") => {
            let mut s = lock(state);
            if let Some(pace) = body["bytesPerSecond"].as_u64() {
                s.file_pace = (pace > 0).then_some(pace);
            }
            let files: Vec<(String, u64)> = body["files"]
                .as_array()
                .into_iter()
                .flatten()
                .map(|f| (f["name"].as_str().unwrap_or("file").to_string(), f["size"].as_u64().unwrap_or(1000)))
                .collect();
            if files.is_empty() {
                return status(200);
            }
            let first = s.offered.len();
            for (i, (name, size)) in files.into_iter().enumerate() {
                s.offered.push((format!("token-{}", first + i), name, size));
            }
            let message = announce(&s.offered[first..], &o.version);
            let sent = s.session.as_ref().is_some_and(|(_, session)| session.send(message));
            return status(if sent { 200 } else { 409 });
        }
        ("POST", "/test/network") => {
            let ms = |v: &Value| Duration::from_secs_f64(v.as_f64().unwrap_or(0.0) / 1e3);
            let how = Impairment {
                one_way_delay: ms(&body["delayMs"]),
                jitter: ms(&body["jitterMs"]),
                loss: body["loss"].as_f64().unwrap_or(0.0),
            };
            let mut s = lock(state);
            s.network = how;
            if let Some((_, session)) = &s.session
                && body["running"] == true
            {
                session.send(ToPeer::Network(how));
            }
            return status(200);
        }
        ("POST", "/test/refuse") => {
            let mut s = lock(state);
            if let Some(changes) = body["changes"].as_bool() {
                s.refuse_changes = changes;
            } else {
                let code = body["status"].as_u64().unwrap_or(503) as u16;
                s.refusal = Some((code, json!({"error": body["error"]})));
            }
            return status(200);
        }
        ("POST", "/test/drop") => {
            let session = lock(state).session.take();
            drop(session);
            return status(200);
        }
        _ => {}
    }

    let cookie = format!("tailremote_token={}", o.token);
    if !o.token.is_empty() && !r.headers.get("cookie").is_some_and(|c| c.contains(&cookie)) {
        return status(401);
    }

    match route {
        ("GET", "/api/device") => json(json!({
            "service": "tailremote", "name": o.name, "deviceType": o.platform, "viewing": lock(state).connected, "lan": [],
        })),
        ("GET", "/api/status") => {
            let sessions: Vec<Value> = lock(state).session.iter().map(|(id, _)| json!({"id": id})).collect();
            json(json!({
                "name": o.name, "platform": o.platform, "codecs": ["H264"], "screenRecording": true,
                "accessibility": !o.view_only, "url": "", "update": {"current": o.version},
                "connections": sessions.len(), "sessions": sessions,
                "displays": o.displays.iter().enumerate().map(|(i, d)| json!({
                    "id": d.id, "name": d.name, "width": d.size.0, "height": d.size.1,
                    "pixelWidth": d.size.0, "pixelHeight": d.size.1, "refreshRate": d.hz, "primary": i == 0, "isVirtual": false,
                })).collect::<Vec<_>>(),
            }))
        }
        ("POST", "/api/offer") => {
            let Some(sdp) = body["sdp"].as_str() else { return status(400) };
            let Some(ip) = o.ip.or_else(|| stream.local_addr().ok().map(|a| a.ip())) else { return status(500) };
            if let Some((code, words)) = lock(state).refusal.take() {
                return (code, vec![("Content-Type", "application/json".to_string())], words.to_string().into_bytes());
            }
            // One session at a time. The same client replaces its own; another one takes over and, from 2.3.0 on,
            // the host says so before it hangs up
            let (old, other) = {
                let mut s = lock(state);
                let other = s.client != body["clientId"];
                s.client = body["clientId"].clone();
                (s.session.take(), other)
            };
            if let Some((_, session)) = &old
                && other
                && says_who_took_over(&o.version)
            {
                session.send(ToPeer::Text("session-replaced".into()));
                thread::sleep(Duration::from_millis(100));
            }
            drop(old);
            let network = lock(state).network;
            let (events_tx, events) = mpsc::channel();
            match Session::answer(sdp, SocketAddr::new(ip, 0), network, events_tx) {
                Ok(session) => {
                    let answer = session.answer_sdp.clone();
                    let mut s = lock(state);
                    s.sessions += 1;
                    let id = format!("session-{}", s.sessions);
                    if let Some(i) = o.displays.iter().position(|d| body["displayID"] == d.id) {
                        s.display = i;
                    }
                    if let Some(fps) = body["fps"].as_u64() {
                        s.fps = fps.clamp(1, 120) as u32;
                    }
                    let most = |key: &str| body[key].as_u64().map_or(usize::MAX, |v| v as usize);
                    s.most = (most("maxWidth"), most("maxHeight"));
                    let mut request = body.clone();
                    request["sdp"] = json!("");
                    s.requests.push(json!({"offer": request}));
                    s.connected = false;
                    s.session = Some((id.clone(), session));
                    let own = s.sessions;
                    if body["audio"] == true {
                        let state = state.clone();
                        thread::spawn(move || stream_tone(&state, own));
                    }
                    let state = state.clone();
                    thread::spawn(move || watch_session(&state, own, &events));
                    json(json!({"sessionID": id, "sdp": answer}))
                }
                Err(message) => {
                    eprintln!("{message}");
                    status(400)
                }
            }
        }
        ("GET", "/api/clipboard") => json(json!({"text": lock(state).clipboard})),
        ("POST", "/api/files/upload") => {
            let header = |name: &str| r.headers.get(name).cloned().unwrap_or_default();
            let (name, to) = (http::percent_decoded(&header("x-filename")), header("x-destination"));
            let path = if to == "clipboard" { format!("{}/{name}", header("x-transfer-id")) } else { format!("/{to}/{name}") };
            lock(state).uploads.push(json!({
                "name": name, "destination": to, "size": r.body.len(), "sum": checksum(&r.body), "path": path,
            }));
            json(json!({"name": name, "path": path, "destination": to, "size": r.body.len()}))
        }
        ("GET", "/api/files/download") => {
            let token = http::percent_decoded(r.query.strip_prefix("token=").unwrap_or(""));
            let found = lock(state).offered.iter().find(|(t, ..)| *t == token).map(|(_, _, size)| *size);
            match found {
                Some(size) => (200, vec![], made_up_content(size)),
                None => {
                    let words = json!({"error": "File is no longer available."}).to_string().into_bytes();
                    (404, vec![("Content-Type", "application/json".to_string())], words)
                }
            }
        }
        ("POST", "/api/clipboard") if body["files"].is_array() => {
            lock(state).clipboard_files = body["files"].clone();
            json(json!({}))
        }
        ("POST", "/api/clipboard") => {
            lock(state).clipboard = body["text"].as_str().unwrap_or_default().to_string();
            json(json!({"ok": true}))
        }
        (method, path) if path.starts_with("/api/sessions/") => {
            let mut s = lock(state);
            let rest = &path["/api/sessions/".len()..];
            let (id, action) = rest.split_once('/').unwrap_or((rest, ""));
            if s.session.as_ref().is_none_or(|(current, _)| current != id) {
                return status(404);
            }
            match (method, action) {
                ("DELETE", "") => {
                    let session = s.session.take();
                    drop(s);
                    drop(session);
                    json(json!({"ok": true}))
                }
                ("POST", "audio") if s.refuse_changes => {
                    s.requests.push(json!({ "refused": action }));
                    status(500)
                }
                ("POST", "audio") => {
                    let own = s.sessions;
                    s.requests.push(json!({ "audio": {} }));
                    let answer = s.session.as_ref().map(|(_, session)| {
                        session.renegotiate(body["sdp"].as_str().unwrap_or_default())
                    });
                    drop(s);
                    match answer {
                        Some(Ok(sdp)) => {
                            let state = state.clone();
                            thread::spawn(move || stream_tone(&state, own));
                            json(json!({ "sdp": sdp }))
                        }
                        _ => status(400),
                    }
                }
                ("POST", "display" | "stream") if s.refuse_changes => {
                    s.requests.push(json!({ "refused": action }));
                    status(500)
                }
                ("POST", "display" | "stream") => {
                    if let Some(i) = o.displays.iter().position(|d| body["displayId"] == d.id) {
                        s.display = i;
                    }
                    if let Some(fps) = body["fps"].as_u64() {
                        s.fps = fps.clamp(1, 120) as u32;
                    }
                    s.requests.push(json!({ action: body }));
                    s.keyframe_wanted = true;
                    s.changed = true;
                    json(json!({"ok": true}))
                }
                _ => status(404),
            }
        }
        _ => status(404),
    }
}

fn watch_session(state: &Shared, own: u32, events: &Receiver<FromPeer>) {
    while let Ok(event) = events.recv() {
        let mut s = lock(state);
        if s.sessions != own {
            return;
        }
        match event {
            FromPeer::Connected => {
                s.connected = true;
                s.keyframe_wanted = true;
            }
            FromPeer::KeyframeWanted => {
                s.keyframe_wanted = true;
                s.keyframe_requests += 1;
            }
            FromPeer::Received(received) => s.record(&received),
            FromPeer::Ended => {
                s.connected = false;
                return;
            }
            FromPeer::InputOpen => {}
        }
    }
}

/// The way hosts say it from 2.4.0 on, and before that
fn announce(files: &[(String, String, u64)], version: &str) -> ToPeer {
    if !speaks_binary(version) {
        let rows: Vec<Value> = files.iter().map(|(t, n, s)| json!({"name": n, "size": s, "token": t})).collect();
        let mut message = rows[0].clone();
        message["type"] = json!("clipboard-file");
        if rows.len() > 1 {
            message["files"] = json!(rows);
        }
        return ToPeer::Text(message.to_string());
    }
    let mut frame = vec![0x13];
    frame.extend((files.len() as u16).to_le_bytes());
    for (token, name, size) in files {
        frame.extend(size.to_le_bytes());
        for text in [token, name] {
            frame.extend((text.len() as u16).to_le_bytes());
            frame.extend(text.as_bytes());
        }
    }
    ToPeer::Binary(frame)
}

fn speaks_binary(version: &str) -> bool {
    let mut numbers = version.split('.').map(|n| n.parse::<u32>().unwrap_or(0));
    (numbers.next().unwrap_or(0), numbers.next().unwrap_or(0)) >= (2, 4)
}

/// Repeats with a period of 251, so a piece that is lost or doubled shows in the checksum
fn made_up_content(size: u64) -> Vec<u8> {
    (0..size).map(|i| (i % 251) as u8).collect()
}

fn checksum(bytes: &[u8]) -> u64 {
    bytes.iter().fold(0xcbf2_9ce4_8422_2325, |sum, b| (sum ^ u64::from(*b)).wrapping_mul(0x0100_0000_01b3))
}

/// Real hosts tell the old client from 2.3.0 on; before that it only sees the link end
fn says_who_took_over(version: &str) -> bool {
    let mut numbers = version.split('.').map(|n| n.parse::<u32>().unwrap_or(0));
    (numbers.next().unwrap_or(0), numbers.next().unwrap_or(0)) >= (2, 3)
}

/// The tone, one packet every 20 ms, until the session is over
fn stream_tone(state: &Shared, own: u32) {
    let packets = tone::packets();
    let start = Instant::now();
    for (n, opus) in (0u64..).zip(packets.iter().cycle()) {
        thread::sleep((start + Duration::from_millis(20 * n)).saturating_duration_since(Instant::now()));
        let s = lock(state);
        let Some((_, session)) = &s.session else { return };
        if s.sessions != own || !session.send(ToPeer::Sound { opus: opus.clone(), rtp_time: n * 960 }) {
            return;
        }
    }
}

fn clock_text() -> String {
    let now = SystemTime::now().duration_since(UNIX_EPOCH).unwrap_or_default();
    let day = now.as_secs() % 86_400;
    format!("{:02}:{:02}:{:02}.{:03} UTC", day / 3600, day / 60 % 60, day % 60, now.subsec_millis())
}

fn stream_video(o: &Options, state: &Shared) {
    // What the encoder was made for: size, display, frame rate
    type Made = ((usize, usize), usize, u32);
    let mut current: Option<(Made, Painter, Encoder)> = None;
    let mut next = Instant::now();
    loop {
        thread::sleep(next.saturating_duration_since(Instant::now()));
        let mut s = lock(state);
        let fps = s.fps.max(1);
        next = (next + Duration::from_secs(1) / fps).max(Instant::now());
        let (display, keyframe) = (s.display, s.keyframe_wanted);
        let size = fitted(o.displays[display].size, s.most);
        if !s.connected || (o.still && !s.changed && !keyframe) {
            continue;
        }
        s.changed = false;
        s.keyframe_wanted = false;
        s.frames += 1;
        let (frame, start) = (s.frames, s.start);
        let (pointer, button_down) = (s.pointer, s.button_down);
        let lines: Vec<String> = s.lines.iter().cloned().collect();
        drop(s);

        if current.as_ref().is_none_or(|(made, ..)| *made != (size, display, fps)) {
            let (w, h) = size;
            let config = EncoderConfig::new()
                .bitrate(BitRate::from_bps(o.mbps * 1_000_000))
                .max_frame_rate(FrameRate::from_hz(fps as f32))
                .usage_type(UsageType::ScreenContentRealTime)
                .rate_control_mode(RateControlMode::Bitrate)
                .intra_frame_period(IntraFramePeriod::from_num_frames(0))
                .skip_frames(false);
            let encoder = match Encoder::with_api_config(OpenH264API::from_source(), config) {
                Ok(encoder) => encoder,
                Err(e) => {
                    eprintln!("encoder: {e}");
                    std::process::exit(1);
                }
            };
            let title = format!("{} - {} {w}x{h}", o.name, o.displays[display].name);
            current = Some(((size, display, fps), Painter::new(w, h, &title), encoder));
        }
        let Some((_, painter, encoder)) = &mut current else { continue };
        let clock = clock_text();
        let picture = painter.paint(&Scene {
            frame,
            clock: (!o.still).then_some(clock.as_str()),
            pointer,
            button_down,
            lines: &lines,
        });
        if keyframe {
            encoder.force_intra_frame();
        }
        match encoder.encode(&picture) {
            Ok(coded) => {
                let bytes = coded.to_vec();
                if !bytes.is_empty()
                    && let Some((_, session)) = &lock(state).session
                {
                    let rtp_time = (start.elapsed().as_secs_f64() * 90_000.0) as u64;
                    session.send(ToPeer::Frame { annexb: bytes.into(), rtp_time });
                }
            }
            Err(e) => eprintln!("encode: {e}"),
        }
    }
}
