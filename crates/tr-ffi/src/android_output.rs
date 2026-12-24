//! 解碼器的輸出端：自己一條執行緒，畫面一解好就送到 Surface。
//!
//! 以前是收到下一張畫面時才順便看看有沒有解好的，所以每張都晚一張出現；
//! 主機畫面靜止時沒有下一張，最後那張要等到下一次有變化才看得到（量到中位數 416 ms、最久 3 秒）。

use crate::decoder_logic::{InFlight, LatencyWindow, OutputAction, classify_output, displayed_size};
use crate::frame_counts::FrameCounts;
use ndk_sys::*;
use std::ffi::CStr;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Condvar, Mutex, MutexGuard, PoisonError};
use std::thread::{self, JoinHandle};
use std::time::Instant;

/// 有畫面在解碼器裡時，每次最多等這麼久再看看是不是該停了。一解好就會醒，不是輪詢的間隔。
/// 停的時候最多等這麼久（換 Surface、換編碼格式）
const OUTPUT_WAIT_US: i64 = 10_000;

pub enum OutputEvent {
    /// 這個工作階段第一次有畫面送到 Surface
    FirstFrame,
    /// 解碼器回報了新的輸出格式：實際顯示的寬高
    Size(u32, u32),
}

pub type OutputSink = Arc<dyn Fn(OutputEvent) + Send + Sync>;

/// 跨解碼器重設都留著的東西
#[derive(Default)]
pub struct OutputShared {
    pub sink: Mutex<Option<OutputSink>>,
    pub first_frame_shown: AtomicBool,
    pub latency: Mutex<LatencyWindow>,
    pub counts: FrameCounts,
}

fn lock<T>(mutex: &Mutex<T>) -> MutexGuard<'_, T> {
    mutex.lock().unwrap_or_else(PoisonError::into_inner)
}

impl OutputShared {
    fn emit(&self, event: OutputEvent) {
        // 先把鎖放掉再呼叫：回呼會進 Java
        let sink = lock(&self.sink).clone();
        if let Some(sink) = sink {
            sink(event);
        }
    }
}

#[derive(Default)]
struct Pump {
    stop: AtomicBool,
    flight: Mutex<InFlight>,
    fed: Condvar,
    failure: Mutex<Option<String>>,
}

struct CodecPtr(*mut AMediaCodec);
// SAFETY：AMediaCodec 的輸入端和輸出端可以在不同執行緒上用；`OutputThread` 保證解碼器活得比執行緒久
unsafe impl Send for CodecPtr {}

pub struct OutputThread {
    pump: Arc<Pump>,
    shared: Arc<OutputShared>,
    thread: Option<JoinHandle<()>>,
}

impl OutputThread {
    /// # Safety
    /// `codec` 已經 start，而且在這個 `OutputThread` 被丟掉之前不能 stop 或 delete。
    pub unsafe fn start(codec: *mut AMediaCodec, shared: Arc<OutputShared>) -> Result<Self, String> {
        let pump = Arc::new(Pump::default());
        let worker = Arc::clone(&pump);
        let kept = Arc::clone(&shared);
        let codec = CodecPtr(codec);
        let thread = thread::Builder::new()
            .name("tr-video-out".into())
            .spawn(move || {
                let codec = codec;
                tr_rtc::threads::raise_priority();
                if let Err(message) = unsafe { run(codec.0, &worker, &shared) } {
                    *lock(&worker.failure) = Some(message);
                }
            })
            .map_err(|e| format!("output thread: {e}"))?;
        Ok(Self { pump, shared: kept, thread: Some(thread) })
    }

    /// 一張畫面剛排進解碼器。要在 `queueInputBuffer` 之前呼叫，不然它可能先出來
    pub fn fed(&self, pts_us: u64) {
        self.shared.counts.queued();
        lock(&self.pump.flight).fed(pts_us, Instant::now());
        self.pump.fed.notify_one();
    }

    /// 輸出端出錯而停下來的原因
    pub fn failure(&self) -> Option<String> {
        lock(&self.pump.failure).take()
    }
}

impl Drop for OutputThread {
    fn drop(&mut self) {
        {
            // 握著鎖改旗標，執行緒就不會剛好在檢查完、睡下去之前錯過通知
            let _flight = lock(&self.pump.flight);
            self.pump.stop.store(true, Ordering::Release);
        }
        self.pump.fed.notify_all();
        if let Some(thread) = self.thread.take() {
            let _ = thread.join();
        }
    }
}

unsafe fn run(codec: *mut AMediaCodec, pump: &Pump, shared: &OutputShared) -> Result<(), String> {
    loop {
        {
            let mut flight = lock(&pump.flight);
            while !flight.waiting(Instant::now()) && !pump.stop.load(Ordering::Acquire) {
                flight = pump.fed.wait(flight).unwrap_or_else(PoisonError::into_inner);
            }
        }
        if pump.stop.load(Ordering::Acquire) {
            return Ok(());
        }
        unsafe { show_next(codec, pump, shared)? };
    }
}

/// 等一張解好的畫面並送出去。同時有好幾張時只顯示最新的，舊的直接還給解碼器
unsafe fn show_next(codec: *mut AMediaCodec, pump: &Pump, shared: &OutputShared) -> Result<(), String> {
    let mut info: AMediaCodecBufferInfo = unsafe { std::mem::zeroed() };
    let mut newest: Option<(usize, u64)> = None;
    let mut wait = OUTPUT_WAIT_US;
    loop {
        match classify_output(unsafe { AMediaCodec_dequeueOutputBuffer(codec, &mut info, wait) }) {
            OutputAction::Render(index) => {
                if let Some((older, _)) = newest.replace((index, info.presentationTimeUs as u64)) {
                    unsafe { AMediaCodec_releaseOutputBuffer(codec, older, false) };
                    shared.counts.skipped();
                }
            }
            OutputAction::FormatChanged => {
                if let Some((width, height)) = unsafe { read_output_size(codec) } {
                    shared.emit(OutputEvent::Size(width, height));
                }
            }
            OutputAction::BuffersChanged => {}
            OutputAction::Done => break,
            OutputAction::Fatal(code) => return Err(format!("dequeueOutputBuffer error: {code}")),
        }
        wait = 0;
    }
    let Some((index, pts_us)) = newest else { return Ok(()) };
    // 時間戳給「現在」：同一次畫面更新有兩張時系統只留新的，不會排隊越積越晚
    let now_ns = unsafe {
        let mut t: libc::timespec = std::mem::zeroed();
        libc::clock_gettime(libc::CLOCK_MONOTONIC, &mut t);
        t.tv_sec as i64 * 1_000_000_000 + t.tv_nsec as i64
    };
    let status = unsafe { AMediaCodec_releaseOutputBufferAtTime(codec, index, now_ns) };
    let took = lock(&pump.flight).came_out(pts_us, Instant::now());
    if status != media_status_t::AMEDIA_OK {
        shared.counts.skipped();
    } else {
        shared.counts.shown();
        if let Some(took) = took {
            lock(&shared.latency).add(took);
        }
        if !shared.first_frame_shown.swap(true, Ordering::AcqRel) {
            shared.emit(OutputEvent::FirstFrame);
        }
    }
    Ok(())
}

/// 從解碼器目前的輸出格式讀出實際顯示的寬高
unsafe fn read_output_size(codec: *mut AMediaCodec) -> Option<(u32, u32)> {
    unsafe {
        let fmt = AMediaCodec_getOutputFormat(codec);
        if fmt.is_null() {
            return None;
        }
        let get = |name: &CStr| {
            let mut value: i32 = 0;
            AMediaFormat_getInt32(fmt, name.as_ptr(), &mut value).then_some(value)
        };
        let width = get(c"width");
        let height = get(c"height");
        // 顯示範圍在 NDK 是 "crop" 這個矩形；有些實作用四個整數鍵，兩種都試
        let (mut left, mut top, mut right, mut bottom) = (0i32, 0i32, 0i32, 0i32);
        let crop = if AMediaFormat_getRect(fmt, c"crop".as_ptr(), &mut left, &mut top, &mut right, &mut bottom) {
            Some((left, top, right, bottom))
        } else {
            match (get(c"crop-left"), get(c"crop-top"), get(c"crop-right"), get(c"crop-bottom")) {
                (Some(l), Some(t), Some(r), Some(b)) => Some((l, t, r, b)),
                _ => None,
            }
        };
        AMediaFormat_delete(fmt);
        displayed_size(width?, height?, crop)
    }
}
