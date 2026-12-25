package com.taildesk.mobile

/**
 * 一個工作階段的決策：在什麼狀態下收到什麼事件，接下來要做哪些事。
 *
 * 這個類別不碰網路、不碰原生函式庫、不碰 View，也沒有 `android.*` 的匯入，
 * 可以在桌面的 JVM 上用單元測試檢查（`app/src/test`）。它只用到 [NativeBridge] 裡的 `const`，
 * 那些值在編譯時就寫進來了，執行時不會去載入原生函式庫。
 * 實際去做事的是 [SessionController]：它把事件一個一個丟進 [handle]，再照回傳的順序執行。
 *
 * 不是執行緒安全的，呼叫端要固定在同一條執行緒上用。
 *
 * 每一次連線嘗試有一個編號（generation）。原生回呼和嘗試結果都帶著編號進來，
 * 編號不是目前這一個的事件一律略過，所以舊工作階段晚到的回呼不會影響新的。
 *
 * 這個專案自己訂的規則：
 * - 第一次連線失敗不自動重試，直接告訴使用者。
 * - 連線中斷（END_CONNECTION_LOST）才進重連：間隔問 [reconnectDelayMs]，負數就放棄。
 *   重連途中遇到連不上、HTTP 5xx、沒有可用的本機位址、answer 不被接受會繼續試；
 *   HTTP 401 回到輸入 token；其他 4xx 直接結束（規格第 5.3 節）。
 * - 重連次數收到畫面之後才歸零：連得上卻沒有畫面，不能算恢復。
 * - 等重連的時候回到前景、換了網路或使用者按「現在試」：馬上試，不等完。
 * - HTTP 通、UDP 一直不通（END_NEVER_CONNECTED）：再試一次，還是一樣就說影像被擋住。
 * - 別的裝置接手（主機 2.3.0 起）：不重連，不然兩台會一直互踢。主機說完就關，那句話可能沒送到，
 *   所以自動重連前再看一次主機上是不是換了別人（[Takeover]）。
 * - HEVC 解碼器壞掉：關掉這個工作階段，只用 H.264 重新 offer，整個連線期間只做一次（規格第 10.7 節）。
 * - H.264 解碼器壞掉、引擎錯誤：結束並告訴使用者，不自動重連。
 */
class SessionLogic(
    private val isDirectMode: Boolean,
    private val reconnectDelayMs: (attempt: Int, isDirectMode: Boolean) -> Long
) {
    enum class Phase {
        IDLE,

        /** 正在跑 status → prepare → offer → start */
        CONNECTING,

        /** 原生工作階段已經啟動 */
        RUNNING,

        /** 舊的工作階段已經收掉，在等下一次重連的時間 */
        WAITING_TO_RECONNECT,

        /** 結束了（使用者停止、放棄重連，或不能重試的失敗）。之後所有事件都略過 */
        ENDED
    }

    /** 一次連線嘗試失敗的原因 */
    sealed class Failure {
        /** detail 是主機自己寫的原因，沒有就是空字串 */
        data class Http(val status: Int, val detail: String = "") : Failure()

        /** 連不上、逾時、連線被切斷 */
        data object Network : Failure()

        /** 主機回的內容讀不懂 */
        data object BadResponse : Failure()

        /** 自動重連前發現主機上已經換成別的裝置 */
        data object TakenOver : Failure()

        /** Mac 主機還沒有螢幕錄製的權限，沒有畫面可以給 */
        data object HostNotReady : Failure()
        data object NoDisplay : Failure()

        /** prepareSession 失敗：沒有可用的網路介面（Serve 模式下是沒有 Tailscale 位址） */
        data object NoLocalAddress : Failure()

        /** startAndroidSession 回了 START_OK 以外的值 */
        data class StartRejected(val code: Int) : Failure()

        /** stop() 已經被呼叫，這次嘗試自己中止了 */
        data object Cancelled : Failure()
        data class Unexpected(val what: String) : Failure()
    }

    sealed class Event {
        data object Connect : Event()
        data object Stop : Event()

        /** App 回到前景 */
        data object Foregrounded : Event()

        /** 換了網路，或使用者按了「現在試」：正在等重連就不等了 */
        data object RetryNow : Event()
        data class ReconnectTimer(val token: Int) : Event()

        /**
         * 立刻重連：使用者換了螢幕或畫質，而主機沒辦法在連線中換
         * （見 [StreamParams.changeTo]）。把目前的工作階段收掉、重新 offer 一次；新的參數由
         * [SessionController] 在嘗試開始時讀它存的最新選擇。
         * 連線嘗試進行中收到這個事件時先記著，嘗試成功後馬上重連
         * （失敗就照原本的失敗處理，下一次嘗試自然會讀到新參數）。
         */
        data object ReconnectRequested : Event()
        data class AttemptSucceeded(val generation: Int, val usesHevc: Boolean) : Event()
        data class AttemptFailed(val generation: Int, val failure: Failure) : Event()

        // 下面六個對應 NativeBridge.Listener 的六個方法
        data class ConnectionState(val generation: Int, val connected: Boolean) : Event()
        data class HostMessage(val generation: Int, val kind: Int, val detail: String) : Event()
        data class NativeError(val generation: Int, val kind: Int, val message: String) : Event()
        data class SessionEnded(val generation: Int, val reason: Int) : Event()
        data class VideoSize(val generation: Int, val width: Int, val height: Int) : Event()
        data class TextNotSent(val generation: Int, val count: Int) : Event()
    }

    sealed class EndReason {
        /** token 不對或 Cookie 失效（HTTP 401）：回到輸入 token */
        data object NeedToken : EndReason()
        data class HostRefused(val status: Int, val detail: String = "") : EndReason()

        /** 別的裝置接手了這台主機 */
        data object TakenOver : EndReason()

        /** 主機上的人開始控制別台 */
        data object DirectionSwitched : EndReason()

        /** HTTP 通、影像（UDP）不通 */
        data object VideoBlocked : EndReason()
        data object Unreachable : EndReason()
        data object BadResponse : EndReason()
        data object HostNotReady : EndReason()
        data object NoDisplay : EndReason()
        data object NoLocalAddress : EndReason()
        data class StartFailed(val code: Int) : EndReason()
        data class DecoderFailed(val message: String) : EndReason()
        data class EngineFailed(val message: String) : EndReason()
        data object GaveUpReconnecting : EndReason()

        /** 原生那邊說是本地關閉，但不是我們要求的 */
        data object ClosedUnexpectedly : EndReason()
        data class Unexpected(val what: String) : EndReason()
    }

    sealed class Status {
        data object Connecting : Status()
        data object Connected : Status()

        /** ICE 回報斷線，還在寬限時間內，可能自己恢復 */
        data object Unstable : Status()

        /** @property attempt 第幾次重連，從 1 算 */
        data class Reconnecting(val attempt: Int, val delayMs: Long) : Status()
        data class Ended(val reason: EndReason) : Status()
    }

    sealed class Notice {
        /** 有 count 個字元沒辦法在 Linux 主機上打出來 */
        data class TextNotTyped(val count: Int) : Notice()
        data object FallingBackToH264 : Notice()
        data object SasFailed : Notice()

        /** 使用者選的那台螢幕不在主機清單裡了，這次先用主螢幕 */
        data object PreferredDisplayMissing : Notice()

        /** Mac 主機沒有輔助使用的權限：看得到，不能操作 */
        data object ViewOnly : Notice()
    }

    sealed class Action {
        /**
         * 跑一次連線：（authenticate 時先認證）→ status → 把舊工作階段 DELETE 掉 → prepare → offer → start，
         * 結果用 [Event.AttemptSucceeded] 或 [Event.AttemptFailed] 回報。
         * allowHevc 是 false 時只能提 H.264。automatic 是 true 時（不是使用者要求的）先看是不是被別人接手了。
         */
        data class StartAttempt(
            val generation: Int,
            val authenticate: Boolean,
            val allowHevc: Boolean,
            val automatic: Boolean = false
        ) : Action()

        /** 把這個編號的原生 handle destroy 掉，並記下它在主機上的工作階段等著 DELETE。沒有這個編號就什麼都不做 */
        data class TearDown(val generation: Int) : Action()
        data class ScheduleReconnect(val token: Int, val delayMs: Long) : Action()
        data object CancelReconnect : Action()
        data class RequestKeyframe(val generation: Int) : Action()

        /** 主機的螢幕配置變了：重新讀一次螢幕清單 */
        data class RefreshDisplays(val generation: Int) : Action()

        /** 問原生那邊主機還在不在，沒有動靜會用 END_NO_ANSWER 結束 */
        data class CheckAlive(val generation: Int) : Action()
        data class ApplyCursorShape(val name: String) : Action()
        data class ApplyVideoSize(val width: Int, val height: Int) : Action()
        data class ApplyCursorEmbedded(val embedded: Boolean) : Action()

        /** 主機剪貼簿現在的文字；空的代表裡面沒有文字（例如換成圖片） */
        data class HostText(val text: String) : Action()

        /** 主機上複製了檔案；json 見 [HostFiles.parse] */
        data class HostFilesOffered(val json: String) : Action()

        /** 主機的剪貼簿換了，文字太長或是別的格式：用 `GET /api/clipboard` 拿 */
        data object FetchHostText : Action()
        data class Report(val status: Status) : Action()
        data class Tell(val notice: Notice) : Action()
    }

    var phase: Phase = Phase.IDLE
        private set

    private var generation = 0
    private var timerToken = 0

    /** 下一次重連是第幾次（從 0 算），收到畫面之後歸零 */
    private var attempt = 0

    /** 連續幾次 HTTP 通、UDP 不通 */
    private var blockedInARow = 0

    /** 連線中斷過、還沒重新連上 */
    private var reconnecting = false

    /** HEVC 解碼器壞過：之後只提 H.264 */
    private var h264Only = false

    /** 目前這個工作階段的 offer 有沒有提 HEVC */
    private var usesHevc = false
    private var lastEngineError = ""

    /** 連線嘗試進行中使用者要求重連：嘗試成功後立刻收掉重來 */
    private var restartPending = false

    fun handle(event: Event): List<Action> {
        if (phase == Phase.ENDED) return emptyList()
        return when (event) {
            Event.Connect -> if (phase == Phase.IDLE) beginAttempt(authenticate = true) else emptyList()
            Event.Stop -> onStop()
            Event.Foregrounded ->
                if (phase == Phase.RUNNING) {
                    listOf(Action.CheckAlive(generation), Action.RequestKeyframe(generation))
                } else {
                    retryNow()
                }
            Event.RetryNow -> retryNow()
            is Event.ReconnectTimer ->
                if (phase == Phase.WAITING_TO_RECONNECT && event.token == timerToken) {
                    beginAttempt(authenticate = false, automatic = true)
                } else {
                    emptyList()
                }
            Event.ReconnectRequested -> onReconnectRequested()
            is Event.AttemptSucceeded -> onAttemptSucceeded(event)
            is Event.AttemptFailed -> onAttemptFailed(event)
            is Event.ConnectionState -> if (isRunning(event.generation)) onConnectionState(event.connected) else emptyList()
            is Event.HostMessage -> if (isRunning(event.generation)) onHostMessage(event) else emptyList()
            is Event.NativeError -> if (isRunning(event.generation)) onNativeError(event) else emptyList()
            is Event.SessionEnded -> if (isRunning(event.generation)) onSessionEnded(event) else emptyList()
            is Event.VideoSize ->
                if (isRunning(event.generation) && event.width > 0 && event.height > 0) {
                    attempt = 0
                    blockedInARow = 0
                    listOf(Action.ApplyVideoSize(event.width, event.height))
                } else {
                    emptyList()
                }
            is Event.TextNotSent ->
                if (isRunning(event.generation) && event.count > 0) {
                    listOf(Action.Tell(Notice.TextNotTyped(event.count)))
                } else {
                    emptyList()
                }
        }
    }

    private fun isRunning(eventGeneration: Int) = phase == Phase.RUNNING && eventGeneration == generation

    private fun beginAttempt(
        authenticate: Boolean,
        reportConnecting: Boolean = !reconnecting,
        automatic: Boolean = false
    ): List<Action> {
        generation += 1
        phase = Phase.CONNECTING
        usesHevc = false
        lastEngineError = ""
        val start = Action.StartAttempt(generation, authenticate, allowHevc = !h264Only, automatic = automatic)
        // 重連途中畫面上留著「幾秒後重新連線」那一行，不換成「連線中」；
        // 使用者主動要求重連時例外，要讓他看到正在重新連線
        return if (reportConnecting) listOf(Action.Report(Status.Connecting), start) else listOf(start)
    }

    /** 正在等重連就馬上試；其他時候沒有事要做 */
    private fun retryNow(): List<Action> {
        if (phase != Phase.WAITING_TO_RECONNECT) return emptyList()
        return listOf(Action.CancelReconnect) + reconnectAtOnce()
    }

    private fun reconnectAtOnce(): List<Action> {
        reconnecting = true
        return listOf(Action.Report(Status.Reconnecting(attempt.coerceAtLeast(1), 0))) +
            beginAttempt(authenticate = false, automatic = true)
    }

    /**
     * 使用者要求重連（切螢幕、改串流模式）。之後的失敗照重連的規則處理：
     * 可以重試的失敗繼續退避重試，不會因為切一次螢幕就把工作階段弄丟。
     */
    private fun onReconnectRequested(): List<Action> = when (phase) {
        Phase.RUNNING -> {
            reconnecting = true
            attempt = 0
            listOf(Action.TearDown(generation)) + beginAttempt(authenticate = false, reportConnecting = true)
        }
        Phase.WAITING_TO_RECONNECT -> {
            attempt = 0
            listOf(Action.CancelReconnect) + beginAttempt(authenticate = false, reportConnecting = true)
        }
        Phase.CONNECTING -> {
            restartPending = true
            emptyList()
        }
        Phase.IDLE, Phase.ENDED -> emptyList()
    }

    private fun onStop(): List<Action> {
        restartPending = false
        val actions = mutableListOf<Action>(Action.CancelReconnect)
        if (phase == Phase.CONNECTING || phase == Phase.RUNNING) {
            actions += Action.TearDown(generation)
        }
        phase = Phase.ENDED
        return actions
    }

    private fun onAttemptSucceeded(event: Event.AttemptSucceeded): List<Action> {
        if (phase != Phase.CONNECTING || event.generation != generation) return emptyList()
        phase = Phase.RUNNING
        usesHevc = event.usesHevc
        // 嘗試進行中使用者改了螢幕或串流模式：這個工作階段的 offer 可能
        // 用的是舊參數，收掉用新參數重新 offer
        if (restartPending) {
            restartPending = false
            return onReconnectRequested()
        }
        return emptyList()
    }

    private fun onAttemptFailed(event: Event.AttemptFailed): List<Action> {
        if (phase != Phase.CONNECTING || event.generation != generation) return emptyList()
        // 失敗了就不用再為了新參數重連：下一次嘗試（或下次手動連線）會讀到新參數
        restartPending = false
        val tearDown = Action.TearDown(event.generation)
        val failure = event.failure
        return when {
            // stop() 已經在路上，等 Stop 事件來收尾
            failure == Failure.Cancelled -> listOf(tearDown)
            reconnecting && isRetryable(failure) -> listOf(tearDown) + scheduleNextReconnect()
            else -> listOf(tearDown) + end(endReasonFor(failure))
        }
    }

    private fun onConnectionState(connected: Boolean): List<Action> {
        if (!connected) return listOf(Action.Report(Status.Unstable))
        reconnecting = false
        return listOf(Action.Report(Status.Connected))
    }

    private fun onHostMessage(event: Event.HostMessage): List<Action> = when (event.kind) {
        NativeBridge.HOST_CURSOR_EMBEDDED -> listOf(Action.ApplyCursorEmbedded(event.detail == "1"))
        NativeBridge.HOST_CURSOR_SHAPE -> listOf(Action.ApplyCursorShape(event.detail))
        NativeBridge.HOST_SAS_FAIL -> listOf(Action.Tell(Notice.SasFailed))
        NativeBridge.HOST_SESSION_REPLACED -> listOf(Action.TearDown(event.generation)) + end(EndReason.TakenOver)
        NativeBridge.HOST_DIRECTION_SWITCHED ->
            listOf(Action.TearDown(event.generation)) + end(EndReason.DirectionSwitched)
        NativeBridge.HOST_DISPLAY_CHANGED -> listOf(Action.RefreshDisplays(event.generation))
        NativeBridge.HOST_CLIPBOARD_TEXT -> listOf(Action.HostText(event.detail))
        // Direct 模式是沒加密的 http：剪貼簿內容不走那條路
        NativeBridge.HOST_CLIPBOARD_CHANGED ->
            listOf(if (isDirectMode) Action.HostText("") else Action.FetchHostText)
        // 剪貼簿裡現在是檔案，之前那段文字不在了
        NativeBridge.HOST_CLIPBOARD_FILES -> listOf(Action.HostText(""), Action.HostFilesOffered(event.detail))
        // SAS 成功：看畫面就知道
        else -> emptyList()
    }

    private fun onNativeError(event: Event.NativeError): List<Action> = when (event.kind) {
        NativeBridge.ERROR_DECODER_HEVC ->
            if (usesHevc && !h264Only) {
                h264Only = true
                listOf(Action.TearDown(event.generation), Action.Tell(Notice.FallingBackToH264)) +
                    beginAttempt(authenticate = false)
            } else {
                listOf(Action.TearDown(event.generation)) + end(EndReason.DecoderFailed(event.message))
            }
        NativeBridge.ERROR_DECODER_H264 ->
            listOf(Action.TearDown(event.generation)) + end(EndReason.DecoderFailed(event.message))
        NativeBridge.ERROR_ENGINE -> {
            // 工作階段已經結束，接著會有 onSessionEnded(END_ENGINE_ERROR)；先把訊息記下來
            lastEngineError = event.message
            emptyList()
        }
        else -> emptyList()
    }

    private fun onSessionEnded(event: Event.SessionEnded): List<Action> {
        val tearDown = Action.TearDown(event.generation)
        return when (event.reason) {
            NativeBridge.END_CONNECTION_LOST -> {
                reconnecting = true
                listOf(tearDown) + scheduleNextReconnect()
            }
            NativeBridge.END_NO_ANSWER -> listOf(tearDown) + reconnectAtOnce()
            NativeBridge.END_NEVER_CONNECTED -> {
                blockedInARow += 1
                listOf(tearDown) +
                    if (blockedInARow >= BLOCKED_LIMIT) end(EndReason.VideoBlocked) else reconnectAtOnce()
            }
            NativeBridge.END_ENGINE_ERROR -> listOf(tearDown) + end(EndReason.EngineFailed(lastEngineError))
            else -> listOf(tearDown) + end(EndReason.ClosedUnexpectedly)
        }
    }

    private fun scheduleNextReconnect(): List<Action> {
        val delay = reconnectDelayMs(attempt, isDirectMode)
        if (delay < 0) return end(EndReason.GaveUpReconnecting)
        attempt += 1
        timerToken += 1
        phase = Phase.WAITING_TO_RECONNECT
        return listOf(
            Action.ScheduleReconnect(timerToken, delay),
            Action.Report(Status.Reconnecting(attempt, delay))
        )
    }

    private fun end(reason: EndReason): List<Action> {
        phase = Phase.ENDED
        return listOf(Action.Report(Status.Ended(reason)))
    }

    companion object {
        /** HTTP 通、UDP 不通，試幾次才下結論 */
        private const val BLOCKED_LIMIT = 2

        enum class Access { FULL, VIEW_ONLY, NO_PICTURE }

        /**
         * Mac 的兩個權限是分開的：沒有螢幕錄製就沒有畫面，沒有輔助使用只是不能操作，還是看得到。
         * Windows 和 Linux 沒有這兩種權限，欄位寫什麼都當成可以。
         */
        fun access(platform: String, screenRecording: Boolean, accessibility: Boolean): Access = when {
            !platform.equals("macos", ignoreCase = true) -> Access.FULL
            !screenRecording -> Access.NO_PICTURE
            !accessibility -> Access.VIEW_ONLY
            else -> Access.FULL
        }

        /** 真 host 實測過的主機版本（`/api/status` 的 `update.current`） */
        const val VERIFIED_HOST_VERSION = "2.1.0"

        /** Protocol 已逐項查核到的版本，尚未對真 host 實測，不要當成已驗證 */
        const val PROTOCOL_CHECKED_HOST_VERSION = "2.4.0"

        /** 已知的版本：實測過的 + protocol 查核過的（2.2.0 / 2.3.0 / 2.3.1） */
        val KNOWN_HOST_VERSIONS = setOf("2.1.0", "2.2.0", "2.3.0", "2.3.1", "2.3.2", "2.4.0")

        /** 主機版本提醒分級：查核過但未實測跳輕提醒，未知版本跳重提醒 */
        enum class HostVersionNotice { PROTOCOL_CHECKED, UNVERIFIED }

        /** 空字串（主機沒報版本）與實測過的版本不提醒 */
        fun hostVersionNotice(version: String): HostVersionNotice? {
            val v = version.trim().let {
                if (it.startsWith("v") || it.startsWith("V")) it.drop(1) else it
            }
            return when {
                v.isEmpty() || v == VERIFIED_HOST_VERSION -> null
                v in KNOWN_HOST_VERSIONS -> HostVersionNotice.PROTOCOL_CHECKED
                else -> HostVersionNotice.UNVERIFIED
            }
        }

        fun isKnownHostVersion(version: String): Boolean =
            hostVersionNotice(version) != HostVersionNotice.UNVERIFIED

        /** 重連途中，這種失敗值不值得再試一次 */
        fun isRetryable(failure: Failure): Boolean = when (failure) {
            Failure.Network, Failure.NoLocalAddress -> true
            is Failure.Http -> failure.status >= 500
            is Failure.StartRejected -> failure.code == NativeBridge.START_FAILED
            else -> false
        }

        fun endReasonFor(failure: Failure): EndReason = when (failure) {
            is Failure.Http ->
                if (failure.status == 401) EndReason.NeedToken else EndReason.HostRefused(failure.status, failure.detail)
            Failure.TakenOver -> EndReason.TakenOver
            Failure.Network -> EndReason.Unreachable
            Failure.BadResponse -> EndReason.BadResponse
            Failure.HostNotReady -> EndReason.HostNotReady
            Failure.NoDisplay -> EndReason.NoDisplay
            Failure.NoLocalAddress -> EndReason.NoLocalAddress
            is Failure.StartRejected -> EndReason.StartFailed(failure.code)
            Failure.Cancelled -> EndReason.ClosedUnexpectedly
            is Failure.Unexpected -> EndReason.Unexpected(failure.what)
        }
    }
}
