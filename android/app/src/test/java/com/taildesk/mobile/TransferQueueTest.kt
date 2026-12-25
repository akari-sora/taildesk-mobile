package com.taildesk.mobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TransferQueueTest {
    private val queue = TransferQueue(parallel = 2)

    private fun send(vararg names: String, to: SendTo = SendTo.DOWNLOADS) = queue.add(
        true, "https://mac.tail.ts.net", "Mac", names.map { TransferQueue.New(it, 100, "content://$it") }, to
    ).map { it.id }

    private fun receive(vararg names: String) = queue.add(
        false, "https://mac.tail.ts.net", "Mac", names.map { TransferQueue.New(it, 100, "token-$it") }
    ).map { it.id }

    private fun state(id: Int) = queue.get(id)?.state

    @Test
    fun `two of each direction at a time, in the order they were added`() {
        val out = send("a", "b", "c")
        val inbound = receive("x", "y", "z")
        assertEquals(out[0], queue.takeNext(true)?.id)
        assertEquals(out[1], queue.takeNext(true)?.id)
        assertNull(queue.takeNext(true))
        // 往上送的佔滿了，不擋要收的
        assertEquals(inbound[0], queue.takeNext(false)?.id)
        queue.finished(out[0], "/Downloads/a")
        assertEquals(out[2], queue.takeNext(true)?.id)
        assertNull(queue.takeNext(true))
    }

    @Test
    fun `progress counts only while it runs`() {
        val (id) = send("a")
        queue.progress(id, 10, 0)
        assertEquals(0, queue.get(id)!!.done)
        queue.takeNext(true)
        queue.progress(id, 0, 1000, size = 400)
        queue.progress(id, 100, 2000)
        val item = queue.get(id)!!
        assertEquals(250, item.permille)
        assertEquals(100, item.bytesPerSecond)
        assertEquals(3, item.secondsLeft)
        queue.finished(id, "/Downloads/a")
        queue.progress(id, 5, 3000)
        assertEquals(TransferState.DONE, state(id))
        assertEquals(100, queue.get(id)!!.done)
        assertFalse(queue.isActive)
    }

    @Test
    fun `an unknown size has no percentage and no time left`() {
        queue.add(true, "a", "b", listOf(TransferQueue.New("live", -1, "s")), SendTo.DESKTOP)
        val id = queue.takeNext(true)!!.id
        queue.progress(id, 0, 0)
        queue.progress(id, 5000, 1000)
        assertEquals(-1, queue.get(id)!!.permille)
        assertEquals(-1, queue.get(id)!!.secondsLeft)
        // 傳完就知道多大了
        queue.finished(id, null)
        assertEquals(5000, queue.get(id)!!.size)
    }

    @Test
    fun `cancelling tells whether a connection has to be cut, and late results do not count`() {
        val (a, b) = send("a", "b")
        queue.takeNext(true)
        assertTrue(queue.cancel(a))
        assertFalse(queue.cancel(b))
        assertFalse("already over", queue.cancel(a))
        queue.finished(a, "/Downloads/a")
        queue.failed(a, TransferFailure.NETWORK)
        assertEquals(TransferState.CANCELLED, state(a))
        assertNull(queue.takeNext(true))
    }

    @Test
    fun `a retry gets a new number, so the old attempt cannot touch it`() {
        val (a) = send("a")
        queue.takeNext(true)
        assertNull("still running", queue.retry(a))
        queue.cancel(a)
        val again = queue.retry(a)!!
        assertNull(queue.get(a))
        assertEquals(again.id, queue.takeNext(true)?.id)
        // 上一次的執行緒這時才收尾
        queue.failed(a, TransferFailure.NETWORK)
        assertEquals(TransferState.RUNNING, state(again.id))
        queue.failed(again.id, TransferFailure.REFUSED, "disk full")
        assertEquals("disk full", queue.get(again.id)!!.detail)
        assertEquals("", queue.retry(again.id)!!.detail)
    }

    @Test
    fun `the clipboard gets the batch once all of it is over`() {
        val (a, b, c) = send("a", "b", "c", to = SendTo.CLIPBOARD)
        val batch = queue.get(a)!!.batch
        queue.takeNext(true)
        queue.takeNext(true)
        queue.finished(a, "tr-1/a")
        assertNull(queue.clipboardPaths(batch))
        queue.failed(b, TransferFailure.NETWORK)
        assertNull("c still waits", queue.clipboardPaths(batch))
        queue.cancel(c)
        assertEquals(listOf("tr-1/a"), queue.clipboardPaths(batch))
        // 失敗的重試成功後，連同之前的再放一次
        val again = queue.retry(b)!!
        assertNull(queue.clipboardPaths(batch))
        queue.takeNext(true)
        queue.finished(again.id, "tr-1/b")
        assertEquals(listOf("tr-1/a", "tr-1/b"), queue.clipboardPaths(batch))
        queue.clipboardFailed(batch, "no clipboard")
        assertEquals(listOf(TransferState.FAILED, TransferState.FAILED), listOf(state(a), state(again.id)))
        assertNull(queue.clipboardPaths(batch))
    }

    @Test
    fun `other destinations never go to the clipboard`() {
        val (a) = send("a")
        queue.takeNext(true)
        queue.finished(a, "/Downloads/a")
        assertNull(queue.clipboardPaths(queue.get(a)!!.batch))
    }

    @Test
    fun `clearing keeps what is not over`() {
        val (a, b, c) = send("a", "b", "c")
        queue.takeNext(true)
        queue.takeNext(true)
        queue.finished(a, null)
        queue.clearOver()
        assertNull(queue.get(a))
        assertNotNull(queue.get(b))
        assertNotNull(queue.get(c))
    }

    @Test
    fun `clearing does not lose files that still have to go to the clipboard`() {
        val (a, b, c) = send("a", "b", "c", to = SendTo.CLIPBOARD)
        val batch = queue.get(a)!!.batch
        queue.takeNext(true)
        queue.takeNext(true)
        queue.finished(a, "tr-1/a")
        queue.failed(b, TransferFailure.NETWORK)
        queue.clearOver()
        assertNull("a failed one can go", queue.get(b))
        queue.takeNext(true)
        queue.finished(c, "tr-1/c")
        assertEquals(listOf("tr-1/a", "tr-1/c"), queue.clipboardPaths(batch))
        queue.clearOver()
        assertTrue(queue.all().isEmpty())
    }

    @Test
    fun `a round begins when everything before it is over`() {
        val (a, b) = send("a", "b")
        queue.takeNext(true)
        queue.takeNext(true)
        queue.finished(a, null)
        val (c) = receive("c")
        assertEquals("b still runs", listOf(a, b, c), queue.round().map { it.id })
        queue.failed(b, TransferFailure.NETWORK)
        queue.takeNext(false)
        queue.finished(c, null)
        assertEquals("the result shows all three", 3, queue.round().size)
        val (d) = send("d")
        assertEquals(listOf(d), queue.round().map { it.id })
        queue.cancel(d)
        val again = queue.retry(b)!!
        assertEquals("a retry begins one, too", listOf(again.id), queue.round().map { it.id })
        assertEquals(4, queue.all().size)
    }

    @Test
    fun `without a token nothing else for that computer is tried`() {
        val (a, b) = send("a", "b")
        val (other) = queue.add(true, "https://pc.tail.ts.net", "PC", listOf(TransferQueue.New("x", 1, "content://x"))).map { it.id }
        queue.takeNext(true)
        queue.failWaiting("https://mac.tail.ts.net", TransferFailure.NEEDS_TOKEN)
        assertEquals(TransferState.RUNNING, state(a))
        assertEquals(TransferFailure.NEEDS_TOKEN, queue.get(b)?.failure)
        assertEquals(TransferState.WAITING, state(other))
    }

    @Test
    fun `the summary leaves cancelled ones out`() {
        val (a, b, c, d) = send("a", "b", "c", "d")
        queue.takeNext(true)
        queue.takeNext(true)
        queue.finished(a, null)
        queue.cancel(d)
        queue.progress(b, 50, 0)
        var summary = TransferSummary(queue.all())
        assertEquals(listOf(3, 1, 2, 0), listOf(summary.total, summary.done, summary.running, summary.failed))
        assertEquals("b is half done, c has not begun", 250, summary.permille)
        queue.failed(b, TransferFailure.NETWORK)
        queue.takeNext(true)
        queue.failed(c, TransferFailure.NETWORK)
        summary = TransferSummary(queue.all())
        assertEquals(listOf(0, 2, -1), listOf(summary.running, summary.failed, summary.permille))
    }

    @Test
    fun `speed is the average of the last seconds`() {
        val meter = SpeedMeter(windowMs = 3000)
        assertEquals(0, meter.add(0, 0))
        assertEquals("too short to tell", 0, meter.add(100, 50_000))
        assertEquals(100_000, meter.add(1000, 100_000))
        // 停下來之後慢慢掉到 0，不會一直顯示之前的速度
        for (t in 2..5) meter.add(t * 1000L, 100_000)
        assertEquals(0, meter.add(6000, 100_000))
    }

    @Test
    fun `nothing private ends up in a log line`() {
        val (a) = send("secret.txt")
        val shown = queue.get(a).toString()
        for (word in listOf("secret", "mac", "Mac", "content")) assertFalse(shown, word in shown)
    }

    @Test
    fun `file names from the computer are made harmless`() {
        assertEquals("passwd", FileNames.safe("../../etc/passwd"))
        assertEquals("a.txt", FileNames.safe("C:\\Users\\me\\a.txt"))
        assertEquals("報告 1.pdf", FileNames.safe(" 報告 1.pdf\n"))
        assertEquals("ab.txt", FileNames.safe("a:b?.txt"))
        assertEquals("evilgpj.exe", FileNames.safe("evil\u202Egpj.exe"))
        assertEquals("nomedia", FileNames.safe(".nomedia"))
        for (empty in listOf("", "..", "/", "\u0000", " . ")) assertEquals("file", FileNames.safe(empty))
        assertEquals(120, FileNames.safe("a".repeat(300) + ".jpeg").length)
        // 檔案系統算的是位元組，最多 255
        for (name in listOf("字".repeat(300) + ".jpeg", "字".repeat(100), "x" + "😀".repeat(100), "é".repeat(119) + ".x")) {
            val short = FileNames.safe(name)
            assertTrue(short, short.toByteArray().size <= 200)
            assertEquals(name.substringAfterLast('.', ""), short.substringAfterLast('.', ""))
            // 不要從表情符號的中間切開
            assertFalse(short.last().isHighSurrogate())
        }
    }

    @Test
    fun `a second file of the same name gets a number`() {
        val taken = setOf("a.txt", "a (1).txt", "README", ".x")
        assertEquals("b.txt", FileNames.unique("b.txt") { it in taken })
        assertEquals("a (2).txt", FileNames.unique("a.txt") { it in taken })
        assertEquals("README (1)", FileNames.unique("README") { it in taken })
    }
}
