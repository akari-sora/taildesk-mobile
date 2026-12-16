#![cfg(target_os = "android")]

use ndk_sys::*;
use std::ffi::{CStr, CString};
use std::ptr;
use tr_proto::video::{ParsedAccessUnit, VideoCodecKind};

pub enum AndroidDecodeStatus {
    Queued,
    FirstFrameRenderedToSurface,
    CodecFatalError(String),
}

pub struct AndroidHardwareDecoder {
    codec: *mut AMediaCodec,
    window: *mut ANativeWindow,
    configured_kind: Option<VideoCodecKind>,
    first_output_emitted: bool,
    pub codec_name: String,
}

unsafe impl Send for AndroidHardwareDecoder {}

impl AndroidHardwareDecoder {
    pub fn new(window: *mut ANativeWindow) -> Self {
        Self {
            codec: ptr::null_mut(),
            window,
            configured_kind: None,
            first_output_emitted: false,
            codec_name: String::new(),
        }
    }

    /// 螢幕旋轉或 Fold7 內外螢幕切換時動態換 Surface，免重建解碼器
    pub unsafe fn update_surface(&mut self, new_window: *mut ANativeWindow) {
        if !self.window.is_null() {
            unsafe { ANativeWindow_release(self.window) };
        }
        self.window = new_window;
        if !self.codec.is_null() && !self.window.is_null() {
            unsafe {
                let _ = AMediaCodec_setOutputSurface(self.codec, self.window);
            }
        }
    }

    unsafe fn configure_if_needed(&mut self, au: &ParsedAccessUnit<'_>) -> Result<(), String> {
        if !self.codec.is_null() && self.configured_kind == Some(au.codec) {
            return Ok(());
        }
        self.release_codec();

        if self.window.is_null() {
            return Err("ANativeWindow is null".to_string());
        }
        let (csd0, csd1_opt) = au
            .build_android_csd()
            .ok_or_else(|| "Missing VPS/SPS/PPS for initial configure".to_string())?;

        let mime = match au.codec {
            VideoCodecKind::Hevc => CString::new("video/hevc").unwrap(),
            VideoCodecKind::H264 => CString::new("video/avc").unwrap(),
        };

        unsafe {
            let codec = AMediaCodec_createDecoderByType(mime.as_ptr());
            if codec.is_null() {
                return Err(format!("AMediaCodec_createDecoderByType failed for {:?}", au.codec));
            }

            let mut name_ptr: *mut std::os::raw::c_char = ptr::null_mut();
            if AMediaCodec_getName(codec, &mut name_ptr) == media_status_t::AMEDIA_OK && !name_ptr.is_null() {
                self.codec_name = CStr::from_ptr(name_ptr).to_string_lossy().into_owned();
                AMediaCodec_releaseName(codec, name_ptr);
            }

            let fmt = AMediaFormat_new();
            AMediaFormat_setString(fmt, c"mime".as_ptr(), mime.as_ptr());
            AMediaFormat_setInt32(fmt, c"width".as_ptr(), 1920);
            AMediaFormat_setInt32(fmt, c"height".as_ptr(), 1080);
            // Android 11+ 硬體極低延遲旗標與即時排程優先級
            AMediaFormat_setInt32(fmt, c"low-latency".as_ptr(), 1);
            AMediaFormat_setInt32(fmt, c"priority".as_ptr(), 0);

            // HEVC: VPS+SPS+PPS 串接進單一 csd-0；H.264: SPS 放 csd-0、PPS 放 csd-1
            AMediaFormat_setBuffer(
                fmt,
                c"csd-0".as_ptr(),
                csd0.as_ptr() as *const _,
                csd0.len(),
            );
            if let Some(csd1) = &csd1_opt {
                AMediaFormat_setBuffer(
                    fmt,
                    c"csd-1".as_ptr(),
                    csd1.as_ptr() as *const _,
                    csd1.len(),
                );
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

            self.codec = codec;
            self.configured_kind = Some(au.codec);
        }
        Ok(())
    }

    pub unsafe fn decode_access_unit(
        &mut self,
        annexb: &[u8],
        au: &ParsedAccessUnit<'_>,
        pts_90khz: u64,
    ) -> AndroidDecodeStatus {
        if self.codec.is_null() {
            if !au.is_keyframe || !au.has_complete_param_sets() {
                return AndroidDecodeStatus::Queued;
            }
            if let Err(e) = unsafe { self.configure_if_needed(au) } {
                return AndroidDecodeStatus::CodecFatalError(e);
            }
        }

        unsafe {
            let in_idx = AMediaCodec_dequeueInputBuffer(self.codec, 2_000);
            if in_idx >= 0 {
                let mut buf_size: usize = 0;
                let buf_ptr = AMediaCodec_getInputBuffer(self.codec, in_idx as usize, &mut buf_size);
                if !buf_ptr.is_null() && buf_size >= annexb.len() {
                    ptr::copy_nonoverlapping(annexb.as_ptr(), buf_ptr, annexb.len());
                    let pts_us = (pts_90khz.saturating_mul(1_000_000)) / 90_000;
                    let q_st = AMediaCodec_queueInputBuffer(
                        self.codec,
                        in_idx as usize,
                        0,
                        annexb.len(),
                        pts_us,
                        0,
                    );
                    if q_st != media_status_t::AMEDIA_OK {
                        return AndroidDecodeStatus::CodecFatalError(format!(
                            "queueInputBuffer error: {:?}",
                            q_st
                        ));
                    }
                }
            }

            let mut info: AMediaCodecBufferInfo = std::mem::zeroed();
            let mut triggered_first = false;
            loop {
                let out_idx = AMediaCodec_dequeueOutputBuffer(self.codec, &mut info, 0);
                if out_idx >= 0 {
                    // render = true 直接零 CPU 拷貝送往 SurfaceView (HWC)
                    AMediaCodec_releaseOutputBuffer(self.codec, out_idx as usize, true);
                    if !self.first_output_emitted {
                        self.first_output_emitted = true;
                        triggered_first = true;
                    }
                } else {
                    break;
                }
            }

            if triggered_first {
                AndroidDecodeStatus::FirstFrameRenderedToSurface
            } else {
                AndroidDecodeStatus::Queued
            }
        }
    }

    fn release_codec(&mut self) {
        if !self.codec.is_null() {
            unsafe {
                let _ = AMediaCodec_stop(self.codec);
                let _ = AMediaCodec_delete(self.codec);
            }
            self.codec = ptr::null_mut();
        }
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
