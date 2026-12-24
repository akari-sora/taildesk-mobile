pub mod text_keys;

use std::collections::{BTreeSet, HashSet, VecDeque};
use std::time::{Duration, Instant};
use tr_proto::signaling::HostPlatform;
use tr_proto::wire::{
    MOD_CAPS_LOCK, MOD_SHIFT, MouseButton, OP_KEY_UP, OP_MOUSE_MOVE, OP_MOUSE_UP, next_monotonic_seq, pack_key,
    pack_magnify, pack_magnify_json, pack_mouse_button, pack_mouse_move, pack_sas_json, pack_sas_plain,
    pack_text_binary_chunks, pack_text_chunks, pack_wheel,
};

/// 文字輸入的送法。使用者沒選過時不套用這個值，改依主機平台決定（見
/// `InputGateway::effective_text_input_mode`）：macOS／Windows／不知道用 `Text`，
/// Linux 用 `Keys`。使用者選過之後以選擇為準，換主機平台也不會被蓋掉。
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum TextInputMode {
    /// 整段文字用 JSON `text` 訊息送出。中文等字元都送得出去，
    /// 但有些欄位（例如 macOS 鎖定畫面的密碼欄）不接受這種注入。
    Text,
    /// 一個字元一組按鍵事件（美式鍵盤配置）。對不到實體鍵的字元送不出去，
    /// 數量由 `on_text_input` 回傳。
    Keys,
}

impl TextInputMode {
    /// FFI／JNI 用的整數：0 文字、1 按鍵。其他值回 `None`，呼叫端當成沒設定。
    pub fn from_code(code: i32) -> Option<Self> {
        match code {
            0 => Some(Self::Text),
            1 => Some(Self::Keys),
            _ => None,
        }
    }

    pub fn code(self) -> i32 {
        match self {
            Self::Text => 0,
            Self::Keys => 1,
        }
    }
}

/// 雙指捏合的階段，數值和主機協定的 0x08 封包一樣
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum MagnifyPhase {
    Begin = 0,
    Change = 1,
    End = 2,
}

impl MagnifyPhase {
    pub fn from_code(code: i32) -> Option<Self> {
        match code {
            0 => Some(Self::Begin),
            1 => Some(Self::Change),
            2 => Some(Self::End),
            _ => None,
        }
    }
}

#[derive(Debug, Clone)]
pub struct ReliablePacket {
    pub is_binary: bool,
    pub bytes: Vec<u8>,
}

struct PendingWheel {
    mods: u8,
    pixel_units: bool,
    coords: Option<(f32, f32)>,
    dx: f32,
    dy: f32,
    queued_at: Instant,
}

/// 統一輸入閘道：自動維護全域單調 seq、Move Barrier、待送滾輪合併、停手可靠落點確定與斷線全釋放
pub struct InputGateway {
    seq: u32,
    active_mods: u8,
    pressed_buttons_mask: u8,
    pressed_keys: BTreeSet<String>,

    last_cursor: (f32, f32),
    unreliable_since_reliable_pos: bool,
    settle_deadline: Option<Instant>,

    pending_wheel: Option<PendingWheel>,
    host_platform: HostPlatform,
    /// 使用者選的文字輸入模式；`None` 是還沒選過，依主機平台決定
    text_input_mode: Option<TextInputMode>,
    pub reliable_queue: VecDeque<ReliablePacket>,
    pub unreliable_move_slot: Option<[u8; 10]>,
}

impl Default for InputGateway {
    fn default() -> Self {
        Self::new()
    }
}

impl InputGateway {
    const WHEEL_COALESCE_WINDOW: Duration = Duration::from_millis(8);
    const HOVER_SETTLE_DELAY: Duration = Duration::from_millis(45);

    pub fn new() -> Self {
        Self {
            seq: 0,
            active_mods: 0,
            pressed_buttons_mask: 0,
            pressed_keys: BTreeSet::new(),
            last_cursor: (0.5, 0.5),
            unreliable_since_reliable_pos: false,
            settle_deadline: None,
            pending_wheel: None,
            host_platform: HostPlatform::Unknown,
            text_input_mode: None,
            reliable_queue: VecDeque::with_capacity(64),
            unreliable_move_slot: None,
        }
    }

    /// 主機平台（來自 `/api/status` 的 `platform`）。決定文字輸入走 JSON `text` 還是按鍵事件
    pub fn set_host_platform(&mut self, platform: HostPlatform) {
        self.host_platform = platform;
    }

    pub fn host_platform(&self) -> HostPlatform {
        self.host_platform
    }

    /// 使用者切換文字輸入模式。切換之後以這個選擇為準，
    /// 之後再呼叫 `set_host_platform` 不會把它重置。
    pub fn set_text_input_mode(&mut self, mode: TextInputMode) {
        self.text_input_mode = Some(mode);
    }

    /// 使用者選的模式；還沒選過回 `None`（依主機平台決定）
    pub fn text_input_mode(&self) -> Option<TextInputMode> {
        self.text_input_mode
    }

    /// 現在實際會用的模式：使用者選過就用選擇，沒選過依主機平台
    /// （macOS／Windows／不知道用文字，Linux 用按鍵）。
    pub fn effective_text_input_mode(&self) -> TextInputMode {
        self.text_input_mode.unwrap_or(if self.host_platform.handles_text_message() {
            TextInputMode::Text
        } else {
            TextInputMode::Keys
        })
    }

    pub fn set_modifiers(&mut self, mods: u8) {
        self.active_mods = mods;
    }

    pub fn modifiers(&self) -> u8 {
        self.active_mods
    }

    pub fn is_dragging(&self) -> bool {
        self.pressed_buttons_mask != 0
    }

    /// 指標移動：無按鍵且 mouse 通道已開時覆寫單槽；拖曳中走可靠通道（若佇列尾端也是未送出的拖曳移動則就地覆寫防塞車）
    pub fn on_pointer_move(&mut self, x: f32, y: f32, mouse_channel_open: bool, now: Instant) {
        self.flush_pending_wheel_now();
        let clamped = (x.clamp(0.0, 1.0), y.clamp(0.0, 1.0));
        self.last_cursor = clamped;

        let seq = next_monotonic_seq(&mut self.seq);
        let pkt = pack_mouse_move(self.active_mods, clamped.0, clamped.1, seq);

        if !self.is_dragging() && mouse_channel_open {
            self.unreliable_move_slot = Some(pkt);
            self.unreliable_since_reliable_pos = true;
            self.settle_deadline = Some(now + Self::HOVER_SETTLE_DELAY);
        } else {
            self.unreliable_move_slot = None;
            self.unreliable_since_reliable_pos = false;
            self.settle_deadline = None;
            self.push_or_coalesce_reliable_move(&pkt);
        }
    }

    fn push_or_coalesce_reliable_move(&mut self, pkt: &[u8; 10]) {
        if let Some(back) = self.reliable_queue.back_mut()
            && back.is_binary
            && back.bytes.len() == 10
            && back.bytes[0] == OP_MOUSE_MOVE
        {
            back.bytes.copy_from_slice(pkt);
            return;
        }
        self.reliable_queue.push_back(ReliablePacket {
            is_binary: true,
            bytes: pkt.to_vec(),
        });
    }

    /// 在送出滾輪、按鍵、文字輸入前，自動在可靠通道插入帶全新 seq 的 Move Barrier
    fn emit_move_barrier_if_needed(&mut self) {
        self.unreliable_move_slot = None;
        self.settle_deadline = None;
        if self.unreliable_since_reliable_pos {
            self.unreliable_since_reliable_pos = false;
            let seq = next_monotonic_seq(&mut self.seq);
            let pkt = pack_mouse_move(
                self.active_mods,
                self.last_cursor.0,
                self.last_cursor.1,
                seq,
            );
            self.reliable_queue.push_back(ReliablePacket {
                is_binary: true,
                bytes: pkt.to_vec(),
            });
        }
    }

    fn flush_pending_wheel_now(&mut self) {
        if let Some(pw) = self.pending_wheel.take()
            && let Some(pkt) = pack_wheel(pw.mods, pw.pixel_units, pw.coords, pw.dx, pw.dy)
        {
            self.reliable_queue.push_back(ReliablePacket {
                is_binary: true,
                bytes: pkt.to_vec(),
            });
        }
    }

    /// 滑鼠按鍵：先沖刷待送滾輪，自帶最新座標與新 seq 進入可靠佇列
    pub fn on_mouse_button(&mut self, down: bool, button: MouseButton, x: f32, y: f32) {
        self.flush_pending_wheel_now();
        self.unreliable_move_slot = None;
        self.settle_deadline = None;
        self.unreliable_since_reliable_pos = false;

        let clamped = (x.clamp(0.0, 1.0), y.clamp(0.0, 1.0));
        self.last_cursor = clamped;

        let bit = 1u8 << (button as u8);
        if down {
            self.pressed_buttons_mask |= bit;
        } else {
            self.pressed_buttons_mask &= !bit;
        }

        let seq = next_monotonic_seq(&mut self.seq);
        let pkt = pack_mouse_button(down, self.active_mods, button, clamped.0, clamped.1, seq);
        self.reliable_queue.push_back(ReliablePacket {
            is_binary: true,
            bytes: pkt.to_vec(),
        });
    }

    /// 滾輪：自動先補 Move Barrier，並在 8ms 視窗內累加同修飾鍵位移
    pub fn on_wheel(&mut self, dx: f32, dy: f32, pixel_units: bool, with_cursor: bool, now: Instant) {
        if !dx.is_finite() || !dy.is_finite() {
            return;
        }
        self.emit_move_barrier_if_needed();
        let coords = if with_cursor { Some(self.last_cursor) } else { None };

        if let Some(pw) = self.pending_wheel.as_mut()
            && pw.mods == self.active_mods
            && pw.pixel_units == pixel_units
            && now.saturating_duration_since(pw.queued_at) < Self::WHEEL_COALESCE_WINDOW
        {
            pw.dx += dx;
            pw.dy += dy;
            pw.coords = coords;
            return;
        }
        self.flush_pending_wheel_now();
        self.pending_wheel = Some(PendingWheel {
            mods: self.active_mods,
            pixel_units,
            coords,
            dx,
            dy,
            queued_at: now,
        });
    }

    /// 雙指捏合。`amount` 是這一步放大了多少（0.1 是放大一成，負的是縮小），開始和結束時是 0。
    /// v2.4.0 的主機只認二進位、舊的只認 JSON，兩種都送
    pub fn on_magnify(&mut self, phase: MagnifyPhase, amount: f32) {
        self.flush_pending_wheel_now();
        self.emit_move_barrier_if_needed();
        let at = self.last_cursor;
        if let Some(pkt) = pack_magnify(phase as u8, Some(at), amount) {
            self.reliable_queue.push_back(ReliablePacket { is_binary: true, bytes: pkt.to_vec() });
            self.reliable_queue.push_back(ReliablePacket {
                is_binary: false,
                bytes: pack_magnify_json(phase as u8, at, amount).into_bytes(),
            });
        }
    }

    /// 實體／虛擬按鍵：自動沖刷滾輪與 Move Barrier
    pub fn on_key(&mut self, down: bool, repeat: bool, w3c_code: &str) {
        self.flush_pending_wheel_now();
        self.emit_move_barrier_if_needed();

        if down {
            self.pressed_keys.insert(w3c_code.to_string());
        } else {
            self.pressed_keys.remove(w3c_code);
        }

        if let Some(pkt) = pack_key(down, self.active_mods, repeat, w3c_code) {
            self.reliable_queue.push_back(ReliablePacket {
                is_binary: true,
                bytes: pkt,
            });
        }
    }

    /// 輸入法或軟鍵盤打出來的文字。回傳「沒辦法送出去的字元數」，呼叫端要拿去告訴使用者。
    ///
    /// 模式由 `effective_text_input_mode` 決定：文字模式走 JSON `text`，一律回 0；
    /// 按鍵模式一個字元一組按鍵事件，對不到實體鍵的字元（中日韓文字、表情符號等）
    /// 送不出去，會算進回傳值。使用者沒選過時依主機平台（Linux 按鍵、其他文字）。
    pub fn on_text_input(&mut self, text: &str) -> u32 {
        if text.is_empty() {
            return 0;
        }
        if self.effective_text_input_mode() == TextInputMode::Keys {
            return self.type_text_as_keys(text);
        }
        self.flush_pending_wheel_now();
        self.emit_move_barrier_if_needed();
        // 雙送：v2.4.0 host 只認 binary 0x07、忽略 JSON；舊 host 只認 JSON、
        // 忽略未知 binary opcode。同一段文字兩種格式各送一次，兩邊都相容。
        for frame in pack_text_binary_chunks(text) {
            self.reliable_queue.push_back(ReliablePacket {
                is_binary: true,
                bytes: frame,
            });
        }
        for json_chunk in pack_text_chunks(text) {
            self.reliable_queue.push_back(ReliablePacket {
                is_binary: false,
                bytes: json_chunk.into_bytes(),
            });
        }
        0
    }

    /// 合成按鍵：只進佇列，不動 `pressed_keys`（按下和放開一定成對排進去）
    fn push_synthetic_key(&mut self, down: bool, mods: u8, code: &str) {
        if let Some(pkt) = pack_key(down, mods, false, code) {
            self.reliable_queue.push_back(ReliablePacket {
                is_binary: true,
                bytes: pkt,
            });
        }
    }

    /// 把文字換成按鍵事件（假設主機是美式鍵盤配置）。
    /// 打字期間先放開使用者按著的修飾鍵，打完再按回去，`active_mods` 不變。
    fn type_text_as_keys(&mut self, text: &str) -> u32 {
        let mut plan = Vec::new();
        let mut unsent = 0u32;
        let mut chars = text.chars().peekable();
        while let Some(ch) = chars.next() {
            // CRLF 只算一個 Enter
            if ch == '\r' && chars.peek() == Some(&'\n') {
                continue;
            }
            match text_keys::us_key_for_char(ch) {
                Some(key) => plan.push((key, ch.is_ascii_alphabetic())),
                None => unsent = unsent.saturating_add(1),
            }
        }
        if plan.is_empty() {
            return unsent;
        }

        self.flush_pending_wheel_now();
        self.emit_move_barrier_if_needed();

        let saved_mods = self.active_mods;
        let caps = saved_mods & MOD_CAPS_LOCK;
        let held_modifiers: Vec<String> = self
            .pressed_keys
            .iter()
            .filter(|code| text_keys::is_modifier_code(code))
            .cloned()
            .collect();
        for code in &held_modifiers {
            self.push_synthetic_key(false, caps, code);
        }

        let mut shift_down = false;
        for (key, is_letter) in plan {
            // CapsLock 開著時字母的大小寫會反過來，所以 Shift 也要反過來
            let want_shift = if is_letter && caps != 0 { !key.shift } else { key.shift };
            if want_shift != shift_down {
                shift_down = want_shift;
                let mods = if shift_down { caps | MOD_SHIFT } else { caps };
                self.push_synthetic_key(shift_down, mods, text_keys::SHIFT_CODE);
            }
            let mods = if shift_down { caps | MOD_SHIFT } else { caps };
            self.push_synthetic_key(true, mods, key.code);
            self.push_synthetic_key(false, mods, key.code);
        }
        if shift_down {
            self.push_synthetic_key(false, caps, text_keys::SHIFT_CODE);
        }

        for code in &held_modifiers {
            self.push_synthetic_key(true, saved_mods, code);
        }
        unsent
    }

    /// Windows Ctrl+Alt+Del (SAS)
    pub fn on_windows_sas(&mut self) {
        self.flush_pending_wheel_now();
        // 雙送：v2.4.0 host 認 plain "sas"；舊 host 認 JSON。各自忽略另一種。
        self.reliable_queue.push_back(ReliablePacket {
            is_binary: false,
            bytes: pack_sas_plain().as_bytes().to_vec(),
        });
        self.reliable_queue.push_back(ReliablePacket {
            is_binary: false,
            bytes: pack_sas_json().as_bytes().to_vec(),
        });
    }

    /// 週期定時推進：到期的滾輪與停手後的最終座標可靠確認（防最後一包 Unreliable 遺失）
    pub fn poll_timers(&mut self, now: Instant) {
        if let Some(pw) = &self.pending_wheel
            && now.saturating_duration_since(pw.queued_at) >= Self::WHEEL_COALESCE_WINDOW
        {
            self.flush_pending_wheel_now();
        }
        if let Some(deadline) = self.settle_deadline
            && now >= deadline
        {
            self.emit_move_barrier_if_needed();
        }
    }

    pub fn next_timer_deadline(&self) -> Option<Instant> {
        let w = self
            .pending_wheel
            .as_ref()
            .map(|pw| pw.queued_at + Self::WHEEL_COALESCE_WINDOW);
        match (w, self.settle_deadline) {
            (Some(a), Some(b)) => Some(a.min(b)),
            (Some(a), None) => Some(a),
            (None, Some(b)) => Some(b),
            (None, None) => None,
        }
    }

    /// 連線安靜下來了：還沒送出去的輸入全部丟掉。過了幾秒才到的點擊只會按錯地方。
    /// 按著的鍵和滑鼠鍵還記著，恢復之後用 `release_all_held` 放開。
    ///
    /// 「放開」的封包留著：它的「按下」可能早就送出去了，而這裡已經不記得它（`on_key` 收到放開就
    /// 忘掉，打字的合成按鍵從來沒記過），丟掉的話主機上那個鍵會一直按著。每個鍵留最後一個就夠。
    pub fn drop_unsent(&mut self) {
        self.unreliable_move_slot = None;
        self.unreliable_since_reliable_pos = false;
        self.settle_deadline = None;
        self.pending_wheel = None;
        let mut released = HashSet::new();
        let mut kept: Vec<ReliablePacket> = Vec::new();
        for packet in std::mem::take(&mut self.reliable_queue).into_iter().rev() {
            let keep = match (packet.is_binary, packet.bytes.first()) {
                // 這兩句不是輸入：主機要靠它們開始送畫面
                (false, _) => packet.bytes == b"video-ready" || packet.bytes == b"request-keyframe",
                // 位元組 3 起是鍵的名稱；滑鼠的位元組 2 是哪一個鍵
                (true, Some(&OP_KEY_UP)) => released.insert(packet.bytes[3..].to_vec()),
                (true, Some(&OP_MOUSE_UP)) => released.insert(vec![packet.bytes[2]]),
                _ => false,
            };
            if keep {
                kept.push(packet);
            }
        }
        kept.reverse();
        self.reliable_queue.extend(kept);
    }

    /// 優雅退背景或斷線前呼叫：盡力將所有按住的滑鼠鍵與鍵盤鍵補送 Up 封包（註：網路硬斷時仍依賴 Host 端回收）
    pub fn release_all_held(&mut self) {
        self.unreliable_move_slot = None;
        self.settle_deadline = None;
        self.pending_wheel = None;

        for btn_idx in 0..=4u8 {
            let bit = 1u8 << btn_idx;
            if (self.pressed_buttons_mask & bit) != 0
                && let Some(btn) = MouseButton::from_u8(btn_idx)
            {
                let seq = next_monotonic_seq(&mut self.seq);
                let pkt = pack_mouse_button(
                    false,
                    0,
                    btn,
                    self.last_cursor.0,
                    self.last_cursor.1,
                    seq,
                );
                self.reliable_queue.push_back(ReliablePacket {
                    is_binary: true,
                    bytes: pkt.to_vec(),
                });
            }
        }
        self.pressed_buttons_mask = 0;

        let keys: Vec<String> = self.pressed_keys.iter().cloned().collect();
        self.pressed_keys.clear();
        self.active_mods = 0;
        for code in keys {
            if let Some(pkt) = pack_key(false, 0, false, &code) {
                self.reliable_queue.push_back(ReliablePacket {
                    is_binary: true,
                    bytes: pkt,
                });
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use tr_proto::wire::{MOD_CTRL, OP_KEY_DOWN, is_seq_newer};

    #[test]
    fn input_that_waited_out_a_dead_link_is_dropped_but_held_keys_are_released() {
        let now = Instant::now();
        let mut gw = InputGateway::new();
        gw.on_key(true, false, "KeyA");
        gw.reliable_queue.clear();
        gw.reliable_queue.push_back(ReliablePacket { is_binary: false, bytes: b"request-keyframe".to_vec() });
        gw.on_mouse_button(true, MouseButton::Left, 0.1, 0.2);
        gw.on_text_input("late");
        gw.on_wheel(0.0, 120.0, true, true, now);
        gw.on_pointer_move(0.3, 0.3, false, now);
        gw.drop_unsent();
        assert_eq!(gw.reliable_queue.len(), 1);
        assert_eq!(gw.reliable_queue[0].bytes, b"request-keyframe");
        assert!(gw.unreliable_move_slot.is_none());
        assert_eq!(gw.next_timer_deadline(), None);

        gw.release_all_held();
        assert_eq!(key_events(&gw), vec![(false, 0, "KeyA".to_string())]);
        assert!(gw.reliable_queue.iter().any(|p| p.bytes[0] == OP_MOUSE_UP));
    }

    /// 連線在一長串字打到一半時安靜下來：「按下」已經送到主機的鍵，「放開」不能跟著丟掉
    #[test]
    fn a_key_whose_press_was_already_sent_is_released_after_a_dead_link() {
        let text = "Hello, hello world".repeat(20);
        let mut typed = InputGateway::new();
        typed.set_host_platform(HostPlatform::Linux);
        assert_eq!(typed.on_text_input(&text), 0);
        for sent in 0..typed.reliable_queue.len() {
            let mut gw = InputGateway::new();
            gw.set_host_platform(HostPlatform::Linux);
            gw.on_text_input(&text);
            let mut on_host = BTreeSet::new();
            let arrive = |gw: &InputGateway, on_host: &mut BTreeSet<String>| {
                for (down, _, code) in key_events(gw) {
                    if down {
                        on_host.insert(code);
                    } else {
                        on_host.remove(&code);
                    }
                }
            };
            let rest = gw.reliable_queue.split_off(sent);
            arrive(&gw, &mut on_host);
            gw.reliable_queue = rest;
            gw.drop_unsent();
            // 每個鍵最多留一個放開，不是整串
            assert!(gw.reliable_queue.len() < 20, "{} packets left", gw.reliable_queue.len());
            assert!(key_events(&gw).iter().all(|(down, ..)| !down));
            gw.release_all_held();
            arrive(&gw, &mut on_host);
            assert!(on_host.is_empty(), "still held after {sent} packets: {on_host:?}");
        }
    }

    #[test]
    fn a_released_key_or_button_is_not_forgotten_when_the_link_goes_quiet() {
        let mut gw = InputGateway::new();
        gw.on_key(true, false, "KeyA");
        gw.on_mouse_button(true, MouseButton::Left, 0.1, 0.2);
        gw.reliable_queue.clear(); // 送到主機了
        gw.on_key(false, false, "KeyA");
        gw.on_mouse_button(false, MouseButton::Left, 0.1, 0.2);
        gw.drop_unsent();
        assert_eq!(key_events(&gw), vec![(false, 0, "KeyA".to_string())]);
        assert!(gw.reliable_queue.iter().any(|p| p.bytes[0] == OP_MOUSE_UP && p.bytes[2] == 0));
    }

    /// 把佇列裡的按鍵封包讀回 (按下?, 修飾鍵, code)
    fn key_events(gw: &InputGateway) -> Vec<(bool, u8, String)> {
        gw.reliable_queue
            .iter()
            .filter(|p| p.is_binary && (p.bytes[0] == OP_KEY_DOWN || p.bytes[0] == OP_KEY_UP))
            .map(|p| {
                let n = p.bytes[3] as usize;
                assert_eq!(p.bytes.len(), 4 + n);
                (
                    p.bytes[0] == OP_KEY_DOWN,
                    p.bytes[1],
                    String::from_utf8(p.bytes[4..].to_vec()).unwrap(),
                )
            })
            .collect()
    }

    fn ev(down: bool, mods: u8, code: &str) -> (bool, u8, String) {
        (down, mods, code.to_string())
    }

    #[test]
    fn text_dual_sends_binary_and_json_unless_the_host_is_linux() {
        for platform in [HostPlatform::Unknown, HostPlatform::MacOs, HostPlatform::Windows] {
            let mut gw = InputGateway::new();
            gw.set_host_platform(platform);
            assert_eq!(gw.on_text_input("aB測"), 0);
            assert_eq!(gw.reliable_queue.len(), 2);
            assert!(gw.reliable_queue[0].is_binary);
            assert_eq!(gw.reliable_queue[0].bytes[0], 0x07);
            assert!(!gw.reliable_queue[1].is_binary);
            assert_eq!(gw.reliable_queue[1].bytes, r#"{"type":"text","text":"aB測"}"#.as_bytes());
        }
    }

    #[test]
    fn linux_host_gets_key_events_with_shift_where_needed() {
        let mut gw = InputGateway::new();
        gw.set_host_platform(HostPlatform::Linux);
        assert_eq!(gw.on_text_input("aB!c"), 0);
        assert!(gw.reliable_queue.iter().all(|p| p.is_binary));
        assert_eq!(
            key_events(&gw),
            vec![
                ev(true, 0, "KeyA"),
                ev(false, 0, "KeyA"),
                ev(true, MOD_SHIFT, "ShiftLeft"),
                ev(true, MOD_SHIFT, "KeyB"),
                ev(false, MOD_SHIFT, "KeyB"),
                // 連續兩個要 Shift 的字元共用同一次按住
                ev(true, MOD_SHIFT, "Digit1"),
                ev(false, MOD_SHIFT, "Digit1"),
                ev(false, 0, "ShiftLeft"),
                ev(true, 0, "KeyC"),
                ev(false, 0, "KeyC"),
            ]
        );
        assert_eq!(gw.modifiers(), 0);
    }

    #[test]
    fn linux_host_reports_characters_it_cannot_type() {
        let mut gw = InputGateway::new();
        gw.set_host_platform(HostPlatform::Linux);
        // 兩個中文字加一個表情符號送不出去；CRLF 只算一個 Enter
        assert_eq!(gw.on_text_input("你好a😀\r\n"), 3);
        assert_eq!(
            key_events(&gw),
            vec![ev(true, 0, "KeyA"), ev(false, 0, "KeyA"), ev(true, 0, "Enter"), ev(false, 0, "Enter")]
        );

        // 整段都送不出去時不排任何封包，也不插 Move Barrier
        let mut gw = InputGateway::new();
        gw.set_host_platform(HostPlatform::Linux);
        gw.on_pointer_move(0.5, 0.5, true, Instant::now());
        assert_eq!(gw.on_text_input("測試"), 2);
        assert!(gw.reliable_queue.is_empty());
        assert!(gw.unreliable_move_slot.is_some());
        assert_eq!(gw.on_text_input(""), 0);
    }

    #[test]
    fn linux_typing_restores_held_modifiers_and_respects_caps_lock() {
        let mut gw = InputGateway::new();
        gw.set_host_platform(HostPlatform::Linux);
        gw.set_modifiers(MOD_CTRL);
        gw.on_key(true, false, "ControlLeft");
        gw.reliable_queue.clear();

        assert_eq!(gw.on_text_input("a"), 0);
        assert_eq!(
            key_events(&gw),
            vec![
                ev(false, 0, "ControlLeft"),
                ev(true, 0, "KeyA"),
                ev(false, 0, "KeyA"),
                ev(true, MOD_CTRL, "ControlLeft"),
            ]
        );
        assert_eq!(gw.modifiers(), MOD_CTRL);
        // Ctrl 還算按著，斷線時照樣會補放開
        gw.reliable_queue.clear();
        gw.release_all_held();
        assert_eq!(key_events(&gw), vec![ev(false, 0, "ControlLeft")]);

        // CapsLock 開著：小寫要加 Shift，大寫不用，數字不受影響
        let mut gw = InputGateway::new();
        gw.set_host_platform(HostPlatform::Linux);
        gw.set_modifiers(MOD_CAPS_LOCK);
        assert_eq!(gw.on_text_input("aA1"), 0);
        let caps = MOD_CAPS_LOCK;
        assert_eq!(
            key_events(&gw),
            vec![
                ev(true, caps | MOD_SHIFT, "ShiftLeft"),
                ev(true, caps | MOD_SHIFT, "KeyA"),
                ev(false, caps | MOD_SHIFT, "KeyA"),
                ev(false, caps, "ShiftLeft"),
                ev(true, caps, "KeyA"),
                ev(false, caps, "KeyA"),
                ev(true, caps, "Digit1"),
                ev(false, caps, "Digit1"),
            ]
        );
        assert_eq!(gw.modifiers(), MOD_CAPS_LOCK);
    }

    #[test]
    fn linux_typing_inserts_the_move_barrier_first() {
        let mut gw = InputGateway::new();
        gw.set_host_platform(HostPlatform::Linux);
        gw.on_pointer_move(0.25, 0.75, true, Instant::now());
        assert_eq!(gw.on_text_input("x"), 0);
        assert!(gw.unreliable_move_slot.is_none());
        assert_eq!(gw.reliable_queue[0].bytes[0], OP_MOUSE_MOVE);
        assert_eq!(gw.reliable_queue[1].bytes[0], OP_KEY_DOWN);
    }

    #[test]
    fn macos_host_with_keys_mode_sends_key_events_not_json() {
        // 鎖定畫面密碼欄這類不接受文字注入的欄位，靠按鍵模式打進去
        let mut gw = InputGateway::new();
        gw.set_host_platform(HostPlatform::MacOs);
        gw.set_text_input_mode(TextInputMode::Keys);
        assert_eq!(gw.effective_text_input_mode(), TextInputMode::Keys);
        assert_eq!(gw.on_text_input("aB"), 0);
        assert!(gw.reliable_queue.iter().all(|p| p.is_binary));
        assert_eq!(
            key_events(&gw),
            vec![
                ev(true, 0, "KeyA"),
                ev(false, 0, "KeyA"),
                ev(true, MOD_SHIFT, "ShiftLeft"),
                ev(true, MOD_SHIFT, "KeyB"),
                ev(false, MOD_SHIFT, "KeyB"),
                ev(false, 0, "ShiftLeft"),
            ]
        );
        // 按鍵模式送不出的字元照舊回報數量
        let mut gw = InputGateway::new();
        gw.set_host_platform(HostPlatform::MacOs);
        gw.set_text_input_mode(TextInputMode::Keys);
        assert_eq!(gw.on_text_input("測a"), 1);
    }

    #[test]
    fn linux_host_with_text_mode_dual_sends() {
        let mut gw = InputGateway::new();
        gw.set_host_platform(HostPlatform::Linux);
        gw.set_text_input_mode(TextInputMode::Text);
        assert_eq!(gw.effective_text_input_mode(), TextInputMode::Text);
        assert_eq!(gw.on_text_input("aB測"), 0);
        assert_eq!(gw.reliable_queue.len(), 2);
        assert!(gw.reliable_queue[0].is_binary);
        assert_eq!(gw.reliable_queue[0].bytes[0], 0x07);
        assert!(!gw.reliable_queue[1].is_binary);
        assert_eq!(gw.reliable_queue[1].bytes, r#"{"type":"text","text":"aB測"}"#.as_bytes());
    }

    #[test]
    fn default_mode_follows_the_host_platform() {
        for (platform, expected) in [
            (HostPlatform::Unknown, TextInputMode::Text),
            (HostPlatform::MacOs, TextInputMode::Text),
            (HostPlatform::Windows, TextInputMode::Text),
            (HostPlatform::Linux, TextInputMode::Keys),
        ] {
            let mut gw = InputGateway::new();
            assert_eq!(gw.text_input_mode(), None);
            gw.set_host_platform(platform);
            assert_eq!(gw.effective_text_input_mode(), expected);
        }
    }

    #[test]
    fn chosen_mode_survives_host_platform_changes() {
        let mut gw = InputGateway::new();
        gw.set_text_input_mode(TextInputMode::Keys);
        // 連線流程是先切模式、後設平台（或重連換了主機），選擇都不能被蓋掉
        gw.set_host_platform(HostPlatform::MacOs);
        assert_eq!(gw.text_input_mode(), Some(TextInputMode::Keys));
        assert_eq!(gw.effective_text_input_mode(), TextInputMode::Keys);
        gw.set_host_platform(HostPlatform::Linux);
        assert_eq!(gw.effective_text_input_mode(), TextInputMode::Keys);

        let mut gw = InputGateway::new();
        gw.set_host_platform(HostPlatform::Linux);
        gw.set_text_input_mode(TextInputMode::Text);
        gw.set_host_platform(HostPlatform::MacOs);
        assert_eq!(gw.effective_text_input_mode(), TextInputMode::Text);
        gw.set_host_platform(HostPlatform::Linux);
        assert_eq!(gw.effective_text_input_mode(), TextInputMode::Text);
    }

    #[test]
    fn text_input_mode_codes_round_trip() {
        assert_eq!(TextInputMode::from_code(0), Some(TextInputMode::Text));
        assert_eq!(TextInputMode::from_code(1), Some(TextInputMode::Keys));
        assert_eq!(TextInputMode::from_code(2), None);
        assert_eq!(TextInputMode::from_code(-1), None);
        assert_eq!(TextInputMode::Text.code(), 0);
        assert_eq!(TextInputMode::Keys.code(), 1);
    }

    #[test]
    fn magnify_goes_out_at_the_pointer_in_both_formats() {
        let mut gw = InputGateway::new();
        gw.on_pointer_move(0.25, 0.75, true, Instant::now());
        gw.on_magnify(MagnifyPhase::Change, 0.5);
        // 先補可靠的位置，再送捏合
        assert_eq!(gw.reliable_queue[0].bytes[0], OP_MOUSE_MOVE);
        assert_eq!(gw.reliable_queue[1].bytes[..3], [0x08, 1, 1]);
        assert!(!gw.reliable_queue[2].is_binary);
        let json: serde_json::Value = serde_json::from_slice(&gw.reliable_queue[2].bytes).unwrap();
        assert_eq!(json["type"], "magnify");
        assert_eq!(json["phase"], "change");
        assert_eq!(json["x"], 0.25);
        assert_eq!(json["amount"], 0.5);
        gw.reliable_queue.clear();
        gw.on_magnify(MagnifyPhase::Change, f32::NAN);
        assert!(gw.reliable_queue.is_empty());
        assert_eq!(MagnifyPhase::from_code(2), Some(MagnifyPhase::End));
        assert_eq!(MagnifyPhase::from_code(3), None);
    }

    #[test]
    fn test_seq_wraparound_matches_host_signed_delta() {
        let mut s = u32::MAX - 1;
        let s1 = next_monotonic_seq(&mut s); // u32::MAX
        let s2 = next_monotonic_seq(&mut s); // 1 (跳過 0)
        assert_eq!(s1, u32::MAX);
        assert_eq!(s2, 1);
        assert!(is_seq_newer(s2, s1));
        assert!(!is_seq_newer(s1, s2));
    }

    #[test]
    fn test_auto_barrier_before_key_and_release_all() {
        let mut gw = InputGateway::new();
        let t0 = Instant::now();

        gw.on_pointer_move(0.75, 0.25, true, t0);
        assert!(gw.unreliable_move_slot.is_some());
        assert!(gw.reliable_queue.is_empty());

        gw.on_key(true, false, "KeyA");
        assert!(gw.unreliable_move_slot.is_none());
        assert_eq!(gw.reliable_queue.len(), 2);
        assert_eq!(gw.reliable_queue[0].bytes[0], OP_MOUSE_MOVE);
        assert_eq!(gw.reliable_queue[1].bytes[0], OP_KEY_DOWN);

        gw.on_mouse_button(true, MouseButton::Left, 0.75, 0.25);
        gw.reliable_queue.clear();

        gw.release_all_held();
        assert_eq!(gw.reliable_queue.len(), 2);
        assert_eq!(gw.reliable_queue[0].bytes[0], OP_MOUSE_UP);
    }
}
