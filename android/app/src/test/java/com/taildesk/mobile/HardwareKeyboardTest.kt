package com.taildesk.mobile

import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HardwareKeyboardTest {
    private val keyboard = HardwareKeyboard()

    private fun mask(mods: Int): HardwareKeyboard.Op = HardwareKeyboard.Op.Mask(mods)
    private fun down(code: String, repeat: Boolean = false): HardwareKeyboard.Op =
        HardwareKeyboard.Op.Key(code, down = true, repeat = repeat)

    private fun up(code: String): HardwareKeyboard.Op = HardwareKeyboard.Op.Key(code, down = false)

    private fun press(keyCode: Int, scan: Int, meta: Int = 0, device: Int = 1) =
        keyboard.press(device, keyCode, scan, meta)

    private fun release(keyCode: Int, scan: Int, meta: Int = 0, device: Int = 1) =
        keyboard.release(device, keyCode, scan, meta)

    @Test
    fun aKeyGoesDownRepeatsAndComesUp() {
        assertEquals(listOf(down("KeyA")), press(KeyEvent.KEYCODE_A, 30))
        assertEquals(listOf(down("KeyA", repeat = true)), press(KeyEvent.KEYCODE_A, 30))
        assertEquals(listOf(up("KeyA")), release(KeyEvent.KEYCODE_A, 30))
        assertFalse(keyboard.anyHeld)
    }

    @Test
    fun theMaskIsTheStateAfterTheEvent() {
        assertEquals(listOf(mask(2), down("ControlLeft")), press(KeyEvent.KEYCODE_CTRL_LEFT, 29, CTRL))
        assertEquals(emptyList<HardwareKeyboard.Op>(), press(KeyEvent.KEYCODE_CTRL_LEFT, 29, CTRL))
        assertEquals(listOf(down("KeyC")), press(KeyEvent.KEYCODE_C, 46, CTRL))
        assertEquals(listOf(up("KeyC")), release(KeyEvent.KEYCODE_C, 46, CTRL))
        assertEquals(listOf(mask(0), up("ControlLeft")), release(KeyEvent.KEYCODE_CTRL_LEFT, 29))
    }

    @Test
    fun bothShiftKeysKeepTheMaskUntilTheLastOneIsUp() {
        press(KeyEvent.KEYCODE_SHIFT_LEFT, 42, SHIFT)
        assertEquals(listOf(down("ShiftRight")), press(KeyEvent.KEYCODE_SHIFT_RIGHT, 54, SHIFT))
        assertEquals(listOf(up("ShiftLeft")), release(KeyEvent.KEYCODE_SHIFT_LEFT, 42, SHIFT))
        assertEquals(listOf(mask(0), up("ShiftRight")), release(KeyEvent.KEYCODE_SHIFT_RIGHT, 54))
    }

    @Test
    fun swappedCtrlSendsMetaAndTheReleaseMatchesEvenAfterTheSettingChanged() {
        keyboard.swapCtrlMeta = true
        assertEquals(listOf(mask(8), down("MetaLeft")), press(KeyEvent.KEYCODE_CTRL_LEFT, 29, CTRL))
        keyboard.swapCtrlMeta = false
        assertEquals(listOf(mask(0), up("MetaLeft")), release(KeyEvent.KEYCODE_CTRL_LEFT, 29))
    }

    @Test
    fun aModifierTheSystemSwallowedIsAddedAndTakenBack() {
        // Android 沒把 Meta 的按下和放開交給 App，只有 C 帶著 META_META_ON
        assertEquals(listOf(mask(8), down("MetaLeft"), down("KeyC")), press(KeyEvent.KEYCODE_C, 46, META))
        assertEquals(listOf(up("KeyC"), mask(0), up("MetaLeft")), release(KeyEvent.KEYCODE_C, 46, META))
        assertFalse(keyboard.anyHeld)
    }

    private fun before(keyCode: Int, scan: Int, down: Boolean, meta: Int = 0) =
        keyboard.beforeInputMethod(1, keyCode, scan, meta, down)

    @Test
    fun aReleaseTheInputMethodSwallowsIsSentAnyway() {
        assertEquals(emptyList<HardwareKeyboard.Op>(), before(KeyEvent.KEYCODE_DEL, 14, down = true))
        assertEquals(listOf(down("Backspace")), press(KeyEvent.KEYCODE_DEL, 14))
        // Gboard 把「按下」還給 App，「放開」自己留著
        assertEquals(listOf(up("Backspace")), before(KeyEvent.KEYCODE_DEL, 14, down = false))
        assertFalse(keyboard.anyHeld)
        // 沒有吃掉的時候，晚到的「放開」不會再送一次
        assertEquals(emptyList<HardwareKeyboard.Op>(), release(KeyEvent.KEYCODE_DEL, 14))
    }

    @Test
    fun escapeReachesTheHostOnceWhetherTheInputMethodEatsItOrNot() {
        val escape = SwallowedEscape()
        // 沒有吃掉
        escape.goesIn(composing = false)
        assertTrue(escape.comesBack())
        assertFalse(escape.fingerUp())
        // 吃掉了
        escape.goesIn(composing = false)
        assertTrue(escape.fingerUp())
        // 只是回來得晚
        escape.goesIn(composing = false)
        assertTrue(escape.fingerUp())
        assertFalse(escape.comesBack())
        // 取消組字的那一下不是給主機的
        escape.goesIn(composing = true)
        assertFalse(escape.fingerUp())
    }

    @Test
    fun aPressThatComesBackAfterTheFingerIsUpIsReleasedAtOnce() {
        before(KeyEvent.KEYCODE_DEL, 14, down = true)
        assertEquals(emptyList<HardwareKeyboard.Op>(), before(KeyEvent.KEYCODE_DEL, 14, down = false))
        assertEquals(listOf(down("Backspace"), up("Backspace")), press(KeyEvent.KEYCODE_DEL, 14))
        assertFalse(keyboard.anyHeld)
        // 下一次按住要照常按住
        before(KeyEvent.KEYCODE_DEL, 14, down = true)
        assertEquals(listOf(down("Backspace")), press(KeyEvent.KEYCODE_DEL, 14))
        assertEquals(listOf(down("Backspace", repeat = true)), press(KeyEvent.KEYCODE_DEL, 14))
        assertTrue(keyboard.anyHeld)
    }

    @Test
    fun afterTheInputMethodIsOffKeysStayDownAgain() {
        before(KeyEvent.KEYCODE_DEL, 14, down = true)
        before(KeyEvent.KEYCODE_DEL, 14, down = false)
        keyboard.releaseAll()
        assertEquals(listOf(down("Backspace")), press(KeyEvent.KEYCODE_DEL, 14))
        assertTrue(keyboard.anyHeld)
    }

    @Test
    fun theLateReleaseOfAnAddedModifierDoesNothing() {
        press(KeyEvent.KEYCODE_C, 46, CTRL)
        release(KeyEvent.KEYCODE_C, 46, CTRL)
        assertEquals(emptyList<HardwareKeyboard.Op>(), release(KeyEvent.KEYCODE_CTRL_LEFT, 29))
    }

    @Test
    fun aModifierReleasedElsewhereIsReleasedBeforeTheNextKey() {
        press(KeyEvent.KEYCODE_ALT_LEFT, 56, ALT)
        assertEquals(listOf(mask(0), up("AltLeft"), down("KeyA")), press(KeyEvent.KEYCODE_A, 30, 0))
    }

    @Test
    fun clickingWithCtrlHeldElsewhereCarriesCtrlForTheClickOnly() {
        assertEquals(listOf(mask(2), down("ControlLeft")), keyboard.syncModifiers(CTRL))
        assertEquals(emptyList<HardwareKeyboard.Op>(), keyboard.syncModifiers(CTRL))
        assertEquals(listOf(mask(0), up("ControlLeft")), keyboard.mouseDone())
        assertEquals(emptyList<HardwareKeyboard.Op>(), keyboard.mouseDone())
    }

    @Test
    fun aClickDoesNotTakeAwayAModifierThatIsReallyHeld() {
        press(KeyEvent.KEYCODE_CTRL_LEFT, 29, CTRL)
        assertEquals(emptyList<HardwareKeyboard.Op>(), keyboard.syncModifiers(CTRL))
        assertEquals(emptyList<HardwareKeyboard.Op>(), keyboard.mouseDone())
        assertTrue(keyboard.anyHeld)
    }

    @Test
    fun losingTheFocusReleasesEverythingKeysBeforeModifiers() {
        press(KeyEvent.KEYCODE_CTRL_LEFT, 29, CTRL)
        press(KeyEvent.KEYCODE_SHIFT_LEFT, 42, CTRL or SHIFT)
        press(KeyEvent.KEYCODE_T, 20, CTRL or SHIFT)
        assertEquals(
            listOf(mask(0), up("KeyT"), up("ControlLeft"), up("ShiftLeft")),
            keyboard.releaseAll()
        )
        assertEquals(emptyList<HardwareKeyboard.Op>(), keyboard.releaseAll())
        assertEquals(emptyList<HardwareKeyboard.Op>(), release(KeyEvent.KEYCODE_T, 20, CTRL))
    }

    @Test
    fun unpluggingOneKeyboardLeavesTheOther() {
        press(KeyEvent.KEYCODE_A, 30, device = 1)
        press(KeyEvent.KEYCODE_B, 48, device = 2)
        assertEquals(listOf(up("KeyA")), keyboard.releaseDevice(1))
        assertEquals(listOf(up("KeyB")), release(KeyEvent.KEYCODE_B, 48, device = 2))
    }

    @Test
    fun theSameKeyOnTwoKeyboardsComesUpOnce() {
        press(KeyEvent.KEYCODE_A, 30, device = 1)
        press(KeyEvent.KEYCODE_A, 30, device = 2)
        assertEquals(emptyList<HardwareKeyboard.Op>(), release(KeyEvent.KEYCODE_A, 30, device = 1))
        assertEquals(listOf(up("KeyA")), release(KeyEvent.KEYCODE_A, 30, device = 2))
    }

    @Test
    fun capsLockIsPartOfTheMask() {
        assertEquals(listOf(mask(16), down("KeyA")), press(KeyEvent.KEYCODE_A, 30, KeyEvent.META_CAPS_LOCK_ON))
        assertEquals(listOf(up("KeyA")), release(KeyEvent.KEYCODE_A, 30, KeyEvent.META_CAPS_LOCK_ON))
        assertEquals(listOf(mask(0), down("KeyA")), press(KeyEvent.KEYCODE_A, 30, 0))
    }

    @Test
    fun theReleaseMatchesWhenTheLayoutChangedInBetween() {
        assertEquals(listOf(down("KeyQ")), press(KeyEvent.KEYCODE_Q, 16))
        assertEquals(listOf(up("KeyQ")), release(KeyEvent.KEYCODE_A, 16))
    }

    @Test
    fun keysOfTheSystemAreNotTaken() {
        assertNull(press(KeyEvent.KEYCODE_BACK, 0))
        assertNull(release(KeyEvent.KEYCODE_BACK, 0))
    }

    @Test
    fun localShortcutsNeedAllThreeAndNoMeta() {
        val three = CTRL or ALT or SHIFT
        assertEquals(LocalShortcut.MOUSE_LOCK, LocalShortcut.match(KeyEvent.KEYCODE_Z, three))
        assertEquals(LocalShortcut.LEAVE, LocalShortcut.match(KeyEvent.KEYCODE_Q, three))
        assertNull(LocalShortcut.match(KeyEvent.KEYCODE_Z, CTRL or ALT))
        assertNull(LocalShortcut.match(KeyEvent.KEYCODE_Z, three or META))
        assertNull(LocalShortcut.match(KeyEvent.KEYCODE_B, three))
        assertEquals("Ctrl+Alt+Shift+Z", LocalShortcut.MOUSE_LOCK.label)
    }

    @Test
    fun aRemoteShortcutPressesInOrderAndReleasesInReverse() {
        val altTab = RemoteShortcut.find("windows", RemoteShortcut.Meaning.SWITCH_WINDOW)!!
        assertEquals(
            listOf(mask(4), down("AltLeft"), down("Tab"), up("Tab"), mask(0), up("AltLeft")),
            altTab.ops()
        )
    }

    @Test
    fun everyRemoteShortcutEndsWithNothingHeld() {
        for (platform in listOf("windows", "macos", "linux")) {
            val shortcuts = RemoteShortcut.forHost(platform)
            assertTrue(platform, shortcuts.isNotEmpty())
            for (shortcut in shortcuts) {
                val open = HashSet<String>()
                var mods = 0
                for (op in shortcut.ops()) when (op) {
                    is HardwareKeyboard.Op.Mask -> mods = op.mods
                    is HardwareKeyboard.Op.Key -> if (op.down) open.add(op.code) else open.remove(op.code)
                }
                assertTrue("$platform ${shortcut.label}", open.isEmpty())
                assertEquals("$platform ${shortcut.label}", 0, mods)
            }
        }
        assertTrue(RemoteShortcut.forHost(null).isEmpty())
    }

    private companion object {
        const val CTRL = KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON
        const val SHIFT = KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON
        const val ALT = KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON
        const val META = KeyEvent.META_META_ON or KeyEvent.META_META_LEFT_ON
    }
}
