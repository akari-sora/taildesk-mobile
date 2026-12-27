use serde::Serialize;
use std::net::{IpAddr, Ipv4Addr, Ipv6Addr, SocketAddr, UdpSocket};

#[derive(Debug, Clone, Serialize)]
pub struct DiscoveredInterface {
    pub name: String,
    pub ip: IpAddr,
    pub is_tailscale: bool,
}

/// 判斷是否為 Tailscale CGNAT (100.64.0.0/10) 或 Tailscale IPv6 ULA (fd7a:115c:a1e0::/48)
pub fn is_tailscale_ip(ip: IpAddr) -> bool {
    match ip {
        IpAddr::V4(v4) => {
            let oct = v4.octets();
            oct[0] == 100 && (oct[1] & 0xC0) == 64
        }
        IpAddr::V6(v6) => {
            let seg = v6.segments();
            seg[0] == 0xfd7a && seg[1] == 0x115c && seg[2] == 0xa1e0
        }
    }
}

pub fn is_usable_host_candidate(ip: IpAddr) -> bool {
    match ip {
        IpAddr::V4(v4) => {
            !v4.is_unspecified()
                && !v4.is_loopback()
                && !v4.is_link_local()
                && !v4.is_broadcast()
                && !v4.is_multicast()
        }
        IpAddr::V6(v6) => {
            !v6.is_unspecified()
                && !v6.is_loopback()
                && !v6.is_multicast()
                && (v6.segments()[0] & 0xffc0) != 0xfe80 // 排除 fe80::/10 link-local
        }
    }
}

#[cfg(unix)]
pub fn enumerate_local_interfaces() -> Vec<DiscoveredInterface> {
    use std::ffi::CStr;
    let mut out = Vec::new();
    unsafe {
        let mut ifap: *mut libc::ifaddrs = std::ptr::null_mut();
        if libc::getifaddrs(&mut ifap) != 0 || ifap.is_null() {
            return out;
        }
        let mut cur = ifap;
        while !cur.is_null() {
            let ifa = &*cur;
            if !ifa.ifa_addr.is_null() && (ifa.ifa_flags as i32 & libc::IFF_UP) != 0 {
                let family = (*ifa.ifa_addr).sa_family as i32;
                let name = if !ifa.ifa_name.is_null() {
                    CStr::from_ptr(ifa.ifa_name).to_string_lossy().into_owned()
                } else {
                    String::new()
                };

                let ip_opt = if family == libc::AF_INET {
                    let sin = &*(ifa.ifa_addr as *const libc::sockaddr_in);
                    let ip = Ipv4Addr::from(u32::from_be(sin.sin_addr.s_addr));
                    Some(IpAddr::V4(ip))
                } else if family == libc::AF_INET6 {
                    let sin6 = &*(ifa.ifa_addr as *const libc::sockaddr_in6);
                    let ip = Ipv6Addr::from(sin6.sin6_addr.s6_addr);
                    Some(IpAddr::V6(ip))
                } else {
                    None
                };

                if let Some(ip) = ip_opt
                    && is_usable_host_candidate(ip)
                {
                    out.push(DiscoveredInterface {
                        name,
                        ip,
                        is_tailscale: is_tailscale_ip(ip),
                    });
                }
            }
            cur = ifa.ifa_next;
        }
        libc::freeifaddrs(ifap);
    }
    out
}

#[cfg(not(unix))]
pub fn enumerate_local_interfaces() -> Vec<DiscoveredInterface> {
    Vec::new()
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum UdpBindPolicy {
    /// 綁定 0.0.0.0:0，交由 OS 路由表選源 IP，但將列舉出的真實網卡 IP 填入 str0m Local Candidates
    WildcardOsRoute,
    /// 顯式綁定在選定的 Tailscale / LAN 介面 IP 上
    ExplicitInterfaceIp,
}

/// 接收緩衝區要多大。一張大的關鍵幀有幾百 KB，區域網路上幾毫秒就全部送到；這時執行緒可能還在把上一張交給
/// 解碼器（最多等 5 ms），來不及讀的封包放不下就會被系統丟掉，畫面會停住等主機重送。
/// 系統原本給的（Android、Linux 是 208 KB，記帳用的空間也算在裡面）只放得下大約 90 個封包。
/// 1 MiB 和 WebRTC 現在的預設一樣（它也是為了突然湧進來的封包，從 256 KB 加上去的）。讀的時候會一次讀完、
/// 只顯示最新的一張，所以變大不會多出延遲。
#[cfg(unix)]
const RECEIVE_BUFFER: libc::c_int = 1 << 20;

/// 把接收緩衝區加大，已經夠大就不動。系統有上限，給多少算多少；不准也只是和以前一樣
#[cfg(unix)]
pub fn enlarge_receive_buffer(socket: &impl std::os::fd::AsRawFd) {
    let fd = socket.as_raw_fd();
    if receive_buffer(fd).is_some_and(|now| now >= RECEIVE_BUFFER) {
        return;
    }
    let size = RECEIVE_BUFFER;
    // SAFETY：fd 在這個函式期間有效，指標和長度是同一個 c_int
    unsafe {
        libc::setsockopt(
            fd,
            libc::SOL_SOCKET,
            libc::SO_RCVBUF,
            (&raw const size).cast(),
            size_of::<libc::c_int>() as libc::socklen_t,
        );
    }
}

#[cfg(not(unix))]
pub fn enlarge_receive_buffer<T>(_: &T) {}

#[cfg(unix)]
fn receive_buffer(fd: std::os::fd::RawFd) -> Option<libc::c_int> {
    let mut size: libc::c_int = 0;
    let mut len = size_of::<libc::c_int>() as libc::socklen_t;
    // SAFETY：同上，系統最多寫 `len` 個位元組
    let status =
        unsafe { libc::getsockopt(fd, libc::SOL_SOCKET, libc::SO_RCVBUF, (&raw mut size).cast(), &mut len) };
    (status == 0).then_some(size)
}

/// 綁定非阻塞 UDP Socket 並回傳要餵給 str0m 的真實 Local Candidate SocketAddrs
pub fn bind_session_udp(
    require_tailscale: bool,
    policy: UdpBindPolicy,
    platform_hint_ips: &[IpAddr],
) -> Result<(mio::net::UdpSocket, Vec<SocketAddr>), String> {
    let mut candidates_ip: Vec<IpAddr> = enumerate_local_interfaces()
        .into_iter()
        .filter(|i| !require_tailscale || i.is_tailscale)
        .map(|i| i.ip)
        .collect();

    for &hint in platform_hint_ips {
        if is_usable_host_candidate(hint)
            && (!require_tailscale || is_tailscale_ip(hint))
            && !candidates_ip.contains(&hint)
        {
            candidates_ip.push(hint);
        }
    }

    // 若 getifaddrs 被沙盒過濾，利用 connect() 讓 OS 核心決策出站源 IP
    if candidates_ip.is_empty() {
        let probe_target = if require_tailscale {
            "100.100.100.100:53" // Tailscale MagicDNS
        } else {
            "1.1.1.1:53"
        };
        if let Ok(tmp) = UdpSocket::bind("0.0.0.0:0")
            && tmp.connect(probe_target).is_ok()
            && let Ok(local) = tmp.local_addr()
            && is_usable_host_candidate(local.ip())
        {
            candidates_ip.push(local.ip());
        }
    }

    // 優先使用 IPv4 候選以確保單一 IPv4 UDP Socket 可收發
    let v4_ips: Vec<Ipv4Addr> = candidates_ip
        .iter()
        .filter_map(|ip| match ip {
            IpAddr::V4(v4) => Some(*v4),
            IpAddr::V6(_) => None,
        })
        .collect();

    if v4_ips.is_empty() {
        return Err("No usable IPv4 local interface candidate found (check Tailscale VPN status)".to_string());
    }

    let bind_addr = match policy {
        UdpBindPolicy::WildcardOsRoute => SocketAddr::from((Ipv4Addr::UNSPECIFIED, 0)),
        UdpBindPolicy::ExplicitInterfaceIp => SocketAddr::from((v4_ips[0], 0)),
    };

    let std_sock = UdpSocket::bind(bind_addr).map_err(|e| format!("UDP bind failed: {e}"))?;
    std_sock
        .set_nonblocking(true)
        .map_err(|e| format!("set_nonblocking failed: {e}"))?;
    let port = std_sock
        .local_addr()
        .map_err(|e| format!("local_addr failed: {e}"))?
        .port();

    let candidate_addrs: Vec<SocketAddr> = match policy {
        UdpBindPolicy::WildcardOsRoute => v4_ips
            .into_iter()
            .map(|ip| SocketAddr::from((ip, port)))
            .collect(),
        UdpBindPolicy::ExplicitInterfaceIp => vec![SocketAddr::from((v4_ips[0], port))],
    };

    let mio_sock = mio::net::UdpSocket::from_std(std_sock);
    Ok((mio_sock, candidate_addrs))
}
