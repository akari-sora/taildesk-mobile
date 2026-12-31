package com.taildesk.mobile

import android.graphics.Matrix
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.CursorAnchorInfo
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager

/**
 * 實體鍵盤、滑鼠、觸控板和輸入法的事件，換成 [HardwareKeyboard]、[MouseButtons]、[TouchpadGestures] 的輸入，
 * 結果交給 [RemoteSessionView] 送出。判斷的規則在那幾個純邏輯的類別裡，這裡只讀事件的欄位。
 */
class HardwareInput(private val view: RemoteSessionView) {
    interface Listener {
        fun onLocalShortcut(shortcut: LocalShortcut)
        fun onMouseLockChanged(locked: Boolean)

        /** 送出了一個不是修飾鍵的鍵：螢幕上黏著的修飾鍵該放開了 */
        fun onKeySent()

        /** 用到實體鍵盤了。[swapped] 是 Ctrl 和 ⌘／Win 有沒有對調 */
        fun onKeyboardUsed(swapped: Boolean)
        fun onMouseUsed()
    }

    var listener: Listener? = null

    /** 主機平台，決定 Ctrl 和 Cmd 要不要對調；還不知道是 null */
    var hostPlatform: String? = null
    var modifierMapping = ModifierMapping.AUTO

    private val keyboard = HardwareKeyboard()
    private val buttons = MouseButtons()
    private val touchpad = TouchpadGestures()

    /** 組合鍵吃掉的鍵，它的「放開」也不能送 */
    private var swallowedKey = 0

    /** 上一次看到右鍵或側鍵的時間；有些系統把它們另外變成一個「返回」 */
    private var lastOtherButtonMs = 0L

    /** 鎖住滑鼠時觸控板被按下（整塊會按的觸控板）的那顆鍵；沒有是 -1 */
    private var padButton = -1
    private var padX = 0f
    private var padY = 0f

    val mask: Int get() = keyboard.mask

    /** 想要鎖住滑鼠。視窗拿回焦點時再要一次 */
    var wantsLock = false
        private set

    // ---- 鍵盤 ----

    /** 在輸入法之前。回 true 代表吃掉了 */
    fun onKeyBeforeInputMethod(event: KeyEvent): Boolean {
        // 只看不動時，App 自己的快速鍵（全螢幕、中斷連線）還是要能用
        if (!view.acceptsInput && !view.viewOnly) return false
        if (view.acceptsInput && isMouseMadeKey(event)) return true
        val shortcut = LocalShortcut.match(event.keyCode, event.metaState)
        if (shortcut != null && event.action == KeyEvent.ACTION_DOWN) {
            if (event.repeatCount == 0) {
                // 主機已經收到 Ctrl、Alt、Shift 按下，先放開，不然會留在主機上
                view.sendKeys(keyboard.releaseAll())
                swallowedKey = event.keyCode
                listener?.onLocalShortcut(shortcut)
            }
            return true
        }
        if (swallowedKey != 0 && event.keyCode == swallowedKey) {
            if (event.action == KeyEvent.ACTION_UP) swallowedKey = 0
            return true
        }
        if (!view.acceptsInput) return false
        if (!usesInputMethod) return onKey(event)
        if (event.keyCode == KeyEvent.KEYCODE_ESCAPE && event.repeatCount == 0) {
            if (event.action == KeyEvent.ACTION_DOWN) {
                escape.goesIn(composing != null)
            } else if (escape.fingerUp()) {
                tap("Escape")
            }
        }
        view.sendKeys(
            keyboard.beforeInputMethod(
                event.deviceId, event.keyCode, event.scanCode, event.metaState, event.action == KeyEvent.ACTION_DOWN
            )
        )
        return isShortcutForHost(event) && onKey(event)
    }

    /** 用輸入法打字時，帶 Ctrl、Alt 或 Meta 的組合不是在打字。空白鍵例外：那是換輸入法 */
    private fun isShortcutForHost(event: KeyEvent): Boolean =
        !KeyEvent.isModifierKey(event.keyCode) && event.keyCode != KeyEvent.KEYCODE_SPACE &&
            event.metaState and (KeyEvent.META_CTRL_ON or KeyEvent.META_ALT_ON or KeyEvent.META_META_ON) != 0

    fun onKey(event: KeyEvent): Boolean {
        if (!view.acceptsInput) return false
        if (isMouseMadeKey(event)) return true
        // 用輸入法時 Shift 單獨按是切換中英文，不能讓主機的輸入法也跟著切；
        // 真的需要 Shift 的鍵送出時，HardwareKeyboard 會從 metaState 補上
        if (usesInputMethod && (event.keyCode == KeyEvent.KEYCODE_SHIFT_LEFT || event.keyCode == KeyEvent.KEYCODE_SHIFT_RIGHT)) {
            return true
        }
        if (usesInputMethod && event.keyCode == KeyEvent.KEYCODE_ESCAPE && event.action == KeyEvent.ACTION_DOWN &&
            !escape.comesBack()
        ) {
            return true
        }
        val code = HardwareKeys.codeFor(event.keyCode, event.scanCode) ?: return false
        // 音量留給手機；播放鍵只有外接的鍵盤才送給主機，耳機上的不是在操作電腦
        if (code.startsWith("AudioVolume")) return false
        val device = event.device
        if (HardwareKeys.isMediaCode(code) && device?.keyboardType != InputDevice.KEYBOARD_TYPE_ALPHABETIC) return false

        val apple = device != null && ModifierMapping.isAppleVendor(device.vendorId)
        keyboard.swapCtrlMeta = modifierMapping.swaps(hostPlatform, apple)
        val ops = when (event.action) {
            KeyEvent.ACTION_DOWN -> keyboard.press(event.deviceId, event.keyCode, event.scanCode, event.metaState)
            KeyEvent.ACTION_UP -> keyboard.release(event.deviceId, event.keyCode, event.scanCode, event.metaState)
            else -> null
        } ?: return false
        view.sendKeys(ops)
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            if (event.deviceId > 0) listener?.onKeyboardUsed(keyboard.swapCtrlMeta)
        }
        if (event.action == KeyEvent.ACTION_UP && !KeyEvent.isModifierKey(event.keyCode)) listener?.onKeySent()
        return true
    }

    /**
     * Android 把滑鼠的側鍵另外報成「返回」和「前進」鍵；側鍵本身已經送給主機了，這個不能讓它離開畫面。
     * 有些系統把右鍵也變成返回，而且不報右鍵：沒看到別的滑鼠鍵時當成右鍵點一下。
     */
    private fun isMouseMadeKey(event: KeyEvent): Boolean {
        if (!event.isFromSource(InputDevice.SOURCE_MOUSE)) return false
        if (event.keyCode != KeyEvent.KEYCODE_BACK && event.keyCode != KeyEvent.KEYCODE_FORWARD) return false
        if (event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP &&
            event.eventTime - lastOtherButtonMs > OTHER_BUTTON_MS
        ) {
            view.mouseButton(NativeBridge.BUTTON_RIGHT, true)
            view.mouseButton(NativeBridge.BUTTON_RIGHT, false)
        }
        return true
    }

    // ---- 沒鎖住的滑鼠和觸控板 ----

    fun isMouse(event: MotionEvent): Boolean =
        event.isFromSource(InputDevice.SOURCE_MOUSE) && !StylusLogic.isStylus(event.getToolType(0))

    /** 移動、滾輪、按鍵：onHoverEvent 和 onGenericMotionEvent 都到這裡 */
    fun onMouseMotion(event: MotionEvent): Boolean {
        val action = event.actionMasked
        // App 自己的按鈕不收這兩種，Android 就往下傳到這裡；那不是在點電腦、捲電腦
        if ((action == MotionEvent.ACTION_BUTTON_PRESS || action == MotionEvent.ACTION_BUTTON_RELEASE) &&
            buttons.isElsewhere(event.actionButton)
        ) return true
        if (action == MotionEvent.ACTION_SCROLL && view.isOverControl(event.x, event.y)) return true
        MouseMath.absoluteMotion(
            action,
            point = { view.pointAt(event.x, event.y) },
            scroll = { scroll(event) },
            buttons = { updateButtons(event) },
            mouseUsed = { listener?.onMouseUsed() },
            leave = { view.leaveAbsoluteMouse() }
        )
        return true
    }

    /** 按著滑鼠鍵拖曳，或觸控板的假手指（沒有按任何鍵） */
    fun onMouseTouch(event: MotionEvent): Boolean {
        val action = event.actionMasked
        buttons.onTouch(action)
        if (action == MotionEvent.ACTION_DOWN && event.buttonState == 0 && !buttons.anyHeld) {
            // 接下來的移動是捲動，不是拖曳
            MouseMath.touchpadDown(
                view.followsMouse,
                point = { view.pointAt(event.x, event.y) },
                start = { touchpad.down(event.x, event.y) }
            )
            return true
        }
        if (touchpad.isActive) {
            onTouchpadGesture(event)
            return true
        }
        if (action == MotionEvent.ACTION_MOVE) {
            for (h in 0 until event.historySize) view.pointAt(event.getHistoricalX(h), event.getHistoricalY(h))
        }
        view.pointAt(event.x, event.y)
        if (action == MotionEvent.ACTION_CANCEL) sendButtons(buttons.releaseAll(), event) else updateButtons(event)
        listener?.onMouseUsed()
        return true
    }

    private fun onTouchpadGesture(event: MotionEvent) {
        fun span(): Float =
            if (event.pointerCount < 2) 0f
            else TouchpadGestures.span(event.getX(0), event.getY(0), event.getX(1), event.getY(1))
        when (event.actionMasked) {
            MotionEvent.ACTION_POINTER_DOWN -> perform(touchpad.fingersChanged(event.x, event.y, span()))
            MotionEvent.ACTION_POINTER_UP -> perform(touchpad.fingersChanged(event.x, event.y, 0f))
            MotionEvent.ACTION_MOVE -> perform(touchpad.move(event.x, event.y, span()))
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> perform(touchpad.end())
        }
    }

    private fun perform(actions: List<TouchpadGestures.Action>) {
        for (action in actions) when (action) {
            is TouchpadGestures.Action.Scroll -> {
                view.sendKeys(keyboard.syncModifiers(lastMeta))
                view.wheel(action.dx, action.dy)
            }
            is TouchpadGestures.Action.Magnify -> when {
                // 按著 Ctrl 或 ⌘ 捏合給主機的程式縮放，平常是放大看本機的畫面
                keyboard.mask and (NativeBridge.MOD_CTRL or NativeBridge.MOD_META) != 0 ->
                    view.magnifyHost(action.phase, action.amount)
                action.phase == NativeBridge.MAGNIFY_CHANGE -> view.zoomAtCursor(1f + action.amount)
                action.phase == NativeBridge.MAGNIFY_END -> view.endZoom()
            }
        }
    }

    private var lastMeta = 0

    private fun scroll(event: MotionEvent) {
        lastMeta = event.metaState
        view.sendKeys(keyboard.syncModifiers(event.metaState))
        val dx = MouseMath.wheelDx(event.getAxisValue(MotionEvent.AXIS_HSCROLL))
        val dy = MouseMath.wheelDy(event.getAxisValue(MotionEvent.AXIS_VSCROLL))
        if (dx != 0f || dy != 0f) view.wheel(dx, dy)
        if (!buttons.anyHeld) view.sendKeys(keyboard.mouseDone())
    }

    private fun updateButtons(event: MotionEvent) {
        lastMeta = event.metaState
        val others = MotionEvent.BUTTON_SECONDARY or MotionEvent.BUTTON_BACK or MotionEvent.BUTTON_FORWARD
        if (event.buttonState and others != 0) lastOtherButtonMs = event.eventTime
        sendButtons(buttons.update(event.buttonState), event)
    }

    private fun sendButtons(changes: List<MouseButtons.Change>, event: MotionEvent) {
        if (changes.isEmpty()) return
        view.takeFocus()
        if (changes.any { it.down }) view.sendKeys(keyboard.syncModifiers(event.metaState))
        for (change in changes) {
            if (change.button != NativeBridge.BUTTON_LEFT) lastOtherButtonMs = event.eventTime
            view.mouseButton(change.button, change.down)
        }
        if (!buttons.anyHeld) view.sendKeys(keyboard.mouseDone())
    }

    // ---- 鎖住滑鼠 ----

    fun setLock(on: Boolean) {
        wantsLock = on
        if (on) requestLock() else view.releasePointerCapture()
    }

    private fun requestLock() {
        view.requestFocus()
        // Android 17 起可以讓系統認觸控板的手勢，報得跟滑鼠一樣；更早的只給手指的位置，自己認
        val relative = runCatching {
            view.javaClass.getMethod("requestPointerCapture", Int::class.javaPrimitiveType)
                .invoke(view, POINTER_CAPTURE_MODE_RELATIVE)
        }.isSuccess
        if (!relative) view.requestPointerCapture()
    }

    fun onLockChanged(locked: Boolean) {
        sendAllUp()
        view.forgetPadFingers()
        padButton = -1
        listener?.onMouseLockChanged(locked)
    }

    fun onLockedPointer(event: MotionEvent): Boolean {
        if (!view.acceptsInput) return false
        if (event.isFromSource(InputDevice.SOURCE_TOUCHPAD)) {
            onLockedTouchpad(event)
            return true
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_MOVE, MotionEvent.ACTION_HOVER_MOVE -> {
                var dx = event.x
                var dy = event.y
                for (h in 0 until event.historySize) {
                    dx += event.getHistoricalX(h)
                    dy += event.getHistoricalY(h)
                }
                if (dx != 0f || dy != 0f) view.nudge(dx, dy)
            }
            MotionEvent.ACTION_SCROLL -> scroll(event)
        }
        updateButtons(event)
        return true
    }

    /** 手指在觸控板上走一毫米，畫面上走 [PAD_MM_TO_SCREEN_MM] 毫米，再交給跟觸控一樣的手勢 */
    private fun onLockedTouchpad(event: MotionEvent) {
        val range = event.device?.getMotionRange(MotionEvent.AXIS_X, InputDevice.SOURCE_TOUCHPAD)
        val perMm = range?.resolution?.takeIf { it > 0f }
        val pxPerMm = view.resources.displayMetrics.xdpi / 25.4f * PAD_MM_TO_SCREEN_MM
        // 沒有報解析度的觸控板當成 100 毫米寬
        val scale = if (perMm != null) pxPerMm / perMm else pxPerMm * 100f / (range?.range?.takeIf { it > 0f } ?: 1000f)

        val pressed = event.buttonState != 0
        if (pressed && padButton < 0) {
            padButton = when (event.pointerCount) {
                1 -> if (event.buttonState and MotionEvent.BUTTON_SECONDARY != 0) NativeBridge.BUTTON_RIGHT else NativeBridge.BUTTON_LEFT
                2 -> NativeBridge.BUTTON_RIGHT
                else -> NativeBridge.BUTTON_MIDDLE
            }
            view.forgetPadFingers()
            padX = event.x
            padY = event.y
            view.sendKeys(keyboard.syncModifiers(event.metaState))
            view.mouseButton(padButton, true)
            return
        }
        if (padButton >= 0) {
            // 按著拖：第一指的移動就是游標的移動
            if (event.actionMasked == MotionEvent.ACTION_MOVE) view.nudge((event.x - padX) * scale, (event.y - padY) * scale)
            padX = event.x
            padY = event.y
            if (!pressed) {
                view.mouseButton(padButton, false)
                padButton = -1
                view.sendKeys(keyboard.mouseDone())
            }
            return
        }
        val scaled = MotionEvent.obtain(event)
        scaled.transform(Matrix().apply { setScale(scale, scale) })
        view.padFingers(scaled)
        scaled.recycle()
    }

    // ---- 放開 ----

    private fun sendAllUp() {
        for (change in buttons.releaseAll()) view.mouseButton(change.button, change.down)
        if (padButton >= 0) view.mouseButton(padButton, false)
        padButton = -1
        perform(touchpad.end())
        view.sendKeys(keyboard.releaseAll())
    }

    /** 失去焦點、退到背景、換工作階段：按著的全部放開 */
    fun releaseAll() {
        sendAllUp()
        swallowedKey = 0
        composing = null
    }

    fun onWindowFocus(focused: Boolean) {
        if (!focused) {
            releaseAll()
        } else if (wantsLock && !view.hasPointerCapture()) {
            requestLock()
        }
    }

    /** 鍵盤或滑鼠拔掉了 */
    fun onDeviceRemoved(deviceId: Int) {
        view.sendKeys(keyboard.releaseDevice(deviceId))
        for (change in buttons.releaseAll()) view.mouseButton(change.button, change.down)
    }

    // ---- 輸入法 ----

    /** 實體鍵盤的字先經過這支裝置的輸入法（中文、日文），組好才送。關掉時每個鍵直接送給主機 */
    var usesInputMethod = false
        set(value) {
            if (field == value) return
            field = value
            composing = null
            view.sendKeys(keyboard.releaseAll())
            inputMethod()?.restartInput(view)
        }

    private val escape = SwallowedEscape()

    /** 還沒組好的字 */
    var composing: String? = null
        private set(value) {
            if (field == value) return
            field = value
            view.invalidate()
        }

    private fun inputMethod(): InputMethodManager? = view.context.getSystemService(InputMethodManager::class.java)

    fun createInputConnection(info: EditorInfo): InputConnection? {
        if (!usesInputMethod) return null
        info.inputType = EditorInfo.TYPE_CLASS_TEXT or EditorInfo.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        info.imeOptions = EditorInfo.IME_FLAG_NO_FULLSCREEN or EditorInfo.IME_FLAG_NO_EXTRACT_UI or
            EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING or EditorInfo.IME_ACTION_NONE
        return RemoteConnection()
    }

    /** 沒有自己的文字內容：組好的字直接送走，刪字變成按鍵 */
    private inner class RemoteConnection : BaseInputConnection(view, false) {
        override fun commitText(text: CharSequence, newCursorPosition: Int): Boolean {
            composing = null
            val value = text.toString()
            if (value == "\n") tap("Enter") else view.sendText(value)
            listener?.onKeySent()
            return true
        }

        override fun setComposingText(text: CharSequence, newCursorPosition: Int): Boolean {
            composing = text.toString().takeIf { it.isNotEmpty() }
            return true
        }

        override fun finishComposingText(): Boolean {
            composing?.let { view.sendText(it) }
            composing = null
            return true
        }

        override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
            repeat(beforeLength.coerceIn(0, MAX_DELETE)) { tap("Backspace") }
            repeat(afterLength.coerceIn(0, MAX_DELETE)) { tap("Delete") }
            return true
        }

        override fun performEditorAction(actionCode: Int): Boolean {
            tap("Enter")
            return true
        }

        /** 候選字視窗貼著遠端的游標，不要停在螢幕角落 */
        override fun requestCursorUpdates(cursorUpdateMode: Int): Boolean {
            val matrix = Matrix()
            val at = IntArray(2)
            view.getLocationOnScreen(at)
            matrix.setTranslate(at[0].toFloat(), at[1].toFloat())
            val x = view.cursorViewX
            val y = view.cursorViewY
            inputMethod()?.updateCursorAnchorInfo(
                view,
                CursorAnchorInfo.Builder()
                    .setMatrix(matrix)
                    .setInsertionMarkerLocation(x, y, y + CARET_PX, y + CARET_PX, CursorAnchorInfo.FLAG_HAS_VISIBLE_REGION)
                    .build()
            )
            return true
        }
    }

    private fun tap(code: String) = view.sendKeys(
        listOf(HardwareKeyboard.Op.Key(code, down = true), HardwareKeyboard.Op.Key(code, down = false))
    )

    private companion object {
        /** View.POINTER_CAPTURE_MODE_RELATIVE（API 37；compileSdk 還沒到） */
        const val POINTER_CAPTURE_MODE_RELATIVE = 2
        const val OTHER_BUTTON_MS = 700L
        const val PAD_MM_TO_SCREEN_MM = 1.6f
        const val MAX_DELETE = 64
        const val CARET_PX = 48f
    }
}
