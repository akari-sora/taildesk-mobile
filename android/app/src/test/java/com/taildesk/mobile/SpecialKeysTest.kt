package com.taildesk.mobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 特殊鍵長按連發的判定：哪些鍵可連發、首延遲和間隔。 */
class SpecialKeysTest {
    @Test
    fun backspaceAndArrowsRepeat() {
        val repeatable = SpecialKeys.ROW.filter { it.repeatable }.map { it.code }
        assertTrue("Backspace" in repeatable)
        assertTrue("Delete" in repeatable)
        assertTrue("ArrowLeft" in repeatable)
        assertTrue("ArrowDown" in repeatable)
        assertTrue("ArrowUp" in repeatable)
        assertTrue("ArrowRight" in repeatable)
    }

    @Test
    fun modifiersAndEnterDoNotRepeat() {
        for (key in SpecialKeys.ROW) {
            if (key.modifier != null) {
                assertFalse("${key.code} 是黏著修飾鍵，不該連發", key.repeatable)
            }
        }
        val enter = SpecialKeys.ROW.single { it.code == "Enter" }
        assertFalse(enter.repeatable)
        val escape = SpecialKeys.ROW.single { it.code == "Escape" }
        assertFalse(escape.repeatable)
    }

    @Test
    fun repeatTiming() {
        assertEquals(400L, SpecialKeys.REPEAT_INITIAL_DELAY_MS)
        assertEquals(50L, SpecialKeys.REPEAT_INTERVAL_MS)
    }
}
