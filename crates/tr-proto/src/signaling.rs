use serde::{Deserialize, Serialize};
use serde_json::Value;
use std::collections::HashMap;

/// 真 host 實測過的版本（CI real-host 對 v2.1.0 連過線）。
pub const VERIFIED_HOST_VERSION: &str = "2.1.0";
/// Protocol 已逐項查核到此版（上游 CHANGELOG + web/session.js offer 欄位），
/// 但尚未對真 host 實測；不要把這當成已驗證。
pub const PROTOCOL_CHECKED_HOST_VERSION: &str = "2.4.0";
/// CI real-host 應下載的主機版本（scripts 預設 v2.4.0；workflow pin 仍 v2.1.0，待 owner 更新）。
pub const CI_HOST_VERSION: &str = "2.4.0";
/// 已知的版本：實測過的 + protocol 查核過的（後者在 App 跳較輕提醒）。
pub const KNOWN_HOST_VERSIONS: [&str; 6] = ["2.1.0", "2.2.0", "2.3.0", "2.3.1", "2.3.2", "2.4.0"];

pub fn is_known_host_version(version: &str) -> bool {
    // 只剝一個 v/V 前綴，跟 Kotlin/Swift 一致（vv2.3.0 不是已知版本）
    let trimmed = version.trim();
    let v = trimmed
        .strip_prefix('v')
        .or_else(|| trimmed.strip_prefix('V'))
        .unwrap_or(trimmed);
    v.is_empty() || KNOWN_HOST_VERSIONS.contains(&v)
}

/// 上游 web/api.js 的 CLIENT_ID_RE：^[A-Za-z0-9_-]{8,64}$
pub fn is_valid_client_id(id: &str) -> bool {
    (8..=64).contains(&id.len())
        && id.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'-' || b == b'_')
}
pub const VALID_FPS: [u32; 4] = [30, 60, 90, 120];
pub const VALID_HEVC_LEVELS: [u8; 10] = [90, 93, 120, 123, 150, 153, 156, 180, 183, 186];

/// 正規化使用者輸入網址：強制將 scheme 與 host 轉小寫、移除結尾斜線，同時產出三個平台皆放行的 Origin 標頭
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct NormalizedEndpoint {
    pub base_url: String,
    pub origin_header: String,
    pub host_header: String,
    pub is_tailscale_serve: bool,
    pub extracted_token: Option<String>,
}

impl NormalizedEndpoint {
    pub fn parse(raw_input: &str) -> Result<Self, String> {
        let trimmed = raw_input.trim();
        let (scheme_raw, rest) = trimmed
            .split_once("://")
            .ok_or_else(|| "URL must start with http:// or https://".to_string())?;
        let scheme = scheme_raw.to_ascii_lowercase();
        if scheme != "http" && scheme != "https" {
            return Err(format!("Unsupported scheme: {scheme}"));
        }

        let (authority_and_path, query_opt) = match rest.split_once('?') {
            Some((a, q)) => (a, Some(q)),
            None => (rest, None),
        };
        let authority_raw = authority_and_path.split('/').next().unwrap_or("");
        if authority_raw.is_empty() {
            return Err("Missing host in URL".to_string());
        }
        let host_header = authority_raw.to_ascii_lowercase();

        let mut extracted_token = None;
        if let Some(q) = query_opt {
            for pair in q.split('&') {
                if let Some((k, v)) = pair.split_once('=')
                    && k.eq_ignore_ascii_case("token")
                    && !v.is_empty()
                {
                    extracted_token = Some(v.to_string());
                }
            }
        }

        let is_tailscale_serve = scheme == "https";
        let origin_header = format!("{scheme}://{host_header}");
        let base_url = origin_header.clone();

        Ok(Self {
            base_url,
            origin_header,
            host_header,
            is_tailscale_serve,
            extracted_token,
        })
    }
}

#[derive(Debug, Clone, Serialize)]
pub struct AuthRequest<'a> {
    pub token: &'a str,
}

#[derive(Debug, Clone, Deserialize)]
pub struct DisplayInfo {
    pub id: String,
    #[serde(default)]
    pub name: String,
    pub width: u32,
    pub height: u32,
    #[serde(rename = "pixelWidth", default)]
    pub pixel_width: u32,
    #[serde(rename = "pixelHeight", default)]
    pub pixel_height: u32,
    #[serde(rename = "refreshRate", default)]
    pub refresh_rate: u32,
    #[serde(default)]
    pub primary: bool,
    #[serde(rename = "isVirtual", default)]
    pub is_virtual: bool,
}

#[derive(Debug, Clone, Deserialize, Default)]
pub struct HostUpdateInfo {
    #[serde(default)]
    pub current: String,
}

#[derive(Debug, Clone, Deserialize)]
pub struct StatusResponse {
    #[serde(default)]
    pub name: String,
    #[serde(default)]
    pub platform: String, // "macos" | "windows" | "linux"
    #[serde(default)]
    pub displays: Vec<DisplayInfo>,
    #[serde(default)]
    pub codecs: Vec<String>,
    #[serde(rename = "screenRecording", default = "default_true")]
    pub screen_recording: bool,
    #[serde(default = "default_true")]
    pub accessibility: bool,
    #[serde(default)]
    pub connections: u32,
    /// 主機自己的 Serve 網址（`https://<machine>.<tailnet>.ts.net:7443`）；
    /// 裝置發現用它學 tailnet suffix，沒有就空字串
    #[serde(default)]
    pub url: String,
    #[serde(default)]
    pub update: HostUpdateInfo,
    #[serde(flatten)]
    pub extra: HashMap<String, Value>,
}

fn default_true() -> bool {
    true
}

/// `/api/status` 的 `platform` 欄位。不認得的值一律當 `Unknown`，行為跟沒設定一樣。
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub enum HostPlatform {
    #[default]
    Unknown,
    MacOs,
    Windows,
    Linux,
}

impl HostPlatform {
    pub fn from_status(platform: &str) -> Self {
        let p = platform.trim();
        if p.eq_ignore_ascii_case("macos") {
            Self::MacOs
        } else if p.eq_ignore_ascii_case("windows") {
            Self::Windows
        } else if p.eq_ignore_ascii_case("linux") {
            Self::Linux
        } else {
            Self::Unknown
        }
    }

    /// 主機會不會處理 JSON `text` 訊息。Linux 主機忽略它，只能改送按鍵事件。
    pub fn handles_text_message(self) -> bool {
        !matches!(self, Self::Linux)
    }
}

impl StatusResponse {
    pub fn host_platform(&self) -> HostPlatform {
        HostPlatform::from_status(&self.platform)
    }

    pub fn supports_hevc(&self) -> bool {
        self.codecs
            .iter()
            .any(|c| c.eq_ignore_ascii_case("H265") || c.eq_ignore_ascii_case("HEVC"))
    }

    pub fn primary_or_first_display(&self) -> Option<&DisplayInfo> {
        self.displays
            .iter()
            .find(|d| d.primary)
            .or_else(|| self.displays.first())
    }
}

#[derive(Debug, Clone, Serialize)]
pub struct OfferRequest {
    pub sdp: String,
    #[serde(rename = "displayID")]
    pub display_id: String,
    pub fps: u32,
    pub audio: bool,
    #[serde(rename = "showCursor")]
    pub show_cursor: bool,
    #[serde(rename = "maxBitrateMbps")]
    pub max_bitrate_mbps: u32,
    #[serde(rename = "preferredCodec", skip_serializing_if = "Option::is_none")]
    pub preferred_codec: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub codec: Option<String>,
    #[serde(rename = "hevcLevel", skip_serializing_if = "Option::is_none")]
    pub hevc_level: Option<u8>,
    #[serde(rename = "maxWidth", skip_serializing_if = "Option::is_none")]
    pub max_width: Option<u32>,
    #[serde(rename = "maxHeight", skip_serializing_if = "Option::is_none")]
    pub max_height: Option<u32>,
    /// v2.3.0 起：穩定裝置 ID，同裝置多視窗共存、不同裝置接管（上游 #81）。
    /// 舊主機忽略未知欄位，向下相容。
    #[serde(rename = "clientId", skip_serializing_if = "Option::is_none")]
    pub client_id: Option<String>,
    /// v2.3.0 起 opt-in HDR10（需 Main10 HEVC 解碼）。mobile 解碼管線
    /// 目前是 8-bit，永遠不送（None 被 skip）；欄位保留是為了之後接
    /// Main10 解碼時不必改 offer 結構，屆時才加 setter。
    #[serde(skip_serializing_if = "Option::is_none")]
    pub hdr: Option<bool>,
}

impl OfferRequest {
    /// 一次給齊 `/api/offer` 的欄位並修到主機接受的範圍；參數和主機的 JSON 欄位一對一。
    #[allow(clippy::too_many_arguments)]
    pub fn new_validated(
        sdp: String,
        display_id: String,
        fps: u32,
        audio: bool,
        show_cursor: bool,
        max_bitrate_mbps: u32,
        force_h264: bool,
        hevc_level: Option<u8>,
        viewport_px: Option<(u32, u32)>,
        client_id: Option<String>,
    ) -> Self {
        let safe_fps = if VALID_FPS.contains(&fps) { fps } else { 60 };
        let safe_bitrate = max_bitrate_mbps.clamp(1, 50);

        let (codec, preferred_codec, valid_level) = if force_h264 {
            (Some("H264".to_string()), None, None)
        } else if let Some(lvl) = hevc_level.filter(|l| VALID_HEVC_LEVELS.contains(l)) {
            (None, Some("H265".to_string()), Some(lvl))
        } else {
            (None, Some("H264".to_string()), None)
        };

        let (max_width, max_height) = match viewport_px {
            Some((w, h)) => {
                let even_w = (w.clamp(320, 16384) / 2) * 2;
                let even_h = (h.clamp(320, 16384) / 2) * 2;
                (Some(even_w), Some(even_h))
            }
            None => (None, None),
        };

        Self {
            sdp,
            display_id,
            fps: safe_fps,
            audio,
            show_cursor,
            max_bitrate_mbps: safe_bitrate,
            preferred_codec,
            codec,
            hevc_level: valid_level,
            max_width,
            max_height,
            client_id: client_id.filter(|id| is_valid_client_id(id)),
            hdr: None,
        }
    }
}

#[derive(Debug, Clone, Deserialize)]
pub struct OfferResponse {
    #[serde(rename = "sessionID")]
    pub session_id: String,
    pub sdp: String,
}

#[derive(Debug, Clone, Serialize)]
pub struct StreamUpdateRequest {
    #[serde(skip_serializing_if = "Option::is_none")]
    pub fps: Option<u32>,
    #[serde(rename = "maxBitrateMbps", skip_serializing_if = "Option::is_none")]
    pub max_bitrate_mbps: Option<u32>,
    #[serde(rename = "showCursor", skip_serializing_if = "Option::is_none")]
    pub show_cursor: Option<bool>,
}

#[derive(Debug, Clone, Deserialize, Default)]
pub struct HostErrorBody {
    #[serde(default)]
    pub error: String,
    #[serde(default)]
    pub code: Option<String>,
    #[serde(rename = "authRequired", default)]
    pub auth_required: bool,
}

/// 集中式錯誤分類與重試決策表
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum SessionErrorKind {
    AuthRequired,
    OriginOrAclRejected,
    DisplayNotFound,
    ReverseControlConflict,
    RateOrSessionLimit,
    BadRequestOrSdp,
    TransientServerOrNet,
    VideoStalled,
    HevcDecodeUnsupported,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ErrorAction {
    PromptToken,
    FatalStop,
    RefreshStatusAndRetryOnce,
    ShowBusyManualRetry,
    BackoffReconnect { cooldown_ms: u64 },
    RequestKeyframeInPlace,
    FallbackToH264Reconnect,
}

impl SessionErrorKind {
    pub fn from_http(status: u16, body: Option<&HostErrorBody>) -> Self {
        match status {
            400 => Self::BadRequestOrSdp,
            401 => Self::AuthRequired,
            403 => Self::OriginOrAclRejected,
            404 => Self::DisplayNotFound,
            409 if body.and_then(|b| b.code.as_deref()) == Some("reverse-control") => {
                Self::ReverseControlConflict
            }
            409 | 429 => Self::RateOrSessionLimit,
            500 | 502 | 503 | 504 => Self::TransientServerOrNet,
            _ if (400..500).contains(&status) => Self::BadRequestOrSdp,
            _ => Self::TransientServerOrNet,
        }
    }

    pub fn decide_action(self, attempt: u32, is_direct_mode: bool) -> ErrorAction {
        match self {
            Self::AuthRequired => ErrorAction::PromptToken,
            Self::OriginOrAclRejected | Self::BadRequestOrSdp => ErrorAction::FatalStop,
            Self::DisplayNotFound => ErrorAction::RefreshStatusAndRetryOnce,
            Self::ReverseControlConflict | Self::RateOrSessionLimit => {
                ErrorAction::ShowBusyManualRetry
            }
            Self::TransientServerOrNet => ErrorAction::BackoffReconnect {
                cooldown_ms: crate::reconnect::backoff_delay_ms(attempt, is_direct_mode),
            },
            Self::VideoStalled => ErrorAction::RequestKeyframeInPlace,
            Self::HevcDecodeUnsupported => ErrorAction::FallbackToH264Reconnect,
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn host_platform_comes_from_the_status_field() {
        assert_eq!(HostPlatform::from_status("macos"), HostPlatform::MacOs);
        assert_eq!(HostPlatform::from_status("Windows"), HostPlatform::Windows);
        assert_eq!(HostPlatform::from_status(" linux "), HostPlatform::Linux);
        assert_eq!(HostPlatform::from_status("freebsd"), HostPlatform::Unknown);
        assert_eq!(HostPlatform::from_status(""), HostPlatform::Unknown);

        assert!(HostPlatform::Unknown.handles_text_message());
        assert!(HostPlatform::MacOs.handles_text_message());
        assert!(HostPlatform::Windows.handles_text_message());
        assert!(!HostPlatform::Linux.handles_text_message());
    }

    #[test]
    fn transient_errors_keep_the_existing_backoff() {
        let cooldown = |attempt, direct| match SessionErrorKind::TransientServerOrNet
            .decide_action(attempt, direct)
        {
            ErrorAction::BackoffReconnect { cooldown_ms } => cooldown_ms,
            other => panic!("unexpected action {other:?}"),
        };
        assert_eq!(cooldown(0, false), 500);
        assert_eq!(cooldown(3, false), 4_000);
        assert_eq!(cooldown(20, false), 30_000);
        assert_eq!(cooldown(0, true), 2_000);
    }
    #[test]
    fn known_host_versions_cover_checked_releases() {
        for v in ["2.1.0", "v2.2.0", " 2.3.0 ", "2.3.1", ""] {
            assert!(is_known_host_version(v), "{v}");
        }
        assert!(is_known_host_version("2.4.0"));
        assert!(!is_known_host_version("2.5.0"));
        assert!(!is_known_host_version("2.3"));
        assert!(is_known_host_version("V2.3.0"));
        assert!(!is_known_host_version("vv2.3.0"));
        assert!(!is_known_host_version("vV2.3.0"));
    }

    #[test]
    fn client_id_matches_upstream_rule() {
        assert!(is_valid_client_id("taildesk-desktop-smoke"));
        assert!(is_valid_client_id("0123456789abcdef0123456789abcdef"));
        assert!(!is_valid_client_id("short"));
        assert!(!is_valid_client_id("has space in it ok"));
        assert!(!is_valid_client_id(&"a".repeat(65)));
    }

    #[test]
    fn offer_carries_client_id_and_omits_hdr() {
        let offer = OfferRequest::new_validated(
            "sdp".into(), "1".into(), 60, false, false, 25, false, None, None,
            Some("0123456789abcdef0123456789abcdef".into()),
        );
        let json = serde_json::to_value(&offer).unwrap();
        assert_eq!(json["clientId"], "0123456789abcdef0123456789abcdef");
        assert!(json.get("hdr").is_none());
        let bad = OfferRequest::new_validated(
            "sdp".into(), "1".into(), 60, false, false, 25, false, None, None,
            Some("bad id!".into()),
        );
        assert!(serde_json::to_value(&bad).unwrap().get("clientId").is_none());
    }
}
