//! Android 硬體解碼器裡不需要 NDK 型別的判斷。
//!
//! 這個模組在所有平台都會編譯，在桌面主機上用單元測試檢查；`android_decoder` 只負責照這裡的
//! 結論去呼叫 AMediaCodec。這裡通過測試不代表在真機上跑過。

use std::collections::VecDeque;
use std::ffi::CStr;
use std::time::{Duration, Instant};
use tr_proto::video::VideoCodecKind;

/// `AMediaCodec_dequeueInputBuffer` 等輸入緩衝區的時間上限。
/// 這段時間 IO 執行緒是卡住的（輸入和網路都在同一條），所以不能長。
/// 5 ms 是本專案自己取的值，還沒在真機上量過。
pub const INPUT_DEQUEUE_TIMEOUT_US: i64 = 5_000;

/// SPS 讀不出大小、App 也沒給過要求的畫面大小時，設定解碼器用的最後備援。
/// 解碼器開始輸出後會用實際格式回報真正的大小。1280x720 是本專案自己取的值。
pub const FALLBACK_CONFIGURE_SIZE: (u32, u32) = (1280, 720);

/// 輸入緩衝區太小時，下一次設定解碼器要求的 `max-input-size` 下限。本專案自己取的值。
pub const MIN_INPUT_SIZE_HINT: usize = 1 << 20;

/// 和 NDK 的 `AMEDIACODEC_INFO_*` 同值（`android_decoder` 編譯時會核對）
pub const INFO_TRY_AGAIN_LATER: isize = -1;
pub const INFO_OUTPUT_FORMAT_CHANGED: isize = -2;
pub const INFO_OUTPUT_BUFFERS_CHANGED: isize = -3;

/// `Listener.onError` 的 kind
pub mod error_kind {
    /// 引擎錯誤，工作階段已經結束
    pub const ENGINE: i32 = 1;
    /// H.264 解碼器不能用了
    pub const DECODER_H264: i32 = 2;
    /// HEVC 解碼器不能用了：App 應該只用 H.264 重新 offer（規格 10.7）
    pub const DECODER_HEVC: i32 = 3;
}

pub fn decoder_error_kind(codec: VideoCodecKind) -> i32 {
    match codec {
        VideoCodecKind::Hevc => error_kind::DECODER_HEVC,
        VideoCodecKind::H264 => error_kind::DECODER_H264,
    }
}

/// `decode_access_unit` 對一張畫面的處理結果
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum DecodeStatus {
    /// 已經交給解碼器
    Queued,
    /// 沒有 Surface，畫面丟掉。重新接上 Surface 時 JNI 那一層會去要關鍵幀
    NoSurface,
    /// 還在等關鍵幀，這張不能解所以略過（關鍵幀已經要過了）
    SkippedAwaitingKeyframe,
    /// 這張畫面沒進解碼器（拿不到輸入緩衝區、緩衝區太小、參數集不齊）。
    /// 後面的差異幀都不能解，呼叫端要去要關鍵幀
    DroppedNeedKeyframe(&'static str),
    /// 解碼器不能用了。只會回報這一次，之後都是 `Dead`
    Fatal { codec: VideoCodecKind, message: String },
    /// 已經回報過 `Fatal`，畫面直接丟掉
    Dead,
}

/// 呼叫端拿到結果之後要做的事
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum FollowUp {
    Nothing,
    RequestKeyframe,
    ReportDecoderError { kind: i32, message: String },
}

pub fn follow_up(status: DecodeStatus) -> FollowUp {
    match status {
        DecodeStatus::DroppedNeedKeyframe(_) => FollowUp::RequestKeyframe,
        DecodeStatus::Fatal { codec, message } => FollowUp::ReportDecoderError {
            kind: decoder_error_kind(codec),
            message,
        },
        DecodeStatus::Queued
        | DecodeStatus::NoSurface
        | DecodeStatus::SkippedAwaitingKeyframe
        | DecodeStatus::Dead => FollowUp::Nothing,
    }
}

/// 一張畫面進來時要走哪一條路
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum FrameDecision {
    Dead,
    NoSurface,
    Skip,
    /// 先（重新）設定解碼器再餵
    Configure,
    Feed,
}

/// 解碼器的閘門狀態：等不等關鍵幀、是不是已經壞了
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct DecoderGate {
    awaiting_keyframe: bool,
    dead: bool,
}

impl Default for DecoderGate {
    fn default() -> Self {
        Self::new()
    }
}

impl DecoderGate {
    pub fn new() -> Self {
        Self { awaiting_keyframe: true, dead: false }
    }

    pub fn is_dead(&self) -> bool {
        self.dead
    }

    pub fn awaiting_keyframe(&self) -> bool {
        self.awaiting_keyframe
    }

    /// - `complete_keyframe`：關鍵幀而且參數集齊全
    /// - `config_differs`：這張關鍵幀的編碼格式或參數集和解碼器目前設定的不一樣（或被要求重設）
    pub fn decide(
        &mut self,
        has_surface: bool,
        has_codec: bool,
        complete_keyframe: bool,
        config_differs: bool,
    ) -> FrameDecision {
        if self.dead {
            return FrameDecision::Dead;
        }
        if !has_surface {
            self.awaiting_keyframe = true;
            return FrameDecision::NoSurface;
        }
        if complete_keyframe {
            self.awaiting_keyframe = false;
            return if !has_codec || config_differs {
                FrameDecision::Configure
            } else {
                FrameDecision::Feed
            };
        }
        if self.awaiting_keyframe || !has_codec {
            self.awaiting_keyframe = true;
            return FrameDecision::Skip;
        }
        FrameDecision::Feed
    }

    /// 有一張畫面沒進解碼器，或解碼器被放掉了：下一張能解的只有關鍵幀
    pub fn require_keyframe(&mut self) {
        self.awaiting_keyframe = true;
    }

    pub fn mark_dead(&mut self) {
        self.dead = true;
    }
}

/// 解碼器是用哪一組參數設定的
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ConfigKey {
    pub codec: VideoCodecKind,
    pub csd0: Vec<u8>,
    pub csd1: Option<Vec<u8>>,
}

/// 關鍵幀帶來的設定和目前的不一樣（編碼格式換了，或 VPS/SPS/PPS 任何一個位元組不同）就要重設
pub fn config_differs(current: Option<&ConfigKey>, next: &ConfigKey, force: bool) -> bool {
    force || current != Some(next)
}

/// 設定解碼器用的畫面大小：先用 SPS 讀到的，再用 App 要求的大小，最後才是備援值
pub fn configure_size(sps: Option<(u32, u32)>, requested_viewport: Option<(u32, u32)>) -> (u32, u32) {
    let usable = |size: &(u32, u32)| size.0 > 0 && size.1 > 0 && size.0 <= i32::MAX as u32 && size.1 <= i32::MAX as u32;
    sps.filter(usable)
        .or(requested_viewport.filter(usable))
        .unwrap_or(FALLBACK_CONFIGURE_SIZE)
}

/// Android 11 才有正式的低延遲選項，寫在這裡的就是它
const LOW_LATENCY: (&CStr, i32) = (c"low-latency", 1);

/// 即時排程的優先級
const REALTIME: (&CStr, i32) = (c"priority", 0);

/// 設定解碼器的最後一次嘗試：什麼都不要求，見 [`low_latency_options`]
const LAST_ATTEMPT: u8 = 2;

/// 第 `failed` 次設定不成，接著試第幾次；沒有下一次就是 None。
/// 第 0 次沒用到晶片廠的選項的話，第 1 次要求的會一模一樣，直接跳到最後一次。
pub fn next_configure_attempt(failed: u8, used_vendor_options: bool) -> Option<u8> {
    match failed {
        0 if used_vendor_options => Some(1),
        0 | 1 => Some(LAST_ATTEMPT),
        _ => None,
    }
}

/// 第 `attempt` 次（從 0 起）設定解碼器時，要它「解好一張就給一張、不要多留幾張」的選項。
///
/// 正式的 `low-latency` 從 Android 11（API 30）才有，更舊的系統不認得，解碼器會照平常的方式多壓一兩張。
/// 那些手機要用晶片廠自己的選項，每一家不同，認不得的會被略過。Android 11 起一律只用正式的。
/// 有的解碼器不是略過而是整個不讓設定（例如華為 MatePad Pro 的海思解碼器，`AMediaCodec_configure` 回 -10000），
/// 所以一次比一次少要求，最後什麼都不要求，連 `priority` 也不帶。
/// `vendor_failed`：這次執行期間用過廠商的選項而解碼器出過錯，就不要再用。
///
/// 選項的名稱和 Moonlight 用的相同（它在這些手機上用了很多年）。聯發科的 `vdec-lowlatency` 沒有放：
/// 它在一款小米電視上會讓解碼器不出畫面。
pub fn low_latency_options(
    attempt: u8,
    api_level: i32,
    codec_name: &str,
    vendor_failed: bool,
) -> impl Iterator<Item = (&'static CStr, i32)> {
    let vendor = if attempt == 0 && (1..30).contains(&api_level) && !vendor_failed {
        vendor_low_latency(codec_name)
    } else {
        &[]
    };
    let official: &[(&'static CStr, i32)] = if attempt < LAST_ATTEMPT { &[LOW_LATENCY, REALTIME] } else { &[] };
    official.iter().chain(vendor).copied()
}

fn vendor_low_latency(codec_name: &str) -> &'static [(&'static CStr, i32)] {
    let made_by = |makers: [&str; 2]| {
        makers.iter().any(|m| codec_name.get(..m.len()).is_some_and(|start| start.eq_ignore_ascii_case(m)))
    };
    if made_by(["omx.qcom.", "c2.qti."]) {
        &[(c"vendor.qti-ext-dec-low-latency.enable", 1)]
    } else if made_by(["omx.exynos.", "c2.exynos."]) {
        &[(c"vendor.rtc-ext-dec-low-latency.enable", 1)]
    } else if made_by(["omx.hisi.", "c2.hisi."]) {
        &[
            (c"vendor.hisi-ext-low-latency-video-dec.video-scene-for-low-latency-req", 1),
            (c"vendor.hisi-ext-low-latency-video-dec.video-scene-for-low-latency-rdy", -1),
        ]
    } else {
        &[]
    }
}

/// 解碼器輸出格式換算成實際顯示的大小。
/// `crop` 是 (left, top, right, bottom)，右和下是包含在內的座標；沒有或不合理就用 width、height。
pub fn displayed_size(width: i32, height: i32, crop: Option<(i32, i32, i32, i32)>) -> Option<(u32, u32)> {
    if let Some((left, top, right, bottom)) = crop {
        let w = i64::from(right) - i64::from(left) + 1;
        let h = i64::from(bottom) - i64::from(top) + 1;
        let fits = left >= 0 && top >= 0 && w > 0 && h > 0 && w <= i64::from(width) && h <= i64::from(height);
        if fits {
            return Some((w as u32, h as u32));
        }
    }
    if width > 0 && height > 0 {
        Some((width as u32, height as u32))
    } else {
        None
    }
}

/// `AMediaCodec_dequeueOutputBuffer` 的回傳值要怎麼處理
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum OutputAction {
    /// 有一張解好的畫面，送去 Surface
    Render(usize),
    /// 輸出格式變了：讀出真正的寬高再繼續
    FormatChanged,
    /// 輸出緩衝區換了一批（用 Surface 輸出時不用處理），繼續
    BuffersChanged,
    /// 現在沒有東西，這一輪結束
    Done,
    /// 其他負值：解碼器出錯
    Fatal(isize),
}

pub fn classify_output(index: isize) -> OutputAction {
    match index {
        i if i >= 0 => OutputAction::Render(i as usize),
        INFO_TRY_AGAIN_LATER => OutputAction::Done,
        INFO_OUTPUT_FORMAT_CHANGED => OutputAction::FormatChanged,
        INFO_OUTPUT_BUFFERS_CHANGED => OutputAction::BuffersChanged,
        other => OutputAction::Fatal(other),
    }
}

/// 拿輸入緩衝區之後要怎麼做
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum InputPlan {
    /// 把資料寫進這個緩衝區再排進去
    Fill(usize),
    /// 時間內拿不到緩衝區：這張丟掉
    DropNoBuffer,
    /// 拿到了但放不下（或指標是空的）：要把這個緩衝區空著還回去，不能留在手上
    ReturnEmptyAndDrop(usize),
    /// 其他負值：解碼器出錯
    Fatal(isize),
}

/// `buffer` 是 `AMediaCodec_getInputBuffer` 的結果：指標是空的就傳 `None`，否則是容量
pub fn plan_input(dequeued_index: isize, buffer: Option<usize>, needed: usize) -> InputPlan {
    match dequeued_index {
        i if i >= 0 => match buffer {
            Some(capacity) if capacity >= needed => InputPlan::Fill(i as usize),
            _ => InputPlan::ReturnEmptyAndDrop(i as usize),
        },
        INFO_TRY_AGAIN_LATER => InputPlan::DropNoBuffer,
        other => InputPlan::Fatal(other),
    }
}

/// 輸入緩衝區放不下一張 `needed` 位元組的畫面時，下一次設定要求的 `max-input-size`：
/// 需要的兩倍，至少 `MIN_INPUT_SIZE_HINT`，不超過 i32 能表示的範圍
pub fn input_size_hint(needed: usize) -> i32 {
    let wanted = needed.saturating_mul(2).max(MIN_INPUT_SIZE_HINT);
    i32::try_from(wanted).unwrap_or(i32::MAX)
}

/// 已經交給解碼器、還沒出來的畫面。用時間戳認是哪一張。
///
/// 解碼器可以丟掉畫面（那張永遠不會出來），所以出來一張時，比它舊的都當成已經處理完。
#[derive(Debug, Default)]
pub struct InFlight {
    fed: VecDeque<(u64, Instant)>,
}

/// 交出去這麼久還沒出來的畫面當成不會出來了。硬體解碼一張不超過幾十毫秒
pub const OUTPUT_GIVE_UP: Duration = Duration::from_secs(1);

impl InFlight {
    pub fn fed(&mut self, pts_us: u64, now: Instant) {
        self.fed.push_back((pts_us, now));
    }

    /// 這張畫面從交出去到出來花了多久；不認得的時間戳回 `None`
    pub fn came_out(&mut self, pts_us: u64, now: Instant) -> Option<Duration> {
        let index = self.fed.iter().position(|(pts, _)| *pts == pts_us)?;
        let at = self.fed.drain(..=index).next_back().map(|(_, at)| at)?;
        Some(now.saturating_duration_since(at))
    }

    /// 還有沒有畫面值得等
    pub fn waiting(&mut self, now: Instant) -> bool {
        while self.fed.front().is_some_and(|(_, at)| now.saturating_duration_since(*at) >= OUTPUT_GIVE_UP) {
            self.fed.pop_front();
        }
        !self.fed.is_empty()
    }

    pub fn clear(&mut self) {
        self.fed.clear();
    }
}

/// 一段時間裡每張畫面解碼花的時間，取出中位數後重新開始
#[derive(Debug, Default)]
pub struct LatencyWindow {
    taken: Vec<Duration>,
}

impl LatencyWindow {
    /// 沒有人來取的時候也不會一直長大
    const CAPACITY: usize = 1_024;

    pub fn add(&mut self, took: Duration) {
        if self.taken.len() < Self::CAPACITY {
            self.taken.push(took);
        }
    }

    pub fn take_median(&mut self) -> Option<Duration> {
        let mut taken = std::mem::take(&mut self.taken);
        taken.sort_unstable();
        taken.get(taken.len() / 2).copied()
    }
}

/// RTP 的 90 kHz 時間戳換成 MediaCodec 要的微秒
pub fn pts_90khz_to_us(pts_90khz: u64) -> u64 {
    ((u128::from(pts_90khz) * 1_000_000) / 90_000) as u64
}

#[cfg(test)]
mod tests {
    use super::*;

    fn key(codec: VideoCodecKind, csd0: &[u8], csd1: Option<&[u8]>) -> ConfigKey {
        ConfigKey { codec, csd0: csd0.to_vec(), csd1: csd1.map(<[u8]>::to_vec) }
    }

    #[test]
    fn a_new_gate_waits_for_a_complete_keyframe_then_configures() {
        let mut gate = DecoderGate::new();
        assert!(gate.awaiting_keyframe());
        assert_eq!(gate.decide(true, false, false, false), FrameDecision::Skip);
        assert_eq!(gate.decide(true, false, true, true), FrameDecision::Configure);
        assert!(!gate.awaiting_keyframe());
        assert_eq!(gate.decide(true, true, false, false), FrameDecision::Feed);
        assert_eq!(gate.decide(true, true, true, false), FrameDecision::Feed);
    }

    #[test]
    fn a_keyframe_with_different_parameter_sets_reconfigures() {
        let mut gate = DecoderGate::new();
        assert_eq!(gate.decide(true, true, true, true), FrameDecision::Configure);
    }

    #[test]
    fn a_dropped_frame_blocks_delta_frames_until_the_next_keyframe() {
        let mut gate = DecoderGate::new();
        assert_eq!(gate.decide(true, false, true, true), FrameDecision::Configure);
        gate.require_keyframe();
        assert_eq!(gate.decide(true, true, false, false), FrameDecision::Skip);
        assert_eq!(gate.decide(true, true, false, false), FrameDecision::Skip);
        assert_eq!(gate.decide(true, true, true, false), FrameDecision::Feed);
        assert_eq!(gate.decide(true, true, false, false), FrameDecision::Feed);
    }

    #[test]
    fn without_a_surface_everything_is_dropped_and_a_keyframe_is_needed_after() {
        let mut gate = DecoderGate::new();
        assert_eq!(gate.decide(true, false, true, true), FrameDecision::Configure);
        // Surface 拿掉（解碼器也跟著放掉）
        assert_eq!(gate.decide(false, false, true, true), FrameDecision::NoSurface);
        assert_eq!(gate.decide(false, false, false, false), FrameDecision::NoSurface);
        // 接回來之後差異幀不能解
        assert_eq!(gate.decide(true, false, false, false), FrameDecision::Skip);
        assert_eq!(gate.decide(true, false, true, true), FrameDecision::Configure);
    }

    #[test]
    fn a_delta_frame_without_a_codec_is_never_fed() {
        let mut gate = DecoderGate::new();
        assert_eq!(gate.decide(true, false, true, true), FrameDecision::Configure);
        // 解碼器因為別的原因沒了（例如換 Surface 失敗被放掉）而閘門還沒被通知
        assert_eq!(gate.decide(true, false, false, false), FrameDecision::Skip);
        assert!(gate.awaiting_keyframe());
    }

    #[test]
    fn a_dead_gate_stays_dead() {
        let mut gate = DecoderGate::new();
        gate.mark_dead();
        assert!(gate.is_dead());
        assert_eq!(gate.decide(true, true, true, true), FrameDecision::Dead);
        assert_eq!(gate.decide(false, false, false, false), FrameDecision::Dead);
    }

    #[test]
    fn config_differs_on_codec_or_any_parameter_set_byte() {
        let h264 = key(VideoCodecKind::H264, &[0, 0, 0, 1, 0x67, 1], Some(&[0, 0, 0, 1, 0x68, 2]));
        assert!(config_differs(None, &h264, false));
        assert!(!config_differs(Some(&h264), &h264.clone(), false));
        assert!(config_differs(Some(&h264), &h264.clone(), true));
        let other_sps = key(VideoCodecKind::H264, &[0, 0, 0, 1, 0x67, 9], Some(&[0, 0, 0, 1, 0x68, 2]));
        assert!(config_differs(Some(&h264), &other_sps, false));
        let other_pps = key(VideoCodecKind::H264, &[0, 0, 0, 1, 0x67, 1], Some(&[0, 0, 0, 1, 0x68, 3]));
        assert!(config_differs(Some(&h264), &other_pps, false));
        let hevc = key(VideoCodecKind::Hevc, &[0, 0, 0, 1, 0x67, 1], None);
        assert!(config_differs(Some(&h264), &hevc, false));
    }

    #[test]
    fn configure_size_prefers_the_sps_then_the_viewport_then_the_fallback() {
        assert_eq!(configure_size(Some((2560, 1440)), Some((1920, 1080))), (2560, 1440));
        assert_eq!(configure_size(None, Some((1920, 1080))), (1920, 1080));
        assert_eq!(configure_size(None, None), FALLBACK_CONFIGURE_SIZE);
        assert_eq!(configure_size(Some((0, 1440)), Some((1920, 1080))), (1920, 1080));
        assert_eq!(configure_size(Some((0, 0)), Some((0, 5))), FALLBACK_CONFIGURE_SIZE);
        assert_eq!(configure_size(Some((u32::MAX, 10)), None), FALLBACK_CONFIGURE_SIZE);
    }

    fn asked_for(attempt: u8, api: i32, codec: &str, failed: bool) -> Vec<&'static str> {
        low_latency_options(attempt, api, codec, failed).map(|(name, _)| name.to_str().unwrap()).collect()
    }

    /// 解碼器只要看到 `refused` 裡的選項就不讓設定，總共要求過哪些
    fn until_it_accepts(api: i32, codec: &str, refused: &[&str]) -> Vec<Vec<&'static str>> {
        let mut asked = Vec::new();
        let mut attempt = Some(0);
        while let Some(now) = attempt {
            let options = asked_for(now, api, codec, false);
            let accepted = !options.iter().any(|o| refused.contains(o));
            let vendor = options.iter().any(|o| o.starts_with("vendor."));
            asked.push(options);
            attempt = if accepted { None } else { next_configure_attempt(now, vendor) };
        }
        asked
    }

    #[test]
    fn phones_before_android_11_get_the_option_of_their_chip() {
        const QUALCOMM: &str = "vendor.qti-ext-dec-low-latency.enable";
        const SAMSUNG: &str = "vendor.rtc-ext-dec-low-latency.enable";
        assert_eq!(asked_for(0, 29, "OMX.qcom.video.decoder.avc", false), ["low-latency", "priority", QUALCOMM]);
        assert_eq!(asked_for(0, 28, "c2.qti.hevc.decoder", false), ["low-latency", "priority", QUALCOMM]);
        assert_eq!(asked_for(0, 29, "OMX.Exynos.avc.dec", false), ["low-latency", "priority", SAMSUNG]);
        assert_eq!(asked_for(0, 29, "OMX.hisi.video.decoder.avc", false).len(), 4);
        for unknown in ["OMX.google.h264.decoder", "OMX.MTK.VIDEO.DECODER.AVC", "", "解碼器"] {
            assert_eq!(asked_for(0, 29, unknown, false), ["low-latency", "priority"], "{unknown}");
        }
    }

    #[test]
    fn from_android_11_on_only_the_official_option_is_used() {
        for api in [30, 35, 37] {
            assert_eq!(asked_for(0, api, "c2.qti.avc.decoder", false), ["low-latency", "priority"]);
        }
        // 版本讀不出來也一樣
        assert_eq!(asked_for(0, 0, "c2.qti.avc.decoder", false), ["low-latency", "priority"]);
    }

    #[test]
    fn a_decoder_that_refuses_is_asked_for_less_each_time() {
        const SAMSUNG: &str = "vendor.rtc-ext-dec-low-latency.enable";
        let exynos = |refused: &[&str]| until_it_accepts(29, "OMX.Exynos.avc.dec", refused);
        assert_eq!(exynos(&[]), [vec!["low-latency", "priority", SAMSUNG]]);
        assert_eq!(exynos(&[SAMSUNG]), [vec!["low-latency", "priority", SAMSUNG], vec!["low-latency", "priority"]]);
        assert_eq!(
            exynos(&["low-latency"]),
            [vec!["low-latency", "priority", SAMSUNG], vec!["low-latency", "priority"], vec![]]
        );
    }

    #[test]
    fn a_huawei_tablet_that_refuses_either_key_gets_a_second_try_with_none() {
        // #17：MatePad Pro 2021，鴻蒙 4.2。同樣的要求不會重複兩次
        for refused in ["low-latency", "priority"] {
            let asked = until_it_accepts(31, "OMX.hisi.video.decoder.hevc", &[refused]);
            assert_eq!(asked, [vec!["low-latency", "priority"], vec![]], "{refused}");
        }
    }

    #[test]
    fn a_decoder_that_refuses_everything_is_not_asked_for_ever() {
        assert_eq!(next_configure_attempt(LAST_ATTEMPT, false), None);
        assert_eq!(next_configure_attempt(LAST_ATTEMPT, true), None);
    }

    #[test]
    fn the_chip_option_is_not_used_again_after_a_fault() {
        assert_eq!(asked_for(0, 29, "OMX.Exynos.avc.dec", true), ["low-latency", "priority"]);
    }

    #[test]
    fn displayed_size_uses_the_crop_rectangle_when_it_makes_sense() {
        // 1080 的畫面常被解碼器對齊成 1088，crop 才是真正要顯示的範圍
        assert_eq!(displayed_size(1920, 1088, Some((0, 0, 1919, 1079))), Some((1920, 1080)));
        assert_eq!(displayed_size(1920, 1088, None), Some((1920, 1088)));
        // 不合理的 crop 就當作沒有
        assert_eq!(displayed_size(1920, 1088, Some((0, 0, 4000, 1079))), Some((1920, 1088)));
        assert_eq!(displayed_size(1920, 1088, Some((-1, 0, 100, 100))), Some((1920, 1088)));
        assert_eq!(displayed_size(1920, 1088, Some((10, 10, 5, 5))), Some((1920, 1088)));
        assert_eq!(displayed_size(1920, 1088, Some((i32::MIN, 0, i32::MAX, 0))), Some((1920, 1088)));
        assert_eq!(displayed_size(0, 1088, None), None);
        assert_eq!(displayed_size(-5, -5, Some((0, 0, 9, 9))), None);
    }

    #[test]
    fn output_indices_are_classified() {
        assert_eq!(classify_output(0), OutputAction::Render(0));
        assert_eq!(classify_output(7), OutputAction::Render(7));
        assert_eq!(classify_output(-1), OutputAction::Done);
        assert_eq!(classify_output(-2), OutputAction::FormatChanged);
        assert_eq!(classify_output(-3), OutputAction::BuffersChanged);
        assert_eq!(classify_output(-10000), OutputAction::Fatal(-10000));
        assert_eq!(classify_output(isize::MIN), OutputAction::Fatal(isize::MIN));
    }

    #[test]
    fn input_plan_never_keeps_a_dequeued_buffer() {
        assert_eq!(plan_input(3, Some(4096), 4096), InputPlan::Fill(3));
        assert_eq!(plan_input(3, Some(4096), 100), InputPlan::Fill(3));
        // 放不下或指標是空的：緩衝區要還回去
        assert_eq!(plan_input(3, Some(4095), 4096), InputPlan::ReturnEmptyAndDrop(3));
        assert_eq!(plan_input(0, None, 1), InputPlan::ReturnEmptyAndDrop(0));
        assert_eq!(plan_input(-1, None, 1), InputPlan::DropNoBuffer);
        assert_eq!(plan_input(-1, Some(4096), 1), InputPlan::DropNoBuffer);
        assert_eq!(plan_input(-10000, None, 1), InputPlan::Fatal(-10000));
    }

    #[test]
    fn input_size_hint_has_a_floor_and_cannot_overflow() {
        assert_eq!(input_size_hint(10), MIN_INPUT_SIZE_HINT as i32);
        assert_eq!(input_size_hint(3 << 20), 6 << 20);
        assert_eq!(input_size_hint(usize::MAX), i32::MAX);
    }

    #[test]
    fn in_flight_measures_each_picture_and_forgets_the_dropped_ones() {
        let mut flight = InFlight::default();
        let t0 = Instant::now();
        let ms = Duration::from_millis;
        assert!(!flight.waiting(t0));
        flight.fed(100, t0);
        flight.fed(200, t0 + ms(16));
        flight.fed(300, t0 + ms(32));
        assert!(flight.waiting(t0 + ms(33)));
        // 100 被解碼器丟掉了：200 出來時一起忘掉
        assert_eq!(flight.came_out(200, t0 + ms(40)), Some(ms(24)));
        assert_eq!(flight.came_out(100, t0 + ms(41)), None);
        assert!(flight.waiting(t0 + ms(41)));
        // 300 一直沒出來：過了時間就不等了
        assert!(!flight.waiting(t0 + ms(32) + OUTPUT_GIVE_UP));
        assert_eq!(flight.came_out(300, t0 + ms(2000)), None);
    }

    #[test]
    fn latency_window_gives_the_median_and_starts_again() {
        let mut window = LatencyWindow::default();
        assert_eq!(window.take_median(), None);
        for ms in [30, 5, 10] {
            window.add(Duration::from_millis(ms));
        }
        assert_eq!(window.take_median(), Some(Duration::from_millis(10)));
        assert_eq!(window.take_median(), None);
        for _ in 0..5_000 {
            window.add(Duration::from_millis(1));
        }
        assert!(window.taken.len() <= LatencyWindow::CAPACITY);
    }

    #[test]
    fn timestamps_convert_without_overflow() {
        assert_eq!(pts_90khz_to_us(0), 0);
        assert_eq!(pts_90khz_to_us(90_000), 1_000_000);
        assert_eq!(pts_90khz_to_us(3_000), 33_333);
        // 直接用 u64 乘會溢位的值
        assert_eq!(pts_90khz_to_us(u64::MAX), ((u128::from(u64::MAX) * 1_000_000) / 90_000) as u64);
        assert_eq!(pts_90khz_to_us(1 << 50), (1u64 << 50) / 9 * 100 + ((1u64 << 50) % 9) * 100 / 9);
    }

    #[test]
    fn follow_up_asks_for_a_keyframe_or_reports_the_codec() {
        assert_eq!(follow_up(DecodeStatus::Queued), FollowUp::Nothing);
        assert_eq!(follow_up(DecodeStatus::NoSurface), FollowUp::Nothing);
        assert_eq!(follow_up(DecodeStatus::SkippedAwaitingKeyframe), FollowUp::Nothing);
        assert_eq!(follow_up(DecodeStatus::Dead), FollowUp::Nothing);
        assert_eq!(follow_up(DecodeStatus::DroppedNeedKeyframe("no input buffer")), FollowUp::RequestKeyframe);
        assert_eq!(
            follow_up(DecodeStatus::Fatal { codec: VideoCodecKind::Hevc, message: "x".to_string() }),
            FollowUp::ReportDecoderError { kind: 3, message: "x".to_string() }
        );
        assert_eq!(
            follow_up(DecodeStatus::Fatal { codec: VideoCodecKind::H264, message: "y".to_string() }),
            FollowUp::ReportDecoderError { kind: 2, message: "y".to_string() }
        );
        assert_eq!(error_kind::ENGINE, 1);
    }
}
