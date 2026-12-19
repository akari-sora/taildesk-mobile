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
