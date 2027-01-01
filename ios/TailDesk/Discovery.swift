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

    /// 單一 DNS label 是否合法：1–63 字元、英數和連字號、不以連字號開頭結尾
    static func isValidDnsLabel(_ label: String) -> Bool {
        let labelChars = CharacterSet(charactersIn: "abcdefghijklmnopqrstuvwxyz0123456789-")
        return !label.isEmpty && label.count <= 63
            && !label.hasPrefix("-") && !label.hasSuffix("-")
            && label.unicodeScalars.allSatisfy { labelChars.contains($0) }
    }

    /// 完整主機名是否合法：每個 label 都合法（空 label 不算）、總長不超過 253
    static func isValidDnsHost(_ host: String) -> Bool {
        let clean = host.trimmingCharacters(in: .whitespaces)
            .trimmingCharacters(in: CharacterSet(charactersIn: "."))
        return !clean.isEmpty && clean.count <= 253
            && clean.split(separator: ".", omittingEmptySubsequences: false)
                .allSatisfy { isValidDnsLabel(String($0)) }
    }

    /// 短名 + suffix 組候選 origin；短名和 suffix 的每個 label 都要合法
    static func candidateOrigin(shortName: String, suffix: String) -> String? {
        let name = shortName.trimmingCharacters(in: .whitespaces).lowercased()
        let cleanSuffix = suffix
            .trimmingCharacters(in: .whitespaces)
            .trimmingCharacters(in: CharacterSet(charactersIn: "."))
            .lowercased()
        guard isValidDnsLabel(name),
              cleanSuffix.hasSuffix(".ts.net"),
              isValidDnsHost(cleanSuffix)
        else { return nil }
        return "https://\(name).\(cleanSuffix):7443"
    }

    /**
     把位址正規化成 origin（`scheme://host[:port]`）當已存裝置的身分：
     scheme/host 小寫、去尾點、去路徑/query/fragment（含 token）、預設埠省略。
     沒寫 scheme 時照連線規則補：IPv4 補 http、其他補 https。
     解析不出主機回 nil，呼叫端保留原字串。
     */
    static func normalizeOrigin(_ address: String) -> String? {
        let text = address.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !text.isEmpty else { return nil }
        let scheme: String
        let rest: String
        if let range = text.range(of: "://") {
            scheme = String(text[..<range.lowerBound]).lowercased()
            rest = String(text[range.upperBound...])
        } else {
            let hostPart = text
                .split(whereSeparator: { "/?#".contains($0) }).first.map(String.init) ?? ""
            let bareHost = hostPart.split(separator: "@").last.map(String.init) ?? hostPart
            let hostOnly = bareHost.split(separator: ":").first.map(String.init) ?? bareHost
            let parts = hostOnly.split(separator: ".")
            let isIpv4 = parts.count == 4 && parts.allSatisfy {
                !$0.isEmpty && $0.allSatisfy { $0.isNumber }
            }
            scheme = isIpv4 ? "http" : "https"
            rest = text
        }
        guard scheme == "http" || scheme == "https" else { return nil }
        var authority = rest.split(whereSeparator: { "/?#".contains($0) }).first.map(String.init) ?? ""
        if let at = authority.lastIndex(of: "@") {
            authority = String(authority[authority.index(after: at)...])
        }
        let host: String
        var port: Int?
        if authority.hasPrefix("[") {
            guard let end = authority.firstIndex(of: "]") else { return nil }
            host = String(authority[...end]).lowercased()
            let tail = String(authority[authority.index(after: end)...])
            if tail.hasPrefix(":") {
                port = Int(tail.dropFirst())
                guard port != nil else { return nil }
            } else if !tail.isEmpty {
                return nil
            }
        } else if let colon = authority.lastIndex(of: ":"),
                  authority[authority.index(after: colon)...].allSatisfy({ $0.isNumber }),
                  authority.index(after: colon) < authority.endIndex {
            host = String(authority[..<colon]).lowercased()
            port = Int(authority[authority.index(after: colon)...])
            guard port != nil else { return nil }
        } else {
            host = authority.lowercased()
        }
        let cleanHost = host.trimmingCharacters(in: CharacterSet(charactersIn: "."))
        guard !cleanHost.isEmpty else { return nil }
        if let port, port <= 0 || port > 65535 { return nil }
        let portPart: String
        switch (scheme, port) {
        case (_, nil), ("https", 443), ("http", 80):
            portPart = ""
        case (_, let value?):
            portPart = ":\(value)"
        }
        return "\(scheme)://\(cleanHost)\(portPart)"
    }

    /**
     從位址取 token：先看 query 的 `token`（不分大小寫、`xtoken=` 不算），
     沒有再看 TailRemote 2.6+ Direct 分享／QR 路徑 `/t/<code>` 或 `/T/<code>`
     （排除無短碼配對保留字 `pair` 與多段路徑）。值做 URL 解碼，沒有或空的回 nil。
     */
    static func extractToken(_ address: String) -> String? {
        let trimmed = address.trimmingCharacters(in: .whitespacesAndNewlines)
        let withoutFrag = trimmed.split(separator: "#", maxSplits: 1, omittingEmptySubsequences: false)
            .first.map(String.init) ?? ""
        if let queryStart = withoutFrag.firstIndex(of: "?") {
            let query = String(withoutFrag[withoutFrag.index(after: queryStart)...])
            for pair in query.split(separator: "&") {
                let name = pair.split(separator: "=", maxSplits: 1).first.map(String.init) ?? ""
                if name.caseInsensitiveCompare("token") == .orderedSame {
                    let raw = pair.split(separator: "=", maxSplits: 1).dropFirst()
                        .first.map(String.init) ?? ""
                    let decoded = raw.replacingOccurrences(of: "+", with: " ")
                        .removingPercentEncoding ?? raw
                    return decoded.isEmpty ? nil : decoded
                }
            }
        }
        let beforeQuery = withoutFrag.split(separator: "?", maxSplits: 1, omittingEmptySubsequences: false)
            .first.map(String.init) ?? ""
        let rest: String
        if let schemeRange = beforeQuery.range(of: "://") {
            rest = String(beforeQuery[schemeRange.upperBound...])
        } else {
            rest = beforeQuery
        }
        guard let slash = rest.firstIndex(of: "/"), slash > rest.startIndex else { return nil }
        let path = String(rest[slash...])
        let raw: String
        if path.hasPrefix("/t/") || path.hasPrefix("/T/") {
            raw = String(path.dropFirst(3))
        } else {
            return nil
        }
        guard !raw.isEmpty, !raw.contains("/") else { return nil }
        let decoded = raw.replacingOccurrences(of: "+", with: " ")
            .removingPercentEncoding ?? raw
        if decoded.isEmpty || decoded.caseInsensitiveCompare("pair") == .orderedSame {
            return nil
        }
        return decoded
    }

    /// The connection screen uses hostText. Only the session needs the token.
    static func connectionInput(
        address: String, savedToken: String?, fieldToken: String?
    ) -> (hostText: String, token: String) {
        let saved = (savedToken ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        let typed = (fieldToken ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        let token = [saved, typed].first { !$0.isEmpty } ?? extractToken(address) ?? ""
        return (SavedDevices.identity(address), token)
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
            guard host.contains("."), Discovery.isValidDnsHost(host) else { return nil }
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

    /// 一次最多問 `limit` 台，問完一台補一台：離線的電腦要等滿逾時，一口氣全開會互相拖慢
    static func probeAll(
        _ addresses: [String],
        limit: Int = 16,
        probe: @escaping @Sendable (String) async -> ProbeResult,
        onResult: @MainActor (String, ProbeResult) -> Void
    ) async {
        await withTaskGroup(of: (String, ProbeResult).self) { group in
            var waiting = addresses[...]
            for address in waiting.prefix(limit) {
                guard group.addTaskUnlessCancelled(operation: { (address, await probe(address)) }) else { return }
            }
            waiting = waiting.dropFirst(limit)
            while let (address, result) = await group.next() {
                guard !Task.isCancelled else { return }
                await onResult(address, result)
                guard !Task.isCancelled else { return }
                if let next = waiting.popFirst() {
                    guard group.addTaskUnlessCancelled(operation: { (next, await probe(next)) }) else { return }
                }
            }
        }
    }

    /// 在線的排前面，兩組裡面都照原本的順序
    static func onlineFirst(_ devices: [SavedDevice], online: Set<String>) -> [SavedDevice] {
        devices.filter { online.contains($0.address) } + devices.filter { !online.contains($0.address) }
    }

    /// 400 或 401 才是憑證本身不對；而且只有存著的那一組就是被拒絕的這一組時才清掉
    static func shouldClearCredential(
        status: Int, used: (id: String, secret: String), stored: (id: String?, secret: String?)
    ) -> Bool {
        (status == 400 || status == 401) && used.id == stored.id && used.secret == stored.secret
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
    /// 最多記幾台。滿了就不收新的（`isFull`），已經在清單裡的不會被擠掉
    static let maxDevices = 100
    private static let key = "taildesk.savedDevices"
    private static let suffixKey = "taildesk.tailnetSuffix"

    /// 裝置身分：正規化 origin；解析不了就退回拿掉 token 的原字串
    static func identity(_ address: String) -> String {
        Discovery.normalizeOrigin(address) ?? stripToken(address)
    }

    static var all: [SavedDevice] {
        get {
            guard let data = UserDefaults.standard.data(forKey: key),
                  let decoded = try? JSONDecoder().decode([SavedDevice].self, from: data)
            else { return [] }
            // 舊資料讀回來就正規化並去重，同一台不會有兩份
            var seen = Set<String>()
            return decoded.compactMap { device in
                let address = identity(device.address)
                guard !address.isEmpty, seen.insert(address).inserted else { return nil }
                var clean = device
                clean.address = address
                return clean
            }
        }
        set {
            if let data = try? JSONEncoder().encode(newValue) {
                UserDefaults.standard.set(data, forKey: key)
            }
        }
    }

    static var tailnetSuffix: String? {
        get { UserDefaults.standard.string(forKey: suffixKey) }
        set { UserDefaults.standard.set(newValue, forKey: suffixKey) }
    }

    /// 位址拿掉 token 參數與 `/t/<code>`、`/T/<code>` 路徑；存下來的只能是沒有 token 的版本
    static func stripToken(_ address: String) -> String {
        let text = address.trimmingCharacters(in: .whitespacesAndNewlines)
        let withoutFrag: String
        let frag: String
        if let fragIdx = text.firstIndex(of: "#") {
            withoutFrag = String(text[..<fragIdx])
            frag = String(text[fragIdx...])
        } else {
            withoutFrag = text
            frag = ""
        }
        guard let queryStart = withoutFrag.firstIndex(of: "?") else {
            return stripPathToken(withoutFrag) + frag
        }
        let base = stripPathToken(String(withoutFrag[..<queryStart]))
        let kept = withoutFrag[withoutFrag.index(after: queryStart)...]
            .split(separator: "&")
            .filter { part in
                let name = part.split(separator: "=").first.map(String.init) ?? ""
                return name.caseInsensitiveCompare("token") != .orderedSame
            }
        return (kept.isEmpty ? base : base + "?" + kept.joined(separator: "&")) + frag
    }

    private static func stripPathToken(_ beforeQuery: String) -> String {
        let authorityStart = beforeQuery.range(of: "://")?.upperBound ?? beforeQuery.startIndex
        guard let slash = beforeQuery[authorityStart...].firstIndex(of: "/"),
              slash > authorityStart else { return beforeQuery }
        let path = String(beforeQuery[slash...])
        guard path.hasPrefix("/t/") || path.hasPrefix("/T/") else { return beforeQuery }
        let seg = String(path.dropFirst(3))
        if seg.isEmpty || seg.contains("/") || seg.caseInsensitiveCompare("pair") == .orderedSame {
            return beforeQuery
        }
        return String(beforeQuery[..<slash])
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

    /// 清單滿了而且這個位址不在裡面：`upsert` 不會收它，呼叫端要告訴使用者
    static func isFull(for address: String) -> Bool {
        let clean = identity(address)
        let devices = all
        return devices.count >= maxDevices && !devices.contains { $0.address == clean }
    }

    /// 改名，不動順序
    static func rename(address: String, to name: String) {
        let clean = identity(address)
        all = all.map { device in
            guard device.address == clean else { return device }
            var renamed = device
            renamed.name = name
            return renamed
        }
    }

    /// 放進清單最前面；同位址更新不重複。名稱沒給就留舊的。清單滿了（`isFull`）就不動。
    @discardableResult
    static func upsert(name: String, address: String) -> [SavedDevice] {
        let clean = identity(address)
        guard !clean.isEmpty, !isFull(for: clean) else { return all }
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
        let clean = identity(address)
        all = all.map { device in
            guard device.address == clean,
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
        let clean = identity(address)
        all = all.filter { $0.address != clean }
    }

    /**
     API 匯入併進清單：只併探測確認是 TailRemote 的（confirmedOrigins），
     沒確認的不存、不灌滿上限。同位址保留已存的，新的加在後面。
     */
    @discardableResult
    static func mergeImported(
        _ imported: [Discovery.ApiDevice],
        confirmedOrigins: Set<String>
    ) -> [SavedDevice] {
        var result = all
        for device in Discovery.desktopCandidates(imported) {
            guard let origin = device.probeOrigin,
                  confirmedOrigins.contains(origin) else { continue }
            if result.contains(where: { $0.address == origin }) { continue }
            if result.count >= maxDevices { break }
            result.append(SavedDevice(name: device.displayName, address: origin))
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
        "host_token:" + SavedDevices.identity(address)
    }

    static let clientId = "client_id"
    static let tailscaleClientId = "tailscale_oauth_client_id"
    static let tailscaleClientSecret = "tailscale_oauth_client_secret"

    /// 存成功回 true。先試 SecItemUpdate 原子更新，舊值不會因失敗被刪掉；
    /// 不存在才 Add，並檢查 status。
    @discardableResult
    static func put(_ secret: String, for key: String) -> Bool {
        if secret.isEmpty {
            remove(key)
            return true
        }
        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: key,
        ]
        let attributes: [String: Any] = [
            kSecValueData as String: Data(secret.utf8),
            kSecAttrAccessible as String: kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly,
        ]
        let updateStatus = SecItemUpdate(query as CFDictionary, attributes as CFDictionary)
        if updateStatus == errSecSuccess { return true }
        guard updateStatus == errSecItemNotFound else { return false }
        var add = query
        for (name, value) in attributes { add[name] = value }
        return SecItemAdd(add as CFDictionary, nil) == errSecSuccess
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

/// 穩定裝置 ID（offer 的 `clientId`，上游 v2.3.0 起）：
/// 同一台手機每次連線都帶同一個 ID，主機靠它分辨裝置——
/// 同裝置多視窗共存、不同裝置連入時接管（上游 #81）。
/// 只存 Keychain，不進 UserDefaults、不寫 log。舊主機忽略未知欄位。
enum ClientId {
    /// 上游 web/api.js 的 CLIENT_ID_RE：^[A-Za-z0-9_-]{8,64}$
    static func isValid(_ id: String) -> Bool {
        guard (8...64).contains(id.count) else { return false }
        return id.unicodeScalars.allSatisfy {
            CharacterSet.alphanumerics.contains($0) && $0.isASCII || $0 == "-" || $0 == "_"
        }
    }

    /// UUID 去掉連字號：32 個 hex 字元，符合上游規則
    static func generate() -> String {
        UUID().uuidString.replacingOccurrences(of: "-", with: "").lowercased()
    }

    /// Process 內快取：Keychain 寫入失敗時，本次執行期間仍用同一個 ID，
    /// 不會每次 offer 換一個被主機當新裝置接管。
    private static var cached: String?
    private static let lock = NSLock()

    static func getOrCreate() -> String {
        getOrCreate(
            get: { SecureStore.get(SecureStore.clientId) },
            put: { SecureStore.put($0, for: SecureStore.clientId) }
        )
    }

    static func getOrCreate(get: () -> String?, put: (String) -> Void) -> String {
        lock.lock()
        defer { lock.unlock() }
        if let cached { return cached }
        let id: String
        if let stored = get(), isValid(stored) {
            id = stored
        } else {
            id = generate()
            put(id)
        }
        cached = id
        return id
    }

    static func resetCacheForTest() {
        lock.lock()
        defer { lock.unlock() }
        cached = nil
    }
}
