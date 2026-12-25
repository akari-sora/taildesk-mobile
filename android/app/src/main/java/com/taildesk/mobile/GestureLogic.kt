package com.taildesk.mobile

import kotlin.math.hypot

/**
 * 觸控手勢的狀態機：收到什麼觸控事件，接下來要做哪些事。
 *
 * 和 [SessionLogic] 一樣不碰 View、不碰原生函式庫、沒有 `android.*` 的匯入，
 * 可以在桌面的 JVM 上用單元測試檢查（`app/src/test`）。它只用到 [NativeBridge] 裡的
 * `const`（按鈕編號），那些值在編譯時就寫進來了，執行時不會去載入原生函式庫。
 * 實際去做事的是 [RemoteSessionView]：它把 MotionEvent 換成 [Event] 丟進 [handle]，
 * 再照回傳的 [Action] 順序執行（送輸入、震動、畫回饋、套縮放）。
 *
 * 不是執行緒安全的，呼叫端要固定在主執行緒上用。
 *
 * 手勢規則：
 * - 單指移動：移游標（加速見 [GestureMath.trackpadGain]）。是不是輕點看距按下點的
 *   總位移有沒有超過 touchSlop，手指微抖不會擋住長按。
 * - 單指輕點：左鍵點一下。
 * - 單指按住 350 ms：計時到就按住左鍵（[Event.LongPressTimer]），移動就是拖曳，
 *   放開手指放開左鍵。
 * - 輕點後 300 ms 內、40dp 內再按下並移動：按住左鍵拖曳（雙擊按住拖曳）；
 *   第二下不移動就放開則是雙擊。
 * - 雙指捏合：縮放畫面；雙指同方向移動：捲動。哪個先明顯超過門檻就鎖定哪個
 *   （[GestureMath.decideTwoFingerMode]），這次觸控不再切換。捏合的吸附回 1 倍
 *   只在抬指結束捏合時做（[Action.SnapZoom]），捏合中不吸附。
 * - 雙指輕點：右鍵點一下。放大時連續兩次雙指輕點：重置縮放（第二次不送右鍵）。
 * - 三指輕點：中鍵點一下。雙指／三指輕點都要在 400 ms 內、而且每一指的位移
 *   都不超過 touchSlop，按著不放或有一指滑掉都不算。
 * - [direct]（指哪點哪）：游標直接到手指的位置，其他都一樣。輕點是到那裡點左鍵，移動是游標跟著手指，
 *   按住是從按下的位置開始拖曳，雙指、三指輕點用第一指按下的位置，捲動用雙指的中心。
 *   雙擊的第二下不再移游標：兩下差幾個像素，主機就不當成雙擊。
 * - 三指退回雙指（或四指退回三指再退回雙指）：用剩下兩指現在的位置重設雙指的
 *   基準中心和指距，模式回到未定，捲動和縮放不會因為基準點過期而跳一截。
 *
 * 世代（generation）：[invalidateGesture] 讓世代加一並清掉所有手勢狀態。
 * 換工作階段、退到背景、重連時呼叫；如果當時手指還按著，之後同一串觸控的事件
 * 一律略過，直到全部抬起（Up／Cancel）或新的 Down 為止——舊連線的手勢不會在
 * 新連線上繼續送輸入，也不會把拖曳狀態帶過去。
 */
class GestureLogic(
    private val touchSlopPx: Float,
    private val doubleTapSlopPx: Float
) {
    /** 一根手指現在的位置。id 是 MotionEvent 的 pointerId，同一串觸控裡不變 */
    data class Pointer(val id: Int, val x: Float, val y: Float)

    sealed class Event {
        /** 第一指按下 */
        data class Down(val x: Float, val y: Float, val timeMs: Long, val pointerId: Int = 0) : Event()

        /** 第二指以上按下；[pointers] 是按下之後全部的手指 */
        data class PointerDown(val pointers: List<Pointer>, val timeMs: Long) : Event()

        /**
         * 單指移動。[samples] 是這一批的歷史取樣點加現在的位置（照時間順序），
         * 狀態機逐點算加速、合併成一兩個 [Action.MoveCursor]，呼叫端只送一次位置、
         * 只重畫一次。快速滑動時游標不會走折線，輸入也不會一幀送好幾次。
         * [pictureWidthPx]、[pictureHeightPx] 是當下畫面矩形的大小（已含縮放），
         * 手指距離除以它換成游標的 0 到 1 比例；放大時同樣的手指距離游標走得更細。
         * [cursorX]、[cursorY] 是移動前游標的比例位置：逐點套用 0 到 1 的夾取再合併，
         * 一批取樣點裡先撞到邊緣再反向時，結果和逐點送出一致，不會因為合併而卡在邊緣。
         */
        data class MoveSingle(
            val samples: List<Pointer>,
            val pictureWidthPx: Float,
            val pictureHeightPx: Float,
            val cursorX: Float,
            val cursorY: Float
        ) : Event()

        /** 雙指以上移動；[pointers] 是全部的手指 */
        data class MoveMulti(val pointers: List<Pointer>) : Event()

        /**
         * 一指抬起（還有其他指按著）。[pointers] 是抬起之前全部的手指，
         * [actionIndex] 是抬起的那一指在清單裡的位置。
         * [zoomScale] 是當下的縮放倍率，判雙指雙擊重置用。
         */
        data class PointerUp(
            val pointers: List<Pointer>,
            val actionIndex: Int,
            val timeMs: Long,
            val zoomScale: Float
        ) : Event()

        /** 最後一指抬起 */
        data class Up(val x: Float, val y: Float, val timeMs: Long) : Event()

        /** 系統取消這串觸控 */
        data class Cancel(val timeMs: Long) : Event()

        /** 長按計時器到。呼叫端照 [Action.ScheduleLongPress] 排，時間到了丟這個進來 */
        data class LongPressTimer(val timeMs: Long) : Event()
    }

    sealed class Action {
        /** 游標移動多少（畫面比例，0 到 1 的座標系）。一批取樣點合併成一兩個 */
        data class MoveCursor(val dxFraction: Float, val dyFraction: Float) : Action()

        /** 游標直接到這裡（View 座標），只有 [GestureLogic.direct] 會送 */
        data class PointAt(val x: Float, val y: Float) : Action()

        /** 點一下某個按鈕（[NativeBridge.BUTTON_LEFT] 等） */
        data class Click(val button: Int) : Action()

        /** 按住左鍵開始拖曳 */
        data object StartDrag : Action()

        /** 放開拖曳中的左鍵 */
        data object ReleaseDrag : Action()

        /** 捲動多少像素（已套捲動方向設定，內容跟著手指走） */
        data class Scroll(val dxPx: Float, val dyPx: Float) : Action()

        /**
         * 捏合一步：雙指中心從 ([lastCenterX], [lastCenterY]) 移到 ([centerX], [centerY])，
         * 指距從 [lastSpan] 變成 [span]。呼叫端用 [ZoomMath] 算新的倍率和平移。
         * 模式剛鎖定成捏合的那一步，last 是雙指開始時的中心和指距，
         * 未定期間累積的指距變化一次補回來，縮放不會少一截。
         */
        data class Pinch(
            val lastCenterX: Float,
            val lastCenterY: Float,
            val centerX: Float,
            val centerY: Float,
            val span: Float,
            val lastSpan: Float
        ) : Action()

        /** 重置縮放回 1 倍（放大時雙指雙擊） */
        data object ResetZoom : Action()

        /** 捏合結束了：倍率接近 1 就吸附歸位（呼叫端判，見 [ZoomMath.snapZoom]） */
        data object SnapZoom : Action()

        /** 排長按計時器 */
        data class ScheduleLongPress(val delayMs: Long) : Action()

        /** 取消還沒到的長按計時器 */
        data object CancelLongPress : Action()

        /** 捲動結束，捲動指示可以開始淡掉 */
        data object EndScrollIndicator : Action()
    }

    /** 指標速度：乘在觸控板加速上（慢 0.7、標準 1.0、快 1.4）。呼叫端從設定套進來 */
    var pointerGainMultiplier = 1.0f

    /** 捲動方向反過來 */
    var reverseScroll = false

    /** 指哪點哪：手指在哪裡，游標就到哪裡。關著是觸控板。手指按著的時候不要改（先 [invalidateGesture]） */
    var direct = false

    /** 現在是不是按住左鍵拖曳中。呼叫端畫拖曳圓環用 */
    var isDraggingLeft = false
        private set

    /** 手勢世代，[invalidateGesture] 每次加一。只給除錯和測試看 */
    var generation = 0
        private set

    /** 手指還按著（Down 之後、Up／Cancel 之前）。筆懸停判要不要搶游標用 */
    var isGestureActive = false
        private set
    private var gestureActive: Boolean
        get() = isGestureActive
        set(value) { isGestureActive = value }

    /** 世代被作廢時手指還按著：這串觸控剩下的事件全部略過，直到抬起或新的 Down */
    private var staleGesture = false

    private var lastTouchX = 0f
    private var lastTouchY = 0f
    private var downX = 0f
    private var downY = 0f
    private var downTimeMs = 0L

    /** 第一指按下的位置；[downX] 在多指抬起之後會換成剩下那一指的 */
    private var firstDownX = 0f
    private var firstDownY = 0f
    private var movedBeyondTap = false

    /** 上一次輕點放開的時間和位置，用來判雙擊按住拖曳。[NO_TAP_TIME] 是還沒點過 */
    private var lastTapUpTimeMs = NO_TAP_TIME
    private var lastTapX = 0f
    private var lastTapY = 0f

    /** 這一次按下是不是緊接在輕點之後（300 ms 內、位置接近），移動就進拖曳 */
    private var doubleTapDragCandidate = false

    private var twoFingerActive = false
    private var twoFingerTapPossible = false
    private var twoFingerMode = GestureMath.TwoFingerMode.UNDECIDED

    /** 雙指開始（或三指退回雙指重設）時的中心和指距，判模式用；上一個取樣的，算增量用 */
    private var twoFingerStartCenterX = 0f
    private var twoFingerStartCenterY = 0f
    private var twoFingerStartSpan = 0f
    private var twoFingerLastCenterX = 0f
    private var twoFingerLastCenterY = 0f
    private var twoFingerLastSpan = 0f

    /** 上一次雙指輕點的時間，用來判雙指雙擊重置縮放。[NO_TAP_TIME] 是還沒點過 */
    private var lastTwoFingerTapTimeMs = NO_TAP_TIME

    /** 三指輕點（中鍵）還成不成立：第三指按下時前兩指沒移動、沒進捲動或縮放才算 */
    private var threeFingerTapPossible = false

    /**
     * 捏合被第三指打斷：吸附回 1 倍不在第三指按下時做（只在抬指時做），
     * 先記著，下一次抬指（或全部抬起）時送 [Action.SnapZoom]。
     * 中間又重新鎖定捏合的話取消，吸附等那次捏合結束。
     */
    private var pinchSnapPending = false

    /** 每一指按下時的位置（pointerId 對位置），判輕點時每一指的位移都要檢查 */
    private val pointerDownPositions = HashMap<Int, Pointer>()

    fun handle(event: Event): List<Action> {
        if (staleGesture) {
            when (event) {
                // 新的一串觸控開始，舊世代到此為止
                is Event.Down -> staleGesture = false
                is Event.Up, is Event.Cancel -> {
                    staleGesture = false
                    gestureActive = false
                    return emptyList()
                }
                else -> return emptyList()
            }
        }
        return when (event) {
            is Event.Down -> onDown(event)
            is Event.PointerDown -> onPointerDown(event)
            is Event.MoveSingle -> onMoveSingle(event)
            is Event.MoveMulti -> onMoveMulti(event)
            is Event.PointerUp -> onPointerUp(event)
            is Event.Up -> onUp(event.x, event.y, event.timeMs, cancelled = false)
            is Event.Cancel -> onUp(0f, 0f, event.timeMs, cancelled = true)
            is Event.LongPressTimer -> onLongPressTimer(event.timeMs)
        }
    }

    /**
     * 作廢目前的手勢：世代加一、狀態清齊（包含輕點歷史和三指輕點旗標）。
     * 換工作階段、退到背景、重連時呼叫。拖曳中的話回傳 [Action.ReleaseDrag]，
     * 呼叫端要在換掉工作階段之前執行，左鍵的放開才送得到舊主機。
     * 手指還按著的話，這串觸控剩下的事件會被略過（見類別說明）。
     */
    fun invalidateGesture(): List<Action> {
        generation += 1
        val actions = mutableListOf<Action>()
        if (isDraggingLeft) actions += Action.ReleaseDrag
        actions += Action.CancelLongPress
        actions += Action.EndScrollIndicator
        if (gestureActive) staleGesture = true
        clearGestureState()
        lastTapUpTimeMs = NO_TAP_TIME
        lastTwoFingerTapTimeMs = NO_TAP_TIME
        return actions
    }

    /** 把這一串觸控的狀態清掉。輕點歷史不在這裡清，[invalidateGesture] 另外清 */
    private fun clearGestureState() {
        gestureActive = false
        isDraggingLeft = false
        movedBeyondTap = false
        doubleTapDragCandidate = false
        twoFingerActive = false
        twoFingerTapPossible = false
        threeFingerTapPossible = false
        pinchSnapPending = false
        twoFingerMode = GestureMath.TwoFingerMode.UNDECIDED
        pointerDownPositions.clear()
    }

    private fun onDown(event: Event.Down): List<Action> {
        val actions = mutableListOf<Action>()
        // 上一串觸控的拖曳還沒放開（不該發生，防呆）：先放開，不要把按住的左鍵帶進來
        if (isDraggingLeft) actions += Action.ReleaseDrag
        clearGestureState()
        gestureActive = true
        lastTouchX = event.x
        lastTouchY = event.y
        downX = event.x
        downY = event.y
        firstDownX = event.x
        firstDownY = event.y
        downTimeMs = event.timeMs
        pointerDownPositions[event.pointerId] = Pointer(event.pointerId, event.x, event.y)
        doubleTapDragCandidate = lastTapUpTimeMs != NO_TAP_TIME &&
            event.timeMs - lastTapUpTimeMs in 1..DOUBLE_TAP_MS &&
            hypot(event.x - lastTapX, event.y - lastTapY) <= doubleTapSlopPx
        actions += Action.ScheduleLongPress(LONG_PRESS_MS)
        return actions
    }

    private fun onPointerDown(event: Event.PointerDown): List<Action> {
        val actions = mutableListOf<Action>(Action.CancelLongPress)
        doubleTapDragCandidate = false
        if (isDraggingLeft) {
            actions += Action.ReleaseDrag
            isDraggingLeft = false
        }
        for (pointer in event.pointers) {
            if (pointer.id !in pointerDownPositions) {
                pointerDownPositions[pointer.id] = pointer
            }
        }
        if (event.pointers.size == 2) {
            twoFingerActive = true
            // 第一指已經在移游標或拖曳的話，這次雙指就不算輕點
            twoFingerTapPossible = !movedBeyondTap
            twoFingerMode = GestureMath.TwoFingerMode.UNDECIDED
            resetTwoFingerBaseline(event.pointers[0], event.pointers[1])
        } else {
            // 三指：前兩指還沒移動或進模式的話，輕點算中鍵；四指以上什麼都不算
            threeFingerTapPossible = event.pointers.size == 3 && twoFingerTapPossible &&
                twoFingerMode == GestureMath.TwoFingerMode.UNDECIDED
            twoFingerTapPossible = false
            if (twoFingerMode == GestureMath.TwoFingerMode.PINCH) pinchSnapPending = true
            if (twoFingerMode == GestureMath.TwoFingerMode.SCROLL) {
                actions += Action.EndScrollIndicator
            }
            twoFingerMode = GestureMath.TwoFingerMode.UNDECIDED
        }
        movedBeyondTap = true
        if (event.pointers.isNotEmpty()) {
            lastTouchX = event.pointers[0].x
            lastTouchY = event.pointers[0].y
        }
        return actions
    }

    /** 用兩指現在的位置重設雙指基準：開始和上一個取樣的中心、指距都設成現在的 */
    private fun resetTwoFingerBaseline(first: Pointer, second: Pointer) {
        twoFingerStartCenterX = (first.x + second.x) / 2f
        twoFingerStartCenterY = (first.y + second.y) / 2f
        twoFingerStartSpan = hypot(first.x - second.x, first.y - second.y)
        twoFingerLastCenterX = twoFingerStartCenterX
        twoFingerLastCenterY = twoFingerStartCenterY
        twoFingerLastSpan = twoFingerStartSpan
    }

    private fun onMoveSingle(event: Event.MoveSingle): List<Action> {
        if (!gestureActive || event.samples.isEmpty()) return emptyList()
        if (event.pictureWidthPx <= 0f || event.pictureHeightPx <= 0f) {
            val last = event.samples.last()
            lastTouchX = last.x
            lastTouchY = last.y
            return emptyList()
        }
        if (direct) return onMoveDirect(event.samples)
        val actions = mutableListOf<Action>()
        // 逐點夾取的邏輯游標位置；flush 送的是這一段夾取後的淨位移
        var logicalX = event.cursorX.coerceIn(0f, 1f)
        var logicalY = event.cursorY.coerceIn(0f, 1f)
        var segmentStartX = logicalX
        var segmentStartY = logicalY
        fun flush() {
            val dx = logicalX - segmentStartX
            val dy = logicalY - segmentStartY
            if (dx != 0f || dy != 0f) {
                actions += Action.MoveCursor(dx, dy)
            }
            segmentStartX = logicalX
            segmentStartY = logicalY
        }
        for (sample in event.samples) {
            val dx = sample.x - lastTouchX
            val dy = sample.y - lastTouchY
            if (!movedBeyondTap && hypot(sample.x - downX, sample.y - downY) > touchSlopPx) {
                movedBeyondTap = true
                if (doubleTapDragCandidate && !isDraggingLeft) {
                    // 雙擊第二下移動：先把之前的游標移動送完，再按住左鍵拖曳
                    flush()
                    actions += Action.StartDrag
                    isDraggingLeft = true
                    doubleTapDragCandidate = false
                } else {
                    // 已經在移動了，長按計時器不用再等
                    actions += Action.CancelLongPress
                }
            }
            val gain = GestureMath.trackpadGain(hypot(dx, dy), pointerGainMultiplier)
            logicalX = (logicalX + dx * gain / event.pictureWidthPx).coerceIn(0f, 1f)
            logicalY = (logicalY + dy * gain / event.pictureHeightPx).coerceIn(0f, 1f)
            lastTouchX = sample.x
            lastTouchY = sample.y
        }
        flush()
        return actions
    }

    /** 指哪點哪的單指移動：游標到最後一個取樣點就好，中間的不用送 */
    private fun onMoveDirect(samples: List<Pointer>): List<Action> {
        val actions = mutableListOf<Action>()
        val last = samples.last()
        lastTouchX = last.x
        lastTouchY = last.y
        if (!movedBeyondTap) {
            if (samples.none { hypot(it.x - downX, it.y - downY) > touchSlopPx }) return actions
            movedBeyondTap = true
            if (doubleTapDragCandidate) {
                actions += Action.StartDrag
                isDraggingLeft = true
                doubleTapDragCandidate = false
            } else {
                actions += Action.CancelLongPress
            }
        }
        actions += Action.PointAt(last.x, last.y)
        return actions
    }

    private fun MutableList<Action>.clickWhereItStarted(button: Int) {
        if (direct) add(Action.PointAt(firstDownX, firstDownY))
        add(Action.Click(button))
    }

    private fun onMoveMulti(event: Event.MoveMulti): List<Action> {
        if (!gestureActive || event.pointers.isEmpty()) return emptyList()
        // 每一指的位移都檢查：有一指滑超過門檻，雙指／三指輕點就不成立
        if (maxDisplacement(event.pointers) > touchSlopPx) {
            twoFingerTapPossible = false
            threeFingerTapPossible = false
        }
        movedBeyondTap = true
        if (event.pointers.size != 2 || !twoFingerActive) return emptyList()

        val first = event.pointers[0]
        val second = event.pointers[1]
        val centerX = (first.x + second.x) / 2f
        val centerY = (first.y + second.y) / 2f
        val span = hypot(first.x - second.x, first.y - second.y)
        val scrollSign = if (reverseScroll) -1f else 1f
        val actions = mutableListOf<Action>()
        var justLockedScroll = false
        var justLockedPinch = false

        if (twoFingerMode == GestureMath.TwoFingerMode.UNDECIDED) {
            val spanDelta = kotlin.math.abs(span - twoFingerStartSpan)
            val centerDelta = hypot(
                centerX - twoFingerStartCenterX,
                centerY - twoFingerStartCenterY
            )
            when (GestureMath.decideTwoFingerMode(spanDelta, centerDelta, touchSlopPx)) {
                GestureMath.TwoFingerMode.PINCH -> {
                    twoFingerMode = GestureMath.TwoFingerMode.PINCH
                    twoFingerTapPossible = false
                    pinchSnapPending = false
                    justLockedPinch = true
                }
                GestureMath.TwoFingerMode.SCROLL -> {
                    twoFingerMode = GestureMath.TwoFingerMode.SCROLL
                    twoFingerTapPossible = false
                    justLockedScroll = true
                    if (direct) actions += Action.PointAt(twoFingerStartCenterX, twoFingerStartCenterY)
                    // 門檻內累積的位移一次送出，捲動不跳一截、也不重複送最後一步
                    val sx = -(centerX - twoFingerStartCenterX) * scrollSign
                    val sy = -(centerY - twoFingerStartCenterY) * scrollSign
                    if (sx != 0f || sy != 0f) actions += Action.Scroll(sx, sy)
                }
                GestureMath.TwoFingerMode.UNDECIDED -> Unit
            }
        }

        when (twoFingerMode) {
            GestureMath.TwoFingerMode.PINCH -> {
                if (justLockedPinch) {
                    // 未定期間累積的指距變化一次補回來，錨點用雙指開始時的中心
                    if (twoFingerStartSpan > 0f && span > 0f) {
                        actions += Action.Pinch(
                            twoFingerStartCenterX, twoFingerStartCenterY,
                            centerX, centerY, span, twoFingerStartSpan
                        )
                    }
                } else if (twoFingerLastSpan > 0f && span > 0f) {
                    actions += Action.Pinch(
                        twoFingerLastCenterX, twoFingerLastCenterY,
                        centerX, centerY, span, twoFingerLastSpan
                    )
                }
            }
            GestureMath.TwoFingerMode.SCROLL -> {
                if (!justLockedScroll) {
                    // 雙指捲動：取負號，內容跟著手指走；單位是像素
                    val dx = -(centerX - twoFingerLastCenterX) * scrollSign
                    val dy = -(centerY - twoFingerLastCenterY) * scrollSign
                    if (dx != 0f || dy != 0f) actions += Action.Scroll(dx, dy)
                }
            }
            GestureMath.TwoFingerMode.UNDECIDED -> Unit
        }

        twoFingerLastCenterX = centerX
        twoFingerLastCenterY = centerY
        twoFingerLastSpan = span
        return actions
    }

    private fun onPointerUp(event: Event.PointerUp): List<Action> {
        val actions = mutableListOf<Action>()
        val pointers = event.pointers
        if (pointers.isEmpty() || event.actionIndex !in pointers.indices) return actions
        val remaining = pointers.filterIndexed { index, _ -> index != event.actionIndex }
        val durationMs = event.timeMs - downTimeMs
        // 抬指這一刻再檢查一次每一指的位移，移動事件沒送到的滑動也算
        val tapDisplacementOk = maxDisplacement(pointers) <= touchSlopPx

        if (pointers.size == 3 && threeFingerTapPossible && tapDisplacementOk &&
            GestureMath.isTap(durationMs, 0f, touchSlopPx, TAP_MAX_MS)
        ) {
            // 三指輕點 = 中鍵點一下
            actions.clickWhereItStarted(NativeBridge.BUTTON_MIDDLE)
        }
        threeFingerTapPossible = false

        if (pointers.size == 2 && twoFingerActive && twoFingerTapPossible && tapDisplacementOk &&
            GestureMath.isTap(durationMs, 0f, touchSlopPx, TAP_MAX_MS)
        ) {
            if (event.zoomScale > 1f && lastTwoFingerTapTimeMs != NO_TAP_TIME &&
                event.timeMs - lastTwoFingerTapTimeMs in 1..DOUBLE_TAP_MS
            ) {
                // 放大時雙指雙擊：重置縮放，這一下不送右鍵
                actions += Action.ResetZoom
                lastTwoFingerTapTimeMs = NO_TAP_TIME
            } else {
                // 雙指輕點 = 右鍵點一下
                actions.clickWhereItStarted(NativeBridge.BUTTON_RIGHT)
                lastTwoFingerTapTimeMs = event.timeMs
            }
        }

        if (pinchSnapPending) {
            actions += Action.SnapZoom
            pinchSnapPending = false
        }
        when {
            pointers.size == 3 && remaining.size == 2 -> {
                // 三指退回雙指：用剩下兩指現在的位置重設基準，模式回到未定，
                // 之後的捲動／捏合從現在算起，不會拿三指之前的舊基準跳一截。
                // 這次雙指不算輕點（中鍵已經送了，或三指本來就不算輕點）。
                twoFingerActive = true
                twoFingerMode = GestureMath.TwoFingerMode.UNDECIDED
                resetTwoFingerBaseline(remaining[0], remaining[1])
            }
            pointers.size > 3 -> {
                // 四指以上退回來：模式回到未定，退到雙指時會再重設基準
                twoFingerMode = GestureMath.TwoFingerMode.UNDECIDED
            }
            pointers.size == 2 -> {
                // 雙指退回單指：捏合到此結束，吸附回 1 倍只在這時做
                if (twoFingerMode == GestureMath.TwoFingerMode.PINCH) {
                    actions += Action.SnapZoom
                }
                twoFingerActive = false
                twoFingerMode = GestureMath.TwoFingerMode.UNDECIDED
            }
        }
        if (pointers.size <= 2) actions += Action.EndScrollIndicator
        twoFingerTapPossible = false
        movedBeyondTap = true
        doubleTapDragCandidate = false
        actions += Action.CancelLongPress
        pointerDownPositions.remove(pointers[event.actionIndex].id)
        if (remaining.isNotEmpty()) {
            lastTouchX = remaining[0].x
            lastTouchY = remaining[0].y
            downX = lastTouchX
            downY = lastTouchY
        }
        return actions
    }

    private fun onUp(x: Float, y: Float, timeMs: Long, cancelled: Boolean): List<Action> {
        val actions = mutableListOf<Action>(Action.CancelLongPress)
        if (twoFingerMode == GestureMath.TwoFingerMode.PINCH || pinchSnapPending) {
            actions += Action.SnapZoom
        }
        if (isDraggingLeft) {
            actions += Action.ReleaseDrag
            lastTapUpTimeMs = NO_TAP_TIME
        } else if (!movedBeyondTap && !cancelled) {
            // 輕點，或雙擊的第二下（沒移動就放開，雙擊成立）
            if (doubleTapDragCandidate) actions += Action.Click(NativeBridge.BUTTON_LEFT)
            else actions.clickWhereItStarted(NativeBridge.BUTTON_LEFT)
            if (doubleTapDragCandidate) {
                lastTapUpTimeMs = NO_TAP_TIME
            } else {
                lastTapUpTimeMs = timeMs
                lastTapX = x
                lastTapY = y
            }
        } else {
            lastTapUpTimeMs = NO_TAP_TIME
        }
        actions += Action.EndScrollIndicator
        clearGestureState()
        return actions
    }

    private fun onLongPressTimer(timeMs: Long): List<Action> {
        if (!gestureActive || movedBeyondTap || isDraggingLeft || twoFingerActive) {
            return emptyList()
        }
        if (timeMs - downTimeMs < LONG_PRESS_MS) return emptyList()
        isDraggingLeft = true
        movedBeyondTap = true
        // 雙擊的第二下按住不動：游標已經在第一下的位置
        if (direct && !doubleTapDragCandidate) return listOf(Action.PointAt(firstDownX, firstDownY), Action.StartDrag)
        return listOf(Action.StartDrag)
    }

    /** 這幾指距各自按下位置的最大位移。查不到按下位置的指不算 */
    private fun maxDisplacement(pointers: List<Pointer>): Float {
        var max = 0f
        for (pointer in pointers) {
            val down = pointerDownPositions[pointer.id] ?: continue
            val displacement = hypot(pointer.x - down.x, pointer.y - down.y)
            if (displacement > max) max = displacement
        }
        return max
    }

    companion object {
        const val LONG_PRESS_MS = 350L
        const val DOUBLE_TAP_MS = 300L

        /** 雙指／三指輕點的時間上限：從第一指按下算起 */
        const val TAP_MAX_MS = 400L

        /** 雙擊第二下位置門檻（dp），呼叫端乘上螢幕密度傳進建構子 */
        const val DOUBLE_TAP_SLOP_DP = 40f

        /**
         * 「還沒點過」的時間哨兵。不能用 0：開機後 300 ms 內、或作廢清掉歷史後
         * 300 ms 內的第一次輕點會被誤判成雙擊的第二下。
         */
        const val NO_TAP_TIME = Long.MIN_VALUE / 4
    }
}
