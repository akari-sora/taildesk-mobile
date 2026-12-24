use serde::Deserialize;
use serde_json::Value;
use std::collections::HashMap;

#[derive(Debug, Clone, PartialEq)]
pub enum InboundHostMessage {
    DisplayConfigurationChanged,
    /// 別的裝置接手了這台主機，這個工作階段馬上會被主機關掉
    SessionReplaced,
    /// 主機上的人開始控制別台，這個工作階段馬上會被主機關掉
    DirectionSwitched,
    CursorEmbedded {
        embedded: bool,
        extra: HashMap<String, Value>,
    },
    CursorShape {
        cursor: String,
        extra: HashMap<String, Value>,
    },
    SasResult {
        ok: bool,
        extra: HashMap<String, Value>,
    },
    /// 主機的剪貼簿換了，內容就是這段文字
    ClipboardText(String),
    /// 主機的剪貼簿換了，內容太大或不是純文字，要另外去拿
    ClipboardChanged,
    UnknownText(String),
    UnknownBinary(Vec<u8>),
    UnknownJson(Value),
}

#[derive(Deserialize)]
struct RawEnvelope {
    #[serde(rename = "type")]
    msg_type: Option<String>,
    #[serde(flatten)]
    fields: HashMap<String, Value>,
}

pub fn parse_host_message(raw: &str) -> InboundHostMessage {
    let trimmed = raw.trim();
    match trimmed {
        "display-configuration-changed" => return InboundHostMessage::DisplayConfigurationChanged,
        "session-replaced" => return InboundHostMessage::SessionReplaced,
        "direction-switched" => return InboundHostMessage::DirectionSwitched,
        _ => {}
    }
    let Ok(mut env) = serde_json::from_str::<RawEnvelope>(trimmed) else {
        return InboundHostMessage::UnknownText(trimmed.to_string());
    };
    match env.msg_type.as_deref() {
        Some("cursor-embedded") => InboundHostMessage::CursorEmbedded {
            embedded: env
                .fields
                .remove("embedded")
                .and_then(|v| v.as_bool())
                .unwrap_or(false),
            extra: env.fields,
        },
        Some("cursor-shape") => InboundHostMessage::CursorShape {
            cursor: env
                .fields
                .remove("cursor")
                .and_then(|v| v.as_str().map(String::from))
                .unwrap_or_else(|| "default".to_string()),
            extra: env.fields,
        },
        Some("sas-result") => InboundHostMessage::SasResult {
            ok: env
                .fields
                .remove("ok")
                .and_then(|v| v.as_bool())
                .unwrap_or(false),
            extra: env.fields,
        },
        Some("clipboard-rich") => InboundHostMessage::ClipboardChanged,
        Some("clipboard-text") if env.fields.get("fetch").and_then(Value::as_bool) == Some(true) => {
            InboundHostMessage::ClipboardChanged
        }
        Some("clipboard-text") if env.fields.get("text").is_some_and(Value::is_string) => {
            let Some(Value::String(text)) = env.fields.remove("text") else { unreachable!() };
            InboundHostMessage::ClipboardText(text)
        }
        _ => InboundHostMessage::UnknownJson(
            serde_json::from_str(trimmed).unwrap_or(Value::Null),
        ),
    }
}

/// v2.4.0 downlink binary control frames（舊版 JSON，host 不再送 JSON）：
/// 0x10 cursor-embedded [op][0/1]
/// 0x11 cursor-shape [op][len u8][utf8]
/// 0x12 clipboard-text [op][flags bit0=fetch][len u32 LE][utf8]
/// 0x13 clipboard-file [op][count u16 LE] records(size u64, token, name)
/// 0x14 sas-result [op][0/1]
/// 0x15 clipboard-rich [op]
/// 0x16 host-update [op][state][progress][avail][error][notes]（u16 長度字串）
/// 0x13（檔案）和 0x16（主機更新）目前不用，回 UnknownBinary 讓上層忽略。
pub fn parse_host_binary_message(data: &[u8]) -> InboundHostMessage {
    let unknown = || InboundHostMessage::UnknownBinary(data.to_vec());
    match data.first() {
        Some(0x10) if data.len() >= 2 => InboundHostMessage::CursorEmbedded {
            embedded: data[1] != 0,
            extra: HashMap::new(),
        },
        Some(0x11) if data.len() >= 2 => {
            let slen = data[1] as usize;
            if data.len() < 2 + slen {
                return unknown();
            }
            match std::str::from_utf8(&data[2..2 + slen]) {
                Ok(shape) => InboundHostMessage::CursorShape {
                    cursor: shape.to_string(),
                    extra: HashMap::new(),
                },
                Err(_) => unknown(),
            }
        }
        Some(0x12) if data.len() >= 6 => {
            let len = u32::from_le_bytes([data[2], data[3], data[4], data[5]]) as usize;
            if data[1] & 1 != 0 {
                return InboundHostMessage::ClipboardChanged;
            }
            match len.checked_add(6).and_then(|end| data.get(6..end)).map(std::str::from_utf8) {
                Some(Ok(text)) => InboundHostMessage::ClipboardText(text.to_string()),
                _ => unknown(),
            }
        }
        Some(0x15) => InboundHostMessage::ClipboardChanged,
        Some(0x14) if data.len() >= 2 => InboundHostMessage::SasResult {
            ok: data[1] != 0,
            extra: HashMap::new(),
        },
        _ => unknown(),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn plain_words_of_the_host() {
        assert_eq!(parse_host_message("session-replaced"), InboundHostMessage::SessionReplaced);
        assert_eq!(parse_host_message(" direction-switched\n"), InboundHostMessage::DirectionSwitched);
        assert_eq!(
            parse_host_message("display-configuration-changed"),
            InboundHostMessage::DisplayConfigurationChanged
        );
        assert_eq!(parse_host_message("something"), InboundHostMessage::UnknownText("something".into()));
    }

    #[test]
    fn clipboard_text_comes_along_or_has_to_be_fetched() {
        let mut frame = vec![0x12, 0, 6, 0, 0, 0];
        frame.extend_from_slice("測試".as_bytes());
        assert_eq!(parse_host_binary_message(&frame), InboundHostMessage::ClipboardText("測試".into()));
        // 太長的只說「有新的」，內容自己去拿
        assert_eq!(parse_host_binary_message(&[0x12, 1, 0, 0, 0, 0]), InboundHostMessage::ClipboardChanged);
        assert_eq!(parse_host_binary_message(&[0x15]), InboundHostMessage::ClipboardChanged);
        // 長度比內容長、長度大到會溢位、不是 UTF-8：都不能 panic
        for bad in [&[0x12, 0, 9, 0, 0, 0, 65][..], &[0x12, 0, 255, 255, 255, 255], &[0x12, 0, 1, 0, 0, 0, 0xFF]] {
            assert_eq!(parse_host_binary_message(bad), InboundHostMessage::UnknownBinary(bad.to_vec()));
        }
    }

    #[test]
    fn binary_cursor_and_sas_v240() {
        assert_eq!(
            parse_host_binary_message(&[0x10, 1]),
            InboundHostMessage::CursorEmbedded { embedded: true, extra: HashMap::new() }
        );
        assert_eq!(
            parse_host_binary_message(&[0x11, 4, b't', b'e', b'x', b't']),
            InboundHostMessage::CursorShape { cursor: "text".into(), extra: HashMap::new() }
        );
        assert_eq!(
            parse_host_binary_message(&[0x14, 0]),
            InboundHostMessage::SasResult { ok: false, extra: HashMap::new() }
        );
        // truncated / unknown opcodes are ignored, not panics
        assert!(matches!(parse_host_binary_message(&[0x11, 9, b'a']), InboundHostMessage::UnknownBinary(_)));
        assert!(matches!(parse_host_binary_message(&[0x16, 2, 255]), InboundHostMessage::UnknownBinary(_)));
        assert!(matches!(parse_host_binary_message(&[]), InboundHostMessage::UnknownBinary(_)));
    }

    #[test]
    fn clipboard_json_of_hosts_before_240() {
        let text = |raw: &str| parse_host_message(raw);
        assert_eq!(
            text(r#"{"type":"clipboard-text","text":"hello 你好\n"}"#),
            InboundHostMessage::ClipboardText("hello 你好\n".into())
        );
        // 太長的和有圖片的只說「有新的」
        assert_eq!(text(r#"{"type":"clipboard-text","fetch":true}"#), InboundHostMessage::ClipboardChanged);
        assert_eq!(text(r#"{"type":"clipboard-rich"}"#), InboundHostMessage::ClipboardChanged);
        // 沒有內容、內容不是文字：不當成剪貼簿
        for bad in [r#"{"type":"clipboard-text"}"#, r#"{"type":"clipboard-text","text":5}"#] {
            assert!(matches!(text(bad), InboundHostMessage::UnknownJson(_)));
        }
    }

    #[test]
    fn legacy_json_still_parses() {
        assert!(matches!(
            parse_host_message(r#"{"type":"sas-result","ok":true}"#),
            InboundHostMessage::SasResult { ok: true, .. }
        ));
        assert_eq!(
            parse_host_message("display-configuration-changed"),
            InboundHostMessage::DisplayConfigurationChanged
        );
    }
}
