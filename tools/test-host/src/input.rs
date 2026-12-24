//! The input messages of TailRemote v2.4.0, read back into something a person or a test can compare.

use serde_json::{Value, json};
use std::time::{Duration, Instant};
use tr_proto::wire::{OP_KEY_DOWN, OP_KEY_UP, OP_MAGNIFY, OP_MOUSE_DOWN, OP_MOUSE_MOVE, OP_MOUSE_UP, OP_TEXT, OP_WHEEL};

#[derive(Debug, Clone, PartialEq)]
pub enum Input {
    Move { mods: u8, x: f32, y: f32, seq: u32 },
    Button { down: bool, mods: u8, button: u8, x: f32, y: f32, seq: u32 },
    Wheel { mods: u8, pixels: bool, at: Option<(f32, f32)>, dx: f32, dy: f32 },
    Key { down: bool, mods: u8, repeat: bool, code: String },
    Text(String),
    Magnify { phase: u8, at: Option<(f32, f32)>, amount: f32 },
    /// `video-ready`, `request-keyframe`, `sas` and the JSON messages for hosts before v2.4.0
    Plain(String),
    Unknown(Vec<u8>),
}

#[derive(Debug, Clone, PartialEq)]
pub struct Received {
    pub at: Instant,
    /// Label of the channel: `input` or `mouse`
    pub channel: &'static str,
    pub input: Input,
}

fn unit(bytes: &[u8]) -> f32 {
    f32::from(u16::from_le_bytes([bytes[0], bytes[1]])) / 65535.0
}

fn u32_at(b: &[u8], i: usize) -> u32 {
    u32::from_le_bytes([b[i], b[i + 1], b[i + 2], b[i + 3]])
}

fn f32_at(b: &[u8], i: usize) -> f32 {
    f32::from_bits(u32_at(b, i))
}

pub fn parse_binary(b: &[u8]) -> Input {
    let unknown = || Input::Unknown(b.to_vec());
    match b.first().copied() {
        Some(OP_MOUSE_MOVE) if b.len() == 10 => {
            Input::Move { mods: b[1], x: unit(&b[2..4]), y: unit(&b[4..6]), seq: u32_at(b, 6) }
        }
        Some(op @ (OP_MOUSE_DOWN | OP_MOUSE_UP)) if b.len() == 11 => Input::Button {
            down: op == OP_MOUSE_DOWN,
            mods: b[1],
            button: b[2],
            x: unit(&b[3..5]),
            y: unit(&b[5..7]),
            seq: u32_at(b, 7),
        },
        Some(OP_WHEEL) if b.len() == 15 => Input::Wheel {
            mods: b[1],
            pixels: b[2] & 1 != 0,
            at: (b[2] & 2 != 0).then(|| (unit(&b[3..5]), unit(&b[5..7]))),
            dx: f32_at(b, 7),
            dy: f32_at(b, 11),
        },
        Some(op @ (OP_KEY_DOWN | OP_KEY_UP)) if b.len() >= 4 && b.len() == 4 + b[3] as usize => {
            match std::str::from_utf8(&b[4..]) {
                Ok(code) => Input::Key { down: op == OP_KEY_DOWN, mods: b[1], repeat: b[2] & 1 != 0, code: code.to_string() },
                Err(_) => unknown(),
            }
        }
        Some(OP_TEXT) if b.len() >= 3 => {
            let n = u16::from_le_bytes([b[1], b[2]]) as usize;
            match b.get(3..3 + n).map(std::str::from_utf8) {
                Some(Ok(text)) => Input::Text(text.to_string()),
                _ => unknown(),
            }
        }
        Some(OP_MAGNIFY) if b.len() == 11 => Input::Magnify {
            phase: b[1],
            at: (b[2] & 1 != 0).then(|| (unit(&b[3..5]), unit(&b[5..7]))),
            amount: f32_at(b, 7),
        },
        _ => unknown(),
    }
}

impl Received {
    /// One line of the log
    pub fn to_json(&self, start: Instant) -> Value {
        let mut v = match &self.input {
            Input::Move { mods, x, y, seq } => json!({"op": "move", "mods": mods, "x": x, "y": y, "seq": seq}),
            Input::Button { down, mods, button, x, y, seq } => {
                json!({"op": if *down { "button-down" } else { "button-up" }, "button": button, "mods": mods, "x": x, "y": y, "seq": seq})
            }
            Input::Wheel { mods, pixels, at, dx, dy } => {
                json!({"op": "wheel", "mods": mods, "pixels": pixels, "at": at.map(|(x, y)| [x, y]), "dx": dx, "dy": dy})
            }
            Input::Key { down, mods, repeat, code } => {
                json!({"op": if *down { "key-down" } else { "key-up" }, "code": code, "mods": mods, "repeat": repeat})
            }
            Input::Text(text) => json!({"op": "text", "text": text}),
            Input::Magnify { phase, at, amount } => {
                json!({"op": "magnify", "phase": phase, "at": at.map(|(x, y)| [x, y]), "amount": amount})
            },
            Input::Plain(text) => json!({"op": "plain", "text": text}),
            Input::Unknown(bytes) => json!({"op": "unknown", "bytes": bytes}),
        };
        let since = self.at.checked_duration_since(start).unwrap_or(Duration::ZERO);
        v["ms"] = json!((since.as_secs_f64() * 1e6).round() / 1e3);
        v["channel"] = json!(self.channel);
        v
    }

    /// Short text for the picture
    pub fn summary(&self) -> String {
        match &self.input {
            Input::Move { x, y, .. } => format!("move {x:.3} {y:.3}"),
            Input::Button { down, button, x, y, .. } => {
                let name = ["left", "middle", "right", "back", "forward"].get(*button as usize).unwrap_or(&"?");
                format!("{name} {} {x:.3} {y:.3}", if *down { "down" } else { "up" })
            }
            Input::Wheel { dx, dy, pixels, .. } => format!("wheel {dx:.1} {dy:.1} {}", if *pixels { "px" } else { "lines" }),
            Input::Key { down, code, mods, repeat } => {
                format!("{code} {}{} mods {mods}", if *down { "down" } else { "up" }, if *repeat { " repeat" } else { "" })
            }
            Input::Text(text) => format!("text {text:?}"),
            Input::Magnify { phase, amount, .. } => format!("magnify {phase} {amount:.3}"),
            Input::Plain(text) => text.clone(),
            Input::Unknown(bytes) => format!("unknown {bytes:?}"),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use tr_proto::wire::{MouseButton, pack_key, pack_magnify, pack_mouse_button, pack_mouse_move, pack_text_binary_chunks, pack_wheel};

    #[test]
    fn reads_back_what_the_client_packs() {
        assert_eq!(parse_binary(&pack_mouse_move(3, 1.0, 0.0, 7)), Input::Move { mods: 3, x: 1.0, y: 0.0, seq: 7 });
        assert_eq!(
            parse_binary(&pack_mouse_button(true, 0, MouseButton::Forward, 0.0, 1.0, 9)),
            Input::Button { down: true, mods: 0, button: 4, x: 0.0, y: 1.0, seq: 9 }
        );
        assert_eq!(
            parse_binary(&pack_wheel(2, true, Some((1.0, 0.0)), -1.5, 120.0).unwrap()),
            Input::Wheel { mods: 2, pixels: true, at: Some((1.0, 0.0)), dx: -1.5, dy: 120.0 }
        );
        assert_eq!(
            parse_binary(&pack_key(false, 1, true, "ShiftRight").unwrap()),
            Input::Key { down: false, mods: 1, repeat: true, code: "ShiftRight".into() }
        );
        assert_eq!(parse_binary(&pack_text_binary_chunks("測試")[0]), Input::Text("測試".into()));
        assert_eq!(
            parse_binary(&pack_magnify(1, Some((0.0, 1.0)), 0.25).unwrap()),
            Input::Magnify { phase: 1, at: Some((0.0, 1.0)), amount: 0.25 }
        );
        assert_eq!(parse_binary(&[0x01, 2]), Input::Unknown(vec![1, 2]));
    }
}
