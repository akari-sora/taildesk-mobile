package com.taildesk.mobile

import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HardwareKeysTest {
    @Test
    fun plainKeysWithAndWithoutAScanCode() {
        assertEquals("KeyA", HardwareKeys.codeFor(KeyEvent.KEYCODE_A, 30))
        assertEquals("KeyA", HardwareKeys.codeFor(KeyEvent.KEYCODE_A, 0))
        assertEquals("Digit0", HardwareKeys.codeFor(KeyEvent.KEYCODE_0, 11))
        assertEquals("Backspace", HardwareKeys.codeFor(KeyEvent.KEYCODE_DEL, 14))
        assertEquals("Delete", HardwareKeys.codeFor(KeyEvent.KEYCODE_FORWARD_DEL, 111))
    }

    @Test
    fun printingKeysGoByPosition() {
        // 法文鍵盤：Q 的位置印著 A，Android 給 KEYCODE_A，主機要的是位置
        assertEquals("KeyQ", HardwareKeys.codeFor(KeyEvent.KEYCODE_A, 16))
        assertEquals("KeyM", HardwareKeys.codeFor(KeyEvent.KEYCODE_COMMA, 50))
        assertEquals("IntlBackslash", HardwareKeys.codeFor(KeyEvent.KEYCODE_BACKSLASH, 86))
    }

    @Test
    fun aKeyTheUserRemappedFollowsTheNewMeaning() {
        assertEquals("ControlLeft", HardwareKeys.codeFor(KeyEvent.KEYCODE_CTRL_LEFT, 58))
        assertEquals("Escape", HardwareKeys.codeFor(KeyEvent.KEYCODE_ESCAPE, 41))
    }

    @Test
    fun leftAndRightAreDifferent() {
        assertEquals("ShiftLeft", HardwareKeys.codeFor(KeyEvent.KEYCODE_SHIFT_LEFT, 42))
        assertEquals("ShiftRight", HardwareKeys.codeFor(KeyEvent.KEYCODE_SHIFT_RIGHT, 54))
        assertEquals("ControlRight", HardwareKeys.codeFor(KeyEvent.KEYCODE_CTRL_RIGHT, 97))
        assertEquals("AltRight", HardwareKeys.codeFor(KeyEvent.KEYCODE_ALT_RIGHT, 100))
        assertEquals("MetaRight", HardwareKeys.codeFor(KeyEvent.KEYCODE_META_RIGHT, 126))
    }

    @Test
    fun functionKeysUpTo24AlsoOnOldSystems() {
        assertEquals("F1", HardwareKeys.codeFor(KeyEvent.KEYCODE_F1, 59))
        assertEquals("F12", HardwareKeys.codeFor(KeyEvent.KEYCODE_F12, 88))
        assertEquals("F13", HardwareKeys.codeFor(KeyEvent.KEYCODE_UNKNOWN, 183))
        assertEquals("F24", HardwareKeys.codeFor(KeyEvent.KEYCODE_UNKNOWN, 194))
        assertEquals("F13", HardwareKeys.codeFor(326, 0))
        assertEquals("F24", HardwareKeys.codeFor(337, 0))
    }

    @Test
    fun keypadAndJapaneseKeys() {
        assertEquals("Numpad7", HardwareKeys.codeFor(KeyEvent.KEYCODE_NUMPAD_7, 71))
        assertEquals("NumpadEnter", HardwareKeys.codeFor(KeyEvent.KEYCODE_NUMPAD_ENTER, 96))
        assertEquals("Convert", HardwareKeys.codeFor(KeyEvent.KEYCODE_HENKAN, 92))
        assertEquals("NonConvert", HardwareKeys.codeFor(KeyEvent.KEYCODE_MUHENKAN, 94))
        assertEquals("IntlYen", HardwareKeys.codeFor(KeyEvent.KEYCODE_YEN, 124))
    }

    @Test
    fun systemKeysAreLeftAlone() {
        assertNull(HardwareKeys.codeFor(KeyEvent.KEYCODE_BACK, 0))
        assertNull(HardwareKeys.codeFor(KeyEvent.KEYCODE_HOME, 0))
        assertNull(HardwareKeys.codeFor(KeyEvent.KEYCODE_POWER, 116))
        assertNull(HardwareKeys.codeFor(KeyEvent.KEYCODE_BUTTON_A, 304))
    }

    @Test
    fun mediaKeysAreMarked() {
        assertTrue(HardwareKeys.isMediaCode("AudioVolumeUp"))
        assertTrue(HardwareKeys.isMediaCode("MediaPlayPause"))
        assertFalse(HardwareKeys.isMediaCode("MetaLeft"))
    }

    @Test
    fun automaticMappingSwapsOnlyWhenKeyboardAndHostDiffer() {
        val auto = ModifierMapping.AUTO
        assertTrue(auto.swaps("macos", appleKeyboard = false))
        assertFalse(auto.swaps("macos", appleKeyboard = true))
        assertFalse(auto.swaps("windows", appleKeyboard = false))
        assertTrue(auto.swaps("windows", appleKeyboard = true))
        assertFalse(auto.swaps(null, appleKeyboard = true))
        assertFalse(ModifierMapping.PRINTED.swaps("macos", appleKeyboard = false))
        assertTrue(ModifierMapping.SWAPPED.swaps("windows", appleKeyboard = false))
        assertEquals(ModifierMapping.AUTO, ModifierMapping.fromId("something"))
        assertEquals("MetaLeft", ModifierMapping.swapped("ControlLeft"))
        // 對調之後 Mac 還是要按得出 Control，Apple 鍵盤的右 ⌘ 也要能當 Ctrl
        assertEquals("ControlRight", ModifierMapping.swapped("ControlRight"))
        assertEquals("ControlRight", ModifierMapping.swapped("MetaRight"))
    }
}
