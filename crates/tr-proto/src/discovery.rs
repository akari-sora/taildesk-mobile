//! 裝置發現的純邏輯：桌面版 panel 是讀本機 Tailscale peer 清單再逐台探
//! `GET /api/device`；手機沙盒讀不到 peer 清單，所以改成兩條路共用同一套
//! 判斷規則——已存裝置自動探測，和 Tailscale API 唯讀匯入後探測。
//! 這裡只放不碰網路、不碰儲存的函式，Android／iOS 各自鏡射同一套規則
//! 並用各自的單元測試釘住，避免三邊行為漂移。

use serde::Deserialize;

/// `GET /api/device` 回的欄位（上游三個平台一致的部分）。
/// 探測不帶 token：Tailnet 路徑靠來源 peer 身分，Direct 路徑會回 401，
/// 那種裝置在清單上顯示為「需要配對」而不是消失。
#[derive(Debug, Clone, Deserialize, PartialEq, Eq)]
pub struct DeviceInfo {
    #[serde(default)]
    pub service: String,
    #[serde(default)]
    pub name: String,
    #[serde(rename = "deviceType", default)]
    pub device_type: String,
    #[serde(default)]
    pub viewing: bool,
}

impl DeviceInfo {
    /// 是不是真的 TailRemote 主機。只看 `service`，不比對名稱。
    pub fn is_tailremote(&self) -> bool {
        self.service == "tailremote"
    }
}

/// 從 `/api/status` 的 `url`（`https://<machine>.<tailnet>.ts.net:7443`）
/// 學 tailnet suffix：去掉第一個 label 和埠。不是 `*.ts.net` 就回 None，
/// 不要把一般網域誤認成 tailnet。
pub fn tailnet_suffix_from_status_url(url: &str) -> Option<String> {
    let host = url
        .trim()
        .split_once("://")
        .map(|(_, rest)| rest)
        .unwrap_or(url.trim())
        .split('/')
        .next()
        .unwrap_or("")
        .split(':')
        .next()
        .unwrap_or("")
        .trim_end_matches('.')
        .to_ascii_lowercase();
    let mut labels = host.split('.');
    let _machine = labels.next()?;
    let suffix: Vec<&str> = labels.collect();
    if suffix.len() < 3 || !host.ends_with(".ts.net") {
        return None;
    }
    Some(suffix.join("."))
}

/// 單一 DNS label 是否合法：1–63 字元、英數和連字號、不以連字號開頭結尾。
/// 空 label（`a..ts.net`）和連字號開頭的 label 都不算。
pub fn is_valid_dns_label(label: &str) -> bool {
    !label.is_empty()
        && label.len() <= 63
        && !label.starts_with('-')
        && !label.ends_with('-')
        && label
            .chars()
            .all(|c| c.is_ascii_alphanumeric() || c == '-')
}

/// 完整主機名是否合法：每個 label 都合法、總長不超過 253。
pub fn is_valid_dns_host(host: &str) -> bool {
    let host = host.trim().trim_end_matches('.');
    !host.is_empty()
        && host.len() <= 253
        && host.split('.').all(is_valid_dns_label)
}

/// 短名 + suffix 組候選 origin。短名只接受單一 DNS label，
/// suffix 每個 label 也都要合法，避免把任意網址塞進掃描。
pub fn candidate_origin(short_name: &str, suffix: &str) -> Option<String> {
    let name = short_name.trim().to_ascii_lowercase();
    let suffix = suffix.trim().trim_matches('.').to_ascii_lowercase();
    if !is_valid_dns_label(&name)
        || !suffix.ends_with(".ts.net")
        || !is_valid_dns_host(&suffix)
    {
        return None;
    }
    Some(format!("https://{name}.{suffix}:7443"))
}

/// 把使用者輸入的位址正規化成 origin（`scheme://host[:port]`），
/// 當已存裝置的身分用：scheme/host 小寫、去尾點、去路徑/query/fragment
/// （含 token）。沒寫 scheme 時照連線規則補：IPv4 補 http、其他補 https。
/// 解析不出主機就回 None，呼叫端保留原字串不要亂猜。
pub fn normalize_origin(address: &str) -> Option<String> {
    let text = address.trim();
    if text.is_empty() {
        return None;
    }
    let (scheme, rest) = match text.split_once("://") {
        Some((scheme, rest)) => (scheme.to_ascii_lowercase(), rest),
        None => {
            let host_part = text
                .split(['/', '?', '#'])
                .next()
                .unwrap_or("")
                .rsplit('@')
                .next()
                .unwrap_or("")
                .split(':')
                .next()
                .unwrap_or("");
            let is_ipv4 = host_part.split('.').count() == 4
                && host_part
                    .split('.')
                    .all(|p| !p.is_empty() && p.chars().all(|c| c.is_ascii_digit()));
            (if is_ipv4 { "http" } else { "https" }.to_string(), text)
        }
    };
    if scheme != "http" && scheme != "https" {
        return None;
    }
    let authority = rest.split(['/', '?', '#']).next().unwrap_or("");
    // 帳號密碼不支援；有 @ 就只取後面的主機部分當身分
    let authority = authority.rsplit('@').next().unwrap_or("");
    let (host, port) = if let Some(end) = authority.find(']') {
        // IPv6 字面值：[::1]:7443
        let (host, tail) = authority.split_at(end + 1);
        let port = tail.strip_prefix(':').filter(|p| !p.is_empty());
        (host.to_ascii_lowercase(), port)
    } else {
        match authority.rsplit_once(':') {
            Some((host, port)) if !port.is_empty() && port.chars().all(|c| c.is_ascii_digit()) => {
                (host.to_ascii_lowercase(), Some(port))
            }
            _ => (authority.to_ascii_lowercase(), None),
        }
    };
    let host = host.trim_end_matches('.').to_string();
    if host.is_empty() {
        return None;
    }
    let port_part = match port {
        Some(p) => {
            let value: u32 = p.parse().ok()?;
            if value == 0 || value > 65535 {
                return None;
            }
            // 預設埠不寫，https://host 和 https://host:443 是同一台
            if (scheme == "https" && value == 443) || (scheme == "http" && value == 80) {
                String::new()
            } else {
                format!(":{value}")
            }
        }
        None => String::new(),
    };
    Some(format!("{scheme}://{host}{port_part}"))
}

/// 從位址的 query 取 token：參數名不分大小寫、必須整段等於 `token`
/// （`xtoken=` 不算），值做 percent-decode（`+` 當空白）。
pub fn extract_token(address: &str) -> Option<String> {
    let query = address.split_once('?')?.1.split('#').next().unwrap_or("");
    for pair in query.split('&') {
        let (name, value) = pair.split_once('=').unwrap_or((pair, ""));
        if name.eq_ignore_ascii_case("token") {
            let decoded = percent_decode(value);
            return if decoded.is_empty() { None } else { Some(decoded) };
        }
    }
    None
}

fn percent_decode(text: &str) -> String {
    let bytes = text.as_bytes();
    let mut out: Vec<u8> = Vec::with_capacity(bytes.len());
    let mut i = 0;
    while i < bytes.len() {
        match bytes[i] {
            b'+' => {
                out.push(b' ');
                i += 1;
            }
            b'%' if i + 2 < bytes.len() => {
                let hex = std::str::from_utf8(&bytes[i + 1..i + 3]).unwrap_or("");
                match u8::from_str_radix(hex, 16) {
                    Ok(byte) => {
                        out.push(byte);
                        i += 3;
                    }
                    Err(_) => {
                        out.push(bytes[i]);
                        i += 1;
                    }
                }
            }
            byte => {
                out.push(byte);
                i += 1;
            }
        }
    }
    String::from_utf8_lossy(&out).into_owned()
}

/// Tailscale API `GET /api/v2/tailnet/-/devices` 的一台裝置，
/// 只取發現需要的欄位，其餘忽略。
#[derive(Debug, Clone, Deserialize, PartialEq, Eq)]
pub struct TailscaleApiDevice {
    #[serde(default)]
    pub name: String,
    #[serde(default)]
    pub hostname: String,
    #[serde(default)]
    pub os: String,
    #[serde(rename = "lastSeen", default)]
    pub last_seen: String,
    #[serde(rename = "connectedToControl", default)]
    pub connected_to_control: bool,
    #[serde(default)]
    pub addresses: Vec<String>,
}

impl TailscaleApiDevice {
    pub fn is_desktop(&self) -> bool {
        matches!(
            self.os.trim().to_ascii_lowercase().as_str(),
            "macos" | "windows" | "linux"
        )
    }

    /// 探測用的 origin：API 的 `name` 是完整 MagicDNS 名稱。
    /// 沒有合法名稱就回 None，不要猜。
    pub fn probe_origin(&self) -> Option<String> {
        let host = self.name.trim().trim_end_matches('.').to_ascii_lowercase();
        if !host.contains('.') || !is_valid_dns_host(&host) {
            return None;
        }
        Some(format!("https://{host}:7443"))
    }

    pub fn display_name(&self) -> String {
        if !self.hostname.trim().is_empty() {
            return self.hostname.trim().to_string();
        }
        self.name
            .split('.')
            .next()
            .unwrap_or("")
            .trim()
            .to_string()
    }
}

#[derive(Debug, Clone, Deserialize, Default)]
pub struct TailscaleDevicesResponse {
    #[serde(default)]
    pub devices: Vec<TailscaleApiDevice>,
}

impl TailscaleDevicesResponse {
    /// 篩出可探測的桌面裝置，依名稱排序、origin 去重。
    pub fn desktop_candidates(&self) -> Vec<&TailscaleApiDevice> {
        let mut seen = std::collections::HashSet::new();
        let mut out: Vec<&TailscaleApiDevice> = self
            .devices
            .iter()
            .filter(|d| d.is_desktop())
            .filter(|d| match d.probe_origin() {
                Some(origin) => seen.insert(origin),
                None => false,
            })
            .collect();
        out.sort_by_key(|d| d.display_name().to_ascii_lowercase());
        out
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn device_info_requires_tailremote_service() {
        let info: DeviceInfo = serde_json::from_str(
            r#"{"service":"tailremote","name":"mac8","deviceType":"laptop","viewing":true}"#,
        )
        .unwrap();
        assert!(info.is_tailremote());
        assert!(info.viewing);
        let other: DeviceInfo = serde_json::from_str(r#"{"service":"other"}"#).unwrap();
        assert!(!other.is_tailremote());
    }

    #[test]
    fn suffix_is_learned_only_from_ts_net_status_url() {
        assert_eq!(
            tailnet_suffix_from_status_url("https://mac8.tail1234.ts.net:7443").as_deref(),
            Some("tail1234.ts.net")
        );
        assert_eq!(
            tailnet_suffix_from_status_url("https://example.com:7443"),
            None
        );
        assert_eq!(tailnet_suffix_from_status_url(""), None);
    }

    #[test]
    fn candidate_origin_validates_short_name() {
        assert_eq!(
            candidate_origin("Mac9", "tail1234.ts.net").as_deref(),
            Some("https://mac9.tail1234.ts.net:7443")
        );
        assert_eq!(candidate_origin("a.b", "tail1234.ts.net"), None);
        assert_eq!(candidate_origin("-bad", "tail1234.ts.net"), None);
        assert_eq!(candidate_origin("mac9", "example.com"), None);
        // 空 label 和連字號開頭的 suffix label 都不接受
        assert_eq!(candidate_origin("mac9", "tail..ts.net"), None);
        assert_eq!(candidate_origin("mac9", "-tail.ts.net"), None);
        assert_eq!(candidate_origin("mac9", "tail-.ts.net"), None);
    }

    #[test]
    fn normalize_origin_dedupes_same_host() {
        let expected = Some("https://mac8.tail1234.ts.net:7443".to_string());
        assert_eq!(normalize_origin("https://MAC8.tail1234.ts.net:7443/"), expected);
        assert_eq!(
            normalize_origin("https://mac8.tail1234.ts.net:7443/?token=secret"),
            expected
        );
        assert_eq!(normalize_origin("mac8.tail1234.ts.net:7443"), expected);
        assert_eq!(
            normalize_origin("HTTPS://mac8.tail1234.ts.net.:7443/path#frag"),
            expected
        );
        assert_eq!(
            normalize_origin("https://mac8.tail1234.ts.net:443").as_deref(),
            Some("https://mac8.tail1234.ts.net")
        );
        assert_eq!(
            normalize_origin("192.168.1.10:7444/").as_deref(),
            Some("http://192.168.1.10:7444")
        );
        assert_eq!(normalize_origin(""), None);
        assert_eq!(normalize_origin("ftp://mac8"), None);
    }

    #[test]
    fn extract_token_parses_query() {
        assert_eq!(
            extract_token("http://192.168.1.10:7444/?Token=a%20b%2Bc").as_deref(),
            Some("a b+c")
        );
        assert_eq!(extract_token("http://192.168.1.10:7444/?xtoken=nope"), None);
        assert_eq!(
            extract_token("http://192.168.1.10:7444/?x=1&token=t&y=2").as_deref(),
            Some("t")
        );
        assert_eq!(extract_token("https://mac8.tail1234.ts.net:7443"), None);
        assert_eq!(extract_token("http://192.168.1.10:7444/?token="), None);
    }

    #[test]
    fn api_devices_filter_desktop_and_dedupe() {
        let resp: TailscaleDevicesResponse = serde_json::from_str(
            r#"{"devices":[
              {"name":"mac9.tail1234.ts.net","hostname":"mac9","os":"macOS","connectedToControl":true},
              {"name":"phone.tail1234.ts.net","hostname":"phone","os":"iOS"},
              {"name":"mac8.tail1234.ts.net","hostname":"mac8","os":"macos"},
              {"name":"mac8.tail1234.ts.net","hostname":"mac8","os":"macos"},
              {"name":"","hostname":"noname","os":"linux"}
            ]}"#,
        )
        .unwrap();
        let names: Vec<String> = resp
            .desktop_candidates()
            .iter()
            .map(|d| d.display_name())
            .collect();
        assert_eq!(names, vec!["mac8", "mac9"]);
        assert_eq!(
            resp.desktop_candidates()[0].probe_origin().as_deref(),
            Some("https://mac8.tail1234.ts.net:7443")
        );
    }
}
