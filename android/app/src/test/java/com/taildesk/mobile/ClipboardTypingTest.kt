package com.taildesk.mobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [ClipboardTyping] 的 JVM 單元測試。
 * 打得出去的定義要和原生 tr-input 的 us_key_for_char 一致。
 */
class ClipboardTypingTest {
    @Test
    fun emptyClipboardPlansNothing() {
        assertTrue(ClipboardTyping.plan(null).isEmpty)
        assertTrue(ClipboardTyping.plan("").isEmpty)
        // 只有換行：結尾換行去掉之後就沒東西了
        assertTrue(ClipboardTyping.plan("\n\n").isEmpty)
        assertTrue(ClipboardTyping.plan("\u0000").isEmpty)
    }

    @Test
    fun asciiPasswordIsFullyTypeable() {
        val plan = ClipboardTyping.plan("P@ss w0rd!#$%^&*()_+-=[]{}|;':\",./<>?`~\\")
        assertEquals(plan.text.length, plan.typeable)
        assertEquals(0, plan.untypeable)
        assertEquals(0, plan.truncated)
    }

    @Test
    fun nonAsciiCountsAsUntypeable() {
        val plan = ClipboardTyping.plan("ab測試c😀")
        assertEquals(3, plan.typeable)
        // 測、試、😀 各算一個字元（code point），和原生數 char 的方式一致
        assertEquals(3, plan.untypeable)
    }

    @Test
    fun newlinesAreNormalizedAndTrailingOnesDropped() {
        val plan = ClipboardTyping.plan("line1\r\nline2\rline3\n\n")
        assertEquals("line1\nline2\nline3", plan.text)
        // 中間的換行打得出去（Enter）
        assertEquals(plan.text.length, plan.typeable)
    }

    @Test
    fun tabsAreTypeableAndNulIsRemoved() {
        val plan = ClipboardTyping.plan("a\tb\u0000c")
        assertEquals("a\tbc", plan.text)
        assertEquals(4, plan.typeable)
    }

    @Test
    fun longClipboardIsTruncatedWithACount() {
        val plan = ClipboardTyping.plan("a".repeat(ClipboardTyping.MAX_CHARS + 10))
        assertEquals(ClipboardTyping.MAX_CHARS, plan.typeable)
        assertEquals(10, plan.truncated)
        assertEquals(ClipboardTyping.MAX_CHARS, plan.text.length)
    }

    @Test
    fun pastingKeepsChineseAndMayBeLonger() {
        val plan = ClipboardTyping.plan("hello 你好\r\n", ClipboardTyping.PASTE_MAX_CHARS)
        assertEquals("hello 你好", plan.text)
        val long = ClipboardTyping.plan("字".repeat(ClipboardTyping.PASTE_MAX_CHARS + 3), ClipboardTyping.PASTE_MAX_CHARS)
        assertEquals(ClipboardTyping.PASTE_MAX_CHARS, long.text.length)
        assertEquals(3, long.truncated)
    }
}
