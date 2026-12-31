package com.taildesk.mobile

import android.view.MotionEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MouseLogicTest {
    private fun down(button: Int) = MouseButtons.Change(button, down = true)
    private fun up(button: Int) = MouseButtons.Change(button, down = false)

    @Test
    fun aPressReportedTwiceIsSentOnce() {
        val buttons = MouseButtons()
        assertEquals(listOf(down(0)), buttons.update(MotionEvent.BUTTON_PRIMARY))
        assertEquals(emptyList<MouseButtons.Change>(), buttons.update(MotionEvent.BUTTON_PRIMARY))
        assertEquals(listOf(up(0)), buttons.update(0))
    }

    @Test
    fun allFiveButtonsHaveTheNumbersOfTheHost() {
        val expected = mapOf(
            MotionEvent.BUTTON_PRIMARY to 0,
            MotionEvent.BUTTON_TERTIARY to 1,
            MotionEvent.BUTTON_SECONDARY to 2,
            MotionEvent.BUTTON_BACK to 3,
            MotionEvent.BUTTON_FORWARD to 4
        )
        for ((bit, number) in expected) {
            val buttons = MouseButtons()
            assertEquals(listOf(down(number)), buttons.update(bit))
            assertEquals(listOf(up(number)), buttons.releaseAll())
        }
    }

    @Test
    fun aSecondButtonDuringADrag() {
        val buttons = MouseButtons()
        buttons.update(MotionEvent.BUTTON_PRIMARY)
        assertEquals(
            listOf(down(2)),
            buttons.update(MotionEvent.BUTTON_PRIMARY or MotionEvent.BUTTON_SECONDARY)
        )
        assertEquals(listOf(up(0)), buttons.update(MotionEvent.BUTTON_SECONDARY))
        assertTrue(buttons.anyHeld)
    }

    @Test
    fun releaseComesBeforePress() {
        val buttons = MouseButtons()
        buttons.update(MotionEvent.BUTTON_SECONDARY)
        assertEquals(listOf(up(2), down(0)), buttons.update(MotionEvent.BUTTON_PRIMARY))
    }

    @Test
    fun aClickOnAButtonOverThePictureIsNotAClickOnTheComputer() {
        val buttons = MouseButtons()
        // 黑邊上的按鈕收走了 ACTION_DOWN，只有 BUTTON_PRESS 漏下來
        assertTrue(buttons.isElsewhere(MotionEvent.BUTTON_PRIMARY))
        assertTrue(buttons.isElsewhere(MotionEvent.BUTTON_SECONDARY))
        assertTrue(buttons.isElsewhere(MotionEvent.BUTTON_TERTIARY))

        buttons.onTouch(MotionEvent.ACTION_DOWN)
        assertFalse(buttons.isElsewhere(MotionEvent.BUTTON_PRIMARY))
        // 拖曳中再按右鍵，沒有新的 ACTION_DOWN
        buttons.onTouch(MotionEvent.ACTION_MOVE)
        assertFalse(buttons.isElsewhere(MotionEvent.BUTTON_SECONDARY))
        buttons.onTouch(MotionEvent.ACTION_UP)
        assertTrue(buttons.isElsewhere(MotionEvent.BUTTON_PRIMARY))

        buttons.onTouch(MotionEvent.ACTION_DOWN)
        buttons.onTouch(MotionEvent.ACTION_CANCEL)
        assertTrue(buttons.isElsewhere(MotionEvent.BUTTON_PRIMARY))
    }

    @Test
    fun aButtonHeldForTheComputerCanAlwaysBeReleased() {
        val buttons = MouseButtons()
        buttons.onTouch(MotionEvent.ACTION_DOWN)
        buttons.update(MotionEvent.BUTTON_PRIMARY)
        buttons.onTouch(MotionEvent.ACTION_UP)
        // 放開的事件比 ACTION_UP 晚到
        assertFalse(buttons.isElsewhere(MotionEvent.BUTTON_PRIMARY))
        buttons.update(0)
        assertTrue(buttons.isElsewhere(MotionEvent.BUTTON_PRIMARY))
    }

    @Test
    fun sideButtonsHaveNoTouchAndStillCount() {
        assertFalse(MouseButtons().isElsewhere(MotionEvent.BUTTON_BACK))
        assertFalse(MouseButtons().isElsewhere(MotionEvent.BUTTON_FORWARD))
    }

    @Test
    fun stylusButtonsAreNotMouseButtons() {
        assertEquals(
            emptyList<MouseButtons.Change>(),
            MouseButtons().update(MotionEvent.BUTTON_STYLUS_PRIMARY)
        )
    }

    @Test
    fun wheelNotchesBecomePixelsInTheDirectionOfTheHost() {
        assertEquals(-120f, MouseMath.wheelDy(1f), 0f)
        assertEquals(120f, MouseMath.wheelDx(1f), 0f)
        assertEquals(15f, MouseMath.wheelDy(-0.125f), 0f)
    }

    @Test
    fun aZoomedPictureIsReachableFromEdgeToEdge() {
        // 2 倍：平移到兩邊的上限各是半個畫面
        assertEquals(0.5f, MouseMath.panForPointer(0f, 2f), 1e-6f)
        assertEquals(0f, MouseMath.panForPointer(0.5f, 2f), 1e-6f)
        assertEquals(-0.5f, MouseMath.panForPointer(1f, 2f), 1e-6f)
        assertEquals(0f, MouseMath.panForPointer(0.1f, 1f), 1e-6f)
    }

    @Test
    fun theMousePointsAtTheHostBarsClampToTheEdge() {
        // View 1000，畫面 600，左右各 200 的黑邊
        assertEquals(0.5f, MouseMath.hostFraction(500f, 1000f, 200f, 600f), 1e-6f)
        assertEquals(0f, MouseMath.hostFraction(100f, 1000f, 200f, 600f), 1e-6f)
        assertEquals(1f, MouseMath.hostFraction(1000f, 1000f, 200f, 600f), 1e-6f)
        // 放大到 1800：從一邊到另一邊走完整個畫面
        assertEquals(0f, MouseMath.hostFraction(0f, 1000f, -400f, 1800f), 1e-6f)
        assertEquals(1f, MouseMath.hostFraction(1000f, 1000f, -400f, 1800f), 1e-6f)
        assertEquals(0.5f, MouseMath.hostFraction(1f, 0f, 0f, 0f), 1e-6f)
    }

    @Test
    fun reportedZ96ALetterboxSwitchesToTheRemoteEdgeCursor() {
        // 1920x1080 display, 1663x1080 aspect-fit picture from issue #16.
        assertTrue(MouseMath.isInLetterbox(127f, 1920f, 128f, 1663f))
        assertFalse(MouseMath.isInLetterbox(128f, 1920f, 128f, 1663f))
        assertFalse(MouseMath.isInLetterbox(1088f, 1920f, 128f, 1663f))
        assertFalse(MouseMath.isInLetterbox(1791f, 1920f, 128f, 1663f))
        assertTrue(MouseMath.isInLetterbox(1792f, 1920f, 128f, 1663f))
        assertEquals(0f, MouseMath.hostFraction(127f, 1920f, 128f, 1663f), 0f)
        assertEquals(1f, MouseMath.hostFraction(1792f, 1920f, 128f, 1663f), 0f)
        // No letterbox along the height, or along a zoomed (cropped) axis.
        assertFalse(MouseMath.isInLetterbox(1080f, 1080f, 0f, 1080f))
        assertFalse(MouseMath.isInLetterbox(1919f, 1920f, -400f, 2500f))
        assertFalse(MouseMath.isInLetterbox(0f, 1920f, 0f, 0f))
    }

    @Test
    fun unhandledWheelFallbackTargetsOnlyVisibleLetterbox() {
        fun target(x: Float, y: Float, covered: Float = 0f, pictureWidth: Float = 1663f) =
            MouseMath.isVisibleLetterboxTarget(x, y, 1920f, 1080f, covered, 128f, 0f, pictureWidth, 1080f)
        assertTrue(target(0f, 540f))
        assertTrue(target(1919f, 540f))
        assertFalse(target(960f, 540f))
        assertFalse(target(-1f, 540f))
        assertFalse(target(1920f, 540f))
        assertFalse(target(1919f, 1050f, covered = 100f))
        assertFalse(target(1919f, Float.NaN))
        assertFalse(target(1919f, 540f, pictureWidth = 2500f))
        assertFalse(target(1919f, 540f, pictureWidth = 0f))
    }

    private fun absoluteEvents(action: Int): List<String> {
        val events = mutableListOf<String>()
        MouseMath.absoluteMotion(
            action,
            point = { events += "point" },
            scroll = { events += "scroll" },
            buttons = { events += "buttons" },
            mouseUsed = { events += "mouse-used" },
            leave = { events += "leave" }
        )
        return events
    }

    @Test
    fun marginAndPictureUseOneCursorAndNeverOverrideAnEmbeddedCursor() {
        val arrow = CursorShapes.TYPE_ARROW
        val hidden = CursorShapes.TYPE_NULL
        val inside = CursorPresentation.absolute(false)
        val edge = CursorPresentation.absolute(true)
        assertEquals(arrow, inside.systemIcon(arrow, false))
        assertFalse(inside.drawsLocal(arrow, false))
        assertEquals(hidden, edge.systemIcon(arrow, false))
        assertTrue(edge.drawsLocal(arrow, false))
        assertFalse(edge.drawsLocal(hidden, false))
        for (mode in CursorPresentation.entries) {
            assertEquals(hidden, mode.systemIcon(arrow, true))
            assertFalse(mode.drawsLocal(arrow, true))
        }
    }

    @Test
    fun mouseExitRestoresSystemCursorButDoesNotDiscardTheLockedOrRestorationCursor() {
        assertEquals(CursorPresentation.MOUSE, CursorPresentation.MOUSE_EDGE.mouseExit())
        assertEquals(CursorPresentation.MOUSE, CursorPresentation.MOUSE.mouseExit())
        assertEquals(CursorPresentation.LOCKED_MOUSE, CursorPresentation.LOCKED_MOUSE.mouseExit())
        assertEquals(CursorPresentation.FINGER, CursorPresentation.FINGER.mouseExit())
        assertTrue(CursorPresentation.FINGER.drawsLocal(CursorShapes.TYPE_ARROW, false))
    }

    @Test
    fun stationaryFirstClickAfterUnlockUsesAbsolutePositionBeforeButton() {
        assertEquals(listOf("point", "buttons", "mouse-used"), absoluteEvents(MotionEvent.ACTION_BUTTON_PRESS))
        assertEquals(listOf("point", "buttons", "mouse-used"), absoluteEvents(MotionEvent.ACTION_BUTTON_RELEASE))
    }

    @Test
    fun stationaryFirstScrollAfterUnlockUsesAbsolutePositionBeforeWheel() {
        assertEquals(listOf("point", "scroll", "buttons", "mouse-used"), absoluteEvents(MotionEvent.ACTION_SCROLL))
    }

    @Test
    fun hoverExitRestoresTheIconWithoutMovingOrSendingButtons() {
        assertEquals(listOf("leave"), absoluteEvents(MotionEvent.ACTION_HOVER_EXIT))
        assertEquals(listOf("point", "buttons", "mouse-used"), absoluteEvents(MotionEvent.ACTION_HOVER_ENTER))
        assertEquals(listOf("point", "buttons", "mouse-used"), absoluteEvents(MotionEvent.ACTION_HOVER_MOVE))
    }

    @Test
    fun withBarsTheZoomedPictureStillLandsUnderTheMouse() {
        // View 1000，沒放大的畫面 600，放大 3 倍成 1800
        val room = ZoomMath.room(1000f, 600f)
        for (viewPx in listOf(0f, 250f, 500f, 1000f)) {
            val fraction = MouseMath.hostFraction(viewPx, 1000f, 0f, 1800f)
            val left = 500f + MouseMath.panForPointer(fraction, 3f, room) * 600f - 900f
            assertEquals(viewPx, left + fraction * 1800f, 0.01f)
        }
    }

    @Test
    fun theHostPointUnderThePointerIsTheSameFraction() {
        // 指標在沒縮放的畫面 30% 的地方，放大 3 倍後底下也要是遠端畫面的 30%
        val zoom = 3f
        val fraction = 0.3f
        val left = 0.5f + MouseMath.panForPointer(fraction, zoom) - zoom / 2f
        assertEquals(fraction, (fraction - left) / zoom, 1e-6f)
    }

    @Test
    fun twoFingerSwipeScrollsWithTheContent() {
        val pad = TouchpadGestures()
        pad.down(100f, 100f)
        assertEquals(
            listOf(TouchpadGestures.Action.Scroll(0f, -12f)),
            pad.move(100f, 112f, 0f)
        )
        assertEquals(emptyList<TouchpadGestures.Action>(), pad.move(100f, 112f, 0f))
        assertEquals(emptyList<TouchpadGestures.Action>(), pad.end())
        assertFalse(pad.isActive)
        assertEquals(emptyList<TouchpadGestures.Action>(), pad.move(0f, 0f, 0f))
    }

    @Test
    fun pinchBeginsChangesAndAlwaysEnds() {
        val pad = TouchpadGestures()
        pad.down(100f, 100f)
        assertEquals(
            listOf(TouchpadGestures.Action.Magnify(NativeBridge.MAGNIFY_BEGIN, 0f)),
            pad.fingersChanged(150f, 100f, 100f)
        )
        val change = pad.move(150f, 100f, 110f).single() as TouchpadGestures.Action.Magnify
        assertEquals(NativeBridge.MAGNIFY_CHANGE, change.phase)
        assertEquals(0.1f, change.amount, 1e-5f)
        assertEquals(listOf(TouchpadGestures.Action.Magnify(NativeBridge.MAGNIFY_END, 0f)), pad.end())
        assertEquals(emptyList<TouchpadGestures.Action>(), pad.end())
    }

    @Test
    fun cursorNamesOfTheHosts() {
        assertEquals(1000, CursorShapes.iconType("default"))
        assertEquals(1008, CursorShapes.iconType("text"))
        assertEquals(1002, CursorShapes.iconType("pointer"))
        assertEquals(1014, CursorShapes.iconType("ew-resize"))
        assertEquals(1017, CursorShapes.iconType("nwse-resize"))
        assertEquals(1000, CursorShapes.iconType("something new"))
    }

    private fun touchpadEvents(pointing: CursorPresentation): List<String> {
        val events = mutableListOf<String>()
        MouseMath.touchpadDown(pointing.followsMouse, point = { events += "point" }, start = { events += "start" })
        return events
    }

    @Test
    fun aTouchpadScrollRightAfterUnlockingStartsWhereThePointerIs() {
        // 鎖定放開後是 FINGER，用過手指也是：電腦的游標還在別處
        assertEquals(listOf("point", "start"), touchpadEvents(CursorPresentation.FINGER))
        // 平常指標已經在那裡；捏合的第一點偏一邊，不能拿來移動
        assertEquals(listOf("start"), touchpadEvents(CursorPresentation.MOUSE))
        assertEquals(listOf("start"), touchpadEvents(CursorPresentation.MOUSE_EDGE))
    }

    /** 假的 View */
    private class Box(
        val x: Float, val y: Float, val width: Int, val height: Int, vararg val children: Box,
        val clicks: Boolean = false, val remote: Boolean = false, val shown: Boolean = true
    )

    private val onTop = OnTop(object : OnTop.Views<Box> {
        override fun children(of: Box) = of.children.asList()
        override fun isShown(view: Box) = view.shown
        override fun isRemotePicture(view: Box) = view.remote
        override fun takesClicks(view: Box) = view.clicks
        override fun x(view: Box) = view.x
        override fun y(view: Box) = view.y
        override fun width(view: Box) = view.width
        override fun height(view: Box) = view.height
    })

    /** 連線頁在底下；上面依序是遠端畫面、黑邊的按鈕（外框不收點擊）、放控制列和剪貼簿提示的整頁外框 */
    private fun page(overlay: Boolean = false, notice: Boolean = true) = Box(
        0f, 0f, 1920, 1080,
        Box(0f, 0f, 1920, 1080, clicks = true),
        Box(
            0f, 0f, 1920, 1080,
            Box(0f, 0f, 1920, 1080, remote = true),
            Box(0f, 0f, 1920, 1080, clicks = true, shown = overlay),
            Box(1864f, 432f, 48, 216, Box(0f, 0f, 48, 48, clicks = true), Box(0f, 56f, 48, 48, clicks = true)),
            Box(0f, 0f, 1920, 1080, Box(0f, 0f, 1920, 200, Box(20f, 80f, 300, 56, Box(0f, 0f, 100, 56), clicks = true, shown = notice)))
        )
    )

    @Test
    fun theWheelOverAnyControlOfTheAppStaysInTheApp() {
        // 剪貼簿提示：在黑邊上，也在它裡面不收點擊的字上
        assertEquals(OnTop.Found.CONTROL, onTop.find(page(), 25f, 90f))
        assertEquals(OnTop.Found.CONTROL, onTop.find(page(), 310f, 90f))
        assertEquals(OnTop.Found.REMOTE_PICTURE, onTop.find(page(notice = false), 25f, 90f))
        // 黑邊的按鈕，還有按鈕之間的空隙
        assertEquals(OnTop.Found.CONTROL, onTop.find(page(), 1870f, 440f))
        assertEquals(OnTop.Found.REMOTE_PICTURE, onTop.find(page(), 1870f, 484f))
        assertEquals(OnTop.Found.REMOTE_PICTURE, onTop.find(page(), 960f, 540f))
        // 連線中的卡片蓋住整頁
        assertEquals(OnTop.Found.CONTROL, onTop.find(page(overlay = true), 960f, 540f))
        assertEquals(OnTop.Found.NOTHING, onTop.find(page(), -1f, 540f))
    }

    @Test
    fun aControlCountsAsNearALittleOutsideItsEdge() {
        assertEquals(OnTop.Found.REMOTE_PICTURE, onTop.find(page(), 1850f, 440f))
        assertEquals(OnTop.Found.CONTROL, onTop.find(page(), 1850f, 440f, slop = 24f))
        assertEquals(OnTop.Found.CONTROL, onTop.find(page(), 1870f, 484f, slop = 24f))
        assertEquals(OnTop.Found.REMOTE_PICTURE, onTop.find(page(), 1830f, 440f, slop = 24f))
    }
}
