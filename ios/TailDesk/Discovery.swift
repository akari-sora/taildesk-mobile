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
            address: clean
        )
        all = [merged] + all.filter { $0.address != clean }
        return all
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

    static let clientId = "client_id"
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
