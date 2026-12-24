//! 網路和畫面的執行緒要排在一般背景工作前面，不然手機忙的時候輸入和畫面會一起等。

/// 把目前的執行緒提高到 Android 給畫面工作用的優先權（`THREAD_PRIORITY_URGENT_DISPLAY`，nice -8）。
/// 系統不准就維持原狀。別的平台不動。
pub fn raise_priority() {
    #[cfg(any(target_os = "android", target_os = "linux"))]
    // SAFETY：只改呼叫端自己這條執行緒，沒有指標
    unsafe {
        libc::setpriority(libc::PRIO_PROCESS, 0, -8);
    }
}
