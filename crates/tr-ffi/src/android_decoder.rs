//! AMediaCodec 硬體解碼的輸入端：設定解碼器、餵畫面。輸出端在 `android_output`，是另一條執行緒。
//!
//! 要怎麼做的判斷都在 `decoder_logic`（有單元測試），這裡只照結論去呼叫 NDK。

use crate::decoder_logic::{
    ConfigKey, DecodeStatus, DecoderGate, FrameDecision, INFO_OUTPUT_BUFFERS_CHANGED,
    INFO_OUTPUT_FORMAT_CHANGED, INFO_TRY_AGAIN_LATER, INPUT_DEQUEUE_TIMEOUT_US, InputPlan, config_differs,
    configure_size, input_size_hint, low_latency_options, next_configure_attempt, plan_input, pts_90khz_to_us,
};
use crate::android_output::{OutputShared, OutputThread};
use ndk_sys::*;
use std::ffi::{CStr, c_char, c_int};
use std::ptr;
use std::sync::Arc;
use std::sync::atomic::{AtomicBool, Ordering};
use tr_proto::video::{ParsedAccessUnit, VideoCodecKind};

// `decoder_logic` 裡寫死的數字要和 NDK 的一樣，不一樣就不讓它編過
const _: () = {
    assert!(AMEDIACODEC_INFO_TRY_AGAIN_LATER as isize == INFO_TRY_AGAIN_LATER);
    assert!(AMEDIACODEC_INFO_OUTPUT_FORMAT_CHANGED as isize == INFO_OUTPUT_FORMAT_CHANGED);
    assert!(AMEDIACODEC_INFO_OUTPUT_BUFFERS_CHANGED as isize == INFO_OUTPUT_BUFFERS_CHANGED);
};

/// 用了晶片廠的低延遲選項之後解碼器出過錯。整個程式共用：連線重來時是新的 `AndroidHardwareDecoder`
static VENDOR_OPTIONS_FAILED: AtomicBool = AtomicBool::new(false);

unsafe extern "C" {
    // bionic 的函式。桌面上的 libc 沒有，寫在這裡，桌面才能做型別檢查
    fn __system_property_get(name: *const c_char, value: *mut c_char) -> c_int;
}

/// 手機的 API 等級；讀不出來是 0
fn api_level() -> i32 {
    // sys/system_properties.h 的 PROP_VALUE_MAX
    let mut value = [0u8; 92];
    // SAFETY：系統最多寫 PROP_VALUE_MAX 個位元組，包含結尾的 0
    unsafe { __system_property_get(c"ro.build.version.sdk".as_ptr(), value.as_mut_ptr().cast()) };
    CStr::from_bytes_until_nul(&value).ok().and_then(|v| v.to_str().ok()?.parse().ok()).unwrap_or(0)
}

pub struct AndroidHardwareDecoder {
    codec: *mut AMediaCodec,
    window: *mut ANativeWindow,
    config: Option<ConfigKey>,
    gate: DecoderGate,
    /// 下一張關鍵幀一定要重設解碼器（輸入緩衝區太小之後）
    force_reconfigure: bool,
    max_input_size: Option<i32>,
    /// 解碼器肯接受的是第幾次嘗試的選項。之後重新設定從這裡開始，不要每張關鍵幀都先被拒絕一次
    configure_attempt: u8,
    requested_viewport: Option<(u32, u32)>,
    /// 解碼器跑著的時候才有。丟掉它會等輸出執行緒結束，一定要在 stop 之前
    output: Option<OutputThread>,
    shared: Arc<OutputShared>,
    /// 現在這個解碼器是用晶片廠的低延遲選項設定的
    vendor_options: bool,
    pub codec_name: String,
}

// 兩個指標只在持有外層 Mutex 時使用
unsafe impl Send for AndroidHardwareDecoder {}

impl Default for AndroidHardwareDecoder {
    fn default() -> Self {
        Self::new()
    }
}

impl AndroidHardwareDecoder {
    /// 一開始沒有 Surface 也沒有解碼器
    pub fn new() -> Self {
        Self {
            codec: ptr::null_mut(),
            window: ptr::null_mut(),
            config: None,
            gate: DecoderGate::new(),
            force_reconfigure: false,
            max_input_size: None,
            configure_attempt: 0,
            requested_viewport: None,
            output: None,
            shared: Arc::default(),
            vendor_options: false,
            codec_name: String::new(),
        }
    }

    /// 輸出端的回呼和解碼時間；解碼器重設之後還是同一份
    pub fn output_shared(&self) -> &Arc<OutputShared> {
        &self.shared
    }

    /// App 在 offer 裡要求的畫面大小。只在 SPS 讀不出大小時拿來設定解碼器
    pub fn set_requested_viewport(&mut self, width: u32, height: u32) {
        self.requested_viewport = if width > 0 && height > 0 { Some((width, height)) } else { None };
    }

    /// 換 Surface（螢幕旋轉、摺疊機內外螢幕切換、App 進背景）。
    ///
    /// 傳空指標代表 Surface 沒了：解碼器一定要放掉，因為它還握著舊的 Surface；
    /// 下次接上之後要從關鍵幀重新開始。這個函式會接手 `new_window` 的那一個參考計數。
    ///
    /// 回傳值：接上了 Surface 而且解碼器正在等關鍵幀（呼叫端應該向主機要一張）。
    ///
    /// # Safety
    /// `new_window` 是空指標，或是 `ANativeWindow_fromSurface` 拿到、還沒被釋放的指標。
    pub unsafe fn update_surface(&mut self, new_window: *mut ANativeWindow) -> bool {
        let old_window = std::mem::replace(&mut self.window, new_window);
        if new_window.is_null() {
            self.release_codec();
            self.gate.require_keyframe();
        } else if !self.codec.is_null() {
            let st = unsafe { AMediaCodec_setOutputSurface(self.codec, new_window) };
            if st != media_status_t::AMEDIA_OK {
                // 換不過去就整個重來，下一張關鍵幀會重新設定
                self.release_codec();
                self.gate.require_keyframe();
            }
        }
        if !old_window.is_null() {
            unsafe { ANativeWindow_release(old_window) };
        }
        // 有 Surface 可以畫、但還在等關鍵幀：呼叫端該去要一張
        !new_window.is_null() && self.gate.awaiting_keyframe()
    }

    /// 建好、設定好、已經開始的解碼器。失敗時自己收乾淨
    unsafe fn open_codec(
        &mut self,
        key: &ConfigKey,
        (width, height): (u32, u32),
        attempt: u8,
    ) -> Result<*mut AMediaCodec, String> {
        let mime = match key.codec {
            VideoCodecKind::Hevc => c"video/hevc",
            VideoCodecKind::H264 => c"video/avc",
        };
        self.vendor_options = false;

        unsafe {
            let codec = AMediaCodec_createDecoderByType(mime.as_ptr());
            if codec.is_null() {
                return Err(format!("AMediaCodec_createDecoderByType failed for {:?}", key.codec));
            }

            let mut name_ptr: *mut c_char = ptr::null_mut();
            if AMediaCodec_getName(codec, &mut name_ptr) == media_status_t::AMEDIA_OK && !name_ptr.is_null() {
                self.codec_name = CStr::from_ptr(name_ptr).to_string_lossy().into_owned();
                AMediaCodec_releaseName(codec, name_ptr);
            }

            let fmt = AMediaFormat_new();
            if fmt.is_null() {
                AMediaCodec_delete(codec);
                return Err("AMediaFormat_new failed".to_string());
            }
            AMediaFormat_setString(fmt, c"mime".as_ptr(), mime.as_ptr());
            AMediaFormat_setInt32(fmt, c"width".as_ptr(), width as i32);
            AMediaFormat_setInt32(fmt, c"height".as_ptr(), height as i32);
            // 解好一張就給一張，加上即時排程的優先級。解碼器不讓這樣設定的話，下一次會少要求一點
            let failed = VENDOR_OPTIONS_FAILED.load(Ordering::Relaxed);
            for (name, value) in low_latency_options(attempt, api_level(), &self.codec_name, failed) {
                self.vendor_options |= name.to_bytes().starts_with(b"vendor.");
                AMediaFormat_setInt32(fmt, name.as_ptr(), value);
            }
            if let Some(size) = self.max_input_size {
                AMediaFormat_setInt32(fmt, c"max-input-size".as_ptr(), size);
            }

            // HEVC: VPS+SPS+PPS 串接進單一 csd-0；H.264: SPS 放 csd-0、PPS 放 csd-1
            AMediaFormat_setBuffer(fmt, c"csd-0".as_ptr(), key.csd0.as_ptr() as *const _, key.csd0.len());
            if let Some(csd1) = &key.csd1 {
                AMediaFormat_setBuffer(fmt, c"csd-1".as_ptr(), csd1.as_ptr() as *const _, csd1.len());
            }

            let st = AMediaCodec_configure(codec, fmt, self.window, ptr::null_mut(), 0);
            AMediaFormat_delete(fmt);
            if st != media_status_t::AMEDIA_OK {
                AMediaCodec_delete(codec);
                return Err(format!("AMediaCodec_configure failed: {:?}", st));
            }

            let st_start = AMediaCodec_start(codec);
            if st_start != media_status_t::AMEDIA_OK {
                AMediaCodec_delete(codec);
                return Err(format!("AMediaCodec_start failed: {:?}", st_start));
            }
            Ok(codec)
        }
    }

    unsafe fn configure(&mut self, au: &ParsedAccessUnit<'_>, key: ConfigKey) -> Result<(), String> {
        self.release_codec();
        let size = configure_size(au.dimensions(), self.requested_viewport);
        unsafe {
            // 有些解碼器不認得低延遲的選項，不是略過而是整個不讓設定；那就用新的解碼器、少要求一點再試一次
            let codec = loop {
                match self.open_codec(&key, size, self.configure_attempt) {
                    Ok(codec) => break codec,
                    Err(message) => match next_configure_attempt(self.configure_attempt, self.vendor_options) {
                        Some(next) => self.configure_attempt = next,
                        None => {
                            self.configure_attempt = 0;
                            return Err(message);
                        }
                    },
                }
            };
            self.codec = codec;
            match OutputThread::start(codec, Arc::clone(&self.shared)) {
                Ok(thread) => self.output = Some(thread),
                Err(message) => {
                    self.release_codec();
                    return Err(message);
                }
            }
        }
        self.config = Some(key);
        self.force_reconfigure = false;
        Ok(())
    }

    /// 把一張畫面交給解碼器。解好的畫面由輸出執行緒送到 Surface。
    ///
    /// # Safety
    /// 只能在持有這個解碼器的鎖時呼叫；Surface 在呼叫期間必須有效。
    pub unsafe fn decode_access_unit(
        &mut self,
        annexb: &[u8],
        au: &ParsedAccessUnit<'_>,
        pts_90khz: u64,
    ) -> DecodeStatus {
        // 只有參數集齊全的關鍵幀能（重新）設定解碼器
        let next_key = if au.is_keyframe && au.has_complete_param_sets() {
            au.build_android_csd().map(|(csd0, csd1)| ConfigKey { codec: au.codec, csd0, csd1 })
        } else {
            None
        };
        let differs = next_key
            .as_ref()
            .is_some_and(|key| config_differs(self.config.as_ref(), key, self.force_reconfigure));

        match self
            .gate
            .decide(!self.window.is_null(), !self.codec.is_null(), next_key.is_some(), differs)
        {
            FrameDecision::Dead => return DecodeStatus::Dead,
            FrameDecision::NoSurface => return DecodeStatus::NoSurface,
            FrameDecision::Skip => return DecodeStatus::SkippedAwaitingKeyframe,
            FrameDecision::Configure => {
                if let Some(key) = next_key
                    && let Err(message) = unsafe { self.configure(au, key) }
                {
                    return self.fail(au.codec, message);
                }
            }
            FrameDecision::Feed => {}
        }
        if self.codec.is_null() {
            // 閘門保證走不到這裡；真的走到也不能拿空指標去呼叫 NDK
            self.gate.require_keyframe();
            return DecodeStatus::DroppedNeedKeyframe("decoder not configured");
        }

        if let Some(message) = self.output.as_ref().and_then(OutputThread::failure) {
            return self.fail(au.codec, message);
        }
        match unsafe { self.feed_input(annexb, pts_90khz) } {
            Ok(None) => DecodeStatus::Queued,
            Ok(Some(reason)) => {
                self.gate.require_keyframe();
                DecodeStatus::DroppedNeedKeyframe(reason)
            }
            Err(message) => self.fail(au.codec, message),
        }
    }

    /// `Ok(Some(原因))` 代表這張畫面沒進解碼器，要等下一張關鍵幀
    unsafe fn feed_input(&mut self, annexb: &[u8], pts_90khz: u64) -> Result<Option<&'static str>, String> {
        if annexb.is_empty() {
            return Ok(None);
        }
        let pts_us = pts_90khz_to_us(pts_90khz);
        unsafe {
            let index = AMediaCodec_dequeueInputBuffer(self.codec, INPUT_DEQUEUE_TIMEOUT_US);
            let mut capacity: usize = 0;
            let buffer = if index >= 0 {
                AMediaCodec_getInputBuffer(self.codec, index as usize, &mut capacity)
            } else {
                ptr::null_mut()
            };
            let usable = if buffer.is_null() { None } else { Some(capacity) };

            match plan_input(index, usable, annexb.len()) {
                InputPlan::Fill(idx) => {
                    ptr::copy_nonoverlapping(annexb.as_ptr(), buffer, annexb.len());
                    if let Some(output) = &self.output {
                        output.fed(pts_us);
                    }
                    let st = AMediaCodec_queueInputBuffer(self.codec, idx, 0, annexb.len(), pts_us, 0);
                    if st != media_status_t::AMEDIA_OK {
                        return Err(format!("queueInputBuffer error: {:?}", st));
                    }
                    Ok(None)
                }
                InputPlan::DropNoBuffer => Ok(Some("no input buffer in time")),
                InputPlan::ReturnEmptyAndDrop(idx) => {
                    // 拿到的緩衝區一定要還回去（排一個長度 0 的進去），不然解碼器會少一個可用的
                    self.max_input_size = Some(input_size_hint(annexb.len()));
                    self.force_reconfigure = true;
                    let st = AMediaCodec_queueInputBuffer(self.codec, idx, 0, 0, pts_us, 0);
                    if st != media_status_t::AMEDIA_OK {
                        return Err(format!("queueInputBuffer (empty) error: {:?}", st));
                    }
                    Ok(Some("input buffer too small"))
                }
                InputPlan::Fatal(code) => Err(format!("dequeueInputBuffer error: {code}")),
            }
        }
    }

    /// 解碼器不能用了：放掉它，之後的畫面都直接丟掉
    fn fail(&mut self, codec: VideoCodecKind, message: String) -> DecodeStatus {
        if self.vendor_options {
            // 不知道是不是它害的，但重新連線時不用它最安全
            VENDOR_OPTIONS_FAILED.store(true, Ordering::Relaxed);
        }
        self.release_codec();
        self.gate.mark_dead();
        DecodeStatus::Fatal { codec, message }
    }

    fn release_codec(&mut self) {
        // 先等輸出執行緒結束，之後才沒有人會碰解碼器
        self.output = None;
        if !self.codec.is_null() {
            unsafe {
                let _ = AMediaCodec_stop(self.codec);
                let _ = AMediaCodec_delete(self.codec);
            }
            self.codec = ptr::null_mut();
            self.shared.counts.decoder_gone();
        }
        self.config = None;
    }
}

impl Drop for AndroidHardwareDecoder {
    fn drop(&mut self) {
        self.release_codec();
        if !self.window.is_null() {
            unsafe { ANativeWindow_release(self.window) };
            self.window = ptr::null_mut();
        }
    }
}
