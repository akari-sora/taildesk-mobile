use std::collections::{BTreeSet, VecDeque};
use std::time::{Duration, Instant};
use tr_proto::wire::{
    MouseButton, OP_MOUSE_MOVE, next_monotonic_seq, pack_key, pack_mouse_button, pack_mouse_move,
    pack_sas_json, pack_text_chunks, pack_wheel,
};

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
            reliable_queue: VecDeque::with_capacity(64),
            unreliable_move_slot: None,
        }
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
        if let Some(back) = self.reliable_queue.back_mut() {
            if back.is_binary && back.bytes.len() == 10 && back.bytes[0] == OP_MOUSE_MOVE {
                back.bytes.copy_from_slice(pkt);
                return;
            }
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
        if let Some(pw) = self.pending_wheel.take() {
            if let Some(pkt) = pack_wheel(pw.mods, pw.pixel_units, pw.coords, pw.dx, pw.dy) {
                self.reliable_queue.push_back(ReliablePacket {
                    is_binary: true,
                    bytes: pkt.to_vec(),
                });
            }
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

        if let Some(pw) = self.pending_wheel.as_mut() {
            if pw.mods == self.active_mods
                && pw.pixel_units == pixel_units
                && now.saturating_duration_since(pw.queued_at) < Self::WHEEL_COALESCE_WINDOW
            {
                pw.dx += dx;
                pw.dy += dy;
                pw.coords = coords;
                return;
            }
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

    /// 輸入法組字直出（僅 macOS / Windows Host 支援）
    pub fn on_text_input(&mut self, text: &str) {
        self.flush_pending_wheel_now();
        self.emit_move_barrier_if_needed();
        for json_chunk in pack_text_chunks(text) {
            self.reliable_queue.push_back(ReliablePacket {
                is_binary: false,
                bytes: json_chunk.into_bytes(),
            });
        }
    }

    /// Windows Ctrl+Alt+Del (SAS)
    pub fn on_windows_sas(&mut self) {
        self.flush_pending_wheel_now();
        self.reliable_queue.push_back(ReliablePacket {
            is_binary: false,
            bytes: pack_sas_json().as_bytes().to_vec(),
        });
    }

    /// 週期定時推進：到期的滾輪與停手後的最終座標可靠確認（防最後一包 Unreliable 遺失）
    pub fn poll_timers(&mut self, now: Instant) {
        if let Some(pw) = &self.pending_wheel {
            if now.saturating_duration_since(pw.queued_at) >= Self::WHEEL_COALESCE_WINDOW {
                self.flush_pending_wheel_now();
            }
        }
        if let Some(deadline) = self.settle_deadline {
            if now >= deadline {
                self.emit_move_barrier_if_needed();
            }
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

    /// 優雅退背景或斷線前呼叫：盡力將所有按住的滑鼠鍵與鍵盤鍵補送 Up 封包（註：網路硬斷時仍依賴 Host 端回收）
    pub fn release_all_held(&mut self) {
        self.unreliable_move_slot = None;
        self.settle_deadline = None;
        self.pending_wheel = None;

        for btn_idx in 0..=4u8 {
            let bit = 1u8 << btn_idx;
            if (self.pressed_buttons_mask & bit) != 0 {
                if let Some(btn) = MouseButton::from_u8(btn_idx) {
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
    use tr_proto::wire::{OP_KEY_DOWN, OP_MOUSE_UP, is_seq_newer};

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
