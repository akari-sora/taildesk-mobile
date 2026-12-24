//! 每張畫面進了解碼器之後去了哪裡：顯示、因為有更新的而跳過、還在裡面。給 App 的連線面板看。

use std::sync::atomic::{AtomicU32, Ordering::Relaxed};

/// 整個工作階段的累計。解碼器那一側的兩條執行緒寫，IO 執行緒每秒讀一次
#[derive(Debug, Default)]
pub struct FrameCounts {
    queued: AtomicU32,
    shown: AtomicU32,
    skipped: AtomicU32,
    /// 解碼器重設時還在裡面、不會再出來的
    discarded: AtomicU32,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub struct FrameTotals {
    pub queued: u32,
    pub shown: u32,
    pub skipped: u32,
    /// 進去了還沒出來。畫面靜止時應該是 0；一直是 1 就是解碼器扣著最後一張
    pub held: u32,
}

impl FrameCounts {
    pub fn queued(&self) {
        self.queued.fetch_add(1, Relaxed);
    }

    pub fn shown(&self) {
        self.shown.fetch_add(1, Relaxed);
    }

    /// 解好了但沒有送上螢幕：同時有更新的，或 Surface 不收
    pub fn skipped(&self) {
        self.skipped.fetch_add(1, Relaxed);
    }

    /// 解碼器放掉了，還在裡面的不會再出來
    pub fn decoder_gone(&self) {
        self.discarded.fetch_add(self.totals().held, Relaxed);
    }

    pub fn totals(&self) -> FrameTotals {
        let [queued, shown, skipped, discarded] =
            [&self.queued, &self.shown, &self.skipped, &self.discarded].map(|n| n.load(Relaxed));
        // 四個數不是同一瞬間讀的，差一張時不能變成很大的數
        let held = queued.saturating_sub(shown).saturating_sub(skipped).saturating_sub(discarded);
        FrameTotals { queued, shown, skipped, held }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn every_frame_is_shown_skipped_or_held() {
        let counts = FrameCounts::default();
        for _ in 0..5 {
            counts.queued();
        }
        counts.shown();
        counts.shown();
        counts.skipped();
        assert_eq!(counts.totals(), FrameTotals { queued: 5, shown: 2, skipped: 1, held: 2 });
    }

    #[test]
    fn frames_lost_with_a_decoder_are_not_held_for_ever() {
        let counts = FrameCounts::default();
        counts.queued();
        counts.queued();
        counts.shown();
        counts.decoder_gone();
        counts.decoder_gone();
        assert_eq!(counts.totals(), FrameTotals { queued: 2, shown: 1, skipped: 0, held: 0 });
        counts.queued();
        assert_eq!(counts.totals().held, 1);
    }

    #[test]
    fn a_frame_that_comes_out_before_it_was_counted_does_not_underflow() {
        let counts = FrameCounts::default();
        counts.shown();
        assert_eq!(counts.totals().held, 0);
    }
}
