import Foundation

final class TailRemoteApiClient {
    let baseUrl: String
    let originHeader: String
    let isTailscaleServe: Bool
    private let extractedToken: String?
    private let session: URLSession

    init(rawUrl: String) throws {
        guard var comps = URLComponents(string: rawUrl.trimmingCharacters(in: .whitespacesAndNewlines)),
              let scheme = comps.scheme?.lowercased(),
              let host = comps.host?.lowercased() else {
            throw NSError(domain: "TailDesk", code: -1, userInfo: [NSLocalizedDescriptionKey: "Invalid URL"])
        }
        let portStr = comps.port.map { ":\($0)" } ?? ""
        self.originHeader = "\(scheme)://\(host)\(portStr)"
        self.baseUrl = self.originHeader
        self.isTailscaleServe = (scheme == "https")
        self.extractedToken = comps.queryItems?.first(where: { $0.name.caseInsensitiveCompare("token") == .orderedSame })?.value

        let cfg = URLSessionConfiguration.ephemeral
        cfg.httpCookieAcceptPolicy = .always
        cfg.httpShouldSetCookies = true
        cfg.timeoutIntervalForRequest = 5.0
        self.session = URLSession(configuration: cfg)
        comps.query = nil
    }

    private func makeRequest(path: String, method: String, jsonBody: [String: Any]? = nil) throws -> URLRequest {
        guard let url = URL(string: "\(baseUrl)\(path)") else {
            throw NSError(domain: "TailDesk", code: -2)
        }
        var req = URLRequest(url: url)
        req.httpMethod = method
        // 強制附加小寫 Origin 標頭
        req.setValue(originHeader, forHTTPHeaderField: "Origin")
        if let body = jsonBody {
            req.setValue("application/json", forHTTPHeaderField: "Content-Type")
            req.httpBody = try JSONSerialization.data(withJSONObject: body)
        }
        return req
    }

    func authenticateIfNeeded(token: String? = nil) async throws {
        guard !isTailscaleServe, let secret = token ?? extractedToken, !secret.isEmpty else { return }
        let req = try makeRequest(path: "/api/auth", method: "POST", jsonBody: ["token": secret])
        let (_, resp) = try await session.data(for: req)
        guard (resp as? HTTPURLResponse)?.statusCode == 200 else {
            throw NSError(domain: "TailDesk", code: 401, userInfo: [NSLocalizedDescriptionKey: "Token rejected"])
        }
    }

    func fetchStatus() async throws -> (platform: String, displayId: String, supportsHevc: Bool) {
        let req = try makeRequest(path: "/api/status", method: "GET")
        let (data, resp) = try await session.data(for: req)
        guard (resp as? HTTPURLResponse)?.statusCode == 200,
              let json = try JSONSerialization.jsonObject(with: data) as? [String: Any] else {
            throw NSError(domain: "TailDesk", code: 500)
        }
        let platform = (json["platform"] as? String) ?? "unknown"
        let displays = (json["displays"] as? [[String: Any]]) ?? []
        let primary = displays.first(where: { ($0["primary"] as? Bool) == true }) ?? displays.first
        let displayId = (primary?["id"] as? String) ?? ""
        let codecs = (json["codecs"] as? [String]) ?? []
        let hevc = codecs.contains(where: { $0.caseInsensitiveCompare("H265") == .orderedSame })
        return (platform, displayId, hevc)
    }

    func sendOffer(sdp: String, displayId: String, hevcLevel: UInt8, maxW: Int, maxH: Int) async throws -> (sessionId: String, answerSdp: String) {
        var body: [String: Any] = [
            "sdp": sdp,
            "displayID": displayId,
            "fps": 60,
            "audio": false,
            "showCursor": false,
            "maxBitrateMbps": 25,
            "maxWidth": (maxW / 2) * 2,
            "maxHeight": (maxH / 2) * 2
        ]
        if hevcLevel > 0 {
            body["preferredCodec"] = "H265"
            body["hevcLevel"] = Int(hevcLevel)
        } else {
            body["codec"] = "H264"
        }
        let req = try makeRequest(path: "/api/offer", method: "POST", jsonBody: body)
        let (data, resp) = try await session.data(for: req)
        guard (resp as? HTTPURLResponse)?.statusCode == 200,
              let json = try JSONSerialization.jsonObject(with: data) as? [String: Any],
              let sid = json["sessionID"] as? String,
              let ans = json["sdp"] as? String else {
            throw NSError(domain: "TailDesk", code: 502)
        }
        return (sid, ans)
    }

    func deleteSession(sessionId: String) {
        guard let req = try? makeRequest(path: "/api/sessions/\(sessionId)", method: "DELETE") else { return }
        session.dataTask(with: req).resume()
    }
}
