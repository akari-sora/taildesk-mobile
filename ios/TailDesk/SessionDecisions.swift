import CoreGraphics
import Foundation

// 這個檔案只放「遇到什麼事、下一步做什麼」的判斷，不碰 UIKit、不碰網路、也不呼叫 C 函式，
// 所以可以直接編進測試（ios/TailDeskTests/SessionDecisionsTests.swift）。
// 實際動手的是 SessionController。

/// Rust 核心回報的事件。數字是 `include/taildesk_ffi.h` 的 TR_EVENT_*，兩邊要一致。
enum CoreEvent: Equatable {
    /// -1：引擎錯誤，工作階段已經結束
    case error(String)
    /// 1：連上了，或斷線後在寬限時間內恢復
    case connected
    /// 2：主機沒有回應（2 秒沒有封包，或 ICE 回報斷線），可能自己恢復，工作階段還在
    case disconnected
    /// 3：游標形狀（CSS 游標名稱）
    case cursorShape(String)
    /// 4：主機的螢幕配置變了
    case displayChanged
    /// 5、6：Ctrl+Alt+Del 有沒有送成
    case sasResult(ok: Bool)
    /// 7：連線沒了，工作階段已經結束
    case connectionLost
    /// 7，detail 是 "no-answer"：回到前景時問了一次，主機沒有回應
    case lostOnReturn
    /// 8：有字元送不出去（主機是 Linux）。數量讀不懂時是 0
    case textNotSent(count: Int)
    /// 9：畫面大小
    case videoSize(width: Int, height: Int)
    /// 10：主機有沒有把游標畫進畫面
    case cursorEmbedded(Bool)
    /// 14：另一台裝置接管了，主機馬上會關掉這一個
    case takenOver
    /// 15：控制方向反過來了，換主機那台在控制
    case directionSwitched
    /// 不認得的數字，或 detail 讀不懂
    case unknown(kind: Int32)

    static func parse(kind: Int32, detail: String) -> CoreEvent {
        switch kind {
        case -1:
            return .error(detail)
        case 1:
            return .connected
        case 2:
            return .disconnected
        case 3:
            return .cursorShape(detail.isEmpty ? "default" : detail)
        case 4:
            return .displayChanged
        case 5:
            return .sasResult(ok: true)
        case 6:
            return .sasResult(ok: false)
        case 7:
            return detail == "no-answer" ? .lostOnReturn : .connectionLost
        case 8:
            let count = Int(detail.trimmingCharacters(in: .whitespaces)) ?? 0
            return .textNotSent(count: max(0, count))
        case 9:
            guard let size = parseVideoSize(detail) else { return .unknown(kind: kind) }
            return .videoSize(width: size.width, height: size.height)
        case 10:
            return .cursorEmbedded(detail == "1")
        case 14:
            return .takenOver
        case 15:
            return .directionSwitched
        default:
            return .unknown(kind: kind)
        }
    }

    /// "寬x高"，兩個都要是正整數
    static func parseVideoSize(_ detail: String) -> (width: Int, height: Int)? {
        let parts = detail.split(separator: "x", omittingEmptySubsequences: false)
        guard parts.count == 2, let w = Int(parts[0]), let h = Int(parts[1]), w > 0, h > 0 else {
            return nil
        }
        return (w, h)
    }
}

/// 一則要翻譯的訊息：字串表（Localizable.strings）裡的鍵，加上要填進去的參數。
/// 這個檔案只決定「要說哪一句」，不放任何語言的文字；真正的文字由 App 那邊的 `L10n.swift` 去查。
/// 這樣單元測試不用帶字串表，結果也不會跟著裝置語言變。
struct LocalizedMessage: Equatable {
    enum Argument: Equatable {
        /// 原樣填進去的文字（數字先轉成字串，字串表裡一律用 %@）
        case text(String)
        /// 另一則要先翻好再填進去的訊息
        indirect case message(LocalizedMessage)
    }

    let key: String
    let args: [Argument]

    init(key: String, args: [Argument] = []) {
        self.key = key
        self.args = args
    }

    /// 只有文字參數時的簡寫
    init(_ key: String, _ texts: String...) {
        self.key = key
        self.args = texts.map { Argument.text($0) }
    }
}

/// 第一次連線就失敗時，「連線失敗」後面要接的原因
enum ConnectFailureReason: Equatable {
    /// 沒有更多可以說的
    case unspecified
    /// 連不到主機
    case unreachable
    /// 主機的回應讀不懂
    case badResponse
    /// 主機回了 200 以外的狀態
    case httpStatus(Int)
    /// `tr_session_start_ios` 的回傳值不是 0
    case startFailed(code: Int32)
    /// 啟動之後一直沒有連上
    case timeout
    /// 核心回報的錯誤訊息，原樣顯示，不翻譯
    case engine(String)
    /// 還沒看到畫面連線就中斷了
    case lostBeforePicture

    /// 接在「連線失敗：」後面的那一段；nil 表示只顯示「連線失敗」
    var detail: LocalizedMessage.Argument? {
        switch self {
        case .unspecified:
            return nil
        case .unreachable:
            return LocalizedMessage.Argument.message(LocalizedMessage("fail_unreachable"))
        case .badResponse:
            return LocalizedMessage.Argument.message(LocalizedMessage("fail_bad_response"))
        case .httpStatus(let status):
            return LocalizedMessage.Argument.message(LocalizedMessage("fail_http_status", String(status)))
        case .startFailed(let code):
            return LocalizedMessage.Argument.message(LocalizedMessage("fail_start_failed", String(code)))
        case .timeout:
            return LocalizedMessage.Argument.message(LocalizedMessage("fail_timeout"))
        case .engine(let message):
            if message.isEmpty {
                return nil
            }
            return LocalizedMessage.Argument.text(message)
        case .lostBeforePicture:
            return LocalizedMessage.Argument.message(LocalizedMessage("fail_lost_before_picture"))
        }
    }
}

/// 給使用者看的訊息
enum UserNotice: Equatable {
    case invalidAddress
    case tokenRequired
    case forbidden
    case displayNotFound
    case reverseControl
    case hostBusy
    case rejected(status: Int)
    /// 主機自己說的理由，原樣顯示
    case hostSaid(String)
    case hostPermissionsMissing
    case noDisplay
    case cannotDecode
    case gaveUpReconnecting
    case videoBlocked
    case takenOver
    case directionSwitched
    case connectFailed(ConnectFailureReason)
    case noLocalInterface(tailscale: Bool)
    case textNotSent(count: Int)
    case sasSent
    case sasFailed
    case viewOnly
    case hevcFallback
    case untestedHostVersion(String)
    case protocolCheckedHostVersion(String)

    /// 這則訊息在字串表裡的鍵和參數。畫面上的文字是 `text`（在 App 的 `L10n.swift`）。
    var message: LocalizedMessage {
        switch self {
        case .invalidAddress:
            return LocalizedMessage("end_invalid_address")
        case .tokenRequired:
            return LocalizedMessage("end_need_token")
        case .forbidden:
            return LocalizedMessage("end_forbidden")
        case .displayNotFound:
            return LocalizedMessage("end_display_not_found")
        case .reverseControl:
            return LocalizedMessage("end_reverse_control")
        case .hostBusy:
            return LocalizedMessage("end_host_busy")
        case .rejected(let status):
            return LocalizedMessage("end_host_refused", String(status))
        case .hostSaid(let words):
            return LocalizedMessage("end_host_said", words)
        case .hostPermissionsMissing:
            return LocalizedMessage("end_host_not_ready")
        case .noDisplay:
            return LocalizedMessage("end_no_display")
        case .cannotDecode:
            return LocalizedMessage("end_cannot_decode")
        case .gaveUpReconnecting:
            return LocalizedMessage("end_gave_up")
        case .videoBlocked:
            return LocalizedMessage("end_video_blocked")
        case .takenOver:
            return LocalizedMessage("end_taken_over")
        case .directionSwitched:
            return LocalizedMessage("end_direction_switched")
        case .connectFailed(let reason):
            if let detail = reason.detail {
                return LocalizedMessage(key: "end_connect_failed_detail", args: [detail])
            }
            return LocalizedMessage("end_connect_failed")
        case .noLocalInterface(let tailscale):
            return tailscale
                ? LocalizedMessage("end_no_tailscale_address")
                : LocalizedMessage("end_no_local_address")
        case .textNotSent(let count):
            return count > 0
                ? LocalizedMessage("notice_text_not_typed", String(count))
                : LocalizedMessage("notice_text_not_typed_some")
        case .sasSent:
            return LocalizedMessage("notice_sas_sent")
        case .sasFailed:
            return LocalizedMessage("notice_sas_failed")
        case .viewOnly:
            return LocalizedMessage("notice_view_only")
        case .hevcFallback:
            return LocalizedMessage("notice_fallback_h264")
        case .untestedHostVersion(let version):
            return LocalizedMessage("notice_unverified_host", version)
        case .protocolCheckedHostVersion(let version):
            return LocalizedMessage("notice_protocol_checked_host", version)
        }
    }
}

/// 一次連線嘗試、或一個進行中的工作階段，為什麼沒了
enum AttemptFailure: Equatable {
    case invalidAddress
    /// 主機回了 200 以外的狀態；code 是錯誤內文的 `code` 欄位，hostWords 是主機說的理由（只給使用者看）
    case http(status: Int, code: String?, hostWords: String? = nil)
    /// 連不到主機、逾時
    case network
    /// 回了 200 但內容讀不懂
    case badResponse
    /// `/api/status` 說 Mac 主機沒有螢幕錄製的權限
    case hostNotReady
    case noDisplay
    /// `tr_session_prepare` 沒有給 handle 或 offer（多半是沒有可用的網路介面）
    case prepareFailed(tailscaleRequired: Bool)
    /// `tr_session_start_ios` 的回傳值不是 0
    case startFailed(code: Int32)
    /// 啟動之後一直沒有連上
    case connectTimeout
    /// 事件 -1
    case engineError(String)
    /// 事件 7
    case connectionLost
    case lostOnReturn
    /// 事件 14，或重連前從 `/api/status` 看出來的（見 `Takeover`）
    case takenOver
    /// 事件 15
    case directionSwitched
}

/// 連線嘗試失敗、或工作階段結束之後要做什麼
enum NextStep: Equatable {
    /// 等 `afterMs` 毫秒之後做第 `attempt` 次重連（從 0 算）
    case retry(afterMs: Int64, attempt: UInt32)
    /// 螢幕不見了：馬上重讀 `/api/status` 再試一次，不算進重連次數
    case retryNowAfterStatusRefresh
    /// 回到輸入權杖
    case askForToken(UserNotice)
    /// 停下來，把訊息給使用者
    case stop(UserNotice)
}

/// 判斷下一步時要看的現況
struct SessionSituation: Equatable {
    /// Direct 模式（http://）。Serve 模式（https://）是 false
    var isDirectMode: Bool
    /// 按下連線之後有沒有成功解出過畫面。有的話失敗才會自動重連
    var everEstablished: Bool
    /// 上一次成功之後已經排過幾次重連
    var reconnectAttempt: UInt32
    /// 「螢幕不見了就重讀 status 再試」這一次機會用掉了沒
    var displayRetryUsed: Bool
    /// 連續幾個工作階段的影像（UDP）從頭到尾沒連上，包括剛結束的這一個（見 `LinkCount`）
    var sessionsThatNeverCameUp = 0
}

/// 數連續幾個工作階段的影像從頭到尾沒連上。主機的 HTTP 有回應、影像連兩次都連不上，就是 UDP 被擋了
struct LinkCount: Equatable {
    private(set) var neverCameUp = 0

    mutating func ended(cameUp: Bool) {
        neverCameUp = cameUp ? 0 : neverCameUp + 1
    }

    /// 連主機都連不到：是網路的問題，重新算
    mutating func hostUnreachable() {
        neverCameUp = 0
    }
}

/// 解碼失敗之後要做什麼
enum DecodeFailureStep: Equatable {
    /// DELETE 這個工作階段，改用 H.264 重新 offer。整個連線只做一次
    case fallbackToH264
    /// 留在原地，跟主機要一張關鍵幀
    case requestKeyframe
    case stop(UserNotice)
}

/// 核心的事件對應到哪一種處理
enum EventEffect: Equatable {
    case showConnected
    case showUnstable
    /// 工作階段已經結束，要收掉並決定要不要重連
    case sessionEnded(AttemptFailure)
    case setCursorShape(String)
    case setCursorEmbedded(Bool)
    case setVideoSize(width: Int, height: Int)
    case refreshHostStatus
    case notify(UserNotice)
    case ignore
}

/// 主機的螢幕配置變了、重讀 status 之後要做什麼
enum DisplayChangeStep: Equatable {
    case keepSession
    /// 正在看的螢幕不見了：關掉這個工作階段，用新的主螢幕重新 offer
    case reoffer
}

struct SessionPolicy {
    /// 第 attempt 次重連（從 0 算）之前要等幾毫秒；負數代表不要再試。
    /// App 裡接的是 `tr_reconnect_delay_ms`，測試裡換成假的。
    typealias ReconnectDelay = (_ attempt: UInt32, _ isDirectMode: Bool) -> Int64

    let reconnectDelayMs: ReconnectDelay

    /// 還沒解出任何畫面時，連續解碼失敗幾次就放棄。自己取的值，沒有在裝置上量過
    static let maxDecodeFailuresWithoutPicture = 3

    /// 真 host 實測過的主機版本
    static let verifiedHostVersion = "2.1.0"

    /// Protocol 已逐項查核到的版本，尚未對真 host 實測，不要當成已驗證
    static let protocolCheckedHostVersion = "2.4.0"

    /// 已知的版本：實測過的 + protocol 查核過的（後者跳較輕的一次性提醒）
    static let knownHostVersions: Set<String> = ["2.1.0", "2.2.0", "2.3.0", "2.3.1", "2.3.2", "2.4.0"]

    /// 規格 5.2 的 fps 只能是 30、60、90、120；這裡固定要 60
    static let offerFps = 60

    // MARK: 事件

    func effect(of event: CoreEvent) -> EventEffect {
        switch event {
        case .connected:
            return .showConnected
        case .disconnected:
            return .showUnstable
        case .error(let message):
            return .sessionEnded(.engineError(message))
        case .connectionLost:
            return .sessionEnded(.connectionLost)
        case .lostOnReturn:
            return .sessionEnded(.lostOnReturn)
        case .takenOver:
            return .sessionEnded(.takenOver)
        case .directionSwitched:
            return .sessionEnded(.directionSwitched)
        case .cursorShape(let name):
            return .setCursorShape(name)
        case .cursorEmbedded(let embedded):
            return .setCursorEmbedded(embedded)
        case .videoSize(let width, let height):
            return .setVideoSize(width: width, height: height)
        case .displayChanged:
            return .refreshHostStatus
        case .sasResult(let ok):
            return .notify(ok ? .sasSent : .sasFailed)
        case .textNotSent(let count):
            return .notify(.textNotSent(count: count))
        case .unknown:
            return .ignore
        }
    }

    // MARK: 失敗之後

    func nextStep(after failure: AttemptFailure, situation: SessionSituation) -> NextStep {
        switch failure {
        case .invalidAddress:
            return .stop(.invalidAddress)
        case .hostNotReady:
            return .stop(.hostPermissionsMissing)
        case .noDisplay:
            return .stop(.noDisplay)
        case .takenOver:
            // 自己連回去會把對方踢掉，要使用者決定
            return .stop(.takenOver)
        case .directionSwitched:
            return .stop(.directionSwitched)
        case .http(let status, let code, let hostWords):
            let said = hostWords.map { UserNotice.hostSaid($0) }
            switch status {
            case 401:
                // 不自動重試錯的權杖（規格 4.2）
                return .askForToken(.tokenRequired)
            case 403:
                return .stop(said ?? .forbidden)
            case 404:
                return situation.displayRetryUsed ? .stop(.displayNotFound) : .retryNowAfterStatusRefresh
            case 409:
                return .stop(code == "reverse-control" ? .reverseControl : said ?? .hostBusy)
            case 429:
                return .stop(said ?? .hostBusy)
            case 400..<500:
                return .stop(said ?? .rejected(status: status))
            default:
                return transientStep(failure, situation)
            }
        case .lostOnReturn:
            // 使用者人在這裡，離開期間斷的：不等，從第 1 次算
            return .retry(afterMs: 0, attempt: 0)
        case .connectTimeout, .connectionLost:
            switch situation.sessionsThatNeverCameUp {
            case 0:
                return transientStep(failure, situation)
            case 1:
                return retryStep(situation)
            default:
                return .stop(.videoBlocked)
            }
        case .network, .badResponse, .prepareFailed, .startFailed, .engineError:
            return transientStep(failure, situation)
        }
    }

    /// 可能自己好起來的失敗：成功過就照排程重連，第一次就失敗則直接告訴使用者
    private func transientStep(_ failure: AttemptFailure, _ situation: SessionSituation) -> NextStep {
        guard situation.everEstablished else {
            return .stop(firstAttemptNotice(failure))
        }
        return retryStep(situation)
    }

    private func retryStep(_ situation: SessionSituation) -> NextStep {
        let delay = reconnectDelayMs(situation.reconnectAttempt, situation.isDirectMode)
        if delay < 0 {
            return .stop(.gaveUpReconnecting)
        }
        return .retry(afterMs: delay, attempt: situation.reconnectAttempt)
    }

    private func firstAttemptNotice(_ failure: AttemptFailure) -> UserNotice {
        switch failure {
        case .prepareFailed(let tailscaleRequired):
            return .noLocalInterface(tailscale: tailscaleRequired)
        case .network:
            return .connectFailed(.unreachable)
        case .badResponse:
            return .connectFailed(.badResponse)
        case .http(let status, _, let hostWords):
            return hostWords.map { .hostSaid($0) } ?? .connectFailed(.httpStatus(status))
        case .startFailed(let code):
            return .connectFailed(.startFailed(code: code))
        case .connectTimeout:
            return .connectFailed(.timeout)
        case .engineError(let message):
            return .connectFailed(.engine(message))
        case .connectionLost, .lostOnReturn:
            return .connectFailed(.lostBeforePicture)
        case .invalidAddress, .hostNotReady, .noDisplay, .takenOver, .directionSwitched:
            return .connectFailed(.unspecified)
        }
    }

    // MARK: 解碼失敗

    /// - Parameters:
    ///   - isHevc: 解不出來的那一張是不是 HEVC
    ///   - hevcFallbackUsed: 這次連線是不是已經退過一次 H.264
    ///   - failuresWithoutPicture: 這個工作階段還沒解出任何畫面，到這一次為止失敗了幾次
    func stepAfterDecodeFailure(isHevc: Bool, hevcFallbackUsed: Bool, failuresWithoutPicture: Int) -> DecodeFailureStep {
        if isHevc && !hevcFallbackUsed {
            return .fallbackToH264
        }
        if failuresWithoutPicture >= SessionPolicy.maxDecodeFailuresWithoutPicture {
            return .stop(.cannotDecode)
        }
        return .requestKeyframe
    }

    // MARK: 螢幕配置變了

    func stepAfterDisplayChange(currentDisplayId: String, availableDisplayIds: [String]) -> DisplayChangeStep {
        // 主機沒有回報任何螢幕時不動：下一次重連自然會處理
        if availableDisplayIds.isEmpty || availableDisplayIds.contains(currentDisplayId) {
            return .keepSession
        }
        return .reoffer
    }

    // MARK: 主機

    /// 跟 Rust 那邊 `HostPlatform::from_status` 同一個規則：去掉前後空白、不分大小寫
    static func isWindowsHost(platform: String) -> Bool {
        platform.trimmingCharacters(in: .whitespaces).caseInsensitiveCompare("windows") == .orderedSame
    }

    static func hostVersionNotice(_ version: String) -> UserNotice? {
        let trimmed = version.trimmingCharacters(in: .whitespaces)
        let bare = trimmed.hasPrefix("v") || trimmed.hasPrefix("V") ? String(trimmed.dropFirst()) : trimmed
        if trimmed.isEmpty || bare == verifiedHostVersion {
            return nil
        }
        if knownHostVersions.contains(bare) {
            return .protocolCheckedHostVersion(trimmed)
        }
        return .untestedHostVersion(trimmed)
    }

    // MARK: 編碼格式和大小

    /// HEVC Main tier 各 level 的上限（ITU-T H.265 表 A.8、A.9）：一張畫面的亮度取樣數、每秒亮度取樣數。
    /// 只列到 5.1；規格 5.2 的合法值還有更高的，這裡不用。
    private static let hevcLevels: [(id: UInt8, maxLumaPs: Int, maxLumaSr: Int)] = [
        (93, 983_040, 33_177_600),      // 3.1
        (120, 2_228_224, 66_846_720),   // 4
        (123, 2_228_224, 133_693_440),  // 4.1
        (150, 8_912_896, 267_386_880),  // 5
        (153, 8_912_896, 534_773_760)   // 5.1
    ]

    /// 給 `tr_session_prepare` 和 offer 的 `hevcLevel` 用的同一個值；0 代表只用 H.264。
    ///
    /// 取「裝得下要求的寬、高、fps」的最低 level，最高到 5.1。這是照要求的畫面大小推的，
    /// 不是問出來的解碼器能力（iOS 沒有查最高 level 的 API），沒有在裝置上驗證過。
    static func hevcLevelId(
        hostSupportsHevc: Bool,
        deviceHasHardwareHevc: Bool,
        forceH264: Bool,
        width: Int,
        height: Int,
        fps: Int
    ) -> UInt8 {
        guard hostSupportsHevc, deviceHasHardwareHevc, !forceH264, width > 0, height > 0, fps > 0 else {
            return 0
        }
        let pixels = width * height
        let pixelsPerSecond = pixels * fps
        for level in hevcLevels where pixels <= level.maxLumaPs && pixelsPerSecond <= level.maxLumaSr {
            return level.id
        }
        return hevcLevels[hevcLevels.count - 1].id
    }

    /// offer 的 maxWidth、maxHeight：螢幕的實體像素，長邊當寬（遠端桌面多半是橫的），
    /// 夾在主機接受的 320 到 16384 之間，取偶數。
    static func offerPixelSize(nativeWidth: Int, nativeHeight: Int) -> (width: Int, height: Int) {
        func fit(_ value: Int) -> Int {
            (min(16384, max(320, value)) / 2) * 2
        }
        return (fit(max(nativeWidth, nativeHeight)), fit(min(nativeWidth, nativeHeight)))
    }
}

/// 觸控板式游標的座標。游標位置是相對於「影像畫面」的比例（0 到 1），不是相對於 View。
enum TrackpadCursor {
    /// 手指一次移動的距離（點）換成放大倍率。數值是原本就有的
    static func gain(distance: CGFloat) -> CGFloat {
        min(2.6, 1.0 + distance / 16.0)
    }

    /// 手指移動 (dx, dy) 點之後的游標位置。`pictureSize` 是畫面在 View 裡佔的大小（點）；
    /// 還不知道畫面大小時傳整個 View 的大小。
    /// `speed` 是設定裡的指標速度倍率（慢 0.7、標準 1.0、快 1.4），不合理的值當成 1。
    static func advance(
        _ cursor: CGPoint,
        dx: CGFloat,
        dy: CGFloat,
        pictureSize: CGSize,
        speed: CGFloat = 1.0
    ) -> CGPoint {
        guard pictureSize.width > 0, pictureSize.height > 0, dx.isFinite, dy.isFinite else {
            return cursor
        }
        let factor: CGFloat = (speed.isFinite && speed > 0) ? speed : 1.0
        let g = gain(distance: hypot(dx, dy)) * factor
        return CGPoint(
            x: min(1.0, max(0.0, cursor.x + (dx * g) / pictureSize.width)),
            y: min(1.0, max(0.0, cursor.y + (dy * g) / pictureSize.height))
        )
    }

    /// 游標在 View 上要畫在哪裡
    static func position(of cursor: CGPoint, in pictureRect: CGRect) -> CGPoint {
        CGPoint(
            x: pictureRect.minX + cursor.x * pictureRect.width,
            y: pictureRect.minY + cursor.y * pictureRect.height
        )
    }
}

/// 手勢的門檻和時間，數值跟 Android（RemoteSessionView.kt）一致：單位是點（≈ dp），時間是秒。
/// 輕點看距按下點的總位移有沒有超過 `touchSlop`，手指微抖不會擋住長按。
enum GestureTiming {
    /// 系統觸控門檻的近似值（Android scaledTouchSlop 約 8 dp）
    static let touchSlop: CGFloat = 8
    /// 單指按住這麼久就按下左鍵（計時器到就按，不等移動事件）
    static let longPress: TimeInterval = 0.35
    /// 輕點放開後這麼久內再按下，算雙擊（第二下移動就是拖曳）；雙指雙擊重置縮放也用這個窗
    static let doubleTapWindow: TimeInterval = 0.30
    /// 雙指／三指輕點的時間上限：按住超過就不算輕點（不送右鍵／中鍵）
    static let multiTapMaxDuration: TimeInterval = 0.40

    /// 這一次按下是不是緊接在上一次輕點之後（窗內、位置接近），移動就進拖曳
    static func isDoubleTapCandidate(elapsed: TimeInterval, distance: CGFloat) -> Bool {
        elapsed > 0 && elapsed <= doubleTapWindow && distance <= touchSlop * 2
    }

    /// 雙指／三指放開時還算不算輕點
    static func isMultiTap(duration: TimeInterval) -> Bool {
        duration >= 0 && duration <= multiTapMaxDuration
    }

    /// 放大時連續兩次雙指輕點：第二次是不是在窗內（重置縮放，不送右鍵）
    static func isSecondMultiTap(elapsedSinceLast: TimeInterval) -> Bool {
        elapsedSinceLast > 0 && elapsedSinceLast <= doubleTapWindow
    }
}

/// 雙指這次觸控鎖定的模式。指距變化和中心位移哪個先超過門檻就鎖定哪個，
/// 這次觸控不再切換，免得縮放時誤捲動、捲動時誤縮放。
enum TwoFingerMode: Equatable {
    case undecided
    case scroll
    case pinch

    /// 還沒鎖定時看目前的累積量決定；已經鎖定的由呼叫端自己留著，不再呼叫這個。
    /// 慢速 pinch 時中心也會慢慢漂過捲動門檻，所以兩個都超過時比「超過門檻的倍數」，
    /// 指距贏了就鎖 pinch，不會被先漂過線的中心誤鎖成捲動。
    static func decide(spanDelta: CGFloat, centerDelta: CGFloat) -> TwoFingerMode {
        let slop = GestureTiming.touchSlop
        let spanThreshold = slop * 1.5
        if spanDelta > spanThreshold && spanDelta / spanThreshold >= centerDelta / slop {
            return .pinch
        }
        if centerDelta > slop {
            return .scroll
        }
        return .undecided
    }
}

/// 畫面縮放和平移。`scale` 是 1 到 4 倍；`pan` 是放大後畫面中心相對
/// 「沒縮放時的畫面矩形」（等比例置中那一塊）中心的偏移，單位是點。
/// 所有計算都以沒縮放的畫面矩形為基準，呼叫端把算出的矩形套到影像圖層上。
struct ZoomPan: Equatable {
    var scale: CGFloat = 1
    var pan: CGPoint = .zero

    static let minScale: CGFloat = 1
    static let maxScale: CGFloat = 4
    /// 倍率低於這個就吸附回 1 並置中歸位
    static let snapScale: CGFloat = 1.05
    /// 放大跟隨游標的邊距下限（點）；實際邊距取這個與可視寬高 12% 的較大者
    static let followMargin: CGFloat = 56
    static let followMarginFraction: CGFloat = 0.12

    var isZoomed: Bool { scale > Self.minScale }

    /// 夾住倍率和平移：放大後畫面要蓋住原本的畫面矩形，不可拖出露出大片黑邊。
    /// View 尺寸變（旋轉）時用新的矩形再夾一次，倍率保留。
    /// `snap` 是倍率接近 1 時吸附歸位，只能在手勢結束時做：pinch 進行中每個取樣都
    /// snap 的話，從 1 倍慢慢放大時每一步不到 5% 的增量會被吃掉，永遠長不大。
    func clamped(baseRect: CGRect, snap: Bool = true) -> ZoomPan {
        guard scale.isFinite else { return ZoomPan() }
        if snap && scale < Self.snapScale {
            return ZoomPan()
        }
        let clampedScale = min(Self.maxScale, max(Self.minScale, scale))
        // 還不知道畫面矩形（View 還沒排版）時先留著倍率和平移，不要清掉縮放
        guard baseRect.width > 0, baseRect.height > 0 else {
            return ZoomPan(scale: clampedScale, pan: pan)
        }
        let maxPanX = max(0, (baseRect.width * clampedScale - baseRect.width) / 2)
        let maxPanY = max(0, (baseRect.height * clampedScale - baseRect.height) / 2)
        return ZoomPan(
            scale: clampedScale,
            pan: CGPoint(
                x: min(maxPanX, max(-maxPanX, pan.x.isFinite ? pan.x : 0)),
                y: min(maxPanY, max(-maxPanY, pan.y.isFinite ? pan.y : 0))
            )
        )
    }

    /// 放大後畫面在 View 裡佔的矩形（可以超出 View 邊界，靠裁切處理）
    func zoomedRect(baseRect: CGRect) -> CGRect {
        let width = baseRect.width * scale
        let height = baseRect.height * scale
        return CGRect(
            x: baseRect.midX + pan.x - width / 2,
            y: baseRect.midY + pan.y - height / 2,
            width: width,
            height: height
        )
    }

    /// 雙指捏合的一個取樣：倍率乘上指距比，以雙指中心為錨點——
    /// 上一個中心下的畫面內容，縮放後要落在新的中心下，中心移動同時就是平移。
    /// 手勢進行中不做 snap 歸位（見 `clamped(baseRect:snap:)`），小步增量才累積得起來；
    /// 抬指結束時呼叫端再用 `clamped(baseRect:)` 吸附。
    func pinched(
        spanRatio: CGFloat,
        fromCenter: CGPoint,
        toCenter: CGPoint,
        baseRect: CGRect
    ) -> ZoomPan {
        guard spanRatio.isFinite, spanRatio > 0, baseRect.width > 0, baseRect.height > 0 else {
            return clamped(baseRect: baseRect, snap: false)
        }
        let current = zoomedRect(baseRect: baseRect)
        guard current.width > 0, current.height > 0 else {
            return clamped(baseRect: baseRect, snap: false)
        }
        // 錨點在畫面裡的比例位置，縮放前後不變
        let fx = (fromCenter.x - current.minX) / current.width
        let fy = (fromCenter.y - current.minY) / current.height
        let newScale = min(Self.maxScale, max(Self.minScale, scale * spanRatio))
        let newWidth = baseRect.width * newScale
        let newHeight = baseRect.height * newScale
        let next = ZoomPan(
            scale: newScale,
            pan: CGPoint(
                x: toCenter.x - fx * newWidth + newWidth / 2 - baseRect.midX,
                y: toCenter.y - fy * newHeight + newHeight / 2 - baseRect.midY
            )
        )
        return next.clamped(baseRect: baseRect, snap: false)
    }

    /// 放大時畫面跟著游標走（AnyDesk 式邊緣跟隨）：游標越過可視區邊緣的邊距才平移，
    /// 平移量剛好把游標補回邊距線上，不置中；游標還在邊距內就完全不動——
    /// 手動 pinch 平移到別處後，移游標不會把畫面搶回來。平移一樣走 clamp，
    /// 游標在畫面角落時 pan 到上限、游標貼邊即可。
    func following(cursor: CGPoint, baseRect: CGRect) -> ZoomPan {
        guard isZoomed, baseRect.width > 0, baseRect.height > 0 else { return self }
        let marginX = min(
            max(Self.followMargin, baseRect.width * Self.followMarginFraction),
            baseRect.width / 2
        )
        let marginY = min(
            max(Self.followMargin, baseRect.height * Self.followMarginFraction),
            baseRect.height / 2
        )
        let point = TrackpadCursor.position(of: cursor, in: zoomedRect(baseRect: baseRect))
        var shift = CGPoint.zero
        if point.x < baseRect.minX + marginX {
            shift.x = baseRect.minX + marginX - point.x
        } else if point.x > baseRect.maxX - marginX {
            shift.x = baseRect.maxX - marginX - point.x
        }
        if point.y < baseRect.minY + marginY {
            shift.y = baseRect.minY + marginY - point.y
        } else if point.y > baseRect.maxY - marginY {
            shift.y = baseRect.maxY - marginY - point.y
        }
        if shift == .zero { return self }
        return ZoomPan(scale: scale, pan: CGPoint(x: pan.x + shift.x, y: pan.y + shift.y))
            .clamped(baseRect: baseRect, snap: false)
    }
}

/// 黏滯修飾鍵（Ctrl、Alt、Shift、Meta）：點一下就按住，下一個一般按鍵或送出文字之後自動放開；
/// 再點一次也會放開。這裡只算「要送哪些按鍵事件」，不碰畫面也不碰網路。
struct StickyModifiers: Equatable {
    /// rawValue 就是送給主機的 W3C 按鍵代碼
    enum Modifier: String, CaseIterable {
        case control = "ControlLeft"
        case alt = "AltLeft"
        case shift = "ShiftLeft"
        case meta = "MetaLeft"

        var code: String { rawValue }

        /// 對應核心的修飾鍵位元：Shift 1、Ctrl 2、Alt 4、Meta 8
        var maskBit: UInt8 {
            switch self {
            case .shift:
                return 1
            case .control:
                return 2
            case .alt:
                return 4
            case .meta:
                return 8
            }
        }
    }

    /// 一個要送出的按鍵事件。`mask` 是送這個事件之前要先設好的修飾鍵位元
    struct KeyEvent: Equatable {
        let code: String
        let down: Bool
        let mask: UInt8
    }

    /// 目前按住的修飾鍵，照按下的順序
    private(set) var held: [Modifier] = []

    var isEmpty: Bool { held.isEmpty }

    var mask: UInt8 {
        var bits: UInt8 = 0
        for modifier in held {
            bits |= modifier.maskBit
        }
        return bits
    }

    func isHeld(_ modifier: Modifier) -> Bool {
        held.contains(modifier)
    }

    static func modifier(forCode code: String) -> Modifier? {
        Modifier(rawValue: code)
    }

    /// 點修飾鍵：沒按住就按下去，已經按住就放開
    mutating func toggle(_ modifier: Modifier) -> [KeyEvent] {
        if let index = held.firstIndex(of: modifier) {
            held.remove(at: index)
            return [KeyEvent(code: modifier.code, down: false, mask: mask)]
        }
        held.append(modifier)
        return [KeyEvent(code: modifier.code, down: true, mask: mask)]
    }

    /// 點一般按鍵：按下、放開，然後把按住的修飾鍵照相反順序放開。
    /// 傳進來的如果是修飾鍵代碼，當成 `toggle`。
    mutating func tap(code: String) -> [KeyEvent] {
        if let modifier = StickyModifiers.modifier(forCode: code) {
            return toggle(modifier)
        }
        guard !code.isEmpty else { return [] }
        let current: UInt8 = mask
        var events: [KeyEvent] = [
            KeyEvent(code: code, down: true, mask: current),
            KeyEvent(code: code, down: false, mask: current),
        ]
        events.append(contentsOf: releaseAll())
        return events
    }

    /// 把按住的修飾鍵全部放開（後按的先放）。送出文字之後、中斷、退到背景時用
    mutating func releaseAll() -> [KeyEvent] {
        var events: [KeyEvent] = []
        while let last = held.popLast() {
            events.append(KeyEvent(code: last.code, down: false, mask: mask))
        }
        return events
    }

    /// 工作階段已經不在了（核心關閉時會自己放開所有按鍵）：只清掉本機的狀態，不產生事件
    mutating func forget() {
        held.removeAll()
    }
}

/// Apple Pencil 的純邏輯（跟 Android StylusLogic 對齊）。
/// 筆走絕對定位：筆尖指哪裡游標就到哪裡，落筆按住左鍵、抬筆放開，
/// 不走手指的觸控板增益與輕點判讀。主機協定沒有 pressure／tilt／barrel
/// 欄位（見 docs/stylus-and-display.md），壓感根本不讀——讀了沒地方送就是死碼。
enum StylusDecisions {
    /// View 座標換成畫面比例（0 到 1），超出畫面矩形夾到邊緣；矩形無效回 nil
    static func norm(point: CGPoint, in pictureRect: CGRect) -> CGPoint? {
        guard pictureRect.width > 0, pictureRect.height > 0,
              point.x.isFinite, point.y.isFinite else { return nil }
        return CGPoint(
            x: min(1.0, max(0.0, (point.x - pictureRect.minX) / pictureRect.width)),
            y: min(1.0, max(0.0, (point.y - pictureRect.minY) / pictureRect.height))
        )
    }

    /// 點是不是落在畫面矩形內（黑邊不算）。落筆／懸停在黑邊一律忽略，不夾到邊緣誤點
    static func isInside(point: CGPoint, in pictureRect: CGRect) -> Bool {
        pictureRect.width > 0 && pictureRect.height > 0
            && point.x.isFinite && point.y.isFinite
            && point.x >= pictureRect.minX && point.x <= pictureRect.maxX
            && point.y >= pictureRect.minY && point.y <= pictureRect.maxY
    }

    /// 懸停要不要移游標：筆已落下不移；手指手勢進行中也不移（手指拖曳時筆不搶游標）；
    /// recognizer 只在 began／changed 移，ended／cancelled 不補移一次
    static func hoverShouldMove(
        pencilDown: Bool, fingerGestureActive: Bool, recognizerActive: Bool
    ) -> Bool {
        !pencilDown && !fingerGestureActive && recognizerActive
    }
}
