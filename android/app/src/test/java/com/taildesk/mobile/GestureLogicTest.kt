package com.taildesk.mobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [GestureLogic] 手勢狀態機測試：長按、雙擊拖曳、雙指／三指輕點、模式鎖定、
 * 三指退回雙指不跳、輕點逾時、世代作廢。
 *
 * touchSlop 用 10px，雙擊位置門檻用 80px（40dp 在密度 2），畫面矩形 1000x1000。
 */
class GestureLogicTest {
    private fun logic() = GestureLogic(touchSlopPx = 10f, doubleTapSlopPx = 80f)

    private fun pointer(id: Int, x: Float, y: Float) = GestureLogic.Pointer(id, x, y)

    private fun clicks(actions: List<GestureLogic.Action>): List<Int> =
        actions.filterIsInstance<GestureLogic.Action.Click>().map { it.button }

    private fun down(logic: GestureLogic, x: Float = 100f, y: Float = 100f, timeMs: Long = 0L) =
        logic.handle(GestureLogic.Event.Down(x, y, timeMs, pointerId = 0))

    private fun moveSingle(
        logic: GestureLogic,
        x: Float,
        y: Float
    ) = logic.handle(
        GestureLogic.Event.MoveSingle(listOf(pointer(0, x, y)), 1000f, 1000f, 0.5f, 0.5f)
    )

    /** 雙指按下（第一指已在 100,100）：第二指落在 200,100 */
    private fun twoFingersDown(logic: GestureLogic, timeMs: Long = 50L) =
        logic.handle(
            GestureLogic.Event.PointerDown(
                listOf(pointer(0, 100f, 100f), pointer(1, 200f, 100f)),
                timeMs
            )
        )

    /** 雙指抬起一指（抬第二指） */
    private fun twoFingersUp(
        logic: GestureLogic,
        timeMs: Long,
        zoomScale: Float = 1f,
        first: GestureLogic.Pointer = pointer(0, 100f, 100f),
        second: GestureLogic.Pointer = pointer(1, 200f, 100f)
    ) = logic.handle(
        GestureLogic.Event.PointerUp(listOf(first, second), 1, timeMs, zoomScale)
    )

    // ---- 長按 ----

    @Test
    fun longPressFiresAt350msNotBefore() {
        val logic = logic()
        val downActions = down(logic, timeMs = 1000L)
        assertTrue(
            downActions.contains(
                GestureLogic.Action.ScheduleLongPress(GestureLogic.LONG_PRESS_MS)
            )
        )
        assertTrue(logic.handle(GestureLogic.Event.LongPressTimer(1349L)).isEmpty())
        assertFalse(logic.isDraggingLeft)
        val actions = logic.handle(GestureLogic.Event.LongPressTimer(1350L))
        assertEquals(listOf(GestureLogic.Action.StartDrag), actions)
        assertTrue(logic.isDraggingLeft)
        // 放開手指放開左鍵，不送輕點
        val upActions = logic.handle(GestureLogic.Event.Up(100f, 100f, 1400L))
        assertTrue(upActions.contains(GestureLogic.Action.ReleaseDrag))
        assertTrue(clicks(upActions).isEmpty())
    }

    @Test
    fun microJitterDoesNotBlockLongPress() {
        val logic = logic()
        down(logic, timeMs = 0L)
        // 距按下點 5px，在 touchSlop 內
        moveSingle(logic, 103f, 104f)
        val actions = logic.handle(GestureLogic.Event.LongPressTimer(350L))
        assertEquals(listOf(GestureLogic.Action.StartDrag), actions)
    }

    @Test
    fun movingBeyondSlopCancelsLongPress() {
        val logic = logic()
        down(logic, timeMs = 0L)
        val moveActions = moveSingle(logic, 130f, 100f)
        assertTrue(moveActions.contains(GestureLogic.Action.CancelLongPress))
        assertTrue(logic.handle(GestureLogic.Event.LongPressTimer(350L)).isEmpty())
        assertFalse(logic.isDraggingLeft)
    }

    // ---- 雙擊 ----

    @Test
    fun doubleTapSecondPressAndMoveDrags() {
        val logic = logic()
        down(logic, timeMs = 0L)
        val tapActions = logic.handle(GestureLogic.Event.Up(100f, 100f, 80L))
        assertEquals(listOf(NativeBridge.BUTTON_LEFT), clicks(tapActions))
        // 300 ms 內、40dp 內再按下並移動：按住左鍵拖曳
        down(logic, x = 150f, y = 100f, timeMs = 200L)
        val moveActions = moveSingle(logic, 180f, 100f)
        assertTrue(moveActions.contains(GestureLogic.Action.StartDrag))
        assertTrue(logic.isDraggingLeft)
    }

    @Test
    fun doubleTapSecondPressWithoutMoveIsDoubleClick() {
        val logic = logic()
        down(logic, timeMs = 0L)
        logic.handle(GestureLogic.Event.Up(100f, 100f, 80L))
        down(logic, timeMs = 200L)
        val actions = logic.handle(GestureLogic.Event.Up(100f, 100f, 280L))
        assertEquals(listOf(NativeBridge.BUTTON_LEFT), clicks(actions))
        assertFalse(actions.contains(GestureLogic.Action.StartDrag))
    }

    @Test
    fun secondPressTooFarIsNotDoubleTapDrag() {
        val logic = logic()
        down(logic, timeMs = 0L)
        logic.handle(GestureLogic.Event.Up(100f, 100f, 80L))
        // 距上次輕點 200px，超過 40dp 門檻（80px）：移動只是移游標
        down(logic, x = 300f, y = 100f, timeMs = 200L)
        val moveActions = logic.handle(
            GestureLogic.Event.MoveSingle(listOf(pointer(0, 330f, 100f)), 1000f, 1000f, 0.5f, 0.5f)
        )
        assertFalse(moveActions.contains(GestureLogic.Action.StartDrag))
    }

    // ---- 雙指／三指輕點 ----

    @Test
    fun twoFingerTapIsRightClick() {
        val logic = logic()
        down(logic, timeMs = 0L)
        twoFingersDown(logic, timeMs = 50L)
        val actions = twoFingersUp(logic, timeMs = 150L)
        assertEquals(listOf(NativeBridge.BUTTON_RIGHT), clicks(actions))
    }

    @Test
    fun threeFingerTapIsMiddleClick() {
        val logic = logic()
        down(logic, timeMs = 0L)
        twoFingersDown(logic, timeMs = 50L)
        logic.handle(
            GestureLogic.Event.PointerDown(
                listOf(pointer(0, 100f, 100f), pointer(1, 200f, 100f), pointer(2, 300f, 100f)),
                100L
            )
        )
        val actions = logic.handle(
            GestureLogic.Event.PointerUp(
                listOf(pointer(0, 100f, 100f), pointer(1, 200f, 100f), pointer(2, 300f, 100f)),
                2, 200L, 1f
            )
        )
        assertEquals(listOf(NativeBridge.BUTTON_MIDDLE), clicks(actions))
        // 剩下兩指抬起不該再送右鍵
        val rest = twoFingersUp(logic, timeMs = 250L)
        assertTrue(clicks(rest).isEmpty())
    }

    @Test
    fun twoFingerDoubleTapWhileZoomedResetsAndEatsSecondRightClick() {
        val logic = logic()
        // 第一次雙指輕點（放大中）：右鍵
        down(logic, timeMs = 0L)
        twoFingersDown(logic, timeMs = 50L)
        val first = twoFingersUp(logic, timeMs = 150L, zoomScale = 2f)
        assertEquals(listOf(NativeBridge.BUTTON_RIGHT), clicks(first))
        logic.handle(GestureLogic.Event.Up(100f, 100f, 200L))
        // 300 ms 內第二次雙指輕點：重置縮放，不送右鍵
        down(logic, timeMs = 300L)
        twoFingersDown(logic, timeMs = 350L)
        val second = twoFingersUp(logic, timeMs = 400L, zoomScale = 2f)
        assertTrue(second.contains(GestureLogic.Action.ResetZoom))
        assertTrue(clicks(second).isEmpty())
    }

    @Test
    fun twoFingerTapAfterTimeoutSendsNoRightClick() {
        val logic = logic()
        down(logic, timeMs = 0L)
        twoFingersDown(logic, timeMs = 50L)
        // 按著超過 400 ms 才抬：不算輕點
        val actions = twoFingersUp(logic, timeMs = 450L)
        assertTrue(clicks(actions).isEmpty())
    }

    @Test
    fun threeFingerTapAfterTimeoutSendsNoMiddleClick() {
        val logic = logic()
        down(logic, timeMs = 0L)
        twoFingersDown(logic, timeMs = 50L)
        logic.handle(
            GestureLogic.Event.PointerDown(
                listOf(pointer(0, 100f, 100f), pointer(1, 200f, 100f), pointer(2, 300f, 100f)),
                100L
            )
        )
        val actions = logic.handle(
            GestureLogic.Event.PointerUp(
                listOf(pointer(0, 100f, 100f), pointer(1, 200f, 100f), pointer(2, 300f, 100f)),
                2, 500L, 1f
            )
        )
        assertTrue(clicks(actions).isEmpty())
    }

    @Test
    fun anyFingerSlidingCancelsThreeFingerTap() {
        val logic = logic()
        down(logic, timeMs = 0L)
        twoFingersDown(logic, timeMs = 50L)
        logic.handle(
            GestureLogic.Event.PointerDown(
                listOf(pointer(0, 100f, 100f), pointer(1, 200f, 100f), pointer(2, 300f, 100f)),
                100L
            )
        )
        // 只有第三指滑了 30px（超過 touchSlop），其他指沒動：中鍵不成立
        logic.handle(
            GestureLogic.Event.MoveMulti(
                listOf(pointer(0, 100f, 100f), pointer(1, 200f, 100f), pointer(2, 330f, 100f))
            )
        )
        val actions = logic.handle(
            GestureLogic.Event.PointerUp(
                listOf(pointer(0, 100f, 100f), pointer(1, 200f, 100f), pointer(2, 330f, 100f)),
                2, 200L, 1f
            )
        )
        assertTrue(clicks(actions).isEmpty())
    }

    // ---- 模式鎖定 ----

    @Test
    fun scrollModeStaysLockedWhenSpanLaterGrows() {
        val logic = logic()
        down(logic, timeMs = 0L)
        twoFingersDown(logic, timeMs = 50L)
        // 雙指一起往下移 40：鎖捲動
        val lockActions = logic.handle(
            GestureLogic.Event.MoveMulti(
                listOf(pointer(0, 100f, 140f), pointer(1, 200f, 140f))
            )
        )
        assertTrue(lockActions.any { it is GestureLogic.Action.Scroll })
        // 之後指距大幅拉開：還是捲動，不切換成捏合
        val later = logic.handle(
            GestureLogic.Event.MoveMulti(
                listOf(pointer(0, 50f, 150f), pointer(1, 250f, 150f))
            )
        )
        assertTrue(later.none { it is GestureLogic.Action.Pinch })
        assertTrue(later.any { it is GestureLogic.Action.Scroll })
    }

    @Test
    fun pinchModeStaysLockedWhenCenterLaterMoves() {
        val logic = logic()
        down(logic, timeMs = 0L)
        twoFingersDown(logic, timeMs = 50L)
        // 指距從 100 拉到 200：鎖捏合，累積的指距變化一次補回來
        val lockActions = logic.handle(
            GestureLogic.Event.MoveMulti(
                listOf(pointer(0, 50f, 100f), pointer(1, 250f, 100f))
            )
        )
        val pinch = lockActions.filterIsInstance<GestureLogic.Action.Pinch>().single()
        assertEquals(100f, pinch.lastSpan)
        assertEquals(200f, pinch.span)
        // 之後中心大幅移動：還是捏合（中心移動就是平移），不切換成捲動
        val later = logic.handle(
            GestureLogic.Event.MoveMulti(
                listOf(pointer(0, 50f, 200f), pointer(1, 250f, 200f))
            )
        )
        assertTrue(later.any { it is GestureLogic.Action.Pinch })
        assertTrue(later.none { it is GestureLogic.Action.Scroll })
    }

    @Test
    fun scrollAccumulationIsNotDoubleCounted() {
        val logic = logic()
        down(logic, timeMs = 0L)
        twoFingersDown(logic, timeMs = 50L)
        var totalDy = 0f
        // 中心先移 6（未定），再移 6（鎖捲動，累積 12 一次送），再移 5
        for (y in listOf(106f, 112f, 117f)) {
            val actions = logic.handle(
                GestureLogic.Event.MoveMulti(
                    listOf(pointer(0, 100f, y), pointer(1, 200f, y))
                )
            )
            totalDy += actions.filterIsInstance<GestureLogic.Action.Scroll>()
                .sumOf { it.dyPx.toDouble() }.toFloat()
        }
        // 總捲動量等於中心總位移取負號，不多不少
        assertEquals(-17f, totalDy)
    }

    @Test
    fun pinchSnapOnlyOnLift() {
        val logic = logic()
        down(logic, timeMs = 0L)
        twoFingersDown(logic, timeMs = 50L)
        val pinchActions = logic.handle(
            GestureLogic.Event.MoveMulti(
                listOf(pointer(0, 60f, 100f), pointer(1, 240f, 100f))
            )
        )
        assertFalse(pinchActions.contains(GestureLogic.Action.SnapZoom))
        // 抬起一指結束捏合：這時才吸附
        val upActions = logic.handle(
            GestureLogic.Event.PointerUp(
                listOf(pointer(0, 60f, 100f), pointer(1, 240f, 100f)),
                1, 200L, 1.03f
            )
        )
        assertTrue(upActions.contains(GestureLogic.Action.SnapZoom))
    }

    // ---- 三指退回雙指 ----

    @Test
    fun threeToTwoFingersDoesNotJump() {
        val logic = logic()
        down(logic, timeMs = 0L)
        twoFingersDown(logic, timeMs = 50L)
        logic.handle(
            GestureLogic.Event.PointerDown(
                listOf(pointer(0, 100f, 100f), pointer(1, 200f, 100f), pointer(2, 300f, 100f)),
                100L
            )
        )
        // 三指一起移到新位置（中鍵輕點已不成立）
        logic.handle(
            GestureLogic.Event.MoveMulti(
                listOf(pointer(0, 150f, 160f), pointer(1, 260f, 160f), pointer(2, 370f, 160f))
            )
        )
        // 抬起第三指，剩下兩指在 150,160 和 260,160（中心 205,160、指距 110）
        logic.handle(
            GestureLogic.Event.PointerUp(
                listOf(pointer(0, 150f, 160f), pointer(1, 260f, 160f), pointer(2, 370f, 160f)),
                2, 200L, 1f
            )
        )
        // 剩下兩指只微移 2px：基準已重設，不該因為舊基準跳捲動或跳縮放
        val smallMove = logic.handle(
            GestureLogic.Event.MoveMulti(
                listOf(pointer(0, 152f, 162f), pointer(1, 262f, 162f))
            )
        )
        assertTrue(smallMove.none { it is GestureLogic.Action.Scroll })
        assertTrue(smallMove.none { it is GestureLogic.Action.Pinch })
        // 繼續同方向移，鎖捲動時累積量從新基準算（中心從 205,160 移到 207,182）
        val scrollActions = logic.handle(
            GestureLogic.Event.MoveMulti(
                listOf(pointer(0, 152f, 182f), pointer(1, 262f, 182f))
            )
        )
        val scroll = scrollActions.filterIsInstance<GestureLogic.Action.Scroll>().single()
        assertEquals(-2f, scroll.dxPx)
        assertEquals(-22f, scroll.dyPx)
    }

    // ---- 世代作廢 ----

    @Test
    fun invalidateReleasesDragAndIgnoresRestOfGesture() {
        val logic = logic()
        down(logic, timeMs = 0L)
        logic.handle(GestureLogic.Event.LongPressTimer(350L))
        assertTrue(logic.isDraggingLeft)
        // 重連：作廢世代，拖曳的左鍵要放開
        val invalidateActions = logic.invalidateGesture()
        assertTrue(invalidateActions.contains(GestureLogic.Action.ReleaseDrag))
        assertFalse(logic.isDraggingLeft)
        // 手指還按著移動：舊世代事件全部略過，不送游標移動
        assertTrue(moveSingle(logic, 200f, 200f).isEmpty())
        // 抬起也不送輕點
        assertTrue(clicks(logic.handle(GestureLogic.Event.Up(200f, 200f, 500L))).isEmpty())
        // 新的一串觸控照常工作
        down(logic, timeMs = 600L)
        val tapActions = logic.handle(GestureLogic.Event.Up(100f, 100f, 680L))
        assertEquals(listOf(NativeBridge.BUTTON_LEFT), clicks(tapActions))
    }

    @Test
    fun invalidateClearsTapHistory() {
        val logic = logic()
        down(logic, timeMs = 0L)
        logic.handle(GestureLogic.Event.Up(100f, 100f, 80L))
        logic.invalidateGesture()
        // 作廢後 300 ms 內再按下移動：輕點歷史已清，不當雙擊拖曳
        down(logic, timeMs = 200L)
        val moveActions = moveSingle(logic, 140f, 100f)
        assertFalse(moveActions.contains(GestureLogic.Action.StartDrag))
    }

    @Test
    fun downWhileDraggingReleasesFirst() {
        val logic = logic()
        down(logic, timeMs = 0L)
        logic.handle(GestureLogic.Event.LongPressTimer(350L))
        assertTrue(logic.isDraggingLeft)
        // 沒有抬指就來新的 Down（防呆）：先放開左鍵
        val actions = down(logic, x = 300f, y = 300f, timeMs = 400L)
        assertEquals(GestureLogic.Action.ReleaseDrag, actions.first())
        assertFalse(logic.isDraggingLeft)
    }

    // ---- 取樣合併 ----

    @Test
    fun historicalSamplesMergeIntoOneCursorMove() {
        val logic = logic()
        down(logic, timeMs = 0L)
        val actions = logic.handle(
            GestureLogic.Event.MoveSingle(
                listOf(
                    pointer(0, 110f, 100f),
                    pointer(0, 120f, 100f),
                    pointer(0, 130f, 100f)
                ),
                1000f, 1000f, 0.5f, 0.5f
            )
        )
        val moves = actions.filterIsInstance<GestureLogic.Action.MoveCursor>()
        assertEquals(1, moves.size)
        assertTrue(moves[0].dxFraction > 0f)
        assertEquals(0f, moves[0].dyFraction)
    }

    @Test
    fun continuousSmallPinchStepsGrowZoomFromOne() {
        // Codex P1 回歸測試：從 1x 連續小步捏合，增量不能被吸附回 1 吃掉。
        // 模擬 View 的套用方式：捏合中只用 clampZoom，吸附只在 SnapZoom 動作時做。
        val logic = logic()
        down(logic, timeMs = 0L)
        twoFingersDown(logic, timeMs = 50L)
        var zoom = 1f
        var previousZoom = 1f
        // 指距從 100 一步 4px 拉到 160（中心不動）
        for (span in 104..160 step 4) {
            val half = span / 2f
            val actions = logic.handle(
                GestureLogic.Event.MoveMulti(
                    listOf(pointer(0, 150f - half, 100f), pointer(1, 150f + half, 100f))
                )
            )
            assertFalse(
                "捏合中不該吸附",
                actions.contains(GestureLogic.Action.SnapZoom)
            )
            for (pinch in actions.filterIsInstance<GestureLogic.Action.Pinch>()) {
                zoom = ZoomMath.clampZoom(zoom * pinch.span / pinch.lastSpan)
            }
            assertTrue("倍率只能長大不能被吃掉：$previousZoom -> $zoom", zoom >= previousZoom)
            previousZoom = zoom
        }
        // 總指距比 160/100，倍率要真的長到 1.6 附近，不是卡在 1
        assertEquals(1.6, zoom.toDouble(), 0.01)
    }

    @Test
    fun scrollThresholdCrossingEventSendsDeltaOnce() {
        // Codex P2 回歸測試：跨門檻那一次事件，累積量送出後同一事件的增量不要再送一次
        val logic = logic()
        down(logic, timeMs = 0L)
        twoFingersDown(logic, timeMs = 50L)
        // 中心一次跳 30px 跨過門檻：只送一筆 -30，不是 -30 再加增量
        val actions = logic.handle(
            GestureLogic.Event.MoveMulti(
                listOf(pointer(0, 100f, 130f), pointer(1, 200f, 130f))
            )
        )
        val scrolls = actions.filterIsInstance<GestureLogic.Action.Scroll>()
        assertEquals(1, scrolls.size)
        assertEquals(-30f, scrolls[0].dyPx)
        assertEquals(0.0, scrolls[0].dxPx.toDouble(), 0.001)
    }

    @Test
    fun pinchInterruptedByThirdFingerSnapsOnLift() {
        val logic = logic()
        down(logic, timeMs = 0L)
        twoFingersDown(logic, timeMs = 50L)
        // 鎖捏合
        logic.handle(
            GestureLogic.Event.MoveMulti(
                listOf(pointer(0, 60f, 100f), pointer(1, 240f, 100f))
            )
        )
        // 第三指按下打斷捏合：當下不吸附
        val downActions = logic.handle(
            GestureLogic.Event.PointerDown(
                listOf(pointer(0, 60f, 100f), pointer(1, 240f, 100f), pointer(2, 300f, 100f)),
                150L
            )
        )
        assertFalse(downActions.contains(GestureLogic.Action.SnapZoom))
        // 抬起一指時才吸附
        val upActions = logic.handle(
            GestureLogic.Event.PointerUp(
                listOf(pointer(0, 60f, 100f), pointer(1, 240f, 100f), pointer(2, 300f, 100f)),
                2, 200L, 1.03f
            )
        )
        assertTrue(upActions.contains(GestureLogic.Action.SnapZoom))
    }

    @Test
    fun mergedSamplesClampPerSampleAtEdge() {
        // Codex P2 回歸測試：游標在右邊緣，一批取樣點先往右撞邊再往左，
        // 合併後游標要離開邊緣，不能因為左右抵銷而卡住
        val logic = logic()
        down(logic, timeMs = 0L)
        val actions = logic.handle(
            GestureLogic.Event.MoveSingle(
                listOf(pointer(0, 130f, 100f), pointer(0, 100f, 100f)),
                1000f, 1000f, 1f, 0.5f
            )
        )
        val moves = actions.filterIsInstance<GestureLogic.Action.MoveCursor>()
        assertEquals(1, moves.size)
        // 往右那步被夾在邊緣，往左那步完整生效
        assertTrue(moves[0].dxFraction < -0.05f)
        assertEquals(0.0, moves[0].dyFraction.toDouble(), 0.001)
    }

    // ---- 指哪點哪 ----

    private fun direct() = logic().apply { direct = true }

    private fun input(actions: List<GestureLogic.Action>) = actions.filter {
        it is GestureLogic.Action.PointAt || it is GestureLogic.Action.Click || it is GestureLogic.Action.MoveCursor ||
            it is GestureLogic.Action.Scroll || it == GestureLogic.Action.StartDrag || it == GestureLogic.Action.ReleaseDrag
    }

    private fun at(x: Float, y: Float) = GestureLogic.Action.PointAt(x, y)
    private val left = GestureLogic.Action.Click(NativeBridge.BUTTON_LEFT)

    @Test
    fun directTapClicksWhereTheFingerIs() {
        val logic = direct()
        assertTrue(input(down(logic, 300f, 400f, 0L)).isEmpty())
        assertTrue(input(moveSingle(logic, 304f, 401f)).isEmpty())
        assertEquals(listOf(at(300f, 400f), left), input(logic.handle(GestureLogic.Event.Up(304f, 401f, 80L))))
    }

    @Test
    fun directDoubleTapStaysOnTheFirstSpot() {
        val logic = direct()
        down(logic, 300f, 400f, 0L)
        logic.handle(GestureLogic.Event.Up(300f, 400f, 60L))
        down(logic, 312f, 396f, 160L)
        assertEquals(listOf(left), input(logic.handle(GestureLogic.Event.Up(312f, 396f, 220L))))
    }

    @Test
    fun directSlideTakesThePointerAlong() {
        val logic = direct()
        down(logic, 100f, 100f, 0L)
        assertEquals(listOf(at(150f, 100f)), input(moveSingle(logic, 150f, 100f)))
        assertEquals(listOf(at(152f, 101f)), input(moveSingle(logic, 152f, 101f)))
        assertTrue(input(logic.handle(GestureLogic.Event.Up(152f, 101f, 500L))).isEmpty())
    }

    @Test
    fun directHoldDragsFromTheSpotThatWasPressed() {
        val logic = direct()
        down(logic, 100f, 100f, 0L)
        moveSingle(logic, 104f, 100f)
        val held = logic.handle(GestureLogic.Event.LongPressTimer(GestureLogic.LONG_PRESS_MS))
        assertEquals(listOf(at(100f, 100f), GestureLogic.Action.StartDrag), held)
        assertEquals(listOf(at(180f, 140f)), input(moveSingle(logic, 180f, 140f)))
        assertEquals(listOf(GestureLogic.Action.ReleaseDrag), input(logic.handle(GestureLogic.Event.Up(180f, 140f, 900L))))
    }

    @Test
    fun directTapThenSlideDragsFromTheTap() {
        val logic = direct()
        down(logic, 100f, 100f, 0L)
        logic.handle(GestureLogic.Event.Up(100f, 100f, 60L))
        down(logic, 105f, 100f, 160L)
        assertEquals(listOf(GestureLogic.Action.StartDrag, at(160f, 100f)), input(moveSingle(logic, 160f, 100f)))
    }

    @Test
    fun directTwoFingerTapRightClicksAtTheFirstFinger() {
        val logic = direct()
        down(logic)
        twoFingersDown(logic)
        val expected = listOf(at(100f, 100f), GestureLogic.Action.Click(NativeBridge.BUTTON_RIGHT))
        assertEquals(expected, input(twoFingersUp(logic, 200L)))
        assertTrue(input(logic.handle(GestureLogic.Event.Up(100f, 100f, 210L))).isEmpty())
    }

    @Test
    fun directScrollHappensUnderTheFingers() {
        val logic = direct()
        down(logic)
        twoFingersDown(logic)
        fun slide(y: Float) = input(
            logic.handle(GestureLogic.Event.MoveMulti(listOf(pointer(0, 100f, y), pointer(1, 200f, y))))
        )
        assertEquals(listOf(at(150f, 100f), GestureLogic.Action.Scroll(-0f, -60f)), slide(160f))
        assertEquals(listOf(GestureLogic.Action.Scroll(-0f, -10f)), slide(170f))
    }
}
