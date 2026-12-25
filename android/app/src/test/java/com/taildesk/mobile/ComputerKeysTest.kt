package com.taildesk.mobile

import com.taildesk.mobile.ComputerKeys.Form
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ComputerKeysTest {
    private fun codes(form: Form, fn: Boolean = false) = ComputerKeys.rows(form, fn).flatten().map { it.code }

    /** 切換 Fn 之後看得到的也算 */
    private fun reachable(form: Form) = (codes(form) + codes(form, fn = true)).toSet()

    @Test
    fun `every form reaches the same keys`() {
        val full = reachable(Form.FULL)
        for (code in ('A'..'Z').map { "Key$it" } + (0..9).map { "Digit$it" } + (1..12).map { "F$it" } + listOf(
            "ControlLeft", "MetaLeft", "AltLeft", "ShiftLeft", "Escape", "Tab", "Enter", "Backspace", "Delete", "Space", "CapsLock",
            "ArrowLeft", "ArrowRight", "ArrowUp", "ArrowDown", "Home", "End", "PageUp", "PageDown", "PrintScreen", "Insert"
        )) assertTrue(code, code in full)
        for (form in listOf(Form.SHORT, Form.NARROW)) assertEquals(form.name, full, reachable(form) - ComputerKeys.FN)
    }

    @Test
    fun `no key twice, and every key has a name`() {
        for (form in Form.entries) for (fn in listOf(false, true)) {
            val shown = codes(form, fn)
            assertEquals("$form $fn", shown.size, shown.toSet().size)
            for (code in shown - ComputerKeys.FN) assertTrue(code, KeyNames.isKnown(code))
        }
    }

    @Test
    fun `wide rows line up, narrow ones keep the keys big enough`() {
        for (form in listOf(Form.FULL, Form.SHORT)) for (fn in listOf(false, true)) {
            for (row in ComputerKeys.rows(form, fn)) assertEquals(15f, row.map { it.units }.sum(), 0.001f)
        }
        for (fn in listOf(false, true)) for (row in ComputerKeys.rows(Form.NARROW, fn)) {
            assertTrue(row.map { it.units }.sum() <= 12f)
        }
        assertEquals("one row less", ComputerKeys.rows(Form.FULL).size - 1, ComputerKeys.rows(Form.SHORT).size)
    }

    @Test
    fun `up sits above down`() {
        for (form in listOf(Form.FULL, Form.SHORT)) {
            val rows = ComputerKeys.rows(form)
            fun left(code: String): Float {
                val row = rows.first { row -> row.any { it.code == code } }
                return row.takeWhile { it.code != code }.map { it.units }.sum()
            }
            assertEquals(left("ArrowDown"), left("ArrowUp"), 0.001f)
        }
    }

    @Test
    fun `the form follows the screen`() {
        // SM-F9660：外螢幕直放、橫放，內螢幕
        assertEquals(Form.NARROW, ComputerKeys.formFor(411, 960))
        assertEquals(Form.SHORT, ComputerKeys.formFor(960, 411))
        assertEquals(Form.FULL, ComputerKeys.formFor(832, 750))
        // 分割畫面又窄又矮：還是要按得準
        assertEquals(Form.NARROW, ComputerKeys.formFor(400, 400))
    }

    @Test
    fun `enter and modifiers do not repeat`() {
        val keys = ComputerKeys.rows(Form.SHORT).flatten().associateBy { it.code }
        for (code in listOf("Enter", "Escape", "ShiftLeft", "CapsLock", ComputerKeys.FN)) assertEquals(code, false, keys[code]!!.repeats)
        for (code in listOf("KeyA", "Backspace", "ArrowLeft", "Space")) assertEquals(code, true, keys[code]!!.repeats)
    }

    @Test
    fun `labels change with shift and with the computer`() {
        assertEquals("1", KeyNames.plain("Digit1"))
        assertEquals("!", KeyNames.plain("Digit1", shifted = true))
        assertEquals(")", KeyNames.plain("Digit0", shifted = true))
        assertEquals("?", KeyNames.plain("Slash", shifted = true))
        assertEquals("A", KeyNames.plain("KeyA", shifted = true))
        assertEquals("⌃ ⇧ K", KeyNames.label("macos", listOf("ControlLeft", "ShiftLeft", "KeyK")))
        assertEquals("Ctrl + Win + F5", KeyNames.label("windows", listOf("ControlLeft", "MetaLeft", "F5")))
        assertNotNull(KeyNames.plain("F24"))
        for (bad in listOf("F25", "KeyAB", "Digit10", "", "Fn")) assertEquals(bad, false, KeyNames.isKnown(bad))
    }
}
