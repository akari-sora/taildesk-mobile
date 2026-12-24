import Foundation
import UIKit
import VideoToolbox

// MARK: - 核心回呼的落腳處

/// `tr_session_start_ios` 的 user_data。
///
/// 核心的 IO 執行緒只會碰到這個物件，碰不到 SessionController：
/// - 影像直接交給 `pipeline`（它自己會複製、排隊）。
/// - 事件交給 `deliverEvent`，那個 closure 只做一件事：把複製好的字串丟到主執行緒。
///
/// 這個物件由 `NativeSession` 用 `Unmanaged` 多 retain 一次，
/// 要等 `tr_session_destroy` 回來（保證之後不會再有回呼）才 release。
final class SessionCallbackContext {
    let stream: UInt64
    let pipeline: VideoDecoderPipeline
    let deliverEvent: (Int32, String) -> Void

    init(stream: UInt64, pipeline: VideoDecoderPipeline, deliverEvent: @escaping (Int32, String) -> Void) {
        self.stream = stream
        self.pipeline = pipeline
        self.deliverEvent = deliverEvent
    }
}

private func trBytes(_ pointer: UnsafePointer<UInt8>?, _ length: Int) -> UnsafeBufferPointer<UInt8> {
    guard let pointer = pointer, length > 0 else {
        return UnsafeBufferPointer(start: nil, count: 0)
    }
    return UnsafeBufferPointer(start: pointer, count: length)
}

/// 對應 `TrIosVideoCallback`。在核心的 IO 執行緒上執行，指標只在這次呼叫期間有效
private func trVideoTrampoline(
    _ userData: UnsafeMutableRawPointer?,
    _ isHevc: Bool,
    _ isKeyframe: Bool,
    _ vpsPtr: UnsafePointer<UInt8>?, _ vpsLen: Int,
    _ spsPtr: UnsafePointer<UInt8>?, _ spsLen: Int,
    _ ppsPtr: UnsafePointer<UInt8>?, _ ppsLen: Int,
    _ payloadPtr: UnsafePointer<UInt8>?, _ payloadLen: Int,
    _ pts90kHz: UInt64
) {
    guard let userData = userData else { return }
    let context = Unmanaged<SessionCallbackContext>.fromOpaque(userData).takeUnretainedValue()
    context.pipeline.feedFrame(
        stream: context.stream,
        isHevc: isHevc,
        isKeyframe: isKeyframe,
        vps: trBytes(vpsPtr, vpsLen),
        sps: trBytes(spsPtr, spsLen),
        pps: trBytes(ppsPtr, ppsLen),
        payload: trBytes(payloadPtr, payloadLen),
        pts90kHz: pts90kHz
    )
}

/// 對應 `TrEventCallback`。在核心的 IO 執行緒上執行，`detail` 只在這次呼叫期間有效，所以先複製成 String
private func trEventTrampoline(
    _ userData: UnsafeMutableRawPointer?,
    _ kind: Int32,
    _ detail: UnsafePointer<CChar>?
) {
    guard let userData = userData else { return }
    let context = Unmanaged<SessionCallbackContext>.fromOpaque(userData).takeUnretainedValue()
    let text = detail.map { String(cString: $0) } ?? ""
    context.deliverEvent(kind, text)
}

// MARK: - 一個 TrSessionHandle

/// 包住一個 `TrSessionHandle`，所有 `tr_session_*` 呼叫都從這裡出去。
///
/// 標頭檔的規則：`tr_session_destroy` 不能和同一個 handle 的其他呼叫同時進行，之後指標不能再用，
/// 也不能 destroy 第二次。這裡的做法：
/// - 每個呼叫都在 `lock` 裡先看 handle 還在不在。
/// - `close` 在鎖裡把 handle 拿走（之後的呼叫都看到 nil），放開鎖之後才在背景 destroy。
///   所以 destroy 只會發生一次，也不會和別的呼叫重疊。
/// - 回呼裡不呼叫這個類別的任何方法（回呼只碰 `SessionCallbackContext`），
///   所以 destroy 等 IO 執行緒結束時不會互相卡住。
final class NativeSession {
    let offerSdp: String

    private let lock = NSLock()
    private var handle: OpaquePointer?
    private var retainedContext: Unmanaged<SessionCallbackContext>?

    private init(handle: OpaquePointer, offerSdp: String) {
        self.handle = handle
        self.offerSdp = offerSdp
    }

    deinit {
        close()
    }

    /// 綁 UDP、產生 offer。會列舉網路介面，不要在主執行緒呼叫。
    /// 沒有可用的介面（Serve 模式下是沒有 Tailscale 位址）時回 nil。
    static func prepare(requireTailscale: Bool, hintIp: String?, hevcLevelId: UInt8) -> NativeSession? {
        // 核心保證 handle 和 offer 一起給或都不給；下面還是兩個都檢查，先放 nil
        var offerPtr: UnsafeMutablePointer<CChar>? = nil
        let handle: OpaquePointer?
        if let hint = hintIp {
            handle = hint.withCString { hintPtr in
                tr_session_prepare(requireTailscale, false, hintPtr, hevcLevelId, &offerPtr)
            }
        } else {
            handle = tr_session_prepare(requireTailscale, false, nil, hevcLevelId, &offerPtr)
        }

        var offer = ""
        if let ptr = offerPtr {
            offer = String(cString: ptr)
            tr_free_string(ptr)
        }
        guard let created = handle else { return nil }
        guard !offer.isEmpty else {
            tr_session_destroy(created)
            return nil
        }
        return NativeSession(handle: created, offerSdp: offer)
    }

    private func withHandle(_ body: (OpaquePointer) -> Void) {
        lock.lock()
        defer { lock.unlock() }
        guard let current = handle else { return }
        body(current)
    }

    /// 回傳 `tr_session_start_ios` 的值；已經關掉或已經啟動過回 -2。
    /// 回呼可能在這個函式回來之前就開始，所以 `context` 要先準備好。
    func start(answerSdp: String, context: SessionCallbackContext) -> Int32 {
        lock.lock()
        defer { lock.unlock() }
        guard let current = handle, retainedContext == nil else { return -2 }
        // 不管啟動成不成功，都等 destroy 回來才 release（見 close）
        let retained = Unmanaged.passRetained(context)
        retainedContext = retained
        return answerSdp.withCString { answerPtr in
            tr_session_start_ios(current, answerPtr, retained.toOpaque(), trVideoTrampoline, trEventTrampoline)
        }
    }

    func setHostPlatform(_ platform: String) {
        platform.withCString { ptr in
            withHandle { tr_session_set_host_platform($0, ptr) }
        }
    }

    /// 文字輸入模式（0 文字、1 按鍵）。選過之後以選擇為準，設定主機平台不會重置它
    func setTextInputMode(_ mode: TextInputMode) {
        withHandle { tr_session_set_text_input_mode($0, Int32(mode.rawValue)) }
    }

    func notifyFirstFrameDecoded() {
        withHandle { tr_session_notify_first_frame_decoded($0) }
    }

    func requestKeyframe() {
        withHandle { tr_session_request_keyframe($0) }
    }

    /// 看看主機還在不在；1.2 秒內沒有回應就會收到事件 7，detail 是 "no-answer"
    func checkAlive() {
        withHandle { tr_session_check_alive($0) }
    }

    func pointerMove(xNorm: Float, yNorm: Float) {
        withHandle { tr_session_pointer_move($0, xNorm, yNorm) }
    }

    func mouseButton(down: Bool, button: UInt8, xNorm: Float, yNorm: Float) {
        withHandle { tr_session_mouse_button($0, down, button, xNorm, yNorm) }
    }

    func wheel(dx: Float, dy: Float, pixelUnits: Bool) {
        withHandle { tr_session_wheel($0, dx, dy, pixelUnits) }
    }

    /// 按一下再放開。`code` 是 W3C 的按鍵代碼，例如 "Enter"
    func keyTap(code: String) {
        code.withCString { ptr in
            withHandle { current in
                tr_session_key(current, true, false, ptr)
                tr_session_key(current, false, false, ptr)
            }
        }
    }

    /// 只送按下或只送放開（黏滯修飾鍵用）
    func key(code: String, down: Bool) {
        code.withCString { ptr in
            withHandle { current in
                tr_session_key(current, down, false, ptr)
            }
        }
    }

    /// 之後送出的按鍵、滑鼠事件要帶的修飾鍵位元（Shift 1、Ctrl 2、Alt 4、Meta 8）
    func setModifiers(_ mods: UInt8) {
        withHandle { current in
            tr_session_set_modifiers(current, mods)
        }
    }

    func textInput(_ text: String) {
        text.withCString { ptr in
            withHandle { tr_session_text_input($0, ptr) }
        }
    }

    func sendSas() {
        withHandle { tr_session_send_sas($0) }
    }

    /// 關閉並釋放。可以重複呼叫，只有第一次會做事。
    /// `completion` 在 destroy 回來之後於主執行緒執行（已經關過的話直接排到主執行緒）。
    func close(then completion: (() -> Void)? = nil) {
        lock.lock()
        let closing = handle
        let context = retainedContext
        handle = nil
        retainedContext = nil
        lock.unlock()

        guard let closing = closing else {
            if let completion = completion {
                DispatchQueue.main.async(execute: completion)
            }
            return
        }
        // destroy 要等 IO 執行緒結束，放到背景做，不卡主執行緒
        DispatchQueue.global(qos: .utility).async {
            tr_session_destroy(closing)
            // 到這裡保證不會再有回呼，user_data 可以放掉了
            context?.release()
            if let completion = completion {
                DispatchQueue.main.async(execute: completion)
            }
        }
    }
}

// MARK: - 控制器

protocol SessionControllerDelegate: AnyObject {
    func sessionController(_ controller: SessionController, didChange state: SessionController.State)
    /// 要給使用者看的一行訊息
    func sessionController(_ controller: SessionController, didPost notice: String)
    /// 主機要權杖（或權杖失效）。工作階段已經停了，拿到權杖後重新呼叫 `connect`
    func sessionController(_ controller: SessionController, needsTokenWith message: String)
    /// 知道主機是什麼平台了（決定要不要顯示 Ctrl+Alt+Del）
    func sessionControllerDidUpdateHost(_ controller: SessionController)
}

/// 從頭到尾管一個遠端工作階段：權杖 → status → prepare → offer → start → 事件 → 重連 → 收尾。
/// 該做什麼由 `SessionPolicy` 決定，這裡只負責照做。
///
/// 所有方法和 delegate 回呼都在主執行緒。
final class SessionController: RemoteInputSink {
    enum State: Equatable {
        case idle
        case connecting
        case connected
        /// 主機沒有回應，核心還在等它自己恢復。這段時間核心不收新的輸入
        case unstable
        /// 第幾次重連（從 1 算）；`waiting` 是還在等時間到，不是正在試
        case reconnecting(attempt: UInt32, waiting: Bool)
        case failed(String)
    }

    weak var delegate: SessionControllerDelegate?
    private(set) var state: State = .idle
    /// `/api/status` 的 platform；還不知道時是 "unknown"
    private(set) var hostPlatform = "unknown"
    /// 最近一次 /api/status 的主機名稱和 Serve 網址（裝置發現存清單、學 suffix 用）
    private(set) var hostName = ""
    private(set) var hostStatusUrl = ""
    /// 最近一次 /api/status 的 LAN 介面與可喚醒裝置（WoL 記 MAC 用）
    private(set) var hostLan: [Discovery.LanInterface] = []
    private(set) var hostWakeablePeers: [Discovery.WakeablePeer] = []
    /// 上一次停下來是因為另一台裝置接管（畫面用來問要不要拿回來）
    private(set) var endedByTakeover = false
    var isWindowsHost: Bool { SessionPolicy.isWindowsHost(platform: hostPlatform) }

    private weak var canvas: RemoteTouchCanvasView?
    private let pipeline: VideoDecoderPipeline
    private let policy = SessionPolicy(reconnectDelayMs: { attempt, isDirectMode in
        tr_reconnect_delay_ms(attempt, isDirectMode)
    })

    /// 啟動之後多久沒解出第一張畫面就當成失敗。核心不回報送不出去的封包
    /// （例如使用者沒有允許區域網路），所以要自己設期限。自己取的值，沒有在裝置上量過
    private static let connectTimeoutSeconds: TimeInterval = 20

    // 每次開始新的嘗試、停止或失敗都加一；還在路上的舊工作看到數字不同就自己收掉
    private var generation: UInt64 = 0
    private var streamCounter: UInt64 = 0

    private var api: TailRemoteApiClient?
    private var token: String?
    private var authenticated = false
    private var viewOnlyPosted = false
    private var takeover = Takeover()

    private var native: NativeSession?
    private var activeStream: UInt64?
    private var remoteSessionId: String?
    private var displayId = ""
    private var firstFrameSeen = false
    private var decodeFailuresWithoutPicture = 0

    private var everEstablished = false
    private var reconnectAttempt: UInt32 = 0
    private var displayRetryUsed = false
    /// 目前這個工作階段的影像連線有沒有連上過
    private var cameUp = false
    private var linkCount = LinkCount()
    private var forceH264 = false
    private var hevcFallbackUsed = false

    private var retryWork: DispatchWorkItem?
    private var connectTimeoutWork: DispatchWorkItem?
    private var statusRefreshInFlight = false
    private var statusRefreshPending = false
    private var observers: [NSObjectProtocol] = []

    init(canvas: RemoteTouchCanvasView) {
        self.canvas = canvas
        self.pipeline = canvas.pipeline
        canvas.inputSink = self

        pipeline.onFirstFrameDecoded = { [weak self] stream in
            self?.firstFrameDecoded(stream: stream)
        }
        pipeline.onHardwareDecodeFailure = { [weak self] stream, isHevc in
            self?.decodeFailed(stream: stream, isHevc: isHevc)
        }
        pipeline.onNeedsKeyframe = { [weak self] stream in
            guard let self = self, stream == self.activeStream else { return }
            self.native?.requestKeyframe()
        }
        pipeline.onPictureSizeChanged = { [weak self] stream, size in
            guard let self = self, stream == self.activeStream else { return }
            self.canvas?.videoPictureSize = size
        }

        let center = NotificationCenter.default
        observers.append(center.addObserver(
            forName: UIApplication.willEnterForegroundNotification,
            object: nil,
            queue: .main
        ) { [weak self] _ in
            self?.appWillEnterForeground()
        })
        observers.append(center.addObserver(
            forName: UIApplication.didEnterBackgroundNotification,
            object: nil,
            queue: .main
        ) { [weak self] _ in
            self?.canvas?.cancelActiveGesture()
        })
    }

    deinit {
        for observer in observers {
            NotificationCenter.default.removeObserver(observer)
        }
        retryWork?.cancel()
        connectTimeoutWork?.cancel()
        // 控制器被放掉時還有工作階段：照樣關掉 handle、DELETE 主機上的工作階段
        let session = native
        let sessionId = remoteSessionId
        let client = api
        if let stream = activeStream {
            pipeline.endStream(stream)
        }
        if let session = session {
            session.close {
                if let sessionId = sessionId {
                    client?.deleteSession(sessionId: sessionId)
                }
            }
        } else if let sessionId = sessionId {
            client?.deleteSession(sessionId: sessionId)
        }
    }

    // MARK: 對外

    /// 開始連線。已經有工作階段的話先收掉。
    /// `token` 在這個類別裡只放記憶體；主機接受之後，由 MainViewController 加密存進 Keychain。
    func connect(address: String, token: String?) {
        dispatchPrecondition(condition: .onQueue(.main))
        cancelTimers()
        closeCurrentSession()

        let trimmedToken = token?.trimmingCharacters(in: .whitespacesAndNewlines)
        self.token = (trimmedToken?.isEmpty == false) ? trimmedToken : nil
        authenticated = false
        viewOnlyPosted = false
        takeover = Takeover()
        endedByTakeover = false
        everEstablished = false
        reconnectAttempt = 0
        displayRetryUsed = false
        linkCount = LinkCount()
        forceH264 = false
        hevcFallbackUsed = false
        hostPlatform = "unknown"
        delegate?.sessionControllerDidUpdateHost(self)

        do {
            api = try TailRemoteApiClient(rawUrl: address)
        } catch {
            api = nil
            apply(policy.nextStep(after: .invalidAddress, situation: currentSituation()))
            return
        }
        setState(.connecting)
        startAttempt()
    }

    /// 使用者要斷線。handle 只會被 destroy 一次，主機上的工作階段會被 DELETE。
    func stop() {
        dispatchPrecondition(condition: .onQueue(.main))
        generation &+= 1
        cancelTimers()
        closeCurrentSession()
        pipeline.teardown()
        canvas?.videoPictureSize = nil
        canvas?.resetRemoteCursor()
        setState(.idle)
    }

    /// 把一段已經確定的文字送到主機
    func sendText(_ text: String) {
        // C 字串遇到 NUL 就結束，先拿掉
        let cleaned = text.replacingOccurrences(of: "\0", with: "")
        guard !cleaned.isEmpty else { return }
        native?.textInput(cleaned)
    }

    func sendEnter() {
        native?.keyTap(code: "Enter")
    }

    /// 切換文字輸入模式，活著的工作階段馬上生效；之後的重連在每次嘗試時
    /// 從 AppSettings 讀同一個選擇套用
    func setTextInputMode(_ mode: TextInputMode) {
        native?.setTextInputMode(mode)
    }

    func sendBackspace() {
        native?.keyTap(code: "Backspace")
    }

    /// 照順序送出一串按鍵事件（特殊按鍵列、黏滯修飾鍵）。沒有工作階段時什麼都不送。
    func send(keyEvents: [StickyModifiers.KeyEvent]) {
        guard let native = native else { return }
        for event in keyEvents {
            native.setModifiers(event.mask)
            native.key(code: event.code, down: event.down)
        }
    }

    /// 只有 Windows 主機有這個功能；其他平台不送
    func sendCtrlAltDel() {
        guard isWindowsHost else { return }
        native?.sendSas()
    }

    // MARK: RemoteInputSink

    var isInputActive: Bool {
        native != nil && activeStream != nil
    }

    func pointerMove(xNorm: Float, yNorm: Float) {
        native?.pointerMove(xNorm: xNorm, yNorm: yNorm)
    }

    func mouseButton(down: Bool, button: UInt8, xNorm: Float, yNorm: Float) {
        native?.mouseButton(down: down, button: button, xNorm: xNorm, yNorm: yNorm)
    }

    func wheel(dx: Float, dy: Float, pixelUnits: Bool) {
        native?.wheel(dx: dx, dy: dy, pixelUnits: pixelUnits)
    }

    // MARK: 一次連線嘗試

    private func startAttempt() {
        guard let api = api else { return }
        generation &+= 1
        let gen = generation
        Task { @MainActor [weak self] in
            await self?.performAttempt(gen: gen, api: api)
        }
    }

    @MainActor
    private func performAttempt(gen: UInt64, api: TailRemoteApiClient) async {
        // 1. Direct 模式用權杖換 Cookie。一次連線只換一次；之後 Cookie 失效（401）就回到輸入權杖
        let status: HostStatus
        do {
            if !authenticated {
                try await api.authenticateIfNeeded(token: token)
                guard gen == generation else { return }
                authenticated = true
            }
            // 2. 每次嘗試都重讀 status：螢幕、編碼格式、平台都可能變了
            status = try await api.fetchStatus()
        } catch {
            guard gen == generation else { return }
            attemptFailed(SessionController.failure(from: error))
            return
        }
        guard gen == generation else { return }
        // 被另一台裝置接管的話停在這裡：再送 offer 會把對方踢掉
        if takeover.tookOver(hostVersion: status.hostVersion, listed: status.sessionIds) {
            attemptFailed(.takenOver)
            return
        }

        hostPlatform = status.platform
        hostName = status.hostName
        hostStatusUrl = status.statusUrl
        hostLan = status.lan
        hostWakeablePeers = status.wakeablePeers
        delegate?.sessionControllerDidUpdateHost(self)
        let settings = AppSettings.shared
        if let notice = HostReport.versionNotice(status.hostVersion, warned: settings.warnedHostVersions) {
            settings.warnedHostVersions = HostReport.remember(status.hostVersion, warned: settings.warnedHostVersions)
            post(notice)
        }
        guard status.access != .nothingToSee else {
            attemptFailed(.hostNotReady)
            return
        }
        if status.access == .viewOnly, !viewOnlyPosted {
            viewOnlyPosted = true
            post(.viewOnly)
        }
        guard !status.displayId.isEmpty else {
            attemptFailed(.noDisplay)
            return
        }

        // 3. 編碼格式和大小。prepare 和 offer 要用同一個 level
        let screen = canvas?.window?.screen ?? UIScreen.main
        let size = SessionPolicy.offerPixelSize(
            nativeWidth: Int(screen.nativeBounds.width),
            nativeHeight: Int(screen.nativeBounds.height)
        )
        let level = SessionPolicy.hevcLevelId(
            hostSupportsHevc: status.supportsHevc,
            deviceHasHardwareHevc: VTIsHardwareDecodeSupported(kCMVideoCodecType_HEVC),
            forceH264: forceH264,
            width: size.width,
            height: size.height,
            fps: SessionPolicy.offerFps
        )

        // 4. 綁 UDP、產生 offer。Serve 模式要求從 Tailscale 的位址出去
        let requireTailscale = api.isTailscaleServe
        let prepared: NativeSession? = await withCheckedContinuation { continuation in
            DispatchQueue.global(qos: .userInitiated).async {
                let hint = requireTailscale ? TailscaleNetProbe.firstTailscaleIpv4() : nil
                continuation.resume(returning: NativeSession.prepare(
                    requireTailscale: requireTailscale,
                    hintIp: hint,
                    hevcLevelId: level
                ))
            }
        }
        guard gen == generation else {
            prepared?.close()
            return
        }
        guard let session = prepared else {
            attemptFailed(.prepareFailed(tailscaleRequired: requireTailscale))
            return
        }
        // 啟動前後都可以設；先設好，第一段文字就會照對的方式送
        session.setHostPlatform(status.platform)
        // 使用者選過的模式一起套好；沒選過就不下發，依主機平台決定
        if let mode = AppSettings.shared.textInputMode {
            session.setTextInputMode(mode)
        }

        // 5. offer → answer
        let answer: (sessionId: String, answerSdp: String)
        takeover.offering()
        do {
            answer = try await api.sendOffer(
                sdp: session.offerSdp,
                displayId: status.displayId,
                hevcLevel: level,
                maxW: size.width,
                maxH: size.height,
                clientId: ClientId.getOrCreate()
            )
        } catch {
            session.close()
            guard gen == generation else { return }
            if error is TailRemoteHttpError {
                takeover.refused()
            }
            attemptFailed(SessionController.failure(from: error))
            return
        }
        guard gen == generation else {
            // 等 answer 的時候使用者已經停了：主機上那個工作階段不能留著
            let sessionId = answer.sessionId
            session.close {
                api.deleteSession(sessionId: sessionId)
            }
            return
        }
        takeover.answered(answer.sessionId)

        // 6. 啟動。回呼可能在 start 回來之前就開始，所以狀態和 user_data 都先準備好
        streamCounter &+= 1
        let stream = streamCounter
        let context = SessionCallbackContext(stream: stream, pipeline: pipeline) { [weak self] kind, detail in
            // 這裡在核心的 IO 執行緒上：只排到主執行緒，別的都不做
            DispatchQueue.main.async {
                self?.handleCoreEvent(stream: stream, kind: kind, detail: detail)
            }
        }
        // sendOffer 等待期間使用者可能切換了文字模式：那時 native 還是 nil，
        // 切換只存進設定、沒下發到這個 session。啟動前重讀一次最新選擇套上，
        // 之後 native 已賦值，切換會直接下發，不會再漏。
        if let mode = AppSettings.shared.textInputMode {
            session.setTextInputMode(mode)
        }
        native = session
        activeStream = stream
        remoteSessionId = answer.sessionId
        displayId = status.displayId
        firstFrameSeen = false
        cameUp = false
        decodeFailuresWithoutPicture = 0
        pipeline.beginStream(stream)

        let code = session.start(answerSdp: answer.answerSdp, context: context)
        guard code == 0 else {
            closeCurrentSession()
            attemptFailed(.startFailed(code: code))
            return
        }

        let timeout = DispatchWorkItem { [weak self] in
            guard let self = self, stream == self.activeStream, !self.firstFrameSeen else { return }
            self.sessionEnded(.connectTimeout)
        }
        connectTimeoutWork = timeout
        DispatchQueue.main.asyncAfter(deadline: .now() + SessionController.connectTimeoutSeconds, execute: timeout)
    }

    private static func failure(from error: Error) -> AttemptFailure {
        if let http = error as? TailRemoteHttpError {
            return .http(status: http.status, code: http.code, hostWords: http.hostWords)
        }
        if error is TailRemoteBadResponse {
            return .badResponse
        }
        return .network
    }

    private func currentSituation() -> SessionSituation {
        SessionSituation(
            isDirectMode: !(api?.isTailscaleServe ?? true),
            everEstablished: everEstablished,
            reconnectAttempt: reconnectAttempt,
            displayRetryUsed: displayRetryUsed,
            sessionsThatNeverCameUp: linkCount.neverCameUp
        )
    }

    // MARK: 失敗和結束

    private func attemptFailed(_ failure: AttemptFailure) {
        if failure == .network {
            linkCount.hostUnreachable()
        }
        apply(policy.nextStep(after: failure, situation: currentSituation()))
    }

    private func apply(_ step: NextStep) {
        switch step {
        case .retry(let afterMs, let attempt):
            reconnectAttempt = attempt + 1
            setState(.reconnecting(attempt: attempt + 1, waiting: afterMs > 0))
            generation &+= 1
            let gen = generation
            let work = DispatchWorkItem { [weak self] in
                guard let self = self, gen == self.generation else { return }
                self.retryWork = nil
                self.setState(.reconnecting(attempt: attempt + 1, waiting: false))
                self.startAttempt()
            }
            retryWork = work
            DispatchQueue.main.asyncAfter(deadline: .now() + .milliseconds(Int(max(0, afterMs))), execute: work)
        case .retryNowAfterStatusRefresh:
            // 每次嘗試一開始就會重讀 status，直接再試一次
            displayRetryUsed = true
            startAttempt()
        case .askForToken(let notice):
            halt(notice)
            delegate?.sessionController(self, needsTokenWith: notice.text)
        case .stop(let notice):
            halt(notice)
        }
    }

    /// 停下來不再試，把原因給使用者
    private func halt(_ notice: UserNotice) {
        generation &+= 1
        cancelTimers()
        closeCurrentSession()
        pipeline.teardown()
        canvas?.videoPictureSize = nil
        canvas?.resetRemoteCursor()
        authenticated = false
        endedByTakeover = notice == .takenOver
        setState(.failed(notice.text))
    }

    /// 進行中的工作階段沒了（事件 7、事件 -1、或一直等不到畫面）
    private func sessionEnded(_ failure: AttemptFailure) {
        linkCount.ended(cameUp: cameUp)
        closeCurrentSession()
        attemptFailed(failure)
    }

    /// 收掉目前的工作階段：不再收它的幀和事件、destroy handle、DELETE 主機上的工作階段。
    /// 沒有工作階段時不做事。DELETE 排在 destroy 之後，讓核心先把「放開所有按鍵」送完。
    private func closeCurrentSession() {
        connectTimeoutWork?.cancel()
        connectTimeoutWork = nil
        canvas?.cancelActiveGesture()
        if let stream = activeStream {
            pipeline.endStream(stream)
        }
        activeStream = nil

        let session = native
        let sessionId = remoteSessionId
        let client = api
        native = nil
        remoteSessionId = nil
        if let session = session {
            session.close {
                if let sessionId = sessionId {
                    client?.deleteSession(sessionId: sessionId)
                }
            }
        } else if let sessionId = sessionId {
            client?.deleteSession(sessionId: sessionId)
        }
    }

    private func cancelTimers() {
        retryWork?.cancel()
        retryWork = nil
        connectTimeoutWork?.cancel()
        connectTimeoutWork = nil
    }

    // MARK: 核心的事件（已經在主執行緒）

    private func handleCoreEvent(stream: UInt64, kind: Int32, detail: String) {
        // 舊工作階段晚到的事件不理
        guard stream == activeStream else { return }
        switch policy.effect(of: CoreEvent.parse(kind: kind, detail: detail)) {
        case .showConnected:
            cameUp = true
            setState(.connected)
        case .showUnstable:
            setState(.unstable)
        case .sessionEnded(let failure):
            sessionEnded(failure)
        case .setCursorShape(let name):
            canvas?.setRemoteCursorShape(name)
        case .setCursorEmbedded(let embedded):
            canvas?.setRemoteCursorEmbedded(embedded)
        case .setVideoSize(let width, let height):
            // 核心從 SPS 讀到的大小，比解碼器早一步；解碼器建好之後會再用 format description 的值蓋過
            canvas?.videoPictureSize = CGSize(width: width, height: height)
        case .refreshHostStatus:
            refreshStatusAfterDisplayChange()
        case .notify(let notice):
            post(notice)
        case .ignore:
            break
        }
    }

    // MARK: 解碼器的回報（主執行緒）

    private func firstFrameDecoded(stream: UInt64) {
        guard stream == activeStream else { return }
        // 主機要收到 video-ready 才會放開第一張畫面的重送和輸入
        native?.notifyFirstFrameDecoded()
        connectTimeoutWork?.cancel()
        connectTimeoutWork = nil
        firstFrameSeen = true
        decodeFailuresWithoutPicture = 0
        // 看得到畫面才算連成功：之後斷線會自動重連，重連次數從頭算
        everEstablished = true
        reconnectAttempt = 0
        displayRetryUsed = false
        if state != .unstable {
            setState(.connected)
        }
    }

    private func decodeFailed(stream: UInt64, isHevc: Bool) {
        guard stream == activeStream else { return }
        if firstFrameSeen {
            // 已經有畫面：要一張關鍵幀重新起頭就好
            native?.requestKeyframe()
            return
        }
        decodeFailuresWithoutPicture += 1
        let step = policy.stepAfterDecodeFailure(
            isHevc: isHevc,
            hevcFallbackUsed: hevcFallbackUsed,
            failuresWithoutPicture: decodeFailuresWithoutPicture
        )
        switch step {
        case .fallbackToH264:
            // DELETE 這個工作階段，改用 H.264 重新 offer。之後的重連也都用 H.264
            hevcFallbackUsed = true
            forceH264 = true
            post(.hevcFallback)
            closeCurrentSession()
            setState(.connecting)
            startAttempt()
        case .requestKeyframe:
            native?.requestKeyframe()
        case .stop(let notice):
            halt(notice)
        }
    }

    // MARK: 螢幕配置變了

    private func refreshStatusAfterDisplayChange() {
        guard let api = api, let stream = activeStream else { return }
        if statusRefreshInFlight {
            statusRefreshPending = true
            return
        }
        statusRefreshInFlight = true
        Task { @MainActor [weak self] in
            let status = try? await api.fetchStatus()
            guard let self = self else { return }
            self.statusRefreshInFlight = false
            let again = self.statusRefreshPending
            self.statusRefreshPending = false
            guard stream == self.activeStream else { return }
            if let status = status {
                let step = self.policy.stepAfterDisplayChange(
                    currentDisplayId: self.displayId,
                    availableDisplayIds: status.displayIds
                )
                if step == .reoffer {
                    self.closeCurrentSession()
                    self.setState(.connecting)
                    self.startAttempt()
                    return
                }
            }
            if again {
                self.refreshStatusAfterDisplayChange()
            }
        }
    }

    // MARK: 前景

    private func appWillEnterForeground() {
        guard activeStream != nil else {
            // 正在等重連的話不等了
            tryNow()
            return
        }
        // 背景期間硬體解碼器可能被系統收走：丟掉重建，並跟主機要一張關鍵幀
        pipeline.invalidateDecoder()
        native?.requestKeyframe()
        native?.checkAlive()
    }

    /// 等待重連時馬上試，次數從頭算。不是在等就什麼都不做
    func tryNow() {
        guard let work = retryWork else { return }
        work.cancel()
        retryWork = nil
        apply(.retry(afterMs: 0, attempt: 0))
    }

    // MARK: 小工具

    private func setState(_ newState: State) {
        guard state != newState else { return }
        state = newState
        delegate?.sessionController(self, didChange: newState)
    }

    private func post(_ notice: UserNotice) {
        delegate?.sessionController(self, didPost: notice.text)
    }
}
