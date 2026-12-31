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
     * ACTION_BUTTON_PRESS 或 RELEASE 是不是點在蓋在畫面上的東西（黑邊上的按鈕、控制列、鍵盤面板）。
     * 那些東西收走了 ACTION_DOWN，Android 卻還是把這兩個傳給底下的遠端畫面，照做就會連電腦也點一下，
     * 或把電腦的游標拉過去。左、右、中鍵按下一定先有 ACTION_DOWN，沒收到就不是點這裡；側鍵沒有
     * ACTION_DOWN，照樣送。已經替電腦按住的鍵一定要放得開。
     */
    fun isElsewhere(button: Int): Boolean = !touching && button and WITH_TOUCH != 0 && button and state == 0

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
     * A fitted picture can have blank margins. Absolute pointing still clamps to
     * the remote edge there; draw that actual position instead of the OS arrow
     * in the blank area. A zoomed axis uses the entire viewport.
     */
    fun isInLetterbox(viewPx: Float, viewSizePx: Float, pictureStartPx: Float, pictureSizePx: Float): Boolean =
        viewSizePx > 0f && pictureSizePx > 0f && pictureSizePx <= viewSizePx &&
            (viewPx < pictureStartPx || viewPx > pictureStartPx + pictureSizePx)

    /** A fallback scroll must target a visible blank margin, never a control-covered or outside point. */
    fun isVisibleLetterboxTarget(
        x: Float, y: Float, width: Float, height: Float, coveredBottom: Float,
        pictureLeft: Float, pictureTop: Float, pictureWidth: Float, pictureHeight: Float
    ): Boolean =
        x.isFinite() && y.isFinite() && pictureWidth > 0f && pictureHeight > 0f &&
            x >= 0f && x < width && y >= 0f && y < height - coveredBottom.coerceAtLeast(0f) &&
            (isInLetterbox(x, width, pictureLeft, pictureWidth) ||
                isInLetterbox(y, height, pictureTop, pictureHeight))

    /**
     * The first absolute event after capture is not necessarily a hover.
     * Move (and switch the cursor presentation) before the action so a stationary
     * click or wheel targets the restored OS pointer, not the old locked position.
     * Captured/relative events never use this path.
     */
    inline fun absoluteMotion(
        action: Int,
        point: () -> Unit,
        scroll: () -> Unit,
        buttons: () -> Unit,
        mouseUsed: () -> Unit,
        leave: () -> Unit
    ) {
        when (action) {
            MotionEvent.ACTION_HOVER_EXIT -> {
                leave()
                return
            }
            MotionEvent.ACTION_HOVER_ENTER, MotionEvent.ACTION_HOVER_MOVE,
            MotionEvent.ACTION_BUTTON_PRESS, MotionEvent.ACTION_BUTTON_RELEASE -> point()
            MotionEvent.ACTION_SCROLL -> {
                point()
                scroll()
            }
        }
        buttons()
        mouseUsed()
    }

    /**
     * 觸控板的假手指碰下來（捲動、捏合）。平常指標已經在這裡（[follows]），不用移動；剛解鎖或剛用過手指時，
     * 電腦的游標還在別處，先移過來，不然會捲到別的地方。只用這第一點，之後的座標是手勢，不是指標。
     */
    inline fun touchpadDown(follows: Boolean, point: () -> Unit, start: () -> Unit) {
        if (!follows) point()
        start()
    }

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

/**
 * Cursor drawing is independent of the input mapping. A fitted black margin
 * shows the edge position locally, while in the picture the OS pointer is the
 * only local arrow. During capture (and the restoration gap) keep the local arrow.
 */
enum class CursorPresentation {
    FINGER, MOUSE, MOUSE_EDGE, LOCKED_MOUSE;

    fun systemIcon(hostIcon: Int, embedded: Boolean): Int =
        if (embedded || this == MOUSE_EDGE) CursorShapes.TYPE_NULL else hostIcon

    fun drawsLocal(hostIcon: Int, embedded: Boolean): Boolean =
        !embedded && this != MOUSE && (this != MOUSE_EDGE || hostIcon != CursorShapes.TYPE_NULL)

    fun mouseExit(): CursorPresentation = if (this == MOUSE_EDGE) MOUSE else this

    /** 電腦的游標就在沒鎖住的滑鼠指的地方 */
    val followsMouse: Boolean get() = this == MOUSE || this == MOUSE_EDGE

    companion object {
        fun absolute(inLetterbox: Boolean): CursorPresentation = if (inLetterbox) MOUSE_EDGE else MOUSE
    }
}

/**
 * 滑鼠底下最上面、收點擊的東西是 App 自己的，還是遠端畫面。整棵樹找一遍，不列名單，之後加的按鈕才不會漏掉。
 * [V] 在測試裡是假的。
 */
class OnTop<V>(private val views: Views<V>) {
    interface Views<V> {
        /** 由下到上 */
        fun children(of: V): List<V>
        fun isShown(view: V): Boolean
        fun isRemotePicture(view: V): Boolean
        fun takesClicks(view: V): Boolean

        /** 在上一層裡的位置，含平移 */
        fun x(view: V): Float
        fun y(view: V): Float
        fun width(view: V): Int
        fun height(view: V): Int
    }

    enum class Found { NOTHING, CONTROL, REMOTE_PICTURE }

    /** ([x], [y]) 是 [root] 裡的位置；[slop] 是離多近也算 */
    fun find(root: V, x: Float, y: Float, slop: Float = 0f): Found {
        for (child in views.children(root).asReversed()) {
            if (!views.isShown(child)) continue
            val inX = x - views.x(child)
            val inY = y - views.y(child)
            if (inX < -slop || inY < -slop || inX >= views.width(child) + slop || inY >= views.height(child) + slop) continue
            if (views.isRemotePicture(child)) return Found.REMOTE_PICTURE
            val inside = find(child, inX, inY, slop)
            if (inside != Found.NOTHING) return inside
            if (views.takesClicks(child)) return Found.CONTROL
        }
        return Found.NOTHING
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
