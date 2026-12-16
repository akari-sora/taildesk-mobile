use serde::Serialize;

pub const OP_MOUSE_MOVE: u8 = 0x01;
pub const OP_MOUSE_DOWN: u8 = 0x02;
pub const OP_MOUSE_UP: u8 = 0x03;
pub const OP_WHEEL: u8 = 0x04;
pub const OP_KEY_DOWN: u8 = 0x05;
pub const OP_KEY_UP: u8 = 0x06;

pub const MOD_SHIFT: u8 = 1;
pub const MOD_CTRL: u8 = 2;
pub const MOD_ALT: u8 = 4;
pub const MOD_META: u8 = 8;
pub const MOD_CAPS_LOCK: u8 = 16;

#[repr(u8)]
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum MouseButton {
    Left = 0,
    Middle = 1,
    Right = 2,
    Back = 3,
    Forward = 4,
}

impl MouseButton {
    pub fn from_u8(v: u8) -> Option<Self> {
        match v {
            0 => Some(Self::Left),
            1 => Some(Self::Middle),
            2 => Some(Self::Right),
            3 => Some(Self::Back),
            4 => Some(Self::Forward),
            _ => None,
        }
    }
}

#[inline]
pub fn norm_to_u16(norm: f32) -> u16 {
    if !norm.is_finite() {
        return 0;
    }
    (norm.clamp(0.0, 1.0) * 65535.0).round() as u16
}

/// 對齊三平台 Host 的有號 32 位元序號新舊判定：大於 0 才算較新封包
#[inline]
pub fn is_seq_newer(candidate: u32, last_seq: u32) -> bool {
    if candidate == 0 {
        return true;
    }
    if last_seq == 0 {
        return true;
    }
    (candidate.wrapping_sub(last_seq) as i32) > 0
}

#[inline]
pub fn next_monotonic_seq(current: &mut u32) -> u32 {
    *current = current.wrapping_add(1);
    if *current == 0 {
        *current = 1;
    }
    *current
}

pub fn pack_mouse_move(mods: u8, x_norm: f32, y_norm: f32, seq: u32) -> [u8; 10] {
    let ux = norm_to_u16(x_norm);
    let uy = norm_to_u16(y_norm);
    let mut b = [0u8; 10];
    b[0] = OP_MOUSE_MOVE;
    b[1] = mods;
    b[2..4].copy_from_slice(&ux.to_le_bytes());
    b[4..6].copy_from_slice(&uy.to_le_bytes());
    b[6..10].copy_from_slice(&seq.to_le_bytes());
    b
}

pub fn pack_mouse_button(
    down: bool,
    mods: u8,
    btn: MouseButton,
    x_norm: f32,
    y_norm: f32,
    seq: u32,
) -> [u8; 11] {
    let ux = norm_to_u16(x_norm);
    let uy = norm_to_u16(y_norm);
    let mut b = [0u8; 11];
    b[0] = if down { OP_MOUSE_DOWN } else { OP_MOUSE_UP };
    b[1] = mods;
    b[2] = btn as u8;
    b[3..5].copy_from_slice(&ux.to_le_bytes());
    b[5..7].copy_from_slice(&uy.to_le_bytes());
    b[7..11].copy_from_slice(&seq.to_le_bytes());
    b
}

pub fn pack_wheel(
    mods: u8,
    pixel_units: bool,
    coords: Option<(f32, f32)>,
    dx: f32,
    dy: f32,
) -> Option<[u8; 15]> {
    if !dx.is_finite() || !dy.is_finite() {
        return None;
    }
    let (has_xy, ux, uy) = match coords {
        Some((x, y)) => (true, norm_to_u16(x), norm_to_u16(y)),
        None => (false, 0, 0),
    };
    let flags = u8::from(pixel_units) | (u8::from(has_xy) << 1);
    let mut b = [0u8; 15];
    b[0] = OP_WHEEL;
    b[1] = mods;
    b[2] = flags;
    b[3..5].copy_from_slice(&ux.to_le_bytes());
    b[5..7].copy_from_slice(&uy.to_le_bytes());
    b[7..11].copy_from_slice(&dx.to_le_bytes());
    b[11..15].copy_from_slice(&dy.to_le_bytes());
    Some(b)
}

pub fn pack_key(down: bool, mods: u8, repeat: bool, w3c_code: &str) -> Option<Vec<u8>> {
    let code_bytes = w3c_code.as_bytes();
    if code_bytes.is_empty() || code_bytes.len() > 255 {
        return None;
    }
    let mut out = Vec::with_capacity(4 + code_bytes.len());
    out.push(if down { OP_KEY_DOWN } else { OP_KEY_UP });
    out.push(mods);
    out.push(u8::from(repeat));
    out.push(code_bytes.len() as u8);
    out.extend_from_slice(code_bytes);
    Some(out)
}

#[derive(Serialize)]
struct TextMessage<'a> {
    #[serde(rename = "type")]
    kind: &'static str,
    text: &'a str,
}

/// 將輸入法字串按字元安全切段（每段最多 512 chars，保證低於 Windows 8192 bytes 上限）
pub fn pack_text_chunks(text: &str) -> Vec<String> {
    if text.is_empty() {
        return Vec::new();
    }
    let mut out = Vec::new();
    let mut chunk = String::new();
    let mut count = 0usize;
    for ch in text.chars() {
        chunk.push(ch);
        count += 1;
        if count >= 512 {
            if let Ok(s) = serde_json::to_string(&TextMessage { kind: "text", text: &chunk }) {
                out.push(s);
            }
            chunk.clear();
            count = 0;
        }
    }
    if !chunk.is_empty() {
        if let Ok(s) = serde_json::to_string(&TextMessage { kind: "text", text: &chunk }) {
            out.push(s);
        }
    }
    out
}

pub fn pack_sas_json() -> &'static str {
    r#"{"type":"sas"}"#
}
