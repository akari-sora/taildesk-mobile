// SPDX-License-Identifier: AGPL-3.0-only

package com.taildesk.mobile

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.util.EnumMap
import java.util.Locale
import java.util.concurrent.Executors

/**
 * 唯一的 Activity，裡面疊三個頁面：連線、工作階段、設定，一次只顯示一個。
 * 用系統內建的 View，沒有用 Compose 或 androidx。
 *
 * 連線的流程和重連都在 [SessionController] 裡；這裡只把它回報的狀態換成畫面。
 * 連線成功後權杖只進 [SecureStore]（Keystore 加密），清單點了就能連；
 * 忘記裝置時一起刪。主機位址和名稱會記住（[SavedHosts]，存之前先拿掉網址裡的 token），
 * 設定（指標速度、捲動方向、觸覺回饋、螢幕保持開啟、串流模式）存在 [AppSettings]，裡面沒有機密。
 *
 * 示範模式不連網路、不建立工作階段：畫面是 [RemoteSessionView] 自己畫的測試圖，
 * 按鍵和文字都不會送到任何地方，上方一直有「示範模式」的標示。
 * 進入的方式是連線頁的按鈕，或啟動時帶 extra（[DemoState.EXTRA]），例如
 * `adb shell am start -n com.taildesk.mobile/.MainActivity --es demo keys`。
 */
class MainActivity : Activity() {
    private lateinit var root: View
    private lateinit var connectPage: View
    private lateinit var sessionPage: View
    private lateinit var settingsPage: View

    private lateinit var hostInput: EditText
    private lateinit var tokenInput: EditText
    private lateinit var connectMessage: TextView
    private lateinit var demoCaption: View
    private lateinit var savedHostsList: LinearLayout
    private lateinit var savedHostsEmpty: TextView
    private lateinit var chooseDisplayButton: Button
    private lateinit var displayButton: Button

    private lateinit var topBar: View
    private lateinit var statusDot: View
    private lateinit var statusText: TextView
    private lateinit var demoChip: View
    private lateinit var keyboardButton: Button
    private lateinit var sasButton: View
    private lateinit var disconnectButton: Button
    private lateinit var sessionView: RemoteSessionView
    private lateinit var overlay: View
    private lateinit var overlayTitle: TextView
    private lateinit var overlayDetail: TextView
    private lateinit var overlayDisconnect: Button
    private lateinit var keyPanel: View
    private lateinit var keyRowPrimary: LinearLayout
    private lateinit var keyRow: LinearLayout
    private lateinit var textInput: EditText
    private lateinit var textModeButton: Button

    private lateinit var settings: AppSettings
    private lateinit var secureStore: SecureStore

    /** 裝置探測結果（位址 -> 狀態）和每列的狀態文字；探測回來只更新文字不重建清單 */
    private val probeResults = mutableMapOf<String, Discovery.ProbeResult>()
    private val probeStatusViews = mutableMapOf<String, TextView>()
    private val probeButtonViews = mutableMapOf<String, Button>()
    private var discoveryGeneration = 0
    /** 正在送喚醒封包的裝置位址；防連點，送完才移除 */
    private val wakingAddresses = mutableSetOf<String>()

    /** 探測/匯入共用的有上限執行緒池：refresh 連點不會疊出無上限的裸 Thread */
    private val discoveryExecutor = Executors.newFixedThreadPool(4)

    /** 已存憑證的自動匯入每個 process 只跑一次，失敗不吵 */
    private var autoImportAttempted = false
    private var sessionToken: String = ""

    /** 特殊鍵連發的取消函式（每個可連發的鍵帽一個）。退到背景或銷毀時全部取消，不留著連發 */
    private val keyRepeatCancellers = mutableListOf<() -> Unit>()

    /** 黏住的修飾鍵（Ctrl、Alt、Shift、Meta）；規則在 [StickyModifiers]。 */
    private val sticky = StickyModifiers()
    private val modifierCaps =
        EnumMap<StickyModifiers.Modifier, TextView>(StickyModifiers.Modifier::class.java)

    private val decelerate = DecelerateInterpolator()
    private var dotPulse: ObjectAnimator? = null
    private var pulseWanted = false

    private var controller: SessionController? = null
    private var warnedHostVersion = false

    /** `/api/status` 回的主機平台；還沒連上是 null。只用來算文字模式「自動」時實際是哪一種 */
    private var hostPlatform: String? = null

    /** 現在是不是示範的工作階段頁。是的話 [controller] 一定是 null，什麼都不會送出去。 */
    private var demoSession = false

    /** 「連線中」卡片上顯示的主機文字（不含 token）。 */
    private var sessionHost = ""

    /** 主機最近一次回報的螢幕清單和這次連線用的那台；還沒連上是空的 */
    private var knownDisplays: List<HostDisplay> = emptyList()
    private var currentDisplayId: String? = null

    /** 連線前向主機問螢幕清單的請求進行中，避免連點 */
    private var probingDisplays = false

    /**
     * 螢幕探測的世代編號。探測在背景執行緒跑，Activity 被銷毀後
     * 結果回來不能再跳對話框（window token 已失效，會 BadTokenException）；
     * onDestroy 把編號往前推，晚到的結果就對不上、直接丟掉。
     */
    private var probeGeneration = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        settings = AppSettings(this)
        secureStore = SecureStore(this)

        root = findViewById(R.id.root)
        connectPage = findViewById(R.id.connect_page)
        sessionPage = findViewById(R.id.session_page)
        settingsPage = findViewById(R.id.settings_page)
        hostInput = findViewById(R.id.host_input)
        tokenInput = findViewById(R.id.token_input)
        connectMessage = findViewById(R.id.connect_message)
        demoCaption = findViewById(R.id.demo_caption)
        savedHostsList = findViewById(R.id.saved_hosts_list)
        savedHostsEmpty = findViewById(R.id.saved_hosts_empty)
        chooseDisplayButton = findViewById(R.id.choose_display_button)
        displayButton = findViewById(R.id.display_button)
        topBar = findViewById(R.id.top_bar)
        statusDot = findViewById(R.id.status_dot)
        statusText = findViewById(R.id.status_text)
        demoChip = findViewById(R.id.demo_chip)
        keyboardButton = findViewById(R.id.keyboard_button)
        sasButton = findViewById(R.id.sas_button)
        disconnectButton = findViewById(R.id.disconnect_button)
        sessionView = findViewById(R.id.session_view)
        overlay = findViewById(R.id.overlay)
        overlayTitle = findViewById(R.id.overlay_title)
        overlayDetail = findViewById(R.id.overlay_detail)
        overlayDisconnect = findViewById(R.id.overlay_disconnect)
        keyPanel = findViewById(R.id.key_panel)
        keyRowPrimary = findViewById(R.id.key_row_primary)
        keyRow = findViewById(R.id.key_row)
        textInput = findViewById(R.id.text_input)
        textModeButton = findViewById(R.id.text_mode_button)

        applyInsetsAsPadding(root)
        capContentWidth(findViewById(R.id.connect_content))
        capContentWidth(findViewById(R.id.settings_content))
        connectMessage.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE

        val version = versionName()
        findViewById<TextView>(R.id.footer).text = getString(R.string.footer, version)
        findViewById<TextView>(R.id.about_version_value).text = version

        findViewById<View>(R.id.connect_button).setOnClickListener { connect() }
        tokenInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_GO) {
                connect()
                true
            } else {
                false
            }
        }
        findViewById<View>(R.id.settings_button).setOnClickListener { openSettings() }
        findViewById<View>(R.id.demo_button).setOnClickListener { applyDemo(DemoState.SESSION) }
        findViewById<View>(R.id.settings_back).setOnClickListener { closeSettings() }
        chooseDisplayButton.setOnClickListener { probeDisplays() }
        findViewById<View>(R.id.save_host_button).setOnClickListener { saveCurrentHostDialog() }
        findViewById<View>(R.id.add_device_button).setOnClickListener { addDeviceByNameDialog() }
        findViewById<View>(R.id.tailscale_import_button).setOnClickListener { tailscaleImportDialog() }
        displayButton.setOnClickListener {
            if (knownDisplays.isEmpty()) {
                Toast.makeText(this, getString(R.string.display_none_found), Toast.LENGTH_SHORT).show()
            } else {
                showDisplayChooser(knownDisplays, currentDisplayId, inSession = true)
            }
        }
        findViewById<View>(R.id.clipboard_button).setOnClickListener { typeClipboard() }

        // 記住的主機清單；連線頁預填最近使用的那台（位址裡沒有 token）
        refreshSavedHosts()
        maybeAutoImportTailscale()
        settings.savedHosts.firstOrNull()?.let { hostInput.setText(it.address) }

        disconnectButton.setOnClickListener { leaveSession() }
        overlayDisconnect.setOnClickListener { leaveSession() }
        keyboardButton.setOnClickListener {
            // 示範模式不自動叫出螢幕鍵盤，要打字再自己點輸入框
            setKeyPanelOpen(keyPanel.visibility != View.VISIBLE, raiseKeyboard = !demoSession)
        }
        sasButton.setOnClickListener { reportIfNotSent(controller?.sendSas()) }
        val sendButton = findViewById<Button>(R.id.send_button)
        sendButton.setOnClickListener { sendTypedText() }
        // 沒打字時送出鈕停用，看得出現在按了沒用
        sendButton.isEnabled = false
        sendButton.alpha = DISABLED_ALPHA
        textInput.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                val hasText = !s.isNullOrEmpty()
                sendButton.isEnabled = hasText
                sendButton.alpha = if (hasText) 1f else DISABLED_ALPHA
            }
        })
        textModeButton.setOnClickListener { toggleTextInputMode() }
        refreshTextModeButton()
        textInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                sendTypedText()
                true
            } else {
                false
            }
        }

        buildKeyRow()
        bindSettingsControls()
        applySettings()
        handleDemoIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleDemoIntent(intent)
    }

    override fun onStart() {
        super.onStart()
        controller?.onForeground()
        if (pulseWanted) setPulse(true)
    }

    override fun onStop() {
        // 到背景之前把還按著的東西放開，主機上才不會留著按住的 Ctrl 或滑鼠左鍵，連發也停掉
        cancelKeyRepeats()
        if (!demoSession) releaseModifiers()
        sessionView.releaseHeldInput()
        dotPulse?.cancel()
        dotPulse = null
        super.onStop()
    }

    override fun onDestroy() {
        // 還在跑的螢幕探測作廢：結果回來時 Activity 已經不在了，不能再跳對話框
        probeGeneration += 1
        discoveryGeneration += 1
        discoveryExecutor.shutdownNow()
        probingDisplays = false
        cancelKeyRepeats()
        // 修飾鍵要在 stop() 之前放開：stop() 之後就送不出去了
        if (!demoSession) releaseModifiers()
        sessionView.releaseHeldInput()
        dotPulse?.cancel()
        dotPulse = null
        controller?.stop()
        controller = null
        super.onDestroy()
    }

    /**
     * 返回鍵：設定頁 → 關掉；鍵盤面板開著 → 收起來；畫面放大中 → 先重置縮放；
     * 示範 → 離開示範；工作階段中 → 中斷連線；其他照系統原本的行為。
     */
    @Suppress("OVERRIDE_DEPRECATION", "DEPRECATION")
    override fun onBackPressed() {
        when {
            settingsPage.visibility == View.VISIBLE -> closeSettings()
            sessionPage.visibility == View.VISIBLE && keyPanel.visibility == View.VISIBLE ->
                setKeyPanelOpen(false, raiseKeyboard = false)
            sessionPage.visibility == View.VISIBLE && sessionView.isZoomed ->
                sessionView.resetZoom()
            demoSession -> exitDemo()
            // 工作階段中按返回：中斷連線回連線頁，不要直接把 App 殺掉
            sessionPage.visibility == View.VISIBLE -> leaveSession()
            else -> super.onBackPressed()
        }
    }

    // ---- 版面 ----

    /**
     * 內容畫到系統列底下的時候（Android 15 起強制）把內縮補回來，也包含瀏海和螢幕鍵盤。
     * 只設一次在最外層；回傳原本的 insets，讓子 View 照常收到。
     */
    private fun applyInsetsAsPadding(root: View) {
        root.setOnApplyWindowInsetsListener { view, insets ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val bars = insets.getInsets(
                    WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime()
                )
                view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            } else {
                @Suppress("DEPRECATION")
                view.setPadding(
                    insets.systemWindowInsetLeft,
                    insets.systemWindowInsetTop,
                    insets.systemWindowInsetRight,
                    insets.systemWindowInsetBottom
                )
            }
            insets
        }
    }

    /** 平板和橫放的時候，連線頁和設定頁的內容不要拉到整個寬度。 */
    private fun capContentWidth(content: View) {
        val cap = dp(CONTENT_MAX_WIDTH_DP)
        root.addOnLayoutChangeListener { _, left, _, right, _, _, _, _, _ ->
            val available = right - left - root.paddingLeft - root.paddingRight
            val wanted = if (available > cap) cap else ViewGroup.LayoutParams.MATCH_PARENT
            val params = content.layoutParams
            if (params.width != wanted) {
                params.width = wanted
                content.post { content.layoutParams = params }
            }
        }
    }

    /**
     * 換頁。連線頁和設定頁用 220 ms 的淡入加一點放大；工作階段頁裡面有 SurfaceView，
     * 整頁不做透明度或縮放的動畫，只讓上方那一列淡入。
     */
    private fun showPage(target: View) {
        for (page in arrayOf(connectPage, sessionPage, settingsPage)) {
            if (page === target) continue
            page.animate().cancel()
            page.visibility = View.GONE
        }
        target.animate().cancel()
        val wasVisible = target.visibility == View.VISIBLE
        target.visibility = View.VISIBLE
        if (target === sessionPage) {
            if (!wasVisible) {
                topBar.alpha = 0f
                topBar.animate().alpha(1f).setDuration(SCREEN_MS).setInterpolator(decelerate)
            }
            return
        }
        if (wasVisible) {
            target.alpha = 1f
            target.scaleX = 1f
            target.scaleY = 1f
            return
        }
        target.alpha = 0f
        target.scaleX = SCREEN_START_SCALE
        target.scaleY = SCREEN_START_SCALE
        target.animate()
            .alpha(1f)
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(SCREEN_MS)
            .setInterpolator(decelerate)
            .withLayer()
    }

    private fun showConnectMessage(message: String?) {
        connectMessage.text = message ?: ""
        connectMessage.visibility = if (message.isNullOrEmpty()) View.GONE else View.VISIBLE
    }

    // ---- 連線和工作階段 ----

    /** 位址檢查沒過時給使用者看的字 */
    private fun problemMessage(problem: HostEndpoint.Problem): String = getString(
        when (problem) {
            HostEndpoint.Problem.EMPTY -> R.string.problem_empty
            HostEndpoint.Problem.MALFORMED -> R.string.problem_malformed
            HostEndpoint.Problem.UNSUPPORTED_SCHEME -> R.string.problem_scheme
            HostEndpoint.Problem.CLEARTEXT_NOT_PRIVATE_IPV4 -> R.string.problem_cleartext
        }
    )

    /** 這台主機上次選的螢幕 id：先看已儲存主機的紀錄，再看連線前選的那個 */
    private fun preferredDisplayFor(address: String): String? {
        val key = SavedHosts.identity(address)
        SavedHosts.find(settings.savedHosts, key)?.displayId?.let { return it }
        return settings.preferredDisplay?.takeIf { it.first == key }?.second
    }

    private fun connect(tokenOverride: String? = null) {
        if (controller != null) return
        resetDemo()
        val endpoint = when (val parsed = HostEndpoint.parse(hostInput.text.toString())) {
            is HostEndpoint.Parsed.Ok -> parsed.endpoint
            is HostEndpoint.Parsed.Rejected -> {
                showConnectMessage(problemMessage(parsed.problem))
                return
            }
        }
        hideKeyboard(hostInput)
        showConnectMessage(null)
        warnedHostVersion = false
        // 顯示和儲存都用正規化 origin（不含 token）；token 只在這次連線裡
        sessionHost = SavedHosts.identity(hostInput.text.toString())
        sessionToken = tokenOverride?.trim()?.takeIf { it.isNotEmpty() }
            ?: tokenInput.text.toString().trim().ifEmpty {
                Discovery.extractToken(hostInput.text.toString()) ?: ""
            }
        prepareSessionChrome(demo = false)
        renderConnecting()
        showPage(sessionPage)
        if (settings.keepScreenOn) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val created = SessionController(
            this,
            sessionView,
            endpoint,
            sessionToken,
            object : SessionController.Callbacks {
                override fun onStatus(status: SessionLogic.Status) = showStatus(status)
                override fun onNotice(notice: SessionLogic.Notice) = showNotice(notice)
                override fun onHostInfo(
                    platform: String,
                    hostVersion: String,
                    hostName: String,
                    displays: List<HostDisplay>,
                    currentDisplayId: String,
                    statusUrl: String,
                    lan: List<Discovery.LanInterface>,
                    wakeablePeers: List<Discovery.WakeablePeer>
                ) = showHostInfo(
                    platform, hostVersion, hostName, displays, currentDisplayId,
                    statusUrl, lan, wakeablePeers
                )
            },
            settings.textInputMode,
            preferredDisplayFor(sessionHost),
            settings.streamMode
        )
        controller = created
        created.start()
    }

    /** 進工作階段頁之前把上一次留下的東西清掉。真的連線和示範共用。 */
    private fun prepareSessionChrome(demo: Boolean) {
        hostPlatform = null
        knownDisplays = emptyList()
        currentDisplayId = null
        displayButton.visibility = View.GONE
        refreshTextModeButton()
        sticky.forget()
        refreshModifierCaps()
        sasButton.visibility = View.GONE
        demoChip.visibility = if (demo) View.VISIBLE else View.GONE
        val leaveLabel = if (demo) R.string.demo_exit else R.string.disconnect
        disconnectButton.setText(leaveLabel)
        overlayDisconnect.setText(leaveLabel)
        textInput.setText("")
        setKeyPanelOpen(false, raiseKeyboard = false)
        overlay.animate().cancel()
        overlay.visibility = View.GONE
        applySettings()
    }

    /** 上方的「中斷」或「離開示範」。 */
    private fun leaveSession() {
        if (demoSession) {
            exitDemo()
        } else {
            endSession(getString(R.string.status_disconnected))
        }
    }

    private fun endSession(message: String) {
        // 先放開修飾鍵再 stop()：stop() 之後就送不出去了
        releaseModifiers()
        sessionView.releaseHeldInput()
        controller?.stop()
        controller = null
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setPulse(false)
        displayButton.visibility = View.GONE
        setKeyPanelOpen(false, raiseKeyboard = false)
        refreshSavedHosts()
        showConnectMessage(message)
        showPage(connectPage)
    }

    private fun showStatus(status: SessionLogic.Status) {
        when (status) {
            SessionLogic.Status.Connecting -> renderConnecting()
            SessionLogic.Status.Connected -> renderConnected()
            SessionLogic.Status.Unstable -> renderUnstable()
            is SessionLogic.Status.Reconnecting -> {
                // 舊的連線已經不在了：能送就送放開，送不出去也把畫面上的狀態清掉
                releaseModifiers()
                sessionView.releaseHeldInput()
                renderReconnecting(status.attempt, status.delayMs)
            }
            is SessionLogic.Status.Ended -> {
                endSession(describe(status.reason))
                if (status.reason == SessionLogic.EndReason.NeedToken) tokenInput.requestFocus()
            }
        }
    }

    private fun renderConnecting() {
        renderChip(R.string.chip_connecting, R.color.warning, pulse = true)
        overlayTitle.setText(R.string.overlay_connecting)
        overlayDetail.text = sessionHost
        // 連線卡住時也要能取消，不要只能等它自己失敗
        overlayDisconnect.visibility = View.VISIBLE
        setOverlayVisible(true)
    }

    private fun renderConnected() {
        renderChip(R.string.chip_connected, R.color.success, pulse = false)
        setOverlayVisible(false)
    }

    private fun renderUnstable() {
        renderChip(R.string.chip_unstable, R.color.warning, pulse = false)
        setOverlayVisible(false)
    }

    private fun renderReconnecting(attempt: Int, delayMs: Long) {
        renderChip(R.string.chip_reconnecting, R.color.warning, pulse = false)
        overlayTitle.setText(R.string.overlay_reconnecting)
        overlayDetail.text = getString(
            R.string.overlay_retry,
            attempt,
            String.format(Locale.ROOT, "%.1f", delayMs / 1000.0)
        )
        overlayDisconnect.visibility = View.VISIBLE
        setOverlayVisible(true)
    }

    private fun renderChip(textRes: Int, colorRes: Int, pulse: Boolean) {
        statusText.setText(textRes)
        statusDot.backgroundTintList = ColorStateList.valueOf(getColor(colorRes))
        setPulse(pulse)
    }

    /** 狀態點的呼吸動畫：只動透明度，不會觸發排版。 */
    private fun setPulse(on: Boolean) {
        pulseWanted = on
        if (on) {
            if (dotPulse == null) {
                val animator = ObjectAnimator.ofFloat(statusDot, View.ALPHA, 1f, PULSE_MIN_ALPHA)
                animator.duration = PULSE_MS
                animator.repeatMode = ValueAnimator.REVERSE
                animator.repeatCount = ValueAnimator.INFINITE
                dotPulse = animator
                animator.start()
            }
        } else {
            dotPulse?.cancel()
            dotPulse = null
            statusDot.alpha = 1f
        }
    }

    /** 中間的卡片 160 ms 淡入淡出。 */
    private fun setOverlayVisible(show: Boolean) {
        overlay.animate().cancel()
        if (show) {
            if (overlay.visibility != View.VISIBLE) {
                overlay.alpha = 0f
                overlay.visibility = View.VISIBLE
            }
            overlay.animate().alpha(1f).setDuration(OVERLAY_MS).setInterpolator(decelerate)
        } else if (overlay.visibility == View.VISIBLE) {
            overlay.animate()
                .alpha(0f)
                .setDuration(OVERLAY_MS)
                .setInterpolator(decelerate)
                .withEndAction { overlay.visibility = View.GONE }
        }
    }

    /** 結束原因換成給使用者看的字。 */
    private fun describe(reason: SessionLogic.EndReason): String = when (reason) {
        SessionLogic.EndReason.NeedToken -> getString(R.string.end_need_token)
        is SessionLogic.EndReason.HostRefused ->
            if (reason.status == 429) {
                getString(R.string.end_too_many_attempts)
            } else {
                getString(R.string.end_host_refused, reason.status)
            }
        SessionLogic.EndReason.Unreachable -> getString(R.string.end_unreachable)
        SessionLogic.EndReason.BadResponse -> getString(R.string.end_bad_response)
        SessionLogic.EndReason.HostNotReady -> getString(R.string.end_host_not_ready)
        SessionLogic.EndReason.NoDisplay -> getString(R.string.end_no_display)
        SessionLogic.EndReason.NoLocalAddress -> getString(R.string.end_no_local_address)
        is SessionLogic.EndReason.StartFailed -> getString(R.string.end_start_failed, reason.code)
        is SessionLogic.EndReason.DecoderFailed -> getString(R.string.end_decoder_failed, reason.message)
        is SessionLogic.EndReason.EngineFailed -> getString(R.string.end_engine_failed, reason.message)
        SessionLogic.EndReason.GaveUpReconnecting -> getString(R.string.end_gave_up)
        SessionLogic.EndReason.ClosedUnexpectedly -> getString(R.string.end_closed)
        is SessionLogic.EndReason.Unexpected -> getString(R.string.end_unexpected, reason.what)
    }

    private fun showNotice(notice: SessionLogic.Notice) {
        val text = when (notice) {
            is SessionLogic.Notice.TextNotTyped -> getString(R.string.notice_text_not_typed, notice.count)
            SessionLogic.Notice.FallingBackToH264 -> getString(R.string.notice_fallback_h264)
            SessionLogic.Notice.SasFailed -> getString(R.string.notice_sas_failed)
            SessionLogic.Notice.PreferredDisplayMissing -> getString(R.string.notice_display_missing)
        }
        Toast.makeText(this, text, Toast.LENGTH_LONG).show()
    }

    private fun showHostInfo(
        platform: String,
        hostVersion: String,
        hostName: String,
        displays: List<HostDisplay>,
        displayId: String,
        statusUrl: String = "",
        lan: List<Discovery.LanInterface> = emptyList(),
        wakeablePeers: List<Discovery.WakeablePeer> = emptyList()
    ) {
        hostPlatform = platform
        knownDisplays = displays
        currentDisplayId = displayId.takeIf { it.isNotEmpty() }
        displayButton.visibility = if (displays.isNotEmpty() && !demoSession) View.VISIBLE else View.GONE
        refreshTextModeButton()
        // Ctrl+Alt+Del 只有 Windows 主機有意義
        sasButton.visibility = if (platform.equals("windows", ignoreCase = true)) View.VISIBLE else View.GONE
        if (!warnedHostVersion) {
            val notice = SessionLogic.hostVersionNotice(hostVersion)
            if (notice != null) {
                warnedHostVersion = true
                val res = if (notice == SessionLogic.Companion.HostVersionNotice.PROTOCOL_CHECKED) {
                    R.string.notice_protocol_checked_host
                } else {
                    R.string.notice_unverified_host
                }
                Toast.makeText(this, getString(res, hostVersion), Toast.LENGTH_LONG).show()
            }
        }
        // 主機連得到而且認證過了：把這台記下來（名稱加位址，不含 token），
        // 連同這次用的螢幕，下次連線直接預填。使用者自己取的名字不被主機名稱蓋掉。
        if (!demoSession && sessionHost.isNotEmpty()) {
            val existing = SavedHosts.find(settings.savedHosts, sessionHost)
            settings.savedHosts = SavedHosts.upsert(
                settings.savedHosts,
                SavedHost(
                    name = existing?.name ?: hostName,
                    address = sessionHost,
                    displayId = currentDisplayId
                )
            )
            currentDisplayId?.let { settings.preferredDisplay = sessionHost to it }
            // 認證過了才存 token（只進 Keystore 加密儲存）；suffix 學起來供加裝置用
            if (sessionToken.isNotEmpty() &&
                !secureStore.put(SecureStore.hostTokenKey(sessionHost), sessionToken)
            ) {
                Toast.makeText(
                    this, getString(R.string.tailscale_credential_save_failed),
                    Toast.LENGTH_LONG
                ).show()
            }
            // WoL：記住這台的 MAC/broadcast，並把同 LAN 離線裝置的 MAC
            // 併進同名已存裝置，之後離線時能一鍵喚醒
            Discovery.wakeTarget(lan)?.let { target ->
                settings.savedHosts = SavedHosts.withWolInfo(
                    settings.savedHosts, sessionHost,
                    target.mac, target.broadcast, target.subnet
                )
            }
            for (peer in wakeablePeers) {
                // 名稱唯一、目標還沒 MAC 才配，免得把 MAC 寫到錯的裝置
                val match = Discovery.wakeablePeerMatch(
                    settings.savedHosts, wakeablePeers, peer,
                    excludeAddress = sessionHost
                ) ?: continue
                settings.savedHosts = SavedHosts.withWolInfo(
                    settings.savedHosts, match.address, peer.mac, peer.broadcast,
                    peer.subnet, onlyIfNoMac = true
                )
            }
            Discovery.tailnetSuffixFromStatusUrl(statusUrl)?.let { settings.tailnetSuffix = it }
                ?: Discovery.tailnetSuffixFromStatusUrl(sessionHost)?.let { settings.tailnetSuffix = it }
            refreshSavedHosts()
        }
    }

    // ---- 鍵盤面板 ----

    /**
     * 特殊鍵兩列只建一次；之後只改修飾鍵的 activated 狀態。
     * 第一列固定不捲動、等寬排滿（Enter 和 Backspace 不用找）；
     * 第二列在 HorizontalScrollView 裡，方向鍵和 F 鍵捲動找。
     */
    private fun buildKeyRow() {
        for ((index, key) in SpecialKeys.PRIMARY_ROW.withIndex()) {
            addKeyCap(keyRowPrimary, key, weighted = true, last = index == SpecialKeys.PRIMARY_ROW.lastIndex)
        }
        for (key in SpecialKeys.SECONDARY_ROW) {
            addKeyCap(keyRow, key, weighted = false, last = false)
        }
    }

    private fun addKeyCap(parent: LinearLayout, key: SpecialKeys.Key, weighted: Boolean, last: Boolean) {
        val cap = TextView(this)
        cap.text = key.label
        cap.contentDescription = when (key.code) {
            "Enter" -> getString(R.string.key_enter)
            "Backspace" -> getString(R.string.key_backspace)
            else -> key.label
        }
        cap.setTextSize(TypedValue.COMPLEX_UNIT_SP, KEYCAP_TEXT_SP)
        cap.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        cap.setTextColor(getColorStateList(R.color.keycap_text))
        cap.setBackgroundResource(R.drawable.bg_keycap)
        cap.gravity = Gravity.CENTER
        cap.maxLines = 1
        if (!weighted) {
            cap.minWidth = dp(KEYCAP_MIN_WIDTH_DP)
            val sidePadding = dp(KEYCAP_PADDING_DP)
            cap.setPadding(sidePadding, 0, sidePadding, 0)
        }
        cap.setOnClickListener { view -> onKeyCap(key, view) }
        // 第二列在橫向捲動區裡：按下先不送，確認是輕點或按住才送，滑動找鍵不會誤送
        if (key.repeatable) installKeyRepeat(cap, key, deferInitial = !weighted)
        val params = if (weighted) {
            LinearLayout.LayoutParams(0, dp(KEYCAP_HEIGHT_DP), 1f)
        } else {
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(KEYCAP_HEIGHT_DP))
        }
        if (!last) params.marginEnd = dp(KEYCAP_GAP_DP)
        parent.addView(cap, params)
        val modifier = key.modifier
        if (modifier != null) modifierCaps[modifier] = cap
    }

    /**
     * 可連發鍵帽的觸控處理：按住超過首延遲後每 50 ms 連發，
     * 放開、取消或手指滑出鍵帽就停。觸控被這裡吃掉，放開時不會再觸發
     * click 重複送一次；click listener 留著給無障礙服務和鍵盤操作用。
     * 修飾鍵是黏著切換，不裝這個（[SpecialKeys.Key.repeatable] 為 false）。
     *
     * 第一列（固定不捲動）按下就送一次，跟實體鍵盤一樣不等放開。
     * 第二列在橫向捲動區裡（[deferInitial]）：按下先不送，
     * 放開時確認是輕點才送一次，按住到首延遲確認是長按才送第一次並開始連發；
     * 開始捲動時父層攔截觸控、這裡收到取消，什麼都不送，
     * 滑動找鍵不會誤送方向鍵、也不會把黏著的修飾鍵放掉。
     */
    private fun installKeyRepeat(cap: TextView, key: SpecialKeys.Key, deferInitial: Boolean) {
        var repeatRunnable: Runnable? = null
        // 這一次按下已經送出第一次了（或已經取消，不該再補送）
        var initialSentOrCancelled = false
        fun cancelRepeat() {
            repeatRunnable?.let { cap.removeCallbacks(it) }
            repeatRunnable = null
            cap.isPressed = false
        }
        keyRepeatCancellers += { cancelRepeat() }
        cap.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view: View) {}
            override fun onViewDetachedFromWindow(view: View) = cancelRepeat()
        })
        cap.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    view.isPressed = true
                    initialSentOrCancelled = false
                    if (!deferInitial) {
                        onKeyCap(key, view)
                        initialSentOrCancelled = true
                    }
                    val runnable = object : Runnable {
                        override fun run() {
                            if (!initialSentOrCancelled) {
                                // 按住到首延遲，確認是長按：送第一次，之後連發
                                onKeyCap(key, view)
                                initialSentOrCancelled = true
                            } else {
                                onKeyCap(key, view, repeat = true)
                            }
                            view.postDelayed(this, SpecialKeys.REPEAT_INTERVAL_MS)
                        }
                    }
                    repeatRunnable = runnable
                    view.postDelayed(runnable, SpecialKeys.REPEAT_INITIAL_DELAY_MS)
                }
                MotionEvent.ACTION_MOVE -> {
                    if (event.x < 0f || event.y < 0f ||
                        event.x > view.width || event.y > view.height
                    ) {
                        // 滑出鍵帽：取消連發，這一次按下也不補送
                        initialSentOrCancelled = true
                        cancelRepeat()
                    }
                }
                MotionEvent.ACTION_UP -> {
                    val wasDeferredTap = deferInitial && !initialSentOrCancelled
                    cancelRepeat()
                    if (wasDeferredTap) onKeyCap(key, view)
                }
                MotionEvent.ACTION_CANCEL -> {
                    initialSentOrCancelled = true
                    cancelRepeat()
                }
            }
            true
        }
    }

    private fun cancelKeyRepeats() {
        for (cancel in keyRepeatCancellers) cancel()
    }

    private fun onKeyCap(key: SpecialKeys.Key, view: View, repeat: Boolean = false) {
        // 連發時不每下都震，按下那一下震就夠了
        if (!repeat && sessionView.hapticsEnabled) {
            view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
        }
        val modifier = key.modifier
        if (modifier != null) {
            val turningOn = !sticky.isHeld(modifier)
            val ops = sticky.toggle(modifier)
            if (!demoSession) {
                val sent = applyOps(ops)
                if (turningOn && !sent) {
                    // 沒送出去就不要顯示成按住
                    sticky.forget()
                    reportIfNotSent(false)
                }
            }
            refreshModifierCaps()
            return
        }
        // 輸入框裡還有字就先送字再送 Enter：打完密碼直接按 ⏎ 應該是送出，不是只送一個 Enter
        if (key.code == "Enter" && textInput.text.isNotEmpty()) sendTypedText()
        if (!demoSession) {
            val sent = controller?.tapKey(key.code)
            // 連發送不出去不要每 50 ms 跳一次提示，按下那一下提示就夠了
            if (!repeat) reportIfNotSent(sent)
        }
        // 一般鍵按完，黏住的修飾鍵就放開
        releaseModifiers()
    }

    /** 把 [StickyModifiers] 算出來的動作送到主機。只有全部送出去才回傳 true。 */
    private fun applyOps(ops: List<StickyModifiers.Op>): Boolean {
        val session = controller ?: return false
        var allSent = true
        for (op in ops) {
            val sent = when (op) {
                is StickyModifiers.Op.Mask -> session.setModifiers(op.mods)
                is StickyModifiers.Op.Key -> session.sendKey(op.code, op.down)
            }
            if (!sent) allSent = false
        }
        return allSent
    }

    /** 放開所有黏住的修飾鍵。送不出去也把本機的狀態清掉，畫面不會卡在按住。 */
    private fun releaseModifiers() {
        if (!sticky.anyHeld) return
        val ops = sticky.releaseAll()
        if (!demoSession) applyOps(ops)
        refreshModifierCaps()
    }

    private fun refreshModifierCaps() {
        for ((modifier, cap) in modifierCaps) {
            val held = sticky.isHeld(modifier)
            cap.isActivated = held
            val label = cap.text
            cap.contentDescription = if (held) getString(R.string.key_sticky_on, label) else label
        }
    }

    private fun setKeyPanelOpen(open: Boolean, raiseKeyboard: Boolean) {
        if (!open) cancelKeyRepeats()
        keyboardButton.setTextColor(getColor(if (open) R.color.accent else R.color.text_primary))
        keyPanel.animate().cancel()
        if (open) {
            if (keyPanel.visibility != View.VISIBLE) {
                keyPanel.alpha = 0f
                keyPanel.visibility = View.VISIBLE
                keyPanel.animate().alpha(1f).setDuration(OVERLAY_MS).setInterpolator(decelerate)
            } else {
                keyPanel.alpha = 1f
            }
            if (raiseKeyboard) {
                textInput.requestFocus()
                val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
                imm.showSoftInput(textInput, InputMethodManager.SHOW_IMPLICIT)
            }
        } else {
            hideKeyboard(textInput)
            textInput.clearFocus()
            keyPanel.visibility = View.GONE
        }
    }

    /**
     * 切換文字輸入模式：文字（整段送）⇄ 按鍵（一個字元一組按鍵，給不接受文字注入的
     * 欄位用，例如 macOS 鎖定畫面的密碼欄）。還沒選過時按鈕顯示「自動」（依主機平台），
     * 第一次點就切到跟自動相反的那種。選擇存進設定，重連也套用；活著的工作階段即時生效。
     */
    private fun toggleTextInputMode() {
        val current = settings.textInputMode ?: if (hostPlatform.equals("linux", ignoreCase = true)) {
            TextInputMode.KEYS
        } else {
            TextInputMode.TEXT
        }
        val next = if (current == TextInputMode.TEXT) TextInputMode.KEYS else TextInputMode.TEXT
        settings.textInputMode = next
        if (!demoSession) controller?.setTextInputMode(next)
        refreshTextModeButton()
    }

    private fun refreshTextModeButton() {
        textModeButton.setText(
            when (settings.textInputMode) {
                null -> R.string.text_mode_auto
                TextInputMode.TEXT -> R.string.text_mode_text
                TextInputMode.KEYS -> R.string.text_mode_keys
            }
        )
    }

    private fun sendTypedText() {
        val text = textInput.text.toString()
        if (text.isEmpty()) return
        if (demoSession) {
            textInput.setText("")
            releaseModifiers()
            return
        }
        val session = controller
        // 有修飾鍵黏著、又只打一個字母或數字：當成按鍵送，Ctrl+C 這類快速鍵才會成立
        val code = if (sticky.anyHeld && text.length == 1) SpecialKeys.codeForChar(text[0]) else null
        val sent = if (code != null) session?.tapKey(code) == true else session?.sendText(text) == true
        if (sent) {
            textInput.setText("")
        } else {
            reportIfNotSent(false)
        }
        releaseModifiers()
    }

    private fun reportIfNotSent(sent: Boolean?) {
        if (sent != true) {
            Toast.makeText(this, getString(R.string.notice_not_sent), Toast.LENGTH_SHORT).show()
        }
    }

    private fun hideKeyboard(view: View) {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.hideSoftInputFromWindow(view.windowToken, 0)
    }

    // ---- 記住的主機、多螢幕、剪貼簿打字 ----

    /**
     * 重建連線頁的裝置清單：先用快取立刻渲染，再平行探測每台
     * `/api/device`（不帶 token）更新在線／延遲／已連線狀態。
     * 點一台直接連（token 從 SecureStore 取），長按忘記。
     */
    private fun refreshSavedHosts(probe: Boolean = true) {
        // 重新探測前先把舊結果標未知，免得用上一輪狀態決定喚醒按鈕/relay
        if (probe) probeResults.clear()
        val hosts = settings.savedHosts
        savedHostsEmpty.visibility = if (hosts.isEmpty()) View.VISIBLE else View.GONE
        savedHostsList.removeAllViews()
        probeStatusViews.clear()
        probeButtonViews.clear()
        for (host in hosts) {
            val row = LinearLayout(this)
            row.orientation = LinearLayout.HORIZONTAL
            row.gravity = Gravity.CENTER_VERTICAL
            row.minimumHeight = dp(SAVED_HOST_ROW_HEIGHT_DP)
            row.setBackgroundResource(R.drawable.bg_button_quiet)
            row.setPadding(dp(14), dp(8), dp(6), dp(8))
            row.contentDescription = "${host.name} ${host.address}"
            row.setOnClickListener { connectToSavedHost(host) }
            row.setOnLongClickListener {
                forgetHostDialog(host)
                true
            }

            val texts = LinearLayout(this)
            texts.orientation = LinearLayout.VERTICAL
            val name = TextView(this)
            name.text = host.name
            name.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            name.setTextColor(getColor(R.color.text_primary))
            name.maxLines = 1
            name.ellipsize = android.text.TextUtils.TruncateAt.END
            val status = TextView(this)
            status.text = probeStatusText(probeResults[host.address])
            status.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            status.setTextColor(getColor(R.color.text_secondary))
            status.maxLines = 1
            status.ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
            probeStatusViews[host.address] = status
            texts.addView(name)
            texts.addView(status)
            row.addView(
                texts,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            )

            val connect = Button(this)
            connect.setText(
                if (probeResults[host.address]?.viewing == true) R.string.device_switch
                else R.string.device_connect
            )
            connect.contentDescription = "${getString(R.string.device_connect)} ${host.name}"
            connect.setBackgroundResource(R.drawable.bg_button_quiet)
            connect.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            connect.isAllCaps = false
            connect.setOnClickListener { connectToSavedHost(host) }
            // 離線且學過 MAC 才給喚醒按鈕；透過任一在線 host 送 magic packet
            val result = probeResults[host.address]
            if (result != null && !result.online && host.mac != null) {
                val wake = Button(this)
                wake.setText(R.string.device_wake)
                wake.contentDescription = "${getString(R.string.device_wake)} ${host.name}"
                wake.setBackgroundResource(R.drawable.bg_button_quiet)
                wake.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                wake.isAllCaps = false
                wake.isEnabled = host.address !in wakingAddresses
                wake.setOnClickListener { wakeHost(host) }
                row.addView(
                    wake,
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        dp(TOUCH_TARGET_DP)
                    )
                )
            }
            probeButtonViews[host.address] = connect
            row.addView(
                connect,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    dp(TOUCH_TARGET_DP)
                )
            )

            val params = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            params.topMargin = dp(8)
            savedHostsList.addView(row, params)
        }
        if (probe) probeSavedHosts(hosts)
    }

    private fun probeStatusText(result: Discovery.ProbeResult?): String = when {
        result == null -> getString(R.string.device_probing)
        result.needsPairing -> getString(R.string.device_needs_pairing)
        !result.online -> getString(R.string.device_offline)
        result.viewing -> getString(
            R.string.device_viewing_latency, result.latencyMs ?: 0
        )
        else -> getString(R.string.device_online_latency, result.latencyMs ?: 0)
    }

    /** 平行探測全部已存裝置；世代編號擋掉 Activity 銷毀後的晚到結果 */
    private fun probeSavedHosts(hosts: List<SavedHost>) {
        if (hosts.isEmpty() || demoSession) return
        wakeTailscaleIfNeeded()
        val generation = ++discoveryGeneration
        var pending = hosts.size
        for (host in hosts) {
            discoveryExecutor.execute {
                val result = runCatching {
                    TailRemoteApiClient(host.address).probeDevice()
                }.getOrElse { Discovery.ProbeResult(online = false) }
                runOnUiThread {
                    if (generation != discoveryGeneration || isFinishing || isDestroyed) {
                        return@runOnUiThread
                    }
                    probeResults[host.address] = result
                    probeStatusViews[host.address]?.text = probeStatusText(result)
                    // 探測順便學 WoL 資訊：離線後才有 MAC 可喚醒
                    Discovery.wakeTarget(result.lan)?.let { target ->
                        settings.savedHosts = SavedHosts.withWolInfo(
                            settings.savedHosts, host.address,
                            target.mac, target.broadcast, target.subnet
                        )
                    }
                    probeButtonViews[host.address]?.setText(
                        if (result.viewing) R.string.device_switch
                        else R.string.device_connect
                    )
                    // 主機自己報的名字比猜的好；使用者取過的名字不蓋掉的判斷太複雜，
                    // 這裡只在名稱等於位址猜測值時更新
                    if (result.online && result.deviceName.isNotEmpty() &&
                        host.name == SavedHosts.defaultName(host.address) &&
                        result.deviceName != host.name
                    ) {
                        settings.savedHosts = SavedHosts.upsert(
                            settings.savedHosts,
                            host.copy(name = result.deviceName)
                        )
                    }
                    pending -= 1
                    // 全部探完重建一次，讓喚醒按鈕依結果出現（不再探測，避免迴圈）
                    if (pending == 0) refreshSavedHosts(probe = false)
                }
            }
        }
    }

    /**
     * Tailscale VPN 沒開時送 CONNECT_VPN 廣播喚醒官方 App。
     * 這是它唯一開放的介面之一：fire-and-forget，沒有回傳值，
     * 更拿不到 peer 清單；探測結果就是答案。絕不送 DISCONNECT。
     */
    private fun wakeTailscaleIfNeeded() {
        if (TailscaleNetProbe.findTailscaleVpnIpv4(this) != null) return
        runCatching {
            val intent = Intent("com.tailscale.ipn.CONNECT_VPN")
                .setPackage("com.tailscale.ipn")
            sendBroadcast(intent)
        }
    }

    /**
     * 喚醒離線裝置：依同 LAN 把握排序試在線 relay，失敗換下一台。
     * 400（MAC 格式）換台也沒用，直接停。送出只代表封包離開 relay，
     * 不保證到得了目標 LAN，文案不宣稱已喚醒。
     */
    private fun wakeHost(host: SavedHost) {
        val mac = host.mac ?: return
        if (!wakingAddresses.add(host.address)) return
        val relays = Discovery.pickRelayHosts(settings.savedHosts, probeResults, host)
        if (relays.isEmpty()) {
            wakingAddresses.remove(host.address)
            Toast.makeText(this, R.string.device_wake_no_relay, Toast.LENGTH_LONG).show()
            return
        }
        refreshSavedHosts(probe = false)
        Thread {
            var sentVia: Pair<SavedHost, String>? = null
            var lastKind: WakeErrorKind? = null
            for (relay in relays) {
                try {
                    val via = TailRemoteApiClient(relay.address).wake(mac, host.broadcast)
                    sentVia = relay to via
                    break
                } catch (e: WakeException) {
                    lastKind = e.kind
                    if (e.kind == WakeErrorKind.BAD_MAC) break
                } catch (e: Exception) {
                    lastKind = WakeErrorKind.OTHER
                }
            }
            runOnUiThread {
                wakingAddresses.remove(host.address)
                if (isFinishing || isDestroyed) return@runOnUiThread
                val sent = sentVia
                if (sent == null) {
                    val message = when (lastKind) {
                        WakeErrorKind.FORBIDDEN -> R.string.device_wake_forbidden
                        WakeErrorKind.BAD_MAC -> R.string.device_wake_bad_mac
                        else -> R.string.device_wake_failed
                    }
                    Toast.makeText(this, message, Toast.LENGTH_LONG).show()
                    refreshSavedHosts(probe = false)
                } else {
                    Toast.makeText(
                        this,
                        getString(
                            R.string.device_wake_sent,
                            sent.second.ifBlank { sent.first.name }
                        ),
                        Toast.LENGTH_LONG
                    ).show()
                    // 給它開機時間，稍後重新探測更新狀態
                    savedHostsList.postDelayed({ refreshSavedHosts() }, 6_000)
                }
            }
        }.start()
    }

    /** 點裝置直接連：位址填好，token 從安全儲存取（沒有就清空，Serve 模式不需要） */
     * 點裝置直接連：位址填好，token 從安全儲存取、用參數傳進連線，
     * 不填進輸入框（截圖/無障礙服務看不到）。輸入框清空避免用到舊 token。
     */
    private fun connectToSavedHost(host: SavedHost) {
        hostInput.setText(host.address)
        tokenInput.setText("")
        showConnectMessage(null)
        connect(tokenOverride = secureStore.get(SecureStore.hostTokenKey(host.address)))
    }

    private fun forgetHostDialog(host: SavedHost) {
        AlertDialog.Builder(this)
            .setTitle(host.name)
            .setMessage(R.string.device_forget_message)
            .setPositiveButton(R.string.saved_host_delete) { _, _ ->
                settings.savedHosts = SavedHosts.remove(settings.savedHosts, host.address)
                secureStore.remove(SecureStore.hostTokenKey(host.address))
                probeResults.remove(host.address)
                refreshSavedHosts()
                Toast.makeText(this, getString(R.string.host_deleted), Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    /**
     * 用短名加裝置：suffix 從連過的主機學到，或使用者自己貼完整 suffix。
     * 探測不帶 token；Tailscale VPN 不在時先警告，名稱可能漏到公開 DNS。
     */
    private fun addDeviceByNameDialog() {
        val container = LinearLayout(this)
        container.orientation = LinearLayout.VERTICAL
        val padding = dp(20)
        container.setPadding(padding, dp(8), padding, 0)
        val nameInput = EditText(this)
        nameInput.hint = getString(R.string.device_name_hint)
        nameInput.setSingleLine()
        val suffixInput = EditText(this)
        suffixInput.hint = getString(R.string.device_suffix_hint)
        suffixInput.setText(settings.tailnetSuffix ?: "")
        suffixInput.setSingleLine()
        container.addView(nameInput)
        container.addView(suffixInput)
        AlertDialog.Builder(this)
            .setTitle(R.string.device_add)
            .setMessage(
                if (TailscaleNetProbe.findTailscaleVpnIpv4(this) == null) {
                    getString(R.string.device_tailscale_off_warning)
                } else {
                    getString(R.string.device_add_message)
                }
            )
            .setView(container)
            .setPositiveButton(R.string.device_add) { _, _ ->
                val origin = Discovery.candidateOrigin(
                    nameInput.text.toString(), suffixInput.text.toString()
                )
                if (origin == null) {
                    showConnectMessage(getString(R.string.device_add_invalid))
                    return@setPositiveButton
                }
                settings.tailnetSuffix = suffixInput.text.toString().trim().trim('.').lowercase()
                discoveryExecutor.execute {
                    val result = runCatching {
                        TailRemoteApiClient(origin).probeDevice()
                    }.getOrElse { Discovery.ProbeResult(online = false) }
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        // needsPairing（401/403 未確認）也允許加入：連線時再配對
                        if (result.online) {
                            settings.savedHosts = SavedHosts.upsert(
                                settings.savedHosts,
                                SavedHost(
                                    name = result.deviceName.ifEmpty {
                                        nameInput.text.toString().trim()
                                    },
                                    address = origin
                                )
                            )
                            probeResults[origin] = result
                            refreshSavedHosts()
                            Toast.makeText(
                                this, getString(R.string.host_saved), Toast.LENGTH_SHORT
                            ).show()
                        } else {
                            showConnectMessage(getString(R.string.device_not_found))
                        }
                    }
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    /**
     * Tailscale API 唯讀匯入（可選）：貼 OAuth client ID/secret
     * （只需要 devices:core:read）。憑證驗證成功才存進 SecureStore，
     * 已有憑證時可以重新匯入、重貼或清除，不會被壞憑證鎖死。
     */
    private fun tailscaleImportDialog() {
        val existingId = secureStore.get(SecureStore.TAILSCALE_CLIENT_ID)
        val existingSecret = secureStore.get(SecureStore.TAILSCALE_CLIENT_SECRET)
        if (existingId.isNullOrEmpty() || existingSecret.isNullOrEmpty()) {
            tailscaleCredentialDialog(prefillId = existingId ?: "")
            return
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.tailscale_import)
            .setMessage(R.string.tailscale_import_message)
            .setPositiveButton(R.string.tailscale_import) { _, _ ->
                runTailscaleImport(existingId, existingSecret, saveOnSuccess = false, silent = false)
            }
            .setNeutralButton(R.string.tailscale_replace_credential) { _, _ ->
                tailscaleCredentialDialog(prefillId = existingId)
            }
            .setNegativeButton(R.string.tailscale_clear_credential) { _, _ ->
                secureStore.remove(SecureStore.TAILSCALE_CLIENT_ID)
                secureStore.remove(SecureStore.TAILSCALE_CLIENT_SECRET)
                showConnectMessage(getString(R.string.tailscale_credential_cleared))
            }
            .show()
    }

    private fun tailscaleCredentialDialog(prefillId: String) {
        val container = LinearLayout(this)
        container.orientation = LinearLayout.VERTICAL
        val padding = dp(20)
        container.setPadding(padding, dp(8), padding, 0)
        val idInput = EditText(this)
        idInput.hint = getString(R.string.tailscale_client_id_hint)
        idInput.setText(prefillId)
        idInput.setSingleLine()
        val secretInput = EditText(this)
        secretInput.hint = getString(R.string.tailscale_client_secret_hint)
        secretInput.inputType = android.text.InputType.TYPE_CLASS_TEXT or
            android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        secretInput.setSingleLine()
        container.addView(idInput)
        container.addView(secretInput)
        AlertDialog.Builder(this)
            .setTitle(R.string.tailscale_import)
            .setMessage(R.string.tailscale_import_message)
            .setView(container)
            .setPositiveButton(R.string.tailscale_import) { _, _ ->
                val id = idInput.text.toString().trim()
                val secret = secretInput.text.toString().trim()
                if (id.isEmpty() || secret.isEmpty()) {
                    showConnectMessage(getString(R.string.tailscale_import_invalid))
                    return@setPositiveButton
                }
                // 先驗證，成功才存：貼錯不會把舊的可用憑證蓋掉
                runTailscaleImport(id, secret, saveOnSuccess = true, silent = false)
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    /** 開 App 時有已存憑證就自動匯入一次；失敗不吵、也不清憑證 */
    private fun maybeAutoImportTailscale() {
        if (autoImportAttempted || demoSession) return
        autoImportAttempted = true
        val id = secureStore.get(SecureStore.TAILSCALE_CLIENT_ID)
        val secret = secureStore.get(SecureStore.TAILSCALE_CLIENT_SECRET)
        if (id.isNullOrEmpty() || secret.isNullOrEmpty()) return
        runTailscaleImport(id, secret, saveOnSuccess = false, silent = true)
    }

    private fun runTailscaleImport(
        clientId: String,
        clientSecret: String,
        saveOnSuccess: Boolean,
        silent: Boolean
    ) {
        if (!silent) showConnectMessage(getString(R.string.tailscale_importing))
        // 匯入協調用自己的執行緒，探測才不會跟自己搶同一個池子卡死
        Thread {
            val result = runCatching {
                val devices = TailscaleApiClient.fetchDevices(clientId, clientSecret)
                // 先探測，只把確認是 TailRemote 的併進清單，不灌滿上限
                val confirmed = java.util.Collections.synchronizedSet(mutableSetOf<String>())
                val latch = java.util.concurrent.CountDownLatch(
                    Discovery.desktopCandidates(devices).size
                )
                for (device in Discovery.desktopCandidates(devices)) {
                    val origin = device.probeOrigin
                    if (origin == null) {
                        latch.countDown()
                        continue
                    }
                    discoveryExecutor.execute {
                        try {
                            val probe = runCatching {
                                TailRemoteApiClient(origin).probeDevice()
                            }.getOrNull()
                            if (probe != null && probe.online && !probe.needsPairing) {
                                confirmed += origin
                            }
                        } finally {
                            latch.countDown()
                        }
                    }
                }
                latch.await(30, java.util.concurrent.TimeUnit.SECONDS)
                devices to confirmed.toSet()
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                result.fold(
                    onSuccess = { (devices, confirmed) ->
                        if (saveOnSuccess) {
                            val savedId = secureStore.put(
                                SecureStore.TAILSCALE_CLIENT_ID, clientId
                            )
                            val savedSecret = secureStore.put(
                                SecureStore.TAILSCALE_CLIENT_SECRET, clientSecret
                            )
                            if (!savedId || !savedSecret) {
                                showConnectMessage(
                                    getString(R.string.tailscale_credential_save_failed)
                                )
                            }
                        }
                        val before = settings.savedHosts.size
                        settings.savedHosts = Discovery.mergeImported(
                            settings.savedHosts, devices, confirmed
                        )
                        refreshSavedHosts()
                        if (!silent) {
                            showConnectMessage(
                                getString(
                                    R.string.tailscale_import_done,
                                    settings.savedHosts.size - before
                                )
                            )
                        }
                    },
                    onFailure = { error ->
                        if (silent) return@fold
                        val status = (error as? TailscaleApiClient.ApiException)?.status
                        when (status) {
                            // 憑證本身錯才清；403 多半是 scope 不足，保留讓使用者改 scope
                            400, 401 -> {
                                secureStore.remove(SecureStore.TAILSCALE_CLIENT_ID)
                                secureStore.remove(SecureStore.TAILSCALE_CLIENT_SECRET)
                                showConnectMessage(getString(R.string.tailscale_import_failed))
                            }
                            403 -> showConnectMessage(
                                getString(R.string.tailscale_import_scope_failed)
                            )
                            else -> showConnectMessage(
                                getString(R.string.tailscale_import_failed)
                            )
                        }
                    }
                )
            }
        }
    }


    /** 把位址欄現在這台主機存下來，名稱可以改。token 不會被存進去。 */
    private fun saveCurrentHostDialog() {
        val address = SavedHosts.identity(hostInput.text.toString())
        when (val parsed = HostEndpoint.parse(hostInput.text.toString())) {
            is HostEndpoint.Parsed.Ok -> Unit
            is HostEndpoint.Parsed.Rejected -> {
                showConnectMessage(problemMessage(parsed.problem))
                return
            }
        }
        val existing = SavedHosts.find(settings.savedHosts, address)
        val nameInput = EditText(this)
        nameInput.hint = getString(R.string.host_name_hint)
        nameInput.setText(existing?.name ?: SavedHosts.defaultName(address))
        nameInput.setSelection(nameInput.text.length)
        nameInput.setSingleLine()
        val container = FrameLayout(this)
        val padding = dp(20)
        container.setPadding(padding, dp(8), padding, 0)
        container.addView(nameInput)
        AlertDialog.Builder(this)
            .setTitle(R.string.save_host)
            .setView(container)
            .setPositiveButton(R.string.save_host) { _, _ ->
                settings.savedHosts = SavedHosts.upsert(
                    settings.savedHosts,
                    SavedHost(
                        name = nameInput.text.toString(),
                        address = address,
                        displayId = existing?.displayId ?: preferredDisplayFor(address)
                    )
                )
                refreshSavedHosts()
                Toast.makeText(this, getString(R.string.host_saved), Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    /**
     * 連線前先選螢幕：向主機問一次 `/api/status`（需要 token 時用輸入框裡的），
     * 選好的螢幕記下來，下次連線的 offer 就用它。這一步不建立工作階段。
     */
    private fun probeDisplays() {
        if (controller != null || probingDisplays) return
        resetDemo()
        val endpoint = when (val parsed = HostEndpoint.parse(hostInput.text.toString())) {
            is HostEndpoint.Parsed.Ok -> parsed.endpoint
            is HostEndpoint.Parsed.Rejected -> {
                showConnectMessage(problemMessage(parsed.problem))
                return
            }
        }
        val address = SavedHosts.identity(hostInput.text.toString())
        val token = tokenInput.text.toString().trim().ifEmpty {
            Discovery.extractToken(hostInput.text.toString()) ?: ""
        }
        probingDisplays = true
        val generation = ++probeGeneration
        chooseDisplayButton.isEnabled = false
        chooseDisplayButton.alpha = DISABLED_ALPHA
        discoveryExecutor.execute {
            val result = try {
                val api = TailRemoteApiClient(endpoint.url)
                if (token.isEmpty()) api.authenticateIfNeeded() else api.authenticateIfNeeded(token)
                Result.success(api.fetchStatus())
            } catch (e: Exception) {
                Result.failure(e)
            }
            runOnUiThread {
                // Activity 已經銷毀（或這是舊的探測）：丟掉結果，不要碰畫面
                if (generation != probeGeneration || isFinishing || isDestroyed) {
                    return@runOnUiThread
                }
                probingDisplays = false
                chooseDisplayButton.isEnabled = true
                chooseDisplayButton.alpha = 1f
                result.fold(
                    onSuccess = { status ->
                        if (status.displays.isEmpty()) {
                            showConnectMessage(getString(R.string.display_none_found))
                        } else {
                            showConnectMessage(null)
                            showDisplayChooser(
                                status.displays,
                                preferredDisplayFor(address),
                                inSession = false,
                                address = address
                            )
                        }
                    },
                    onFailure = { error ->
                        showConnectMessage(
                            when (error) {
                                is HttpStatusException -> when (error.status) {
                                    401 -> getString(R.string.end_need_token)
                                    429 -> getString(R.string.end_too_many_attempts)
                                    else -> getString(R.string.end_host_refused, error.status)
                                }
                                else -> getString(R.string.end_unreachable)
                            }
                        )
                    }
                )
            }
        }
    }

    private fun displayLabel(display: HostDisplay): String {
        val suffix = when {
            display.primary -> getString(R.string.display_primary)
            display.isVirtual -> getString(R.string.display_virtual)
            else -> null
        }
        return if (suffix == null) display.label() else "${display.label()} · $suffix"
    }

    /**
     * 選螢幕的對話框。連線中選了別台就重連切換（協定沒有熱切換），
     * 同一個對話框下面也可以改串流模式，一樣重連套用。
     * 連線前選的只是記下來，下次連線用。
     */
    private fun showDisplayChooser(
        displays: List<HostDisplay>,
        selectedId: String?,
        inSession: Boolean,
        address: String = SavedHosts.identity(sessionHost)
    ) {
        val container = LinearLayout(this)
        container.orientation = LinearLayout.VERTICAL
        val padding = dp(20)
        container.setPadding(padding, dp(8), padding, dp(8))

        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.choose_display)
            .setView(ScrollView(this).apply { addView(container) })
            .setNegativeButton(R.string.cancel, null)
            .create()

        val checkedId = Displays.choose(displays, selectedId)?.id
        for (display in displays) {
            val option = RadioButton(this)
            option.text = displayLabel(display)
            option.isChecked = display.id == checkedId
            option.minimumHeight = dp(TOUCH_TARGET_DP)
            option.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            option.setOnClickListener {
                dialog.dismiss()
                onDisplayChosen(display, inSession, address)
            }
            container.addView(option)
        }

        if (inSession) {
            val title = TextView(this)
            title.setText(R.string.settings_stream_mode)
            title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            title.setTextColor(getColor(R.color.text_secondary))
            title.setPadding(0, dp(16), 0, dp(4))
            container.addView(title)
            for (mode in StreamMode.values()) {
                val option = RadioButton(this)
                option.text = "${getString(streamModeLabel(mode))} · ${mode.fps} fps"
                option.isChecked = mode == settings.streamMode
                option.minimumHeight = dp(TOUCH_TARGET_DP)
                option.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                option.setOnClickListener {
                    dialog.dismiss()
                    if (mode != settings.streamMode) {
                        settings.streamMode = mode
                        releaseModifiers()
                        controller?.setStreamMode(mode)
                        Toast.makeText(
                            this,
                            getString(R.string.stream_switch_reconnecting),
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
                container.addView(option)
            }
            val caption = TextView(this)
            caption.setText(R.string.stream_mode_caption)
            caption.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            caption.setTextColor(getColor(R.color.text_tertiary))
            caption.setPadding(0, dp(8), 0, 0)
            container.addView(caption)
        }
        dialog.show()
    }

    private fun streamModeLabel(mode: StreamMode): Int = when (mode) {
        StreamMode.DATA_SAVER -> R.string.stream_data_saver
        StreamMode.STANDARD -> R.string.stream_standard
        StreamMode.HIGH -> R.string.stream_high
    }

    private fun onDisplayChosen(display: HostDisplay, inSession: Boolean, address: String) {
        // 選擇先存下來：連線中切換和下次連線都用同一份紀錄
        if (address.isNotEmpty()) {
            settings.preferredDisplay = address to display.id
            SavedHosts.find(settings.savedHosts, address)?.let { existing ->
                settings.savedHosts = SavedHosts.upsert(
                    settings.savedHosts,
                    existing.copy(displayId = display.id)
                )
                refreshSavedHosts()
            }
        }
        if (!inSession) {
            Toast.makeText(
                this,
                getString(R.string.display_selected, displayLabel(display)),
                Toast.LENGTH_SHORT
            ).show()
            return
        }
        if (display.id == currentDisplayId) return
        currentDisplayId = display.id
        releaseModifiers()
        sessionView.releaseHeldInput()
        if (controller?.switchDisplay(display.id) == true) {
            Toast.makeText(
                this,
                getString(R.string.display_switch_reconnecting),
                Toast.LENGTH_SHORT
            ).show()
        } else {
            reportIfNotSent(false)
        }
    }

    /**
     * 把本機剪貼簿逐字打過去（按鍵模式，鎖定畫面也收）。
     * 剪貼簿空的、或一個字都打不出去（例如全是中文）時直接講清楚、不送；
     * 打不出去的字元數量由原生回報，和一般按鍵模式打字一樣。
     * 剪貼簿內容不寫紀錄。
     */
    private fun typeClipboard() {
        if (demoSession) {
            reportIfNotSent(false)
            return
        }
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clip = clipboard.primaryClip
        val text = if (clip != null && clip.itemCount > 0) {
            clip.getItemAt(0).coerceToText(this)?.toString()
        } else {
            null
        }
        val plan = ClipboardTyping.plan(text)
        when {
            plan.isEmpty ->
                Toast.makeText(this, getString(R.string.clipboard_empty), Toast.LENGTH_SHORT).show()
            plan.typeable == 0 ->
                Toast.makeText(
                    this,
                    getString(R.string.clipboard_untyped_only, plan.untypeable),
                    Toast.LENGTH_LONG
                ).show()
            else -> {
                releaseModifiers()
                if (controller?.typeClipboardText(plan.text) != true) {
                    reportIfNotSent(false)
                } else if (plan.truncated > 0) {
                    Toast.makeText(
                        this,
                        getString(R.string.clipboard_typing_truncated, plan.typeable, plan.truncated),
                        Toast.LENGTH_LONG
                    ).show()
                } else {
                    Toast.makeText(
                        this,
                        getString(R.string.clipboard_typing, plan.typeable),
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
    }

    // ---- 設定 ----

    private fun openSettings() {
        hideKeyboard(hostInput)
        showPage(settingsPage)
    }

    private fun closeSettings() {
        showPage(connectPage)
    }

    private fun bindSettingsControls() {
        bindSegments(
            listOf(
                R.id.speed_slow to PointerSpeed.SLOW,
                R.id.speed_normal to PointerSpeed.NORMAL,
                R.id.speed_fast to PointerSpeed.FAST
            ),
            { settings.pointerSpeed },
            { settings.pointerSpeed = it }
        )
        bindSegments(
            listOf(R.id.scroll_natural to false, R.id.scroll_reverse to true),
            { settings.reverseScroll },
            { settings.reverseScroll = it }
        )
        bindSegments(
            listOf(R.id.haptics_on to true, R.id.haptics_off to false),
            { settings.haptics },
            { settings.haptics = it }
        )
        bindSegments(
            listOf(R.id.keep_on to true, R.id.keep_off to false),
            { settings.keepScreenOn },
            { settings.keepScreenOn = it }
        )
        // 串流模式：下次連線套用；連線中要改走工作階段頁的螢幕對話框（會重連）
        bindSegments(
            listOf(
                R.id.stream_data_saver to StreamMode.DATA_SAVER,
                R.id.stream_standard to StreamMode.STANDARD,
                R.id.stream_high to StreamMode.HIGH
            ),
            { settings.streamMode },
            { settings.streamMode = it }
        )
    }

    /** 一組互斥的選項：點了就存、套用，選中的那個設成 activated（底色換成強調色）。 */
    private fun <T> bindSegments(choices: List<Pair<Int, T>>, current: () -> T, pick: (T) -> Unit) {
        val views = ArrayList<View>(choices.size)
        for (choice in choices) views.add(findViewById<View>(choice.first))
        val refresh = {
            val now = current()
            for (i in choices.indices) views[i].isActivated = choices[i].second == now
        }
        for (i in choices.indices) {
            views[i].setOnClickListener {
                pick(choices[i].second)
                applySettings()
                refresh()
            }
        }
        refresh()
    }

    /** 把設定套到遠端畫面；有真的連線時也照設定開關螢幕保持開啟。 */
    private fun applySettings() {
        sessionView.pointerGainMultiplier = settings.pointerSpeed.multiplier
        sessionView.reverseScroll = settings.reverseScroll
        sessionView.hapticsEnabled = settings.haptics
        if (controller != null) {
            if (settings.keepScreenOn) {
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            } else {
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }
    }

    private fun versionName(): String = try {
        @Suppress("DEPRECATION")
        val info = packageManager.getPackageInfo(packageName, 0)
        info.versionName ?: ""
    } catch (e: Exception) {
        ""
    }

    // ---- 示範模式 ----

    private fun handleDemoIntent(intent: Intent?) {
        val state = DemoState.fromId(intent?.getStringExtra(DemoState.EXTRA)) ?: return
        applyDemo(state)
    }

    /** 切到示範的某個狀態。真的連線中不理會，免得把工作階段蓋掉。 */
    private fun applyDemo(state: DemoState) {
        if (controller != null) return
        resetDemo()
        hideKeyboard(root)
        when (state) {
            DemoState.CONNECT -> {
                showConnectMessage(null)
                showPage(connectPage)
            }
            DemoState.ERROR -> {
                // 範例訊息旁邊一定有「示範模式：範例訊息」，不會被當成真的錯誤
                showConnectMessage(getString(R.string.end_unreachable))
                demoCaption.visibility = View.VISIBLE
                showPage(connectPage)
            }
            DemoState.SETTINGS -> {
                showConnectMessage(null)
                showPage(settingsPage)
            }
            DemoState.CONNECTING,
            DemoState.RECONNECTING,
            DemoState.UNSTABLE,
            DemoState.SESSION,
            DemoState.KEYS -> enterDemoSession(state)
        }
    }

    private fun enterDemoSession(state: DemoState) {
        demoSession = true
        sessionHost = getString(R.string.demo_host)
        prepareSessionChrome(demo = true)
        sessionView.setDemoMode(true)
        when (state) {
            DemoState.CONNECTING -> renderConnecting()
            DemoState.RECONNECTING -> renderReconnecting(DEMO_RETRY_ATTEMPT, DEMO_RETRY_DELAY_MS)
            DemoState.UNSTABLE -> renderUnstable()
            DemoState.KEYS -> {
                renderConnected()
                setKeyPanelOpen(true, raiseKeyboard = false)
                sticky.toggle(StickyModifiers.Modifier.CTRL)
                refreshModifierCaps()
            }
            else -> renderConnected()
        }
        showPage(sessionPage)
    }

    private fun exitDemo() {
        resetDemo()
        showConnectMessage(null)
        showPage(connectPage)
    }

    /** 把示範留下的東西收掉；不是示範的時候只把範例訊息的說明藏起來。 */
    private fun resetDemo() {
        demoCaption.visibility = View.GONE
        if (!demoSession) return
        demoSession = false
        sticky.forget()
        refreshModifierCaps()
        setPulse(false)
        setKeyPanelOpen(false, raiseKeyboard = false)
        overlay.animate().cancel()
        overlay.visibility = View.GONE
        sessionView.releaseHeldInput()
        sessionView.setDemoMode(false)
        demoChip.visibility = View.GONE
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()

    private companion object {
        const val SCREEN_MS = 220L
        const val OVERLAY_MS = 160L
        const val SCREEN_START_SCALE = 0.98f
        const val PULSE_MS = 700L
        const val PULSE_MIN_ALPHA = 0.3f
        const val CONTENT_MAX_WIDTH_DP = 520
        const val KEYCAP_HEIGHT_DP = 48
        const val DISABLED_ALPHA = 0.45f
        const val KEYCAP_MIN_WIDTH_DP = 44
        const val KEYCAP_GAP_DP = 6
        const val KEYCAP_PADDING_DP = 12
        const val KEYCAP_TEXT_SP = 14f
        const val TOUCH_TARGET_DP = 48
        const val SAVED_HOST_ROW_HEIGHT_DP = 56

        // 示範的「重新連線中」卡片上顯示的範例數字
        const val DEMO_RETRY_ATTEMPT = 2
        const val DEMO_RETRY_DELAY_MS = 4000L
    }
}
