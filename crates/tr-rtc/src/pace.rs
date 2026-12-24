//! 滑鼠移動什麼時候可以送出去。
//!
//! 瀏覽器的 `bufferedAmount` 在資料交給網路時就歸零；這裡用的 `sctp-proto` 要等對方確認才減少。
//! 所以「等它變 0 再送」在這裡代表每次來回只送一次：標準的延後確認是 200 ms，那樣一秒只剩 5 次
//! （`tools/test-host/tests/pointer_pacing.rs` 量得到）。改成固定的最短間隔，加上路上最多放多少。

use std::time::{Duration, Instant};

/// 兩次移動之間最短的時間。比 240 Hz 螢幕的一格還短；再快主機的游標也畫不出差別
pub const MOVE_INTERVAL: Duration = Duration::from_millis(4);

/// 還沒被確認的移動最多幾個位元組（一次移動 10 個）。400 ms 來回、每 4 ms 一次剛好用得完。
/// 超過代表網路堵住了：先不送，新的位置會蓋掉舊的，等確認回來再送最新的那個。
pub const MOVES_UNACKED_LIMIT: usize = 1_000;

/// 可靠通道還沒被確認的量超過這個，就先讓按鍵和文字過去，移動等一下
pub const INPUT_UNACKED_LIMIT: usize = 4_096;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Pace {
    Send,
    /// 太快了，到這個時間再送
    At(Instant),
    /// 路上太多了，等對方確認（確認的封包會叫醒 IO 迴圈）
    WhenAcknowledged,
}

#[derive(Debug, Default)]
pub struct MovePacer {
    last_sent: Option<Instant>,
}

impl MovePacer {
    pub fn check(&self, now: Instant, moves_unacked: usize, input_unacked: usize) -> Pace {
        if moves_unacked >= MOVES_UNACKED_LIMIT || input_unacked >= INPUT_UNACKED_LIMIT {
            return Pace::WhenAcknowledged;
        }
        match self.last_sent {
            Some(at) if now < at + MOVE_INTERVAL => Pace::At(at + MOVE_INTERVAL),
            _ => Pace::Send,
        }
    }

    pub fn sent(&mut self, now: Instant) {
        self.last_sent = Some(now);
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn moves_are_spaced_by_time_and_not_by_acknowledgements() {
        let mut pacer = MovePacer::default();
        let t0 = Instant::now();
        assert_eq!(pacer.check(t0, 0, 0), Pace::Send);
        pacer.sent(t0);
        assert_eq!(pacer.check(t0 + Duration::from_millis(1), 10, 0), Pace::At(t0 + MOVE_INTERVAL));
        // 上一次還沒被確認也照送
        assert_eq!(pacer.check(t0 + MOVE_INTERVAL, 10, 11), Pace::Send);
    }

    #[test]
    fn a_blocked_network_holds_moves_back() {
        let pacer = MovePacer::default();
        let now = Instant::now();
        assert_eq!(pacer.check(now, MOVES_UNACKED_LIMIT - 10, 0), Pace::Send);
        assert_eq!(pacer.check(now, MOVES_UNACKED_LIMIT, 0), Pace::WhenAcknowledged);
        assert_eq!(pacer.check(now, 0, INPUT_UNACKED_LIMIT), Pace::WhenAcknowledged);
    }
}
