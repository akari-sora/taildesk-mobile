// SPDX-License-Identifier: AGPL-3.0-only

package com.taildesk.mobile

import android.app.Activity
import android.app.AlertDialog
import android.app.PictureInPictureParams
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.util.Rational
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.InputMethodManager
import android.widget.TextView
import android.widget.Toast

/**
 * 唯一的 Activity，裡面疊三個頁面：連線、工作階段、設定，一次只顯示一個。
 * 用系統內建的 View，沒有用 Compose 或 androidx。
 *
 * 連線頁在 [ConnectPage]，工作階段頁在 [SessionScreen]，連線的流程和重連在 [SessionController]；
 * 這裡是設定頁、換頁，和這三個之間的接線。
 * 連線成功後權杖只進 [SecureStore]（Keystore 加密），主機位址和名稱在 [SavedHosts]，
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

    private lateinit var computers: ConnectPage
    private lateinit var session: SessionScreen
    private lateinit var settings: AppSettings
    private lateinit var files: TransferPanel

    /** 這次連線的主機和 token；主機認證過了才存下來（[ConnectPage.onHostSeen]） */
    private var sessionAddress = ""
    private var sessionToken = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        NativeBridge.ensureLoaded()
        setContentView(R.layout.activity_main)
        settings = AppSettings(this)

        root = findViewById(R.id.root)
        connectPage = findViewById(R.id.connect_page)
        sessionPage = findViewById(R.id.session_page)
        settingsPage = findViewById(R.id.settings_page)
        session = SessionScreen(this, sessionPage, settings, sessionHost)
        computers = ConnectPage(this, settings, SecureStore(this), computerActions)
        files = TransferPanel(this, root as ViewGroup, settings) { session.onFilesClosed() }
        files.restore(savedInstanceState)

        installInsets(root)
        capContentWidth(findViewById(R.id.settings_content))

        val version = versionName()
        findViewById<TextView>(R.id.footer).text = getString(R.string.footer, version)
        findViewById<TextView>(R.id.about_version_value).text = version

        findViewById<View>(R.id.settings_back).setOnClickListener { closeSettings() }
        bindSettingsControls()
        handleDemoIntent(intent)
        if (savedInstanceState == null) handleFilesIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleDemoIntent(intent)
        handleFilesIntent(intent)
    }

    /** 從傳檔案的通知進來。面板已經開著就不動，免得把「送去哪一台」弄丟 */
    private fun handleFilesIntent(intent: Intent?) {
        if (intent?.getBooleanExtra(EXTRA_FILES, false) == true && !files.isOpen) files.open(null)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        files.save(outState)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (!files.onActivityResult(requestCode, resultCode, data)) {
            @Suppress("DEPRECATION")
            super.onActivityResult(requestCode, resultCode, data)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        files.onPermissionResult(requestCode, grantResults)
    }

    override fun onStart() {
        super.onStart()
        started = true
        noteVisible()
        computers.onStart()
        session.onForeground()
    }

    override fun onStop() {
        started = false
        noteVisible()
        session.onBackground()
        computers.onStop()
        super.onStop()
    }

    override fun onDestroy() {
        files.release()
        computers.close()
        session.closeQuietly()
        super.onDestroy()
    }

    /** 系統不收太長或太扁的小窗。使用者在系統設定裡關掉這個功能的話回 false */
    private fun enterSmallWindow(picture: Rect): Boolean {
        val ratio = SmallWindow.ratio(picture.width(), picture.height())
        val params = PictureInPictureParams.Builder()
            .setAspectRatio(Rational(ratio.first, ratio.second))
            .setSourceRectHint(picture)
            .build()
        return try {
            enterPictureInPictureMode(params)
        } catch (e: IllegalStateException) {
            false
        }
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        // 從小窗按傳檔案的通知回來時，面板剛剛打開，不能關
        if (isInPictureInPictureMode) files.close()
        noteVisible()
        session.onSmallWindowChanged(isInPictureInPictureMode)
    }

    private var started = false

    /** 小窗裡看不到傳檔案的結果，跟在背景一樣。直接關掉小窗時，系統先叫 onStop 才說不是小窗了 */
    private fun noteVisible() {
        isVisible = started && !isInPictureInPictureMode
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        session.onWindowFocusChanged(hasFocus)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean =
        (session.isOpen && !files.isOpen && session.onKeyElsewhere(event)) || super.dispatchKeyEvent(event)

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean =
        super.dispatchGenericMotionEvent(event) || (session.isOpen && session.onUnhandledMouseScroll(event))

    /** 返回鍵：設定頁關掉；工作階段裡一層一層退，見 [SessionScreen.onBack]；連線頁先收表單；其他照系統原本的行為 */
    @Suppress("OVERRIDE_DEPRECATION", "DEPRECATION")
    override fun onBackPressed() {
        when {
            files.isOpen -> files.close()
            settingsPage.visibility == View.VISIBLE -> closeSettings()
            session.isOpen -> session.onBack()
            computers.back() -> Unit
            else -> super.onBackPressed()
        }
    }

    // ---- 版面 ----

    /**
     * 系統列、瀏海和螢幕鍵盤的內縮，只在最外層處理一次。連線頁和設定頁讓開全部；
     * 工作階段頁的遠端畫面佔滿，只有桌面模式的視窗標題列要讓開，其他交給 [SessionScreen.onInsets]。
     */
    private fun installInsets(root: View) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) window.setDecorFitsSystemWindows(false)
        root.setOnApplyWindowInsetsListener { view, insets ->
            val bars: Rect
            val cutout: Rect
            val caption: Rect
            val ime: Int
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                fun rect(type: Int) = insets.getInsets(type).let { Rect(it.left, it.top, it.right, it.bottom) }
                bars = rect(WindowInsets.Type.systemBars())
                cutout = rect(WindowInsets.Type.displayCutout())
                caption = rect(WindowInsets.Type.captionBar())
                ime = insets.getInsets(WindowInsets.Type.ime()).bottom
            } else {
                @Suppress("DEPRECATION")
                bars = Rect(
                    insets.systemWindowInsetLeft, insets.systemWindowInsetTop,
                    insets.systemWindowInsetRight, insets.systemWindowInsetBottom
                )
                cutout = insets.displayCutout?.let {
                    Rect(it.safeInsetLeft, it.safeInsetTop, it.safeInsetRight, it.safeInsetBottom)
                } ?: Rect()
                caption = Rect()
                @Suppress("DEPRECATION")
                val barBottom = maxOf(insets.stableInsetBottom, navigationBarHeight)
                ime = OldInsets.keyboard(bars.bottom, barBottom)
                bars.bottom = minOf(bars.bottom, barBottom)
            }
            if (session.isOpen) {
                // 全螢幕時只讓開視窗標題列。螢幕鍵盤一開，系統會把導覽列叫回來，那時遠端畫面不能跟著變小
                val taken = if (session.fullScreen) caption else bars
                if (session.fullScreen && session.oldSystemBarsShown) cutout.top = maxOf(cutout.top, bars.top)
                view.setPadding(taken.left, taken.top, taken.right, taken.bottom)
                session.onInsets(
                    maxOf(cutout.left - taken.left, 0), maxOf(cutout.top - taken.top, 0),
                    maxOf(cutout.right - taken.right, 0), maxOf(cutout.bottom - taken.bottom, 0),
                    maxOf(ime - taken.bottom, 0)
                )
                files.onInsets(
                    maxOf(cutout.left - taken.left, 0), maxOf(cutout.top - taken.top, 0),
                    maxOf(cutout.right - taken.right, 0), maxOf(maxOf(cutout.bottom, ime) - taken.bottom, 0)
                )
            } else {
                view.setPadding(
                    maxOf(bars.left, cutout.left), maxOf(bars.top, cutout.top),
                    maxOf(bars.right, cutout.right), maxOf(bars.bottom, cutout.bottom, ime)
                )
                files.onInsets(0, 0, 0, 0)
            }
            insets
        }
    }

    /** 導覽列藏起來時系統回報的 stableInsetBottom 是 0，所以要另外問它有多高 */
    @get:Suppress("DiscouragedApi", "InternalInsetResource")
    private val navigationBarHeight: Int by lazy {
        val id = resources.getIdentifier("navigation_bar_height", "dimen", "android")
        if (id == 0) 0 else resources.getDimensionPixelSize(id)
    }

    /** 平板和橫放的時候，設定頁的內容不要拉到整個寬度。連線頁自己排成好幾欄 */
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
     * 換頁。連線頁和設定頁用 220 ms 的淡入加一點放大；工作階段頁裡面有 SurfaceView，不做動畫。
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
        root.requestApplyInsets()
        if (target === sessionPage) return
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
            .setInterpolator(DecelerateInterpolator())
            .withLayer()
    }

    // ---- 連線和工作階段 ----

    private val computerActions = object : ConnectPage.Actions {
        override fun startSession(endpoint: HostEndpoint, address: String, token: String, displayId: String?) {
            if (session.isOpen) return
            val name = SavedHosts.find(settings.savedHosts, address)?.name ?: SavedHosts.defaultName(address)
            sessionAddress = address
            sessionToken = token
            computers.endDemo()
            computers.onSessionStarted()
            session.open(SessionScreen.Target(endpoint, address, name, token, displayId))
            showPage(sessionPage)
        }

        override fun chooseDisplay(displays: List<HostDisplay>, selectedId: String?, address: String) =
            showDisplayChooser(displays, selectedId, address)

        override fun openFiles(host: SavedHost) = files.open(TransferPeer(host.address, host.name))
        override fun openSettings() = showPage(settingsPage)
        override fun openDemo() = applyDemo(DemoState.SESSION)
    }

    private val sessionHost = object : SessionScreen.Host {
        override fun onSessionEnded(end: SessionScreen.End) {
            files.forgetOffer()
            showPage(connectPage)
            if (sessionAddress.isEmpty()) return
            computers.onSessionEnded(sessionAddress, end.error, end.needsToken)
            sessionAddress = ""
            sessionToken = ""
        }

        override fun onHostInfo(info: SessionScreen.HostInfo) = computers.onHostSeen(
            sessionAddress, sessionToken, info.hostName, info.hostVersion, info.statusUrl, info.lan, info.wakeablePeers
        )

        override fun onDisplayChosen(address: String, displayId: String) = computers.onDisplayChosen(address, displayId)

        override fun onSwitchComputer(target: SavedHost) {
            session.closeQuietly()
            if (computers.connectTo(target)) return
            // 存著的位址不能用：連線頁已經寫了原因
            computers.onSessionEnded(sessionAddress)
            showPage(connectPage)
        }

        override fun onOpenFiles(peer: TransferPeer, offer: TransferPanel.Offer) = files.open(peer, offer)
        override fun onSaveFiles(peer: TransferPeer, files: List<HostFile>) =
            this@MainActivity.files.receive(peer, files)

        override fun onFilesOffered() = files.refreshOffer()
        override fun onInsetsNeeded() = root.requestApplyInsets()
        override fun onSmallWindow(picture: Rect): Boolean = enterSmallWindow(picture)
    }

    private fun hideKeyboard(view: View) {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.hideSoftInputFromWindow(view.windowToken, 0)
    }

    private fun displayLabel(display: HostDisplay): String {
        val suffix = when {
            display.primary -> getString(R.string.display_primary)
            display.isVirtual -> getString(R.string.display_virtual)
            else -> null
        }
        return if (suffix == null) display.label() else "${display.label()} · $suffix"
    }

    /** 連線前選螢幕的對話框，選的只是記下來，下次連線用。連線中的選單在 [SessionScreen] */
    private fun showDisplayChooser(displays: List<HostDisplay>, selectedId: String?, address: String) {
        val checked = displays.indexOf(Displays.choose(displays, selectedId))
        AlertDialog.Builder(this)
            .setTitle(R.string.choose_display)
            .setSingleChoiceItems(displays.map { displayLabel(it) }.toTypedArray<CharSequence>(), checked) { dialog, i ->
                dialog.dismiss()
                computers.onDisplayChosen(address, displays[i].id)
                val text = getString(R.string.display_selected, displayLabel(displays[i]))
                Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    // ---- 設定 ----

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
        // 這裡改的下次連線套用；連線中要改走工作階段頁的選單
        bindSegments(
            listOf(
                R.id.stream_data_saver to StreamMode.DATA_SAVER,
                R.id.stream_standard to StreamMode.STANDARD,
                R.id.stream_high to StreamMode.HIGH
            ),
            { settings.streamMode },
            { settings.streamMode = it }
        )
        bindSegments(
            listOf(R.id.sound_on to true, R.id.sound_off to false),
            { settings.hostSound },
            { settings.hostSound = it }
        )
        bindSegments(
            listOf(R.id.picture_sharp to PictureChoice.SHARP, R.id.picture_fast to PictureChoice.FAST),
            { settings.pictureChoice },
            { settings.pictureChoice = it }
        )
        bindSegments(
            listOf(
                R.id.modifiers_auto to ModifierMapping.AUTO,
                R.id.modifiers_printed to ModifierMapping.PRINTED,
                R.id.modifiers_swapped to ModifierMapping.SWAPPED
            ),
            { settings.modifierMapping },
            { settings.modifierMapping = it }
        )
        bindSegments(
            listOf(R.id.keyboard_ime_on to true, R.id.keyboard_ime_off to false),
            { settings.keyboardUsesIme },
            { settings.keyboardUsesIme = it }
        )
        bindSegments(
            listOf(R.id.system_keys_on to true, R.id.system_keys_off to false),
            { settings.captureSystemKeys },
            { settings.captureSystemKeys = it }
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
                session.applySettings()
                refresh()
            }
        }
        refresh()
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
        if (session.isOpen && !session.isDemo) return
        session.closeQuietly()
        computers.endDemo()
        hideKeyboard(root)
        when (state) {
            DemoState.CONNECT -> showPage(connectPage)
            DemoState.COMPUTERS -> {
                computers.showDemoComputers()
                showPage(connectPage)
            }
            DemoState.ERROR -> {
                computers.showDemoError()
                showPage(connectPage)
            }
            DemoState.SETTINGS -> showPage(settingsPage)
            else -> {
                session.openDemo(state)
                showPage(sessionPage)
            }
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()

    companion object {
        /** 啟動時打開傳檔案的面板（通知用） */
        const val EXTRA_FILES = "files"

        /** 畫面看得到的時候，傳完不用再跳通知 */
        @Volatile
        var isVisible = false
            private set

        private const val SCREEN_MS = 220L
        private const val SCREEN_START_SCALE = 0.98f
        private const val CONTENT_MAX_WIDTH_DP = 520
    }
}
