package com.taildesk.mobile

import org.junit.Assert.assertEquals
import org.junit.Test

/** 數字是在 Note9（Android 10）上全螢幕時量到的 */
class OldInsetsTest {
    @Test
    fun aHiddenNavigationBarIsNoKeyboard() {
        assertEquals(0, OldInsets.keyboard(bottom = 126, navigationBar = 126))
        assertEquals(0, OldInsets.keyboard(bottom = 0, navigationBar = 126))
    }

    @Test
    fun theKeyboardCountsWithTheNavigationBarUnderIt() {
        assertEquals(923, OldInsets.keyboard(bottom = 923, navigationBar = 126))
        assertEquals(986, OldInsets.keyboard(bottom = 986, navigationBar = 126))
    }
}
