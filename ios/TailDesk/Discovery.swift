import Foundation
import Security

/// 裝置發現的純邏輯，鏡射 Rust `crates/tr-proto/src/discovery.rs` 的規則。
/// 手機讀不到 Tailscale peer 清單，所以發現分兩條：已存裝置自動探測
/// `GET /api/device`，和 Tailscale API 唯讀匯入清單後再探測。
enum Discovery {

    struct ProbeResult: Equatable {
        var online: Bool
        var latencyMs: Int?
        var viewing: Bool = false
        var deviceName: String = ""
        var deviceType: String = ""
        /// 401/403：主機在，但這條路徑要 token（Direct/LAN），需要配對
        var needsPairing: Bool = false
        /// Tailnet 路徑才有：主機的 LAN 介面，WoL 靠它記 MAC
        var lan: [LanInterface] = []
    }

    /// `/api/device`／`/api/status` 的 `lan[]` 一列
    struct LanInterface: Equatable {
        var mac: String = ""
        var ip: String = ""
        var broadcast: String = ""
        var subnet: String = ""
    }

    /// `/api/status` 的 `wakeablePeers[]` 一列：同 LAN 的離線裝置
    struct WakeablePeer: Equatable {
        var name: String = ""
        var mac: String = ""
        var broadcast: String = ""
        var subnet: String = ""
    }

    /// 喚醒目標：正規化 MAC、broadcast、subnet（挑同 LAN relay 的依據）
    struct WakeTarget: Equatable {
        var mac: String
        var broadcast: String
        var subnet: String = ""
    }

    /// MAC 正規化成 AA:BB:…；接受 : 或 - 分隔，全 0／全 FF／multicast
    /// （第一 byte 最低 bit = 1，WoL 無效）回 nil
    static func normalizeMac(_ raw: String) -> String? {
        let text = raw.trimmingCharacters(in: .whitespaces)
        let sep: Character = text.contains(":") ? ":" : "-"
        let parts = text.split(separator: sep, omittingEmptySubsequences: false)
        guard parts.count == 6 else { return nil }
        var bytes: [UInt8] = []
        for part in parts {
            guard part.count == 2, let value = UInt8(part, radix: 16) else { return nil }
            bytes.append(value)
        }
        if bytes.allSatisfy({ $0 == 0 }) || bytes.allSatisfy({ $0 == 0xFF })
            || bytes[0] & 1 == 1 { return nil }
        return bytes.map { String(format: "%02X", $0) }.joined(separator: ":")
    }

    private static func parseIpv4(_ ip: String) -> [Int]? {
        let parts = ip.trimmingCharacters(in: .whitespaces)
            .split(separator: ".", omittingEmptySubsequences: false)
        guard parts.count == 4 else { return nil }
        var octets: [Int] = []
        for part in parts {
            guard let value = Int(part), (0...255).contains(value),
                  String(value) == String(part) else { return nil }
            octets.append(value)
        }
        return octets
    }

    private static func ipv4ToUInt32(_ octets: [Int]) -> UInt32 {
        octets.reduce(0) { ($0 << 8) | UInt32($1) }
    }

    /// subnet（CIDR）正規化成 network 形式，192.168.1.8/24 -> 192.168.1.0/24
    static func normalizeSubnet(_ raw: String) -> String? {
        let parts = raw.trimmingCharacters(in: .whitespaces)
            .split(separator: "/", omittingEmptySubsequences: false)
        guard parts.count == 2,
              let prefix = Int(parts[1].trimmingCharacters(in: .whitespaces)),
              (0...32).contains(prefix),
              let octets = parseIpv4(String(parts[0])) else { return nil }
        let mask: UInt32 = prefix == 0 ? 0 : UInt32.max << (32 - prefix)
        let network = ipv4ToUInt32(octets) & mask
        let bytes = [24, 16, 8, 0].map { String((network >> $0) & 0xFF) }
        return bytes.joined(separator: ".") + "/" + String(prefix)
    }

    /// broadcast 合法性：擋 0.x、127.x、multicast（224–239）、保留段
    /// （240+，255.255.255.255 除外）。有 subnet 時必須剛好是該
    /// subnet 的 broadcast；subnet 壞掉也回 false。
    static func isValidBroadcast(_ ip: String, subnet: String = "") -> Bool {
        guard let octets = parseIpv4(ip) else { return false }
        if octets[0] == 0 || octets[0] == 127 || (224...239).contains(octets[0]) {
            return false
        }
        if octets[0] >= 240 && !octets.allSatisfy({ $0 == 255 }) { return false }
        if subnet.trimmingCharacters(in: .whitespaces).isEmpty { return true }
        guard let normalized = normalizeSubnet(subnet) else { return false }
        let pieces = normalized.split(separator: "/")
        guard pieces.count == 2, let prefix = Int(pieces[1]),
              let networkOctets = parseIpv4(String(pieces[0])) else { return false }
        let mask: UInt32 = prefix == 0 ? 0 : UInt32.max << (32 - prefix)
        return ipv4ToUInt32(octets) == (ipv4ToUInt32(networkOctets) | ~mask)
    }

    /// 從 LAN 清單挑喚醒目標。虛擬介面也「合法」，所以評分不取第一個：
    /// subnet 完整、ip 在 subnet 內、globally-administered MAC 分數高。
    static func wakeTarget(lan: [LanInterface]) -> WakeTarget? {
        var best: (score: Int, target: WakeTarget)?
        for iface in lan {
            guard let mac = normalizeMac(iface.mac),
                  isValidBroadcast(iface.broadcast, subnet: iface.subnet)
            else { continue }
            let subnet = normalizeSubnet(iface.subnet) ?? ""
            var score = 0
            if !subnet.isEmpty {
                score += 4
                let pieces = subnet.split(separator: "/")
                if pieces.count == 2, let prefix = Int(pieces[1]),
                   let ip = parseIpv4(iface.ip),
                   let network = parseIpv4(String(pieces[0])) {
                    let mask: UInt32 = prefix == 0 ? 0 : UInt32.max << (32 - prefix)
                    if ipv4ToUInt32(ip) & mask == ipv4ToUInt32(network) { score += 2 }
                }
            }
            if let first = UInt8(mac.prefix(2), radix: 16), first & 2 == 0 { score += 1 }
            let target = WakeTarget(
                mac: mac,
                broadcast: iface.broadcast.trimmingCharacters(in: .whitespaces),
                subnet: subnet
            )
            if best == nil || score > best!.score { best = (score, target) }
        }
        return best?.target
    }

    /// 挑能幫忙送 magic packet 的在線 host，依同 LAN 把握排序：
    /// 同 subnet 最前、同 broadcast 次之、其他最後。呼叫端依序嘗試。
    /// 排除目標自己（同位址、同 MAC、探測報的名字就是目標名）、
    /// 離線、Direct 路徑、非 https。
    static func pickRelayHosts(
        devices: [SavedDevice],
        results: [String: ProbeResult],
        target: SavedDevice
    ) -> [SavedDevice] {
        let targetMac = target.mac.flatMap(normalizeMac)
        let targetSubnet = target.subnet.flatMap(normalizeSubnet) ?? ""
        func lanScore(_ device: SavedDevice) -> Int {
            if !targetSubnet.isEmpty,
               device.subnet.flatMap(normalizeSubnet) == targetSubnet { return 2 }
            if let broadcast = target.broadcast?.trimmingCharacters(in: .whitespaces),
               !broadcast.isEmpty,
               device.broadcast?.trimmingCharacters(in: .whitespaces) == broadcast {
                return 1
            }
            return 0
        }
        return devices.filter { device in
            guard let result = results[device.address] else { return false }
            let sameMac = targetMac != nil
                && device.mac.flatMap(normalizeMac) == targetMac
            let sameName = !target.name.trimmingCharacters(in: .whitespaces).isEmpty
                && result.deviceName.trimmingCharacters(in: .whitespaces)
                    .caseInsensitiveCompare(
                        target.name.trimmingCharacters(in: .whitespaces)
                    ) == .orderedSame
            return device.address != target.address
                && device.address.lowercased().hasPrefix("https://")
                && result.online && !result.needsPairing
                && !sameMac && !sameName
        }.sorted { lanScore($0) > lanScore($1) }
    }

    /// wakeablePeer 的 MAC 配給哪台已存裝置。名稱唯一、已存同名唯一、
    /// 目標還沒有 MAC（不覆寫）、不是目前連著的那台才配。
    static func wakeablePeerMatch(
        saved: [SavedDevice],
        peers: [WakeablePeer],
        peer: WakeablePeer,
        excludeAddress: String = ""
    ) -> SavedDevice? {
        let name = peer.name.trimmingCharacters(in: .whitespaces)
        guard !name.isEmpty,
              peers.filter({
                  $0.name.trimmingCharacters(in: .whitespaces)
                      .caseInsensitiveCompare(name) == .orderedSame
              }).count == 1,
              normalizeMac(peer.mac) != nil
        else { return nil }
        if !peer.broadcast.trimmingCharacters(in: .whitespaces).isEmpty,
           !isValidBroadcast(peer.broadcast, subnet: peer.subnet) { return nil }
        let matches = saved.filter {
            $0.name.trimmingCharacters(in: .whitespaces)
                .caseInsensitiveCompare(name) == .orderedSame
        }
        guard matches.count == 1 else { return nil }
        let target = matches[0]
        guard target.address != excludeAddress,
              target.mac.flatMap(normalizeMac) == nil else { return nil }
        return target
    }

    /// `/api/wake` 回應判讀：HTTP 200 不算數，ok 必須是 true 才回 via
    static func wakeSentVia(ok: Bool?, via: String) -> String? {
        ok == true ? via.trimmingCharacters(in: .whitespaces) : nil
    }

    static func isTailRemoteDevice(service: String) -> Bool {
        service == "tailremote"
    }

    /// 從 `/api/status` 的 url 學 tailnet suffix；不是 *.ts.net 回 nil
    static func tailnetSuffix(fromStatusUrl url: String) -> String? {
        var text = url.trimmingCharacters(in: .whitespacesAndNewlines)
        if let range = text.range(of: "://") {
            text = String(text[range.upperBound...])
        }
        let host = text
            .split(separator: "/").first.map(String.init) ?? ""
        let clean = host
            .split(separator: ":").first.map(String.init) ?? ""
        let lowered = clean.trimmingCharacters(in: CharacterSet(charactersIn: ".")).lowercased()
        guard lowered.hasSuffix(".ts.net") else { return nil }
        let labels = lowered.split(separator: ".").map(String.init)
        guard labels.count >= 4 else { return nil }
        return labels.dropFirst().joined(separator: ".")
    }

    /// 短名 + suffix 組候選 origin；短名只接受單一 DNS label
    static func candidateOrigin(shortName: String, suffix: String) -> String? {
        let name = shortName.trimmingCharacters(in: .whitespaces).lowercased()
        let cleanSuffix = suffix
            .trimmingCharacters(in: .whitespaces)
            .trimmingCharacters(in: CharacterSet(charactersIn: "."))
            .lowercased()
        let labelChars = CharacterSet(charactersIn: "abcdefghijklmnopqrstuvwxyz0123456789-")
        guard !name.isEmpty, name.count <= 63,
              !name.hasPrefix("-"), !name.hasSuffix("-"),
              name.unicodeScalars.allSatisfy({ labelChars.contains($0) }),
              cleanSuffix.hasSuffix(".ts.net"),
              cleanSuffix.unicodeScalars.allSatisfy({
                  labelChars.contains($0) || $0 == "."
              })
        else { return nil }
        return "https://\(name).\(cleanSuffix):7443"
    }

    /// Tailscale API 回的一台裝置（只取發現需要的欄位）
    struct ApiDevice: Equatable {
        var name: String
        var hostname: String
        var os: String
        var connectedToControl: Bool

        var isDesktop: Bool {
            ["macos", "windows", "linux"].contains(
                os.trimmingCharacters(in: .whitespaces).lowercased()
            )
        }

        var probeOrigin: String? {
            let host = name
                .trimmingCharacters(in: .whitespaces)
                .trimmingCharacters(in: CharacterSet(charactersIn: "."))
                .lowercased()
            let allowed = CharacterSet(charactersIn: "abcdefghijklmnopqrstuvwxyz0123456789-.")
            guard !host.isEmpty, host.contains("."),
                  host.unicodeScalars.allSatisfy({ allowed.contains($0) })
            else { return nil }
            return "https://\(host):7443"
        }

        var displayName: String {
            let trimmed = hostname.trimmingCharacters(in: .whitespaces)
            if !trimmed.isEmpty { return trimmed }
            return name.split(separator: ".").first.map(String.init) ?? ""
        }
    }

    /// 篩桌面裝置、origin 去重、依名稱排序
    static func desktopCandidates(_ devices: [ApiDevice]) -> [ApiDevice] {
        var seen = Set<String>()
        return devices
            .filter { $0.isDesktop }
            .filter { device in
                guard let origin = device.probeOrigin else { return false }
                return seen.insert(origin).inserted
            }
            .sorted { $0.displayName.lowercased() < $1.displayName.lowercased() }
    }
}

/// 記住的裝置：名稱加位址（不含 token）。存在 UserDefaults，
/// token 只進 Keychain（見 SecureStore）。
struct SavedDevice: Codable, Equatable {
    var name: String
    var address: String
    /// Wake-on-LAN 用的 MAC（正規化後）；舊資料沒有這個欄位，decode 容忍缺失
    var mac: String?
    /// WoL broadcast 位址
    var broadcast: String?
    /// WoL subnet（正規化 CIDR）；挑同 LAN relay 用。舊資料/降版讀到
    /// 沒有這欄位就當沒學過，MAC/broadcast/subnet 要重學，不壞清單。
    var subnet: String?
}

enum SavedDevices {
    static let maxDevices = 12
    private static let key = "taildesk.savedDevices"
    private static let suffixKey = "taildesk.tailnetSuffix"

    static var all: [SavedDevice] {
        get {
            guard let data = UserDefaults.standard.data(forKey: key),
                  let decoded = try? JSONDecoder().decode([SavedDevice].self, from: data)
            else { return [] }
            return decoded
        }
        set {
            let trimmed = Array(newValue.prefix(maxDevices))
            if let data = try? JSONEncoder().encode(trimmed) {
                UserDefaults.standard.set(data, forKey: key)
            }
        }
    }

    static var tailnetSuffix: String? {
        get { UserDefaults.standard.string(forKey: suffixKey) }
        set { UserDefaults.standard.set(newValue, forKey: suffixKey) }
    }

    /// 位址拿掉 token 參數；存下來的只能是沒有 token 的版本
    static func stripToken(_ address: String) -> String {
        let text = address.trimmingCharacters(in: .whitespacesAndNewlines)
        guard let queryStart = text.firstIndex(of: "?") else { return text }
        let base = String(text[..<queryStart])
        let kept = text[text.index(after: queryStart)...]
            .split(separator: "&")
            .filter { part in
                let name = part.split(separator: "=").first.map(String.init) ?? ""
                return name.caseInsensitiveCompare("token") != .orderedSame
            }
        return kept.isEmpty ? base : base + "?" + kept.joined(separator: "&")
    }

    static func defaultName(for address: String) -> String {
        var text = stripToken(address)
        if let range = text.range(of: "://") {
            text = String(text[range.upperBound...])
        }
        let host = text
            .split(separator: "/").first.map(String.init) ?? text
        return host.split(separator: ":").first.map(String.init) ?? host
    }

    /// 放進清單最前面；同位址更新不重複。名稱沒給就留舊的。
    @discardableResult
    static func upsert(name: String, address: String) -> [SavedDevice] {
        let clean = stripToken(address)
        guard !clean.isEmpty else { return all }
        let existing = all.first { $0.address == clean }
        let merged = SavedDevice(
            name: name.trimmingCharacters(in: .whitespaces).isEmpty
                ? (existing?.name ?? defaultName(for: clean))
                : name.trimmingCharacters(in: .whitespaces),
            address: clean,
            mac: existing?.mac,
            broadcast: existing?.broadcast,
            subnet: existing?.subnet
        )
        all = [merged] + all.filter { $0.address != clean }
        return all
    }

    /// 更新某台的 WoL 資訊，不改變清單順序（探測時用）
    static func updateWolInfo(
        address: String, mac: String?, broadcast: String?,
        subnet: String? = nil, onlyIfNoMac: Bool = false
    ) {
        guard let cleanMac = mac.flatMap(Discovery.normalizeMac) else { return }
        let cleanSubnet = subnet.flatMap(Discovery.normalizeSubnet)
        let cleanBroadcast = broadcast.flatMap {
            Discovery.isValidBroadcast($0, subnet: cleanSubnet ?? "")
                ? $0.trimmingCharacters(in: .whitespaces) : nil
        }
        all = all.map { device in
            guard device.address == stripToken(address),
                  !(onlyIfNoMac && device.mac.flatMap(Discovery.normalizeMac) != nil)
            else { return device }
            var updated = device
            updated.mac = cleanMac
            updated.broadcast = cleanBroadcast ?? device.broadcast
            updated.subnet = cleanSubnet ?? device.subnet
            return updated
        }
    }

    static func remove(address: String) {
        let clean = stripToken(address)
        all = all.filter { $0.address != clean }
    }

    /// API 匯入併進清單：同位址保留已存的，新的加在後面
    @discardableResult
    static func mergeImported(_ imported: [Discovery.ApiDevice]) -> [SavedDevice] {
        var result = all
        for device in Discovery.desktopCandidates(imported) {
            guard let origin = device.probeOrigin else { continue }
            if result.contains(where: { $0.address == origin }) { continue }
            result.append(SavedDevice(name: device.displayName, address: origin))
            if result.count >= maxDevices { break }
        }
        all = result
        return all
    }
}

/// 祕密的安全儲存：主機 token 和 Tailscale OAuth client secret 只放 Keychain。
/// 不進 UserDefaults、不寫 log。讀不到就當沒有。
enum SecureStore {
    private static let service = "com.example.taildesk.secrets"

    static func hostTokenKey(address: String) -> String {
        "host_token:" + SavedDevices.stripToken(address)
    }

    static let tailscaleClientId = "tailscale_oauth_client_id"
    static let tailscaleClientSecret = "tailscale_oauth_client_secret"

    static func put(_ secret: String, for key: String) {
        if secret.isEmpty {
            remove(key)
            return
        }
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: key,
        ]
        SecItemDelete(query as CFDictionary)
        var add = query
        add[kSecValueData as String] = Data(secret.utf8)
        add[kSecAttrAccessible as String] = kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
        SecItemAdd(add as CFDictionary, nil)
    }

    static func get(_ key: String) -> String? {
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: key,
            kSecReturnData as String: true,
            kSecMatchLimit as String: kSecMatchLimitOne,
        ]
        var item: CFTypeRef?
        guard SecItemCopyMatching(query as CFDictionary, &item) == errSecSuccess,
              let data = item as? Data
        else { return nil }
        return String(data: data, encoding: .utf8)
    }

    static func remove(_ key: String) {
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: key,
        ]
        SecItemDelete(query as CFDictionary)
    }
}
