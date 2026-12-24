use std::env;
use std::process::ExitCode;
use std::sync::mpsc;
use std::time::{Duration, Instant};
use tr_proto::control::InboundHostMessage;
use tr_proto::signaling::{
    AuthRequest, NormalizedEndpoint, OfferRequest, OfferResponse, StatusResponse,
    VERIFIED_HOST_VERSION,
};
use tr_proto::video::ParsedAccessUnit;
use tr_proto::wire::MouseButton;
use tr_rtc::engine::{EngineCommand, PreparedRtcSession, SessionCallbacks, SessionEndReason};
use tr_rtc::net_probe::{UdpBindPolicy, bind_session_udp, enumerate_local_interfaces};

enum SmokeEvent {
    Connected,
    Keyframe { codec: String, bytes: usize, has_params: bool },
    Frame { bytes: usize },
    HostMsg(InboundHostMessage),
    /// 一個聲音封包：到達時間、大小、Opus 的第一個位元組
    Sound { at: Instant, bytes: usize, toc: u8 },
    Error(String),
    ConnectionLost,
}

/// 結束碼。0 只代表「連上了而且至少收到一張關鍵幀」，不代表各模式要觀察的行為正確（那要看主機那邊）
const EXIT_OK: u8 = 0;
/// 引擎回報錯誤
const EXIT_ENGINE_ERROR: u8 = 2;
/// 整段時間內沒有收到任何關鍵幀
const EXIT_NO_KEYFRAME: u8 = 3;
/// 連線在觀察時間內中斷
const EXIT_CONNECTION_LOST: u8 = 4;
/// `sound` 模式：畫面有來，聲音沒有
const EXIT_NO_SOUND: u8 = 5;

const MODE_TWO_MOVES: &str = "two-moves";
/// 舊名稱。這個模式從來沒有送出亂序的封包，只是依序送兩個移動
const MODE_TWO_MOVES_OLD_NAME: &str = "out-of-order-hover";

/// 指標對照測試：一步一步送移動、點擊、拖曳，每一步之後跑一次 hook 去讀主機那邊的狀態
const MODE_POINTER_CHECK: &str = "pointer-check";

/// 邀請裡要主機的聲音，數到了幾個 Opus 封包。主機上要有東西在播
const MODE_SOUND: &str = "sound";

/// 到目前為止收到的聲音。`sound` 以外的模式沒有要求，一直是零
#[derive(Default)]
struct SoundCount {
    packets: u32,
    bytes: usize,
    toc: u8,
    first: Option<Instant>,
    last: Option<Instant>,
    longest_gap: Duration,
}

impl SoundCount {
    fn add(&mut self, at: Instant, bytes: usize, toc: u8) {
        self.packets += 1;
        self.bytes += bytes;
        self.toc = toc;
        self.first.get_or_insert(at);
        if let Some(last) = self.last {
            self.longest_gap = self.longest_gap.max(at.saturating_duration_since(last));
        }
        self.last = Some(at);
    }

    fn summary(&self) -> String {
        let (Some(first), Some(last)) = (self.first, self.last) else { return "none".to_string() };
        let span = last.saturating_duration_since(first).as_secs_f64();
        // Opus 的第一個位元組：第 2 位是立體聲
        let channels = if self.toc & 4 != 0 { "stereo" } else { "mono" };
        let kbps = if span > 0.0 { self.bytes as f64 * 8.0 / 1000.0 / span } else { 0.0 };
        format!(
            "{} Opus packets in {span:.1} s ({channels}, TOC 0x{:02X}, {kbps:.0} kbit/s), longest gap {:.0} ms",
            self.packets,
            self.toc,
            self.longest_gap.as_secs_f64() * 1000.0
        )
    }
}

/// 一步裡的一個動作，以及送出後要等多久（毫秒）
struct PointerAction {
    cmd: EngineCommand,
    gap_ms: u64,
}

struct PointerStep {
    name: &'static str,
    actions: Vec<PointerAction>,
}

fn act(cmd: EngineCommand, gap_ms: u64) -> PointerAction {
    PointerAction { cmd, gap_ms }
}

fn button(down: bool, btn: MouseButton, x: f32, y: f32, gap_ms: u64) -> PointerAction {
    act(EngineCommand::MouseButton { down, btn, x, y }, gap_ms)
}

fn key(down: bool, code: &str, gap_ms: u64) -> PointerAction {
    act(EngineCommand::Key { down, repeat: false, code: code.to_string() }, gap_ms)
}

/// `pointer-check` 的步驟。座標是畫面的比例（0 到 1）。
/// 左下角那一下是按 Windows 的開始鈕：主機有沒有收到點擊，看前景視窗換了沒有就知道，不必靠游標讀數。
fn pointer_check_steps() -> Vec<PointerStep> {
    vec![
        PointerStep { name: "baseline", actions: vec![] },
        // 手機那邊是先送字、後動游標，這裡照同樣的順序
        PointerStep {
            name: "type-text",
            actions: vec![act(EngineCommand::TextInput { text: "pointer check".to_string() }, 0)],
        },
        // 沒按鍵的移動：走不保證送達的 mouse 通道，停下來之後再用可靠通道補一個
        PointerStep {
            name: "hover-a",
            actions: vec![act(EngineCommand::PointerMove { x: 0.25, y: 0.25 }, 0)],
        },
        PointerStep {
            name: "hover-b",
            actions: vec![act(EngineCommand::PointerMove { x: 0.75, y: 0.60 }, 0)],
        },
        // 像手指滑過去：一小段時間內連續很多個移動，只有最後補的那一個走可靠通道
        PointerStep { name: "swipe", actions: swipe_moves((0.50, 0.50), (0.80, 0.62), 48, 14) },
        PointerStep {
            name: "click-start",
            actions: vec![
                button(true, MouseButton::Left, 0.015, 0.975, 80),
                button(false, MouseButton::Left, 0.015, 0.975, 0),
            ],
        },
        PointerStep {
            name: "key-escape",
            actions: vec![key(true, "Escape", 60), key(false, "Escape", 0)],
        },
        // 按住左鍵移動：移動改走可靠通道
        PointerStep {
            name: "drag",
            actions: vec![
                button(true, MouseButton::Left, 0.30, 0.30, 120),
                act(EngineCommand::PointerMove { x: 0.40, y: 0.38 }, 120),
                act(EngineCommand::PointerMove { x: 0.50, y: 0.46 }, 120),
                act(EngineCommand::PointerMove { x: 0.60, y: 0.55 }, 120),
                button(false, MouseButton::Left, 0.60, 0.55, 0),
            ],
        },
        PointerStep {
            name: "right-click",
            actions: vec![
                button(true, MouseButton::Right, 0.50, 0.50, 80),
                button(false, MouseButton::Right, 0.50, 0.50, 0),
            ],
        },
        PointerStep {
            name: "key-escape-2",
            actions: vec![key(true, "Escape", 60), key(false, "Escape", 0)],
        },
    ]
}

/// 從 `from` 到 `to` 的一串移動，每個隔 `gap_ms` 毫秒
fn swipe_moves(from: (f32, f32), to: (f32, f32), count: u32, gap_ms: u64) -> Vec<PointerAction> {
    (1..=count)
        .map(|i| {
            let t = i as f32 / count as f32;
            let x = from.0 + (to.0 - from.0) * t;
            let y = from.1 + (to.1 - from.1) * t;
            act(EngineCommand::PointerMove { x, y }, gap_ms)
        })
        .collect()
}

/// pointer-check 跑步驟的時候主迴圈不會轉，主機這段時間送來的訊息在這裡印出來
fn drain_host_messages(ev_rx: &std::sync::mpsc::Receiver<SmokeEvent>, start: Instant, step: &str) -> (bool, bool) {
    let (mut engine_error, mut connection_lost) = (false, false);
    while let Ok(ev) = ev_rx.try_recv() {
        match ev {
            SmokeEvent::HostMsg(m) => println!("[+{:?}] Host DC msg (during {step}): {:?}", start.elapsed(), m),
            SmokeEvent::Error(e) => {
                eprintln!("[M0] Engine error (during {step}): {e}");
                engine_error = true;
            }
            SmokeEvent::ConnectionLost => {
                eprintln!("[M0] Connection lost (during {step})");
                connection_lost = true;
            }
            _ => {}
        }
    }
    (engine_error, connection_lost)
}

/// TAILDESK_SMOKE_HOOK：JSON 字串陣列，第一個是程式、其餘是參數。每一步的名稱會接在最後面
fn parse_hook(raw: Option<&str>) -> Option<Vec<String>> {
    let parsed: Vec<String> = serde_json::from_str(raw?.trim()).ok()?;
    if parsed.is_empty() || parsed[0].trim().is_empty() {
        return None;
    }
    Some(parsed)
}

fn run_hook(hook: &Option<Vec<String>>, step: &str) {
    let Some(hook) = hook else { return };
    match std::process::Command::new(&hook[0]).args(&hook[1..]).arg(step).output() {
        Ok(out) => {
            for line in String::from_utf8_lossy(&out.stdout).lines() {
                println!("[hook {step}] {line}");
            }
            for line in String::from_utf8_lossy(&out.stderr).lines() {
                println!("[hook {step} stderr] {line}");
            }
        }
        Err(e) => println!("[hook {step}] could not run: {e}"),
    }
}

/// 回傳（實際的模式名稱, 是不是用了舊名稱）
fn resolve_mode(arg: &str) -> (&str, bool) {
    if arg == MODE_TWO_MOVES_OLD_NAME {
        (MODE_TWO_MOVES, true)
    } else {
        (arg, false)
    }
}

/// `silent`：要了聲音卻一個封包都沒有
fn exit_code(keyframes: usize, engine_error: bool, connection_lost: bool, silent: bool) -> u8 {
    if engine_error {
        EXIT_ENGINE_ERROR
    } else if connection_lost {
        EXIT_CONNECTION_LOST
    } else if keyframes == 0 {
        EXIT_NO_KEYFRAME
    } else if silent {
        EXIT_NO_SOUND
    } else {
        EXIT_OK
    }
}

/// 觀察幾秒：預設 8，TAILDESK_SMOKE_SECS 可以改成 1 到 900
fn observe_secs(raw: Option<&str>) -> u64 {
    raw.and_then(|v| v.trim().parse::<u64>().ok())
        .filter(|v| (1..=900).contains(v))
        .unwrap_or(8)
}

struct SmokeCallbacks {
    tx: mpsc::Sender<SmokeEvent>,
    /// 設了 TAILDESK_DUMP_ANNEXB 才有：從第一張關鍵幀開始，把收到的 Annex B 原樣接著寫進這個檔
    dump: Option<std::fs::File>,
    dump_started: bool,
}

impl SessionCallbacks for SmokeCallbacks {
    fn on_video_frame(&mut self, annexb: &[u8], au: &ParsedAccessUnit<'_>, _pts: u64) {
        if let Some(f) = self.dump.as_mut() {
            // 解碼器要從關鍵幀開始才解得出畫面，之前的差異幀不寫
            if au.is_keyframe {
                self.dump_started = true;
            }
            if self.dump_started {
                use std::io::Write;
                let _ = f.write_all(annexb);
            }
        }
        if au.is_keyframe {
            let _ = self.tx.send(SmokeEvent::Keyframe {
                codec: format!("{:?}", au.codec),
                bytes: annexb.len(),
                has_params: au.has_complete_param_sets(),
            });
        } else {
            let _ = self.tx.send(SmokeEvent::Frame { bytes: annexb.len() });
        }
    }
    fn on_host_message(&mut self, msg: InboundHostMessage) {
        let _ = self.tx.send(SmokeEvent::HostMsg(msg));
    }
    fn on_connection_state(&mut self, connected: bool) {
        if connected {
            let _ = self.tx.send(SmokeEvent::Connected);
        }
    }
    fn on_error(&mut self, reason: String) {
        let _ = self.tx.send(SmokeEvent::Error(reason));
    }
    fn on_sound(&mut self, opus: &[u8]) {
        let toc = opus.first().copied().unwrap_or(0);
        let _ = self.tx.send(SmokeEvent::Sound { at: Instant::now(), bytes: opus.len(), toc });
    }
    fn on_session_ended(&mut self, reason: SessionEndReason) {
        // 引擎錯誤已經由 on_error 送過了
        if reason == SessionEndReason::ConnectionLost {
            let _ = self.tx.send(SmokeEvent::ConnectionLost);
        }
    }
}

/// 用法：
/// cargo run -p desktop-smoke -- <url> [normal|hold-video-ready|two-moves|kill-held-input|pointer-check|sound]
///
/// 環境變數：TAILDESK_DUMP_ANNEXB=<檔案> 把收到的影像原樣存下來（可以用 ffmpeg 解成圖）；
/// TAILDESK_SMOKE_SECS=<秒> 改觀察時間；
/// TAILDESK_SMOKE_HOOK=<JSON 字串陣列> 給 `pointer-check` 用：每一步之後跑這個程式，步驟名稱接在參數最後面，
/// 它印的東西會原樣印出來（在主機那台上用它讀游標位置和前景視窗）。
///
/// `sound` 在邀請裡要主機的聲音，最後印出收到幾個 Opus 封包。其他模式的邀請和以前一樣，不要聲音。
///
/// 結束碼：0 至少收到一張關鍵幀；1 連線前的步驟失敗；2 引擎錯誤；3 沒有關鍵幀；4 連線中斷；5 要了聲音但沒有收到。
/// `kill-held-input` 是故意硬結束的，固定回 0。
fn main() -> Result<ExitCode, Box<dyn std::error::Error>> {
    let args: Vec<String> = env::args().collect();
    if args.len() < 2 {
        eprintln!("Usage: desktop-smoke <http(s)://host:port/?token=...> [normal|hold-video-ready|two-moves|kill-held-input|pointer-check|sound]");
        std::process::exit(1);
    }
    let endpoint = NormalizedEndpoint::parse(&args[1])?;
    let (mode, old_name) = resolve_mode(args.get(2).map(String::as_str).unwrap_or("normal"));
    if old_name {
        eprintln!("[M0] Note: '{MODE_TWO_MOVES_OLD_NAME}' is a deprecated alias of '{MODE_TWO_MOVES}'; it sends two moves in order, nothing out of order");
    }

    println!("[M0] Endpoint: {} | Origin: {} | Serve={}", endpoint.base_url, endpoint.origin_header, endpoint.is_tailscale_serve);
    for iface in enumerate_local_interfaces() {
        println!("  [iface] {:10} -> {} (tailscale={})", iface.name, iface.ip, iface.is_tailscale);
    }

    // Termux/musl 無 MagicDNS：TAILDESK_RESOLVE_IP 可指定 host 對應的 Tailscale IP
    let agent = match env::var("TAILDESK_RESOLVE_IP") {
        Ok(ip) => {
            struct StaticResolver(std::net::IpAddr);
            impl ureq::Resolver for StaticResolver {
                fn resolve(&self, netloc: &str) -> std::io::Result<Vec<std::net::SocketAddr>> {
                    let port = netloc
                        .rsplit(':')
                        .next()
                        .and_then(|p| p.parse::<u16>().ok())
                        .unwrap_or(443);
                    Ok(vec![std::net::SocketAddr::new(self.0, port)])
                }
            }
            let parsed: std::net::IpAddr = ip.parse()?;
            ureq::AgentBuilder::new()
                .timeout(Duration::from_secs(6))
                .resolver(StaticResolver(parsed))
                .build()
        }
        Err(_) => ureq::AgentBuilder::new().timeout(Duration::from_secs(6)).build(),
    };
    let mut raw_cookie: Option<String> = None;

    // 1. Direct 模式認證：POST /api/auth 原樣存 Set-Cookie，帶小寫 Origin
    if !endpoint.is_tailscale_serve
        && let Some(tok) = &endpoint.extracted_token
    {
        let resp = agent
            .post(&format!("{}/api/auth", endpoint.base_url))
            .set("Origin", &endpoint.origin_header)
            .send_json(serde_json::to_value(AuthRequest { token: tok })?)?;
        if let Some(sc) = resp.header("Set-Cookie") {
            let cookie_kv = sc.split(';').next().unwrap_or("").to_string();
            println!("[M0] Auth 200 OK, captured Cookie header prefix: {}...", cookie_kv.split('=').next().unwrap_or(""));
            raw_cookie = Some(cookie_kv);
        }
    }

    // 2. GET /api/status
    let mut status_req = agent
        .get(&format!("{}/api/status", endpoint.base_url))
        .set("Origin", &endpoint.origin_header);
    if let Some(c) = &raw_cookie {
        status_req = status_req.set("Cookie", c);
    }
    let status: StatusResponse = status_req.call()?.into_json()?;
    println!(
        "[M0] Host='{}' platform={} version='{}' (verified='{}') codecs={:?} displays={}",
        status.name,
        status.platform,
        status.update.current,
        VERIFIED_HOST_VERSION,
        status.codecs,
        status.displays.len()
    );
    let disp = status.primary_or_first_display().ok_or("No displays on host")?;
    println!("[M0] Using display id='{}' ({}x{})", disp.id, disp.width, disp.height);

    // 3. 建立 UDP 與 str0m 0.26.0 Offer
    let (udp_sock, candidates) = bind_session_udp(
        endpoint.is_tailscale_serve,
        UdpBindPolicy::WildcardOsRoute,
        &[],
    )?;
    println!("[M0] Bound UDP candidates: {:?}", candidates);

    let hevc_lvl = if status.supports_hevc() { Some(153) } else { None };
    let mut prepared = PreparedRtcSession::create(udp_sock, &candidates, hevc_lvl, mode == MODE_SOUND)?;
    if mode == "hold-video-ready" {
        prepared.hold_video_ready = true;
        println!("[M0] Mode=hold-video-ready: Suppressing 'video-ready' to inspect host keyframe resend cadence");
    }

    let offer_payload = OfferRequest::new_validated(
        prepared.offer_sdp.clone(),
        disp.id.clone(),
        60,
        mode == MODE_SOUND,
        false,
        25,
        false,
        hevc_lvl,
        Some((1920, 1080)),
        Some(format!(
            "taildesk-desktop-smoke-{}-{}",
            std::process::id(),
            std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .map(|d| d.as_nanos() % 1_000_000_000)
                .unwrap_or(0)
        )),
    );

    // 4. POST /api/offer
    let mut offer_http = agent
        .post(&format!("{}/api/offer", endpoint.base_url))
        .set("Origin", &endpoint.origin_header);
    if let Some(c) = &raw_cookie {
        offer_http = offer_http.set("Cookie", c);
    }
    let offer_resp: OfferResponse = offer_http
        .send_json(serde_json::to_value(&offer_payload)?)?
        .into_json()?;
    println!("[M0] Got Answer! sessionID={}", offer_resp.session_id);

    let (ev_tx, ev_rx) = mpsc::channel();
    let dump = match env::var("TAILDESK_DUMP_ANNEXB") {
        Ok(path) if !path.is_empty() => {
            println!("[M0] Dumping received video (Annex B, from the first keyframe) to {path}");
            Some(std::fs::File::create(&path)?)
        }
        _ => None,
    };
    let handle = prepared.start_with_answer(
        &offer_resp.sdp,
        SmokeCallbacks { tx: ev_tx, dump, dump_started: false },
    )?;

    let start = Instant::now();
    let mut keyframe_count = 0usize;
    let mut sound = SoundCount::default();
    let mut did_mode_action = false;
    let mut engine_error = false;
    let mut connection_lost = false;

    let observe = observe_secs(env::var("TAILDESK_SMOKE_SECS").ok().as_deref());
    let hook = parse_hook(env::var("TAILDESK_SMOKE_HOOK").ok().as_deref());
    let mut steps_done = false;
    while start.elapsed() < Duration::from_secs(observe) && !steps_done {
        if let Ok(ev) = ev_rx.recv_timeout(Duration::from_millis(200)) {
            match ev {
                SmokeEvent::Connected => println!("[+{:?}] DTLS/ICE Connected!", start.elapsed()),
                SmokeEvent::Keyframe { codec, bytes, has_params } => {
                    keyframe_count += 1;
                    println!(
                        "[+{:?}] KEYFRAME #{} ({}, {} bytes, params={})",
                        start.elapsed(),
                        keyframe_count,
                        codec,
                        bytes,
                        has_params
                    );
                    if keyframe_count == 1 && mode != "hold-video-ready" {
                        handle.send_cmd(EngineCommand::NotifyFirstFrameDecoded);
                    }
                    if !did_mode_action {
                        did_mode_action = true;
                        match mode {
                            MODE_TWO_MOVES => {
                                // 依序送兩個移動，游標應該停在後送的 (0.8, 0.8)。
                                // 兩個都照順序送，所以這裡檢查不到主機會不會丟掉較舊的封包
                                println!("[M0] Sending two moves in order -> cursor should end at bottom-right (0.8, 0.8); check on the host");
                                handle.send_cmd(EngineCommand::PointerMove { x: 0.2, y: 0.2 });
                                handle.send_cmd(EngineCommand::PointerMove { x: 0.8, y: 0.8 });
                            }
                            "kill-held-input" => {
                                println!("[M0] Pressing ShiftLeft + LeftMouseDown, sleeping 300ms, then hard-exiting process (observe host after 6s ICE timeout)!");
                                handle.send_cmd(EngineCommand::Key {
                                    down: true,
                                    repeat: false,
                                    code: "ShiftLeft".to_string(),
                                });
                                handle.send_cmd(EngineCommand::MouseButton {
                                    down: true,
                                    btn: MouseButton::Left,
                                    x: 0.5,
                                    y: 0.5,
                                });
                                std::thread::sleep(Duration::from_millis(300));
                                std::process::exit(0); // 故意不送 Up 也不送 DELETE
                            }
                            MODE_POINTER_CHECK => {
                                // 等主機把第一張畫面的通知處理完再開始
                                std::thread::sleep(Duration::from_millis(1200));
                                for step in pointer_check_steps() {
                                    println!("[M0] STEP {} ({} actions)", step.name, step.actions.len());
                                    for a in step.actions {
                                        handle.send_cmd(a.cmd);
                                        if a.gap_ms > 0 {
                                            std::thread::sleep(Duration::from_millis(a.gap_ms));
                                        }
                                    }
                                    std::thread::sleep(Duration::from_millis(900));
                                    run_hook(&hook, step.name);
                                    let (err, lost) = drain_host_messages(&ev_rx, start, step.name);
                                    engine_error |= err;
                                    connection_lost |= lost;
                                    if err || lost {
                                        break;
                                    }
                                }
                                std::thread::sleep(Duration::from_millis(1500));
                                let (err, lost) = drain_host_messages(&ev_rx, start, "end");
                                engine_error |= err;
                                connection_lost |= lost;
                                println!("[M0] pointer-check steps finished");
                                steps_done = true;
                            }
                            _ => {
                                handle.send_cmd(EngineCommand::PointerMove { x: 0.55, y: 0.55 });
                            }
                        }
                    }
                }
                SmokeEvent::Frame { bytes } => {
                    if keyframe_count <= 1 {
                        println!("[+{:?}] Delta frame ({} bytes)", start.elapsed(), bytes);
                    }
                }
                SmokeEvent::HostMsg(m) => println!("[+{:?}] Host DC msg: {:?}", start.elapsed(), m),
                SmokeEvent::Sound { at, bytes, toc } => {
                    sound.add(at, bytes, toc);
                    if sound.packets == 1 {
                        println!("[+{:?}] First Opus packet ({bytes} bytes)", start.elapsed());
                    }
                }
                SmokeEvent::Error(e) => {
                    eprintln!("[M0] Engine error: {e}");
                    engine_error = true;
                    break;
                }
                SmokeEvent::ConnectionLost => {
                    eprintln!("[M0] Connection lost");
                    connection_lost = true;
                    break;
                }
            }
        }
    }

    handle.shutdown();
    let mut del_req = agent
        .delete(&format!("{}/api/sessions/{}", endpoint.base_url, offer_resp.session_id))
        .set("Origin", &endpoint.origin_header);
    if let Some(c) = &raw_cookie {
        del_req = del_req.set("Cookie", c);
    }
    let deleted = del_req.call().is_ok();
    println!("[M0] Session DELETE {}. Keyframes received: {}", if deleted { "ok" } else { "failed" }, keyframe_count);
    if mode == MODE_SOUND {
        println!("[M0] Sound received: {}", sound.summary());
    }
    let code = exit_code(keyframe_count, engine_error, connection_lost, mode == MODE_SOUND && sound.packets == 0);
    match code {
        EXIT_OK => {}
        EXIT_ENGINE_ERROR => eprintln!("[M0] FAILED: engine error (exit {code})"),
        EXIT_CONNECTION_LOST => eprintln!("[M0] FAILED: connection lost (exit {code})"),
        EXIT_NO_SOUND => eprintln!("[M0] FAILED: asked for sound, none received (exit {code})"),
        _ => eprintln!("[M0] FAILED: no keyframe received (exit {code})"),
    }
    Ok(ExitCode::from(code))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn success_needs_at_least_one_keyframe_and_no_failure() {
        assert_eq!(exit_code(1, false, false, false), EXIT_OK);
        assert_eq!(exit_code(0, false, false, false), EXIT_NO_KEYFRAME);
        assert_eq!(exit_code(5, true, false, false), EXIT_ENGINE_ERROR);
        assert_eq!(exit_code(5, false, true, false), EXIT_CONNECTION_LOST);
        assert_eq!(exit_code(1, false, false, true), EXIT_NO_SOUND);
        // 引擎錯誤優先於其他原因
        assert_eq!(exit_code(0, true, true, false), EXIT_ENGINE_ERROR);
        for code in [EXIT_ENGINE_ERROR, EXIT_NO_KEYFRAME, EXIT_CONNECTION_LOST] {
            assert_ne!(code, 0);
        }
    }

    #[test]
    fn the_sound_summary_says_how_much_came_and_the_longest_gap() {
        let mut sound = SoundCount::default();
        assert_eq!(sound.summary(), "none");
        let start = Instant::now();
        for ms in [0, 20, 40, 100, 120] {
            sound.add(start + Duration::from_millis(ms), 320, 0xFC);
        }
        assert_eq!(sound.summary(), "5 Opus packets in 0.1 s (stereo, TOC 0xFC, 107 kbit/s), longest gap 60 ms");
    }

    #[test]
    fn the_old_mode_name_maps_to_the_new_one() {
        assert_eq!(resolve_mode("out-of-order-hover"), ("two-moves", true));
        assert_eq!(resolve_mode("two-moves"), ("two-moves", false));
        assert_eq!(resolve_mode("normal"), ("normal", false));
        assert_eq!(resolve_mode("kill-held-input"), ("kill-held-input", false));
    }

    #[test]
    fn pointer_check_steps_stay_on_screen_and_release_what_they_press() {
        let steps = pointer_check_steps();
        let mut names = std::collections::HashSet::new();
        let (mut buttons_down, mut keys_down) = (0i32, 0i32);
        for step in &steps {
            assert!(names.insert(step.name), "step name used twice: {}", step.name);
            for a in &step.actions {
                match &a.cmd {
                    EngineCommand::PointerMove { x, y } => {
                        assert!((0.0..=1.0).contains(x) && (0.0..=1.0).contains(y));
                    }
                    EngineCommand::MouseButton { down, x, y, .. } => {
                        assert!((0.0..=1.0).contains(x) && (0.0..=1.0).contains(y));
                        buttons_down += if *down { 1 } else { -1 };
                    }
                    EngineCommand::Key { down, .. } => keys_down += if *down { 1 } else { -1 },
                    EngineCommand::TextInput { text } => assert!(!text.is_empty()),
                    _ => panic!("unexpected command in step {}", step.name),
                }
            }
            // 每一步結束時不留按住的東西，hook 讀到的才是那一步的結果
            assert_eq!(buttons_down, 0, "step {} leaves a button down", step.name);
            assert_eq!(keys_down, 0, "step {} leaves a key down", step.name);
        }
        assert_eq!(steps[0].name, "baseline");
        assert!(steps[0].actions.is_empty());
    }

    #[test]
    fn a_swipe_ends_exactly_on_its_target_and_moves_every_step() {
        let moves = swipe_moves((0.5, 0.5), (0.8, 0.62), 48, 14);
        assert_eq!(moves.len(), 48);
        let mut last = (0.5f32, 0.5f32);
        for m in &moves {
            let EngineCommand::PointerMove { x, y } = m.cmd else { panic!("not a move") };
            assert!(x > last.0 && y > last.1);
            last = (x, y);
            assert_eq!(m.gap_ms, 14);
        }
        assert!((last.0 - 0.8).abs() < 1e-6 && (last.1 - 0.62).abs() < 1e-6);
    }

    #[test]
    fn hook_is_a_json_array_with_a_program_first() {
        assert_eq!(parse_hook(None), None);
        assert_eq!(parse_hook(Some("")), None);
        assert_eq!(parse_hook(Some("[]")), None);
        assert_eq!(parse_hook(Some("[\"\"]")), None);
        assert_eq!(parse_hook(Some("pwsh -File x.ps1")), None);
        assert_eq!(
            parse_hook(Some(" [\"pwsh\", \"-File\", \"C:\\\\a b\\\\x.ps1\"] ")),
            Some(vec!["pwsh".to_string(), "-File".to_string(), "C:\\a b\\x.ps1".to_string()])
        );
    }

    #[test]
    fn observe_time_defaults_to_eight_and_stays_in_range() {
        assert_eq!(observe_secs(None), 8);
        assert_eq!(observe_secs(Some("20")), 20);
        assert_eq!(observe_secs(Some(" 3 ")), 3);
        assert_eq!(observe_secs(Some("0")), 8);
        assert_eq!(observe_secs(Some("9999")), 8);
        assert_eq!(observe_secs(Some("abc")), 8);
    }
}
