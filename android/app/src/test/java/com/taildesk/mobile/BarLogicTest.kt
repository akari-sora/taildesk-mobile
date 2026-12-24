package com.taildesk.mobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BarLogicTest {
    private fun steady() = BarLogic(stayMs = 3000).apply { steady = true }

    @Test
    fun itFadesAfterThreeSecondsAndComesBackWhenAsked() {
        val bar = steady()
        assertFalse(bar.isVisible(1000))
        bar.show(1000)
        assertTrue(bar.isVisible(3999))
        assertEquals(1L, bar.recheckIn(3999))
        assertFalse(bar.isVisible(4000))
        assertNull(bar.recheckIn(4000))
    }

    @Test
    fun askingAgainNeverShortensTheTime() {
        val bar = steady()
        bar.show(0, stay = 10_000)
        bar.show(100)
        assertTrue(bar.isVisible(9_999))
    }

    @Test
    fun anUnstableLinkBringsItBackAndKeepsIt() {
        val bar = steady()
        assertFalse(bar.isVisible(60_000))
        bar.steady = false
        assertTrue(bar.isVisible(60_000))
        assertNull("不會自己消失", bar.recheckIn(60_000))
    }

    @Test
    fun aMenuAPinAndTalkBackKeepIt() {
        for (keep in listOf<(BarLogic) -> Unit>({ it.menuOpen = true }, { it.pinned = true }, { it.forReader = true })) {
            val bar = steady().also(keep)
            assertTrue(bar.isVisible(60_000))
            assertNull(bar.recheckIn(60_000))
        }
    }

    @Test
    fun typingInLandscapeMovesItOutOfTheWayUnlessTheLinkIsBad() {
        val bar = steady().apply { pinned = true; crowded = true }
        bar.show(0)
        assertFalse(bar.isVisible(1))
        bar.steady = false
        assertTrue(bar.isVisible(1))
    }

    // ---- 返回要按兩次 ----

    @Test
    fun onlyASecondPressWithinTwoSecondsCounts() {
        val back = PressTwice()
        assertFalse(back.pressed(5_000))
        assertTrue(back.pressed(7_000))
        assertFalse("離開之後從頭算", back.pressed(7_001))
        assertFalse("太久了", back.pressed(9_002))
        assertTrue(back.pressed(9_003))
    }

    @Test
    fun theFirstPressAfterStartingNeverLeaves() {
        assertFalse(PressTwice().pressed(0))
    }

    // ---- Enter 只算一次 ----

    private val send = 4
    private val act = EnterOnce.Verdict.ACT
    private val swallow = EnterOnce.Verdict.SWALLOW
    private val ignore = EnterOnce.Verdict.IGNORE

    @Test
    fun theActionOfTheOnScreenKeyboardCountsEveryTime() {
        val enter = EnterOnce()
        repeat(2) { assertEquals(act, enter.judge(send, send, isKeyDown = false, repeatCount = 0, downTime = null)) }
        assertEquals(ignore, enter.judge(5, send, isKeyDown = false, repeatCount = 0, downTime = null))
    }

    @Test
    fun aRealEnterKeyCountsOnceHoweverOftenItIsReported() {
        val enter = EnterOnce()
        assertEquals(act, enter.judge(0, send, isKeyDown = true, repeatCount = 0, downTime = 100))
        assertEquals(swallow, enter.judge(send, send, isKeyDown = true, repeatCount = 0, downTime = 100))
        assertEquals(swallow, enter.judge(0, send, isKeyDown = true, repeatCount = 1, downTime = 100))
        assertEquals(swallow, enter.judge(0, send, isKeyDown = false, repeatCount = 0, downTime = 100))
        assertEquals("下一次按", act, enter.judge(0, send, isKeyDown = true, repeatCount = 0, downTime = 900))
    }
}
