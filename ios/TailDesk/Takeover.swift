import Foundation

/// 重連之前看看是不是被另一台裝置接管了。跟 Android 的 Takeover.kt 同一套規則。
///
/// 2.3.0 起的主機只留最後連進來的那台裝置：先送 `session-replaced` 再關掉其他的。它送完馬上關線，
/// 那句話可能沒到，這邊就只看到斷線。這時自己重連會把對方踢掉，對方又踢回來，永遠不停。
/// 所以每次重連前比對 `/api/status` 的 `sessions[].id`：自己的不見了、又有別人的，就是被接管。
struct Takeover {
    /// 這次連線期間主機給過的編號。舊的可能還沒從主機上消失，所以全部留著
    private var own: Set<String> = []
    private var current: String?
    /// 有一個 offer 送出去了但沒收到回應：主機上可能多了一個編號不明、但其實是自己的工作階段
    private var unanswered = false

    init() {}

    mutating func offering() {
        unanswered = true
    }

    /// 主機明確拒絕了，沒有建立工作階段
    mutating func refused() {
        unanswered = false
    }

    mutating func answered(_ sessionId: String) {
        own.insert(sessionId)
        current = sessionId
        unanswered = false
    }

    /// `listed` 是 `/api/status` 列出的全部工作階段
    mutating func tookOver(hostVersion: String, listed: [String]) -> Bool {
        guard let mine = current, Takeover.replacesOtherViewers(hostVersion) else { return false }
        if unanswered {
            // 分不出是誰的，寧可當成自己的：猜錯頂多多搶一次，下一次就看得出來
            own.formUnion(listed)
            unanswered = false
            return false
        }
        return !listed.contains(mine) && listed.contains(where: { !own.contains($0) })
    }

    /// 2.3.0 起主機只留一台裝置；更早的讓好幾台一起看，那裡有別人不代表被接管。看不懂的版本當成舊的
    static func replacesOtherViewers(_ version: String) -> Bool {
        var text = version.trimmingCharacters(in: .whitespaces)
        if text.hasPrefix("v") || text.hasPrefix("V") {
            text.removeFirst()
        }
        let parts = text.split(separator: ".", omittingEmptySubsequences: false)
        guard let first = parts.first, let major = Int(first) else { return false }
        let minor = parts.count > 1 ? Int(parts[1].prefix(while: { $0.isASCII && $0.isNumber })) ?? 0 : 0
        return major > 2 || (major == 2 && minor >= 3)
    }
}
