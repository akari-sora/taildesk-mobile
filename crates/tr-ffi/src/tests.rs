//! C API 的單元測試。只綁本機回送位址（驗證聲音開關的那一個照 App 的走法綁，但什麼都不送），answer 由本機另一個 str0m 實例產生，不連任何主機。

use super::*;
use std::sync::Arc;
use std::time::{Duration, Instant};

type Events = Mutex<Vec<(i32, String)>>;

extern "C" fn ignore_video(
    _user_data: *mut c_void,
    _is_hevc: bool,
    _is_keyframe: bool,
    _vps_ptr: *const u8,
    _vps_len: usize,
    _sps_ptr: *const u8,
    _sps_len: usize,
    _pps_ptr: *const u8,
    _pps_len: usize,
    _hvcc_ptr: *const u8,
    _hvcc_len: usize,
    _pts_90khz: u64,
) {
}

extern "C" fn record_event(user_data: *mut c_void, event_kind: i32, detail_utf8: *const c_char) {
    let events = unsafe { &*(user_data as *const Events) };
    let detail = unsafe { CStr::from_ptr(detail_utf8) }.to_string_lossy().into_owned();
    events.lock().unwrap().push((event_kind, detail));
}

fn loopback_handle() -> (*mut TrSessionHandle, String) {
    let socket = mio::net::UdpSocket::bind("127.0.0.1:0".parse().unwrap()).unwrap();
    let addr = socket.local_addr().unwrap();
    let prepared = PreparedRtcSession::create(socket, &[addr], None, false).unwrap();
    let offer = prepared.offer_sdp.clone();
    (Box::into_raw(Box::new(TrSessionHandle::from_prepared(prepared))), offer)
}

/// 語法正確的 answer。對端沒有候選位址，所以連線永遠不會建立
fn local_answer(offer_sdp: &str) -> CString {
    let mut peer = str0m::Rtc::builder()
        .set_crypto_provider(Arc::new(str0m::crypto::from_feature_flags()))
        .build(Instant::now());
    let offer = str0m::change::SdpOffer::from_sdp_string(offer_sdp).unwrap();
    let answer = peer.sdp_api().accept_offer(offer).unwrap();
    CString::new(answer.to_sdp_string()).unwrap()
}

fn start(handle: *mut TrSessionHandle, answer: &CStr, events: &Events) -> i32 {
    unsafe {
        tr_session_start_ios(
            handle,
            answer.as_ptr(),
            events as *const Events as *mut c_void,
            Some(ignore_video),
            Some(record_event),
        )
    }
}

/// 把每一個送命令的匯出函式都呼叫一次
fn call_every_command(handle: *mut TrSessionHandle) {
    let code = CString::new("KeyA").unwrap();
    let text = CString::new("hi").unwrap();
    let platform = CString::new("windows").unwrap();
    tr_session_notify_first_frame_decoded(handle);
    tr_session_request_keyframe(handle);
    tr_session_pointer_move(handle, 0.5, 0.5);
    tr_session_mouse_button(handle, true, 0, 0.5, 0.5);
    tr_session_mouse_button(handle, false, 0, 0.5, 0.5);
    tr_session_mouse_button(handle, true, 200, 0.5, 0.5);
    tr_session_wheel(handle, 0.0, 12.0, true);
    tr_session_set_modifiers(handle, 0);
    tr_session_send_sas(handle);
    unsafe {
        tr_session_key(handle, true, false, code.as_ptr());
        tr_session_key(handle, false, false, code.as_ptr());
        tr_session_key(handle, true, false, ptr::null());
        tr_session_text_input(handle, text.as_ptr());
        tr_session_text_input(handle, ptr::null());
        tr_session_set_host_platform(handle, platform.as_ptr());
        tr_session_set_host_platform(handle, ptr::null());
    }
}

fn wait_for_event(events: &Events, kind: i32) -> Option<String> {
    let deadline = Instant::now() + Duration::from_secs(10);
    loop {
        if let Some((_, detail)) = events.lock().unwrap().iter().find(|(k, _)| *k == kind) {
            return Some(detail.clone());
        }
        if Instant::now() >= deadline {
            return None;
        }
        std::thread::sleep(Duration::from_millis(5));
    }
}

#[test]
fn null_handles_are_ignored_by_every_function() {
    let events = Events::default();
    let answer = CString::new("v=0").unwrap();
    call_every_command(ptr::null_mut());
    assert_eq!(start(ptr::null_mut(), &answer, &events), start_status::NULL_ARGUMENT);
    unsafe { tr_session_destroy(ptr::null_mut()) };
    unsafe { tr_free_string(ptr::null_mut()) };
    assert!(events.lock().unwrap().is_empty());
}

#[test]
fn prepare_gives_both_the_handle_and_the_offer_or_neither() {
    // 沒有地方放 offer：還沒綁 socket 就回空指標
    assert!(unsafe { tr_session_prepare(false, false, ptr::null(), 0, ptr::null_mut()) }.is_null());

    let loopback = || {
        let socket = mio::net::UdpSocket::bind("127.0.0.1:0".parse().unwrap()).unwrap();
        let addr = socket.local_addr().unwrap();
        PreparedRtcSession::create(socket, &[addr], None, false).unwrap()
    };

    let prepared = loopback();
    let expected = prepared.offer_sdp.clone();
    let mut offer: *mut c_char = ptr::null_mut();
    let handle = unsafe { hand_out_prepared(prepared, &mut offer) };
    assert!(!handle.is_null() && !offer.is_null());
    assert_eq!(unsafe { CStr::from_ptr(offer) }.to_str().unwrap(), expected);
    unsafe { tr_free_string(offer) };
    unsafe { tr_session_destroy(handle) };

    // offer 中間有 NUL：不給 handle、不寫輸出。工作階段的所有權已經交進去，在裡面被丟掉
    let mut prepared = loopback();
    prepared.offer_sdp.insert(3, '\0');
    let mut offer: *mut c_char = ptr::null_mut();
    assert!(unsafe { hand_out_prepared(prepared, &mut offer) }.is_null());
    assert!(offer.is_null());
}

#[test]
fn an_event_whose_detail_holds_a_nul_is_still_delivered() {
    assert_eq!(event_detail("plain").to_str().unwrap(), "plain");
    assert_eq!(event_detail("").to_str().unwrap(), "");
    assert_eq!(event_detail("a\0b\0").to_str().unwrap(), "a\u{fffd}b\u{fffd}");

    let events = Events::default();
    let mut bridge = IosCallbackBridge {
        user_data: SendPtr(&events as *const Events as *mut c_void),
        on_video: ignore_video,
        on_event: record_event,
    };
    bridge.on_error("dtls\0failed".to_string());
    bridge.on_host_message(InboundHostMessage::CursorShape {
        cursor: "\0".to_string(),
        extra: Default::default(),
    });
    assert_eq!(
        *events.lock().unwrap(),
        vec![
            (event_kind::ERROR, "dtls\u{fffd}failed".to_string()),
            (event_kind::CURSOR_SHAPE, "\u{fffd}".to_string()),
        ]
    );
}

#[test]
fn files_copied_on_the_host_reach_the_app_as_json() {
    let files = InboundHostMessage::ClipboardFiles(vec![tr_proto::control::OfferedFile {
        name: "報告 \"1\".pdf".into(),
        size: 5_000_000_000,
        token: "t1".into(),
    }]);
    let (kind, detail) = host_event(files).unwrap();
    assert_eq!(kind, event_kind::CLIPBOARD_FILES);
    assert_eq!(detail, r#"[{"name":"報告 \"1\".pdf","size":5000000000,"token":"t1"}]"#);
}

#[test]
fn a_null_or_non_utf8_answer_leaves_the_session_startable() {
    let events = Events::default();
    let (handle, offer) = loopback_handle();
    let code = unsafe {
        tr_session_start_ios(handle, ptr::null(), ptr::null_mut(), Some(ignore_video), Some(record_event))
    };
    assert_eq!(code, start_status::NULL_ARGUMENT);
    let not_utf8 = CString::new(vec![0xff, 0xfe]).unwrap();
    assert_eq!(start(handle, &not_utf8, &events), start_status::BAD_UTF8);
    assert_eq!(start(handle, &local_answer(&offer), &events), start_status::OK);
    unsafe { tr_session_destroy(handle) };
}

#[test]
fn a_null_callback_is_refused_and_leaves_the_session_startable() {
    // 空的函式指標和 None 是同一個位元樣式，C 那邊傳 NULL 進來就是 None
    assert_eq!(std::mem::size_of::<Option<TrEventCallback>>(), std::mem::size_of::<TrEventCallback>());
    assert_eq!(std::mem::size_of::<Option<TrIosVideoCallback>>(), std::mem::size_of::<*const c_void>());

    let events = Events::default();
    let (handle, offer) = loopback_handle();
    let answer = local_answer(&offer);
    let user_data = &events as *const Events as *mut c_void;
    let try_start = |on_video: Option<TrIosVideoCallback>, on_event: Option<TrEventCallback>| unsafe {
        tr_session_start_ios(handle, answer.as_ptr(), user_data, on_video, on_event)
    };
    assert_eq!(try_start(None, Some(record_event)), start_status::NULL_ARGUMENT);
    assert_eq!(try_start(Some(ignore_video), None), start_status::NULL_ARGUMENT);
    assert_eq!(try_start(None, None), start_status::NULL_ARGUMENT);

    // 照 C 呼叫端看到的型別（回呼是一般的指標）傳真正的 NULL 進來
    type StartAsC =
        unsafe extern "C" fn(*mut TrSessionHandle, *const c_char, *mut c_void, *const c_void, *const c_void) -> i32;
    type StartAsRust = unsafe extern "C" fn(
        *mut TrSessionHandle,
        *const c_char,
        *mut c_void,
        Option<TrIosVideoCallback>,
        Option<TrEventCallback>,
    ) -> i32;
    // SAFETY: Option<extern "C" fn> 保證和可為空的函式指標同一個表示法，所以兩個型別的 ABI 相同
    let start_as_c: StartAsC = unsafe { std::mem::transmute(tr_session_start_ios as StartAsRust) };
    let code = unsafe { start_as_c(handle, answer.as_ptr(), user_data, ptr::null(), ptr::null()) };
    assert_eq!(code, start_status::NULL_ARGUMENT);

    // 工作階段沒被用掉
    assert_eq!(try_start(Some(ignore_video), Some(record_event)), start_status::OK);
    unsafe { tr_session_destroy(handle) };
}

#[test]
fn a_rejected_answer_uses_up_the_session() {
    let events = Events::default();
    let (handle, offer) = loopback_handle();
    let garbage = CString::new("this is not sdp").unwrap();
    assert_eq!(start(handle, &garbage, &events), start_status::START_FAILED);
    // 工作階段已經用掉，之後連正確的 answer 也不行
    assert_eq!(start(handle, &local_answer(&offer), &events), start_status::NOT_PREPARED);
    call_every_command(handle);
    unsafe { tr_session_destroy(handle) };
    assert!(events.lock().unwrap().is_empty());
}

#[test]
fn a_second_start_is_refused_and_a_local_destroy_sends_no_end_event() {
    let events = Events::default();
    let (handle, offer) = loopback_handle();
    let answer = local_answer(&offer);
    assert_eq!(start(handle, &answer, &events), start_status::OK);
    assert_eq!(start(handle, &answer, &events), start_status::NOT_PREPARED);
    call_every_command(handle);
    // destroy 會等 IO 執行緒結束，所以回來之後事件已經到齊
    unsafe { tr_session_destroy(handle) };
    let seen = events.lock().unwrap();
    assert!(
        seen.iter().all(|(k, _)| *k != event_kind::ERROR && *k != event_kind::CONNECTION_LOST),
        "{seen:?}"
    );
}

#[test]
fn calls_after_the_state_was_taken_do_nothing() {
    let events = Events::default();
    let (handle, offer) = loopback_handle();
    let answer = local_answer(&offer);
    assert_eq!(start(handle, &answer, &events), start_status::OK);
    // destroy 的前半段：狀態被拿走、IO 執行緒結束，記憶體還在
    unsafe { &*handle }.close();
    let before = events.lock().unwrap().len();
    call_every_command(handle);
    assert_eq!(start(handle, &answer, &events), start_status::NOT_PREPARED);
    unsafe { &*handle }.close();
    assert_eq!(events.lock().unwrap().len(), before);
    unsafe { tr_session_destroy(handle) };
}

#[test]
fn a_prepared_handle_can_be_destroyed_without_starting() {
    let (handle, _offer) = loopback_handle();
    call_every_command(handle);
    unsafe { tr_session_destroy(handle) };
}

#[test]
fn commands_from_several_threads_while_starting_do_not_race() {
    let events = Events::default();
    let (handle, offer) = loopback_handle();
    let answer = local_answer(&offer);
    let addr = handle as usize;
    std::thread::scope(|scope| {
        for _ in 0..4 {
            scope.spawn(move || {
                for _ in 0..200 {
                    call_every_command(addr as *mut TrSessionHandle);
                }
            });
        }
        let results: Vec<i32> = (0..3).map(|_| start(handle, &answer, &events)).collect();
        assert_eq!(results, vec![start_status::OK, start_status::NOT_PREPARED, start_status::NOT_PREPARED]);
    });
    unsafe { tr_session_destroy(handle) };
}

#[test]
fn host_platform_set_before_start_decides_how_text_is_sent() {
    let events = Events::default();
    let (handle, offer) = loopback_handle();
    let linux = CString::new("Linux").unwrap();
    let text = CString::new("ok測試").unwrap();
    unsafe { tr_session_set_host_platform(handle, linux.as_ptr()) };
    assert_eq!(start(handle, &local_answer(&offer), &events), start_status::OK);
    unsafe { tr_session_text_input(handle, text.as_ptr()) };
    assert_eq!(wait_for_event(&events, event_kind::TEXT_NOT_SENT).as_deref(), Some("2"));

    // 改成不認得的平台就回到 JSON text，不再回報
    let unknown = CString::new("plan9").unwrap();
    unsafe { tr_session_set_host_platform(handle, unknown.as_ptr()) };
    unsafe { tr_session_text_input(handle, text.as_ptr()) };
    unsafe { tr_session_destroy(handle) };
    let seen = events.lock().unwrap();
    assert_eq!(seen.iter().filter(|(k, _)| *k == event_kind::TEXT_NOT_SENT).count(), 1, "{seen:?}");
}

#[test]
fn reconnect_delay_follows_the_schedule_and_then_gives_up() {
    assert_eq!(tr_reconnect_delay_ms(0, false), 500);
    assert_eq!(tr_reconnect_delay_ms(1, false), 1_000);
    assert_eq!(tr_reconnect_delay_ms(0, true), 2_000);
    assert_eq!(tr_reconnect_delay_ms(6, false), 30_000);
    assert_eq!(tr_reconnect_delay_ms(u32::MAX, false), -1);
    for attempt in 0..64 {
        let expected = next_reconnect_delay_ms(attempt, false).map_or(-1, |ms| ms as i64);
        assert_eq!(tr_reconnect_delay_ms(attempt, false), expected);
    }
}

#[test]
fn video_rect_and_point_mapping_through_the_c_functions() {
    let (mut x, mut y, mut w, mut h) = (-1.0f32, -1.0f32, -1.0f32, -1.0f32);
    // 16:9 的畫面放進正方形的 View：上下留黑邊
    assert!(unsafe { tr_video_rect_in_view(1920, 1080, 1000.0, 1000.0, &mut x, &mut y, &mut w, &mut h) });
    assert_eq!((x, y, w, h), (0.0, 218.75, 1000.0, 562.5));

    let (mut nx, mut ny) = (-1.0f32, -1.0f32);
    let inside = unsafe { tr_view_point_to_video(1920, 1080, 1000.0, 1000.0, 500.0, 500.0, &mut nx, &mut ny) };
    assert_eq!((inside, nx, ny), (1, 0.5, 0.5));
    // 點在上方黑邊：回 0，座標夾到畫面上緣
    let inside = unsafe { tr_view_point_to_video(1920, 1080, 1000.0, 1000.0, 250.0, 10.0, &mut nx, &mut ny) };
    assert_eq!((inside, nx, ny), (0, 0.25, 0.0));

    // 不合理的參數和空指標：不寫輸出
    let (mut a, mut b) = (7.0f32, 7.0f32);
    assert_eq!(unsafe { tr_view_point_to_video(0, 1080, 1000.0, 1000.0, 1.0, 1.0, &mut a, &mut b) }, -1);
    assert_eq!(unsafe { tr_view_point_to_video(1920, 1080, f32::NAN, 1000.0, 1.0, 1.0, &mut a, &mut b) }, -1);
    assert_eq!(unsafe { tr_view_point_to_video(1920, 1080, 1000.0, 1000.0, 1.0, 1.0, ptr::null_mut(), &mut b) }, -1);
    assert_eq!((a, b), (7.0, 7.0));
    assert!(!unsafe { tr_video_rect_in_view(1920, 0, 1000.0, 1000.0, &mut x, &mut y, &mut w, &mut h) });
    assert!(!unsafe { tr_video_rect_in_view(1920, 1080, 1000.0, 1000.0, &mut x, ptr::null_mut(), &mut w, &mut h) });
    assert_eq!((x, y, w, h), (0.0, 218.75, 1000.0, 562.5));
}

#[test]
fn probe_returns_a_json_array_that_can_be_freed() {
    let json = tr_probe_interfaces_json();
    assert!(!json.is_null());
    let text = unsafe { CStr::from_ptr(json) }.to_str().unwrap().to_string();
    unsafe { tr_free_string(json) };
    assert!(serde_json::from_str::<serde_json::Value>(&text).unwrap().is_array());
}

/// 主機換人時送的兩句話要變成 App 看得到的事件；數字和 `taildesk_ffi.h`、`NativeBridge.kt` 一樣
#[test]
fn the_end_of_a_session_by_the_host_reaches_the_app() {
    let event = |text| host_event(tr_proto::control::parse_host_message(text)).map(|(kind, _)| kind);
    assert_eq!(event("session-replaced"), Some(14));
    assert_eq!(event("direction-switched"), Some(15));
    assert_eq!(event("something-else"), None);
}

/// The iPhone app and an Android app with the switch off must not get a sound track they do not play
#[test]
fn only_the_switch_puts_sound_into_the_offer() {
    let offer = |make: &dyn Fn(*mut *mut c_char) -> *mut TrSessionHandle| {
        let mut sdp: *mut c_char = ptr::null_mut();
        let handle = make(&mut sdp);
        assert!(!handle.is_null());
        let text = unsafe { CStr::from_ptr(sdp) }.to_str().unwrap().to_string();
        unsafe {
            tr_free_string(sdp);
            tr_session_destroy(handle);
        }
        text
    };
    let sound = |on: bool| offer(&|out| unsafe { prepare(false, false, ptr::null(), 0, on, out) });
    assert!(!offer(&|out| unsafe { tr_session_prepare(false, false, ptr::null(), 0, out) }).contains("m=audio"));
    assert!(!sound(false).contains("m=audio"));
    assert!(sound(true).contains("m=audio"));
}
