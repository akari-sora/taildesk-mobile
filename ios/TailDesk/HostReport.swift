import Foundation

/// 主機在 `/api/status` 和錯誤內文裡說了什麼，App 要怎麼反應：權限、拒絕的理由、版本提醒。
/// 跟 Android 的 SessionLogic.kt 同一套規則。
enum HostReport {
    enum Access: Equatable {
        case control
        /// Mac 沒有給「輔助使用」：看得到，滑鼠和鍵盤沒有作用
        case viewOnly
        /// Mac 沒有給「螢幕錄製」：連上了也沒有畫面
        case nothingToSee
    }

    static let maxWords = 200

    /// 只有 macOS 有這兩種權限；Windows 和 Linux 的欄位寫什麼都當成可以
    static func access(platform: String, screenRecording: Bool, accessibility: Bool) -> Access {
        let isMac = platform.trimmingCharacters(in: .whitespaces).caseInsensitiveCompare("macos") == .orderedSame
        guard isMac else {
            return .control
        }
        if !screenRecording {
            return .nothingToSee
        }
        return accessibility ? .control : .viewOnly
    }

    /// 主機的 `error` 是英文的一句話。整成一行、不要太長；沒有內容是 nil
    static func words(_ error: String?) -> String? {
        let line = (error ?? "").split(whereSeparator: { $0.isWhitespace }).joined(separator: " ")
        if line.isEmpty {
            return nil
        }
        return line.count > maxWords ? line.prefix(maxWords - 1) + "…" : line
    }

    /// `warned` 是已經提醒過的版本（見 `remember`）
    static func versionNotice(_ version: String, warned: [String]) -> UserNotice? {
        warned.contains(bare(version)) ? nil : SessionPolicy.hostVersionNotice(version)
    }

    static func remember(_ version: String, warned: [String]) -> [String] {
        let name = bare(version)
        return name.isEmpty || warned.contains(name) ? warned : warned + [name]
    }

    private static func bare(_ version: String) -> String {
        let trimmed = version.trimmingCharacters(in: .whitespaces)
        return trimmed.hasPrefix("v") || trimmed.hasPrefix("V") ? String(trimmed.dropFirst()) : trimmed
    }
}

/// The last status for this connection. The UI receives a host update both
/// when a connection starts and when the authenticated status arrives.
struct SessionHost {
    var platform = "unknown"
    var name = ""
    var statusUrl = ""
    var lan: [Discovery.LanInterface] = []
    var wakeablePeers: [Discovery.WakeablePeer] = []

    var canSave: Bool { !statusUrl.isEmpty || !name.isEmpty }

    mutating func beginConnection() {
        self = SessionHost()
    }
}
