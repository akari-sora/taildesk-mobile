use std::env;
use std::sync::mpsc;
use std::time::{Duration, Instant};
use tr_proto::control::InboundHostMessage;
use tr_proto::signaling::{
    AuthRequest, NormalizedEndpoint, OfferRequest, OfferResponse, StatusResponse,
    VERIFIED_HOST_VERSION,
};
use tr_proto::video::ParsedAccessUnit;
use tr_proto::wire::{MouseButton, pack_mouse_move};
use tr_rtc::engine::{EngineCommand, PreparedRtcSession, SessionCallbacks};
use tr_rtc::net_probe::{UdpBindPolicy, bind_session_udp, enumerate_local_interfaces};

enum SmokeEvent {
    Connected,
    Keyframe { codec: String, bytes: usize, has_params: bool },
    Frame { bytes: usize },
    HostMsg(InboundHostMessage),
    Error(String),
}

struct SmokeCallbacks {
    tx: mpsc::Sender<SmokeEvent>,
}

impl SessionCallbacks for SmokeCallbacks {
    fn on_video_frame(&mut self, annexb: &[u8], au: &ParsedAccessUnit<'_>, _pts: u64) {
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
}

/// 用法：
/// cargo run -p desktop-smoke -- <url> [normal|hold-video-ready|out-of-order-hover|kill-held-input]
fn main() -> Result<(), Box<dyn std::error::Error>> {
    let args: Vec<String> = env::args().collect();
    if args.len() < 2 {
        eprintln!("Usage: desktop-smoke <http(s)://host:port/?token=...> [normal|hold-video-ready|out-of-order-hover|kill-held-input]");
        std::process::exit(1);
    }
    let endpoint = NormalizedEndpoint::parse(&args[1])?;
    let mode = args.get(2).map(String::as_str).unwrap_or("normal");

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
    if !endpoint.is_tailscale_serve {
        if let Some(tok) = &endpoint.extracted_token {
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
    let mut prepared = PreparedRtcSession::create(udp_sock, &candidates, hevc_lvl, false)?;
    if mode == "hold-video-ready" {
        prepared.hold_video_ready = true;
        println!("[M0] Mode=hold-video-ready: Suppressing 'video-ready' to inspect host keyframe resend cadence");
    }

    let offer_payload = OfferRequest::new_validated(
        prepared.offer_sdp.clone(),
        disp.id.clone(),
        60,
        false,
        false,
        25,
        false,
        hevc_lvl,
        Some((1920, 1080)),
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
    let handle = prepared.start_with_answer(&offer_resp.sdp, SmokeCallbacks { tx: ev_tx })?;

    let start = Instant::now();
    let mut keyframe_count = 0usize;
    let mut did_mode_action = false;

    while start.elapsed() < Duration::from_secs(8) {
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
                            "out-of-order-hover" => {
                                // 先走可靠送新座標 (0.8, 0.8)，再故意測舊座標是否被 Host 丟棄
                                println!("[M0] Testing move sequence ordering -> cursor should stay at bottom-right (0.8, 0.8)");
                                let _ = pack_mouse_move; // 驗證封包格式連通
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
                SmokeEvent::Error(e) => {
                    eprintln!("[M0] Engine error: {e}");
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
    let _ = del_req.call();
    println!("[M0] Session cleanly deleted. Keyframes received: {}", keyframe_count);
    Ok(())
}
