//! Android JNI 橋接入口 (綁定 SurfaceView -> ANativeWindow -> AMediaCodec)
//!
//! 有多載的方法（startAndroidSession、wheel）用帶參數簽名的 JNI 長名稱匯出，
//! 這樣舊的兩個參數宣告和新的宣告都各自對到正確的函式，不會把少傳的參數讀成垃圾。

use crate::android_decoder::AndroidHardwareDecoder;
use crate::android_output::{OutputEvent, OutputShared};
use crate::decoder_logic::{FollowUp, error_kind, follow_up};
use crate::jni_logic::{
    attempt_from_java, dimension_from_java, hevc_level_from_java, listener, point_for_java, prepare_result_for_java,
    rect_for_java, stats_for_java, to_java_int,
};
use crate::*;
use jni::objects::{GlobalRef, JClass, JObject, JString, JValue};
use jni::sys::{jboolean, jfloat, jfloatArray, jint, jlong, jstring};
use jni::{JNIEnv, JavaVM};
use std::sync::Arc;
use tr_rtc::engine::EngineCommander;

/// 呼叫一次 Listener 方法最多會建立幾個區域參考（一個字串，留一點餘裕）
const LISTENER_LOCAL_REFS: i32 = 8;

fn lock_decoder(decoder: &Mutex<AndroidHardwareDecoder>) -> MutexGuard<'_, AndroidHardwareDecoder> {
    decoder.lock().unwrap_or_else(PoisonError::into_inner)
}

/// Kotlin 那邊的 `NativeBridge.Listener`。方法在 IO 執行緒或畫面輸出執行緒上被呼叫。
struct JavaListener {
    vm: JavaVM,
    target: GlobalRef,
}

impl JavaListener {
    fn new(env: &JNIEnv<'_>, listener: &JObject<'_>) -> Option<Self> {
        if listener.is_null() {
            return None;
        }
        let vm = env.get_java_vm().ok()?;
        let target = env.new_global_ref(listener).ok()?;
        Some(Self { vm, target })
    }

    /// 把呼叫的執行緒掛到 JVM 上（執行緒結束時會自己卸下）再呼叫。
    /// JNI 錯誤、Java 例外和 panic 都在這裡收掉，不會傳回 IO 迴圈。
    fn call(&self, f: impl FnOnce(&mut JNIEnv<'_>, &JObject<'_>) -> jni::errors::Result<()>) {
        let _ = catch_unwind(AssertUnwindSafe(|| {
            let Ok(mut env) = self.vm.attach_current_thread_permanently() else {
                return;
            };
            let _ = env.with_local_frame(LISTENER_LOCAL_REFS, |env| f(env, self.target.as_obj()));
            if env.exception_check().unwrap_or(false) {
                let _ = env.exception_describe();
                let _ = env.exception_clear();
            }
        }));
    }

    fn call_ints(&self, method: (&str, &str), values: &[i32]) {
        self.call(|env, obj| {
            let args: Vec<JValue<'_, '_>> = values.iter().map(|v| JValue::Int(*v)).collect();
            env.call_method(obj, method.0, method.1, &args).map(|_| ())
        });
    }

    fn call_int_string(&self, method: (&str, &str), kind: i32, text: &str) {
        self.call(|env, obj| {
            let jtext = env.new_string(text)?;
            env.call_method(obj, method.0, method.1, &[JValue::Int(kind), JValue::Object(&jtext)])
                .map(|_| ())
        });
    }

    fn decoder_stats(&self, numbers: [i32; 5], decoder: &str) {
        self.call(|env, obj| {
            let name = env.new_string(decoder)?;
            let mut args: Vec<JValue<'_, '_>> = numbers.iter().map(|v| JValue::Int(*v)).collect();
            args.push(JValue::Object(&name));
            let (method, sig) = listener::ON_DECODER_STATS;
            env.call_method(obj, method, sig, &args).map(|_| ())
        });
    }

    fn sound(&self, opus: &[u8]) {
        self.call(|env, obj| {
            let packet = env.byte_array_from_slice(opus)?;
            let (name, sig) = listener::ON_SOUND;
            env.call_method(obj, name, sig, &[JValue::Object(&packet)]).map(|_| ())
        });
    }

    fn connection_state(&self, connected: bool) {
        self.call(|env, obj| {
            let (name, sig) = listener::ON_CONNECTION_STATE;
            env.call_method(obj, name, sig, &[JValue::Bool(u8::from(connected))]).map(|_| ())
        });
    }
}

/// 兩條執行緒都會用到的回呼：IO 執行緒（網路、主機訊息）和畫面輸出執行緒
struct Reporter {
    /// IO 執行緒開始時拿到的命令入口。不存 handle 的位址：handle 被 destroy 之後位址就不能用了
    commander: Mutex<Option<EngineCommander>>,
    listener: Option<JavaListener>,
    reported_size: Mutex<Option<(u32, u32)>>,
}

impl Reporter {
    fn send(&self, cmd: EngineCommand) {
        if let Some(commander) = &*self.commander.lock().unwrap_or_else(PoisonError::into_inner) {
            commander.send(cmd);
        }
    }

    /// SPS 和解碼器的輸出格式都會報大小，一樣的只往上報一次
    fn size(&self, size: (u32, u32)) {
        {
            let mut reported = self.reported_size.lock().unwrap_or_else(PoisonError::into_inner);
            if reported.replace(size) == Some(size) {
                return;
            }
        }
        if let Some(l) = &self.listener {
            l.call_ints(listener::ON_VIDEO_SIZE, &[to_java_int(size.0), to_java_int(size.1)]);
        }
    }

    fn error(&self, kind: i32, message: &str) {
        if let Some(l) = &self.listener {
            l.call_int_string(listener::ON_ERROR, kind, message);
        }
    }
}

struct AndroidCallbacks {
    decoder: Arc<Mutex<AndroidHardwareDecoder>>,
    output: Arc<OutputShared>,
    reporter: Arc<Reporter>,
}

impl AndroidCallbacks {
    fn new(decoder: &Arc<Mutex<AndroidHardwareDecoder>>, listener: Option<JavaListener>) -> Self {
        let reporter = Arc::new(Reporter {
            commander: Mutex::new(None),
            listener,
            reported_size: Mutex::new(None),
        });
        let output = Arc::clone(lock_decoder(decoder).output_shared());
        let for_output = Arc::clone(&reporter);
        *output.sink.lock().unwrap_or_else(PoisonError::into_inner) = Some(Arc::new(move |event| match event {
            OutputEvent::FirstFrame => for_output.send(EngineCommand::NotifyFirstFrameDecoded),
            OutputEvent::Size(width, height) => for_output.size((width, height)),
        }));
        Self { decoder: Arc::clone(decoder), output, reporter }
    }
}

impl SessionCallbacks for AndroidCallbacks {
    fn on_started(&mut self, commander: EngineCommander) {
        *self.reporter.commander.lock().unwrap_or_else(PoisonError::into_inner) = Some(commander);
    }

    fn on_video_frame(&mut self, annexb: &[u8], au: &ParsedAccessUnit<'_>, pts_90khz: u64) {
        // 鎖只包住餵解碼器那一下，回呼 Kotlin 時不持鎖
        let status = {
            let mut decoder = lock_decoder(&self.decoder);
            unsafe { decoder.decode_access_unit(annexb, au, pts_90khz) }
        };
        match follow_up(status) {
            FollowUp::Nothing => {}
            FollowUp::RequestKeyframe => self.reporter.send(EngineCommand::RequestKeyframe),
            FollowUp::ReportDecoderError { kind, message } => self.reporter.error(kind, &message),
        }
    }

    fn on_host_message(&mut self, msg: InboundHostMessage) {
        if let Some(l) = &self.reporter.listener
            && let Some((kind, detail)) = host_event(msg)
        {
            l.call_int_string(listener::ON_HOST_MESSAGE, kind, &detail);
        }
    }

    fn on_connection_state(&mut self, connected: bool) {
        if let Some(l) = &self.reporter.listener {
            l.connection_state(connected);
        }
    }

    fn on_error(&mut self, reason: String) {
        self.reporter.error(error_kind::ENGINE, &reason);
    }

    fn on_session_ended(&mut self, reason: SessionEndReason) {
        if let Some(l) = &self.reporter.listener {
            l.call_ints(listener::ON_SESSION_ENDED, &[reason.code()]);
        }
    }

    fn on_text_not_sent(&mut self, count: u32) {
        if let Some(l) = &self.reporter.listener {
            l.call_ints(listener::ON_TEXT_NOT_SENT, &[to_java_int(count)]);
        }
    }

    fn on_stats(&mut self, stats: SessionStats) {
        let decode = self.output.latency.lock().unwrap_or_else(PoisonError::into_inner).take_median();
        if let Some(l) = &self.reporter.listener {
            l.call_ints(listener::ON_STATS, &stats_for_java(&stats, decode));
            let totals = self.output.counts.totals();
            let numbers = [totals.queued, totals.shown, totals.skipped, totals.held, stats.keyframe_requests];
            let decoder = lock_decoder(&self.decoder).codec_name.clone();
            l.decoder_stats(numbers.map(to_java_int), &decoder);
        }
    }

    fn on_video_size(&mut self, width: u32, height: u32) {
        self.reporter.size((width, height));
    }

    fn on_sound_offer(&mut self, offer_sdp: String) {
        if let Some(l) = &self.reporter.listener {
            l.call_int_string(listener::ON_HOST_MESSAGE, event_kind::SOUND_OFFER, &offer_sdp);
        }
    }

    fn on_sound(&mut self, opus: &[u8]) {
        if let Some(l) = &self.reporter.listener {
            l.sound(opus);
        }
    }
}

/// SAFETY：呼叫端（Kotlin）保證 handle 來自 prepareSession 而且還沒 destroySession
unsafe fn handle_ref<'a>(handle: jlong) -> Option<&'a TrSessionHandle> {
    unsafe { (handle as *const TrSessionHandle).as_ref() }
}

/// 配置字串失敗或 panic 時回 null
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_taildesk_mobile_NativeBridge_probeInterfacesJson<'a>(
    env: JNIEnv<'a>,
    _cls: JClass<'a>,
) -> jstring {
    catch_unwind(AssertUnwindSafe(|| {
        let json = serde_json::to_string(&enumerate_local_interfaces()).unwrap_or_default();
        env.new_string(json).map(|s| s.into_raw()).unwrap_or(ptr::null_mut())
    }))
    .unwrap_or(ptr::null_mut())
}

/// 回傳 "handle|sdp" 這樣的一個字串；失敗（handle 是 0）時是 "0|"。
/// 回傳用的 Java 字串建不出來或 panic 時回 null，這時已經建好的工作階段會先 destroy，不會留在原生這一側。
#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_com_taildesk_mobile_NativeBridge_prepareSession<'a>(
    mut env: JNIEnv<'a>,
    _cls: JClass<'a>,
    require_ts: jboolean,
    explicit_bind: jboolean,
    hint_ip: JString<'a>,
    hevc_level: jint,
    sound: jboolean,
) -> jstring {
    // 還沒交給 Kotlin 的 handle。交出去之前任何一步失敗（包括 panic）都由外面 destroy
    let mut pending: *mut TrSessionHandle = ptr::null_mut();
    let packed = catch_unwind(AssertUnwindSafe(|| {
        let hint_str: Option<String> = env.get_string(&hint_ip).ok().map(Into::into);
        let c_hint = hint_str.and_then(|s| CString::new(s).ok());
        let mut sdp_ptr: *mut c_char = ptr::null_mut();
        pending = unsafe {
            prepare(
                require_ts != 0,
                explicit_bind != 0,
                c_hint.as_ref().map_or(ptr::null(), |c| c.as_ptr()),
                hevc_level_from_java(hevc_level),
                sound != 0,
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
        let out_str = prepare_result_for_java(pending as usize as u64, &sdp_str);
        env.new_string(out_str).map(|s| s.into_raw()).unwrap_or(ptr::null_mut())
    }))
    .unwrap_or(ptr::null_mut());
    if packed.is_null() {
        // Kotlin 拿到 null 就不知道 handle 是多少，只能在這裡收掉。空指標時是空動作
        unsafe { tr_session_destroy(pending) };
    }
    packed
}

/// surface 傳 null 代表 Surface 沒了：解碼器會被放掉，下次接上之後從關鍵幀重新開始
#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_com_taildesk_mobile_NativeBridge_attachSurface<'a>(
    env: JNIEnv<'a>,
    _cls: JClass<'a>,
    handle: jlong,
    surface: JObject<'a>,
) {
    let _ = catch_unwind(AssertUnwindSafe(|| {
        let Some(h) = (unsafe { handle_ref(handle) }) else {
            return;
        };
        let win = if !surface.is_null() {
            unsafe { ndk_sys::ANativeWindow_fromSurface(env.get_native_interface(), surface.as_raw()) }
        } else {
            ptr::null_mut()
        };
        let needs_keyframe = {
            let mut decoder = lock_decoder(&h.android_decoder);
            unsafe { decoder.update_surface(win) }
        };
        // 解碼器的鎖放開之後才送命令。工作階段還沒啟動時這是空動作
        if needs_keyframe {
            h.send(EngineCommand::RequestKeyframe);
        }
    }));
}

/// App 在 offer 裡要求的畫面大小。只在 SPS 讀不出大小時拿來設定解碼器
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_taildesk_mobile_NativeBridge_setRequestedViewport(
    _env: JNIEnv<'_>,
    _cls: JClass<'_>,
    handle: jlong,
    width: jint,
    height: jint,
) {
    let _ = catch_unwind(AssertUnwindSafe(|| {
        if let Some(h) = unsafe { handle_ref(handle) } {
            lock_decoder(&h.android_decoder)
                .set_requested_viewport(dimension_from_java(width), dimension_from_java(height));
        }
    }));
}

fn start_android(env: &mut JNIEnv<'_>, handle: jlong, answer_sdp: &JString<'_>, listener: Option<JavaListener>) -> jint {
    let Some(h) = (unsafe { handle_ref(handle) }) else {
        return start_status::NULL_ARGUMENT;
    };
    let Ok(ans): Result<String, _> = env.get_string(answer_sdp).map(Into::into) else {
        return start_status::BAD_UTF8;
    };
    h.start(&ans, AndroidCallbacks::new(&h.android_decoder, listener))
}

/// `external fun startAndroidSession(handle: Long, answerSdp: String): Int`（沒有 Listener 的舊宣告）
#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_com_taildesk_mobile_NativeBridge_startAndroidSession__JLjava_lang_String_2<
    'a,
>(
    mut env: JNIEnv<'a>,
    _cls: JClass<'a>,
    handle: jlong,
    answer_sdp: JString<'a>,
) -> jint {
    catch_unwind(AssertUnwindSafe(|| start_android(&mut env, handle, &answer_sdp, None)))
        .unwrap_or(start_status::PANIC)
}

/// `external fun startAndroidSession(handle: Long, answerSdp: String, listener: Listener?): Int`
#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_com_taildesk_mobile_NativeBridge_startAndroidSession__JLjava_lang_String_2Lcom_taildesk_mobile_NativeBridge_00024Listener_2<
    'a,
>(
    mut env: JNIEnv<'a>,
    _cls: JClass<'a>,
    handle: jlong,
    answer_sdp: JString<'a>,
    listener: JObject<'a>,
) -> jint {
    catch_unwind(AssertUnwindSafe(|| {
        let java_listener = JavaListener::new(&env, &listener);
        start_android(&mut env, handle, &answer_sdp, java_listener)
    }))
    .unwrap_or(start_status::PANIC)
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
    // 超出 u8 的按鍵編號不能截斷成別的按鍵
    if let Ok(button) = u8::try_from(btn) {
        tr_session_mouse_button(handle as *mut TrSessionHandle, down != 0, button, x, y);
    }
}

/// `external fun wheel(handle: Long, dx: Float, dy: Float)`（舊宣告，單位固定是像素）
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_taildesk_mobile_NativeBridge_wheel__JFF(
    _env: JNIEnv<'_>,
    _cls: JClass<'_>,
    handle: jlong,
    dx: jfloat,
    dy: jfloat,
) {
    tr_session_wheel(handle as *mut TrSessionHandle, dx, dy, true);
}

/// `external fun wheel(handle: Long, dx: Float, dy: Float, pixelUnits: Boolean)`
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_taildesk_mobile_NativeBridge_wheel__JFFZ(
    _env: JNIEnv<'_>,
    _cls: JClass<'_>,
    handle: jlong,
    dx: jfloat,
    dy: jfloat,
    pixel_units: jboolean,
) {
    tr_session_wheel(handle as *mut TrSessionHandle, dx, dy, pixel_units != 0);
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
    // panic 不能穿過 JNI 邊界；`code` 是 null 或讀不到字串時什麼都不送
    let _ = catch_unwind(AssertUnwindSafe(|| {
        if code.is_null() {
            return;
        }
        if let Ok(s) = env.get_string(&code) {
            let rs: String = s.into();
            if let Ok(cs) = CString::new(rs) {
                unsafe {
                    tr_session_key(
                        handle as *mut TrSessionHandle,
                        down != 0,
                        repeat != 0,
                        cs.as_ptr(),
                    );
                }
            }
        }
    }));
}

/// 雙指捏合，位置是目前的游標。phase：0 開始、1 變化、2 結束；amount 是這一步放大多少（0.1 是一成）
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_taildesk_mobile_NativeBridge_magnify(
    _env: JNIEnv<'_>,
    _cls: JClass<'_>,
    handle: jlong,
    phase: jint,
    amount: jfloat,
) {
    tr_session_magnify(handle as *mut TrSessionHandle, phase, amount);
}

/// 放開所有還按著的滑鼠鍵和按鍵，修飾鍵歸零
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_taildesk_mobile_NativeBridge_releaseHeld(
    _env: JNIEnv<'_>,
    _cls: JClass<'_>,
    handle: jlong,
) {
    tr_session_release_held(handle as *mut TrSessionHandle);
}

/// App 回到前景：主機 1.2 秒內沒有動靜就用 onSessionEnded(4) 結束
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_taildesk_mobile_NativeBridge_checkAlive(
    _env: JNIEnv<'_>,
    _cls: JClass<'_>,
    handle: jlong,
) {
    tr_session_check_alive(handle as *mut TrSessionHandle);
}

/// 修飾鍵位元：Shift 1、Ctrl 2、Alt 4、Meta 8、CapsLock 16
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_taildesk_mobile_NativeBridge_setModifiers(
    _env: JNIEnv<'_>,
    _cls: JClass<'_>,
    handle: jlong,
    mods: jint,
) {
    tr_session_set_modifiers(handle as *mut TrSessionHandle, (mods & 0xff) as u8);
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_taildesk_mobile_NativeBridge_requestKeyframe(
    _env: JNIEnv<'_>,
    _cls: JClass<'_>,
    handle: jlong,
) {
    tr_session_request_keyframe(handle as *mut TrSessionHandle);
}

#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_com_taildesk_mobile_NativeBridge_sendText<'a>(
    mut env: JNIEnv<'a>,
    _cls: JClass<'a>,
    handle: jlong,
    text: JString<'a>,
) {
    // panic 不能穿過 JNI 邊界；`text` 是 null 或讀不到字串時什麼都不送
    let _ = catch_unwind(AssertUnwindSafe(|| {
        if text.is_null() {
            return;
        }
        if let Ok(s) = env.get_string(&text) {
            let rs: String = s.into();
            if let Ok(cs) = CString::new(rs) {
                unsafe { tr_session_text_input(handle as *mut TrSessionHandle, cs.as_ptr()) };
            }
        }
    }));
}

/// platform 是 `/api/status` 的 `platform`（"macos"、"windows"、"linux"）；不認得的當成不知道
#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_com_taildesk_mobile_NativeBridge_setHostPlatform<'a>(
    mut env: JNIEnv<'a>,
    _cls: JClass<'a>,
    handle: jlong,
    platform: JString<'a>,
) {
    let _ = catch_unwind(AssertUnwindSafe(|| {
        let Some(h) = (unsafe { handle_ref(handle) }) else {
            return;
        };
        let parsed = if platform.is_null() {
            HostPlatform::Unknown
        } else {
            match env.get_string(&platform) {
                Ok(s) => HostPlatform::from_status(&String::from(s)),
                Err(_) => HostPlatform::Unknown,
            }
        };
        h.set_host_platform(parsed);
    }));
}

/// mode：0 文字、1 按鍵；其他值當成沒設定，維持現況
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_taildesk_mobile_NativeBridge_setTextInputMode(
    _env: JNIEnv<'_>,
    _cls: JClass<'_>,
    handle: jlong,
    mode: jint,
) {
    let _ = catch_unwind(AssertUnwindSafe(|| {
        let Some(h) = (unsafe { handle_ref(handle) }) else {
            return;
        };
        if let Some(mode) = tr_input::TextInputMode::from_code(mode) {
            h.set_text_input_mode(mode);
        }
    }));
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_taildesk_mobile_NativeBridge_sendSas(
    _env: JNIEnv<'_>,
    _cls: JClass<'_>,
    handle: jlong,
) {
    tr_session_send_sas(handle as *mut TrSessionHandle);
}

/// 連線中途才要主機的聲音。邀請從 onHostMessage 的 `event_kind::SOUND_OFFER` 回來；已經有聲音就什麼都不做
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_taildesk_mobile_NativeBridge_offerSound(
    _env: JNIEnv<'_>,
    _cls: JClass<'_>,
    handle: jlong,
) {
    crate::send_to(handle as *mut TrSessionHandle, EngineCommand::OfferSound);
}

/// 主機對那份邀請的回答（SDP）
#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_com_taildesk_mobile_NativeBridge_acceptSound<'a>(
    mut env: JNIEnv<'a>,
    _cls: JClass<'a>,
    handle: jlong,
    answer_sdp: JString<'a>,
) {
    let _ = catch_unwind(AssertUnwindSafe(|| {
        if answer_sdp.is_null() {
            return;
        }
        if let Ok(s) = env.get_string(&answer_sdp) {
            let answer_sdp = String::from(s);
            crate::send_to(handle as *mut TrSessionHandle, EngineCommand::AcceptSound { answer_sdp });
        }
    }));
}

/// 回 -1 代表不要再重連
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_taildesk_mobile_NativeBridge_reconnectDelayMs(
    _env: JNIEnv<'_>,
    _cls: JClass<'_>,
    attempt: jint,
    is_direct_mode: jboolean,
) -> jlong {
    tr_reconnect_delay_ms(attempt_from_java(attempt), is_direct_mode != 0)
}

fn float_array(env: &JNIEnv<'_>, values: Option<&[f32]>) -> jfloatArray {
    let Some(values) = values else {
        return ptr::null_mut();
    };
    let Ok(array) = env.new_float_array(values.len() as i32) else {
        return ptr::null_mut();
    };
    if env.set_float_array_region(&array, 0, values).is_err() {
        return ptr::null_mut();
    }
    array.into_raw()
}

/// 回 `[x, y, width, height]`；參數不合理回 null
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_taildesk_mobile_NativeBridge_videoRectInView<'a>(
    env: JNIEnv<'a>,
    _cls: JClass<'a>,
    video_w: jint,
    video_h: jint,
    view_w: jfloat,
    view_h: jfloat,
) -> jfloatArray {
    catch_unwind(AssertUnwindSafe(|| {
        let rect = rect_for_java(video_w, video_h, view_w, view_h);
        float_array(&env, rect.as_ref().map(<[f32; 4]>::as_slice))
    }))
    .unwrap_or(ptr::null_mut())
}

/// 回 `[xNorm, yNorm, inside]`，inside 是 1（在畫面上）或 0（在黑邊上）；參數不合理回 null
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_taildesk_mobile_NativeBridge_viewPointToVideo<'a>(
    env: JNIEnv<'a>,
    _cls: JClass<'a>,
    video_w: jint,
    video_h: jint,
    view_w: jfloat,
    view_h: jfloat,
    view_x: jfloat,
    view_y: jfloat,
) -> jfloatArray {
    catch_unwind(AssertUnwindSafe(|| {
        let point = point_for_java(video_w, video_h, view_w, view_h, view_x, view_y);
        float_array(&env, point.as_ref().map(<[f32; 3]>::as_slice))
    }))
    .unwrap_or(ptr::null_mut())
}

#[unsafe(no_mangle)]
pub unsafe extern "system" fn Java_com_taildesk_mobile_NativeBridge_destroySession(
    _env: JNIEnv<'_>,
    _cls: JClass<'_>,
    handle: jlong,
) {
    unsafe { tr_session_destroy(handle as *mut TrSessionHandle) };
}
