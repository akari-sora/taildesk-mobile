// SPDX-License-Identifier: AGPL-3.0-only

package com.taildesk.mobile

/**
 * 「電腦鍵盤」那一頁的排法：美式鍵盤的位置。送的是按鍵的位置（W3C code），電腦用自己的配置決定出什麼字。
 *
 * 三種形狀，因為外螢幕、內螢幕和直橫差很多：
 * - [Form.FULL]：寬又高（摺疊機的內螢幕、平板），六列都在。
 * - [Form.SHORT]：寬但矮（橫放的手機），少一列，功能鍵和數字用 Fn 換。
 * - [Form.NARROW]：窄（直放的手機），一列 11 個鍵才按得準（F1 到 F12 那一列是 12 個），符號和導覽鍵另外排，也用 Fn 換。
 */
object ComputerKeys {
    enum class Form { FULL, SHORT, NARROW }

    /** @property units 寬度，一個字母鍵是 1。同一列照比例分 */
    class Key(val code: String, val units: Float = 1f) {
        val modifier: StickyModifiers.Modifier? = StickyModifiers.Modifier.entries.firstOrNull { it.code == code }

        /** 切換功能鍵，不送給電腦 */
        val isFn: Boolean get() = code == FN

        /** 跟實體鍵盤一樣，按住就連發；Enter 除外，免得一直送出表單 */
        val repeats: Boolean get() = modifier == null && !isFn && code !in ONCE
    }

    const val FN = "Fn"
    private val ONCE = setOf("Enter", "CapsLock", "Escape", "PrintScreen", "Insert")

    fun formFor(widthDp: Int, heightDp: Int): Form = when {
        widthDp < NARROW_BELOW_DP -> Form.NARROW
        heightDp < SHORT_BELOW_DP -> Form.SHORT
        else -> Form.FULL
    }

    private const val NARROW_BELOW_DP = 560
    private const val SHORT_BELOW_DP = 480

    private fun keys(vararg codes: String) = codes.map { Key(it) }
    private fun letters(text: String) = text.map { Key("Key$it") }
    private val digits = "1234567890".map { Key("Digit$it") }
    private val function = (1..12).map { Key("F$it") }

    fun rows(form: Form, fn: Boolean = false): List<List<Key>> = if (form == Form.NARROW) narrow(fn) else wide(form, fn)

    /** 每一列 15 個單位，跟實體鍵盤一樣 */
    private fun wide(form: Form, fn: Boolean): List<List<Key>> {
        val numbers = digits + keys("Minus", "Equal") + Key("Backspace", 2f)
        val functions = function + keys("PrintScreen", "Delete")
        val short = form == Form.SHORT
        val top = when {
            !short -> listOf(keys("Escape") + functions, keys("Backquote") + numbers)
            fn -> listOf(keys("Backquote") + functions)
            else -> listOf(keys("Escape") + numbers)
        }
        return top + listOf(
            listOf(Key("Tab", 1.5f)) + letters("QWERTYUIOP") + keys("BracketLeft", "BracketRight") + Key("Backslash", 1.5f),
            listOf(Key("CapsLock", 1.75f)) + letters("ASDFGHJKL") + keys("Semicolon", "Quote") + Key("Enter", 2.25f),
            listOf(Key("ShiftLeft", 2f)) + letters("ZXCVBNM") + keys("Comma", "Period", "Slash", "ArrowUp", "Insert", "PageUp"),
            listOf(Key("ControlLeft", 1.5f), Key("MetaLeft", 1.25f), Key("AltLeft", 1.25f)) +
                (if (short) listOf(Key(FN), Key("Space", 4f)) else listOf(Key("Space", 5f))) +
                keys("Home", "End", "ArrowLeft", "ArrowDown", "ArrowRight", "PageDown")
        )
    }

    private fun narrow(fn: Boolean): List<List<Key>> = listOf(
        if (fn) function else keys(
            "Escape", "Backquote", "Minus", "Equal", "BracketLeft", "BracketRight", "Backslash", "Semicolon", "Quote",
            "Slash", "Delete"
        ),
        if (fn) keys("Home", "End", "PageUp", "PageDown", "Insert", "PrintScreen", "CapsLock") else digits + Key("Backspace"),
        keys("Tab") + letters("QWERTYUIOP"),
        letters("ASDFGHJKL") + Key("Enter", 2f),
        listOf(Key("ShiftLeft", 2f)) + letters("ZXCVBNM") + keys("Comma", "Period"),
        keys("ControlLeft", "MetaLeft", "AltLeft", FN) + Key("Space", 3f) + keys("ArrowLeft", "ArrowUp", "ArrowDown", "ArrowRight")
    )
}
