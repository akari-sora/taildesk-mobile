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

/// `/api/peers` 的一列：主機看得到的整個 tailnet 的 TailRemote 電腦（不含它自己）。
/// 主機 2.4.0 起才給經 Tailscale 來的觀看端，其他情況是 403 或 404。
#[derive(Debug, Clone, Deserialize, PartialEq, Eq, Default)]
pub struct PeerRow {
    #[serde(default)]
    pub name: String,
    #[serde(default)]
    pub dns: String,
    #[serde(default)]
    pub url: String,
    #[serde(default)]
    pub available: bool,
}

impl PeerRow {
    /// 這一列的位址；不是 https 或主機名不合法就回 None，那一列不用
    pub fn origin(&self) -> Option<String> {
        let origin = if self.url.trim().is_empty() {
            normalize_origin(&format!("https://{}:7443", self.dns.trim()))?
        } else {
            normalize_origin(&self.url)?
        };
        let host = origin.strip_prefix("https://")?.split(':').next()?;
        is_valid_dns_host(host).then_some(origin)
    }
}

/// 這台主機會不會回答 `/api/peers`：經 https 連的、版本 2.4.0 以上
pub fn offers_peers(address: &str, host_version: &str) -> bool {
    if !normalize_origin(address).is_some_and(|origin| origin.starts_with("https://")) {
        return false;
    }
    let mut version = [0u32; 3];
    let parts = host_version.trim().trim_start_matches('v').split('.');
    for (i, part) in parts.enumerate().take(3) {
        let digits: String = part.chars().take_while(char::is_ascii_digit).collect();
        match digits.parse() {
            Ok(number) => version[i] = number,
            Err(_) => return false,
        }
    }
    version >= [2, 4, 0]
}

/// MAC 正規化成 `AA:BB:CC:DD:EE:FF`；接受 `:` 或 `-` 分隔（上游兩種都收）。
/// 全 0、全 FF、multicast（第一 byte 最低 bit = 1，WoL 對它無效）、
/// 長度或字元不對回 None。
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
    if bytes.iter().all(|b| *b == 0) || bytes.iter().all(|b| *b == 0xFF) || bytes[0] & 1 == 1 {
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

fn parse_ipv4(ip: &str) -> Option<[u8; 4]> {
    let parts: Vec<&str> = ip.trim().split('.').collect();
    if parts.len() != 4 {
        return None;
    }
    let mut octets = [0u8; 4];
    for (i, part) in parts.iter().enumerate() {
        if part.is_empty() || part.len() > 3 || !part.chars().all(|c| c.is_ascii_digit()) {
            return None;
        }
        match part.parse::<u8>() {
            Ok(v) if *part == v.to_string() => octets[i] = v,
            _ => return None,
        }
    }
    Some(octets)
}

fn ipv4_to_u32(octets: [u8; 4]) -> u32 {
    u32::from_be_bytes(octets)
}

/// subnet（CIDR）正規化成 network 位址形式，例如 `192.168.1.8/24`
/// -> `192.168.1.0/24`，讓同 LAN 比對不被主機位址寫法影響。壞格式回 None。
pub fn normalize_subnet(raw: &str) -> Option<String> {
    let (ip, prefix) = raw.trim().split_once('/')?;
    let prefix: u32 = prefix.trim().parse().ok()?;
    if prefix > 32 {
        return None;
    }
    let addr = ipv4_to_u32(parse_ipv4(ip)?);
    let mask = if prefix == 0 { 0 } else { u32::MAX << (32 - prefix) };
    let network = (addr & mask).to_be_bytes();
    Some(format!(
        "{}.{}.{}.{}/{}",
        network[0], network[1], network[2], network[3], prefix
    ))
}

/// broadcast 是不是合法 IPv4 broadcast：擋 0.x、127.x、multicast
/// （224–239）和保留段（240+，255.255.255.255 除外）。
/// 有給 subnet 時，必須剛好是該 subnet 的 broadcast 位址，
/// 一般 host IP 混進來會被擋；subnet 本身壞掉也回 false。
pub fn is_valid_broadcast(ip: &str, subnet: &str) -> bool {
    let Some(octets) = parse_ipv4(ip) else { return false };
    if octets[0] == 0 || octets[0] == 127 || (224..=239).contains(&octets[0]) {
        return false;
    }
    if octets[0] >= 240 && octets != [255, 255, 255, 255] {
        return false;
    }
    if subnet.trim().is_empty() {
        return true;
    }
    let Some(normalized) = normalize_subnet(subnet) else { return false };
    let (network, prefix) = normalized.split_once('/').unwrap();
    let prefix: u32 = prefix.parse().unwrap();
    let mask = if prefix == 0 { 0 } else { u32::MAX << (32 - prefix) };
    let expected = ipv4_to_u32(parse_ipv4(network).unwrap()) | !mask;
    ipv4_to_u32(octets) == expected
}

/// 喚醒目標：正規化 MAC、broadcast 和（正規化後的）subnet。
/// subnet 是挑同 LAN relay 的依據，要跟著裝置一起存。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct WakeTarget {
    pub mac: String,
    pub broadcast: String,
    pub subnet: String,
}

/// 從 LAN 介面清單挑喚醒目標。虛擬介面（Docker/VM/VPN）的 MAC 和
/// broadcast 也「合法」，排在前面就學錯，所以不取第一個、改評分：
/// subnet 完整且 broadcast 對得上、ip 在 subnet 內、MAC 是
/// globally-administered（實體網卡；虛擬介面多半 locally-administered）
/// 分數高。同分取先出現的。
pub fn wake_target(lan: &[LanInterface]) -> Option<WakeTarget> {
    let mut best: Option<(i32, WakeTarget)> = None;
    for iface in lan {
        let Some(mac) = normalize_mac(&iface.mac) else { continue };
        if !is_valid_broadcast(&iface.broadcast, &iface.subnet) {
            continue;
        }
        let subnet = normalize_subnet(&iface.subnet).unwrap_or_default();
        let mut score = 0;
        if !subnet.is_empty() {
            score += 4;
            if let (Some(ip), Some((network, prefix))) =
                (parse_ipv4(&iface.ip), subnet.split_once('/'))
            {
                let prefix: u32 = prefix.parse().unwrap_or(32);
                let mask = if prefix == 0 { 0 } else { u32::MAX << (32 - prefix) };
                if ipv4_to_u32(ip) & mask == ipv4_to_u32(parse_ipv4(network).unwrap()) {
                    score += 2;
                }
            }
        }
        let first = u8::from_str_radix(&mac[..2], 16).unwrap_or(0);
        if first & 2 == 0 {
            score += 1;
        }
        let target = WakeTarget {
            mac,
            broadcast: iface.broadcast.trim().to_string(),
            subnet,
        };
        if best.as_ref().map(|(s, _)| score > *s).unwrap_or(true) {
            best = Some((score, target));
        }
    }
    best.map(|(_, target)| target)
}

/// 喚醒中繼候選：一台已存裝置和它最近一次探測結果。
#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct RelayCandidate {
    pub address: String,
    pub name: String,
    /// 探測時主機自己報的名字；同機不同位址 entry 靠它排除。
    pub device_name: String,
    pub mac: String,
    pub broadcast: String,
    pub subnet: String,
    pub online: bool,
    /// Direct 路徑（要 token）的主機不能當中繼：上游 /api/wake 對 Direct 回 403。
    pub needs_pairing: bool,
}

/// 要喚醒的目標裝置身分。
#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct RelayTarget {
    pub address: String,
    pub name: String,
    pub mac: String,
    pub broadcast: String,
    pub subnet: String,
}

/// 挑能幫忙送 magic packet 的在線 host，依「跟目標同 LAN 的把握」
/// 排序回傳清單，呼叫端依序嘗試、失敗換下一台：
/// 同 subnet 最前、同 broadcast 次之、其他最後（封包可能到不了，
/// 文案不能宣稱已喚醒）。排除目標自己：同位址、同 MAC、
/// 或探測報的名字就是目標名（同機另一個 entry）。
/// 要在線、不能是 Direct 路徑、位址要是 https（Tailnet Serve）。
pub fn pick_relay_hosts<'a>(
    candidates: &'a [RelayCandidate],
    target: &RelayTarget,
) -> Vec<&'a RelayCandidate> {
    let target_mac = normalize_mac(&target.mac);
    let target_subnet = normalize_subnet(&target.subnet).unwrap_or_default();
    let mut relays: Vec<&RelayCandidate> = candidates
        .iter()
        .filter(|c| {
            c.online
                && !c.needs_pairing
                && c.address != target.address
                && c.address
                    .get(..8)
                    .map(|scheme| scheme.eq_ignore_ascii_case("https://"))
                    .unwrap_or(false)
                && !(target_mac.is_some() && normalize_mac(&c.mac) == target_mac)
                && (target.name.trim().is_empty()
                    || !c.device_name.trim().eq_ignore_ascii_case(target.name.trim()))
        })
        .collect();
    let lan_score = |c: &RelayCandidate| {
        if !target_subnet.is_empty()
            && normalize_subnet(&c.subnet).as_deref() == Some(target_subnet.as_str())
        {
            2
        } else if !target.broadcast.trim().is_empty()
            && c.broadcast.trim() == target.broadcast.trim()
        {
            1
        } else {
            0
        }
    };
    relays.sort_by_key(|c| -lan_score(c));
    relays
}

/// wakeablePeers 名稱配對的已存裝置身分。
#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct WakeMatchCandidate {
    pub name: String,
    pub address: String,
    pub mac: String,
}

/// 把 wakeablePeer 的 MAC 配給哪台已存裝置。名稱配對很容易寫錯台，
/// 所以條件收緊：peer 名稱在清單裡唯一、已存裝置同名也唯一、
/// 目標還沒有 MAC（不覆寫已學到的）、不是目前連著的那台
/// （exclude_address）、peer 的 MAC/broadcast 合法。回目標位址。
pub fn wakeable_peer_match(
    saved: &[WakeMatchCandidate],
    peers: &[WakeablePeer],
    peer: &WakeablePeer,
    exclude_address: &str,
) -> Option<String> {
    let name = peer.name.trim();
    if name.is_empty()
        || peers
            .iter()
            .filter(|p| p.name.trim().eq_ignore_ascii_case(name))
            .count()
            != 1
    {
        return None;
    }
    normalize_mac(&peer.mac)?;
    if !peer.broadcast.trim().is_empty()
        && !is_valid_broadcast(&peer.broadcast, &peer.subnet)
    {
        return None;
    }
    let matches: Vec<&WakeMatchCandidate> = saved
        .iter()
        .filter(|s| s.name.trim().eq_ignore_ascii_case(name))
        .collect();
    if matches.len() != 1 {
        return None;
    }
    let target = matches[0];
    if target.address == exclude_address || normalize_mac(&target.mac).is_some() {
        return None;
    }
    Some(target.address.clone())
}

/// `/api/wake` 回應。HTTP 200 不代表送出去了，要看 `ok`。
#[derive(Debug, Clone, Deserialize, PartialEq, Eq, Default)]
pub struct WakeResponse {
    #[serde(default)]
    pub ok: bool,
    #[serde(default)]
    pub via: String,
}

impl WakeResponse {
    /// ok 才回 via 名稱；ok:false 或欄位缺失回 None，呼叫端當失敗處理。
    pub fn sent_via(&self) -> Option<&str> {
        if self.ok {
            Some(self.via.trim())
        } else {
            None
        }
    }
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

/// 從位址取 token：先看 query 的 `token`（不分大小寫、`xtoken=` 不算），
/// 沒有再看 TailRemote 2.6+ Direct 分享／QR 路徑 `/t/<code>` 或 `/T/<code>`
/// （排除無短碼配對保留字 `pair` 與多段路徑）。值做 percent-decode（`+` 當空白）。
pub fn extract_token(address: &str) -> Option<String> {
    let trimmed = address.trim();
    let without_frag = trimmed.split('#').next().unwrap_or("");
    if let Some((_, query)) = without_frag.split_once('?') {
        for pair in query.split('&') {
            let (name, value) = pair.split_once('=').unwrap_or((pair, ""));
            if name.eq_ignore_ascii_case("token") {
                let decoded = percent_decode(value);
                return if decoded.is_empty() { None } else { Some(decoded) };
            }
        }
    }
    let before_query = without_frag.split('?').next().unwrap_or("");
    let rest = match before_query.split_once("://") {
        Some((_, after_scheme)) => after_scheme,
        None => before_query,
    };
    let (authority, path) = rest.split_once('/')?;
    if authority.is_empty() {
        return None;
    }
    let raw = path.strip_prefix("t/").or_else(|| path.strip_prefix("T/"))?;
    if raw.is_empty() || raw.contains('/') {
        return None;
    }
    let decoded = percent_decode(raw);
    if decoded.is_empty() || decoded.eq_ignore_ascii_case("pair") {
        None
    } else {
        Some(decoded)
    }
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
            r#"{"service":"tailremote","name":"desk1","deviceType":"laptop","viewing":true}"#,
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
        // multicast MAC：WoL 無效
        assert_eq!(normalize_mac("01:00:5e:00:00:01"), None);
        assert_eq!(normalize_mac("zz:bb:cc:dd:ee:01"), None);
    }

    #[test]
    fn wake_target_prefers_physical_interface_with_subnet() {
        let info: DeviceInfo = serde_json::from_str(
            r#"{"service":"tailremote","name":"desk1","lan":[
              {"mac":"bad","ip":"192.168.1.8","broadcast":"192.168.1.255","subnet":"192.168.1.0/24"},
              {"mac":"aa:bb:cc:dd:ee:01","ip":"192.168.1.8","broadcast":"127.0.0.1","subnet":""},
              {"mac":"02:42:ac:11:00:02","ip":"172.17.0.1","broadcast":"172.17.255.255","subnet":"172.17.0.0/16"},
              {"mac":"3c:22:fb:aa:bb:02","ip":"10.0.0.8","broadcast":"10.0.0.255","subnet":"10.0.0.0/24"}
            ]}"#,
        )
        .unwrap();
        // Docker 介面（locally-administered）排在實體網卡前面也不能選它
        assert_eq!(
            wake_target(&info.lan),
            Some(WakeTarget {
                mac: "3C:22:FB:AA:BB:02".to_string(),
                broadcast: "10.0.0.255".to_string(),
                subnet: "10.0.0.0/24".to_string(),
            })
        );
        assert!(!is_valid_broadcast("0.0.0.0", ""));
        assert!(!is_valid_broadcast("0.1.2.255", ""));
        assert!(!is_valid_broadcast("224.0.0.1", ""));
        assert!(!is_valid_broadcast("999.1.1.255", ""));
        assert!(is_valid_broadcast("255.255.255.255", ""));
        // 有 subnet 時必須是該 subnet 的 broadcast，host IP 不算
        assert!(is_valid_broadcast("192.168.1.255", "192.168.1.8/24"));
        assert!(!is_valid_broadcast("192.168.1.8", "192.168.1.0/24"));
        assert!(!is_valid_broadcast("192.168.2.255", "192.168.1.0/24"));
        assert_eq!(normalize_subnet("192.168.1.8/24").as_deref(), Some("192.168.1.0/24"));
    }

    #[test]
    fn pick_relay_hosts_orders_same_lan_first_and_excludes_self() {
        let target = RelayTarget {
            address: "https://desk1.tail1.ts.net:7443".into(),
            name: "desk1".into(),
            mac: "3C:22:FB:AA:BB:02".into(),
            broadcast: "192.168.1.255".into(),
            subnet: "192.168.1.0/24".into(),
        };
        let candidates = vec![
            RelayCandidate { address: "https://work.tail1.ts.net:7443".into(), name: "work".into(), subnet: "10.9.0.0/24".into(), broadcast: "10.9.0.255".into(), online: true, ..Default::default() },
            RelayCandidate { address: "http://192.168.1.9:7443".into(), online: true, needs_pairing: true, ..Default::default() },
            RelayCandidate { address: "HTTPS://home.tail1.ts.net:7443".into(), name: "home".into(), subnet: "192.168.1.9/24".into(), broadcast: "192.168.1.255".into(), online: true, ..Default::default() },
            // 同機另一個 entry：MAC 相同，不能當自己的 relay
            RelayCandidate { address: "https://desk1-lan.tail1.ts.net:7443".into(), name: "desk1 lan".into(), device_name: "desk1".into(), mac: "3c-22-fb-aa-bb-02".into(), online: true, ..Default::default() },
            RelayCandidate { address: "https://down.tail1.ts.net:7443".into(), online: false, ..Default::default() },
        ];
        let relays: Vec<&str> = pick_relay_hosts(&candidates, &target)
            .iter()
            .map(|c| c.name.as_str())
            .collect();
        assert_eq!(relays, vec!["home", "work"]);
    }

    #[test]
    fn wakeable_peer_match_requires_unique_name_and_no_existing_mac() {
        let peer = WakeablePeer {
            name: "MacBook Pro".into(),
            mac: "3c:22:fb:aa:bb:02".into(),
            broadcast: "192.168.1.255".into(),
            subnet: "192.168.1.0/24".into(),
            ..Default::default()
        };
        let saved = vec![
            WakeMatchCandidate { name: "MacBook Pro".into(), address: "https://a.ts.net:7443".into(), mac: "".into() },
            WakeMatchCandidate { name: "macbook pro".into(), address: "https://b.ts.net:7443".into(), mac: "".into() },
        ];
        // 已存同名兩台：不配，免得寫錯台
        assert_eq!(wakeable_peer_match(&saved, std::slice::from_ref(&peer), &peer, ""), None);
        let saved = vec![saved[0].clone()];
        assert_eq!(
            wakeable_peer_match(&saved, std::slice::from_ref(&peer), &peer, "").as_deref(),
            Some("https://a.ts.net:7443")
        );
        // 已有 MAC 不覆寫；目前連著的那台不配
        let mut with_mac = saved.clone();
        with_mac[0].mac = "AA:BB:CC:DD:EE:01".into();
        assert_eq!(wakeable_peer_match(&with_mac, std::slice::from_ref(&peer), &peer, ""), None);
        assert_eq!(
            wakeable_peer_match(&saved, std::slice::from_ref(&peer), &peer, "https://a.ts.net:7443"),
            None
        );
        // peer 清單同名兩筆也不配
        assert_eq!(
            wakeable_peer_match(&saved, &[peer.clone(), peer.clone()], &peer, ""),
            None
        );
    }

    #[test]
    fn wake_response_requires_ok_true() {
        let ok: WakeResponse =
            serde_json::from_str(r#"{"ok":true,"mac":"AA:BB:CC:DD:EE:01","via":"desk2"}"#).unwrap();
        assert_eq!(ok.sent_via(), Some("desk2"));
        let rejected: WakeResponse =
            serde_json::from_str(r#"{"ok":false,"via":"desk2"}"#).unwrap();
        assert_eq!(rejected.sent_via(), None);
        let missing: WakeResponse = serde_json::from_str(r#"{"via":"desk2"}"#).unwrap();
        assert_eq!(missing.sent_via(), None);
    }

    #[test]
    fn suffix_is_learned_only_from_ts_net_status_url() {
        assert_eq!(
            tailnet_suffix_from_status_url("https://desk1.tail1234.ts.net:7443").as_deref(),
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
            candidate_origin("Desk2", "tail1234.ts.net").as_deref(),
            Some("https://desk2.tail1234.ts.net:7443")
        );
        assert_eq!(candidate_origin("a.b", "tail1234.ts.net"), None);
        assert_eq!(candidate_origin("-bad", "tail1234.ts.net"), None);
        assert_eq!(candidate_origin("desk2", "example.com"), None);
        // 空 label 和連字號開頭的 suffix label 都不接受
        assert_eq!(candidate_origin("desk2", "tail..ts.net"), None);
        assert_eq!(candidate_origin("desk2", "-tail.ts.net"), None);
        assert_eq!(candidate_origin("desk2", "tail-.ts.net"), None);
    }

    #[test]
    fn normalize_origin_dedupes_same_host() {
        let expected = Some("https://desk1.tail1234.ts.net:7443".to_string());
        assert_eq!(normalize_origin("https://DESK1.tail1234.ts.net:7443/"), expected);
        assert_eq!(
            normalize_origin("https://desk1.tail1234.ts.net:7443/?token=secret"),
            expected
        );
        assert_eq!(normalize_origin("desk1.tail1234.ts.net:7443"), expected);
        assert_eq!(
            normalize_origin("HTTPS://desk1.tail1234.ts.net.:7443/path#frag"),
            expected
        );
        assert_eq!(
            normalize_origin("https://desk1.tail1234.ts.net:443").as_deref(),
            Some("https://desk1.tail1234.ts.net")
        );
        assert_eq!(
            normalize_origin("192.168.1.10:7444/").as_deref(),
            Some("http://192.168.1.10:7444")
        );
        assert_eq!(normalize_origin(""), None);
        assert_eq!(normalize_origin("ftp://desk1"), None);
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
        assert_eq!(extract_token("https://desk1.tail1234.ts.net:7443"), None);
        assert_eq!(extract_token("http://192.168.1.10:7444/?token="), None);
        assert_eq!(
            extract_token("http://192.168.1.10:7444/t/A3K9M7").as_deref(),
            Some("A3K9M7")
        );
        assert_eq!(
            extract_token("http://192.168.1.10:7444/T/A3K9M7?id=test#frag").as_deref(),
            Some("A3K9M7")
        );
        assert_eq!(
            extract_token("192.168.1.10:7444/t/ao-klm7").as_deref(),
            Some("ao-klm7")
        );
        assert_eq!(extract_token("http://192.168.1.10:7444/t/pair"), None);
        assert_eq!(extract_token("http://192.168.1.10:7444/T/pair"), None);
        assert_eq!(extract_token("http://192.168.1.10:7444/t/"), None);
        assert_eq!(extract_token("http://192.168.1.10:7444/t/A3K9M7/"), None);
        assert_eq!(extract_token("http://192.168.1.10:7444/T/A3K9M7/extra"), None);
        assert_eq!(extract_token("/t/A3K9M7"), None);
    }

    #[test]
    fn api_devices_filter_desktop_and_dedupe() {
        let resp: TailscaleDevicesResponse = serde_json::from_str(
            r#"{"devices":[
              {"name":"desk2.tail1234.ts.net","hostname":"desk2","os":"macOS","connectedToControl":true},
              {"name":"phone.tail1234.ts.net","hostname":"phone","os":"iOS"},
              {"name":"desk1.tail1234.ts.net","hostname":"desk1","os":"macos"},
              {"name":"desk1.tail1234.ts.net","hostname":"desk1","os":"macos"},
              {"name":"","hostname":"noname","os":"linux"}
            ]}"#,
        )
        .unwrap();
        let names: Vec<String> = resp
            .desktop_candidates()
            .iter()
            .map(|d| d.display_name())
            .collect();
        assert_eq!(names, vec!["desk1", "desk2"]);
        assert_eq!(
            resp.desktop_candidates()[0].probe_origin().as_deref(),
            Some("https://desk1.tail1234.ts.net:7443")
        );
    }

    /// 和 Android 的 PeerListTest 同一套規則
    #[test]
    fn peers_of_a_240_host() {
        let raw = r#"[
            {"id":"1","name":"Work Mac","dns":"work.tail1234.ts.net","url":"https://Work.tail1234.ts.net:7443/","available":true,"canWake":true},
            {"id":"2","name":"Desk PC","dns":"desk.tail1234.ts.net","url":"","available":false},
            {"id":"3","name":"Plain http","url":"http://192.168.1.9:7444","available":true},
            {"id":"4","name":"No address"}]"#;
        let rows: Vec<PeerRow> = serde_json::from_str(raw).unwrap();
        let origins: Vec<_> = rows.iter().map(PeerRow::origin).collect();
        assert_eq!(origins[0].as_deref(), Some("https://work.tail1234.ts.net:7443"));
        assert_eq!(origins[1].as_deref(), Some("https://desk.tail1234.ts.net:7443"));
        assert_eq!(origins[2..], [None, None]);
        assert!(rows[0].available && !rows[1].available);
    }

    #[test]
    fn only_https_hosts_from_240_offer_peers() {
        let https = "https://work.tail1234.ts.net:7443";
        for version in ["2.4.0", "v2.4.0", "2.4.1", "2.10.0", "3.0", "2.4.0-beta1"] {
            assert!(offers_peers(https, version), "{version}");
        }
        for version in ["2.3.2", "", "unknown", "1.9.9"] {
            assert!(!offers_peers(https, version), "{version}");
        }
        assert!(!offers_peers("http://100.64.0.7:7444", "2.4.0"));
    }
}
