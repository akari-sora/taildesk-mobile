package com.taildesk.mobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StylusLogicTest {
    @Test
    fun stylusAndEraserAreStylusFingerIsNot() {
        assertTrue(StylusLogic.isStylus(StylusLogic.TOOL_TYPE_STYLUS))
        assertTrue(StylusLogic.isStylus(StylusLogic.TOOL_TYPE_ERASER))
        assertFalse(StylusLogic.isStylus(StylusLogic.TOOL_TYPE_FINGER))
        assertFalse(StylusLogic.isStylus(0))
    }

    @Test
    fun buttonMapping() {
        assertEquals(
            NativeBridge.BUTTON_LEFT,
            StylusLogic.buttonFor(StylusLogic.TOOL_TYPE_STYLUS, 0)
        )
        assertEquals(
            NativeBridge.BUTTON_RIGHT,
            StylusLogic.buttonFor(
                StylusLogic.TOOL_TYPE_STYLUS, StylusLogic.BUTTON_STYLUS_PRIMARY
            )
        )
        assertEquals(
            NativeBridge.BUTTON_MIDDLE,
            StylusLogic.buttonFor(
                StylusLogic.TOOL_TYPE_STYLUS, StylusLogic.BUTTON_STYLUS_SECONDARY
            )
        )
        // 橡皮擦端永遠右鍵，側鍵狀態不影響
        assertEquals(
            NativeBridge.BUTTON_RIGHT,
            StylusLogic.buttonFor(StylusLogic.TOOL_TYPE_ERASER, 0)
        )
        // primary 優先於 secondary
        assertEquals(
            NativeBridge.BUTTON_RIGHT,
            StylusLogic.buttonFor(
                StylusLogic.TOOL_TYPE_STYLUS,
                StylusLogic.BUTTON_STYLUS_PRIMARY or StylusLogic.BUTTON_STYLUS_SECONDARY
            )
        )
    }

    @Test
    fun normMappingClampsToPicture() {
        // 畫面矩形 left=100 top=50 w=800 h=400
        assertEquals(
            Pair(0.5f, 0.5f),
            StylusLogic.normInPicture(500f, 250f, 100f, 50f, 800f, 400f)
        )
        assertEquals(
            Pair(0f, 1f),
            StylusLogic.normInPicture(0f, 9999f, 100f, 50f, 800f, 400f)
        )
        assertNull(StylusLogic.normInPicture(10f, 10f, 0f, 0f, 0f, 400f))
        assertNull(StylusLogic.normInPicture(Float.NaN, 10f, 0f, 0f, 800f, 400f))
    }

    @Test
    fun insidePictureExcludesLetterbox() {
        // 畫面矩形 left=100 top=50 w=800 h=400
        assertTrue(StylusLogic.isInsidePicture(100f, 50f, 100f, 50f, 800f, 400f))
        assertTrue(StylusLogic.isInsidePicture(900f, 450f, 100f, 50f, 800f, 400f))
        assertFalse(StylusLogic.isInsidePicture(99f, 250f, 100f, 50f, 800f, 400f))
        assertFalse(StylusLogic.isInsidePicture(500f, 451f, 100f, 50f, 800f, 400f))
        assertFalse(StylusLogic.isInsidePicture(500f, 250f, 0f, 0f, 0f, 400f))
        assertFalse(StylusLogic.isInsidePicture(Float.NaN, 250f, 100f, 50f, 800f, 400f))
    }

    @Test
    fun hoverDoesNotStealCursorDuringFingerGestureOrPenDown() {
        assertTrue(StylusLogic.hoverShouldMove(stylusDown = false, fingerGestureActive = false))
        assertFalse(StylusLogic.hoverShouldMove(stylusDown = true, fingerGestureActive = false))
        assertFalse(StylusLogic.hoverShouldMove(stylusDown = false, fingerGestureActive = true))
        assertFalse(StylusLogic.hoverShouldMove(stylusDown = true, fingerGestureActive = true))
    }

    @Test
    fun releaseOnUpAlwaysClearsAtStreamEnd() {
        // 整串結束無條件放開，就算 pointerId 對不上也不能卡鍵
        assertTrue(StylusLogic.shouldReleaseOnUp(StylusLogic.ACTION_UP, 99, 7))
        assertTrue(StylusLogic.shouldReleaseOnUp(StylusLogic.ACTION_CANCEL, 99, 7))
        // POINTER_UP 只認筆自己那指，手指抬起不放筆的鍵
        assertTrue(StylusLogic.shouldReleaseOnUp(StylusLogic.ACTION_POINTER_UP, 7, 7))
        assertFalse(StylusLogic.shouldReleaseOnUp(StylusLogic.ACTION_POINTER_UP, 3, 7))
        assertFalse(StylusLogic.shouldReleaseOnUp(2, 7, 7))
    }
}
