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
     從位址 query 取 token：參數名不分大小寫、必須整段等於 `token`
     （`xtoken=` 不算），值做 URL 解碼。沒有或空的回 nil。
     */
    static func extractToken(_ address: String) -> String? {
        guard let queryStart = address.firstIndex(of: "?") else { return nil }
        let query = address[address.index(after: queryStart)...]
            .split(separator: "#").first.map(String.init) ?? ""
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
        return nil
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
}

/// 記住的裝置：名稱加位址（不含 token）。存在 UserDefaults，
/// token 只進 Keychain（見 SecureStore）。
struct SavedDevice: Codable, Equatable {
    var name: String
    var address: String
}

enum SavedDevices {
    static let maxDevices = 12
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
                return SavedDevice(name: device.name, address: address)
            }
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
        let clean = identity(address)
        guard !clean.isEmpty else { return all }
        let existing = all.first { $0.address == clean }
        let merged = SavedDevice(
            name: name.trimmingCharacters(in: .whitespaces).isEmpty
                ? (existing?.name ?? defaultName(for: clean))
                : name.trimmingCharacters(in: .whitespaces),
            address: clean
        )
        all = [merged] + all.filter { $0.address != clean }
        return all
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
