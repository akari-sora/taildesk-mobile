#[cfg(target_os = "android")]
pub mod android_decoder;

use std::ffi::{CStr, CString, c_char, c_void};
use std::net::IpAddr;
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::ptr;
use tr_proto::control::InboundHostMessage;
use tr_proto::video::{ParsedAccessUnit, VideoCodecKind};
use tr_proto::wire::MouseButton;
use tr_rtc::engine::{EngineCommand, PreparedRtcSession, RunningRtcHandle, SessionCallbacks};
use tr_rtc::net_probe::{UdpBindPolicy, bind_session_udp, enumerate_local_interfaces};

pub struct TrSessionHandle {
    prepared: Option<PreparedRtcSession>,
    running: Option<RunningRtcHandle>,
    #[cfg(target_os = "android")]
    android_surface: std::sync::Arc<std::sync::Mutex<Option<android_decoder::AndroidHardwareDecoder>>>,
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

struct SendPtr(*mut c_void);
unsafe impl Send for SendPtr {}

struct IosCallbackBridge {
    user_data: SendPtr,
    on_video: TrIosVideoCallback,
    on_event: TrEventCallback,
}

impl IosCallbackBridge {
    fn emit_event(&self, kind: i32, text: &str) {
        if let Ok(cstr) = CString::new(text) {
            (self.on_event)(self.user_data.0, kind, cstr.as_ptr());
        }
    }
}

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
        match msg {
            InboundHostMessage::CursorShape { cursor, .. } => self.emit_event(3, &cursor),
            InboundHostMessage::DisplayConfigurationChanged => self.emit_event(4, "display-changed"),
            InboundHostMessage::SasResult { ok: true, .. } => self.emit_event(5, "sas-ok"),
            InboundHostMessage::SasResult { ok: false, .. } => self.emit_event(6, "sas-failed"),
            _ => {}
        }
    }

    fn on_connection_state(&mut self, connected: bool) {
        self.emit_event(if connected { 1 } else { 2 }, "");
    }

    fn on_error(&mut self, reason: String) {
        self.emit_event(-1, &reason);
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

#[unsafe(no_mangle)]
pub unsafe extern "C" fn tr_free_string(ptr: *mut c_char) {
    let _ = catch_unwind(AssertUnwindSafe(|| {
        if !ptr.is_null() {
            unsafe { drop(CString::from_raw(ptr)) };
        }
    }));
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn tr_session_prepare(
    require_tailscale: bool,
    explicit_bind: bool,
    hint_ip_utf8: *const c_char,
    hevc_level_id: u8,
    out_offer_sdp: *mut *mut c_char,
) -> *mut TrSessionHandle {
    catch_unwind(AssertUnwindSafe(|| {
        let mut hints = Vec::new();
        if !hint_ip_utf8.is_null() {
            if let Ok(s) = unsafe { CStr::from_ptr(hint_ip_utf8) }.to_str() {
                if let Ok(ip) = s.parse::<IpAddr>() {
                    hints.push(ip);
                }
            }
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
        let Ok(prepared) = PreparedRtcSession::create(sock, &cands, lvl, false) else {
            return ptr::null_mut();
        };
        if !out_offer_sdp.is_null() {
            if let Ok(cs) = CString::new(prepared.offer_sdp.clone()) {
                unsafe { *out_offer_sdp = cs.into_raw() };
            }
        }
        Box::into_raw(Box::new(TrSessionHandle {
            prepared: Some(prepared),
            running: None,
            #[cfg(target_os = "android")]
            android_surface: std::sync::Arc::new(std::sync::Mutex::new(None)),
        }))
    }))
    .unwrap_or(ptr::null_mut())
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn tr_session_start_ios(
    handle: *mut TrSessionHandle,
    answer_sdp_utf8: *const c_char,
    user_data: *mut c_void,
    on_video: TrIosVideoCallback,
    on_event: TrEventCallback,
) -> i32 {
    catch_unwind(AssertUnwindSafe(|| {
        if handle.is_null() || answer_sdp_utf8.is_null() {
            return -1;
        }
        let h = unsafe { &mut *handle };
        let Some(prepared) = h.prepared.take() else {
            return -2;
        };
        let Ok(ans) = unsafe { CStr::from_ptr(answer_sdp_utf8) }.to_str() else {
            return -3;
        };
        let bridge = IosCallbackBridge {
            user_data: SendPtr(user_data),
            on_video,
            on_event,
        };
        match prepared.start_with_answer(ans, bridge) {
            Ok(run) => {
                h.running = Some(run);
                0
            }
            Err(_) => -4,
        }
    }))
    .unwrap_or(-99)
}

fn with_running<F: FnOnce(&RunningRtcHandle)>(handle: *mut TrSessionHandle, f: F) {
    let _ = catch_unwind(AssertUnwindSafe(|| {
        if !handle.is_null() {
            let h = unsafe { &*handle };
            if let Some(run) = &h.running {
                f(run);
            }
        }
    }));
}

#[unsafe(no_mangle)]
pub extern "C" fn tr_session_notify_first_frame_decoded(handle: *mut TrSessionHandle) {
    with_running(handle, |r| r.send_cmd(EngineCommand::NotifyFirstFrameDecoded));
}

#[unsafe(no_mangle)]
pub extern "C" fn tr_session_request_keyframe(handle: *mut TrSessionHandle) {
    with_running(handle, |r| r.send_cmd(EngineCommand::RequestKeyframe));
}

#[unsafe(no_mangle)]
pub extern "C" fn tr_session_pointer_move(handle: *mut TrSessionHandle, x_norm: f32, y_norm: f32) {
    with_running(handle, |r| {
        r.send_cmd(EngineCommand::PointerMove { x: x_norm, y: y_norm })
    });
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
        with_running(handle, |r| {
            r.send_cmd(EngineCommand::MouseButton {
                down,
                btn,
                x: x_norm,
                y: y_norm,
            })
        });
    }
}

#[unsafe(no_mangle)]
pub extern "C" fn tr_session_wheel(
    handle: *mut TrSessionHandle,
    dx: f32,
    dy: f32,
    pixel_units: bool,
) {
    with_running(handle, |r| {
        r.send_cmd(EngineCommand::Wheel {
            dx,
            dy,
            pixel_units,
            with_cursor: true,
        })
    });
}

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
        let owned = code.to_string();
        with_running(handle, |r| {
            r.send_cmd(EngineCommand::Key {
                down,
                repeat,
                code: owned,
            })
        });
    }
}

#[unsafe(no_mangle)]
pub extern "C" fn tr_session_set_modifiers(handle: *mut TrSessionHandle, mods: u8) {
    with_running(handle, |r| r.send_cmd(EngineCommand::SetModifiers { mods }));
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn tr_session_text_input(handle: *mut TrSessionHandle, text_utf8: *const c_char) {
    if text_utf8.is_null() {
        return;
    }
    if let Ok(txt) = unsafe { CStr::from_ptr(text_utf8) }.to_str() {
        let owned = txt.to_string();
        with_running(handle, |r| r.send_cmd(EngineCommand::TextInput { text: owned }));
    }
}

#[unsafe(no_mangle)]
pub extern "C" fn tr_session_send_sas(handle: *mut TrSessionHandle) {
    with_running(handle, |r| r.send_cmd(EngineCommand::SendWindowsSas));
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn tr_session_destroy(handle: *mut TrSessionHandle) {
    let _ = catch_unwind(AssertUnwindSafe(|| {
        if !handle.is_null() {
            let mut boxed = unsafe { Box::from_raw(handle) };
            if let Some(run) = boxed.running.take() {
                run.shutdown();
            }
        }
    }));
}

// ── Android JNI 橋接入口 (綁定 SurfaceView -> ANativeWindow -> AMediaCodec) ──
#[cfg(target_os = "android")]
mod android_jni {
    use super::*;
    use crate::android_decoder::{AndroidDecodeStatus, AndroidHardwareDecoder};
    use jni::JNIEnv;
    use jni::objects::{JClass, JObject, JString};
    use jni::sys::{jboolean, jfloat, jint, jlong, jstring};
    use std::sync::{Arc, Mutex, OnceLock};

    struct AndroidCallbacks {
        decoder: Arc<Mutex<Option<AndroidHardwareDecoder>>>,
        self_tx: Arc<OnceLock<RunningRtcNotify>>,
    }

    struct RunningRtcNotify(std::sync::mpsc::Sender<()>);

    impl SessionCallbacks for AndroidCallbacks {
        fn on_video_frame(&mut self, annexb: &[u8], au: &ParsedAccessUnit<'_>, pts_90khz: u64) {
            if let Ok(mut guard) = self.decoder.lock() {
                if let Some(dec) = guard.as_mut() {
                    let st = unsafe { dec.decode_access_unit(annexb, au, pts_90khz) };
                    if matches!(st, AndroidDecodeStatus::FirstFrameRenderedToSurface) {
                        if let Some(n) = self.self_tx.get() {
                            let _ = n.0.send(());
                        }
                    }
                }
            }
        }
        fn on_host_message(&mut self, _msg: InboundHostMessage) {}
        fn on_connection_state(&mut self, _connected: bool) {}
        fn on_error(&mut self, _reason: String) {}
    }

    #[unsafe(no_mangle)]
    pub extern "system" fn Java_com_taildesk_mobile_NativeBridge_probeInterfacesJson<'a>(
        env: JNIEnv<'a>,
        _cls: JClass<'a>,
    ) -> jstring {
        let json = serde_json::to_string(&enumerate_local_interfaces()).unwrap_or_default();
        env.new_string(json).map(|s| s.into_raw()).unwrap_or(ptr::null_mut())
    }

    #[unsafe(no_mangle)]
    pub unsafe extern "system" fn Java_com_taildesk_mobile_NativeBridge_prepareSession<'a>(
        mut env: JNIEnv<'a>,
        _cls: JClass<'a>,
        require_ts: jboolean,
        explicit_bind: jboolean,
        hint_ip: JString<'a>,
        hevc_level: jint,
    ) -> jobjectArray_or_handle::JLongWithSdp<'a> {
        let hint_str: Option<String> = env.get_string(&hint_ip).ok().map(Into::into);
        let c_hint = hint_str.and_then(|s| CString::new(s).ok());
        let mut sdp_ptr: *mut c_char = ptr::null_mut();
        let handle = unsafe {
            tr_session_prepare(
                require_ts != 0,
                explicit_bind != 0,
                c_hint.as_ref().map_or(ptr::null(), |c| c.as_ptr()),
                hevc_level as u8,
                &mut sdp_ptr,
            )
        };
        let sdp_str = if !sdp_ptr.is_null() {
            let s = unsafe { CStr::from_ptr(sdp_ptr) }.to_string_lossy().into_owned();
            unsafe { tr_free_string(sdp_ptr) };
            s
        } else {
            String::new()
        };
        let out_str = format!("{}|{}", handle as usize as u64, sdp_str);
        env.new_string(out_str).map(|s| s.into_raw()).unwrap_or(ptr::null_mut())
    }

    mod jobjectArray_or_handle {
        pub type JLongWithSdp<'a> = jni::sys::jstring;
    }

    #[unsafe(no_mangle)]
    pub unsafe extern "system" fn Java_com_taildesk_mobile_NativeBridge_attachSurface<'a>(
        env: JNIEnv<'a>,
        _cls: JClass<'a>,
        handle: jlong,
        surface: JObject<'a>,
    ) {
        let _ = catch_unwind(AssertUnwindSafe(|| {
            if handle == 0 {
                return;
            }
            let h = unsafe { &mut *(handle as *mut TrSessionHandle) };
            let win = if !surface.is_null() {
                unsafe { ndk_sys::ANativeWindow_fromSurface(env.get_native_interface(), surface.as_raw()) }
            } else {
                ptr::null_mut()
            };
            if let Ok(mut g) = h.android_surface.lock() {
                match g.as_mut() {
                    Some(dec) => unsafe { dec.update_surface(win) },
                    None if !win.is_null() => *g = Some(AndroidHardwareDecoder::new(win)),
                    _ => {}
                }
            }
        }));
    }

    #[unsafe(no_mangle)]
    pub unsafe extern "system" fn Java_com_taildesk_mobile_NativeBridge_startAndroidSession<'a>(
        mut env: JNIEnv<'a>,
        _cls: JClass<'a>,
        handle: jlong,
        answer_sdp: JString<'a>,
    ) -> jint {
        catch_unwind(AssertUnwindSafe(|| {
            if handle == 0 {
                return -1;
            }
            let h = unsafe { &mut *(handle as *mut TrSessionHandle) };
            let Some(prepared) = h.prepared.take() else {
                return -2;
            };
            let Ok(ans): Result<String, _> = env.get_string(&answer_sdp).map(Into::into) else {
                return -3;
            };
            let notify_cell = Arc::new(OnceLock::new());
            let (vr_tx, vr_rx) = std::sync::mpsc::channel::<()>();
            let _ = notify_cell.set(RunningRtcNotify(vr_tx));

            let cb = AndroidCallbacks {
                decoder: Arc::clone(&h.android_surface),
                self_tx: notify_cell,
            };
            match prepared.start_with_answer(&ans, cb) {
                Ok(run) => {
                    let handle_addr = handle as usize;
                    std::thread::spawn(move || {
                        if vr_rx.recv().is_ok() {
                            tr_session_notify_first_frame_decoded(handle_addr as *mut TrSessionHandle);
                        }
                    });
                    h.running = Some(run);
                    0
                }
                Err(_) => -4,
            }
        }))
        .unwrap_or(-99)
    }

    #[unsafe(no_mangle)]
    pub extern "system" fn Java_com_taildesk_mobile_NativeBridge_pointerMove(
        _env: JNIEnv<'_>,
        _cls: JClass<'_>,
        handle: jlong,
        x: jfloat,
        y: jfloat,
    ) {
        tr_session_pointer_move(handle as *mut TrSessionHandle, x, y);
    }

    #[unsafe(no_mangle)]
    pub extern "system" fn Java_com_taildesk_mobile_NativeBridge_mouseButton(
        _env: JNIEnv<'_>,
        _cls: JClass<'_>,
        handle: jlong,
        down: jboolean,
        btn: jint,
        x: jfloat,
        y: jfloat,
    ) {
        tr_session_mouse_button(handle as *mut TrSessionHandle, down != 0, btn as u8, x, y);
    }

    #[unsafe(no_mangle)]
    pub extern "system" fn Java_com_taildesk_mobile_NativeBridge_wheel(
        _env: JNIEnv<'_>,
        _cls: JClass<'_>,
        handle: jlong,
        dx: jfloat,
        dy: jfloat,
    ) {
        tr_session_wheel(handle as *mut TrSessionHandle, dx, dy, true);
    }

    #[unsafe(no_mangle)]
    pub unsafe extern "system" fn Java_com_taildesk_mobile_NativeBridge_sendKey<'a>(
        mut env: JNIEnv<'a>,
        _cls: JClass<'a>,
        handle: jlong,
        down: jboolean,
        repeat: jboolean,
        code: JString<'a>,
    ) {
        if let Ok(s) = env.get_string(&code) {
            let rs: String = s.into();
            if let Ok(cs) = CString::new(rs) {
                unsafe {
                    tr_session_key(handle as *mut TrSessionHandle, down != 0, repeat != 0, cs.as_ptr());
                }
            }
        }
    }

    #[unsafe(no_mangle)]
    pub unsafe extern "system" fn Java_com_taildesk_mobile_NativeBridge_sendText<'a>(
        mut env: JNIEnv<'a>,
        _cls: JClass<'a>,
        handle: jlong,
        text: JString<'a>,
    ) {
        if let Ok(s) = env.get_string(&text) {
            let rs: String = s.into();
            if let Ok(cs) = CString::new(rs) {
                unsafe { tr_session_text_input(handle as *mut TrSessionHandle, cs.as_ptr()) };
            }
        }
    }

    #[unsafe(no_mangle)]
    pub extern "system" fn Java_com_taildesk_mobile_NativeBridge_sendSas(
        _env: JNIEnv<'_>,
        _cls: JClass<'_>,
        handle: jlong,
    ) {
        tr_session_send_sas(handle as *mut TrSessionHandle);
    }

    #[unsafe(no_mangle)]
    pub unsafe extern "system" fn Java_com_taildesk_mobile_NativeBridge_destroySession(
        _env: JNIEnv<'_>,
        _cls: JClass<'_>,
        handle: jlong,
    ) {
        unsafe { tr_session_destroy(handle as *mut TrSessionHandle) };
    }
}
