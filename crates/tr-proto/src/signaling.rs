use serde::{Deserialize, Serialize};
use serde_json::Value;
use std::collections::HashMap;

pub const VERIFIED_HOST_VERSION: &str = "2.1.0";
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
                if let Some((k, v)) = pair.split_once('=') {
                    if k.eq_ignore_ascii_case("token") && !v.is_empty() {
                        extracted_token = Some(v.to_string());
                    }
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
    #[serde(default)]
    pub update: HostUpdateInfo,
    #[serde(flatten)]
    pub extra: HashMap<String, Value>,
}

fn default_true() -> bool {
    true
}

impl StatusResponse {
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
}

impl OfferRequest {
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
            _ if status >= 400 && status < 500 => Self::BadRequestOrSdp,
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
            Self::TransientServerOrNet => {
                let base = 500u64.saturating_mul(1u64 << attempt.min(6)).min(30_000);
                let cooldown_ms = if is_direct_mode { base.max(2_000) } else { base };
                ErrorAction::BackoffReconnect { cooldown_ms }
            }
            Self::VideoStalled => ErrorAction::RequestKeyframeInPlace,
            Self::HevcDecodeUnsupported => ErrorAction::FallbackToH264Reconnect,
        }
    }
}
