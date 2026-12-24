//! 連線還活著嗎：只看多久沒收到主機的封包。純邏輯，時間由呼叫端給。
//!
//! 主機每 500 ms 送一次 RTCP 報告（tailrtc_transport.c，v2.2.0 到 v2.4.0 都一樣），畫面靜止時也送，
//! 所以安靜就是斷了。ICE 自己要 20 多秒才肯說，那段時間畫面停住、按的東西全部不見，上面還寫著「已連線」。

use std::time::{Duration, Instant};

/// 這麼久沒有封包：告訴使用者不穩，不再收新的輸入
pub const QUIET_AFTER: Duration = Duration::from_secs(2);

/// 這麼久沒有封包：連線沒了
pub const LOST_AFTER: Duration = Duration::from_secs(6);

/// App 回到前景之後，主機要在這段時間裡有動靜
pub const CHECK_WITHIN: Duration = Duration::from_millis(1200);

/// 啟動之後最多等多久才聽到主機。HTTP 已經通了，UDP 這麼久一包都沒有就是被擋住
pub const CONNECT_WITHIN: Duration = Duration::from_secs(12);

/// 聽得到主機，但加密的握手一直做不完：掉包很多時一次重送就要等幾秒，給它久一點
pub const HANDSHAKE_WITHIN: Duration = Duration::from_secs(30);

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Verdict {
    Fine,
    /// 剛安靜下來。安靜期間只回報這一次
    WentQuiet,
    Lost,
    /// 回到前景的檢查沒等到封包
    NoAnswer,
}

#[derive(Debug, Default)]
pub struct Liveness {
    /// 收到第一張畫面之前不判斷：那段時間由 [`CONNECT_WITHIN`] 和要關鍵幀的邏輯負責
    last_packet: Option<Instant>,
    quiet: bool,
    check_until: Option<Instant>,
}

impl Liveness {
    /// 收到第一張畫面：從這裡開始判斷
    pub fn picture(&mut self, now: Instant) {
        self.last_packet.get_or_insert(now);
    }

    /// 收到主機的封包。回傳是不是從安靜恢復過來
    pub fn packet(&mut self, now: Instant) -> bool {
        self.check_until = None;
        if let Some(last) = &mut self.last_packet {
            *last = now;
        }
        std::mem::take(&mut self.quiet)
    }

    /// App 回到前景。呼叫前要先把 socket 裡積著的舊封包讀掉，那些不算數
    pub fn check(&mut self, now: Instant) {
        if self.last_packet.is_some() {
            self.check_until = Some(now + CHECK_WITHIN);
        }
    }

    pub fn is_quiet(&self) -> bool {
        self.quiet
    }

    pub fn verdict(&mut self, now: Instant) -> Verdict {
        if self.check_until.is_some_and(|at| now >= at) {
            return Verdict::NoAnswer;
        }
        let Some(last) = self.last_packet else { return Verdict::Fine };
        let silence = now.saturating_duration_since(last);
        if silence >= LOST_AFTER {
            return Verdict::Lost;
        }
        if silence >= QUIET_AFTER && !self.quiet {
            self.quiet = true;
            return Verdict::WentQuiet;
        }
        Verdict::Fine
    }

    /// 下一次要看 [`Self::verdict`] 的時間
    pub fn deadline(&self) -> Option<Instant> {
        let by_silence = self.last_packet.map(|at| at + if self.quiet { LOST_AFTER } else { QUIET_AFTER });
        [by_silence, self.check_until].into_iter().flatten().min()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const MS: Duration = Duration::from_millis(1);

    #[test]
    fn nothing_is_judged_before_the_first_picture() {
        let t0 = Instant::now();
        let mut alive = Liveness::default();
        assert!(!alive.packet(t0));
        assert_eq!(alive.verdict(t0 + Duration::from_secs(60)), Verdict::Fine);
        assert_eq!(alive.deadline(), None);
        alive.check(t0);
        assert_eq!(alive.verdict(t0 + Duration::from_secs(60)), Verdict::Fine);
    }

    #[test]
    fn silence_is_first_unstable_then_lost() {
        let t0 = Instant::now();
        let mut alive = Liveness::default();
        alive.picture(t0);
        assert_eq!(alive.deadline(), Some(t0 + QUIET_AFTER));
        assert_eq!(alive.verdict(t0 + QUIET_AFTER - MS), Verdict::Fine);
        assert_eq!(alive.verdict(t0 + QUIET_AFTER), Verdict::WentQuiet);
        assert!(alive.is_quiet());
        assert_eq!(alive.verdict(t0 + QUIET_AFTER + MS), Verdict::Fine);
        assert_eq!(alive.deadline(), Some(t0 + LOST_AFTER));
        assert_eq!(alive.verdict(t0 + LOST_AFTER), Verdict::Lost);
    }

    #[test]
    fn a_packet_brings_it_back_once() {
        let t0 = Instant::now();
        let mut alive = Liveness::default();
        alive.picture(t0);
        alive.verdict(t0 + QUIET_AFTER);
        assert!(alive.packet(t0 + QUIET_AFTER + MS));
        assert!(!alive.packet(t0 + QUIET_AFTER + MS * 2));
        assert_eq!(alive.verdict(t0 + QUIET_AFTER * 2), Verdict::Fine);
    }

    #[test]
    fn coming_back_wants_an_answer_soon() {
        let t0 = Instant::now();
        let mut alive = Liveness::default();
        alive.picture(t0);
        alive.check(t0 + MS);
        assert_eq!(alive.deadline(), Some(t0 + MS + CHECK_WITHIN));
        assert_eq!(alive.verdict(t0 + CHECK_WITHIN), Verdict::Fine);
        assert_eq!(alive.verdict(t0 + MS + CHECK_WITHIN), Verdict::NoAnswer);

        let mut alive = Liveness::default();
        alive.picture(t0);
        alive.check(t0);
        alive.packet(t0 + MS * 500);
        assert_eq!(alive.verdict(t0 + CHECK_WITHIN), Verdict::Fine);
    }
}
