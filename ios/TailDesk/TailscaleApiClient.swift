import Foundation

/// Tailscale API 唯讀匯入：用使用者在 Admin console 建的 OAuth client
/// （只需要 `devices:core:read` scope）換短期 Bearer token，再列裝置。
/// Secret 和 token 絕對不寫 log、不進錯誤訊息；錯誤只回狀態碼。
/// 這是可選功能，預設關閉，沒有憑證就不會呼叫。
enum TailscaleApiClient {

    /// Ephemeral session：不落地 cookie/cache，也不跟 redirect
    /// （跟 Android 一致；redirect 會把 Authorization/secret 帶去別處）。
    private final class NoRedirectDelegate: NSObject, URLSessionTaskDelegate {
        func urlSession(
            _ session: URLSession,
            task: URLSessionTask,
            willPerformHTTPRedirection response: HTTPURLResponse,
            newRequest request: URLRequest,
            completionHandler: @escaping (URLRequest?) -> Void
        ) {
            completionHandler(nil)
        }
    }

    private static let session: URLSession = {
        let config = URLSessionConfiguration.ephemeral
        config.httpCookieAcceptPolicy = .never
        config.httpShouldSetCookies = false
        config.requestCachePolicy = .reloadIgnoringLocalCacheData
        return URLSession(configuration: config, delegate: NoRedirectDelegate(), delegateQueue: nil)
    }()

    struct ApiError: Error {
        let status: Int
    }

    static func fetchDevices(clientId: String, clientSecret: String) async throws -> [Discovery.ApiDevice] {
        let token = try await exchangeToken(clientId: clientId, clientSecret: clientSecret)
        guard let url = URL(string: "https://api.tailscale.com/api/v2/tailnet/-/devices") else {
            throw ApiError(status: 0)
        }
        var req = URLRequest(url: url)
        req.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization")
        req.timeoutInterval = 10
        let (data, resp) = try await session.data(for: req)
        guard let http = resp as? HTTPURLResponse else { throw ApiError(status: 0) }
        guard http.statusCode == 200 else { throw ApiError(status: http.statusCode) }
        return parseDevices(data)
    }

    private static func exchangeToken(clientId: String, clientSecret: String) async throws -> String {
        guard let url = URL(string: "https://api.tailscale.com/api/v2/oauth/token") else {
            throw ApiError(status: 0)
        }
        var req = URLRequest(url: url)
        req.httpMethod = "POST"
        req.setValue("application/x-www-form-urlencoded", forHTTPHeaderField: "Content-Type")
        req.timeoutInterval = 10
        // 最小權限：就算使用者多勾了別的 scope，token 也只有唯讀
        let fields: [(String, String)] = [
            ("grant_type", "client_credentials"),
            ("client_id", clientId),
            ("client_secret", clientSecret),
            ("scope", "devices:core:read"),
        ]
        var allowed = CharacterSet.alphanumerics
        allowed.insert(charactersIn: "-._~")
        req.httpBody = fields
            .map { key, value in
                let encoded = value.addingPercentEncoding(withAllowedCharacters: allowed) ?? ""
                return "\(key)=\(encoded)"
            }
            .joined(separator: "&")
            .data(using: .utf8)
        let (data, resp) = try await session.data(for: req)
        guard let http = resp as? HTTPURLResponse else { throw ApiError(status: 0) }
        guard http.statusCode == 200 else { throw ApiError(status: http.statusCode) }
        let json = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any]
        guard let token = json?["access_token"] as? String, !token.isEmpty else {
            throw ApiError(status: http.statusCode)
        }
        return token
    }

    /// 解析 devices 回應；欄位缺失用預設，不要一台壞掉整份失敗
    static func parseDevices(_ data: Data) -> [Discovery.ApiDevice] {
        guard let json = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any],
              let devices = json["devices"] as? [[String: Any]]
        else { return [] }
        return devices.map { d in
            Discovery.ApiDevice(
                name: (d["name"] as? String) ?? "",
                hostname: (d["hostname"] as? String) ?? "",
                os: (d["os"] as? String) ?? "",
                connectedToControl: (d["connectedToControl"] as? Bool) ?? false
            )
        }
    }
}
