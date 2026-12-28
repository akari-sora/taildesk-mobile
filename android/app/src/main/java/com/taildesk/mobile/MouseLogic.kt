package com.taildesk.mobile

import android.view.MotionEvent
import kotlin.math.abs
import kotlin.math.hypot

/**
 * 滑鼠鍵的狀態。Android 的按下和放開可能從三種事件來（觸控、一般動作、鎖住的滑鼠），
 * 同一次按下還會報兩次；只看 buttonState 前後的差別就不會重複、也不會漏。純 Kotlin。
 */
class MouseButtons {
    data class Change(val button: Int, val down: Boolean)

    private var state = 0

    /** 遠端畫面收到了這一次按下的 ACTION_DOWN，還沒放開 */
    private var touching = false

    val anyHeld: Boolean get() = state != 0

    /** [now] 是 MotionEvent.getButtonState。先放開、後按下 */
    fun update(now: Int): List<Change> {
        val wanted = now and KNOWN
        val changed = wanted xor state
        if (changed == 0) return emptyList()
        val before = state
        state = wanted
        val changes = ArrayList<Change>(2)
        for ((bit, button) in BUTTONS) {
            if (changed and bit != 0 && before and bit != 0) changes.add(Change(button, down = false))
        }
        for ((bit, button) in BUTTONS) {
            if (changed and bit != 0 && wanted and bit != 0) changes.add(Change(button, down = true))
        }
        return changes
    }

    fun releaseAll(): List<Change> = update(0)

    /** 遠端畫面收到滑鼠的觸控事件（getActionMasked） */
    fun onTouch(action: Int) {
        when (action) {
            MotionEvent.ACTION_DOWN -> touching = true
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> touching = false
        }
    }

    /**
     * ACTION_BUTTON_PRESS 是不是點在蓋在畫面上的東西（黑邊上的按鈕、控制列、鍵盤面板）。
     * 那些東西收走了 ACTION_DOWN，Android 卻還是把 BUTTON_PRESS 傳給底下的遠端畫面，照做就會連電腦也點一下。
     * 左、右、中鍵按下一定先有 ACTION_DOWN，沒收到就不是點這裡；側鍵沒有 ACTION_DOWN，照樣送。
     */
    fun isPressElsewhere(button: Int): Boolean = !touching && button and WITH_TOUCH != 0

    fun forget() {
        state = 0
    }

    private companion object {
        val BUTTONS = listOf(
            MotionEvent.BUTTON_PRIMARY to NativeBridge.BUTTON_LEFT,
            MotionEvent.BUTTON_SECONDARY to NativeBridge.BUTTON_RIGHT,
            MotionEvent.BUTTON_TERTIARY to NativeBridge.BUTTON_MIDDLE,
            MotionEvent.BUTTON_BACK to NativeBridge.BUTTON_BACK,
            MotionEvent.BUTTON_FORWARD to NativeBridge.BUTTON_FORWARD
        )
        const val WITH_TOUCH = MotionEvent.BUTTON_PRIMARY or MotionEvent.BUTTON_SECONDARY or MotionEvent.BUTTON_TERTIARY
        val KNOWN = BUTTONS.fold(0) { bits, (bit, _) -> bits or bit }
    }
}

object MouseMath {
    /** 一格滾輪是幾個像素。Windows 主機把這個值直接當成 WHEEL_DELTA，一格就是 120 */
    const val PIXELS_PER_NOTCH = 120f

    /** Android 的 VSCROLL 往上推是正的，主機的 dy 往下捲是正的。高解析滾輪給的是小數，照比例送 */
    fun wheelDy(verticalScroll: Float): Float = -verticalScroll * PIXELS_PER_NOTCH

    /** HSCROLL 往右是正的，主機也是 */
    fun wheelDx(horizontalScroll: Float): Float = horizontalScroll * PIXELS_PER_NOTCH

    /**
     * 滑鼠在 View 的這個位置，指的是遠端畫面的哪裡（0 到 1，一個軸）。
     * 畫面比 View 小（有黑邊）時照實際位置，黑邊上夾到邊緣；放大到比 View 大時，
     * 滑鼠從 View 的一邊移到另一邊就走完整個遠端畫面，畫面跟著平移（[panForPointer]），不必先拖。
     */
    fun hostFraction(viewPx: Float, viewSizePx: Float, pictureStartPx: Float, pictureSizePx: Float): Float {
        if (viewSizePx <= 0f || pictureSizePx <= 0f) return 0.5f
        val fraction = if (pictureSizePx > viewSizePx) viewPx / viewSizePx else (viewPx - pictureStartPx) / pictureSizePx
        return fraction.coerceIn(0f, 1f)
    }

    /**
     * 讓遠端畫面的 [fraction] 剛好在滑鼠底下的平移，是相對沒有縮放的畫面長度的比例（見 [ZoomMath]）。
     * [room] 是 View 是畫面的幾倍（[ZoomMath.room]）。
     */
    fun panForPointer(fraction: Float, zoom: Float, room: Float = 1f): Float =
        ZoomMath.clampPanFraction((0.5f - fraction.coerceIn(0f, 1f)) * (zoom - room), zoom, room)
}

/**
 * 沒有鎖住滑鼠時，筆電觸控板的雙指手勢。Android 不直接說「捲動」，而是假裝有手指在指標的位置
 * 按下、拖動、放開（來源是滑鼠、沒有按任何滑鼠鍵）：一指是雙指滑動，兩指是捏合。純 Kotlin。
 */
class TouchpadGestures {
    sealed class Action {
        /** 主機的方向：dy 正值往下捲 */
        data class Scroll(val dx: Float, val dy: Float) : Action()

        /** phase 是 NativeBridge.MAGNIFY_* */
        data class Magnify(val phase: Int, val amount: Float) : Action()
    }

    private var active = false
    private var pinching = false
    private var lastX = 0f
    private var lastY = 0f
    private var lastSpan = 0f

    val isActive: Boolean get() = active

    fun down(x: Float, y: Float) {
        active = true
        pinching = false
        lastX = x
        lastY = y
        lastSpan = 0f
    }

    /** 假手指從一個變兩個，或從兩個變一個。[span] 是兩指的距離，一指時是 0 */
    fun fingersChanged(x: Float, y: Float, span: Float): List<Action> {
        if (!active) return emptyList()
        lastX = x
        lastY = y
        lastSpan = span
        if (span > 0f && !pinching) {
            pinching = true
            return listOf(Action.Magnify(NativeBridge.MAGNIFY_BEGIN, 0f))
        }
        if (span == 0f && pinching) {
            pinching = false
            return listOf(Action.Magnify(NativeBridge.MAGNIFY_END, 0f))
        }
        return emptyList()
    }

    fun move(x: Float, y: Float, span: Float): List<Action> {
        if (!active) return emptyList()
        if (pinching) {
            if (span <= 0f || lastSpan <= 0f) return emptyList()
            val amount = span / lastSpan - 1f
            if (abs(amount) < MIN_MAGNIFY) return emptyList()
            lastSpan = span
            return listOf(Action.Magnify(NativeBridge.MAGNIFY_CHANGE, amount))
        }
        // 內容跟著假手指走：假手指往下，內容往下，主機要往上捲
        val dx = lastX - x
        val dy = lastY - y
        lastX = x
        lastY = y
        if (dx == 0f && dy == 0f) return emptyList()
        return listOf(Action.Scroll(dx, dy))
    }

    fun end(): List<Action> {
        val wasPinching = active && pinching
        active = false
        pinching = false
        return if (wasPinching) listOf(Action.Magnify(NativeBridge.MAGNIFY_END, 0f)) else emptyList()
    }

    companion object {
        private const val MIN_MAGNIFY = 0.001f

        fun span(x0: Float, y0: Float, x1: Float, y1: Float): Float = hypot(x1 - x0, y1 - y0)
    }
}

/** 主機的游標形狀（CSS 名稱）換成系統指標的形狀（android.view.PointerIcon.TYPE_*） */
object CursorShapes {
    const val TYPE_NULL = 0
    const val TYPE_ARROW = 1000

    fun iconType(css: String): Int = when (css) {
        "none" -> TYPE_NULL
        "context-menu" -> 1001
        "pointer" -> 1002
        "help" -> 1003
        "wait", "progress" -> 1004
        "cell" -> 1006
        "crosshair" -> 1007
        "text" -> 1008
        "vertical-text" -> 1009
        "alias" -> 1010
        "copy" -> 1011
        "no-drop", "not-allowed" -> 1012
        "move", "all-scroll" -> 1013
        "ew-resize", "e-resize", "w-resize", "col-resize" -> 1014
        "ns-resize", "n-resize", "s-resize", "row-resize" -> 1015
        "nesw-resize", "ne-resize", "sw-resize" -> 1016
        "nwse-resize", "nw-resize", "se-resize" -> 1017
        "zoom-in" -> 1018
        "zoom-out" -> 1019
        "grab" -> 1020
        "grabbing" -> 1021
        else -> TYPE_ARROW
    }
}
