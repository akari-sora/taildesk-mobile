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
