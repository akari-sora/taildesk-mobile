package com.taildesk.mobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StickyModifiersTest {
    private fun key(code: String, down: Boolean): StickyModifiers.Op = StickyModifiers.Op.Key(code, down)
    private fun mask(mods: Int): StickyModifiers.Op = StickyModifiers.Op.Mask(mods)

    @Test
    fun bitsMatchTheNativeModifierMask() {
        assertEquals(NativeBridge.MOD_SHIFT, StickyModifiers.Modifier.SHIFT.bit)
        assertEquals(NativeBridge.MOD_CTRL, StickyModifiers.Modifier.CTRL.bit)
        assertEquals(NativeBridge.MOD_ALT, StickyModifiers.Modifier.ALT.bit)
        assertEquals(NativeBridge.MOD_META, StickyModifiers.Modifier.META.bit)
    }

    @Test
    fun nothingIsHeldAtFirst() {
        val sticky = StickyModifiers()
        assertFalse(sticky.anyHeld)
        assertEquals(0, sticky.mask)
        assertTrue(sticky.releaseAll().isEmpty())
    }

    @Test
    fun tapHoldsTheModifierAndSetsTheMaskFirst() {
        val sticky = StickyModifiers()
        val ops = sticky.toggle(StickyModifiers.Modifier.CTRL)
        assertEquals(listOf(mask(2), key("ControlLeft", true)), ops)
        assertTrue(sticky.isHeld(StickyModifiers.Modifier.CTRL))
        assertFalse(sticky.isHeld(StickyModifiers.Modifier.ALT))
        assertEquals(2, sticky.mask)
    }

    @Test
    fun secondTapReleasesOnlyThatModifier() {
        val sticky = StickyModifiers()
        sticky.toggle(StickyModifiers.Modifier.CTRL)
        sticky.toggle(StickyModifiers.Modifier.SHIFT)
        val ops = sticky.toggle(StickyModifiers.Modifier.CTRL)
        assertEquals(listOf(mask(1), key("ControlLeft", false)), ops)
        assertFalse(sticky.isHeld(StickyModifiers.Modifier.CTRL))
        assertTrue(sticky.isHeld(StickyModifiers.Modifier.SHIFT))
    }

    @Test
    fun releaseAllLetsGoOfEveryHeldModifierOnce() {
        val sticky = StickyModifiers()
        sticky.toggle(StickyModifiers.Modifier.ALT)
        sticky.toggle(StickyModifiers.Modifier.CTRL)
        val ops = sticky.releaseAll()
        assertEquals(listOf(mask(0), key("ControlLeft", false), key("AltLeft", false)), ops)
        assertFalse(sticky.anyHeld)
        assertTrue(sticky.releaseAll().isEmpty())
    }

    @Test
    fun allFourCombineIntoOneMask() {
        val sticky = StickyModifiers()
        for (modifier in StickyModifiers.Modifier.values()) sticky.toggle(modifier)
        assertEquals(15, sticky.mask)
        assertEquals(5, sticky.releaseAll().size)
    }

    @Test
    fun forgetClearsWithoutSendingAnything() {
        val sticky = StickyModifiers()
        sticky.toggle(StickyModifiers.Modifier.META)
        sticky.forget()
        assertFalse(sticky.anyHeld)
        assertTrue(sticky.releaseAll().isEmpty())
        // 之後再點一下是重新按住，不是放開
        assertEquals(listOf(mask(8), key("MetaLeft", true)), sticky.toggle(StickyModifiers.Modifier.META))
    }

    @Test
    fun specialKeyRowHasTheModifiersAndFunctionKeys() {
        val row = SpecialKeys.ROW
        assertEquals(29, row.size)
        // Enter、Backspace 和修飾鍵排在最前面，不用捲動就按得到
        assertEquals(
            listOf("Enter", "Backspace", "Escape", "Tab", "ControlLeft", "AltLeft", "ShiftLeft", "MetaLeft"),
            SpecialKeys.PRIMARY_ROW.map { it.code }
        )
        assertEquals("ArrowLeft", SpecialKeys.SECONDARY_ROW.first().code)
        assertEquals("⌘", SpecialKeys.metaLabel("macos"))
        assertEquals("Win", SpecialKeys.metaLabel("Windows"))
        assertEquals("Meta", SpecialKeys.metaLabel(null))
        assertEquals("F12", row.last().code)
        assertEquals(4, row.count { it.modifier != null })
        for (item in row) {
            val modifier = item.modifier
            if (modifier != null) assertEquals(modifier.code, item.code)
        }
        assertEquals(row.size, row.map { it.code }.toSet().size)
    }

    @Test
    fun singleCharactersMapToKeyCodes() {
        assertEquals("KeyC", SpecialKeys.codeForChar('c'))
        assertEquals("KeyZ", SpecialKeys.codeForChar('Z'))
        assertEquals("Digit7", SpecialKeys.codeForChar('7'))
        assertEquals("Space", SpecialKeys.codeForChar(' '))
        assertNull(SpecialKeys.codeForChar('é'))
        assertNull(SpecialKeys.codeForChar('中'))
        assertNull(SpecialKeys.codeForChar('-'))
    }

    // ---- 一指按著、另一指按別的鍵 ----

    @Test
    fun aFingerOnShiftKeepsItForSeveralKeys() {
        val sticky = StickyModifiers()
        val shift = StickyModifiers.Modifier.SHIFT
        assertEquals(listOf(mask(1), key(shift.code, true)), sticky.press(shift))
        assertEquals(emptyList<StickyModifiers.Op>(), sticky.press(shift))
        repeat(2) { assertEquals(emptyList<StickyModifiers.Op>(), sticky.afterKey()) }
        assertTrue(sticky.isHeld(shift))
        assertEquals(listOf(mask(0), key(shift.code, false)), sticky.lift(shift))
        assertFalse(sticky.anyHeld)
    }

    @Test
    fun aTapWithoutAnotherKeySticksUntilTheNextKey() {
        val sticky = StickyModifiers()
        val ctrl = StickyModifiers.Modifier.CTRL
        sticky.press(ctrl)
        assertEquals(emptyList<StickyModifiers.Op>(), sticky.lift(ctrl))
        assertTrue(sticky.isHeld(ctrl))
        assertEquals(listOf(mask(0), key(ctrl.code, false)), sticky.afterKey())
        // 再點一次已經黏著的：放開
        sticky.press(ctrl)
        sticky.lift(ctrl)
        assertEquals(emptyList<StickyModifiers.Op>(), sticky.press(ctrl))
        assertEquals(listOf(mask(0), key(ctrl.code, false)), sticky.lift(ctrl))
    }

    @Test
    fun aStickyOneGoesWhileTheFingerKeepsTheOther() {
        val sticky = StickyModifiers()
        val ctrl = StickyModifiers.Modifier.CTRL
        val shift = StickyModifiers.Modifier.SHIFT
        sticky.toggle(ctrl)
        sticky.press(shift)
        assertEquals(3, sticky.mask)
        assertEquals(listOf(mask(1), key(ctrl.code, false)), sticky.afterKey())
        assertEquals(listOf(mask(0), key(shift.code, false)), sticky.lift(shift))
    }

    @Test
    fun aTouchTheSystemTookAwayLeavesNothingHeld() {
        val sticky = StickyModifiers()
        val meta = StickyModifiers.Modifier.META
        sticky.press(meta)
        assertEquals(listOf(mask(0), key(meta.code, false)), sticky.lift(meta, cancelled = true))
        // 全部放開之後手指才抬起來：不能又送一次
        sticky.press(meta)
        assertEquals(listOf(mask(0), key(meta.code, false)), sticky.releaseAll())
        assertEquals(emptyList<StickyModifiers.Op>(), sticky.lift(meta))
    }

    @Test
    fun textInputModeFromId() {
        assertEquals(TextInputMode.TEXT, TextInputMode.fromId("text"))
        assertEquals(TextInputMode.KEYS, TextInputMode.fromId("keys"))
        // 沒選過或認不得回 null，代表依主機平台決定
        assertNull(TextInputMode.fromId(null))
        assertNull(TextInputMode.fromId("auto"))
        assertEquals(0, TextInputMode.TEXT.nativeValue)
        assertEquals(1, TextInputMode.KEYS.nativeValue)
    }

    @Test
    fun pointerSpeedFallsBackToNormal() {
        assertEquals(PointerSpeed.SLOW, PointerSpeed.fromId("slow"))
        assertEquals(PointerSpeed.FAST, PointerSpeed.fromId("fast"))
        assertEquals(PointerSpeed.NORMAL, PointerSpeed.fromId(null))
        assertEquals(PointerSpeed.NORMAL, PointerSpeed.fromId("warp"))
        assertEquals(0.7f, PointerSpeed.SLOW.multiplier, 0f)
        assertEquals(1.4f, PointerSpeed.FAST.multiplier, 0f)
    }

    @Test
    fun demoStatesParseFromTheIntentExtra() {
        assertEquals(DemoState.KEYS, DemoState.fromId("keys"))
        assertEquals(DemoState.RECONNECTING, DemoState.fromId(" Reconnecting "))
        assertNull(DemoState.fromId(null))
        assertNull(DemoState.fromId("video"))
        assertTrue(DemoState.SESSION.showsSession)
        assertFalse(DemoState.ERROR.showsSession)
        assertFalse(DemoState.SETTINGS.showsSession)
        assertEquals(DemoState.COMPUTER_KEYS, DemoState.fromId("computer-keys"))
        assertTrue(DemoState.SHORTCUTS.showsSession)
        assertEquals(11, DemoState.values().size)
        assertEquals(DemoState.COMPUTERS, DemoState.fromId("computers"))
        assertFalse(DemoState.COMPUTERS.showsSession)
    }
}
