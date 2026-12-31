import Foundation

/// 主機回了 200 以外的狀態。`code` 是錯誤內文的 `code` 欄位（例如 "reverse-control"）。
/// 判斷錯誤種類只看這兩個，不比對 `error` 的文字（規格第 5 節）；那段文字在 `hostWords`，只給使用者看。
struct TailRemoteHttpError: Error, Equatable {
    let status: Int
    let code: String?
    var hostWords: String?
}

/// 回了 200 但內容讀不懂
struct TailRemoteBadResponse: Error {}

/// /api/wake 失敗種類：403 Direct 路徑、400 MAC 格式、200 但 ok:false、其他
enum WakeErrorKind: Error, Equatable {
    case forbidden, badMac, rejected, other
}

/// `/api/status` 裡用得到的欄位。不認得的欄位一律忽略
struct HostStatus {
    /// "macos"、"windows"、"linux"，沒有這個欄位時是 "unknown"
    let platform: String
    /// 主螢幕的 id，沒有主螢幕就是第一個；主機沒有回報螢幕時是空字串
    let displayId: String
    let displayIds: [String]
    let supportsHevc: Bool
    /// `update.current`，沒有就是空字串
    let hostVersion: String
    /// 主機給了哪些權限。欄位不存在時當成有
    let access: HostReport.Access
    /// 主機自己報的名稱，沒有是空字串
    var hostName: String = ""
    /// 主機自己的 Serve 網址，裝置發現用它學 tailnet suffix
    var statusUrl: String = ""
    /// 主機自己的 LAN 介面（Tailnet 路徑才有），WoL 記 MAC 用
    var lan: [Discovery.LanInterface] = []
    /// 同 LAN 的離線可喚醒裝置（Tailnet 路徑才有）
    var wakeablePeers: [Discovery.WakeablePeer] = []
    /// 主機上現在的工作階段，判斷是不是被另一台裝置接管用
    var sessionIds: [String] = []
}

final class TailRemoteApiClient {
    let baseUrl: String
    let originHeader: String
    let isTailscaleServe: Bool
    private let extractedToken: String?
    private let session: URLSession

    init(rawUrl: String) throws {
        guard let comps = URLComponents(string: rawUrl.trimmingCharacters(in: .whitespacesAndNewlines)),
              let scheme = comps.scheme?.lowercased(),
              scheme == "http" || scheme == "https",
              let host = comps.host?.lowercased(),
              !host.isEmpty else {
            throw NSError(domain: "TailDesk", code: -1, userInfo: [NSLocalizedDescriptionKey: "Invalid URL"])
        }
        // Windows 主機比對 Origin 時分大小寫，所以連線用的網址和 Origin 都用小寫的同一份（規格 4.3）
        let portStr = comps.port.map { ":\($0)" } ?? ""
        // URLComponents 給的 IPv6 位址沒有中括號，組回網址時要補上
        let hostPart = (host.contains(":") && !host.hasPrefix("[")) ? "[\(host)]" : host
        let origin = "\(scheme)://\(hostPart)\(portStr)"
        self.originHeader = origin
        self.baseUrl = origin
        self.isTailscaleServe = (scheme == "https")
        self.extractedToken = Discovery.extractToken(rawUrl)

        // Cookie 只放在這個 session 的記憶體裡，不落地。它的值等同權杖（規格 4.2）
        let cfg = URLSessionConfiguration.ephemeral
        cfg.httpCookieAcceptPolicy = .always
        cfg.httpShouldSetCookies = true
        cfg.timeoutIntervalForRequest = 5.0
        self.session = URLSession(configuration: cfg)
    }

    private func makeRequest(path: String, method: String, jsonBody: [String: Any]? = nil) throws -> URLRequest {
        guard let url = URL(string: "\(baseUrl)\(path)") else {
            throw NSError(domain: "TailDesk", code: -2)
        }
        var req = URLRequest(url: url)
        req.httpMethod = method
        // 強制附加小寫 Origin 標頭
        req.setValue(originHeader, forHTTPHeaderField: "Origin")
        // Linux 主機的 Cookie 是 SameSite=Strict：明講這是同站請求，Cookie 才一定會帶上
        req.mainDocumentURL = url
        if let body = jsonBody {
            req.setValue("application/json", forHTTPHeaderField: "Content-Type")
            req.httpBody = try JSONSerialization.data(withJSONObject: body)
        }
        return req
    }

    /// 送出請求。200 回內文，其他狀態丟 `TailRemoteHttpError`，連不到時丟 `URLError`
    private func send(_ req: URLRequest) async throws -> Data {
        let (data, resp) = try await session.data(for: req)
        guard let http = resp as? HTTPURLResponse else {
            throw TailRemoteBadResponse()
        }
        guard http.statusCode == 200 else {
            let body = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any]
            throw TailRemoteHttpError(
                status: http.statusCode,
                code: body?["code"] as? String,
                hostWords: HostReport.words(body?["error"] as? String)
            )
        }
        return data
    }

    /// Direct 模式用權杖換 Cookie。Serve 模式或沒有權杖時不做事。
    /// 成功與否只看 HTTP 200，不解析內文（三個平台的內文不一樣）。
    func authenticateIfNeeded(token: String? = nil) async throws {
        guard !isTailscaleServe, let secret = token ?? extractedToken, !secret.isEmpty else { return }
        // TailRemote 2.6+ Direct：/api/auth 依 method 分派，先問 /api/auth-info；
        // 有 methods 送 {"method":"code","code":...}，舊 host fallback 舊 body。
        var body: [String: Any] = ["token": secret]
        if let infoReq = try? makeRequest(path: "/api/auth-info", method: "GET"),
           let data = try? await send(infoReq),
           let json = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any],
           let methods = json["methods"] as? [Any], !methods.isEmpty {
            body = ["method": "code", "code": secret]
        }
        let req = try makeRequest(path: "/api/auth", method: "POST", jsonBody: body)
        _ = try await send(req)
    }

    func fetchStatus() async throws -> HostStatus {
        let req = try makeRequest(path: "/api/status", method: "GET")
        let data = try await send(req)
        guard let json = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any] else {
            throw TailRemoteBadResponse()
        }
        let platform = (json["platform"] as? String) ?? "unknown"
        let displays = (json["displays"] as? [[String: Any]]) ?? []
        let primary = displays.first(where: { ($0["primary"] as? Bool) == true }) ?? displays.first
        let displayId = (primary?["id"] as? String) ?? ""
        let displayIds = displays.compactMap { $0["id"] as? String }
        let codecs = (json["codecs"] as? [String]) ?? []
        let hevc = codecs.contains(where: { $0.caseInsensitiveCompare("H265") == .orderedSame })
        let version = ((json["update"] as? [String: Any])?["current"] as? String) ?? ""
        let recording = (json["screenRecording"] as? Bool) ?? true
        let accessibility = (json["accessibility"] as? Bool) ?? true
        return HostStatus(
            platform: platform,
            displayId: displayId,
            displayIds: displayIds,
            supportsHevc: hevc,
            hostVersion: version,
            access: HostReport.access(platform: platform, screenRecording: recording, accessibility: accessibility),
            hostName: ((json["name"] as? String) ?? "").trimmingCharacters(in: .whitespaces),
            statusUrl: ((json["url"] as? String) ?? "").trimmingCharacters(in: .whitespaces),
            lan: Self.parseLan(json["lan"]),
            wakeablePeers: Self.parseWakeablePeers(json["wakeablePeers"]),
            sessionIds: ((json["sessions"] as? [[String: Any]]) ?? [])
                .compactMap { $0["id"] as? String }
                .filter { !$0.isEmpty }
        )
    }

    /// 裝置發現探測：`GET /api/device`，不帶 token、不認證。
    /// Tailnet 路徑靠來源 peer 身分放行；Direct 路徑回 401/403，
    /// 表示主機在但需要配對。連不到或不是 TailRemote 回 offline。
    func probeDevice() async -> Discovery.ProbeResult {
        let started = Date()
        do {
            var req = try makeRequest(path: "/api/device", method: "GET")
            req.timeoutInterval = 3
            let data = try await send(req)
            guard let json = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any],
                  Discovery.isTailRemoteDevice(service: (json["service"] as? String) ?? "")
            else {
                return Discovery.ProbeResult(online: false)
            }
            return Discovery.ProbeResult(
                online: true,
                latencyMs: Int(Date().timeIntervalSince(started) * 1000),
                viewing: (json["viewing"] as? Bool) ?? false,
                deviceName: ((json["name"] as? String) ?? "")
                    .trimmingCharacters(in: .whitespaces),
                deviceType: ((json["deviceType"] as? String) ?? "")
                    .trimmingCharacters(in: .whitespaces),
                lan: Self.parseLan(json["lan"])
            )
        } catch let error as TailRemoteHttpError where error.status == 401 || error.status == 403 {
            return Discovery.ProbeResult(online: true, needsPairing: true)
        } catch {
            return Discovery.ProbeResult(online: false)
        }
    }

    private static func parseLan(_ value: Any?) -> [Discovery.LanInterface] {
        ((value as? [[String: Any]]) ?? []).map { row in
            Discovery.LanInterface(
                mac: ((row["mac"] as? String) ?? "").trimmingCharacters(in: .whitespaces),
                ip: ((row["ip"] as? String) ?? "").trimmingCharacters(in: .whitespaces),
                broadcast: ((row["broadcast"] as? String) ?? "")
                    .trimmingCharacters(in: .whitespaces),
                subnet: ((row["subnet"] as? String) ?? "").trimmingCharacters(in: .whitespaces)
            )
        }
    }

    private static func parseWakeablePeers(_ value: Any?) -> [Discovery.WakeablePeer] {
        ((value as? [[String: Any]]) ?? []).map { row in
            Discovery.WakeablePeer(
                name: ((row["name"] as? String) ?? "").trimmingCharacters(in: .whitespaces),
                mac: ((row["mac"] as? String) ?? "").trimmingCharacters(in: .whitespaces),
                broadcast: ((row["broadcast"] as? String) ?? "")
                    .trimmingCharacters(in: .whitespaces),
                subnet: ((row["subnet"] as? String) ?? "")
                    .trimmingCharacters(in: .whitespaces)
            )
        }
    }

    /// Wake-on-LAN：請這台（在線的）host 送 magic packet。
    /// 上游 `POST /api/wake {mac, broadcast?}` 回 `{ok, mac, via, relayed}`；
    /// Direct 路徑回 403。回 via 名稱。
    func wake(mac: String, broadcast: String?) async throws -> String {
        var body: [String: Any] = ["mac": mac]
        if let broadcast, !broadcast.isEmpty { body["broadcast"] = broadcast }
        let req = try makeRequest(path: "/api/wake", method: "POST", jsonBody: body)
        let data: Data
        do {
            data = try await send(req)
        } catch let error as TailRemoteHttpError {
            switch error.status {
            case 403: throw WakeErrorKind.forbidden
            case 400: throw WakeErrorKind.badMac
            default: throw WakeErrorKind.other
            }
        }
        let json = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any]
        guard let via = Discovery.wakeSentVia(
            ok: json?["ok"] as? Bool,
            via: (json?["via"] as? String) ?? ""
        ) else { throw WakeErrorKind.rejected }
        return via
    }

    func sendOffer(sdp: String, displayId: String, hevcLevel: UInt8, maxW: Int, maxH: Int, clientId: String = "") async throws -> (sessionId: String, answerSdp: String) {
        var body: [String: Any] = [
            "sdp": sdp,
            "displayID": displayId,
            "fps": SessionPolicy.offerFps,
            "audio": false,
            "showCursor": false,
            "maxBitrateMbps": 25,
            "maxWidth": (maxW / 2) * 2,
            "maxHeight": (maxH / 2) * 2
        ]
        // v2.3.0 起的穩定裝置 ID；舊主機忽略未知欄位
        if ClientId.isValid(clientId) {
            body["clientId"] = clientId
        }
        if hevcLevel > 0 {
            body["preferredCodec"] = "H265"
            body["hevcLevel"] = Int(hevcLevel)
        } else {
            body["codec"] = "H264"
        }
        var req = try makeRequest(path: "/api/offer", method: "POST", jsonBody: body)
        // 主機要先把擷取和編碼器開起來才會回 answer，給它比其他請求多一點時間
        req.timeoutInterval = 15.0
        let data = try await send(req)
        guard let json = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any],
              let sid = json["sessionID"] as? String,
              let ans = json["sdp"] as? String else {
            throw TailRemoteBadResponse()
        }
        return (sid, ans)
    }

    /// 關掉主機上的工作階段。送出去就不管結果：主機自己也會在斷線後回收（規格 6.2）
    func deleteSession(sessionId: String) {
        let escaped = sessionId.addingPercentEncoding(withAllowedCharacters: .alphanumerics) ?? sessionId
        guard let req = try? makeRequest(path: "/api/sessions/\(escaped)", method: "DELETE") else { return }
        session.dataTask(with: req).resume()
    }
}
