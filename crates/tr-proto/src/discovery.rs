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
    /// Tailnet 路徑才有：主機的 LAN 介面（mac/ip/broadcast/subnet），
    /// Wake-on-LAN 靠它記住離線後要喚醒哪張網卡。Direct 路徑不給。
    #[serde(default)]
    pub lan: Vec<LanInterface>,
}

/// `/api/device` 的 `lan[]` 和 `/api/status` 的 `lan[]` 共用形狀。
#[derive(Debug, Clone, Deserialize, PartialEq, Eq, Default)]
pub struct LanInterface {
    #[serde(default)]
    pub mac: String,
    #[serde(default)]
    pub ip: String,
    #[serde(default)]
    pub broadcast: String,
    #[serde(default)]
    pub subnet: String,
}

/// `/api/status` 的 `wakeablePeers[]`：連上的主機回報同 LAN 的離線裝置。
#[derive(Debug, Clone, Deserialize, PartialEq, Eq, Default)]
pub struct WakeablePeer {
    #[serde(default)]
    pub id: String,
    #[serde(default)]
    pub name: String,
    #[serde(default)]
    pub mac: String,
    #[serde(default)]
    pub broadcast: String,
    #[serde(default)]
    pub subnet: String,
    #[serde(rename = "deviceType", default)]
    pub device_type: String,
    #[serde(rename = "lastSeen", default)]
    pub last_seen: String,
}

/// MAC 正規化成 `AA:BB:CC:DD:EE:FF`；接受 `:` 或 `-` 分隔（上游兩種都收）。
/// 全 0、全 FF、長度或字元不對回 None。
pub fn normalize_mac(raw: &str) -> Option<String> {
    let text = raw.trim();
    let sep = if text.contains(':') { ':' } else { '-' };
    let parts: Vec<&str> = text.split(sep).collect();
    if parts.len() != 6 {
        return None;
    }
    let mut bytes = [0u8; 6];
    for (i, part) in parts.iter().enumerate() {
        if part.len() != 2 {
            return None;
        }
        bytes[i] = u8::from_str_radix(part, 16).ok()?;
    }
    if bytes.iter().all(|b| *b == 0) || bytes.iter().all(|b| *b == 0xFF) {
        return None;
    }
    Some(
        bytes
            .iter()
            .map(|b| format!("{b:02X}"))
            .collect::<Vec<_>>()
            .join(":"),
    )
}

/// broadcast 是不是合法 IPv4 且不是 0.0.0.0／127.x（比照上游 isValidBroadcastIPv4）。
pub fn is_valid_broadcast(ip: &str) -> bool {
    let parts: Vec<&str> = ip.trim().split('.').collect();
    if parts.len() != 4 {
        return false;
    }
    let mut octets = [0u8; 4];
    for (i, part) in parts.iter().enumerate() {
        if part.is_empty() || part.len() > 3 || !part.chars().all(|c| c.is_ascii_digit()) {
            return false;
        }
        match part.parse::<u8>() {
            Ok(v) if *part == v.to_string() => octets[i] = v,
            _ => return false,
        }
    }
    octets != [0, 0, 0, 0] && octets[0] != 127
}

/// 從 LAN 介面清單挑喚醒目標：第一個 MAC 合法且 broadcast 合法的。
/// 回 (正規化 MAC, broadcast)。
pub fn wake_target(lan: &[LanInterface]) -> Option<(String, String)> {
    lan.iter().find_map(|iface| {
        let mac = normalize_mac(&iface.mac)?;
        if is_valid_broadcast(&iface.broadcast) {
            Some((mac, iface.broadcast.trim().to_string()))
        } else {
            None
        }
    })
}

/// 喚醒中繼候選：一台已存裝置和它最近一次探測結果。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct RelayCandidate {
    pub address: String,
    pub online: bool,
    /// Direct 路徑（要 token）的主機不能當中繼：上游 /api/wake 對 Direct 回 403。
    pub needs_pairing: bool,
}

/// 挑一台在線的已存 host 幫忙送 magic packet：不能是目標自己、
/// 要在線、不能是 Direct 路徑、位址要是 https（Tailnet Serve）。
/// 沒有就回 None，UI 要明確告訴使用者先讓任一台裝置在線。
pub fn pick_relay_host<'a>(candidates: &'a [RelayCandidate], target_address: &str) -> Option<&'a str> {
    candidates
        .iter()
        .find(|c| {
            c.online
                && !c.needs_pairing
                && c.address != target_address
                && c.address.starts_with("https://")
        })
        .map(|c| c.address.as_str())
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

/// 短名 + suffix 組候選 origin。短名只接受單一 DNS label
/// （英數和連字號，不以連字號開頭結尾），避免把任意網址塞進掃描。
pub fn candidate_origin(short_name: &str, suffix: &str) -> Option<String> {
    let name = short_name.trim().to_ascii_lowercase();
    let suffix = suffix.trim().trim_matches('.').to_ascii_lowercase();
    if name.is_empty()
        || name.len() > 63
        || name.starts_with('-')
        || name.ends_with('-')
        || !name.chars().all(|c| c.is_ascii_alphanumeric() || c == '-')
        || suffix.is_empty()
        || !suffix.ends_with(".ts.net")
        || !suffix
            .chars()
            .all(|c| c.is_ascii_alphanumeric() || c == '-' || c == '.')
    {
        return None;
    }
    Some(format!("https://{name}.{suffix}:7443"))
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
        if host.is_empty()
            || !host.contains('.')
            || !host
                .chars()
                .all(|c| c.is_ascii_alphanumeric() || c == '-' || c == '.')
        {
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
    fn normalize_mac_accepts_colon_and_dash() {
        assert_eq!(normalize_mac("aa:bb:cc:dd:ee:01").as_deref(), Some("AA:BB:CC:DD:EE:01"));
        assert_eq!(normalize_mac("AA-BB-CC-DD-EE-01").as_deref(), Some("AA:BB:CC:DD:EE:01"));
        assert_eq!(normalize_mac("00:00:00:00:00:00"), None);
        assert_eq!(normalize_mac("FF:FF:FF:FF:FF:FF"), None);
        assert_eq!(normalize_mac("aa:bb:cc"), None);
        assert_eq!(normalize_mac("zz:bb:cc:dd:ee:01"), None);
    }

    #[test]
    fn wake_target_picks_first_valid_lan() {
        let info: DeviceInfo = serde_json::from_str(
            r#"{"service":"tailremote","name":"mac8","lan":[
              {"mac":"bad","ip":"192.168.1.8","broadcast":"192.168.1.255","subnet":"192.168.1.0/24"},
              {"mac":"aa:bb:cc:dd:ee:01","ip":"192.168.1.8","broadcast":"127.0.0.1","subnet":""},
              {"mac":"aa:bb:cc:dd:ee:02","ip":"10.0.0.8","broadcast":"10.0.0.255","subnet":"10.0.0.0/24"}
            ]}"#,
        )
        .unwrap();
        assert_eq!(
            wake_target(&info.lan),
            Some(("AA:BB:CC:DD:EE:02".to_string(), "10.0.0.255".to_string()))
        );
        assert!(!is_valid_broadcast("0.0.0.0"));
        assert!(!is_valid_broadcast("999.1.1.255"));
        assert!(is_valid_broadcast("255.255.255.255"));
    }

    #[test]
    fn pick_relay_host_skips_target_offline_and_direct() {
        let candidates = vec![
            RelayCandidate { address: "https://mac8.tail1.ts.net:7443".into(), online: false, needs_pairing: false },
            RelayCandidate { address: "http://192.168.1.9:7443".into(), online: true, needs_pairing: true },
            RelayCandidate { address: "https://mac9.tail1.ts.net:7443".into(), online: true, needs_pairing: false },
        ];
        assert_eq!(
            pick_relay_host(&candidates, "https://mac8.tail1.ts.net:7443"),
            Some("https://mac9.tail1.ts.net:7443")
        );
        assert_eq!(pick_relay_host(&candidates[..2], "https://mac8.tail1.ts.net:7443"), None);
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
