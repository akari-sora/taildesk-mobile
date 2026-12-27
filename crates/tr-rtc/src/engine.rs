use mio::{Events, Interest, Poll, Token, Waker};
use std::net::{IpAddr, Ipv4Addr, SocketAddr};
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::sync::mpsc::{self, Receiver, Sender};
use std::sync::Arc;
use std::thread::{self, JoinHandle};
use std::time::{Duration, Instant};
use str0m::change::SdpPendingOffer;
use str0m::channel::{ChannelConfig, ChannelId, Reliability};
use str0m::format::{Codec, FormatParams};
use str0m::media::{Direction, Frequency, KeyframeRequestKind, MediaData, MediaKind, Mid};
use str0m::stats::PeerStats;
use str0m::net::{Protocol, Receive};
use str0m::{Candidate, Event, IceConnectionState, Input, Output, Rtc, RtcError};
use crate::alive::{CONNECT_WITHIN, HANDSHAKE_WITHIN, Liveness, Verdict};
use crate::pace::{MovePacer, Pace};
use tr_input::{InputGateway, MagnifyPhase, TextInputMode};
use tr_proto::control::{InboundHostMessage, parse_host_binary_message, parse_host_message};
use tr_proto::signaling::HostPlatform;
use tr_proto::video::{ParsedAccessUnit, VideoCodecKind};
use tr_proto::wire::{MouseButton, OP_MOUSE_MOVE};

const TOK_UDP: Token = Token(0);
const TOK_WAKE: Token = Token(1);

/// 缺一個聲音封包時，後面到了幾個就不再等它。掉的聲音不會重送；str0m 預設等 15 個，
/// 20 毫秒的缺口會變成 300 毫秒的停頓
const SOUND_REORDERING: usize = 2;

/// 丟幀引發的關鍵幀請求最短間隔。等關鍵幀的期間每一張進來的畫面都會想再要一次，
/// 不擋的話每張畫面都送一次 PLI 和 request-keyframe。300 ms 是自己取的值，還沒在真機上量過。
const KEYFRAME_REQUEST_MIN_INTERVAL: Duration = Duration::from_millis(300);

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum FrameGate {
    Deliver,
    DropAndRequestKeyframe,
}

/// 決定一張畫面要交給解碼器還是丟掉並要關鍵幀。
///
/// str0m 的 `contiguous == false` 只代表「這張之前有東西沒收到」，這張本身是完整的。
/// 所以參數集齊全的關鍵幀就算前面斷過也能直接解，不必丟掉再要一張。
fn gate_frame(awaiting_keyframe: &mut bool, contiguous: bool, decodable_alone: bool) -> FrameGate {
    if decodable_alone {
        *awaiting_keyframe = false;
        return FrameGate::Deliver;
    }
    if !contiguous {
        *awaiting_keyframe = true;
    }
    if *awaiting_keyframe {
        FrameGate::DropAndRequestKeyframe
    } else {
        FrameGate::Deliver
    }
}

fn keyframe_request_due(last_request_at: Option<Instant>, now: Instant) -> bool {
    match last_request_at {
        Some(at) => now.saturating_duration_since(at) >= KEYFRAME_REQUEST_MIN_INTERVAL,
        None => true,
    }
}

/// ICE 回報斷線之後再等多久才當成連線真的沒了。
///
/// str0m 的 `Disconnected` 可能自己恢復（網路短暫中斷、Wi-Fi 換到行動網路），所以不能一看到就收掉。
/// 5 秒是本專案自己取的值，還沒在真機和真實網路上量過。
pub const CONNECTION_LOST_GRACE: Duration = Duration::from_secs(5);

/// 多久回報一次連線統計
pub const STATS_INTERVAL: Duration = Duration::from_secs(1);

/// 卡幀看門狗第一次等多久沒有新畫面就要關鍵幀。數值和官方客戶端一樣（規格 11.5）。
pub const STALL_KEYFRAME_INTERVAL: Duration = Duration::from_millis(1500);

/// 卡幀看門狗退避的上限：連續要不到新畫面時，間隔每次加倍，最長到這裡。
/// 24 秒是本專案自己取的值（1.5 秒連續加倍四次），還沒量過。
pub const STALL_KEYFRAME_INTERVAL_CAP: Duration = Duration::from_secs(24);

/// 卡幀看門狗在第 `level` 次連續請求之後要等多久：1.5 秒乘以 2 的 `level` 次方，不超過上限
fn stall_interval(level: u32) -> Duration {
    let factor = 1u32.checked_shl(level).unwrap_or(u32::MAX);
    STALL_KEYFRAME_INTERVAL
        .checked_mul(factor)
        .map_or(STALL_KEYFRAME_INTERVAL_CAP, |d| d.min(STALL_KEYFRAME_INTERVAL_CAP))
}

/// `since` 是最後一次收下畫面或最後一次看門狗請求的時間
fn stall_request_due(since: Option<Instant>, level: u32, now: Instant) -> bool {
    match since {
        Some(at) => now.saturating_duration_since(at) >= stall_interval(level),
        None => false,
    }
}

/// 收下一張畫面之後的退避層級。
///
/// 差異幀代表畫面真的在動，層級歸零。關鍵幀多半只是在回我們剛才的請求：
/// 靜止畫面時主機可能只回這一張就又沒東西，這時歸零的話會變回每 1.5 秒要一次，所以層級不動。
fn stall_level_after_frame(level: u32, is_keyframe: bool) -> u32 {
    if is_keyframe { level } else { 0 }
}

/// ICE 斷線是不是已經超過寬限時間
fn connection_lost_due(disconnected_since: Option<Instant>, now: Instant) -> bool {
    match disconnected_since {
        Some(at) => now.saturating_duration_since(at) >= CONNECTION_LOST_GRACE,
        None => false,
    }
}

/// 工作階段為什麼結束。IO 執行緒結束前一定會用 `SessionCallbacks::on_session_ended` 回報一次。
///
/// 結束之後這個工作階段不能再用：重連是重新做一次 offer、開一個新的工作階段，
/// 舊的由上層去 DELETE（排程見 `tr_proto::reconnect`）。
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum SessionEndReason {
    /// 自己這邊要求關閉
    LocalShutdown,
    /// 連線沒了：主機安靜太久、ICE 斷線超過 `CONNECTION_LOST_GRACE`，或對方把連線關了
    ConnectionLost,
    /// 從來沒連上：多半是 UDP 被防火牆或 Tailscale 的規則擋住
    NeverConnected,
    /// App 回到前景，主機沒有動靜（見 `EngineCommand::CheckAlive`）。可以馬上重連，不用等
    NoAnswer,
    /// 引擎內部錯誤，帶錯誤訊息（同一段訊息也會先送到 `on_error`）
    EngineError(String),
}

impl SessionEndReason {
    /// 給 C 和 JNI 那一層用的整數：0 本地關閉、1 連線中斷、2 引擎錯誤、3 從來沒連上、4 回到前景時沒有回應
    pub fn code(&self) -> i32 {
        match self {
            SessionEndReason::LocalShutdown => 0,
            SessionEndReason::ConnectionLost => 1,
            SessionEndReason::EngineError(_) => 2,
            SessionEndReason::NeverConnected => 3,
            SessionEndReason::NoAnswer => 4,
        }
    }
}

pub enum EngineCommand {
    PointerMove { x: f32, y: f32 },
    MouseButton { down: bool, btn: MouseButton, x: f32, y: f32 },
    Wheel { dx: f32, dy: f32, pixel_units: bool, with_cursor: bool },
    Key { down: bool, repeat: bool, code: String },
    SetModifiers { mods: u8 },
    TextInput { text: String },
    /// 主機平台（`/api/status` 的 `platform`），決定文字輸入預設怎麼送
    SetHostPlatform { platform: HostPlatform },
    /// 使用者選的文字輸入模式；選過之後以它為準，不被主機平台蓋掉
    SetTextInputMode { mode: TextInputMode },
    SendWindowsSas,
    NotifyFirstFrameDecoded,
    RequestKeyframe,
    SendRawControlText { text: String },
    /// 雙指捏合，位置是目前的游標
    Magnify { phase: MagnifyPhase, amount: f32 },
    /// 放開所有還按著的滑鼠鍵和按鍵，工作階段照常（App 失去焦點、鍵盤被拔掉）
    ReleaseAllHeld,
    /// App 回到前景：主機要在 `alive::CHECK_WITHIN` 之內有動靜，不然就結束（`SessionEndReason::NoAnswer`）
    CheckAlive,
    /// 連線中途才要主機的聲音：做一份新的邀請，用 `SessionCallbacks::on_sound_offer` 交出去。已經有聲音就什麼都不做
    OfferSound,
    /// 主機對那份邀請的回答。之後聲音從 `SessionCallbacks::on_sound` 來
    AcceptSound { answer_sdp: String },
    ReleaseAllAndShutdown,
}

impl EngineCommand {
    /// 送給主機的輸入。連線安靜的時候不收：存著等恢復才送，只會按在早就變了的畫面上
    fn is_input(&self) -> bool {
        matches!(
            self,
            EngineCommand::PointerMove { .. }
                | EngineCommand::MouseButton { .. }
                | EngineCommand::Wheel { .. }
                | EngineCommand::Key { .. }
                | EngineCommand::TextInput { .. }
                | EngineCommand::Magnify { .. }
                | EngineCommand::SendWindowsSas
        )
    }
}

pub trait SessionCallbacks: Send + 'static {
    fn on_video_frame(&mut self, annexb: &[u8], au: &ParsedAccessUnit<'_>, pts_90khz: u64);
    fn on_host_message(&mut self, msg: InboundHostMessage);
    fn on_connection_state(&mut self, connected: bool);
    fn on_error(&mut self, reason: String);

    /// IO 執行緒開始跑之前呼叫一次。回呼想自己送命令（例如解碼失敗時要關鍵幀）就把它留著。
    fn on_started(&mut self, _commander: EngineCommander) {}

    /// IO 執行緒結束前呼叫一次，之後不會再有任何回呼
    fn on_session_ended(&mut self, _reason: SessionEndReason) {}

    /// 文字輸入裡有 `count` 個字元送不出去（按鍵模式下字元對不到按鍵）
    fn on_text_not_sent(&mut self, _count: u32) {}

    /// 大約每秒一次的連線統計
    fn on_stats(&mut self, _stats: SessionStats) {}

    /// 關鍵幀的 SPS 讀出來的畫面大小，第一次和每次改變時呼叫，在那一張的 `on_video_frame` 之前
    fn on_video_size(&mut self, _width: u32, _height: u32) {}

    /// `EngineCommand::OfferSound` 的結果：要送給主機的邀請（SDP）
    ///
    /// 空的代表主機的回答不能用，這條連線要不到聲音
    fn on_sound_offer(&mut self, _offer_sdp: String) {}

    /// 主機的聲音，一次一個 Opus 封包（48 kHz 立體聲，通常 20 毫秒）。邀請裡有要聲音才會來；掉的封包不會補
    fn on_sound(&mut self, _opus: &[u8]) {}
}

/// 一段時間裡的連線狀況。`None` 是還沒量到
#[derive(Debug, Clone, Copy, PartialEq, Default)]
pub struct SessionStats {
    /// 和主機來回一次的時間（ICE 的確認封包量的）
    pub round_trip: Option<Duration>,
    /// 收下的畫面，每秒幾張
    pub frames_per_second: f32,
    /// 影像流量，每秒幾個位元
    pub video_bits_per_second: f32,
    /// 掉的封包占多少，0 到 1
    pub loss: Option<f32>,
    /// 這個工作階段到現在向主機要了幾次關鍵幀
    pub keyframe_requests: u32,
}

/// 可以複製、可以跨執行緒的命令入口。IO 執行緒結束之後送出去的命令會被安靜地丟掉。
#[derive(Clone)]
pub struct EngineCommander {
    cmd_tx: Sender<EngineCommand>,
    waker: Arc<Waker>,
}

impl EngineCommander {
    pub fn send(&self, cmd: EngineCommand) {
        if self.cmd_tx.send(cmd).is_ok() {
            let _ = self.waker.wake();
        }
    }
}

pub struct PreparedRtcSession {
    rtc: Rtc,
    pending_offer: SdpPendingOffer,
    socket: mio::net::UdpSocket,
    primary_local_ip: IpAddr,
    ch_input_id: ChannelId,
    ch_mouse_id: ChannelId,
    video_mid: Mid,
    has_sound: bool,
    pub offer_sdp: String,
    /// M0 煙測開關：若為 true，即使收到首幀關鍵幀或外部通知也不自動送出 video-ready
    pub hold_video_ready: bool,
    /// 主機平台，不知道就維持 `Unknown`（文字照舊用 JSON `text` 送）
    pub host_platform: HostPlatform,
    /// 使用者選的文字輸入模式；`None` 是沒選過，依主機平台決定
    pub text_input_mode: Option<TextInputMode>,
}

pub struct RunningRtcHandle {
    commander: EngineCommander,
    join: Option<JoinHandle<()>>,
}

impl RunningRtcHandle {
    pub fn send_cmd(&self, cmd: EngineCommand) {
        self.commander.send(cmd);
    }

    /// 另外拿一個命令入口，可以交給別的執行緒
    pub fn commander(&self) -> EngineCommander {
        self.commander.clone()
    }

    /// 要求關閉並等 IO 執行緒結束。從 IO 執行緒自己的回呼裡呼叫時只送出要求、不等（等自己會卡死）。
    pub fn shutdown(mut self) {
        self.send_cmd(EngineCommand::ReleaseAllAndShutdown);
        if let Some(j) = self.join.take()
            && j.thread().id() != thread::current().id()
        {
            let _ = j.join();
        }
    }
}

impl Drop for RunningRtcHandle {
    /// 沒呼叫 `shutdown` 就丟掉時也要讓 IO 執行緒收掉，不然它會一直跑下去。這裡不等它結束。
    fn drop(&mut self) {
        if self.join.is_some() {
            self.commander.send(EngineCommand::ReleaseAllAndShutdown);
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
        crate::net_probe::enlarge_receive_buffer(&socket);
        let now = Instant::now();
        let crypto = Arc::new(str0m::crypto::from_feature_flags());

        let mut cfg = Rtc::builder()
            .set_rtp_mode(false)
            .set_stats_interval(Some(STATS_INTERVAL))
            .set_crypto_provider(crypto)
            .set_reordering_size_audio(SOUND_REORDERING)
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
            // 一定要先備好：連線中途才開聲音時不能再加編碼。邀請裡沒有聲音那一段的話，這個不會寫出去。
            // 和官方網頁端一樣講明要立體聲；其餘是 str0m 自己的 `enable_opus`
            let format = FormatParams {
                min_p_time: Some(10),
                use_inband_fec: Some(true),
                stereo: Some(true),
                ..Default::default()
            };
            codecs.add_config(111.into(), None, Codec::Opus, Frequency::FORTY_EIGHT_KHZ, Some(2), format);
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
            has_sound: enable_audio,
            offer_sdp,
            hold_video_ready: false,
            host_platform: HostPlatform::Unknown,
            text_input_mode: None,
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
        let commander = EngineCommander { cmd_tx, waker };
        let thread_commander = commander.clone();
        let mut gateway = InputGateway::new();
        gateway.set_host_platform(self.host_platform);
        if let Some(mode) = self.text_input_mode {
            gateway.set_text_input_mode(mode);
        }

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
                    has_sound: self.has_sound,
                    wants_sound: false,
                    pending_sound: None,
                    input_open: false,
                    mouse_open: false,
                    awaiting_keyframe: true,
                    keyframe_requests: 0,
                    sent_video_ready: false,
                    pending_video_ready: false,
                    hold_video_ready: hold_vr,
                    stall_since: None,
                    stall_level: 0,
                    last_keyframe_request_at: None,
                    ever_connected: false,
                    started_at: Instant::now(),
                    heard_host: false,
                    alive: Liveness::default(),
                    reported_connected: false,
                    disconnected_since: None,
                    video_size: None,
                    move_pacer: MovePacer::default(),
                    move_due: None,
                    traffic: Traffic { since: Instant::now(), frames: 0, bytes: 0 },
                    gateway,
                    callbacks,
                };
                crate::threads::raise_priority();
                runner.callbacks.on_started(thread_commander);
                // 回呼裡 panic 的話也要把結束原因報出去，不能讓執行緒悄悄消失
                let reason = match catch_unwind(AssertUnwindSafe(|| runner.run(&mut poll, cmd_rx))) {
                    Ok(reason) => reason,
                    Err(_) => SessionEndReason::EngineError("IO thread panicked".to_string()),
                };
                if let SessionEndReason::EngineError(msg) = &reason {
                    runner.callbacks.on_error(msg.clone());
                }
                runner.callbacks.on_session_ended(reason);
            })
            .map_err(|e| format!("spawn io thread failed: {e}"))?;

        Ok(RunningRtcHandle {
            commander,
            join: Some(join),
        })
    }
}

/// 上次回報統計以來收到多少影像
struct Traffic {
    since: Instant,
    frames: u32,
    bytes: u64,
}

struct IoLoopRunner<C: SessionCallbacks> {
    rtc: Rtc,
    socket: mio::net::UdpSocket,
    primary_local_ip: IpAddr,
    ch_input_id: ChannelId,
    ch_mouse_id: ChannelId,
    video_mid: Mid,
    has_sound: bool,
    /// 要聲音，還沒去談
    wants_sound: bool,
    /// 等主機回答的那一份聲音邀請
    pending_sound: Option<SdpPendingOffer>,
    input_open: bool,
    mouse_open: bool,
    awaiting_keyframe: bool,
    keyframe_requests: u32,
    sent_video_ready: bool,
    pending_video_ready: bool,
    hold_video_ready: bool,
    /// 卡幀看門狗的起算點：最後一次收下畫面或最後一次看門狗請求的時間。收到第一張畫面之前是 `None`
    stall_since: Option<Instant>,
    /// 看門狗已經連續請求幾次（決定下一次等多久）
    stall_level: u32,
    last_keyframe_request_at: Option<Instant>,
    /// 有沒有連上過（`Event::Connected` 只會來一次）
    ever_connected: bool,
    started_at: Instant,
    /// 收過主機的封包沒有
    heard_host: bool,
    alive: Liveness,
    /// 上一次回報給 App 的連線狀態；ICE 和「多久沒封包」各自會說，同一件事只報一次
    reported_connected: bool,
    /// ICE 從什麼時候開始回報斷線；恢復就清掉
    disconnected_since: Option<Instant>,
    /// 最後一次回報出去的畫面大小
    video_size: Option<(u32, u32)>,
    move_pacer: MovePacer,
    /// 有移動在等節奏：最晚這時要醒來送
    move_due: Option<Instant>,
    traffic: Traffic,
    gateway: InputGateway,
    callbacks: C,
}

impl<C: SessionCallbacks> IoLoopRunner<C> {
    /// str0m 0.26.0 核心鐵律：每次狀態修改後立刻將 poll_output() 抽乾直到 Output::Timeout
    fn drain_until_timeout(&mut self) -> Result<Instant, RtcError> {
        loop {
            let (next_deadline, need_keyframe) = self.drain_once()?;
            // 要關鍵幀會改動 Rtc 的狀態，所以送出請求後要再抽乾一輪；被節流擋下就不用
            if need_keyframe && keyframe_request_due(self.last_keyframe_request_at, Instant::now()) {
                self.trigger_keyframe_request()?;
                continue;
            }
            return Ok(next_deadline);
        }
    }

    /// 抽乾一輪 poll_output()。回傳下一次逾時時間，以及這一輪有沒有丟掉畫面、需要關鍵幀
    fn drain_once(&mut self) -> Result<(Instant, bool), RtcError> {
        let mut need_pli_after_drain = false;
        let next_deadline = loop {
            match self.rtc.poll_output()? {
                Output::Timeout(t) => break t,
                Output::Transmit(tx) => {
                    let _ = self.socket.send_to(&tx.contents, tx.destination);
                }
                Output::Event(ev) => match ev {
                    Event::Connected => {
                        self.ever_connected = true;
                        self.disconnected_since = None;
                        self.report_connected(true);
                    }
                    Event::IceConnectionStateChange(state) => {
                        if matches!(state, IceConnectionState::Disconnected) {
                            // 只在剛斷的那一下回報並開始算寬限時間
                            if self.disconnected_since.is_none() {
                                self.disconnected_since = Some(Instant::now());
                                self.report_connected(false);
                            }
                        } else if state.is_connected() && self.disconnected_since.take().is_some() {
                            // 寬限時間內自己恢復了。還沒連上過的話等 `Event::Connected` 再報
                            if self.ever_connected {
                                self.report_connected(true);
                            }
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
                        // v2.4.0 host 送 binary control frames；舊 host 送 JSON/plain text。兩邊都收。
                        if d.binary {
                            self.callbacks
                                .on_host_message(parse_host_binary_message(&d.data));
                        } else if let Ok(txt) = std::str::from_utf8(&d.data) {
                            self.callbacks.on_host_message(parse_host_message(txt));
                        }
                    }
                    Event::MediaData(media) => {
                        need_pli_after_drain |= self.handle_inbound_media(&media);
                    }
                    Event::PeerStats(stats) => self.report_stats(&stats),
                    _ => {}
                },
            }
        };

        Ok((next_deadline, need_pli_after_drain))
    }

    /// 還沒連上時最晚等到什麼時候；連上過就不限
    fn connect_deadline(&self) -> Option<Instant> {
        let limit = if self.heard_host { HANDSHAKE_WITHIN } else { CONNECT_WITHIN };
        (!self.ever_connected).then_some(self.started_at + limit)
    }

    fn report_connected(&mut self, connected: bool) {
        // 還沒連上過就斷線也要報，所以第一次的 false 照送
        if connected && self.reported_connected {
            return;
        }
        self.reported_connected = connected;
        self.callbacks.on_connection_state(connected);
    }

    /// 收到主機的封包
    fn note_packet(&mut self, now: Instant) {
        self.heard_host = true;
        if self.alive.packet(now) {
            // 安靜的那段時間主機沒看到「放開」，按著的東西先放掉
            self.gateway.release_all_held();
            if self.disconnected_since.is_none() {
                self.report_connected(true);
            }
        }
    }

    /// 回傳 true 代表這張畫面被丟掉（前面斷過，或還在等關鍵幀），需要請求關鍵幀
    fn handle_inbound_media(&mut self, media: &MediaData) -> bool {
        let codec_kind = match media.params.spec().codec {
            Codec::H265 => VideoCodecKind::Hevc,
            Codec::H264 => VideoCodecKind::H264,
            Codec::Opus => {
                self.callbacks.on_sound(&media.data);
                return false;
            }
            _ => return false,
        };

        self.traffic.frames += 1;
        self.traffic.bytes += media.data.len() as u64;
        let au = ParsedAccessUnit::parse(&media.data, codec_kind);
        let decodable_alone = au.is_keyframe && au.has_complete_param_sets();
        if gate_frame(&mut self.awaiting_keyframe, media.contiguous, decodable_alone)
            == FrameGate::DropAndRequestKeyframe
        {
            return true;
        }

        let now = Instant::now();
        self.alive.picture(now);
        self.stall_since = Some(now);
        self.stall_level = stall_level_after_frame(self.stall_level, au.is_keyframe);
        if au.is_keyframe
            && let Some(size) = au.dimensions()
            && self.video_size != Some(size)
        {
            self.video_size = Some(size);
            self.callbacks.on_video_size(size.0, size.1);
        }
        let pts_90khz = media.time.numer();
        self.callbacks.on_video_frame(&media.data, &au, pts_90khz);
        false
    }

    fn report_stats(&mut self, stats: &PeerStats) {
        let now = Instant::now();
        let seconds = now.saturating_duration_since(self.traffic.since).as_secs_f32();
        if seconds <= 0.0 {
            return;
        }
        let traffic = std::mem::replace(&mut self.traffic, Traffic { since: now, frames: 0, bytes: 0 });
        self.callbacks.on_stats(SessionStats {
            round_trip: stats
                .selected_candidate_pair
                .as_ref()
                .and_then(|pair| pair.current_round_trip_time)
                .or(stats.rtt),
            frames_per_second: traffic.frames as f32 / seconds,
            video_bits_per_second: traffic.bytes as f32 * 8.0 / seconds,
            loss: stats.ingress_loss_fraction,
            keyframe_requests: self.keyframe_requests,
        });
    }

    /// 在同一條連線上多要一條聲音，畫面不中斷
    fn offer_sound(&mut self) {
        if self.has_sound || self.pending_sound.is_some() {
            return;
        }
        let mut change = self.rtc.sdp_api();
        change.add_media(MediaKind::Audio, Direction::RecvOnly, None, None, None);
        if let Some((offer, pending)) = change.apply() {
            self.pending_sound = Some(pending);
            self.callbacks.on_sound_offer(offer.to_sdp_string());
        }
    }

    /// 空的回答代表不要了，放掉這一次的邀請，之後可以再要一次。讀不懂或對不上的回答也放掉，
    /// 再用空的邀請告訴上層這條連線要不到聲音。畫面和輸入都不受影響
    fn accept_sound(&mut self, answer_sdp: &str) {
        let Some(pending) = self.pending_sound.take() else { return };
        if answer_sdp.is_empty() {
            return;
        }
        self.has_sound = str0m::change::SdpAnswer::from_sdp_string(answer_sdp)
            .is_ok_and(|answer| self.rtc.sdp_api().accept_answer(pending, answer).is_ok());
        if !self.has_sound {
            self.callbacks.on_sound_offer(String::new());
        }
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
        self.last_keyframe_request_at = Some(Instant::now());
        self.keyframe_requests = self.keyframe_requests.saturating_add(1);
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

    /// 還沒被對方確認的位元組數。通道不在就當成滿的
    fn unacknowledged(&mut self, id: ChannelId) -> usize {
        self.rtc.channel(id).map_or(usize::MAX, |mut c| c.buffered_amount())
    }

    /// 現在能不能送一次移動；要等時間的話記下來，IO 迴圈到時會醒
    fn may_send_move(&mut self, on_input_channel: bool, now: Instant) -> bool {
        let input = self.unacknowledged(self.ch_input_id);
        let moves = if on_input_channel { input } else { self.unacknowledged(self.ch_mouse_id) };
        match self.move_pacer.check(now, moves, input) {
            Pace::Send => true,
            Pace::At(at) => {
                self.move_due = Some(at);
                false
            }
            Pace::WhenAcknowledged => false,
        }
    }

    /// 單筆寫入 SCTP 通道：每寫成功一筆 Ok(true) 立刻 drain_until_timeout()；遇到 Ok(false) 留在佇列頭部等下次 SACK
    fn flush_outbound_channels(&mut self) -> Result<Instant, RtcError> {
        let mut next_deadline = self.drain_until_timeout()?;
        let now = Instant::now();
        self.move_due = None;

        if self.input_open {
            while let Some(front) = self.gateway.reliable_queue.front() {
                // 拖曳中的移動走可靠通道。後面沒有別的東西在等時照節奏送，還在佇列裡的會被新位置蓋掉；
                // 後面有點擊或按鍵就馬上送，順序不能亂也不能讓它們等
                let is_move = front.is_binary && front.bytes.first() == Some(&OP_MOUSE_MOVE);
                if is_move && self.gateway.reliable_queue.len() == 1 && !self.may_send_move(true, now) {
                    return Ok(next_deadline);
                }
                let Some(front) = self.gateway.reliable_queue.front() else { break };
                let accepted = match self.rtc.channel(self.ch_input_id) {
                    Some(mut ch) => ch.write(front.is_binary, &front.bytes)?,
                    None => false,
                };
                if accepted {
                    if is_move {
                        self.move_pacer.sent(now);
                    }
                    self.gateway.reliable_queue.pop_front();
                    next_deadline = self.drain_until_timeout()?;
                } else {
                    // SCTP 傳送緩衝已滿，保留在佇列前端等待 SACK
                    break;
                }
            }
        }

        if self.mouse_open
            && self.input_open
            && self.gateway.reliable_queue.is_empty()
            && let Some(pkt) = self.gateway.unreliable_move_slot
            && self.may_send_move(false, now)
        {
            let accepted = match self.rtc.channel(self.ch_mouse_id) {
                Some(mut ch) => ch.write(true, &pkt)?,
                None => false,
            };
            if accepted {
                self.move_pacer.sent(now);
                self.gateway.unreliable_move_slot = None;
                next_deadline = self.drain_until_timeout()?;
            }
        }

        Ok(next_deadline)
    }

    fn run(&mut self, poll: &mut Poll, cmd_rx: Receiver<EngineCommand>) -> SessionEndReason {
        let mut events = Events::with_capacity(32);
        let mut udp_buf = [0u8; 2048];
        let local_port = self.socket.local_addr().map(|a| a.port()).unwrap_or(0);
        let mut shutting_down = false;

        if let Err(e) = self.drain_until_timeout() {
            return SessionEndReason::EngineError(format!("Initial poll error: {e}"));
        }

        while self.rtc.is_alive() {
            let now = Instant::now();

            // 1. 處理上層 UI 命令（只推進 InputGateway 佇列，不直接批量寫入 str0m）
            while let Ok(cmd) = cmd_rx.try_recv() {
                if self.alive.is_quiet() && cmd.is_input() {
                    continue;
                }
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
                        let unsent = self.gateway.on_text_input(&text);
                        if unsent > 0 {
                            self.callbacks.on_text_not_sent(unsent);
                        }
                    }
                    EngineCommand::SetHostPlatform { platform } => {
                        self.gateway.set_host_platform(platform);
                    }
                    EngineCommand::SetTextInputMode { mode } => {
                        self.gateway.set_text_input_mode(mode);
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
                            return SessionEndReason::EngineError(format!("PLI error: {e}"));
                        }
                        // 這裡不取截止時間：下面第 2 步的 flush 一定會重新抽乾並算出最新的
                        let _ = self.drain_until_timeout();
                    }
                    EngineCommand::SendRawControlText { text } => {
                        self.gateway.reliable_queue.push_back(tr_input::ReliablePacket {
                            is_binary: false,
                            bytes: text.into_bytes(),
                        });
                    }
                    EngineCommand::Magnify { phase, amount } => {
                        self.gateway.on_magnify(phase, amount);
                    }
                    EngineCommand::ReleaseAllHeld => {
                        self.gateway.release_all_held();
                    }
                    EngineCommand::CheckAlive => {
                        // App 停在背景時積下來的封包是舊的，先讀完，之後到的才算
                        if let Err(e) = self.read_socket(&mut udp_buf, local_port, false) {
                            return SessionEndReason::EngineError(e);
                        }
                        self.alive.check(Instant::now());
                    }
                    // 兩個都改動 Rtc 的狀態；下面第 2 步的 flush 會重新抽乾
                    EngineCommand::OfferSound => self.wants_sound = true,
                    EngineCommand::AcceptSound { answer_sdp } => self.accept_sound(&answer_sdp),
                    EngineCommand::ReleaseAllAndShutdown => {
                        self.gateway.release_all_held();
                        shutting_down = true;
                    }
                }
            }

            // 還沒連上就先記著：第一份邀請和回答都還沒用完，這時不能再談一次
            if self.wants_sound && self.ever_connected {
                self.wants_sound = false;
                self.offer_sound();
            }

            // 2. 推進滾輪合併與停手補送計時器，並逐筆單步寫入 SCTP
            self.gateway.poll_timers(now);
            let mut rtc_deadline = match self.flush_outbound_channels() {
                Ok(t) => t,
                Err(e) => {
                    return SessionEndReason::EngineError(format!("Channel flush error: {e}"));
                }
            };

            if shutting_down {
                self.rtc.disconnect();
                let _ = self.drain_until_timeout();
                return SessionEndReason::LocalShutdown;
            }

            // 3a. 連線沒了：主機安靜太久、ICE 斷線超過寬限時間，或一直沒連上。乾淨地收掉這個迴圈
            let ended = match self.alive.verdict(now) {
                Verdict::Lost => Some(SessionEndReason::ConnectionLost),
                Verdict::NoAnswer => Some(SessionEndReason::NoAnswer),
                Verdict::WentQuiet => {
                    self.gateway.drop_unsent();
                    self.report_connected(false);
                    None
                }
                Verdict::Fine if connection_lost_due(self.disconnected_since, now) => {
                    Some(SessionEndReason::ConnectionLost)
                }
                Verdict::Fine if self.connect_deadline().is_some_and(|at| now >= at) => {
                    // 聽得到主機、只是握手做不完，那是線路太差，不是被擋住
                    Some(if self.heard_host { SessionEndReason::ConnectionLost } else { SessionEndReason::NeverConnected })
                }
                Verdict::Fine => None,
            };
            if let Some(reason) = ended {
                self.rtc.disconnect();
                let _ = self.drain_until_timeout();
                return reason;
            }

            // 3b. 卡幀看門狗：太久沒有新畫面就雙路請求關鍵幀，連續要不到時間隔加倍（見 stall_interval）。
            //     ICE 斷線期間不請求，送了也到不了
            if self.disconnected_since.is_none()
                && !self.alive.is_quiet()
                && stall_request_due(self.stall_since, self.stall_level, now)
            {
                self.stall_since = Some(now);
                self.stall_level = self.stall_level.saturating_add(1);
                let _ = self.trigger_keyframe_request();
                if let Ok(t) = self.flow_after_mutation() {
                    rtc_deadline = t;
                }
            }

            // 4. 計算最近一次喚醒時間 (str0m Timeout、InputGateway 計時器、斷線寬限、卡幀看門狗)
            let mut effective_deadline = match self.gateway.next_timer_deadline() {
                Some(gt) => rtc_deadline.min(gt),
                None => rtc_deadline,
            };
            if let Some(at) = self.move_due {
                effective_deadline = effective_deadline.min(at);
            }
            if let Some(at) = self.alive.deadline() {
                effective_deadline = effective_deadline.min(at);
            }
            if let Some(at) = self.connect_deadline() {
                effective_deadline = effective_deadline.min(at);
            }
            if let Some(at) = self.disconnected_since {
                effective_deadline = effective_deadline.min(at + CONNECTION_LOST_GRACE);
            } else if self.alive.is_quiet() {
                // 安靜期間不要關鍵幀，看門狗不用叫醒
            } else if let Some(at) = self.stall_since {
                effective_deadline = effective_deadline.min(at + stall_interval(self.stall_level));
            }
            let wait_dur = effective_deadline.saturating_duration_since(Instant::now());

            if wait_dur.is_zero() {
                if let Err(e) = self.rtc.handle_input(Input::Timeout(Instant::now())) {
                    return SessionEndReason::EngineError(format!("Timeout handle error: {e}"));
                }
                if let Err(e) = self.drain_until_timeout() {
                    return SessionEndReason::EngineError(format!("Poll error: {e}"));
                }
                continue;
            }

            // 5. 核心休眠等待 UDP 封包或 Waker 0ms 觸控喚醒
            if let Err(e) = poll.poll(&mut events, Some(wait_dur)) {
                if e.kind() == std::io::ErrorKind::Interrupted {
                    continue;
                }
                return SessionEndReason::EngineError(format!("mio poll error: {e}"));
            }

            let mut got_udp = false;
            if events.iter().any(|ev| ev.token() == TOK_UDP) {
                match self.read_socket(&mut udp_buf, local_port, true) {
                    Ok(Some(deadline)) => {
                        got_udp = true;
                        rtc_deadline = deadline;
                    }
                    Ok(None) => {}
                    Err(e) => return SessionEndReason::EngineError(e),
                }
            }

            if !got_udp && Instant::now() >= rtc_deadline {
                if let Err(e) = self.rtc.handle_input(Input::Timeout(Instant::now())) {
                    return SessionEndReason::EngineError(format!("Timeout input error: {e}"));
                }
                if let Err(e) = self.drain_until_timeout() {
                    return SessionEndReason::EngineError(format!("Post-timeout drain error: {e}"));
                }
            }
        }

        // 不是自己關的而 Rtc 已經不在了：對方把連線關掉
        SessionEndReason::ConnectionLost
    }

    /// 把 socket 裡的封包讀完，每一包都單步餵給 str0m。回傳下一次逾時時間；沒讀到封包是 `None`。
    /// `fresh` 是 false 時這些封包不算主機的動靜
    fn read_socket(&mut self, buffer: &mut [u8], local_port: u16, fresh: bool) -> Result<Option<Instant>, String> {
        let recv_time = Instant::now();
        let mut deadline = None;
        loop {
            let (n, src_addr) = match self.socket.recv_from(buffer) {
                Ok(received) => received,
                Err(e) if e.kind() == std::io::ErrorKind::WouldBlock => return Ok(deadline),
                Err(e) => return Err(format!("UDP recv error: {e}")),
            };
            let dst_ip = match self.socket.local_addr() {
                Ok(a) if !a.ip().is_unspecified() => a.ip(),
                _ => self.primary_local_ip,
            };
            let dst_addr = SocketAddr::new(dst_ip, local_port);
            let Ok(packet) = Receive::new(Protocol::Udp, src_addr, dst_addr, &buffer[..n]) else { continue };
            let input = Input::Receive(recv_time, packet);
            if fresh && self.rtc.accepts(&input) {
                self.note_packet(recv_time);
            }
            // 單步鐵律：每餵一包 UDP，立刻把 poll_output 抽乾！
            self.rtc.handle_input(input).map_err(|e| format!("Receive error: {e}"))?;
            deadline = Some(self.drain_until_timeout().map_err(|e| format!("Drain error: {e}"))?);
        }
    }

    fn flow_after_mutation(&mut self) -> Result<Instant, RtcError> {
        self.flush_outbound_channels()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn complete_keyframe_after_a_gap_is_delivered() {
        let mut awaiting = false;
        assert_eq!(gate_frame(&mut awaiting, false, true), FrameGate::Deliver);
        assert!(!awaiting);
    }

    #[test]
    fn delta_frame_after_a_gap_is_dropped_until_a_keyframe() {
        let mut awaiting = false;
        assert_eq!(gate_frame(&mut awaiting, false, false), FrameGate::DropAndRequestKeyframe);
        assert!(awaiting);
        // 後面接得上的差異幀一樣不能解，還是丟
        assert_eq!(gate_frame(&mut awaiting, true, false), FrameGate::DropAndRequestKeyframe);
        assert!(awaiting);
        assert_eq!(gate_frame(&mut awaiting, true, true), FrameGate::Deliver);
        assert!(!awaiting);
        assert_eq!(gate_frame(&mut awaiting, true, false), FrameGate::Deliver);
    }

    #[test]
    fn session_start_waits_for_the_first_keyframe() {
        let mut awaiting = true;
        assert_eq!(gate_frame(&mut awaiting, true, false), FrameGate::DropAndRequestKeyframe);
        assert_eq!(gate_frame(&mut awaiting, true, true), FrameGate::Deliver);
    }

    #[test]
    fn keyframe_requests_are_spaced_out() {
        let t0 = Instant::now();
        assert!(keyframe_request_due(None, t0));
        assert!(!keyframe_request_due(Some(t0), t0));
        assert!(!keyframe_request_due(
            Some(t0),
            t0 + KEYFRAME_REQUEST_MIN_INTERVAL - Duration::from_millis(1)
        ));
        assert!(keyframe_request_due(Some(t0), t0 + KEYFRAME_REQUEST_MIN_INTERVAL));
    }

    #[test]
    fn stall_interval_doubles_from_the_base_up_to_the_cap() {
        let ms = |level| stall_interval(level).as_millis();
        assert_eq!(ms(0), 1_500);
        assert_eq!(ms(1), 3_000);
        assert_eq!(ms(2), 6_000);
        assert_eq!(ms(3), 12_000);
        assert_eq!(ms(4), 24_000);
        assert_eq!(ms(5), 24_000);
        // 很大的層級不能溢位或 panic
        assert_eq!(ms(31), 24_000);
        assert_eq!(ms(32), 24_000);
        assert_eq!(ms(u32::MAX), 24_000);
        assert_eq!(stall_interval(0), STALL_KEYFRAME_INTERVAL);
        assert_eq!(stall_interval(u32::MAX), STALL_KEYFRAME_INTERVAL_CAP);
    }

    #[test]
    fn stall_watchdog_waits_for_a_first_frame_and_for_the_current_interval() {
        let t0 = Instant::now();
        // 還沒收過畫面時看門狗不動作（那段時間由等關鍵幀的邏輯負責）
        assert!(!stall_request_due(None, 0, t0 + Duration::from_secs(60)));
        assert!(!stall_request_due(Some(t0), 0, t0 + Duration::from_millis(1_499)));
        assert!(stall_request_due(Some(t0), 0, t0 + Duration::from_millis(1_500)));
        assert!(!stall_request_due(Some(t0), 2, t0 + Duration::from_millis(5_999)));
        assert!(stall_request_due(Some(t0), 2, t0 + Duration::from_millis(6_000)));
        // 時鐘倒退時不觸發
        assert!(!stall_request_due(Some(t0 + Duration::from_secs(1)), 0, t0));
    }

    #[test]
    fn stall_level_resets_on_a_delta_frame_but_not_on_a_keyframe() {
        assert_eq!(stall_level_after_frame(3, false), 0);
        assert_eq!(stall_level_after_frame(3, true), 3);
        assert_eq!(stall_level_after_frame(0, true), 0);
    }

    #[test]
    fn connection_is_lost_only_after_the_grace_period() {
        let t0 = Instant::now();
        assert!(!connection_lost_due(None, t0 + Duration::from_secs(3600)));
        assert!(!connection_lost_due(Some(t0), t0));
        assert!(!connection_lost_due(
            Some(t0),
            t0 + CONNECTION_LOST_GRACE - Duration::from_millis(1)
        ));
        assert!(connection_lost_due(Some(t0), t0 + CONNECTION_LOST_GRACE));
    }

    #[test]
    fn end_reason_codes_are_stable() {
        assert_eq!(SessionEndReason::LocalShutdown.code(), 0);
        assert_eq!(SessionEndReason::ConnectionLost.code(), 1);
        assert_eq!(SessionEndReason::EngineError("x".to_string()).code(), 2);
        assert_eq!(SessionEndReason::NeverConnected.code(), 3);
        assert_eq!(SessionEndReason::NoAnswer.code(), 4);
    }

    #[derive(Debug, PartialEq)]
    enum Seen {
        Started,
        Connection(bool),
        Error(String),
        TextNotSent(u32),
        Ended(SessionEndReason),
    }

    struct Recorder {
        tx: Sender<Seen>,
        commander_tx: Sender<EngineCommander>,
    }

    impl SessionCallbacks for Recorder {
        fn on_video_frame(&mut self, _annexb: &[u8], _au: &ParsedAccessUnit<'_>, _pts_90khz: u64) {}
        fn on_host_message(&mut self, _msg: InboundHostMessage) {}
        fn on_connection_state(&mut self, connected: bool) {
            let _ = self.tx.send(Seen::Connection(connected));
        }
        fn on_error(&mut self, reason: String) {
            let _ = self.tx.send(Seen::Error(reason));
        }
        fn on_started(&mut self, commander: EngineCommander) {
            let _ = self.commander_tx.send(commander);
            let _ = self.tx.send(Seen::Started);
        }
        fn on_session_ended(&mut self, reason: SessionEndReason) {
            let _ = self.tx.send(Seen::Ended(reason));
        }
        fn on_text_not_sent(&mut self, count: u32) {
            let _ = self.tx.send(Seen::TextNotSent(count));
        }
    }

    /// 只綁本機回送位址，不連任何主機
    fn loopback_session() -> PreparedRtcSession {
        let socket = mio::net::UdpSocket::bind("127.0.0.1:0".parse().unwrap()).unwrap();
        let addr = socket.local_addr().unwrap();
        PreparedRtcSession::create(socket, &[addr], None, false).unwrap()
    }

    /// 一張 150 KB 的關鍵幀在執行緒忙的時候一口氣送到，一個封包都不能掉。系統原本的大小只放得下大約 90 個
    #[test]
    fn a_big_picture_fits_into_the_socket_while_the_thread_is_busy() {
        const PACKETS: usize = 130;
        let socket = std::net::UdpSocket::bind("127.0.0.1:0").unwrap();
        socket.set_nonblocking(true).unwrap();
        let addr = socket.local_addr().unwrap();
        // 同一個 socket 的另一個入口，工作階段拿走原本那個之後還能讀
        let reader = socket.try_clone().unwrap();
        let _session =
            PreparedRtcSession::create(mio::net::UdpSocket::from_std(socket), &[addr], None, false).unwrap();
        let host = std::net::UdpSocket::bind("127.0.0.1:0").unwrap();
        for _ in 0..PACKETS {
            host.send_to(&[0x5A; 1200], addr).unwrap();
        }
        let mut buffer = [0u8; 2048];
        let arrived = std::iter::from_fn(|| reader.recv(&mut buffer).ok()).count();
        assert_eq!(arrived, PACKETS);
    }

    /// 用另一個本機的 str0m 實例產生語法正確的 answer。它沒有候選位址，所以連線永遠不會建立
    fn local_answer(offer_sdp: &str) -> String {
        let mut peer = Rtc::builder()
            .set_crypto_provider(Arc::new(str0m::crypto::from_feature_flags()))
            .build(Instant::now());
        let offer = str0m::change::SdpOffer::from_sdp_string(offer_sdp).unwrap();
        peer.sdp_api().accept_offer(offer).unwrap().to_sdp_string()
    }

    struct Started {
        handle: RunningRtcHandle,
        seen: Receiver<Seen>,
        commander: EngineCommander,
    }

    fn start(prepared: PreparedRtcSession) -> Started {
        let answer = local_answer(&prepared.offer_sdp);
        let (tx, seen) = mpsc::channel();
        let (commander_tx, commander_rx) = mpsc::channel();
        let handle = prepared
            .start_with_answer(&answer, Recorder { tx, commander_tx })
            .unwrap();
        let wait = Duration::from_secs(10);
        assert_eq!(seen.recv_timeout(wait).unwrap(), Seen::Started);
        let commander = commander_rx.recv_timeout(wait).unwrap();
        Started { handle, seen, commander }
    }

    #[test]
    fn a_bad_answer_is_refused_without_starting_a_thread() {
        let prepared = loopback_session();
        let (tx, seen) = mpsc::channel();
        let (commander_tx, _commander_rx) = mpsc::channel();
        let result = prepared.start_with_answer("not sdp", Recorder { tx, commander_tx });
        assert!(result.is_err());
        // 回呼已經被丟掉，沒有任何事件
        assert!(seen.recv().is_err());
    }

    #[test]
    fn shutdown_reports_a_local_end_exactly_once() {
        let started = start(loopback_session());
        started.handle.shutdown();
        // shutdown 會等 IO 執行緒結束，所以事件已經都在佇列裡
        let rest: Vec<Seen> = started.seen.try_iter().collect();
        assert_eq!(rest, vec![Seen::Ended(SessionEndReason::LocalShutdown)]);
        // 結束之後再送命令不會 panic，也不會有反應
        started.commander.send(EngineCommand::RequestKeyframe);
        assert!(started.seen.recv().is_err());
    }

    #[test]
    fn dropping_the_handle_also_ends_the_io_thread() {
        let started = start(loopback_session());
        drop(started.handle);
        assert_eq!(
            started.seen.recv_timeout(Duration::from_secs(10)).unwrap(),
            Seen::Ended(SessionEndReason::LocalShutdown)
        );
    }

    #[test]
    fn unsent_text_on_a_linux_host_reaches_the_callback() {
        let mut prepared = loopback_session();
        prepared.host_platform = HostPlatform::Linux;
        let started = start(prepared);
        // 兩個中文字送不出去，"ok" 會變成按鍵
        started.commander.send(EngineCommand::TextInput { text: "ok測試".to_string() });
        assert_eq!(
            started.seen.recv_timeout(Duration::from_secs(10)).unwrap(),
            Seen::TextNotSent(2)
        );
        // 執行中改回會處理 text 的平台之後就不再回報
        started.handle.send_cmd(EngineCommand::SetHostPlatform { platform: HostPlatform::Windows });
        started.handle.send_cmd(EngineCommand::TextInput { text: "測試".to_string() });
        started.handle.shutdown();
        let rest: Vec<Seen> = started.seen.try_iter().collect();
        assert_eq!(rest, vec![Seen::Ended(SessionEndReason::LocalShutdown)]);
    }
}
