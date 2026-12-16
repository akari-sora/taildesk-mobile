use mio::{Events, Interest, Poll, Token, Waker};
use std::net::{IpAddr, Ipv4Addr, SocketAddr};
use std::sync::mpsc::{self, Receiver, Sender};
use std::sync::Arc;
use std::thread::{self, JoinHandle};
use std::time::{Duration, Instant};
use str0m::change::SdpPendingOffer;
use str0m::channel::{ChannelConfig, ChannelId, Reliability};
use str0m::format::Codec;
use str0m::media::{Direction, KeyframeRequestKind, MediaData, MediaKind, Mid};
use str0m::net::{Protocol, Receive};
use str0m::{Candidate, Event, IceConnectionState, Input, Output, Rtc, RtcError};
use tr_input::InputGateway;
use tr_proto::control::{InboundHostMessage, parse_host_message};
use tr_proto::video::{ParsedAccessUnit, VideoCodecKind};
use tr_proto::wire::MouseButton;

const TOK_UDP: Token = Token(0);
const TOK_WAKE: Token = Token(1);

pub enum EngineCommand {
    PointerMove { x: f32, y: f32 },
    MouseButton { down: bool, btn: MouseButton, x: f32, y: f32 },
    Wheel { dx: f32, dy: f32, pixel_units: bool, with_cursor: bool },
    Key { down: bool, repeat: bool, code: String },
    SetModifiers { mods: u8 },
    TextInput { text: String },
    SendWindowsSas,
    NotifyFirstFrameDecoded,
    RequestKeyframe,
    SendRawControlText { text: String },
    ReleaseAllAndShutdown,
}

pub trait SessionCallbacks: Send + 'static {
    fn on_video_frame(&mut self, annexb: &[u8], au: &ParsedAccessUnit<'_>, pts_90khz: u64);
    fn on_host_message(&mut self, msg: InboundHostMessage);
    fn on_connection_state(&mut self, connected: bool);
    fn on_error(&mut self, reason: String);
}

pub struct PreparedRtcSession {
    rtc: Rtc,
    pending_offer: SdpPendingOffer,
    socket: mio::net::UdpSocket,
    primary_local_ip: IpAddr,
    ch_input_id: ChannelId,
    ch_mouse_id: ChannelId,
    video_mid: Mid,
    pub offer_sdp: String,
    /// M0 煙測開關：若為 true，即使收到首幀關鍵幀或外部通知也不自動送出 video-ready
    pub hold_video_ready: bool,
}

pub struct RunningRtcHandle {
    cmd_tx: Sender<EngineCommand>,
    waker: Arc<Waker>,
    join: Option<JoinHandle<()>>,
}

impl RunningRtcHandle {
    pub fn send_cmd(&self, cmd: EngineCommand) {
        if self.cmd_tx.send(cmd).is_ok() {
            let _ = self.waker.wake();
        }
    }

    pub fn shutdown(mut self) {
        self.send_cmd(EngineCommand::ReleaseAllAndShutdown);
        if let Some(j) = self.join.take() {
            let _ = j.join();
        }
    }
}

impl PreparedRtcSession {
    /// 建立 str0m 0.26.0 Rtc 實例：清空預設多餘編碼器，顯式設定裝置真實 HEVC level_id（防止預設 Level 6.0=180）
    pub fn create(
        socket: mio::net::UdpSocket,
        local_candidates: &[SocketAddr],
        hevc_level_id: Option<u8>,
        enable_audio: bool,
    ) -> Result<Self, String> {
        let now = Instant::now();
        let crypto = Arc::new(str0m::crypto::from_feature_flags());

        let mut cfg = Rtc::builder()
            .set_rtp_mode(false)
            .set_crypto_provider(crypto)
            .clear_codecs();

        {
            let codecs = cfg.codec_config();
            if let Some(lvl) = hevc_level_id {
                // Main profile = 1, Main tier = 0, explicit device level_id (e.g. 153 = Level 5.1)
                codecs.add_h265(102.into(), Some(103.into()), 1, 0, lvl);
            }
            // 保底 H.264：packetization_mode = true (Host 硬性要求 mode 1)
            codecs.add_h264(96.into(), Some(97.into()), true, 0x42e01f);
            codecs.add_h264(98.into(), Some(99.into()), true, 0x640033);
            if enable_audio {
                codecs.enable_opus(true, false);
            }
        }

        let mut rtc = cfg.build(now);

        let primary_local_ip = local_candidates
            .first()
            .map(|a| a.ip())
            .unwrap_or(IpAddr::V4(Ipv4Addr::LOCALHOST));

        let mut added_any = false;
        for &addr in local_candidates {
            let cand = Candidate::host(addr, "udp").map_err(|e| format!("Invalid candidate {addr}: {e}"))?;
            if rtc.add_local_candidate(cand).is_some() {
                added_any = true;
            }
        }
        if !added_any {
            return Err("str0m rejected all local host candidates".to_string());
        }

        let mut change = rtc.sdp_api();
        let video_mid = change.add_media(MediaKind::Video, Direction::RecvOnly, None, None, None);
        if enable_audio {
            change.add_media(MediaKind::Audio, Direction::RecvOnly, None, None, None);
        }

        let ch_input_id = change.add_channel("input".to_string());
        let ch_mouse_id = change.add_channel_with_config(ChannelConfig {
            label: "mouse".to_string(),
            ordered: false,
            reliability: Reliability::MaxRetransmits { retransmits: 0 },
            ..Default::default()
        });

        let (offer, pending_offer) = change
            .apply()
            .ok_or_else(|| "str0m failed to produce SDP offer".to_string())?;
        let offer_sdp = offer.to_sdp_string();

        Ok(Self {
            rtc,
            pending_offer,
            socket,
            primary_local_ip,
            ch_input_id,
            ch_mouse_id,
            video_mid,
            offer_sdp,
            hold_video_ready: false,
        })
    }

    /// 套用 POST /api/offer 回傳的 SDP Answer 並啟動專屬 mio 高優先級 I/O 執行緒
    pub fn start_with_answer<C: SessionCallbacks>(
        mut self,
        answer_sdp: &str,
        callbacks: C,
    ) -> Result<RunningRtcHandle, String> {
        let answer = str0m::change::SdpAnswer::from_sdp_string(answer_sdp)
            .map_err(|e| format!("Invalid answer SDP: {e}"))?;
        self.rtc
            .sdp_api()
            .accept_answer(self.pending_offer, answer)
            .map_err(|e| format!("accept_answer failed: {e}"))?;

        let mut poll = Poll::new().map_err(|e| format!("mio::Poll failed: {e}"))?;
        let waker = Arc::new(
            Waker::new(poll.registry(), TOK_WAKE).map_err(|e| format!("mio::Waker failed: {e}"))?,
        );
        poll.registry()
            .register(&mut self.socket, TOK_UDP, Interest::READABLE)
            .map_err(|e| format!("register UDP failed: {e}"))?;

        let (cmd_tx, cmd_rx) = mpsc::channel();
        let hold_vr = self.hold_video_ready;

        let join = thread::Builder::new()
            .name("tr-rtc-io".to_string())
            .spawn(move || {
                let mut runner = IoLoopRunner {
                    rtc: self.rtc,
                    socket: self.socket,
                    primary_local_ip: self.primary_local_ip,
                    ch_input_id: self.ch_input_id,
                    ch_mouse_id: self.ch_mouse_id,
                    video_mid: self.video_mid,
                    input_open: false,
                    mouse_open: false,
                    awaiting_keyframe: true,
                    sent_video_ready: false,
                    pending_video_ready: false,
                    hold_video_ready: hold_vr,
                    last_frame_at: None,
                    gateway: InputGateway::new(),
                    callbacks,
                };
                runner.run(&mut poll, cmd_rx);
            })
            .map_err(|e| format!("spawn io thread failed: {e}"))?;

        Ok(RunningRtcHandle {
            cmd_tx,
            waker,
            join: Some(join),
        })
    }
}

struct IoLoopRunner<C: SessionCallbacks> {
    rtc: Rtc,
    socket: mio::net::UdpSocket,
    primary_local_ip: IpAddr,
    ch_input_id: ChannelId,
    ch_mouse_id: ChannelId,
    video_mid: Mid,
    input_open: bool,
    mouse_open: bool,
    awaiting_keyframe: bool,
    sent_video_ready: bool,
    pending_video_ready: bool,
    hold_video_ready: bool,
    last_frame_at: Option<Instant>,
    gateway: InputGateway,
    callbacks: C,
}

impl<C: SessionCallbacks> IoLoopRunner<C> {
    /// str0m 0.26.0 核心鐵律：每次狀態修改後立刻將 poll_output() 抽乾直到 Output::Timeout
    fn drain_until_timeout(&mut self) -> Result<Instant, RtcError> {
        let mut need_pli_after_drain = false;
        let next_deadline = loop {
            match self.rtc.poll_output()? {
                Output::Timeout(t) => break t,
                Output::Transmit(tx) => {
                    let _ = self.socket.send_to(&tx.contents, tx.destination);
                }
                Output::Event(ev) => match ev {
                    Event::Connected => {
                        self.callbacks.on_connection_state(true);
                    }
                    Event::IceConnectionStateChange(state) => {
                        if matches!(state, IceConnectionState::Disconnected) {
                            self.callbacks.on_connection_state(false);
                        }
                    }
                    Event::ChannelOpen(id, label) => {
                        if id == self.ch_input_id || label == "input" {
                            self.ch_input_id = id;
                            self.input_open = true;
                            if self.pending_video_ready && !self.sent_video_ready && !self.hold_video_ready {
                                self.enqueue_video_ready();
                            }
                        } else if id == self.ch_mouse_id || label == "mouse" {
                            self.ch_mouse_id = id;
                            self.mouse_open = true;
                        }
                    }
                    Event::ChannelClose(id) => {
                        if id == self.ch_input_id {
                            self.input_open = false;
                        } else if id == self.ch_mouse_id {
                            self.mouse_open = false;
                        }
                    }
                    Event::ChannelData(d) => {
                        if !d.binary {
                            if let Ok(txt) = std::str::from_utf8(&d.data) {
                                self.callbacks.on_host_message(parse_host_message(txt));
                            }
                        }
                    }
                    Event::MediaData(media) => {
                        if self.handle_inbound_media(&media) {
                            need_pli_after_drain = true;
                        }
                    }
                    _ => {}
                },
            }
        };

        if need_pli_after_drain {
            self.trigger_keyframe_request()?;
            return self.drain_until_timeout();
        }
        Ok(next_deadline)
    }

    /// 回傳 true 代表發生斷續掉包 (contiguous == false)，需立刻請求關鍵幀
    fn handle_inbound_media(&mut self, media: &MediaData) -> bool {
        let codec_kind = match media.params.spec().codec {
            Codec::H265 => VideoCodecKind::Hevc,
            Codec::H264 => VideoCodecKind::H264,
            _ => return false,
        };

        if !media.contiguous {
            self.awaiting_keyframe = true;
            return true;
        }

        let au = ParsedAccessUnit::parse(&media.data, codec_kind);
        if self.awaiting_keyframe {
            if au.is_keyframe && au.has_complete_param_sets() {
                self.awaiting_keyframe = false;
            } else {
                return true;
            }
        }

        self.last_frame_at = Some(Instant::now());
        let pts_90khz = media.time.numer() as u64;
        self.callbacks.on_video_frame(&media.data, &au, pts_90khz);
        false
    }

    fn enqueue_video_ready(&mut self) {
        if self.sent_video_ready || self.hold_video_ready {
            return;
        }
        self.sent_video_ready = true;
        self.gateway.reliable_queue.push_front(tr_input::ReliablePacket {
            is_binary: false,
            bytes: b"video-ready".to_vec(),
        });
    }

    /// 雙路關鍵幀請求：RTCP PLI + DataChannel "request-keyframe"（每次修改後皆遵守單步抽乾規則）
    fn trigger_keyframe_request(&mut self) -> Result<(), RtcError> {
        if let Some(mut writer) = self.rtc.writer(self.video_mid) {
            let _ = writer.request_keyframe(None, KeyframeRequestKind::Pli);
        }
        if self.input_open {
            let already_queued = self
                .gateway
                .reliable_queue
                .iter()
                .any(|p| !p.is_binary && p.bytes == b"request-keyframe");
            if !already_queued {
                self.gateway.reliable_queue.push_back(tr_input::ReliablePacket {
                    is_binary: false,
                    bytes: b"request-keyframe".to_vec(),
                });
            }
        }
        Ok(())
    }

    /// 單筆寫入 SCTP 通道：每寫成功一筆 Ok(true) 立刻 drain_until_timeout()；遇到 Ok(false) 留在佇列頭部等下次 SACK
    fn flush_outbound_channels(&mut self) -> Result<Instant, RtcError> {
        let mut next_deadline = self.drain_until_timeout()?;

        if self.input_open {
            while let Some(front) = self.gateway.reliable_queue.front() {
                let accepted = match self.rtc.channel(self.ch_input_id) {
                    Some(mut ch) => ch.write(front.is_binary, &front.bytes)?,
                    None => false,
                };
                if accepted {
                    self.gateway.reliable_queue.pop_front();
                    next_deadline = self.drain_until_timeout()?;
                } else {
                    // SCTP 傳送緩衝已滿，保留在佇列前端等待 SACK
                    break;
                }
            }
        }

        if self.mouse_open && self.input_open && self.gateway.reliable_queue.is_empty() {
            if let Some(pkt) = self.gateway.unreliable_move_slot {
                let input_buf = self
                    .rtc
                    .channel(self.ch_input_id)
                    .map(|mut c| c.buffered_amount())
                    .unwrap_or(1);
                let mouse_buf = self
                    .rtc
                    .channel(self.ch_mouse_id)
                    .map(|mut c| c.buffered_amount())
                    .unwrap_or(1);

                // 注意：已先確認 self.mouse_open && self.input_open，才讀取 buffered_amount() == 0
                if input_buf == 0 && mouse_buf == 0 {
                    let accepted = match self.rtc.channel(self.ch_mouse_id) {
                        Some(mut ch) => ch.write(true, &pkt)?,
                        None => false,
                    };
                    if accepted {
                        self.gateway.unreliable_move_slot = None;
                        next_deadline = self.drain_until_timeout()?;
                    }
                }
            }
        }

        Ok(next_deadline)
    }

    fn run(&mut self, poll: &mut Poll, cmd_rx: Receiver<EngineCommand>) {
        let mut events = Events::with_capacity(32);
        let mut udp_buf = [0u8; 2048];
        let local_port = self.socket.local_addr().map(|a| a.port()).unwrap_or(0);
        let mut shutting_down = false;

        let mut rtc_deadline = match self.drain_until_timeout() {
            Ok(t) => t,
            Err(e) => {
                self.callbacks.on_error(format!("Initial poll error: {e}"));
                return;
            }
        };

        while self.rtc.is_alive() {
            let now = Instant::now();

            // 1. 處理上層 UI 命令（只推進 InputGateway 佇列，不直接批量寫入 str0m）
            while let Ok(cmd) = cmd_rx.try_recv() {
                match cmd {
                    EngineCommand::PointerMove { x, y } => {
                        self.gateway.on_pointer_move(x, y, self.mouse_open, now);
                    }
                    EngineCommand::MouseButton { down, btn, x, y } => {
                        self.gateway.on_mouse_button(down, btn, x, y);
                    }
                    EngineCommand::Wheel { dx, dy, pixel_units, with_cursor } => {
                        self.gateway.on_wheel(dx, dy, pixel_units, with_cursor, now);
                    }
                    EngineCommand::Key { down, repeat, code } => {
                        self.gateway.on_key(down, repeat, &code);
                    }
                    EngineCommand::SetModifiers { mods } => {
                        self.gateway.set_modifiers(mods);
                    }
                    EngineCommand::TextInput { text } => {
                        self.gateway.on_text_input(&text);
                    }
                    EngineCommand::SendWindowsSas => {
                        self.gateway.on_windows_sas();
                    }
                    EngineCommand::NotifyFirstFrameDecoded => {
                        self.pending_video_ready = true;
                        if self.input_open {
                            self.enqueue_video_ready();
                        }
                    }
                    EngineCommand::RequestKeyframe => {
                        self.awaiting_keyframe = true;
                        if let Err(e) = self.trigger_keyframe_request() {
                            self.callbacks.on_error(format!("PLI error: {e}"));
                            return;
                        }
                        if let Ok(t) = self.drain_until_timeout() {
                            rtc_deadline = t;
                        }
                    }
                    EngineCommand::SendRawControlText { text } => {
                        self.gateway.reliable_queue.push_back(tr_input::ReliablePacket {
                            is_binary: false,
                            bytes: text.into_bytes(),
                        });
                    }
                    EngineCommand::ReleaseAllAndShutdown => {
                        self.gateway.release_all_held();
                        shutting_down = true;
                    }
                }
            }

            // 2. 推進滾輪合併與停手補送計時器，並逐筆單步寫入 SCTP
            self.gateway.poll_timers(now);
            match self.flush_outbound_channels() {
                Ok(t) => rtc_deadline = t,
                Err(e) => {
                    self.callbacks.on_error(format!("Channel flush error: {e}"));
                    break;
                }
            }

            if shutting_down {
                self.rtc.disconnect();
                let _ = self.drain_until_timeout();
                break;
            }

            // 3. 卡幀看門狗：連線中超過 1.5s 未收到新連續畫面自動雙路請求關鍵幀
            if let Some(last_f) = self.last_frame_at {
                if now.saturating_duration_since(last_f) >= Duration::from_millis(1500) {
                    self.last_frame_at = Some(now);
                    let _ = self.trigger_keyframe_request();
                    if let Ok(t) = self.flow_after_mutation() {
                        rtc_deadline = t;
                    }
                }
            }

            // 4. 計算最近一次喚醒時間 (str0m Timeout vs InputGateway 計時器)
            let effective_deadline = match self.gateway.next_timer_deadline() {
                Some(gt) => rtc_deadline.min(gt),
                None => rtc_deadline,
            };
            let wait_dur = effective_deadline.saturating_duration_since(Instant::now());

            if wait_dur.is_zero() {
                if let Err(e) = self.rtc.handle_input(Input::Timeout(Instant::now())) {
                    self.callbacks.on_error(format!("Timeout handle error: {e}"));
                    break;
                }
                match self.drain_until_timeout() {
                    Ok(t) => rtc_deadline = t,
                    Err(e) => {
                        self.callbacks.on_error(format!("Poll error: {e}"));
                        break;
                    }
                }
                continue;
            }

            // 5. 核心休眠等待 UDP 封包或 Waker 0ms 觸控喚醒
            if let Err(e) = poll.poll(&mut events, Some(wait_dur)) {
                if e.kind() == std::io::ErrorKind::Interrupted {
                    continue;
                }
                self.callbacks.on_error(format!("mio poll error: {e}"));
                break;
            }

            let recv_time = Instant::now();
            let mut got_udp = false;
            for ev in events.iter() {
                if ev.token() == TOK_UDP {
                    loop {
                        match self.socket.recv_from(&mut udp_buf) {
                            Ok((n, src_addr)) => {
                                got_udp = true;
                                let dst_ip = match self.socket.local_addr() {
                                    Ok(a) if !a.ip().is_unspecified() => a.ip(),
                                    _ => self.primary_local_ip,
                                };
                                let dst_addr = SocketAddr::new(dst_ip, local_port);
                                if let Ok(rx) = Receive::new(
                                    Protocol::Udp,
                                    src_addr,
                                    dst_addr,
                                    &udp_buf[..n],
                                ) {
                                    // 單步鐵律：每餵一包 UDP，立刻把 poll_output 抽乾！
                                    if let Err(e) = self.rtc.handle_input(Input::Receive(recv_time, rx)) {
                                        self.callbacks.on_error(format!("Receive error: {e}"));
                                        return;
                                    }
                                    match self.drain_until_timeout() {
                                        Ok(t) => rtc_deadline = t,
                                        Err(e) => {
                                            self.callbacks.on_error(format!("Drain error: {e}"));
                                            return;
                                        }
                                    }
                                }
                            }
                            Err(ref e) if e.kind() == std::io::ErrorKind::WouldBlock => break,
                            Err(e) => {
                                self.callbacks.on_error(format!("UDP recv error: {e}"));
                                return;
                            }
                        }
                    }
                }
            }

            if !got_udp && Instant::now() >= rtc_deadline {
                if let Err(e) = self.rtc.handle_input(Input::Timeout(Instant::now())) {
                    self.callbacks.on_error(format!("Timeout input error: {e}"));
                    break;
                }
                match self.drain_until_timeout() {
                    Ok(t) => rtc_deadline = t,
                    Err(e) => {
                        self.callbacks.on_error(format!("Post-timeout drain error: {e}"));
                        break;
                    }
                }
            }
        }
    }

    fn flow_after_mutation(&mut self) -> Result<Instant, RtcError> {
        self.flush_outbound_channels()
    }
}
