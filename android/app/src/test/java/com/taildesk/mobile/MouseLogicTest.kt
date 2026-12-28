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
        assertTrue(buttons.isPressElsewhere(MotionEvent.BUTTON_PRIMARY))
        assertTrue(buttons.isPressElsewhere(MotionEvent.BUTTON_SECONDARY))
        assertTrue(buttons.isPressElsewhere(MotionEvent.BUTTON_TERTIARY))

        buttons.onTouch(MotionEvent.ACTION_DOWN)
        assertFalse(buttons.isPressElsewhere(MotionEvent.BUTTON_PRIMARY))
        // 拖曳中再按右鍵，沒有新的 ACTION_DOWN
        buttons.onTouch(MotionEvent.ACTION_MOVE)
        assertFalse(buttons.isPressElsewhere(MotionEvent.BUTTON_SECONDARY))
        buttons.onTouch(MotionEvent.ACTION_UP)
        assertTrue(buttons.isPressElsewhere(MotionEvent.BUTTON_PRIMARY))

        buttons.onTouch(MotionEvent.ACTION_DOWN)
        buttons.onTouch(MotionEvent.ACTION_CANCEL)
        assertTrue(buttons.isPressElsewhere(MotionEvent.BUTTON_PRIMARY))
    }

    @Test
    fun sideButtonsHaveNoTouchAndStillCount() {
        assertFalse(MouseButtons().isPressElsewhere(MotionEvent.BUTTON_BACK))
        assertFalse(MouseButtons().isPressElsewhere(MotionEvent.BUTTON_FORWARD))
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
}
