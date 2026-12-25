package com.taildesk.mobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class KeyRepeatTest {
    /** 假的時鐘：[pass] 讓時間過去，照順序執行到期的 */
    private val waiting = ArrayList<Pair<Long, Runnable>>()
    private var now = 0L
    private val sent = ArrayList<Boolean>()
    private var onSend: () -> Unit = {}

    private fun key(atOnce: Boolean) = KeyRepeat(
        atOnce, { run, delay -> waiting += now + delay to run }, { run -> waiting.removeAll { it.second === run } }
    ) {
        sent += it
        onSend()
    }

    private fun pass(ms: Long) {
        val end = now + ms
        while (true) {
            val next = waiting.filter { it.first <= end }.minByOrNull { it.first } ?: break
            waiting.remove(next)
            now = next.first
            next.second.run()
        }
        now = end
    }

    @Test
    fun `at once, like a real key`() {
        val key = key(atOnce = true)
        key.down()
        assertEquals(listOf(false), sent)
        pass(SpecialKeys.REPEAT_INITIAL_DELAY_MS + 2 * SpecialKeys.REPEAT_INTERVAL_MS)
        assertEquals(listOf(false, true, true, true), sent)
        key.up()
        pass(10_000)
        assertEquals("nothing after the finger is up", 4, sent.size)
    }

    @Test
    fun `in a row that scrolls, only a tap or a long press counts`() {
        val key = key(atOnce = false)
        key.down()
        assertTrue(sent.isEmpty())
        key.up()
        assertEquals(listOf(false), sent)
        key.down()
        key.stop() // 開始捲動了
        key.up()
        assertEquals(1, sent.size)
        key.down()
        pass(SpecialKeys.REPEAT_INITIAL_DELAY_MS + SpecialKeys.REPEAT_INTERVAL_MS)
        key.up()
        assertEquals("long press: once, then repeats, and no tap at the end", listOf(false, false, true), sent)
    }

    @Test
    fun `stopping while it sends ends the repeats for good`() {
        for (atOnce in listOf(true, false)) {
            sent.clear()
            val key = key(atOnce)
            // 錄快捷鍵時，按下那一下就會喊停；放開之前按了很久
            onSend = { key.stop() }
            key.down()
            pass(60_000)
            assertEquals(1, sent.size)
            key.up()
            key.stop()
            pass(60_000)
            assertEquals("atOnce=$atOnce", 1, sent.size)
            assertTrue(waiting.isEmpty())
        }
    }
}
