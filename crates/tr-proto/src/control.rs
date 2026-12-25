use serde::{Deserialize, Serialize};
use serde_json::Value;
use std::collections::HashMap;

/// 主機一次最多給幾個檔案（2.4.0 的 0x13 格式寫死的上限）
const MAX_OFFERED_FILES: usize = 32;

/// 主機上複製的一個檔案。拿它要用 `GET /api/files/download?token=…`；token 等於通行證，不要寫紀錄
#[derive(Clone, PartialEq, Deserialize, Serialize)]
pub struct OfferedFile {
    pub name: String,
    pub size: u64,
    pub token: String,
}

impl std::fmt::Debug for OfferedFile {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "OfferedFile {{ size: {} }}", self.size)
    }
}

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
    /// 主機上複製了檔案（一到 32 個）。之前那段文字已經不在剪貼簿裡了
    ClipboardFiles(Vec<OfferedFile>),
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
        Some("clipboard-file") => match files_from_json(&mut env.fields) {
            files if files.is_empty() => InboundHostMessage::UnknownText("clipboard-file".into()),
            files => InboundHostMessage::ClipboardFiles(files),
        },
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

/// 2.4.0 之前的 JSON：多個檔案放在 `files`，只有一個的時候直接寫在外層。壞掉的項目跳過
fn files_from_json(fields: &mut HashMap<String, Value>) -> Vec<OfferedFile> {
    let entries = match fields.remove("files") {
        Some(Value::Array(entries)) if !entries.is_empty() => entries,
        _ => vec![Value::Object(fields.drain().collect())],
    };
    entries
        .into_iter()
        .filter_map(|entry| serde_json::from_value::<OfferedFile>(entry).ok())
        .filter(|file| !file.token.is_empty())
        .take(MAX_OFFERED_FILES)
        .collect()
}

/// 0x13 後面的內容：[count u16] 加上每個檔案的 [size u64][token_len u16][token][name_len u16][name]。
/// 任何一段超出範圍就整個不要：前面讀出來的也不能信。Linux 的檔名可以不是 UTF-8，讀不懂的字換成 �，
/// 不能因為一個檔名就一個檔案都不給；token 要原樣送回去，所以一定要讀得懂
fn files_from_binary(data: &[u8]) -> Option<Vec<OfferedFile>> {
    fn take<'a>(rest: &mut &'a [u8], count: usize) -> Option<&'a [u8]> {
        let (head, tail) = rest.split_at_checked(count)?;
        *rest = tail;
        Some(head)
    }
    fn number(rest: &mut &[u8]) -> Option<usize> {
        take(rest, 2).map(|b| usize::from(u16::from_le_bytes([b[0], b[1]])))
    }
    fn text<'a>(rest: &mut &'a [u8]) -> Option<&'a [u8]> {
        let len = number(rest)?;
        take(rest, len)
    }
    let mut rest = data;
    let count = number(&mut rest)?;
    if count == 0 || count > MAX_OFFERED_FILES {
        return None;
    }
    (0..count)
        .map(|_| {
            let size = u64::from_le_bytes(take(&mut rest, 8)?.try_into().ok()?);
            let token = String::from_utf8(text(&mut rest)?.to_vec()).ok()?;
            let name = String::from_utf8_lossy(text(&mut rest)?).into_owned();
            (!token.is_empty()).then_some(OfferedFile { name, size, token })
        })
        .collect()
}

/// v2.4.0 downlink binary control frames（舊版 JSON，host 不再送 JSON）：
/// 0x10 cursor-embedded [op][0/1]
/// 0x11 cursor-shape [op][len u8][utf8]
/// 0x12 clipboard-text [op][flags bit0=fetch][len u32 LE][utf8]
/// 0x13 clipboard-file [op][count u16 LE] records(size u64 LE, token, name)（u16 長度字串）
/// 0x14 sas-result [op][0/1]
/// 0x15 clipboard-rich [op]
/// 0x16 host-update [op][state][progress][avail][error][notes]（u16 長度字串）
/// 0x16（主機更新）目前不用，回 UnknownBinary 讓上層忽略。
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
        Some(0x13) => files_from_binary(&data[1..]).map_or_else(unknown, InboundHostMessage::ClipboardFiles),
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

    fn file(name: &str, size: u64, token: &str) -> OfferedFile {
        OfferedFile { name: name.into(), size, token: token.into() }
    }

    /// 照 2.4.0 主機的寫法
    fn files_frame(files: &[OfferedFile]) -> Vec<u8> {
        let mut frame = vec![0x13];
        frame.extend((files.len() as u16).to_le_bytes());
        for f in files {
            frame.extend(f.size.to_le_bytes());
            for text in [&f.token, &f.name] {
                frame.extend((text.len() as u16).to_le_bytes());
                frame.extend(text.as_bytes());
            }
        }
        frame
    }

    #[test]
    fn files_copied_on_the_host() {
        let files = vec![file("報告.pdf", 5_000_000_000, "a1"), file("b.txt", 3, "b2")];
        assert_eq!(parse_host_binary_message(&files_frame(&files)), InboundHostMessage::ClipboardFiles(files.clone()));
        // 舊主機的 JSON：一個檔案寫在外層，多個放在 files
        assert_eq!(
            parse_host_message(r#"{"type":"clipboard-file","name":"b.txt","size":3,"token":"b2"}"#),
            InboundHostMessage::ClipboardFiles(vec![file("b.txt", 3, "b2")])
        );
        assert_eq!(
            parse_host_message(
                r#"{"type":"clipboard-file","name":"報告.pdf","size":5000000000,"token":"a1",
                    "files":[{"name":"報告.pdf","size":5000000000,"token":"a1"},{"name":1},{"name":"b.txt","size":3,"token":"b2"}]}"#
            ),
            InboundHostMessage::ClipboardFiles(files)
        );
    }

    /// Linux 的檔名是一串位元組，不一定是 UTF-8。一個怪名字不能讓其他檔案也收不到
    #[test]
    fn a_name_that_is_not_utf8_does_not_lose_the_others() {
        let mut frame = files_frame(&[file("a.txt", 1, "t1"), file("caf?.txt", 2, "t2"), file("b.txt", 3, "t3")]);
        let at = frame.windows(4).position(|w| w == b"caf?").unwrap() + 3;
        frame[at] = 0xE9; // Latin-1 的 é
        assert_eq!(
            parse_host_binary_message(&frame),
            InboundHostMessage::ClipboardFiles(vec![
                file("a.txt", 1, "t1"),
                file("caf\u{FFFD}.txt", 2, "t2"),
                file("b.txt", 3, "t3")
            ])
        );
    }

    #[test]
    fn broken_file_lists_are_ignored() {
        let whole = files_frame(&[file("a", 1, "t"), file("b", 2, "u")]);
        for cut in 1..whole.len() {
            assert!(
                matches!(parse_host_binary_message(&whole[..cut]), InboundHostMessage::UnknownBinary(_)),
                "cut at {cut}"
            );
        }
        for bad in [&[0x13, 0, 0][..], &[0x13, 255, 255, 1, 2, 3], &files_frame(&[file("no token", 1, "")])] {
            assert!(matches!(parse_host_binary_message(bad), InboundHostMessage::UnknownBinary(_)));
        }
        for bad in [r#"{"type":"clipboard-file"}"#, r#"{"type":"clipboard-file","files":[]}"#] {
            assert!(matches!(parse_host_message(bad), InboundHostMessage::UnknownText(_)));
        }
    }

    #[test]
    fn a_debug_line_never_shows_the_token_or_the_name() {
        let shown = format!("{:?}", InboundHostMessage::ClipboardFiles(vec![file("secret.txt", 7, "pass")]));
        assert!(!shown.contains("pass") && !shown.contains("secret"), "{shown}");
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
