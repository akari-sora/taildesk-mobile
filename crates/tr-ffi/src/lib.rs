#[cfg(any(target_os = "android", feature = "host-typecheck"))]
pub mod android_decoder;
#[cfg(any(target_os = "android", feature = "host-typecheck"))]
pub mod android_output;
pub mod decoder_logic;
pub mod frame_counts;
pub mod jni_logic;

use std::ffi::{CStr, CString, c_char, c_void};
use std::net::IpAddr;
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::ptr;
use std::sync::{Mutex, MutexGuard, PoisonError};
use tr_proto::control::InboundHostMessage;
use tr_proto::reconnect::next_reconnect_delay_ms;
use tr_proto::signaling::HostPlatform;
use tr_proto::video::ParsedAccessUnit;
#[cfg(not(target_os = "android"))]
use tr_proto::video::VideoCodecKind;
use tr_proto::viewport::{video_rect_in_view, view_point_to_video};
use tr_proto::wire::MouseButton;
use tr_rtc::engine::{
    EngineCommand, PreparedRtcSession, RunningRtcHandle, SessionCallbacks, SessionEndReason, SessionStats,
};
use tr_input::{MagnifyPhase, TextInputMode};
use tr_rtc::net_probe::{UdpBindPolicy, bind_session_udp, enumerate_local_interfaces};

/// `TrEventCallback` 的 event_kind。1 到 6 和 -1 是原本就有的，數字不能改；7 之後是後來加的。
/// Android 的 `Listener.onHostMessage` 用同一組數字。
pub mod event_kind {
    pub const ERROR: i32 = -1;
    pub const CONNECTED: i32 = 1;
    pub const DISCONNECTED: i32 = 2;
    pub const CURSOR_SHAPE: i32 = 3;
    pub const DISPLAY_CHANGED: i32 = 4;
    pub const SAS_OK: i32 = 5;
    pub const SAS_FAIL: i32 = 6;
    /// 連線沒了、工作階段已經結束。detail 是原因："connection-lost"、"never-connected"（UDP 一包都沒通）、
    /// "no-answer"（回到前景時主機沒有動靜，可以馬上重連）
    pub const CONNECTION_LOST: i32 = 7;
    /// 有字元送不出去，detail 是十進位的字元數
    pub const TEXT_NOT_SENT: i32 = 8;
    /// 畫面大小，detail 是 "寬x高"
    pub const VIDEO_SIZE: i32 = 9;
    /// 主機有沒有把游標畫進畫面，detail 是 "1" 或 "0"
    pub const CURSOR_EMBEDDED: i32 = 10;
    /// 每秒一次的統計，detail 是 "來回毫秒,每秒張數,每秒千位元,掉包千分比"，沒量到的是 -1
    pub const STATS: i32 = 11;
    /// 主機的剪貼簿換了文字，detail 是內容
    pub const CLIPBOARD_TEXT: i32 = 12;
    /// 主機的剪貼簿換了東西，但內容太大或不是純文字：要用 `GET /api/clipboard` 去拿
    pub const CLIPBOARD_CHANGED: i32 = 13;
    /// 別的裝置連上這台主機，主機把這個工作階段關了（2.3.0 起）：不要自動重連，不然兩台會一直互踢
    pub const SESSION_REPLACED: i32 = 14;
    /// 主機上的人反過來開始看別台，主機把這個工作階段關了：一樣不要自動重連
    pub const DIRECTION_SWITCHED: i32 = 15;
    /// 主機上複製了檔案。detail 是 JSON 陣列，每個檔案有 `name`、`size`、`token`；token 是通行證，不要寫紀錄
    pub const CLIPBOARD_FILES: i32 = 16;
    /// `EngineCommand::OfferSound` 的結果，detail 是邀請（SDP），送去 `POST /api/sessions/{id}/audio`；
    /// 空的代表主機的回答不能用。目前只有 Android 的 `offerSound` 會用到
    pub const SOUND_OFFER: i32 = 17;
}

/// `tr_session_start_ios` 和 Android `startAndroidSession` 的回傳值
pub mod start_status {
    pub const OK: i32 = 0;
    pub const NULL_ARGUMENT: i32 = -1;
    /// 沒有還沒啟動的工作階段：已經啟動過、啟動失敗過，或已經被 destroy 拿走
    pub const NOT_PREPARED: i32 = -2;
    pub const BAD_UTF8: i32 = -3;
    /// answer 不被接受或 IO 執行緒起不來。這個工作階段已經用掉，要重新 prepare
    pub const START_FAILED: i32 = -4;
    pub const PANIC: i32 = -99;
}

struct SessionState {
    prepared: Option<PreparedRtcSession>,
    running: Option<RunningRtcHandle>,
    host_platform: HostPlatform,
    text_input_mode: Option<TextInputMode>,
}

/// 每個匯出函式只拿 `&TrSessionHandle`，狀態都在鎖裡，所以除了 destroy 以外可以從任何執行緒同時呼叫。
/// destroy 會釋放這塊記憶體，呼叫端要保證它和其他呼叫不同時發生、之後也不再用這個指標。
pub struct TrSessionHandle {
    state: Mutex<SessionState>,
    /// 解碼器和 Surface。IO 執行緒的回呼也握著同一份，所以是 Arc
    #[cfg(any(target_os = "android", feature = "host-typecheck"))]
    android_decoder: std::sync::Arc<Mutex<android_decoder::AndroidHardwareDecoder>>,
}

impl TrSessionHandle {
    fn from_prepared(prepared: PreparedRtcSession) -> Self {
        Self {
            state: Mutex::new(SessionState {
                prepared: Some(prepared),
                running: None,
                host_platform: HostPlatform::Unknown,
                text_input_mode: None,
            }),
            #[cfg(any(target_os = "android", feature = "host-typecheck"))]
            android_decoder: std::sync::Arc::new(Mutex::new(android_decoder::AndroidHardwareDecoder::new())),
        }
    }

    /// 別的執行緒在持鎖時 panic 過也照樣往下做：裡面只有兩個 Option，不會停在半套的狀態
    fn lock(&self) -> MutexGuard<'_, SessionState> {
        self.state.lock().unwrap_or_else(PoisonError::into_inner)
    }

    /// 啟動期間一直持鎖，所以同時來的第二個 start 一定拿到 NOT_PREPARED
    fn start<C: SessionCallbacks>(&self, answer_sdp: &str, callbacks: C) -> i32 {
        let mut st = self.lock();
        let Some(mut prepared) = st.prepared.take() else {
            return start_status::NOT_PREPARED;
        };
        prepared.host_platform = st.host_platform;
        prepared.text_input_mode = st.text_input_mode;
        match prepared.start_with_answer(answer_sdp, callbacks) {
            Ok(run) => {
                st.running = Some(run);
                start_status::OK
            }
            Err(_) => start_status::START_FAILED,
        }
    }

    /// 還沒啟動或已經關掉時什麼都不做
    fn send(&self, cmd: EngineCommand) {
        if let Some(run) = &self.lock().running {
            run.send_cmd(cmd);
        }
    }

    fn set_host_platform(&self, platform: HostPlatform) {
        let mut st = self.lock();
        st.host_platform = platform;
        if let Some(run) = &st.running {
            run.send_cmd(EngineCommand::SetHostPlatform { platform });
        }
    }

    fn set_text_input_mode(&self, mode: TextInputMode) {
        let mut st = self.lock();
        st.text_input_mode = Some(mode);
        if let Some(run) = &st.running {
            run.send_cmd(EngineCommand::SetTextInputMode { mode });
        }
    }

    /// 在鎖裡把狀態拿走，放開鎖之後才關閉並等 IO 執行緒結束。
    /// 等的時候不能持鎖：IO 執行緒的回呼可能正要呼叫這個 handle 的其他函式。
    fn close(&self) {
        let (prepared, running) = {
            let mut st = self.lock();
            (st.prepared.take(), st.running.take())
        };
        drop(prepared);
        if let Some(run) = running {
            run.shutdown();
        }
    }
}

/// 所有送命令的匯出函式共用：空指標和 panic 都安靜地略過
fn send_to(handle: *mut TrSessionHandle, cmd: EngineCommand) {
    let _ = catch_unwind(AssertUnwindSafe(|| {
        // SAFETY: 呼叫端保證指標來自 tr_session_prepare 而且還沒 destroy
        if let Some(h) = unsafe { handle.as_ref() } {
            h.send(cmd);
        }
    }));
}

pub type TrIosVideoCallback = extern "C" fn(
    user_data: *mut c_void,
    is_hevc: bool,
    is_keyframe: bool,
    vps_ptr: *const u8,
    vps_len: usize,
    sps_ptr: *const u8,
    sps_len: usize,
    pps_ptr: *const u8,
    pps_len: usize,
    hvcc_ptr: *const u8,
    hvcc_len: usize,
    pts_90khz: u64,
);

pub type TrEventCallback =
    extern "C" fn(user_data: *mut c_void, event_kind: i32, detail_utf8: *const c_char);

/// 主機的訊息換成 (event_kind, detail)；App 用不到的回 `None`。兩個平台共用
fn host_event(msg: InboundHostMessage) -> Option<(i32, String)> {
    Some(match msg {
        InboundHostMessage::CursorShape { cursor, .. } => (event_kind::CURSOR_SHAPE, cursor),
        InboundHostMessage::DisplayConfigurationChanged => (event_kind::DISPLAY_CHANGED, "display-changed".into()),
        InboundHostMessage::SasResult { ok: true, .. } => (event_kind::SAS_OK, "sas-ok".into()),
        InboundHostMessage::SasResult { ok: false, .. } => (event_kind::SAS_FAIL, "sas-failed".into()),
        InboundHostMessage::CursorEmbedded { embedded, .. } => {
            (event_kind::CURSOR_EMBEDDED, if embedded { "1" } else { "0" }.into())
        }
        InboundHostMessage::ClipboardText(text) => (event_kind::CLIPBOARD_TEXT, text),
        InboundHostMessage::ClipboardChanged => (event_kind::CLIPBOARD_CHANGED, String::new()),
        InboundHostMessage::ClipboardFiles(files) => {
            (event_kind::CLIPBOARD_FILES, serde_json::to_string(&files).unwrap_or_default())
        }
        InboundHostMessage::SessionReplaced => (event_kind::SESSION_REPLACED, "session-replaced".into()),
        InboundHostMessage::DirectionSwitched => (event_kind::DIRECTION_SWITCHED, "direction-switched".into()),
        _ => return None,
    })
}

#[cfg(not(target_os = "android"))]
struct SendPtr(*mut c_void);
#[cfg(not(target_os = "android"))]
unsafe impl Send for SendPtr {}

/// Android 有自己的回呼（`android_jni`），用不到這一套；一起編進去等於整個 IO 迴圈多一份
#[cfg(not(target_os = "android"))]
struct IosCallbackBridge {
    user_data: SendPtr,
    on_video: TrIosVideoCallback,
    on_event: TrEventCallback,
}

/// 事件的 detail 轉成 C 字串。中間的 NUL 換成 U+FFFD，事件照樣送出去：
/// 整個丟掉的話，帶著 NUL 的錯誤訊息會讓 -1 事件消失。
#[cfg(not(target_os = "android"))]
fn event_detail(text: &str) -> CString {
    CString::new(text)
        .or_else(|_| CString::new(text.replace('\0', "\u{fffd}")))
        .unwrap_or_default()
}

#[cfg(not(target_os = "android"))]
impl IosCallbackBridge {
    fn emit_event(&self, kind: i32, text: &str) {
        let detail = event_detail(text);
        (self.on_event)(self.user_data.0, kind, detail.as_ptr());
    }
}

#[cfg(not(target_os = "android"))]
impl SessionCallbacks for IosCallbackBridge {
    fn on_video_frame(&mut self, _annexb: &[u8], au: &ParsedAccessUnit<'_>, pts_90khz: u64) {
        let hvcc = au.to_length_prefixed_hvcc_avcc();
        if hvcc.is_empty() {
            return;
        }
        let (vps_p, vps_l) = au.vps.map(|s| (s.as_ptr(), s.len())).unwrap_or((ptr::null(), 0));
        let (sps_p, sps_l) = au.sps.map(|s| (s.as_ptr(), s.len())).unwrap_or((ptr::null(), 0));
        let (pps_p, pps_l) = au.pps.map(|s| (s.as_ptr(), s.len())).unwrap_or((ptr::null(), 0));

        (self.on_video)(
            self.user_data.0,
            au.codec == VideoCodecKind::Hevc,
            au.is_keyframe,
            vps_p,
            vps_l,
            sps_p,
            sps_l,
            pps_p,
            pps_l,
            hvcc.as_ptr(),
            hvcc.len(),
            pts_90khz,
        );
    }

    fn on_host_message(&mut self, msg: InboundHostMessage) {
        if let Some((kind, detail)) = host_event(msg) {
            self.emit_event(kind, &detail);
        }
    }

    fn on_stats(&mut self, stats: SessionStats) {
        let [round_trip, frames, kilobits, loss, _] = jni_logic::stats_for_java(&stats, None);
        self.emit_event(event_kind::STATS, &format!("{round_trip},{frames},{kilobits},{loss}"));
    }

    fn on_connection_state(&mut self, connected: bool) {
        let kind = if connected { event_kind::CONNECTED } else { event_kind::DISCONNECTED };
        self.emit_event(kind, "");
    }

    fn on_error(&mut self, reason: String) {
        self.emit_event(event_kind::ERROR, &reason);
    }

    fn on_session_ended(&mut self, reason: SessionEndReason) {
        let detail = match reason {
            SessionEndReason::ConnectionLost => "connection-lost",
            SessionEndReason::NeverConnected => "never-connected",
            SessionEndReason::NoAnswer => "no-answer",
            // 自己關的不用通知；引擎錯誤已經用 -1 報過了
            SessionEndReason::LocalShutdown | SessionEndReason::EngineError(_) => return,
        };
        self.emit_event(event_kind::CONNECTION_LOST, detail);
    }

    fn on_text_not_sent(&mut self, count: u32) {
        self.emit_event(event_kind::TEXT_NOT_SENT, &count.to_string());
    }

    fn on_video_size(&mut self, width: u32, height: u32) {
        self.emit_event(event_kind::VIDEO_SIZE, &format!("{width}x{height}"));
    }
}

#[unsafe(no_mangle)]
pub extern "C" fn tr_probe_interfaces_json() -> *mut c_char {
    catch_unwind(|| {
        let list = enumerate_local_interfaces();
        let json = serde_json::to_string(&list).unwrap_or_else(|_| "[]".to_string());
        CString::new(json).map(CString::into_raw).unwrap_or(ptr::null_mut())
    })
    .unwrap_or(ptr::null_mut())
}

/// 釋放這個函式庫給出去的字串。空指標什麼都不做。
///
/// # Safety
/// `ptr` 是空指標，或是這個函式庫回傳、還沒釋放過的字串。
#[unsafe(no_mangle)]
pub unsafe extern "C" fn tr_free_string(ptr: *mut c_char) {
    let _ = catch_unwind(AssertUnwindSafe(|| {
        if !ptr.is_null() {
            unsafe { drop(CString::from_raw(ptr)) };
        }
    }));
}

/// 把準備好的工作階段交給呼叫端：handle 和 offer 要嘛兩個都給，要嘛都不給。
/// offer 轉不成 C 字串（中間有 NUL）時回空指標、不寫 `out_offer_sdp`，`prepared` 在這裡被丟掉，socket 跟著關閉。
///
/// # Safety
/// `out_offer_sdp` 指向一個可寫的 `char *`。
unsafe fn hand_out_prepared(prepared: PreparedRtcSession, out_offer_sdp: *mut *mut c_char) -> *mut TrSessionHandle {
    let Ok(offer) = CString::new(prepared.offer_sdp.as_str()) else {
        return ptr::null_mut();
    };
    let handle = Box::into_raw(Box::new(TrSessionHandle::from_prepared(prepared)));
    unsafe { *out_offer_sdp = offer.into_raw() };
    handle
}

/// 綁 UDP、建立 offer。成功時回 handle 並把 offer 寫進 `*out_offer_sdp`（用 `tr_free_string` 釋放）。
/// 失敗時回空指標，`*out_offer_sdp` 是空指標，沒有東西要釋放。`out_offer_sdp` 本身是空指標也算失敗。
///
/// # Safety
/// `hint_ip_utf8` 是空指標，或指向以 NUL 結尾的字串；`out_offer_sdp` 是空指標，或指向一個可寫的 `char *`。
#[unsafe(no_mangle)]
pub unsafe extern "C" fn tr_session_prepare(
    require_tailscale: bool,
    explicit_bind: bool,
    hint_ip_utf8: *const c_char,
    hevc_level_id: u8,
    out_offer_sdp: *mut *mut c_char,
) -> *mut TrSessionHandle {
    // C 這邊（iOS）不播主機的聲音，邀請裡就不要
    unsafe { prepare(require_tailscale, explicit_bind, hint_ip_utf8, hevc_level_id, false, out_offer_sdp) }
}

/// [`tr_session_prepare`] 多一個 `sound`：邀請裡要不要主機的聲音。false 的邀請和沒有這個功能時一樣
///
/// # Safety
/// 和 [`tr_session_prepare`] 相同
pub(crate) unsafe fn prepare(
    require_tailscale: bool,
    explicit_bind: bool,
    hint_ip_utf8: *const c_char,
    hevc_level_id: u8,
    sound: bool,
    out_offer_sdp: *mut *mut c_char,
) -> *mut TrSessionHandle {
    catch_unwind(AssertUnwindSafe(|| {
        // 沒有地方放 offer 的工作階段沒辦法用，還沒綁 socket 就先回去
        if out_offer_sdp.is_null() {
            return ptr::null_mut();
        }
        // 先寫空指標：後面任何一步失敗，呼叫端都不會讀到沒初始化的值
        unsafe { *out_offer_sdp = ptr::null_mut() };
        let mut hints = Vec::new();
        if !hint_ip_utf8.is_null()
            && let Ok(s) = unsafe { CStr::from_ptr(hint_ip_utf8) }.to_str()
            && let Ok(ip) = s.parse::<IpAddr>()
        {
            hints.push(ip);
        }
        let policy = if explicit_bind {
            UdpBindPolicy::ExplicitInterfaceIp
        } else {
            UdpBindPolicy::WildcardOsRoute
        };
        let Ok((sock, cands)) = bind_session_udp(require_tailscale, policy, &hints) else {
            return ptr::null_mut();
        };
        let lvl = if hevc_level_id > 0 { Some(hevc_level_id) } else { None };
        let Ok(prepared) = PreparedRtcSession::create(sock, &cands, lvl, sound) else {
            return ptr::null_mut();
        };
        unsafe { hand_out_prepared(prepared, out_offer_sdp) }
    }))
    .unwrap_or(ptr::null_mut())
}

/// 回傳值見 `start_status`。`on_video` 和 `on_event` 都不能是空指標：少一個就回 `NULL_ARGUMENT`，
/// 工作階段還留著。`Option<extern "C" fn>` 和 C 的函式指標是同一個 ABI，空指標就是 `None`。
///
/// # Safety
/// `handle` 是空指標或來自 `tr_session_prepare` 而且還沒 destroy；`answer_sdp_utf8` 是空指標或指向以 NUL
/// 結尾的字串；兩個回呼在 `tr_session_destroy` 回來之前都要能呼叫，`user_data` 也要活到那時候。
#[cfg(not(target_os = "android"))]
#[unsafe(no_mangle)]
pub unsafe extern "C" fn tr_session_start_ios(
    handle: *mut TrSessionHandle,
    answer_sdp_utf8: *const c_char,
    user_data: *mut c_void,
    on_video: Option<TrIosVideoCallback>,
    on_event: Option<TrEventCallback>,
) -> i32 {
    catch_unwind(AssertUnwindSafe(|| {
        let (Some(on_video), Some(on_event)) = (on_video, on_event) else {
            return start_status::NULL_ARGUMENT;
        };
        if answer_sdp_utf8.is_null() {
            return start_status::NULL_ARGUMENT;
        }
        let Some(h) = (unsafe { handle.as_ref() }) else {
            return start_status::NULL_ARGUMENT;
        };
        // 先看字串再動工作階段，UTF-8 不對時 prepared 還留著可以再試
        let Ok(ans) = unsafe { CStr::from_ptr(answer_sdp_utf8) }.to_str() else {
            return start_status::BAD_UTF8;
        };
        let bridge = IosCallbackBridge {
            user_data: SendPtr(user_data),
            on_video,
            on_event,
        };
        h.start(ans, bridge)
    }))
    .unwrap_or(start_status::PANIC)
}

#[unsafe(no_mangle)]
pub extern "C" fn tr_session_notify_first_frame_decoded(handle: *mut TrSessionHandle) {
    send_to(handle, EngineCommand::NotifyFirstFrameDecoded);
}

#[unsafe(no_mangle)]
pub extern "C" fn tr_session_request_keyframe(handle: *mut TrSessionHandle) {
    send_to(handle, EngineCommand::RequestKeyframe);
}

#[unsafe(no_mangle)]
pub extern "C" fn tr_session_pointer_move(handle: *mut TrSessionHandle, x_norm: f32, y_norm: f32) {
    send_to(handle, EngineCommand::PointerMove { x: x_norm, y: y_norm });
}

#[unsafe(no_mangle)]
pub extern "C" fn tr_session_mouse_button(
    handle: *mut TrSessionHandle,
    down: bool,
    button: u8,
    x_norm: f32,
    y_norm: f32,
) {
    if let Some(btn) = MouseButton::from_u8(button) {
        send_to(
            handle,
            EngineCommand::MouseButton {
                down,
                btn,
                x: x_norm,
                y: y_norm,
            },
        );
    }
}

#[unsafe(no_mangle)]
pub extern "C" fn tr_session_wheel(
    handle: *mut TrSessionHandle,
    dx: f32,
    dy: f32,
    pixel_units: bool,
) {
    send_to(
        handle,
        EngineCommand::Wheel {
            dx,
            dy,
            pixel_units,
            with_cursor: true,
        },
    );
}

/// 一次實體按鍵的按下或放開，`w3c_code_utf8` 是 W3C `code`（例如 "KeyA"、"ShiftRight"）。
///
/// # Safety
/// `handle` 是空指標或還沒銷毀的工作階段；`w3c_code_utf8` 是空指標，或指向以 NUL 結尾的字串。
#[unsafe(no_mangle)]
pub unsafe extern "C" fn tr_session_key(
    handle: *mut TrSessionHandle,
    down: bool,
    repeat: bool,
    w3c_code_utf8: *const c_char,
) {
    if w3c_code_utf8.is_null() {
        return;
    }
    if let Ok(code) = unsafe { CStr::from_ptr(w3c_code_utf8) }.to_str() {
        send_to(
            handle,
            EngineCommand::Key {
                down,
                repeat,
                code: code.to_string(),
            },
        );
    }
}

/// 雙指捏合，位置是目前的游標。phase：0 開始、1 變化、2 結束，其他值略過；
/// amount 是這一步放大多少（0.1 是放大一成，負的是縮小）。
#[unsafe(no_mangle)]
pub extern "C" fn tr_session_magnify(handle: *mut TrSessionHandle, phase: i32, amount: f32) {
    if let Some(phase) = MagnifyPhase::from_code(phase) {
        send_to(handle, EngineCommand::Magnify { phase, amount });
    }
}

/// 放開所有還按著的滑鼠鍵和按鍵，修飾鍵歸零。工作階段照常。
#[unsafe(no_mangle)]
pub extern "C" fn tr_session_release_held(handle: *mut TrSessionHandle) {
    send_to(handle, EngineCommand::ReleaseAllHeld);
}

/// App 回到前景時呼叫：主機 1.2 秒內沒有動靜就結束（`CONNECTION_LOST`，detail 是 "no-answer"），可以馬上重連。
#[unsafe(no_mangle)]
pub extern "C" fn tr_session_check_alive(handle: *mut TrSessionHandle) {
    send_to(handle, EngineCommand::CheckAlive);
}

#[unsafe(no_mangle)]
pub extern "C" fn tr_session_set_modifiers(handle: *mut TrSessionHandle, mods: u8) {
    send_to(handle, EngineCommand::SetModifiers { mods });
}

/// 輸入法打出來的一段文字。
///
/// # Safety
/// `handle` 是空指標或還沒銷毀的工作階段；`text_utf8` 是空指標，或指向以 NUL 結尾的字串。
#[unsafe(no_mangle)]
pub unsafe extern "C" fn tr_session_text_input(handle: *mut TrSessionHandle, text_utf8: *const c_char) {
    if text_utf8.is_null() {
        return;
    }
    if let Ok(txt) = unsafe { CStr::from_ptr(text_utf8) }.to_str() {
        send_to(handle, EngineCommand::TextInput { text: txt.to_string() });
    }
}

/// 設定主機平台（`/api/status` 的 `platform`："macos"、"windows"、"linux"）。
/// 啟動前後都可以呼叫。空指標、不是 UTF-8 或不認得的字串都當成不知道，文字照舊用 JSON `text` 送。
///
/// # Safety
/// `platform_utf8` 是空指標，或指向以 NUL 結尾的字串。
#[unsafe(no_mangle)]
pub unsafe extern "C" fn tr_session_set_host_platform(
    handle: *mut TrSessionHandle,
    platform_utf8: *const c_char,
) {
    let _ = catch_unwind(AssertUnwindSafe(|| {
        let Some(h) = (unsafe { handle.as_ref() }) else {
            return;
        };
        let platform = if platform_utf8.is_null() {
            HostPlatform::Unknown
        } else {
            unsafe { CStr::from_ptr(platform_utf8) }
                .to_str()
                .map_or(HostPlatform::Unknown, HostPlatform::from_status)
        };
        h.set_host_platform(platform);
    }));
}

/// 設定文字輸入模式：0 文字（整段 JSON `text`）、1 按鍵（一個字元一組按鍵事件）。
/// 啟動前後都可以呼叫。選過之後以這個選擇為準，之後設定主機平台不會把它重置；
/// 沒呼叫過就依主機平台決定（Linux 按鍵、其他文字）。
/// 其他值當成沒設定，維持現況。
///
/// # Safety
/// `handle` 是空指標，或指向還沒 destroy 的工作階段。
#[unsafe(no_mangle)]
pub unsafe extern "C" fn tr_session_set_text_input_mode(handle: *mut TrSessionHandle, mode: i32) {
    let _ = catch_unwind(AssertUnwindSafe(|| {
        let Some(h) = (unsafe { handle.as_ref() }) else {
            return;
        };
        if let Some(mode) = TextInputMode::from_code(mode) {
            h.set_text_input_mode(mode);
        }
    }));
}

#[unsafe(no_mangle)]
pub extern "C" fn tr_session_send_sas(handle: *mut TrSessionHandle) {
    send_to(handle, EngineCommand::SendWindowsSas);
}

/// 關閉工作階段、等 IO 執行緒結束，然後釋放 handle。回來之後不會再有任何回呼。
///
/// # Safety
/// 同一個 handle 只能 destroy 一次；不能和這個 handle 的其他呼叫同時進行，之後也不能再用它。
/// 不要在回呼裡呼叫。
#[unsafe(no_mangle)]
pub unsafe extern "C" fn tr_session_destroy(handle: *mut TrSessionHandle) {
    let _ = catch_unwind(AssertUnwindSafe(|| {
        if handle.is_null() {
            return;
        }
        unsafe { &*handle }.close();
        drop(unsafe { Box::from_raw(handle) });
    }));
}

/// 第 `attempt` 次重連（從 0 算）之前要等幾毫秒；回 -1 代表已經超過放棄的總時間，不要再試。
/// 每次重連都是重新 prepare、重新送 offer，舊的工作階段由 App 那一層去 DELETE。
#[unsafe(no_mangle)]
pub extern "C" fn tr_reconnect_delay_ms(attempt: u32, is_direct_mode: bool) -> i64 {
    match next_reconnect_delay_ms(attempt, is_direct_mode) {
        Some(ms) => i64::try_from(ms).unwrap_or(i64::MAX),
        None => -1,
    }
}

/// 畫面等比例放進 View 之後佔的矩形（View 座標，原點在左上）。
/// 參數不合理（寬高是 0、不是有限數）或任何輸出指標是空的就回 false，不寫任何東西。
///
/// # Safety
/// 四個輸出指標各指向一個可寫的 float。
#[unsafe(no_mangle)]
pub unsafe extern "C" fn tr_video_rect_in_view(
    video_w: u32,
    video_h: u32,
    view_w: f32,
    view_h: f32,
    out_x: *mut f32,
    out_y: *mut f32,
    out_w: *mut f32,
    out_h: *mut f32,
) -> bool {
    if out_x.is_null() || out_y.is_null() || out_w.is_null() || out_h.is_null() {
        return false;
    }
    let Some(rect) = video_rect_in_view(video_w, video_h, view_w, view_h) else {
        return false;
    };
    unsafe {
        *out_x = rect.x;
        *out_y = rect.y;
        *out_w = rect.width;
        *out_h = rect.height;
    }
    true
}

/// View 上的一點換成畫面的正規化座標（0 到 1，可以直接給 pointer_move、mouse_button）。
/// 回 1：點在畫面上。回 0：點在黑邊上，輸出是夾到畫面邊緣的座標。回 -1：參數不合理，不寫任何東西。
///
/// # Safety
/// 兩個輸出指標各指向一個可寫的 float。
#[unsafe(no_mangle)]
pub unsafe extern "C" fn tr_view_point_to_video(
    video_w: u32,
    video_h: u32,
    view_w: f32,
    view_h: f32,
    view_x: f32,
    view_y: f32,
    out_x_norm: *mut f32,
    out_y_norm: *mut f32,
) -> i32 {
    if out_x_norm.is_null() || out_y_norm.is_null() {
        return -1;
    }
    let Some(point) = video_rect_in_view(video_w, video_h, view_w, view_h)
        .and_then(|rect| view_point_to_video(&rect, view_x, view_y))
    else {
        return -1;
    };
    unsafe {
        *out_x_norm = point.x_norm;
        *out_y_norm = point.y_norm;
    }
    i32::from(point.inside)
}

#[cfg(any(target_os = "android", feature = "host-typecheck"))]
mod android_jni;

#[cfg(test)]
mod tests;
