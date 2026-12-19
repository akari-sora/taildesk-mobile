package com.taildesk.mobile

import android.content.Context
import android.os.Handler
import android.os.Looper
import org.json.JSONException
import java.io.IOException
import java.util.ArrayDeque
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.min

/**
 * 從頭到尾管一次連線：認證 → `/api/status` → 設定主機平台 → 查本機位址和解碼能力 → prepareSession
 * → `/api/offer` → startAndroidSession，以及之後的重連、HEVC 退回 H.264 和收尾。
 * 「接下來要做什麼」由 [SessionLogic] 決定，這裡只照做。
 *
 * 一個物件只用一次：[start] 一次，[stop] 之後就丟掉，要再連就建一個新的。
 * 這個檔案沒有編譯過，也沒有在裝置上跑過。
 *
 * 三種執行緒：
 * - 主執行緒：建構、[start]、[stop]、[onForeground]、[sendText]、[tapKey]、[sendSas]、[setTextInputMode]，還有所有碰 View 和 [Callbacks] 的地方。
 * - 工作執行緒（單一條）：所有會等的事（HTTP、prepare、start、destroy）和 [SessionLogic]。事件在這裡一個一個處理。
 * - 原生的 IO 執行緒：[NativeListener] 的回呼。只把事件丟給工作執行緒就回去，不等任何東西、不碰 handle。
 *
 * handle 的安全：
 * - 原生 handle 只會包在 [SessionHandle] 裡。destroy 只在工作執行緒上、經過 [tearDown] 做，
 *   [SessionHandle] 保證只做一次，而且之後任何執行緒（View 的觸控、Surface 回呼、這裡的輸入函式）
 *   再用同一個物件都是空動作。
 * - [stop] 之後主執行緒上不會再有任何 [Callbacks] 或 View 的更新（[closed]）。
 */
class SessionController(
    context: Context,
    private val view: RemoteSessionView,
    private val endpoint: HostEndpoint,
    token: String?,
    private val callbacks: Callbacks,
    /** 使用者選的文字輸入模式；null 是沒選過，依主機平台決定。之後可用 [setTextInputMode] 改 */
    initialTextInputMode: TextInputMode? = null,
    /** 使用者上次在這台主機選的螢幕 id；null 是沒選過，用主螢幕。之後可用 [switchDisplay] 改 */
    initialDisplayId: String? = null,
    /** 串流模式（offer 的 fps 和碼率）。之後可用 [setStreamMode] 改 */
    initialStreamMode: StreamMode = StreamMode.STANDARD
) {
    /** 都在主執行緒上呼叫；[stop] 之後不會再被呼叫 */
    interface Callbacks {
        fun onStatus(status: SessionLogic.Status)
        fun onNotice(notice: SessionLogic.Notice)

        /**
         * 每次讀到 `/api/status` 都會呼叫；platform 是 "macos"、"windows"、"linux" 或別的字串，
         * displays 是主機的全部螢幕，currentDisplayId 是這次嘗試實際要用的那台（沒有螢幕時是空字串）
         */
        fun onHostInfo(
            platform: String,
            hostVersion: String,
            hostName: String,
            displays: List<HostDisplay>,
            currentDisplayId: String,
            statusUrl: String = "",
            lan: List<Discovery.LanInterface> = emptyList(),
            wakeablePeers: List<Discovery.WakeablePeer> = emptyList()
        )
    }

    private class ActiveSession(val generation: Int, val handle: SessionHandle) {
        /** 主機回的 sessionID；offer 成功之後才有 */
        var remoteId: String? = null
    }

    /** 連線嘗試中途不能再往下做 */
    private class Abort(val failure: SessionLogic.Failure) : Exception()

    private val appContext: Context = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val worker: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "taildesk-session") }
    private val api = TailRemoteApiClient(endpoint.url)

    /** 穩定裝置 ID，第一次連線時產生並存安全儲存，之後每次 offer 都帶同一個 */
    private val clientId: String by lazy { ClientId.getOrCreate(SecureStore(appContext)) }

    /** 使用者另外填的 token；沒填就用網址裡的（由 [TailRemoteApiClient] 自己取）。只留在記憶體裡，不寫紀錄 */
    private val token: String? = token?.trim()?.takeIf { it.isNotEmpty() }

    // ---- 只在主執行緒上用 ----
    private var started = false
    private var closed = false

    // ---- 跨執行緒 ----
    /** [stop] 設成 true，進行中的連線嘗試在每一步之間會看 */
    @Volatile
    private var cancelled = false

    /** 目前可以收輸入的 handle；工作執行緒寫，主執行緒讀 */
    @Volatile
    private var liveHandle: SessionHandle? = null

    /** 使用者選的文字輸入模式；主執行緒寫（切換時），工作執行緒讀（每次連線套用） */
    @Volatile
    private var textInputMode: TextInputMode? = initialTextInputMode

    /** 使用者選的螢幕 id；主執行緒寫（切換時），工作執行緒讀（每次嘗試挑螢幕） */
    @Volatile
    private var preferredDisplayId: String? = initialDisplayId?.trim()?.takeIf { it.isNotEmpty() }

    /** 串流模式；主執行緒寫，工作執行緒讀（每次 offer） */
    @Volatile
    private var streamMode: StreamMode = initialStreamMode

    /** 最近一次 `/api/status` 的平台；剪貼簿打字還原文字模式時要知道「自動」是哪一種 */
    @Volatile
    private var hostPlatform: String? = null

    // ---- 只在工作執行緒上用 ----
    private val logic = SessionLogic(endpoint.isDirectMode) { attempt, isDirectMode ->
        NativeBridge.reconnectDelayMs(attempt, isDirectMode)
    }
    private val events = ArrayDeque<SessionLogic.Event>()
    private var draining = false
    private var active: ActiveSession? = null

    /** 已經收掉、還沒向主機 DELETE 的工作階段 */
    private val pendingDeletes = ArrayList<String>()
    private var reconnectTimer: ScheduledFuture<*>? = null
    private var deviceHevcLevel = -1

    /** 已經提醒過「選的螢幕不在了」的 id；同一台不要每次重連都跳一次提示 */
    private var notifiedMissingDisplayId: String? = null

    // ------------------------------------------------------------------
    // 主執行緒上的入口
    // ------------------------------------------------------------------

    fun start() {
        if (started || closed) return
        started = true
        submit(SessionLogic.Event.Connect)
    }

    /**
     * 結束。回來之後不會再有 [Callbacks]，View 也已經解除綁定；
     * 原生 handle 的 destroy 和主機上工作階段的 DELETE 在工作執行緒上接著做
     * （進行中的 HTTP 請求要等它回來或逾時，最久約十秒）。可以重複呼叫。
     */
    fun stop() {
        if (closed) return
        closed = true
        cancelled = true
        liveHandle = null
        view.bindSession(null)
        try {
            worker.execute {
                dispatch(SessionLogic.Event.Stop)
                // dispatch 已經把重連的計時取消、handle 收掉、DELETE 送出
                worker.shutdown()
            }
        } catch (e: RejectedExecutionException) {
            // 工作執行緒已經關了：代表之前收過尾
        }
    }

    /** App 回到前景：向主機要一張關鍵幀 */
    fun onForeground() {
        if (closed) return
        submit(SessionLogic.Event.Foregrounded)
    }

    /** 送出已經確定的文字。沒有可用的工作階段時回 false */
    fun sendText(text: String): Boolean {
        if (closed) return false
        // 原生那邊遇到 U+0000 會整段不送
        val clean = text.replace("\u0000", "")
        if (clean.isEmpty()) return false
        return liveHandle?.use { NativeBridge.sendText(it, clean) } != null
    }

    /** 按一下再放開一個鍵。code 是 W3C KeyboardEvent.code，例如 "Enter"、"Backspace" */
    fun tapKey(code: String): Boolean {
        if (closed) return false
        return liveHandle?.use {
            NativeBridge.sendKey(it, true, false, code)
            NativeBridge.sendKey(it, false, false, code)
        } != null
    }

    /**
     * 只送一個鍵的按下或放開，給黏著的修飾鍵用：按下之後要等下一個鍵送完才放開。
     * code 是 W3C KeyboardEvent.code，例如 "ControlLeft"。沒有可用的工作階段時回 false
     */
    fun sendKey(code: String, down: Boolean): Boolean {
        if (closed) return false
        return liveHandle?.use { NativeBridge.sendKey(it, down, false, code) } != null
    }

    /** 設定之後送出的按鍵和滑鼠事件要帶的修飾鍵（NativeBridge.MOD_* 的組合） */
    fun setModifiers(mods: Int): Boolean {
        if (closed) return false
        return liveHandle?.use { NativeBridge.setModifiers(it, mods) } != null
    }

    /**
     * 切換文字輸入模式。活著的工作階段馬上生效，之後的重連也套用同一個選擇。
     * 還沒連上時先記著，連上時套用，所以這裡不回傳送出與否。
     */
    fun setTextInputMode(mode: TextInputMode) {
        textInputMode = mode
        if (closed) return
        liveHandle?.use { NativeBridge.setTextInputMode(it, mode.nativeValue) }
    }

    /** 要主機送 Ctrl+Alt+Del。只有 Windows 主機支援，呼叫端自己看平台 */
    fun sendSas(): Boolean {
        if (closed) return false
        return liveHandle?.use { NativeBridge.sendSas(it) } != null
    }

    /**
     * 切換螢幕。協定裡螢幕只在 offer 當下決定（displayID），沒有已驗證的
     * 連線中熱切換，所以這裡記下選擇並立刻重連，新的 offer 用新螢幕。
     * 畫面先解除綁定：游標回中央、縮放重置，不要把上一台螢幕的
     * 游標位置和縮放帶到新螢幕上。還沒開始或已經結束時回 false。
     */
    fun switchDisplay(displayId: String): Boolean {
        if (closed || !started) return false
        val id = displayId.trim()
        if (id.isEmpty()) return false
        preferredDisplayId = id
        // 主執行緒上直接解除綁定，順序保證在下一次嘗試綁新 handle 之前
        view.bindSession(null)
        submit(SessionLogic.Event.ReconnectRequested)
        return true
    }

    /**
     * 改串流模式。fps 和碼率一樣只在 offer 當下決定，
     * 連線中改就立刻重連套用（不重置游標和縮放，螢幕沒換）。
     * 還沒開始時只記下選擇，下一次連線套用。
     */
    fun setStreamMode(mode: StreamMode) {
        streamMode = mode
        if (closed || !started) return
        submit(SessionLogic.Event.ReconnectRequested)
    }

    /**
     * 把一段文字逐字打過去：暫時切到按鍵模式送出，再還原原本的模式。
     * 鎖定畫面的密碼欄不收文字注入、但收按鍵事件，這條路才打得進去。
     * 打不出去的字元（非 ASCII 等）由原生跳過並用 onTextNotSent 回報，
     * 和一般按鍵模式打字一樣。沒有可用的工作階段時回 false。
     *
     * 三個命令（切模式、送文字、還原）進同一條原生命令佇列、照順序處理，
     * 所以還原不會搶在文字前面。還原時如果使用者沒選過模式（自動），
     * 還原成依平台算出來的那一種；這個 handle 之後就固定是那一種，
     * 但下一次連線是新的 handle、重新依平台決定，行為和自動一樣。
     */
    fun typeClipboardText(text: String): Boolean {
        if (closed) return false
        val clean = text.replace("\u0000", "")
        if (clean.isEmpty()) return false
        val restore = textInputMode ?: if (hostPlatform.equals("linux", ignoreCase = true)) {
            TextInputMode.KEYS
        } else {
            TextInputMode.TEXT
        }
        return liveHandle?.use {
            NativeBridge.setTextInputMode(it, TextInputMode.KEYS.nativeValue)
            NativeBridge.sendText(it, clean)
            NativeBridge.setTextInputMode(it, restore.nativeValue)
        } != null
    }

    // ------------------------------------------------------------------
    // 事件
    // ------------------------------------------------------------------

    /** 任何執行緒都可以呼叫；不會等 */
    private fun submit(event: SessionLogic.Event) {
        try {
            worker.execute { dispatch(event) }
        } catch (e: RejectedExecutionException) {
            // 已經 stop：晚到的事件直接丟掉
        }
    }

    /** 工作執行緒。處理事件的途中又產生的事件排在後面，不會巢狀處理 */
    private fun dispatch(event: SessionLogic.Event) {
        events.add(event)
        if (draining) return
        draining = true
        try {
            while (true) {
                val next = events.poll() ?: break
                for (action in logic.handle(next)) perform(action)
            }
        } finally {
            draining = false
        }
        if (logic.phase == SessionLogic.Phase.ENDED) flushDeletes()
    }

    private fun perform(action: SessionLogic.Action) {
        when (action) {
            is SessionLogic.Action.StartAttempt -> runAttempt(action)
            is SessionLogic.Action.TearDown -> tearDown(action.generation)
            is SessionLogic.Action.ScheduleReconnect -> {
                reconnectTimer?.cancel(false)
                val timerToken = action.token
                // 明寫 Runnable：schedule 另有收 Callable 的版本
                reconnectTimer = worker.schedule(
                    Runnable { dispatch(SessionLogic.Event.ReconnectTimer(timerToken)) },
                    action.delayMs,
                    TimeUnit.MILLISECONDS
                )
            }
            SessionLogic.Action.CancelReconnect -> {
                reconnectTimer?.cancel(false)
                reconnectTimer = null
            }
            is SessionLogic.Action.RequestKeyframe -> {
                val current = active
                if (current != null && current.generation == action.generation) {
                    current.handle.use { NativeBridge.requestKeyframe(it) }
                }
            }
            is SessionLogic.Action.ApplyVideoSize -> postMain { view.setVideoSize(action.width, action.height) }
            is SessionLogic.Action.ApplyCursorEmbedded -> postMain { view.setCursorEmbedded(action.embedded) }
            is SessionLogic.Action.Report -> postMain { callbacks.onStatus(action.status) }
            is SessionLogic.Action.Tell -> postMain { callbacks.onNotice(action.notice) }
        }
    }

    private fun postMain(block: () -> Unit) {
        mainHandler.post {
            if (!closed) block()
        }
    }

    // ------------------------------------------------------------------
    // 一次連線嘗試（工作執行緒）
    // ------------------------------------------------------------------

    private fun runAttempt(start: SessionLogic.Action.StartAttempt) {
        val generation = start.generation
        val failure: SessionLogic.Failure? = try {
            attempt(start)
            null
        } catch (abort: Abort) {
            abort.failure
        } catch (e: HttpStatusException) {
            SessionLogic.Failure.Http(e.status)
        } catch (e: IOException) {
            SessionLogic.Failure.Network
        } catch (e: JSONException) {
            SessionLogic.Failure.BadResponse
        } catch (e: LinkageError) {
            // JNI 名稱或簽名對不上、函式庫沒載入
            SessionLogic.Failure.Unexpected("native")
        } catch (e: Exception) {
            // 只留類別名稱：例外訊息裡可能有網址
            SessionLogic.Failure.Unexpected(e.javaClass.simpleName)
        }
        if (failure != null) {
            tearDown(generation)
            events.add(SessionLogic.Event.AttemptFailed(generation, failure))
        }
    }

    /** 成功時自己把 AttemptSucceeded 排進去；失敗用例外出去 */
    private fun attempt(start: SessionLogic.Action.StartAttempt) {
        val generation = start.generation
        checkNotCancelled()

        if (start.authenticate) {
            // Serve 模式或沒有 token 時這一步什麼都不做
            if (token == null) api.authenticateIfNeeded() else api.authenticateIfNeeded(token)
            checkNotCancelled()
        }

        val status = api.fetchStatus()
        checkNotCancelled()
        hostPlatform = status.platform
        // 這次要用哪台螢幕：使用者選的那台還在就用它，不在就退回主螢幕並提醒一次
        val preferred = preferredDisplayId
        val display = Displays.choose(status.displays, preferred)
        if (Displays.preferredMissing(status.displays, preferred)) {
            if (notifiedMissingDisplayId != preferred) {
                notifiedMissingDisplayId = preferred
                postMain { callbacks.onNotice(SessionLogic.Notice.PreferredDisplayMissing) }
            }
        } else {
            notifiedMissingDisplayId = null
        }
        postMain {
            callbacks.onHostInfo(
                status.platform,
                status.hostVersion,
                status.hostName,
                status.displays,
                display?.id ?: "",
                status.statusUrl,
                status.lan,
                status.wakeablePeers
            )
        }
        if (!status.permissionsReady) throw Abort(SessionLogic.Failure.HostNotReady)
        if (display == null) throw Abort(SessionLogic.Failure.NoDisplay)

        // 主機連得到：先把上一個工作階段關掉，再送新的 offer
        flushDeletes()
        checkNotCancelled()

        val hevcLevel = if (start.allowHevc && status.supportsHevc) hardwareHevcLevel() else 0
        val (maxWidth, maxHeight) = requestedViewport()
        val packed = NativeBridge.prepareSession(!endpoint.isDirectMode, false, localAddressHint(), hevcLevel)
        val separator = packed?.indexOf('|') ?: -1
        if (packed == null || separator <= 0) throw Abort(SessionLogic.Failure.Unexpected("prepare"))
        // 指標值是無號十進位，可能超過 Long.MAX_VALUE（見 NativeBridge.prepareSession 的說明）
        val raw = packed.substring(0, separator).toULongOrNull()?.toLong()
            ?: throw Abort(SessionLogic.Failure.Unexpected("prepare"))
        if (raw == 0L) throw Abort(SessionLogic.Failure.NoLocalAddress)
        val offerSdp = packed.substring(separator + 1)

        val handle = SessionHandle(raw)
        val session = ActiveSession(generation, handle)
        // 從這裡開始，失敗或取消都由 tearDown(generation) 收掉這個 handle
        active = session
        if (offerSdp.isEmpty()) throw Abort(SessionLogic.Failure.Unexpected("prepare"))

        handle.use {
            NativeBridge.setHostPlatform(it, status.platform)
            // 使用者選過的模式要在啟動前套好，第一段文字就照對的方式送；
            // 沒選過就不下發，依主機平台決定
            textInputMode?.let { mode -> NativeBridge.setTextInputMode(it, mode.nativeValue) }
            NativeBridge.setRequestedViewport(it, maxWidth, maxHeight)
        }
        // 啟動之前送進去的輸入和關鍵幀要求，原生那邊會安靜地略過
        liveHandle = handle
        // 上面讀模式和這裡賦值之間使用者可能切換了模式：那時 liveHandle 還是舊的，
        // 切換只存進欄位、沒下發到這個 handle。賦值後重讀一次最新選擇套上；
        // 之後的切換會直接打到 liveHandle，不會再漏。原生那邊啟動前會先存著。
        textInputMode?.let { mode -> handle.use { NativeBridge.setTextInputMode(it, mode.nativeValue) } }
        postMain { view.bindSession(handle) }

        val (remoteId, answerSdp) = api.sendOffer(
            offerSdp,
            display.id,
            streamMode,
            hevcLevel,
            maxWidth,
            maxHeight,
            clientId
        )
        session.remoteId = remoteId
        checkNotCancelled()

        val code = handle.use { NativeBridge.startAndroidSession(it, answerSdp, NativeListener(generation)) }
            ?: NativeBridge.START_NOT_PREPARED
        if (code != NativeBridge.START_OK) throw Abort(SessionLogic.Failure.StartRejected(code))

        // 這一行排在這個工作階段任何回呼之前：回呼要等這個工作執行緒的工作做完才輪得到
        events.add(SessionLogic.Event.AttemptSucceeded(generation, hevcLevel > 0))
    }

    private fun checkNotCancelled() {
        if (cancelled) throw Abort(SessionLogic.Failure.Cancelled)
    }

    /**
     * 把這個編號的工作階段收掉：先 destroy 原生 handle（等 IO 執行緒結束，之後不會再有它的回呼，
     * 解碼器也放開了 Surface），主機上的工作階段記下來，等 [flushDeletes] 去 DELETE。
     * 編號不是目前這一個就什麼都不做，所以可以重複呼叫。
     */
    private fun tearDown(generation: Int) {
        val session = active ?: return
        if (session.generation != generation) return
        active = null
        if (liveHandle === session.handle) liveHandle = null
        session.handle.destroy()
        session.remoteId?.let { pendingDeletes.add(it) }
    }

    /**
     * 向主機 DELETE 已經收掉的工作階段，盡力而為：送不到就算了，主機的 ICE consent 檢查會自己回收。
     * 在下一次 offer 之前（確定主機連得到之後）和整個結束時呼叫，
     * 不在連線剛斷的當下做，免得主機連不到時白等一次逾時、拖慢重連。
     */
    private fun flushDeletes() {
        if (pendingDeletes.isEmpty()) return
        val ids = ArrayList(pendingDeletes)
        pendingDeletes.clear()
        for (id in ids) api.deleteSessionBestEffort(id)
    }

    private fun hardwareHevcLevel(): Int {
        if (deviceHevcLevel < 0) {
            // 查不到解碼器清單就當成沒有硬體 HEVC，只提 H.264
            deviceHevcLevel = try {
                TailscaleNetProbe.queryHardwareHevcLevelId()
            } catch (e: RuntimeException) {
                0
            }
        }
        return deviceHevcLevel
    }

    /**
     * 補給原生那邊當候選位址的本機位址（原生自己也會列舉介面，這只是多一個來源）。
     * Serve 模式或主機位址在 Tailscale 網段時給 Tailscale 的位址，否則給 Wi-Fi 或有線網路的位址；找不到就給 null。
     */
    private fun localAddressHint(): String? {
        val tailscale = TailscaleNetProbe.findTailscaleVpnIpv4(appContext)
        if (!endpoint.isDirectMode || HostEndpoint.isTailscaleIpv4(endpoint.host)) return tailscale
        return TailscaleNetProbe.findLanIpv4(appContext) ?: tailscale
    }

    /**
     * offer 裡要求的畫面上限：螢幕的實際像素，長邊當寬、短邊當高（主機的螢幕多半是橫的，
     * 手機轉成橫向時才不會糊），取偶數，夾在主機接受的 320 到 16384 之間。
     */
    private fun requestedViewport(): Pair<Int, Int> {
        val metrics = appContext.resources.displayMetrics
        val longSide = max(metrics.widthPixels, metrics.heightPixels)
        val shortSide = min(metrics.widthPixels, metrics.heightPixels)
        fun fit(value: Int) = (value.coerceIn(MIN_VIEWPORT, MAX_VIEWPORT) / 2) * 2
        return fit(longSide) to fit(shortSide)
    }

    /**
     * 原生 IO 執行緒上的回呼。每個方法只把事件交給工作執行緒就回去：
     * 不等東西、不碰 View、不呼叫任何帶 handle 的函式。
     * 編號不是目前這一個的事件，[SessionLogic] 會略過。
     */
    private inner class NativeListener(private val generation: Int) : NativeBridge.Listener {
        override fun onConnectionState(connected: Boolean) =
            submit(SessionLogic.Event.ConnectionState(generation, connected))

        override fun onHostMessage(kind: Int, detail: String) {
            // 只有「游標有沒有畫進影像」的內容是 0 或 1，其他種類只記長度
            DebugLog.d {
                val shown = if (kind == NativeBridge.HOST_CURSOR_EMBEDDED) detail else "len=${detail.length}"
                "hostMessage kind=$kind $shown"
            }
            submit(SessionLogic.Event.HostMessage(generation, kind, detail))
        }

        override fun onError(kind: Int, message: String) =
            submit(SessionLogic.Event.NativeError(generation, kind, message))

        override fun onSessionEnded(reason: Int) =
            submit(SessionLogic.Event.SessionEnded(generation, reason))

        override fun onVideoSize(width: Int, height: Int) =
            submit(SessionLogic.Event.VideoSize(generation, width, height))

        override fun onTextNotSent(count: Int) =
            submit(SessionLogic.Event.TextNotSent(generation, count))
    }

    private companion object {
        const val MIN_VIEWPORT = 320
        const val MAX_VIEWPORT = 16384
    }
}
