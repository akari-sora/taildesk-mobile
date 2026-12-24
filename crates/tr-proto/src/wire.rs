use serde::Serialize;

pub const OP_MOUSE_MOVE: u8 = 0x01;
pub const OP_MOUSE_DOWN: u8 = 0x02;
pub const OP_MOUSE_UP: u8 = 0x03;
pub const OP_WHEEL: u8 = 0x04;
pub const OP_KEY_DOWN: u8 = 0x05;
pub const OP_KEY_UP: u8 = 0x06;
/// v2.4.0 起：文字輸入 binary frame（舊版是 JSON {"type":"text"}）
pub const OP_TEXT: u8 = 0x07;
/// v2.4.0 起：trackpad magnify binary frame（舊版是 JSON）
pub const OP_MAGNIFY: u8 = 0x08;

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
    if !chunk.is_empty()
        && let Ok(s) = serde_json::to_string(&TextMessage { kind: "text", text: &chunk })
    {
        out.push(s);
    }
    out
}

pub fn pack_sas_json() -> &'static str {
    r#"{"type":"sas"}"#
}

/// v2.4.0 起 SAS 改 plain text "sas"（舊版 JSON，host 不再解析）。
/// 雙送 plain + JSON：舊 host 忽略 plain、新 host 忽略 JSON，兩邊都相容。
pub fn pack_sas_plain() -> &'static str {
    "sas"
}

/// v2.4.0 binary text frame：[0x07][byte_len u16 LE][utf8]
/// 與 JSON 版同樣每段最多 512 chars；512 個 4-byte 字元 = 2048 bytes < u16 上限。
pub fn pack_text_binary_chunks(text: &str) -> Vec<Vec<u8>> {
    if text.is_empty() {
        return Vec::new();
    }
    let mut out = Vec::new();
    let mut chunk = String::new();
    let mut count = 0usize;
    let flush = |chunk: &mut String, out: &mut Vec<Vec<u8>>| {
        if chunk.is_empty() {
            return;
        }
        let bytes = chunk.as_bytes();
        let mut frame = Vec::with_capacity(3 + bytes.len());
        frame.push(OP_TEXT);
        frame.extend_from_slice(&(bytes.len() as u16).to_le_bytes());
        frame.extend_from_slice(bytes);
        out.push(frame);
        chunk.clear();
    };
    for ch in text.chars() {
        chunk.push(ch);
        count += 1;
        if count >= 512 {
            flush(&mut chunk, &mut out);
            count = 0;
        }
    }
    flush(&mut chunk, &mut out);
    out
}

/// v2.4.0 magnify frame：[0x08][phase 0=begin/1=change/2=end][flags bit0=has_pos]
/// [x u16 LE][y u16 LE][amount f32 LE]，固定 11 bytes。
pub fn pack_magnify(phase: u8, coords: Option<(f32, f32)>, amount: f32) -> Option<[u8; 11]> {
    if phase > 2 || !amount.is_finite() {
        return None;
    }
    let (has_pos, ux, uy) = match coords {
        Some((x, y)) => (true, norm_to_u16(x), norm_to_u16(y)),
        None => (false, 0, 0),
    };
    let mut b = [0u8; 11];
    b[0] = OP_MAGNIFY;
    b[1] = phase;
    b[2] = u8::from(has_pos);
    b[3..5].copy_from_slice(&ux.to_le_bytes());
    b[5..7].copy_from_slice(&uy.to_le_bytes());
    b[7..11].copy_from_slice(&amount.to_le_bytes());
    Some(b)
}

/// v2.4.0 之前的主機認的捏合訊息（JSON 文字）
pub fn pack_magnify_json(phase: u8, at: (f32, f32), amount: f32) -> String {
    let phase = match phase {
        0 => "begin",
        1 => "change",
        _ => "end",
    };
    serde_json::json!({"type": "magnify", "phase": phase, "x": at.0, "y": at.1, "amount": amount}).to_string()
}

#[cfg(test)]
mod tests {
    use super::*;

    // 主機對移動、按鈕、滾輪要求長度剛好相符，多一個或少一個位元組整包丟掉，
    // 所以這裡把每個欄位的位移釘死。

    #[test]
    fn mouse_move_layout() {
        let b = pack_mouse_move(MOD_SHIFT | MOD_CAPS_LOCK, 1.0, 0.0, 0x0403_0201);
        assert_eq!(b, [0x01, 17, 0xFF, 0xFF, 0x00, 0x00, 0x01, 0x02, 0x03, 0x04]);
    }

    #[test]
    fn mouse_button_layout() {
        let down = pack_mouse_button(true, MOD_CTRL, MouseButton::Right, 0.0, 1.0, 7);
        assert_eq!(down, [0x02, 2, 2, 0x00, 0x00, 0xFF, 0xFF, 7, 0, 0, 0]);
        let up = pack_mouse_button(false, 0, MouseButton::Forward, 0.0, 0.0, 8);
        assert_eq!(up[0], OP_MOUSE_UP);
        assert_eq!(up[2], 4);
    }

    #[test]
    fn wheel_layout_and_flags() {
        let b = pack_wheel(MOD_ALT, true, Some((1.0, 1.0)), 1.5, -2.0).unwrap();
        assert_eq!(b.len(), 15);
        assert_eq!(&b[..7], &[0x04, 4, 0b11, 0xFF, 0xFF, 0xFF, 0xFF]);
        assert_eq!(&b[7..11], &1.5f32.to_le_bytes());
        assert_eq!(&b[11..15], &(-2.0f32).to_le_bytes());

        let lines_no_xy = pack_wheel(0, false, None, 0.0, 3.0).unwrap();
        assert_eq!(lines_no_xy[2], 0);
        assert_eq!(&lines_no_xy[3..7], &[0, 0, 0, 0]);

        assert!(pack_wheel(0, true, None, f32::NAN, 0.0).is_none());
        assert!(pack_wheel(0, true, None, 0.0, f32::INFINITY).is_none());
    }

    #[test]
    fn key_layout_is_exactly_four_plus_n() {
        let b = pack_key(true, MOD_META, true, "KeyA").unwrap();
        assert_eq!(b, [0x05, 8, 1, 4, b'K', b'e', b'y', b'A']);
        let up = pack_key(false, 0, false, "Enter").unwrap();
        assert_eq!(up[0], OP_KEY_UP);
        assert_eq!(up.len(), 4 + 5);

        assert!(pack_key(true, 0, false, "").is_none());
        assert!(pack_key(true, 0, false, &"x".repeat(255)).is_some());
        assert!(pack_key(true, 0, false, &"x".repeat(256)).is_none());
    }

    #[test]
    fn coordinates_clamp_and_round() {
        assert_eq!(norm_to_u16(-0.5), 0);
        assert_eq!(norm_to_u16(2.0), 65535);
        assert_eq!(norm_to_u16(0.5), 32768);
        assert_eq!(norm_to_u16(f32::NAN), 0);
    }

    #[test]
    fn text_chunks_stay_under_the_windows_json_limit() {
        // 最壞情況：每個字元在 JSON 裡都要寫成 \u00XX（6 位元組）
        let worst = "\u{1}".repeat(1200);
        let chunks = pack_text_chunks(&worst);
        assert_eq!(chunks.len(), 3);
        assert!(chunks.iter().all(|c| c.len() <= 8192));
        assert!(pack_text_chunks("").is_empty());

        let cjk = pack_text_chunks("測試");
        assert_eq!(cjk, vec![r#"{"type":"text","text":"測試"}"#.to_string()]);
    }

    #[test]
    fn text_binary_layout_v240() {
        let frames = pack_text_binary_chunks("測試");
        assert_eq!(frames.len(), 1);
        assert_eq!(frames[0][0], OP_TEXT);
        assert_eq!(&frames[0][1..3], &6u16.to_le_bytes());
        assert_eq!(&frames[0][3..], "測試".as_bytes());
        assert!(pack_text_binary_chunks("").is_empty());
        let long = pack_text_binary_chunks(&"a".repeat(1200));
        assert_eq!(long.len(), 3);
        assert!(long.iter().all(|f| f.len() <= 3 + 512));
    }

    #[test]
    fn magnify_layout_v240() {
        let b = pack_magnify(1, Some((1.0, 0.0)), 0.5).unwrap();
        assert_eq!(&b[..7], &[0x08, 1, 1, 0xFF, 0xFF, 0x00, 0x00]);
        assert_eq!(&b[7..11], &0.5f32.to_le_bytes());
        assert!(pack_magnify(3, None, 0.5).is_none());
        assert!(pack_magnify(0, None, f32::NAN).is_none());
    }
}
