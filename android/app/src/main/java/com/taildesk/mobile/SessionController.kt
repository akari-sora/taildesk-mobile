package com.taildesk.mobile

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.os.Handler
import android.os.Looper
import org.json.JSONException
import java.io.IOException
import java.util.ArrayDeque
import java.util.Optional
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * 從頭到尾管一次連線：認證 → `/api/status` → 設定主機平台 → 查本機位址和解碼能力 → prepareSession
 * → `/api/offer` → startAndroidSession，以及之後的重連、HEVC 退回 H.264 和收尾。
 * 「接下來要做什麼」由 [SessionLogic] 決定，這裡只照做。
 *
 * 一個物件只用一次：[start] 一次，[stop] 之後就丟掉，要再連就建一個新的。
 *
 * 四種執行緒：
 * - 主執行緒：建構、[start]、[stop]、[onForeground]、[sendText]、[tapKey]、[sendSas]、[setTextInputMode]，還有所有碰 View 和 [Callbacks] 的地方。
 * - 工作執行緒（單一條）：所有會等的事（HTTP、prepare、start、destroy）和 [SessionLogic]。事件在這裡一個一個處理。
 * - 換設定的執行緒（單一條）：連線中換螢幕、換畫質的 HTTP。做完把結果交回工作執行緒。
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
    initialStreamMode: StreamMode = StreamMode.STANDARD,
    /** 畫面要多大。之後可用 [setPictureChoice] 改 */
    initialPictureChoice: PictureChoice = PictureChoice.DEFAULT,
    /** 要不要主機的聲音。之後可用 [setSound] 改 */
    hostSound: Boolean = false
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

        /** 沒有重連就換好了螢幕或畫質 */
        fun onStreamChanged()

        /** 主機上複製了文字；空字串代表主機的剪貼簿現在沒有文字。內容可能是密碼，不要寫紀錄 */
        fun onHostText(text: String)

        /** 主機上複製了檔案，要使用者按了才拿 */
        fun onHostFiles(files: List<HostFile>)
    }

    /** @property params 主機現在用的（或已經請它換成的）參數 */
    private class ActiveSession(
        val generation: Int,
        val handle: SessionHandle,
        var params: StreamParams,
        val usesHevc: Boolean
    ) {
        /** 主機回的 sessionID；offer 成功之後才有 */
        var remoteId: String? = null
    }

    /** 連線嘗試中途不能再往下做 */
    private class Abort(val failure: SessionLogic.Failure) : Exception()

    private val appContext: Context = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val worker: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "taildesk-session") }

    /** 連線中換螢幕、換畫質、重讀螢幕清單的請求：主機可能要好幾秒才回，不能卡住 [worker] */
    private val changes: ExecutorService = Executors.newSingleThreadExecutor { r -> Thread(r, "taildesk-changes") }
    private val api = TailRemoteApiClient(endpoint.url)

    /** 穩定裝置 ID，第一次連線時產生並存安全儲存，之後每次 offer 都帶同一個 */
    private val clientId: String by lazy { ClientId.getOrCreate(SecureStore(appContext)) }

    /** 使用者另外填的 token；沒填就用網址裡的（由 [TailRemoteApiClient] 自己取）。只留在記憶體裡，不寫紀錄 */
    private val token: String? = token?.trim()?.takeIf { it.isNotEmpty() }

    /** 主機的聲音；null 是沒開，邀請裡就不要。主執行緒寫，工作執行緒和原生的 IO 執行緒讀 */
    @Volatile
    private var soundPlayer = if (hostSound) SoundPlayer(appContext) else null

    /** 只看不動：打字、按鍵和貼上都不送（滑鼠和手指在 [RemoteSessionView.viewOnly]） */
    @Volatile
    var viewOnly = false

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

    /** 串流模式和畫面大小；主執行緒寫，工作執行緒讀 */
    @Volatile
    private var streamMode: StreamMode = initialStreamMode

    @Volatile
    private var pictureChoice: PictureChoice = initialPictureChoice

    /** 最近一次 `/api/status` 的平台；剪貼簿打字還原文字模式時要知道「自動」是哪一種 */
    @Volatile
    private var hostPlatform: String? = null

    /** 主機沒有回應。原生那邊這時會丟掉新的輸入，所以這裡回報沒送出，打好的字才會留在輸入框 */
    @Volatile
    private var hostSilent = false

    /** 目前的工作階段在主機上的編號；工作執行緒寫，連線面板問路徑時讀 */
    @Volatile
    private var liveRemoteId: String? = null

    /** 給連線面板的數字；原生的 IO 執行緒和工作執行緒寫，主執行緒讀。各自是最新的一份，不必是同一瞬間 */
    @Volatile
    private var latestStats: LiveStats? = null

    @Volatile
    private var latestDecoderStats: DecoderStats? = null

    @Volatile
    private var latestPicture: Pair<Int, Int>? = null

    // ---- 只在工作執行緒上用 ----
    private val logic = SessionLogic(endpoint.isDirectMode) { attempt, isDirectMode ->
        NativeBridge.reconnectDelayMs(attempt, isDirectMode)
    }
    private val events = ArrayDeque<SessionLogic.Event>()
    private var draining = false
    private var active: ActiveSession? = null

    /** 最近一次讀到的螢幕清單 */
    private var displays: List<HostDisplay> = emptyList()

    /** 自動重連前用來看是不是被別的裝置接手了 */
    private val takeover = Takeover()

    /** 已經收掉、還沒向主機 DELETE 的工作階段 */
    private val pendingDeletes = ArrayList<String>()
    private var reconnectTimer: ScheduledFuture<*>? = null
    private var deviceHevcLevel = -1
    private val decoderLimits = HashMap<Boolean, Optional<PixelSize>>()

    /** 主機剪貼簿的第幾次更新：慢慢拿回來的舊內容不能蓋掉新的 */
    @Volatile
    private var hostTextNumber = 0
    private val hostTextFetch = LatestOnly()

    /** 已經提醒過「選的螢幕不在了」的 id；同一台不要每次重連都跳一次提示 */
    private var notifiedMissingDisplayId: String? = null

    // ------------------------------------------------------------------
    // 主執行緒上的入口
    // ------------------------------------------------------------------

    fun start() {
        if (started || closed) return
        started = true
        wifi.hold(true)
        submit(SessionLogic.Event.Connect)
        connectivity?.registerDefaultNetworkCallback(networkChanged)
    }

    private val connectivity = appContext.getSystemService(ConnectivityManager::class.java)
    private val wifi = FastWifi(appContext)

    /** 註冊當下和每次換網路都會來一次；正在等重連時才有作用 */
    private val networkChanged = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = submit(SessionLogic.Event.RetryNow)
    }

    /** 「現在試」：不等重連的倒數 */
    fun retryNow() {
        if (closed) return
        submit(SessionLogic.Event.RetryNow)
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
        wifi.hold(false)
        if (started) runCatching { connectivity?.unregisterNetworkCallback(networkChanged) }
        soundPlayer?.release()
        view.bindSession(null)
        try {
            worker.execute {
                dispatch(SessionLogic.Event.Stop)
                // dispatch 已經把重連的計時取消、handle 收掉、DELETE 送出
                worker.shutdown()
                changes.shutdown()
            }
        } catch (e: RejectedExecutionException) {
            // 工作執行緒已經關了：代表之前收過尾
        }
    }

    /** App 回到前景：看主機還在不在，要一張關鍵幀；正在等重連就馬上試 */
    fun onForeground() {
        if (closed) return
        soundPlayer?.setForeground(true)
        if (started) wifi.hold(true)
        submit(SessionLogic.Event.Foregrounded)
    }

    /** App 到背景：聲音停掉，回到前景再繼續 */
    fun onBackground() {
        soundPlayer?.setForeground(false)
        wifi.hold(false)
    }

    /**
     * 開或關主機的聲音，不用重連。關是這邊不播：主機沒有停送的方法，下一次連線才不要。
     * 開的時候這條連線還沒有聲音就跟主機要一條；主機不肯的話照新的選擇重連。
     */
    fun setSound(on: Boolean) {
        if (closed || on == (soundPlayer != null)) return
        soundPlayer?.release()
        soundPlayer = if (on) SoundPlayer(appContext) else null
        if (!on) return
        onWorker { active?.handle?.use { NativeBridge.offerSound(it) } }
    }

    /** 連線面板的數字 */
    fun connectionNumbers() = ConnectionNumbers(latestStats, latestDecoderStats, latestPicture)

    /** 問主機這個工作階段走哪條路徑。會等網路，不要在主執行緒呼叫；沒有工作階段或主機沒報是 null */
    fun networkPath(): String? = liveRemoteId?.let { api.fetchNetworkPath(it) }

    /** 送出已經確定的文字。沒有可用的工作階段時回 false */
    fun sendText(text: String): Boolean {
        if (!takesInput) return false
        // 原生那邊遇到 U+0000 會整段不送
        val clean = text.replace("\u0000", "")
        if (clean.isEmpty()) return false
        return liveHandle?.use { NativeBridge.sendText(it, clean) } != null
    }

    /** 按一下再放開一個鍵。code 是 W3C KeyboardEvent.code，例如 "Enter"、"Backspace" */
    fun tapKey(code: String): Boolean {
        if (!takesInput) return false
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
        if (closed || (down && !takesInput)) return false
        return liveHandle?.use { NativeBridge.sendKey(it, down, false, code) } != null
    }

    /** 設定之後送出的按鍵和滑鼠事件要帶的修飾鍵（NativeBridge.MOD_* 的組合） */
    fun setModifiers(mods: Int): Boolean {
        // 現在不送輸入（僅觀看、沒有回應）的話只能放開，不能多按：多按的會留到之後的點擊上
        if (closed || (mods and modifiers.inv() != 0 && !takesInput)) return false
        modifiers = mods
        return liveHandle?.use { NativeBridge.setModifiers(it, mods) } != null
    }

    /** 最近一次 [setModifiers] 的值 */
    @Volatile
    private var modifiers = 0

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
        if (!takesInput) return false
        return liveHandle?.use { NativeBridge.sendSas(it) } != null
    }

    /** 切換螢幕，做得到就不重連。還沒開始或已經結束時回 false */
    fun switchDisplay(displayId: String): Boolean {
        if (closed || !started) return false
        val id = displayId.trim()
        if (id.isEmpty()) return false
        preferredDisplayId = id
        onWorker { applyChoices() }
        return true
    }

    /** 改幀率和碼率，做得到就不重連。還沒開始時只記下選擇，下一次連線套用 */
    fun setStreamMode(mode: StreamMode) {
        streamMode = mode
        if (closed || !started) return
        onWorker { applyChoices() }
    }

    /** 改畫面大小。大小只在 offer 裡談，和現在的不一樣就會重連 */
    fun setPictureChoice(choice: PictureChoice) {
        pictureChoice = choice
        if (closed || !started) return
        onWorker { applyChoices() }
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
    fun typeClipboardText(text: String): Boolean = sendAs(TextInputMode.KEYS, text)

    /** 把手機剪貼簿的文字貼過去：整段文字送，中文也可以；Linux 主機只收按鍵。沒有可用的工作階段時回 false */
    fun paste(text: String): Boolean = sendAs(pasteMode, text)

    /** [paste] 對這台主機用的模式 */
    val pasteMode: TextInputMode
        get() = if (hostPlatform.equals("linux", ignoreCase = true)) TextInputMode.KEYS else TextInputMode.TEXT

    private val takesInput: Boolean get() = !closed && !hostSilent && !viewOnly

    private fun sendAs(mode: TextInputMode, text: String): Boolean {
        if (!takesInput) return false
        val clean = text.replace("\u0000", "")
        if (clean.isEmpty()) return false
        val restore = textInputMode ?: if (hostPlatform.equals("linux", ignoreCase = true)) {
            TextInputMode.KEYS
        } else {
            TextInputMode.TEXT
        }
        return liveHandle?.use {
            NativeBridge.setTextInputMode(it, mode.nativeValue)
            NativeBridge.sendText(it, clean)
            NativeBridge.setTextInputMode(it, restore.nativeValue)
        } != null
    }

    // ------------------------------------------------------------------
    // 事件
    // ------------------------------------------------------------------

    /** 任何執行緒都可以呼叫；不會等 */
    private fun submit(event: SessionLogic.Event) = onWorker { dispatch(event) }

    private fun onWorker(block: () -> Unit) {
        try {
            worker.execute(block)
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
            is SessionLogic.Action.CheckAlive -> {
                val current = active
                if (current != null && current.generation == action.generation) {
                    current.handle.use { NativeBridge.checkAlive(it) }
                }
            }
            is SessionLogic.Action.RefreshDisplays -> refreshDisplays(action.generation)
            is SessionLogic.Action.ApplyCursorShape -> postMain { view.setCursorShape(action.name) }
            is SessionLogic.Action.ApplyVideoSize -> {
                latestPicture = action.width to action.height
                postMain { view.setVideoSize(action.width, action.height) }
            }
            is SessionLogic.Action.ApplyCursorEmbedded -> postMain { view.setCursorEmbedded(action.embedded) }
            is SessionLogic.Action.HostText -> {
                hostTextNumber += 1
                postMain { callbacks.onHostText(action.text) }
            }
            is SessionLogic.Action.HostFilesOffered -> {
                val files = HostFiles.parse(action.json)
                if (files.isNotEmpty()) postMain { callbacks.onHostFiles(files) }
            }
            SessionLogic.Action.FetchHostText -> fetchHostText()
            is SessionLogic.Action.Report -> {
                hostSilent = action.status == SessionLogic.Status.Unstable
                postMain { callbacks.onStatus(action.status) }
            }
            is SessionLogic.Action.Tell -> postMain { callbacks.onNotice(action.notice) }
        }
    }

    /** 用自己的執行緒：主機回得慢的時候，工作執行緒還要處理斷線和重連 */
    private fun fetchHostText() {
        hostTextNumber += 1
        if (!hostTextFetch.request()) return
        Thread({
            do {
                val number = hostTextNumber
                val text = runCatching { api.fetchClipboard() }.getOrDefault("")
                postMain { if (number == hostTextNumber) callbacks.onHostText(text) }
            } while (hostTextFetch.finishedAndAgain() && !closed)
        }, "taildesk-clipboard").start()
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
            SessionLogic.Failure.Http(e.status, e.detail)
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
        displays = status.displays
        val display = chooseDisplay()
        tellHostInfo(status, display?.id)
        if (start.automatic && takeover.tookOver(status.hostVersion, status.sessionIds)) {
            throw Abort(SessionLogic.Failure.TakenOver)
        }
        when (status.access) {
            SessionLogic.Companion.Access.NO_PICTURE -> throw Abort(SessionLogic.Failure.HostNotReady)
            // 每次重連都講一次太吵，使用者自己連的那次講就好
            SessionLogic.Companion.Access.VIEW_ONLY ->
                if (!start.automatic) postMain { callbacks.onNotice(SessionLogic.Notice.ViewOnly) }
            SessionLogic.Companion.Access.FULL -> Unit
        }
        if (display == null) throw Abort(SessionLogic.Failure.NoDisplay)

        // 主機連得到：先把上一個工作階段關掉，再送新的 offer
        flushDeletes()
        checkNotCancelled()

        val hevcLevel = if (start.allowHevc && status.supportsHevc) hardwareHevcLevel() else 0
        val params = paramsFor(display, hevcLevel)
        val sound = soundPlayer != null
        val packed = NativeBridge.prepareSession(!endpoint.isDirectMode, false, localAddressHint(), hevcLevel, sound)
        val separator = packed?.indexOf('|') ?: -1
        if (packed == null || separator <= 0) throw Abort(SessionLogic.Failure.Unexpected("prepare"))
        // 指標值是無號十進位，可能超過 Long.MAX_VALUE（見 NativeBridge.prepareSession 的說明）
        val raw = packed.substring(0, separator).toULongOrNull()?.toLong()
            ?: throw Abort(SessionLogic.Failure.Unexpected("prepare"))
        if (raw == 0L) throw Abort(SessionLogic.Failure.NoLocalAddress)
        val offerSdp = packed.substring(separator + 1)

        val handle = SessionHandle(raw)
        val session = ActiveSession(generation, handle, params, usesHevc = hevcLevel > 0)
        // 從這裡開始，失敗或取消都由 tearDown(generation) 收掉這個 handle
        active = session
        if (offerSdp.isEmpty()) throw Abort(SessionLogic.Failure.Unexpected("prepare"))

        handle.use {
            NativeBridge.setHostPlatform(it, status.platform)
            // 使用者選過的模式要在啟動前套好，第一段文字就照對的方式送；
            // 沒選過就不下發，依主機平台決定
            textInputMode?.let { mode -> NativeBridge.setTextInputMode(it, mode.nativeValue) }
            NativeBridge.setRequestedViewport(it, params.size.width, params.size.height)
        }
        // 啟動之前送進去的輸入和關鍵幀要求，原生那邊會安靜地略過
        liveHandle = handle
        // 上面讀模式和這裡賦值之間使用者可能切換了模式：那時 liveHandle 還是舊的，
        // 切換只存進欄位、沒下發到這個 handle。賦值後重讀一次最新選擇套上；
        // 之後的切換會直接打到 liveHandle，不會再漏。原生那邊啟動前會先存著。
        textInputMode?.let { mode -> handle.use { NativeBridge.setTextInputMode(it, mode.nativeValue) } }
        postMain {
            view.bindSession(handle)
            showing(params)
        }

        takeover.offering()
        val (remoteId, answerSdp) = try {
            api.sendOffer(offerSdp, params, hevcLevel, clientId, sound)
        } catch (e: HttpStatusException) {
            takeover.refused()
            throw e
        }
        takeover.answered(remoteId)
        session.remoteId = remoteId
        liveRemoteId = remoteId
        checkNotCancelled()

        val code = handle.use { NativeBridge.startAndroidSession(it, answerSdp, NativeListener(generation)) }
            ?: NativeBridge.START_NOT_PREPARED
        if (code != NativeBridge.START_OK) throw Abort(SessionLogic.Failure.StartRejected(code))

        // 做邀請之後使用者才打開聲音
        if (!sound && soundPlayer != null) handle.use { NativeBridge.offerSound(it) }

        // 這一行排在這個工作階段任何回呼之前：回呼要等這個工作執行緒的工作做完才輪得到
        events.add(SessionLogic.Event.AttemptSucceeded(generation, hevcLevel > 0))
    }

    /** 這次要用哪台螢幕：使用者選的那台還在就用它，不在就退回主螢幕並提醒一次 */
    private fun chooseDisplay(): HostDisplay? {
        val preferred = preferredDisplayId
        if (Displays.preferredMissing(displays, preferred)) {
            if (notifiedMissingDisplayId != preferred) {
                notifiedMissingDisplayId = preferred
                postMain { callbacks.onNotice(SessionLogic.Notice.PreferredDisplayMissing) }
            }
        } else {
            notifiedMissingDisplayId = null
        }
        return Displays.choose(displays, preferred)
    }

    private fun tellHostInfo(status: TailRemoteApiClient.HostStatus, displayId: String?) = postMain {
        callbacks.onHostInfo(
            status.platform,
            status.hostVersion,
            status.hostName,
            status.displays,
            displayId ?: "",
            status.statusUrl,
            status.lan,
            status.wakeablePeers
        )
    }

    /** 縮成小窗了沒有。主執行緒設，工作執行緒看 */
    @Volatile
    var inSmallWindow = false

    /** 還沒縮成小窗時的大小 */
    private var fullWindow: PixelSize? = null

    private fun paramsFor(display: HostDisplay, hevcLevel: Int): StreamParams {
        val mode = streamMode
        val metrics = appContext.resources.displayMetrics
        val now = PixelSize(metrics.widthPixels, metrics.heightPixels)
        // 縮成小窗時重連：照放大回來的大小要，不然回來之後畫面是糊的
        val device = if (inSmallWindow) fullWindow ?: now else now
        if (!inSmallWindow) fullWindow = now
        val size = PictureSize.request(
            mode, pictureChoice, displays, display,
            device = device,
            decoder = decoderLimit(hevc = hevcLevel > 0)
        )
        return StreamParams(display.id, mode.fpsFor(display), mode.maxBitrateMbps, size)
    }

    // ------------------------------------------------------------------
    // 連線中換螢幕和畫質（工作執行緒，HTTP 在 changes 上）
    // ------------------------------------------------------------------

    /** 使用者換了螢幕或畫質：主機做得到就在連線中換，做不到或失敗就重連 */
    private fun applyChoices() {
        val session = active
        val remoteId = session?.remoteId
        val display = chooseDisplay()
        if (logic.phase != SessionLogic.Phase.RUNNING || session == null || remoteId == null || display == null) {
            // 正在連、正在等重連：新的嘗試會讀到新的選擇
            dispatch(SessionLogic.Event.ReconnectRequested)
            return
        }
        val wanted = paramsFor(display, if (session.usesHevc) hardwareHevcLevel() else 0)
        val change = session.params.changeTo(wanted)
        val switchesDisplay = wanted.displayId != session.params.displayId
        DebugLog.d { "stream change=$change $wanted" }
        when (change) {
            StreamChange.NONE -> return
            StreamChange.RECONNECT -> {
                // 換了螢幕：上一台的游標位置和縮放不能帶過去
                if (switchesDisplay) postMain { view.bindSession(null) }
                dispatch(SessionLogic.Event.ReconnectRequested)
                return
            }
            StreamChange.DISPLAY, StreamChange.STREAM -> Unit
        }
        // 先記下來：等主機回答的時候使用者可能又改了一次，要跟這次的比
        session.params = wanted
        inBackground {
            val done = runCatching { api.changeStream(remoteId, change, wanted) }
            onWorker { finishChange(session, wanted, switchesDisplay, done.isSuccess) }
        }
    }

    private fun finishChange(session: ActiveSession, wanted: StreamParams, switchesDisplay: Boolean, done: Boolean) {
        DebugLog.d { "stream change done=$done" }
        // 這段時間裡重連過：新的工作階段本來就用新的參數
        if (active !== session || logic.phase != SessionLogic.Phase.RUNNING) return
        if (!done) {
            if (switchesDisplay) postMain { view.bindSession(null) }
            dispatch(SessionLogic.Event.ReconnectRequested)
            return
        }
        session.handle.use { NativeBridge.requestKeyframe(it) }
        postMain {
            if (switchesDisplay) view.resetPosition()
            showing(wanted)
            callbacks.onStreamChanged()
        }
    }

    /** 主機插了、拔了或改了螢幕 */
    private fun refreshDisplays(generation: Int) = inBackground {
        val status = runCatching { api.fetchStatus() }.getOrNull() ?: return@inBackground
        onWorker {
            val session = active
            if (session == null || session.generation != generation) return@onWorker
            displays = status.displays
            tellHostInfo(status, session.params.displayId)
            // 正在看的那台不在了：換到主螢幕
            if (displays.isNotEmpty() && displays.none { it.id == session.params.displayId }) applyChoices()
        }
    }

    /** 原生做好了聲音的邀請：送給主機，回答交回去。主機不肯或太舊就重連，新的邀請裡本來就有聲音 */
    private fun askForSound(generation: Int, offerSdp: String) = onWorker {
        val session = active
        val remoteId = session?.remoteId
        if (session == null || session.generation != generation || remoteId == null) return@onWorker
        // 空的：主機回了，但那個回答不能用
        if (offerSdp.isEmpty()) {
            if (soundPlayer != null) dispatch(SessionLogic.Event.ReconnectRequested)
            return@onWorker
        }
        inBackground {
            val answer = runCatching { api.enableSound(remoteId, offerSdp) }.getOrNull()
            DebugLog.d { "sound: asked, answered=${answer != null}" }
            onWorker {
                when {
                    active !== session -> Unit
                    answer != null -> session.handle.use { NativeBridge.acceptSound(it, answer) }
                    soundPlayer != null -> dispatch(SessionLogic.Event.ReconnectRequested)
                    // 等的時候又關掉了：告訴原生沒有回答，不然再打開時它以為還在等
                    else -> session.handle.use { NativeBridge.acceptSound(it, "") }
                }
            }
        }
    }

    private fun inBackground(block: () -> Unit) {
        try {
            changes.execute(block)
        } catch (e: RejectedExecutionException) {
            // 已經 stop
        }
    }

    /** 主執行緒 */
    private fun showing(params: StreamParams) = view.setStreamFrameRate(params.fps)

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
        liveRemoteId = null
        latestStats = null
        latestDecoderStats = null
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

    /** 這種編碼的解碼器最大能接多寬多高；查不到是 null */
    private fun decoderLimit(hevc: Boolean): PixelSize? = decoderLimits.getOrPut(hevc) {
        Optional.ofNullable(runCatching { TailscaleNetProbe.queryDecoderLimit(hevc) }.getOrNull())
    }.orElse(null)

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
            if (kind == NativeBridge.HOST_SOUND_OFFER) return askForSound(generation, detail)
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

        override fun onStats(
            roundTripMs: Int,
            framesPerSecond: Int,
            kilobitsPerSecond: Int,
            lossPermille: Int,
            decodeTenthsMs: Int
        ) {
            val stats = LiveStats.fromNative(
                roundTripMs, framesPerSecond, kilobitsPerSecond, lossPermille, decodeTenthsMs
            )
            DebugLog.d { stats.toString() }
            latestStats = stats
        }

        override fun onDecoderStats(
            queued: Int, shown: Int, skipped: Int, held: Int, keyframeRequests: Int, decoder: String
        ) {
            DebugLog.d { "frames queued=$queued shown=$shown skipped=$skipped held=$held keyframes=$keyframeRequests $decoder" }
            latestDecoderStats = DecoderStats(queued, shown, skipped, held, keyframeRequests, decoder)
        }

        // 舊的工作階段 destroy 之後不會再有回呼，所以不用看編號
        override fun onSound(opus: ByteArray) {
            soundPlayer?.offer(opus)
        }
    }
}
