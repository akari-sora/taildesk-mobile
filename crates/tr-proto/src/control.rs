use serde::Deserialize;
use serde_json::Value;
use std::collections::HashMap;

#[derive(Debug, Clone, PartialEq)]
pub enum InboundHostMessage {
    DisplayConfigurationChanged,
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
    if trimmed == "display-configuration-changed" {
        return InboundHostMessage::DisplayConfigurationChanged;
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
/// taildesk 目前只消費 cursor/sas；其餘回 UnknownBinary 讓上層忽略。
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
