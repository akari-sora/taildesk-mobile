// SPDX-License-Identifier: AGPL-3.0-only

package com.taildesk.mobile

import android.app.Activity
import android.content.ClipboardManager
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.hardware.input.InputManager
import android.os.Build
import android.os.SystemClock
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.view.accessibility.AccessibilityManager
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.util.EnumMap
import kotlin.math.abs

/**
 * 工作階段頁：遠端畫面佔滿視窗，控制列、選單、按鍵面板和狀態卡片浮在上面（`session_page.xml`）。
 * 從 [open] 到 [Host.onSessionEnded] 之間，這個類別管 [SessionController] 的一生。
 *
 * 選單和面板都在同一個視窗裡，不開對話框：開新視窗會讓這個視窗失去焦點，滑鼠鎖會掉、按著的鍵會放開。
 */
class SessionScreen(
    private val activity: Activity,
    private val page: View,
    private val settings: AppSettings,
    private val host: Host
) {
    interface Host {
        /** 工作階段結束，回連線頁 */
        fun onSessionEnded(end: End)

        /** 主機連得到，而且認證過了 */
        fun onHostInfo(info: HostInfo)

        /** 使用者在選單裡選了螢幕，下次連這台也用它 */
        fun onDisplayChosen(address: String, displayId: String)

        /** 從工作階段裡直接換到另一台 */
        fun onSwitchComputer(target: SavedHost)

        /** 系統列要藏還是要顯示，內縮要重算 */
        fun onInsetsNeeded()
    }

    /** [error] 是給使用者看的一句話；是 null 代表使用者自己離開的 */
    class End(val error: String?, val needsToken: Boolean = false)

    class HostInfo(
        val platform: String,
        val hostVersion: String,
        val hostName: String,
        val displays: List<HostDisplay>,
        val displayId: String?,
        val statusUrl: String,
        val lan: List<Discovery.LanInterface>,
        val wakeablePeers: List<Discovery.WakeablePeer>
    )

    /** 一次連線要的東西；「拿回來」時原樣再用一次 */
    class Target(val endpoint: HostEndpoint, val address: String, val name: String, val token: String, val displayId: String?)

    val view: RemoteSessionView = page.findViewById(R.id.session_view)

    private val overlay: View = page.findViewById(R.id.overlay)
    private val overlayProgress: View = page.findViewById(R.id.overlay_progress)
    private val overlayTitle: TextView = page.findViewById(R.id.overlay_title)
    private val overlayDetail: TextView = page.findViewById(R.id.overlay_detail)
    private val overlayAction: Button = page.findViewById(R.id.overlay_action)
    private val overlayDisconnect: Button = page.findViewById(R.id.overlay_disconnect)

    private val barArea: View = page.findViewById(R.id.bar_area)
    private val bar: View = page.findViewById(R.id.top_bar)
    private val computerButton: View = page.findViewById(R.id.computer_button)
    private val statusButton: View = page.findViewById(R.id.status_button)
    private val statusDot: View = page.findViewById(R.id.status_dot)
    private val computerName: TextView = page.findViewById(R.id.computer_name)
    private val statusText: TextView = page.findViewById(R.id.status_text)
    private val keyboardButton: ImageView = page.findViewById(R.id.keyboard_button)
    private val moreButton: ImageView = page.findViewById(R.id.more_button)
    private val disconnectButton: Button = page.findViewById(R.id.disconnect_button)
    private val handle: TextView = page.findViewById(R.id.bar_handle)
    private val notice: TextView = page.findViewById(R.id.session_notice)
    private val menu: View = page.findViewById(R.id.menu)
    private val menuRows: LinearLayout = page.findViewById(R.id.menu_rows)

    private val keyPanel: View = page.findViewById(R.id.key_panel)
    private val keyRowScroll: View = page.findViewById(R.id.key_row_scroll)
    private val keyRow: LinearLayout = page.findViewById(R.id.key_row)
    private val textInput: EditText = page.findViewById(R.id.text_input)
    private val passwordButton: ImageView = page.findViewById(R.id.password_button)
    private val textModeButton: Button = page.findViewById(R.id.text_mode_button)
    private val sendButton: Button = page.findViewById(R.id.send_button)

    private val inputMethods = activity.getSystemService(InputMethodManager::class.java)
    private val inputDevices = activity.getSystemService(InputManager::class.java)
    private val accessibility = activity.getSystemService(AccessibilityManager::class.java)
    private val systemKeys = SystemKeys(activity)
    private val density = activity.resources.displayMetrics.density
    private val decelerate = DecelerateInterpolator()

    private var controller: SessionController? = null
    private val connection = ConnectionPanel(activity) { controller }
    private val clipboard = ClipboardPanel(activity, page, { controller }, { releaseModifiers() }, { explain(it) })
    private var target: Target? = null

    /** 示範：不連網路，什麼都不會送出去；[controller] 一定是 null */
    private var demo = false

    /** 工作階段頁有沒有開著（連線中、示範、被接手的卡片都算） */
    val isOpen: Boolean get() = target != null || demo
    val isDemo: Boolean get() = demo

    private var platform: String? = null
    private var displays: List<HostDisplay> = emptyList()
    private var displayId: String? = null

    private val barLogic = BarLogic()
    private val recheckBar = Runnable { renderBar() }
    private var retryAt = 0L
    private var retryAttempt = 0
    private val tick = object : Runnable {
        override fun run() {
            renderCountdown()
            if (retryAt > 0L) page.postDelayed(this, 250)
        }
    }

    // ---- 開始和結束 ----

    fun open(next: Target) {
        closeQuietly()
        target = next
        prepare(next.name, demo = false)
        renderConnecting()
        val created = SessionController(
            activity, view, next.endpoint, next.token,
            object : SessionController.Callbacks {
                override fun onStatus(status: SessionLogic.Status) = showStatus(status)
                override fun onNotice(notice: SessionLogic.Notice) = showNotice(notice)
                override fun onStreamChanged() = toast(R.string.quality_applied)
                override fun onHostText(text: String) = clipboard.onHostText(text)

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
                    HostInfo(
                        platform, hostVersion, hostName, displays, currentDisplayId.takeIf { it.isNotEmpty() },
                        statusUrl, lan, wakeablePeers
                    )
                )
            },
            settings.textInputMode,
            next.displayId,
            settings.streamMode,
            settings.pictureChoice,
            settings.hostSound
        )
        controller = created
        applySettings()
        created.start()
    }

    /** 進工作階段頁之前把上一次留下的東西清掉 */
    private fun prepare(name: String, demo: Boolean) {
        this.demo = demo
        platform = null
        displays = emptyList()
        displayId = null
        view.hardware.hostPlatform = null
        clipboard.clear()
        connection.close()
        sticky.forget()
        view.stickyMask = 0
        refreshModifierCaps()
        val leaveLabel = if (demo) R.string.demo_exit else R.string.disconnect
        disconnectButton.setText(leaveLabel)
        overlayDisconnect.setText(leaveLabel)
        setComputerName(name)
        setPasswordMode(false)
        textInput.setText("")
        setKeyPanelOpen(false, raiseKeyboard = false)
        closeMenu()
        hideOverlay(animated = false)
        fullScreen = true
        barLogic.pinned = settings.barPinned
        barLogic.steady = false
        inputDevices?.registerInputDeviceListener(deviceListener, null)
        watchOldSystemBars()
        applySystemBars()
        view.requestFocus()
        renderBar()
    }

    /** 使用者按了中斷、離開示範，或按了兩次返回 */
    fun leave() = finish(End(null))

    private fun finish(end: End) {
        closeQuietly()
        host.onSessionEnded(end)
    }

    /** 收掉工作階段，不換頁、不通知。沒有開著就什麼都不做 */
    fun closeQuietly() {
        if (!isOpen) return
        // 先放開再 stop()：stop() 之後就送不出去了
        releaseEverything()
        controller?.stop()
        controller = null
        target = null
        clipboard.clear()
        connection.close()
        notice.removeCallbacks(hideNotice)
        hideNotice.run()
        if (demo) view.setDemoMode(false)
        demo = false
        stopCountdown()
        closeMenu()
        setPasswordMode(false)
        setKeyPanelOpen(false, raiseKeyboard = false)
        hideOverlay(animated = false)
        view.hardware.setLock(false)
        inputDevices?.unregisterInputDeviceListener(deviceListener)
        systemKeys.capture(false)
        page.removeCallbacks(recheckBar)
        page.removeCallbacks(askForFullScreen)
        page.removeCallbacks(hideOldBars)
        activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        showSystemBars()
        host.onInsetsNeeded()
    }

    fun onForeground() {
        controller?.onForeground()
    }

    /** 到背景之前把還按著的東西放開，主機上才不會留著按住的 Ctrl 或滑鼠左鍵 */
    fun onBackground() {
        releaseEverything()
        connection.close()
        controller?.onBackground()
    }

    private fun releaseEverything() {
        cancelKeyRepeats()
        releaseModifiers()
        view.releaseHeldInput()
    }

    /**
     * 返回鍵。回 true 代表這裡用掉了。放大中先回到整個畫面；最後一層要按兩次，
     * 因為從螢幕邊緣往裡滑（操作遠端電腦時很常發生）也是返回。
     */
    fun onBack(): Boolean {
        when {
            view.hardware.wantsLock -> view.hardware.setLock(false)
            menu.visibility == View.VISIBLE -> if (menuPage == MenuPage.MAIN || !menuFromMain) closeMenu() else openMenu(MenuPage.MAIN)
            keyPanelOpen -> setKeyPanelOpen(false, raiseKeyboard = false)
            view.isZoomed -> view.resetZoom()
            demo || overlay.visibility == View.VISIBLE -> leave()
            leaveAgain.pressed(SystemClock.uptimeMillis()) -> leave()
            else -> toast(R.string.press_again_to_leave)
        }
        return true
    }

    private val leaveAgain = PressTwice()

    // ---- 狀態 ----

    private fun showStatus(status: SessionLogic.Status) {
        when (status) {
            SessionLogic.Status.Connecting -> renderConnecting()
            SessionLogic.Status.Connected -> renderSteady()
            SessionLogic.Status.Unstable -> {
                renderDot(R.string.chip_unstable, R.color.warning, steady = false)
                hideOverlay()
            }
            is SessionLogic.Status.Reconnecting -> {
                // 舊的連線已經不在了：能送就送放開，送不出去也把畫面上的狀態清掉
                releaseEverything()
                renderReconnecting(status.attempt, status.delayMs)
            }
            is SessionLogic.Status.Ended -> showEnd(status.reason)
        }
    }

    private fun showEnd(reason: SessionLogic.EndReason) {
        val last = target
        if (reason != SessionLogic.EndReason.TakenOver || last == null) {
            finish(End(describe(reason), needsToken = reason == SessionLogic.EndReason.NeedToken))
            return
        }
        // 另一台正在看這部電腦。留在這一頁問要不要拿回來，不要自己搶
        releaseEverything()
        controller?.stop()
        controller = null
        // 被接手之後沒有人在看這支手機：讓螢幕照系統的時間關。拿回來時 open() 會再設一次
        activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        stopCountdown()
        closeMenu()
        setKeyPanelOpen(false, raiseKeyboard = false)
        view.hardware.setLock(false)
        renderDot(R.string.end_taken_over, R.color.warning, steady = false)
        showOverlay(
            title = activity.getString(R.string.end_taken_over),
            detail = activity.getString(R.string.end_taken_over_detail, last.name),
            busy = false,
            leaveLabel = R.string.close,
            action = R.string.take_back
        ) { open(last) }
    }

    private fun renderConnecting() {
        renderDot(R.string.chip_connecting, R.color.warning, steady = false)
        stopCountdown()
        // 連線卡住時也要能取消，不要只能等它自己失敗
        showOverlay(activity.getString(R.string.overlay_connecting), computerName.text, busy = true)
    }

    private fun renderSteady() {
        renderDot(R.string.chip_connected, R.color.success, steady = true)
        stopCountdown()
        hideOverlay()
        updateSystemKeys()
        wakeBar()
    }

    private fun renderReconnecting(attempt: Int, delayMs: Long) {
        renderDot(R.string.chip_reconnecting, R.color.warning, steady = false)
        retryAttempt = attempt
        retryAt = if (delayMs > 0) SystemClock.uptimeMillis() + delayMs else 0L
        showOverlay(
            title = activity.getString(R.string.overlay_reconnecting),
            detail = "",
            busy = true,
            // 已經在試的時候沒有東西可以提早
            action = if (delayMs > 0) R.string.try_now else null
        ) { controller?.retryNow() }
        page.removeCallbacks(tick)
        tick.run()
    }

    private fun renderCountdown() {
        val left = (retryAt - SystemClock.uptimeMillis() + 999) / 1000
        overlayDetail.text = if (retryAt > 0L && left > 0) {
            activity.getString(R.string.overlay_retry, retryAttempt, left.toString())
        } else {
            retryAt = 0L
            overlayAction.visibility = View.GONE
            activity.getString(R.string.reconnecting_now, retryAttempt)
        }
    }

    private fun stopCountdown() {
        retryAt = 0L
        page.removeCallbacks(tick)
    }

    private fun renderDot(textRes: Int, colorRes: Int, steady: Boolean) {
        statusText.setText(if (demo) R.string.demo_mode else textRes)
        statusDot.backgroundTintList = ColorStateList.valueOf(activity.getColor(colorRes))
        barLogic.steady = steady
        renderBar()
    }

    private fun showOverlay(
        title: CharSequence,
        detail: CharSequence,
        busy: Boolean,
        leaveLabel: Int = if (demo) R.string.demo_exit else R.string.disconnect,
        action: Int? = null,
        onAction: () -> Unit = {}
    ) {
        overlayTitle.text = title
        overlayDetail.text = detail
        overlayProgress.visibility = if (busy) View.VISIBLE else View.GONE
        overlayDisconnect.setText(leaveLabel)
        overlayAction.visibility = if (action != null) View.VISIBLE else View.GONE
        if (action != null) overlayAction.setText(action)
        overlayAction.setOnClickListener { onAction() }
        overlay.animate().cancel()
        if (overlay.visibility != View.VISIBLE) {
            overlay.alpha = 0f
            overlay.visibility = View.VISIBLE
        }
        overlay.animate().alpha(1f).setDuration(FADE_MS).setInterpolator(decelerate)
    }

    private fun hideOverlay(animated: Boolean = true) {
        overlay.animate().cancel()
        if (overlay.visibility != View.VISIBLE) return
        if (!animated) {
            overlay.visibility = View.GONE
            return
        }
        overlay.animate().alpha(0f).setDuration(FADE_MS).setInterpolator(decelerate)
            .withEndAction { overlay.visibility = View.GONE }
        if (textInput.isFocused.not()) view.requestFocus()
    }

    /** 結束原因換成給使用者看的字 */
    private fun describe(reason: SessionLogic.EndReason): String = when (reason) {
        SessionLogic.EndReason.NeedToken -> activity.getString(R.string.end_need_token)
        is SessionLogic.EndReason.HostRefused -> when {
            reason.status == 429 -> activity.getString(R.string.end_too_many_attempts)
            // 主機自己說了原因（例如擷取失敗），照它的話顯示
            reason.detail.isNotBlank() -> activity.getString(R.string.end_host_refused_detail, reason.detail, reason.status)
            else -> activity.getString(R.string.end_host_refused, reason.status)
        }
        SessionLogic.EndReason.TakenOver -> activity.getString(R.string.end_taken_over)
        SessionLogic.EndReason.DirectionSwitched -> activity.getString(R.string.end_direction_switched)
        SessionLogic.EndReason.VideoBlocked -> activity.getString(R.string.end_video_blocked)
        SessionLogic.EndReason.Unreachable -> activity.getString(R.string.end_unreachable)
        SessionLogic.EndReason.BadResponse -> activity.getString(R.string.end_bad_response)
        SessionLogic.EndReason.HostNotReady -> activity.getString(R.string.end_host_not_ready)
        SessionLogic.EndReason.NoDisplay -> activity.getString(R.string.end_no_display)
        SessionLogic.EndReason.NoLocalAddress -> activity.getString(R.string.end_no_local_address)
        is SessionLogic.EndReason.StartFailed -> activity.getString(R.string.end_start_failed, reason.code)
        is SessionLogic.EndReason.DecoderFailed -> activity.getString(R.string.end_decoder_failed, reason.message)
        is SessionLogic.EndReason.EngineFailed -> activity.getString(R.string.end_engine_failed, reason.message)
        SessionLogic.EndReason.GaveUpReconnecting -> activity.getString(R.string.end_gave_up)
        SessionLogic.EndReason.ClosedUnexpectedly -> activity.getString(R.string.end_closed)
        is SessionLogic.EndReason.Unexpected -> activity.getString(R.string.end_unexpected, reason.what)
    }

    private fun showNotice(notice: SessionLogic.Notice) = explain(
        when (notice) {
            is SessionLogic.Notice.TextNotTyped -> activity.getString(R.string.notice_text_not_typed, notice.count)
            SessionLogic.Notice.FallingBackToH264 -> activity.getString(R.string.notice_fallback_h264)
            SessionLogic.Notice.SasFailed -> activity.getString(R.string.notice_sas_failed)
            SessionLogic.Notice.PreferredDisplayMissing -> activity.getString(R.string.notice_display_missing)
            SessionLogic.Notice.ViewOnly -> activity.getString(R.string.notice_view_only)
        }
    )

    private fun showHostInfo(info: HostInfo) {
        platform = info.platform
        displays = info.displays
        displayId = info.displayId
        view.hardware.hostPlatform = info.platform
        if (info.hostName.isNotEmpty() && target?.name == target?.address) setComputerName(info.hostName)
        refreshTextModeButton()
        refreshModifierCaps()
        if (menu.visibility == View.VISIBLE) openMenu(menuPage)
        warnAboutVersion(info.hostVersion)
        host.onHostInfo(info)
    }

    /** 同一個版本只講一次：每次連線都講，看久了就不會有人看 */
    private fun warnAboutVersion(version: String) {
        val notice = SessionLogic.hostVersionNotice(version) ?: return
        val seen = settings.noticedHostVersions
        if (version in seen) return
        settings.noticedHostVersions = seen + version
        val res = if (notice == SessionLogic.Companion.HostVersionNotice.PROTOCOL_CHECKED) {
            R.string.notice_protocol_checked_host
        } else {
            R.string.notice_unverified_host
        }
        explain(activity.getString(res, version))
    }

    // ---- 控制列和把手 ----

    private fun setComputerName(name: String) {
        computerName.text = name
        fitComputerName()
    }

    /** 名稱放不下時先縮字再省略：直拿手機又放大字型時，只剩「Mac…」就分不出是哪一台 */
    private fun fitComputerName() {
        if (page.width == 0) return
        disconnectButton.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)
        val room = page.width - safeLeft - safeRight - disconnectButton.measuredWidth - dp(BAR_FIXED_DP)
        val metrics = activity.resources.displayMetrics
        val full = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, NAME_SP, metrics)
        computerName.paint.textSize = full
        val wanted = computerName.paint.measureText(computerName.text.toString())
        val size = if (wanted > room && wanted > 0f) maxOf(full * room / wanted, full * NAME_MIN_SCALE) else full
        computerName.setTextSize(TypedValue.COMPLEX_UNIT_PX, size)
    }

    private fun wakeBar() {
        barLogic.show(SystemClock.uptimeMillis(), longEnough(BarLogic.STAY_MS))
        renderBar()
    }

    /** 使用者在系統的無障礙設定裡可以要求停久一點 */
    private fun longEnough(ms: Long): Long {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return ms
        val flags = AccessibilityManager.FLAG_CONTENT_CONTROLS or AccessibilityManager.FLAG_CONTENT_TEXT
        return accessibility?.getRecommendedTimeoutMillis(ms.toInt(), flags)?.toLong() ?: ms
    }

    /** 比較長的說明。系統的 toast 只有兩行，字多就被切掉。前一句還在的話接在後面，不要蓋掉 */
    private fun explain(text: String) {
        val shown = notice.visibility == View.VISIBLE
        notice.text = if (shown && text !in notice.text) "${notice.text}\n$text" else text
        notice.visibility = View.VISIBLE
        notice.removeCallbacks(hideNotice)
        notice.postDelayed(hideNotice, longEnough(NOTICE_MS))
    }

    private val hideNotice = Runnable { notice.visibility = View.GONE }

    private fun renderBar() {
        page.removeCallbacks(recheckBar)
        barLogic.forReader = accessibility?.isTouchExplorationEnabled == true
        barLogic.menuOpen = menu.visibility == View.VISIBLE
        barLogic.crowded = keyPanelOpen && isCrowded
        val now = SystemClock.uptimeMillis()
        val visible = barLogic.isVisible(now)
        fade(bar, visible, 1f)
        val locked = view.hardware.wantsLock
        handle.text = if (locked) activity.getString(R.string.mouse_locked, LocalShortcut.MOUSE_LOCK.label) else ""
        handle.contentDescription = activity.getString(if (locked) R.string.mouse_unlock else R.string.show_controls)
        handle.compoundDrawablePadding = if (locked) dp(8) else 0
        fade(
            handle,
            // 鎖住滑鼠時一直在：這是看得見的出口
            (locked || !visible) && !barLogic.crowded && overlay.visibility != View.VISIBLE,
            when {
                locked -> 0.9f
                mouseSeen -> HANDLE_ALPHA_WITH_MOUSE
                else -> HANDLE_ALPHA
            }
        )
        barLogic.recheckIn(now)?.let { page.postDelayed(recheckBar, it + 20) }
    }

    private fun fade(what: View, visible: Boolean, alpha: Float) {
        if (visible) {
            if (what.visibility != View.VISIBLE) {
                what.alpha = 0f
                what.visibility = View.VISIBLE
            }
            what.animate().alpha(alpha).setDuration(FADE_MS).setInterpolator(decelerate).withEndAction(null)
        } else if (what.visibility == View.VISIBLE) {
            what.animate().alpha(0f).setDuration(FADE_MS).setInterpolator(decelerate)
                .withEndAction { what.visibility = View.GONE }
        }
    }

    private fun installHandle() {
        handle.setOnClickListener {
            if (view.hardware.wantsLock) view.hardware.setLock(false) else wakeBar()
        }
        val slop = ViewConfiguration.get(activity).scaledTouchSlop
        var downX = 0f
        var downY = 0f
        var startX = 0f
        var startY = 0f
        var dragging = false
        handle.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    startX = v.x
                    startY = v.y
                    dragging = false
                    v.isPressed = true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downX
                    val dy = event.rawY - downY
                    if (!dragging && abs(dx) < slop && abs(dy) < slop) return@setOnTouchListener true
                    dragging = true
                    moveHandle(startX + dx, startY + dy)
                }
                MotionEvent.ACTION_UP -> {
                    v.isPressed = false
                    if (dragging) saveHandle() else v.performClick()
                }
                MotionEvent.ACTION_CANCEL -> {
                    v.isPressed = false
                    if (dragging) saveHandle()
                }
            }
            true
        }
    }

    private fun moveHandle(x: Float, y: Float) {
        handle.x = x.coerceIn(safeLeft.toFloat(), (page.width - safeRight - handle.width).coerceAtLeast(safeLeft).toFloat())
        handle.y = y.coerceIn(safeTop.toFloat(), (page.height - safeBottom - handle.height).coerceAtLeast(safeTop).toFloat())
    }

    private fun placeHandle() {
        if (handle.width == 0 || page.width == 0) return
        val (fx, fy) = settings.handlePosition
        val roomX = page.width - safeLeft - safeRight - handle.width
        val roomY = page.height - safeTop - safeBottom - handle.height
        moveHandle(safeLeft + fx * roomX, safeTop + fy * roomY)
    }

    private fun saveHandle() {
        val roomX = (page.width - safeLeft - safeRight - handle.width).coerceAtLeast(1)
        val roomY = (page.height - safeTop - safeBottom - handle.height).coerceAtLeast(1)
        settings.handlePosition = (handle.x - safeLeft) / roomX to (handle.y - safeTop) / roomY
    }

    // ---- 全螢幕和內縮 ----

    /** 系統列藏起來。桌面模式要看工作列時，用快速鍵換回來 */
    var fullScreen = true
        private set

    private var safeLeft = 0
    private var safeTop = 0
    private var safeRight = 0
    private var safeBottom = 0
    private var imeBottom = 0

    /** 瀏海和螢幕鍵盤的內縮：遠端畫面不管，浮在上面的東西要讓開 */
    fun onInsets(left: Int, top: Int, right: Int, bottom: Int, ime: Int) {
        safeLeft = left
        safeTop = top
        safeRight = right
        safeBottom = bottom
        val wasOpen = imeBottom > 0
        imeBottom = ime
        view.softKeyboardOpen = ime > 0
        barArea.setPadding(left, top, right, maxOf(bottom, ime))
        placeConnection()
        layoutKeyPanel()
        placeHandle()
        updateCovered()
        if (wasOpen != (ime > 0)) renderBar()
        if (wasOpen && ime == 0) hideOldSystemBarsAgain()
    }

    /** Android 10 以前：螢幕鍵盤打開時系統把狀態列和導覽列叫回來，而且關掉鍵盤之後不會自己收 */
    var oldSystemBarsShown = false
        private set

    private fun watchOldSystemBars() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) return
        @Suppress("DEPRECATION")
        activity.window.decorView.setOnSystemUiVisibilityChangeListener { visibility ->
            oldSystemBarsShown = visibility and View.SYSTEM_UI_FLAG_FULLSCREEN == 0
            if (!isOpen || !fullScreen) return@setOnSystemUiVisibilityChangeListener
            // 浮在上面的控制列要讓開狀態列
            host.onInsetsNeeded()
            if (imeBottom == 0) hideOldSystemBarsAgain()
        }
    }

    private val askForFullScreen = Runnable {
        if (isOpen && fullScreen && oldSystemBarsShown && imeBottom == 0) {
            // 同一個畫格裡放掉又要回來會被合併成「沒變」，隔一下再要
            showSystemBars()
            page.postDelayed(hideOldBars, OLD_BARS_GAP_MS)
        }
    }
    private val hideOldBars = Runnable { if (isOpen && fullScreen) hideSystemBars() }

    private fun hideOldSystemBarsAgain() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) return
        // 旗標沒變的話系統不會理會，所以先放掉再要一次；鍵盤收起來的動畫還在跑時要了也沒用
        page.removeCallbacks(askForFullScreen)
        page.postDelayed(askForFullScreen, OLD_BARS_DELAY_MS)
    }

    private fun placeConnection() =
        connection.place(page, safeLeft + dp(8), safeTop + dp(BAR_SPACE_DP), safeRight + dp(8))

    fun onWindowFocusChanged(focused: Boolean) {
        // 舊系統（Android 11 以前）的對話框和輸入法會把系統列叫回來
        if (focused && isOpen) applySystemBars()
        if (isOpen) updateSystemKeys()
    }

    private fun applySystemBars() = if (fullScreen) hideSystemBars() else showSystemBars()

    private fun hideSystemBars() {
        val window = activity.window
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.insetsController?.apply {
                systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                // 桌面模式的視窗標題列留著，那是移動和關閉視窗的地方
                hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        }
    }

    private fun showSystemBars() {
        val window = activity.window
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.insetsController?.show(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = 0
        }
    }

    private fun toggleFullScreen() {
        fullScreen = !fullScreen
        applySystemBars()
        host.onInsetsNeeded()
    }

    // ---- 選單 ----

    private enum class MenuPage(val title: Int) {
        MAIN(R.string.more), COMPUTERS(R.string.change_computer), DISPLAY(R.string.menu_display),
        SHORTCUTS(R.string.menu_shortcuts), KEYBOARD(R.string.menu_keyboard)
    }

    private var menuPage = MenuPage.MAIN
    private var menuFromMain = false

    private fun toggleMenu(which: MenuPage) {
        if (menu.visibility == View.VISIBLE && menuPage == which) closeMenu() else {
            menuFromMain = false
            openMenu(which)
        }
    }

    private fun closeMenu() {
        if (menu.visibility != View.VISIBLE) return
        menu.visibility = View.GONE
        barLogic.show(SystemClock.uptimeMillis())
        renderBar()
        if (isOpen && !keyPanelOpen) view.requestFocus()
    }

    private fun openMenu(which: MenuPage) {
        if (which == MenuPage.MAIN) menuFromMain = true
        menuPage = which
        menuRows.removeAllViews()
        menu.layoutParams = menu.layoutParams.apply {
            width = minOf(page.width - safeLeft - safeRight - dp(16), dp(MENU_MAX_WIDTH_DP))
        }
        when (which) {
            MenuPage.MAIN -> buildMainMenu()
            MenuPage.COMPUTERS -> buildComputersMenu()
            MenuPage.DISPLAY -> buildDisplayMenu()
            MenuPage.SHORTCUTS -> buildShortcutsMenu()
            MenuPage.KEYBOARD -> buildKeyboardMenu()
        }
        val opening = menu.visibility != View.VISIBLE
        menu.visibility = View.VISIBLE
        if (opening) menu.scrollTo(0, 0)
        renderBar()
        // 實體鍵盤的方向鍵可以選；用手指或滑鼠時不會看到焦點框
        menuRows.getChildAt(0)?.requestFocus()
    }

    private fun buildMainMenu() {
        if (displays.isNotEmpty() || !demo) {
            row(R.string.menu_display, detail = displays.firstOrNull { it.id == displayId }?.let { displayLabel(it) }, leads = true) {
                openMenu(MenuPage.DISPLAY)
            }
        }
        row(R.string.menu_shortcuts, leads = true) { openMenu(MenuPage.SHORTCUTS) }
        row(R.string.menu_keyboard, leads = true) { openMenu(MenuPage.KEYBOARD) }
        // 只有 Windows 主機有意義
        if (platform.equals("windows", ignoreCase = true)) {
            row(R.string.sas) {
                closeMenu()
                reportIfNotSent(controller?.sendSas())
            }
        }
        row(R.string.paste, detail = activity.getString(R.string.paste_description)) {
            closeMenu()
            clipboard.paste()
        }
        if (clipboard.hasHostText) {
            row(R.string.copy_to_phone) {
                closeMenu()
                clipboard.copyToPhone()
            }
        }
        row(R.string.clipboard_type, detail = activity.getString(R.string.clipboard_type_description)) {
            closeMenu()
            typeClipboard()
        }
        row(R.string.panel_open_description) {
            closeMenu()
            connection.open()
        }
        row(R.string.pin_bar, checked = barLogic.pinned) {
            settings.barPinned = !barLogic.pinned
            barLogic.pinned = settings.barPinned
            openMenu(MenuPage.MAIN)
        }
    }

    private fun buildComputersMenu() {
        val current = target?.address?.let { SavedHosts.identity(it) }
        header(R.string.change_computer)
        val others = settings.savedHosts.filter { SavedHosts.identity(it.address) != current }
        if (others.isEmpty()) note(R.string.change_computer_empty)
        for (other in others) {
            row(other.name, detail = other.address.takeIf { it != other.name }) { host.onSwitchComputer(other) }
        }
    }

    private fun buildDisplayMenu() {
        backRow()
        for (display in displays) {
            row(displayLabel(display), checked = display.id == displayId, radio = true) { chooseDisplay(display) }
        }
        header(R.string.settings_stream_mode)
        val shown = displays.firstOrNull { it.id == displayId }
        for (mode in StreamMode.entries) {
            row(
                activity.getString(streamModeLabel(mode)), "${mode.fpsFor(shown)} fps · ${mode.maxBitrateMbps} Mbps",
                checked = mode == settings.streamMode, radio = true
            ) {
                if (mode != settings.streamMode) {
                    settings.streamMode = mode
                    releaseEverything()
                    controller?.setStreamMode(mode)
                }
                closeMenu()
            }
        }
        // 省流量有自己的大小
        if (settings.streamMode == StreamMode.DATA_SAVER) return
        header(R.string.picture_size)
        for (choice in PictureChoice.entries) {
            val sharp = choice == PictureChoice.SHARP
            row(
                activity.getString(if (sharp) R.string.picture_sharp else R.string.picture_fast),
                activity.getString(if (sharp) R.string.picture_sharp_detail else R.string.picture_fast_detail),
                checked = choice == settings.pictureChoice, radio = true
            ) {
                if (choice != settings.pictureChoice) {
                    settings.pictureChoice = choice
                    releaseEverything()
                    controller?.setPictureChoice(choice)
                }
                closeMenu()
            }
        }
    }

    private fun buildShortcutsMenu() {
        backRow()
        val remote = RemoteShortcut.forHost(platform)
        if (remote.isNotEmpty()) header(R.string.shortcuts_remote)
        for (shortcut in remote) {
            row(shortcutTitle(shortcut.meaning), note = shortcut.label) {
                closeMenu()
                releaseEverything()
                if (controller != null) view.sendKeys(shortcut.ops()) else reportIfNotSent(demo)
            }
        }
        header(R.string.shortcuts_app)
        for (shortcut in LocalShortcut.entries) {
            if (shortcut == LocalShortcut.SHORTCUTS) continue
            row(localTitle(shortcut), detail = shortcut.label) {
                closeMenu()
                perform(shortcut)
            }
        }
    }

    private fun buildKeyboardMenu() {
        backRow()
        row(
            R.string.mouse_lock,
            detail = activity.getString(R.string.mouse_lock_detail, LocalShortcut.MOUSE_LOCK.label),
            checked = view.hardware.wantsLock
        ) {
            closeMenu()
            perform(LocalShortcut.MOUSE_LOCK)
        }
        row(R.string.keyboard_ime, detail = activity.getString(R.string.keyboard_ime_detail), checked = settings.keyboardUsesIme) {
            perform(LocalShortcut.INPUT_METHOD)
            openMenu(MenuPage.KEYBOARD)
        }
        row(R.string.system_keys, detail = activity.getString(R.string.system_keys_detail), checked = settings.captureSystemKeys) {
            settings.captureSystemKeys = !settings.captureSystemKeys
            updateSystemKeys()
            openMenu(MenuPage.KEYBOARD)
        }
        header(R.string.modifiers_title)
        for (mapping in ModifierMapping.entries) {
            row(modifierLabel(mapping), checked = mapping == settings.modifierMapping, radio = true) {
                settings.modifierMapping = mapping
                applySettings()
                openMenu(MenuPage.KEYBOARD)
            }
        }
    }

    private fun backRow() = addRow(activity.getString(menuPage.title), null, icon = R.drawable.ic_back, iconFirst = true, spoken = null) {
        if (menuFromMain) openMenu(MenuPage.MAIN) else closeMenu()
    }

    private fun header(textRes: Int) = addText(textRes, R.color.text_secondary, top = 12)

    private fun note(textRes: Int) = addText(textRes, R.color.text_tertiary, top = 4)

    private fun addText(textRes: Int, colorRes: Int, top: Int) {
        val text = TextView(activity)
        text.setText(textRes)
        text.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        text.setTextColor(activity.getColor(colorRes))
        text.setPadding(dp(12), dp(top), dp(12), dp(4))
        menuRows.addView(text)
    }

    private fun row(
        titleRes: Int, detail: String? = null, checked: Boolean? = null, leads: Boolean = false, action: () -> Unit
    ) = row(activity.getString(titleRes), detail, checked, radio = false, leads = leads, action = action)

    private fun row(
        title: String, detail: String? = null, checked: Boolean? = null, radio: Boolean = false, leads: Boolean = false,
        note: String? = null, action: () -> Unit
    ) {
        val icon = when {
            radio && checked == true -> R.drawable.ic_check
            leads -> R.drawable.ic_forward
            else -> 0
        }
        // 開關寫出開或關；單選的用打勾，朗讀時說「開」
        val state = if (checked == null || (radio && !checked)) null else {
            activity.getString(if (checked) R.string.option_on else R.string.option_off)
        }
        val end = note ?: state.takeIf { !radio }
        addRow(title, detail, icon, iconFirst = false, state ?: note, end, highlighted = checked == true, action)
    }

    private fun addRow(
        title: String, detail: String?, icon: Int, iconFirst: Boolean, spoken: String?,
        end: String? = null, highlighted: Boolean = false, action: () -> Unit
    ) {
        val row = LinearLayout(activity)
        row.orientation = LinearLayout.HORIZONTAL
        row.gravity = Gravity.CENTER_VERTICAL
        row.minimumHeight = dp(48)
        row.isFocusable = true
        row.setBackgroundResource(R.drawable.bg_menu_row)
        row.setPadding(dp(12), dp(6), dp(12), dp(6))
        row.contentDescription = listOfNotNull(title, detail, spoken).joinToString(", ")
        val texts = LinearLayout(activity)
        texts.orientation = LinearLayout.VERTICAL
        fun line(text: String, size: Float, color: Int) {
            val line = TextView(activity)
            line.text = text
            line.setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
            line.setTextColor(activity.getColor(color))
            texts.addView(line)
        }
        line(title, 16f, R.color.text_primary)
        if (!detail.isNullOrEmpty()) line(detail, 13f, R.color.text_secondary)
        val image = ImageView(activity)
        if (icon != 0) image.setImageResource(icon)
        val imageSize = LinearLayout.LayoutParams(dp(20), dp(20))
        if (iconFirst) {
            imageSize.marginEnd = dp(8)
            row.addView(image, imageSize)
        }
        row.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        if (end != null) {
            val text = TextView(activity)
            text.text = end
            text.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            text.setTextColor(activity.getColor(if (highlighted) R.color.accent else R.color.text_secondary))
            text.setPadding(dp(12), 0, 0, 0)
            row.addView(text)
        } else if (!iconFirst) {
            imageSize.marginStart = dp(12)
            row.addView(image, imageSize)
        }
        row.setOnClickListener { action() }
        menuRows.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    private fun shortcutTitle(meaning: RemoteShortcut.Meaning): String = activity.getString(
        when (meaning) {
            RemoteShortcut.Meaning.SWITCH_WINDOW -> R.string.shortcut_switch_window
            RemoteShortcut.Meaning.START_MENU -> R.string.shortcut_start_menu
            RemoteShortcut.Meaning.TASK_VIEW -> R.string.shortcut_task_view
            RemoteShortcut.Meaning.SHOW_DESKTOP -> R.string.shortcut_show_desktop
            RemoteShortcut.Meaning.FILES -> R.string.shortcut_files
            RemoteShortcut.Meaning.TASK_MANAGER -> R.string.shortcut_task_manager
            RemoteShortcut.Meaning.CLOSE_WINDOW -> R.string.shortcut_close_window
            RemoteShortcut.Meaning.SCREENSHOT -> R.string.shortcut_screenshot
            RemoteShortcut.Meaning.SCREENSHOT_AREA -> R.string.shortcut_screenshot_area
            RemoteShortcut.Meaning.SETTINGS -> R.string.settings
            RemoteShortcut.Meaning.SEARCH -> R.string.shortcut_search
            RemoteShortcut.Meaning.LOCK -> R.string.shortcut_lock
            RemoteShortcut.Meaning.FORCE_QUIT -> R.string.shortcut_force_quit
            RemoteShortcut.Meaning.FULL_SCREEN -> R.string.full_screen
            RemoteShortcut.Meaning.TERMINAL -> R.string.shortcut_terminal
        }
    )

    private fun localTitle(shortcut: LocalShortcut): String = activity.getString(
        when (shortcut) {
            LocalShortcut.MOUSE_LOCK -> R.string.mouse_lock
            LocalShortcut.FULL_SCREEN -> R.string.full_screen
            LocalShortcut.KEY_PANEL -> R.string.keyboard
            LocalShortcut.INPUT_METHOD -> R.string.keyboard_ime
            LocalShortcut.SHORTCUTS -> R.string.menu_shortcuts
            LocalShortcut.LEAVE -> R.string.disconnect
        }
    )

    private fun modifierLabel(mapping: ModifierMapping): String = activity.getString(
        when (mapping) {
            ModifierMapping.AUTO -> R.string.modifiers_auto
            ModifierMapping.PRINTED -> R.string.modifiers_printed
            ModifierMapping.SWAPPED -> R.string.modifiers_swapped
        }
    )

    private fun streamModeLabel(mode: StreamMode): Int = when (mode) {
        StreamMode.DATA_SAVER -> R.string.stream_data_saver
        StreamMode.STANDARD -> R.string.stream_standard
        StreamMode.HIGH -> R.string.stream_high
    }

    private fun displayLabel(display: HostDisplay): String {
        val suffix = when {
            display.primary -> activity.getString(R.string.display_primary)
            display.isVirtual -> activity.getString(R.string.display_virtual)
            else -> null
        }
        return if (suffix == null) display.label() else "${display.label()} · $suffix"
    }

    private fun chooseDisplay(display: HostDisplay) {
        closeMenu()
        val address = target?.address ?: return
        host.onDisplayChosen(address, display.id)
        if (display.id == displayId) return
        displayId = display.id
        releaseEverything()
        if (controller?.switchDisplay(display.id) != true) reportIfNotSent(false)
    }

    // ---- 實體鍵盤和滑鼠 ----

    /** 用過滑鼠了：把手淡一點，手指用的東西不用那麼明顯 */
    private var mouseSeen = false

    private val deviceListener = object : InputManager.InputDeviceListener {
        override fun onInputDeviceAdded(deviceId: Int) = updateSystemKeys()
        override fun onInputDeviceChanged(deviceId: Int) = Unit
        override fun onInputDeviceRemoved(deviceId: Int) {
            view.hardware.onDeviceRemoved(deviceId)
            updateSystemKeys()
        }
    }

    private fun installHardware() {
        view.hardware.listener = object : HardwareInput.Listener {
            override fun onLocalShortcut(shortcut: LocalShortcut) = perform(shortcut)
            override fun onMouseLockChanged(locked: Boolean) = renderBar()
            override fun onKeySent() = releaseModifiers()
            override fun onMouseUsed() {
                if (mouseSeen) return
                mouseSeen = true
                renderBar()
            }

            override fun onKeyboardUsed(swapped: Boolean) {
                if (!swapped || settings.modifierMapping != ModifierMapping.AUTO || settings.ctrlNoticeShown) return
                settings.ctrlNoticeShown = true
                explain(activity.getString(R.string.notice_ctrl_is_cmd))
            }
        }
    }

    private fun perform(shortcut: LocalShortcut) {
        when (shortcut) {
            LocalShortcut.MOUSE_LOCK -> {
                view.hardware.setLock(!view.hardware.wantsLock)
                renderBar()
            }
            LocalShortcut.FULL_SCREEN -> toggleFullScreen()
            LocalShortcut.KEY_PANEL -> setKeyPanelOpen(!keyPanelOpen, raiseKeyboard = false)
            LocalShortcut.INPUT_METHOD -> {
                settings.keyboardUsesIme = !settings.keyboardUsesIme
                applySettings()
                val state = if (settings.keyboardUsesIme) R.string.option_on else R.string.option_off
                explain("${activity.getString(R.string.keyboard_ime)}: ${activity.getString(state)}")
            }
            LocalShortcut.SHORTCUTS -> {
                // 鎖住滑鼠時點不到選單
                view.hardware.setLock(false)
                toggleMenu(MenuPage.SHORTCUTS)
            }
            LocalShortcut.LEAVE -> leave()
        }
    }

    /** Android can leave a mouse scroll in the fitted margin unhandled after normal dispatch.
     * Do not send it through any local control or modal overlay, and never send a handled scroll twice.
     */
    fun onUnhandledMouseScroll(event: MotionEvent): Boolean {
        if (event.actionMasked != MotionEvent.ACTION_SCROLL ||
            overlay.visibility == View.VISIBLE || menu.visibility == View.VISIBLE) return false
        val x = event.x
        val y = event.y
        fun over(control: View): Boolean {
            if (!control.isShown || control.alpha <= 0f) return false
            val location = IntArray(2)
            control.getLocationInWindow(location)
            return x >= location[0] && x < location[0] + control.width &&
                y >= location[1] && y < location[1] + control.height
        }
        if (over(bar) || over(handle) || over(notice) || over(connection) || over(keyPanel) ||
            over(clipboard.copiedBar)) return false
        return view.forwardUnhandledEdgeScroll(event)
    }

    /** 焦點不在遠端畫面上（選單、輸入框）時的實體鍵盤。回 true 代表用掉了 */
    fun onKeyElsewhere(event: KeyEvent): Boolean {
        if (view.isFocused) return false
        val shortcut = LocalShortcut.match(event.keyCode, event.metaState)
        if (shortcut != null) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) perform(shortcut)
            return true
        }
        if (event.keyCode != KeyEvent.KEYCODE_ESCAPE || (menu.visibility != View.VISIBLE && !keyPanelOpen)) return false
        if (event.action == KeyEvent.ACTION_UP) onBack()
        return true
    }

    /** 有實體鍵盤、連著、視窗在最前面時才跟系統要快速鍵 */
    private fun updateSystemKeys() {
        val wanted = settings.captureSystemKeys && barLogic.steady && !demo && activity.hasWindowFocus() && hasKeyboard()
        systemKeys.capture(wanted)
    }

    private fun hasKeyboard(): Boolean = InputDevice.getDeviceIds().any { id ->
        val device = InputDevice.getDevice(id)
        device != null && !device.isVirtual && device.keyboardType == InputDevice.KEYBOARD_TYPE_ALPHABETIC
    }

    fun applySettings() {
        view.pointerGainMultiplier = settings.pointerSpeed.multiplier
        view.reverseScroll = settings.reverseScroll
        view.hapticsEnabled = settings.haptics
        view.hardware.modifierMapping = settings.modifierMapping
        view.hardware.usesInputMethod = settings.keyboardUsesIme
        refreshTextModeButton()
        if (controller == null) return
        if (settings.keepScreenOn) {
            activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    // ---- 按鍵面板 ----

    private val sticky = StickyModifiers()
    private val modifierCaps = EnumMap<StickyModifiers.Modifier, TextView>(StickyModifiers.Modifier::class.java)

    /** 連發的取消函式，每個可連發的鍵帽一個 */
    private val keyRepeatCancellers = mutableListOf<() -> Unit>()
    private var passwordMode = false

    private val keyPanelOpen: Boolean get() = keyPanel.visibility == View.VISIBLE

    /** 螢幕鍵盤開著、視窗又矮（橫放的手機）：只留打字那一列，畫面才看得到 */
    private val isCrowded: Boolean get() = imeBottom > 0 && page.height < dp(CROWDED_HEIGHT_DP)

    private fun installKeyPanel() {
        for (key in SpecialKeys.ROW) addKeyCap(key)
        sendButton.setOnClickListener { sendTypedText() }
        // 沒打字時送出鈕停用，看得出現在按了沒用
        enableSend(false)
        textInput.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) = enableSend(!s.isNullOrEmpty())
        })
        textInput.onEnter(EditorInfo.IME_ACTION_SEND) { sendTypedText() }
        textModeButton.setOnClickListener { toggleTextInputMode() }
        passwordButton.setOnClickListener { setPasswordMode(!passwordMode) }
    }

    private fun enableSend(on: Boolean) {
        sendButton.isEnabled = on
        sendButton.alpha = if (on) 1f else DISABLED_ALPHA
    }

    private fun setKeyPanelOpen(open: Boolean, raiseKeyboard: Boolean) {
        if (!open) cancelKeyRepeats()
        keyboardButton.imageTintList =
            ColorStateList.valueOf(activity.getColor(if (open) R.color.accent else R.color.text_primary))
        if (open) {
            connection.close()
            keyPanel.visibility = View.VISIBLE
            layoutKeyPanel()
            if (raiseKeyboard) {
                textInput.requestFocus()
                inputMethods?.showSoftInput(textInput, InputMethodManager.SHOW_IMPLICIT)
            }
        } else if (keyPanelOpen) {
            inputMethods?.hideSoftInputFromWindow(textInput.windowToken, 0)
            setPasswordMode(false)
            keyPanel.visibility = View.GONE
            view.requestFocus()
        }
        updateCovered()
        renderBar()
    }

    private fun layoutKeyPanel() {
        keyRowScroll.visibility = if (isCrowded) View.GONE else View.VISIBLE
        val gap = dp(if (isCrowded) 3 else 8)
        keyPanel.setPadding(safeLeft, gap, safeRight, maxOf(safeBottom, imeBottom) + gap)
    }

    /** 面板和螢幕鍵盤蓋住的高度告訴遠端畫面，它自己往上移到看得見游標 */
    private fun updateCovered() {
        view.coveredBottom = if (keyPanelOpen && keyPanel.height > 0) page.height - keyPanel.top else imeBottom
    }

    /** 密碼：字不顯示、用按鍵送（鎖定畫面不收整段文字）、送完就清掉 */
    private fun setPasswordMode(on: Boolean) {
        if (passwordMode == on) return
        passwordMode = on
        if (!on) textInput.setText("")
        textInput.inputType = InputType.TYPE_CLASS_TEXT or
            if (on) InputType.TYPE_TEXT_VARIATION_PASSWORD else InputType.TYPE_TEXT_VARIATION_NORMAL
        textInput.typeface = Typeface.DEFAULT
        textInput.setSelection(textInput.text.length)
        textInput.setHint(if (on) R.string.text_hint_password else R.string.text_hint)
        passwordButton.isActivated = on
        textModeButton.visibility = if (on) View.GONE else View.VISIBLE
    }

    private fun addKeyCap(key: SpecialKeys.Key) {
        val cap = TextView(activity)
        cap.text = key.label
        cap.contentDescription = when (key.code) {
            "Enter" -> activity.getString(R.string.key_enter)
            "Backspace" -> activity.getString(R.string.key_backspace)
            else -> key.label
        }
        cap.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        cap.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        cap.setTextColor(activity.getColorStateList(R.color.keycap_text))
        cap.setBackgroundResource(R.drawable.bg_keycap)
        cap.gravity = Gravity.CENTER
        cap.maxLines = 1
        cap.minWidth = dp(44)
        cap.setPadding(dp(12), 0, dp(12), 0)
        cap.setOnClickListener { onKeyCap(key, it) }
        if (key.repeatable) installKeyRepeat(cap, key)
        val params = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48))
        params.marginEnd = dp(6)
        keyRow.addView(cap, params)
        key.modifier?.let { modifierCaps[it] = cap }
    }

    /**
     * 按住超過首延遲後連發，放開、取消或手指滑出鍵帽就停。整列可以橫向捲動，所以按下先不送：
     * 放開時確認是輕點才送一次，按住到首延遲確認是長按才送第一次並開始連發；
     * 開始捲動時父層攔截觸控、這裡收到取消，什麼都不送，滑動找鍵不會誤送。
     */
    private fun installKeyRepeat(cap: TextView, key: SpecialKeys.Key) {
        var pending: Runnable? = null
        var sentOrCancelled = false
        fun cancelRepeat() {
            pending?.let { cap.removeCallbacks(it) }
            pending = null
            cap.isPressed = false
        }
        keyRepeatCancellers += { cancelRepeat() }
        cap.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.isPressed = true
                    sentOrCancelled = false
                    val runnable = object : Runnable {
                        override fun run() {
                            onKeyCap(key, v, repeat = sentOrCancelled)
                            sentOrCancelled = true
                            v.postDelayed(this, SpecialKeys.REPEAT_INTERVAL_MS)
                        }
                    }
                    pending = runnable
                    v.postDelayed(runnable, SpecialKeys.REPEAT_INITIAL_DELAY_MS)
                }
                MotionEvent.ACTION_MOVE ->
                    if (event.x < 0f || event.y < 0f || event.x > v.width || event.y > v.height) {
                        sentOrCancelled = true
                        cancelRepeat()
                    }
                MotionEvent.ACTION_UP -> {
                    cancelRepeat()
                    if (!sentOrCancelled) onKeyCap(key, v)
                }
                MotionEvent.ACTION_CANCEL -> {
                    sentOrCancelled = true
                    cancelRepeat()
                }
            }
            true
        }
    }

    private fun cancelKeyRepeats() {
        for (cancel in keyRepeatCancellers) cancel()
    }

    private fun onKeyCap(key: SpecialKeys.Key, cap: View, repeat: Boolean = false) {
        // 連發時不每下都震，按下那一下震就夠了
        if (!repeat && view.hapticsEnabled) cap.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
        val modifier = key.modifier
        if (modifier != null) {
            val turningOn = !sticky.isHeld(modifier)
            val sent = applyOps(sticky.toggle(modifier))
            if (turningOn && !sent && !demo) {
                // 沒送出去就不要顯示成按住
                sticky.forget()
                view.stickyMask = 0
                reportIfNotSent(false)
            }
            refreshModifierCaps()
            return
        }
        // 輸入框裡還有字就先送字再送 Enter：打完密碼直接按 ⏎ 應該是送出，不是只送一個 Enter
        if (key.code == "Enter" && textInput.text.isNotEmpty()) sendTypedText()
        // 連發送不出去不要每 50 ms 跳一次提示，按下那一下提示就夠了
        val sent = controller?.tapKey(key.code)
        if (!repeat) reportIfNotSent(sent)
        // 一般鍵按完，黏住的修飾鍵就放開
        releaseModifiers()
    }

    /** 把 [StickyModifiers] 算出來的動作送到主機。只有全部送出去才回傳 true */
    private fun applyOps(ops: List<StickyModifiers.Op>): Boolean {
        view.stickyMask = sticky.mask
        val session = controller ?: return false
        var allSent = true
        for (op in ops) {
            val sent = when (op) {
                is StickyModifiers.Op.Mask -> session.setModifiers(op.mods or view.hardware.mask)
                is StickyModifiers.Op.Key -> session.sendKey(op.code, op.down)
            }
            if (!sent) allSent = false
        }
        return allSent
    }

    /** 放開所有黏住的修飾鍵。送不出去也把本機的狀態清掉，畫面不會卡在按住 */
    private fun releaseModifiers() {
        if (!sticky.anyHeld) return
        applyOps(sticky.releaseAll())
        refreshModifierCaps()
    }

    private fun refreshModifierCaps() {
        modifierCaps[StickyModifiers.Modifier.META]?.text = SpecialKeys.metaLabel(platform)
        for ((modifier, cap) in modifierCaps) {
            val held = sticky.isHeld(modifier)
            cap.isActivated = held
            cap.contentDescription = if (held) activity.getString(R.string.key_sticky_on, cap.text) else cap.text
        }
    }

    /**
     * 切換文字的送法：文字（整段送）⇄ 按鍵（一個字元一組按鍵）。還沒選過時顯示「自動」（依主機平台），
     * 第一次點就切到跟自動相反的那種。選擇存進設定，重連也套用。
     */
    private fun toggleTextInputMode() {
        val current = settings.textInputMode
            ?: if (platform.equals("linux", ignoreCase = true)) TextInputMode.KEYS else TextInputMode.TEXT
        val next = if (current == TextInputMode.TEXT) TextInputMode.KEYS else TextInputMode.TEXT
        settings.textInputMode = next
        controller?.setTextInputMode(next)
        refreshTextModeButton()
    }

    private fun refreshTextModeButton() = textModeButton.setText(
        when (settings.textInputMode) {
            null -> R.string.text_mode_auto
            TextInputMode.TEXT -> R.string.text_mode_text
            TextInputMode.KEYS -> R.string.text_mode_keys
        }
    )

    private fun sendTypedText() {
        val text = textInput.text.toString()
        if (text.isEmpty()) return
        val session = controller
        // 有修飾鍵黏著、又只打一個字母或數字：當成按鍵送，Ctrl+C 這類快速鍵才會成立
        val code = if (sticky.anyHeld && text.length == 1) SpecialKeys.codeForChar(text[0]) else null
        val sent = when {
            demo -> true
            session == null -> false
            code != null -> session.tapKey(code)
            passwordMode -> session.typeClipboardText(text)
            else -> session.sendText(text)
        }
        // 密碼送不出去也不留著
        if (sent || passwordMode) textInput.setText("")
        reportIfNotSent(sent)
        releaseModifiers()
    }

    /**
     * 把本機剪貼簿逐字打過去（按鍵模式，鎖定畫面也收）。剪貼簿空的、或一個字都打不出去（例如全是中文）時
     * 直接講清楚、不送；打不出去的字元數量由原生回報。剪貼簿內容不寫紀錄。
     */
    private fun typeClipboard() {
        if (demo) return reportIfNotSent(false)
        val clipboard = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val text = clipboard.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(activity)?.toString()
        val plan = ClipboardTyping.plan(text)
        when {
            plan.isEmpty -> toast(R.string.clipboard_empty)
            plan.typeable == 0 -> explain(activity.getString(R.string.clipboard_untyped_only, plan.untypeable))
            else -> {
                releaseModifiers()
                if (controller?.typeClipboardText(plan.text) != true) {
                    reportIfNotSent(false)
                } else if (plan.truncated > 0) {
                    explain(activity.getString(R.string.clipboard_typing_truncated, plan.typeable, plan.truncated))
                } else {
                    explain(activity.getString(R.string.clipboard_typing, plan.typeable))
                }
            }
        }
    }

    // ---- 示範 ----

    /** 切到示範的某個狀態；畫面是 [RemoteSessionView] 自己畫的測試圖 */
    fun openDemo(state: DemoState) {
        closeQuietly()
        prepare(activity.getString(R.string.demo_host), demo = true)
        platform = "windows"
        view.hardware.hostPlatform = platform
        refreshModifierCaps()
        view.setDemoMode(true)
        when (state) {
            DemoState.CONNECTING -> renderConnecting()
            DemoState.RECONNECTING -> renderReconnecting(DEMO_RETRY_ATTEMPT, DEMO_RETRY_DELAY_MS)
            DemoState.UNSTABLE -> renderDot(R.string.chip_unstable, R.color.warning, steady = false)
            DemoState.KEYS -> {
                renderSteady()
                setKeyPanelOpen(true, raiseKeyboard = false)
                sticky.toggle(StickyModifiers.Modifier.CTRL)
                refreshModifierCaps()
            }
            else -> renderSteady()
        }
        host.onInsetsNeeded()
    }

    // ---- 小工具 ----

    private fun reportIfNotSent(sent: Boolean?) {
        if (sent != true && !(demo && sent == null)) toast(R.string.notice_not_sent)
    }

    private fun toast(textRes: Int) = Toast.makeText(activity, textRes, Toast.LENGTH_SHORT).show()

    private fun dp(value: Int): Int = (value * density + 0.5f).toInt()

    // 放在最後：上面的欄位都要先建好
    init {
        overlayDisconnect.setOnClickListener { leave() }
        disconnectButton.setOnClickListener { leave() }
        page as FrameLayout
        placeConnection()
        // 在連線中的卡片底下
        page.addView(connection, page.indexOfChild(overlay))
        statusButton.setOnClickListener {
            closeMenu()
            connection.toggle()
        }
        computerButton.setOnClickListener { toggleMenu(MenuPage.COMPUTERS) }
        moreButton.setOnClickListener { toggleMenu(MenuPage.MAIN) }
        keyboardButton.setOnClickListener {
            closeMenu()
            // 示範模式不自動叫出螢幕鍵盤，要打字再自己點輸入框
            setKeyPanelOpen(!keyPanelOpen, raiseKeyboard = !demo)
        }
        bar.setOnHoverListener { _, _ ->
            wakeBar()
            false
        }
        // 點選單外面就關掉；點在畫面上的那一下不送給主機
        barArea.setOnTouchListener { _, event ->
            if (menu.visibility != View.VISIBLE) return@setOnTouchListener false
            if (event.actionMasked == MotionEvent.ACTION_UP) closeMenu()
            true
        }
        notice.setOnClickListener { hideNotice.run() }
        installHandle()
        installKeyPanel()
        installHardware()
        page.addOnLayoutChangeListener { _, left, _, right, _, oldLeft, _, oldRight, _ ->
            if (right - left != oldRight - oldLeft) page.post { fitComputerName() }
            placeHandle()
            placeConnection()
            updateCovered()
        }
        keyPanel.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> updateCovered() }
        applySettings()
    }

    private companion object {
        const val FADE_MS = 160L
        const val HANDLE_ALPHA = 0.6f
        const val HANDLE_ALPHA_WITH_MOUSE = 0.35f
        const val DISABLED_ALPHA = 0.45f
        const val NOTICE_MS = 8000L
        const val CROWDED_HEIGHT_DP = 480
        const val NAME_SP = 15f
        const val NAME_MIN_SCALE = 0.72f

        /** 控制列裡名稱和中斷以外的東西：兩個 48 的按鈕、狀態點和所有間距 */
        const val BAR_FIXED_DP = 48 * 2 + 40 + 4 + 10 + 4 + 8 + 16

        /** 控制列加上下間距的高度 */
        const val BAR_SPACE_DP = 8 + 56 + 8
        const val OLD_BARS_DELAY_MS = 250L
        const val OLD_BARS_GAP_MS = 60L
        const val MENU_MAX_WIDTH_DP = 420

        // 示範的「重新連線中」卡片上顯示的範例數字
        const val DEMO_RETRY_ATTEMPT = 2
        const val DEMO_RETRY_DELAY_MS = 4000L
    }
}

/** 兩秒內按第二次才算數 */
class PressTwice(private val withinMs: Long = 2000L) {
    private var last = Long.MIN_VALUE / 2

    fun pressed(now: Long): Boolean {
        val second = now - last <= withinMs
        last = if (second) Long.MIN_VALUE / 2 else now
        return second
    }
}

/** 輸入框的 Enter（實體鍵盤）和「送出」動作（螢幕鍵盤），按一次只做一次 [action] */
fun EditText.onEnter(imeAction: Int, action: () -> Unit) {
    val once = EnterOnce()
    setOnEditorActionListener { _, actionId, event ->
        val verdict = once.judge(
            actionId, imeAction, event?.action == KeyEvent.ACTION_DOWN, event?.repeatCount ?: 0, event?.downTime
        )
        if (verdict == EnterOnce.Verdict.ACT) action()
        verdict != EnterOnce.Verdict.IGNORE
    }
}
