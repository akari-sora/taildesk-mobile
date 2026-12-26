package com.taildesk.mobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit

class HostProberTest {
    /** 時間由測試往前撥；探測當場跑完，像真的池子一樣關了就不收工作 */
    private class Time : HostProber.Later {
        private class Job(val at: Long, val block: () -> Unit)

        var now = 0L
        private val jobs = ArrayList<Job>()
        val waiting get() = jobs.size
        override fun now() = now
        override fun post(delayMs: Long, block: () -> Unit): () -> Unit {
            val job = Job(now + delayMs, block)
            jobs += job
            return { jobs -= job }
        }

        fun pass(ms: Long) {
            val end = now + ms
            while (true) {
                val next = jobs.filter { it.at <= end }.minByOrNull { it.at } ?: break
                jobs -= next
                now = maxOf(now, next.at)
                next.block()
            }
            now = end
        }
    }

    private class Inline : AbstractExecutorService() {
        private var stopped = false
        var busy = false
        private val queue = ArrayDeque<Runnable>()

        override fun execute(command: Runnable) {
            if (stopped) throw RejectedExecutionException()
            if (busy) queue.addLast(command) else command.run()
        }

        fun drain() {
            busy = false
            while (queue.isNotEmpty()) queue.removeFirst().run()
        }

        override fun shutdown() { stopped = true }
        override fun shutdownNow(): List<Runnable> = emptyList<Runnable>().also { stopped = true }
        override fun isShutdown() = stopped
        override fun isTerminated() = stopped
        override fun awaitTermination(timeout: Long, unit: TimeUnit) = true
    }

    private val time = Time()
    private val pool = Inline()
    private val online = mutableSetOf<String>()
    private val asked = ArrayList<String>()
    private val seen = ArrayList<Pair<String, Boolean>>()
    private var rounds = 0
    private val prober = HostProber(
        time,
        object : HostProber.Listener {
            override fun onProbed(address: String, result: Discovery.ProbeResult) {
                seen += address to result.online
            }

            override fun onRoundDone() {
                rounds += 1
            }
        },
        probe = { asked += it; Discovery.ProbeResult(online = it in online) },
        pool = pool
    )

    @Test
    fun everyComputerIsAskedOncePerRound() {
        online += "b"
        prober.probeAll(listOf("a", "b", "c"))
        time.pass(0)
        assertEquals(listOf("a" to false, "b" to true, "c" to false), seen)
        assertEquals(1, rounds)
    }

    @Test
    fun aNewRoundMakesLateAnswersWorthless() {
        prober.probeAll(listOf("a"))
        prober.probeAll(listOf("a", "b"))
        time.pass(0)
        assertEquals(listOf("a", "b"), seen.map { it.first })
        assertEquals(1, rounds)
    }

    @Test
    fun refreshingSkipsQueuedRequestsFromOlderRounds() {
        pool.busy = true
        prober.probeAll(listOf("a", "b"))
        prober.probeAll(listOf("b", "c"))
        pool.drain()
        time.pass(0)
        assertEquals(listOf("b", "c"), asked)
        assertEquals(listOf("b", "c"), seen.map { it.first })
        assertEquals(1, rounds)
    }

    @Test
    fun leavingTheListCancelsQueuedRoundAndWakeRequests() {
        pool.busy = true
        prober.probeAll(listOf("a", "b"))
        prober.watch("c") { throw AssertionError("ended while paused") }
        time.pass(HostProber.WATCH_EVERY_MS)
        prober.pause()
        pool.drain()
        time.pass(0)
        assertTrue(asked.isEmpty())
        assertTrue(seen.isEmpty())
        assertTrue(prober.isStale)
    }

    @Test
    fun theListIsAskedAgainOnlyAfterFifteenSeconds() {
        assertTrue(prober.isStale)
        prober.probeAll(listOf("a"))
        time.pass(14_999)
        assertFalse(prober.isStale)
        time.pass(1)
        assertTrue(prober.isStale)
    }

    @Test
    fun aWokenComputerIsAskedEveryFiveSecondsUntilItAnswers() {
        val ends = ArrayList<Boolean>()
        prober.watch("a") { ends += it }
        time.pass(4_999)
        assertEquals(0, asked.size)
        time.pass(10_001)
        assertEquals(3, asked.size)
        assertTrue(prober.isWatched("a"))
        online += "a"
        time.pass(5_000)
        assertEquals(listOf(true), ends)
        assertFalse(prober.isWatched("a"))
        time.pass(60_000)
        assertEquals(4, asked.size)
    }

    @Test
    fun aComputerThatStaysAsleepIsGivenUpAfterTwoMinutes() {
        val ends = ArrayList<Boolean>()
        prober.watch("a") { ends += it }
        time.pass(119_999)
        assertEquals(0, ends.size)
        time.pass(5_000)
        assertEquals(listOf(false), ends)
        assertEquals(24, asked.size)
        assertEquals(0, time.waiting)
    }

    /** 1.5：按喚醒之後 6 秒內離開 App，排好的探測撞上關掉的池子就會閃退 */
    @Test
    fun leavingTheAppAfterAWakeCancelsTheDelayedProbe() {
        prober.watch("a") { throw AssertionError("ended after close") }
        time.pass(3_000)
        prober.close()
        time.pass(600_000)
        assertEquals(0, asked.size)
        prober.probeAll(listOf("a"))
        prober.watch("a") {}
        prober.close()
        time.pass(600_000)
        assertEquals(0, asked.size)
    }

    @Test
    fun nothingIsAskedWhileASessionIsStarting() {
        prober.probeAll(listOf("a"))
        prober.watch("b") { throw AssertionError("ended while paused") }
        prober.pause()
        time.pass(600_000)
        assertEquals(emptyList<Any>(), seen)
        assertFalse(prober.isWatched("b"))
    }

    /** 問到一半就去連線：回來時不能停在「檢查中」 */
    @Test
    fun aRoundThatWasCutShortIsAskedAgainOnReturn() {
        prober.probeAll(listOf("a"))
        prober.pause()
        assertTrue(prober.isStale)
        prober.probeAll(listOf("a"))
        time.pass(0)
        prober.pause()
        assertFalse(prober.isStale)
        assertEquals(1, seen.size)
    }

    @Test
    fun returningAfterAnInterruptedWakeRefreshesEvenARecentList() {
        prober.probeAll(listOf("a"))
        time.pass(0)
        prober.watch("a") { throw AssertionError("ended while paused") }
        prober.pause()
        assertFalse(prober.isWatched("a"))
        assertTrue(prober.isStale)
    }

    @Test
    fun aLateWakeAnswerCannotFinishANewerWatchForTheSameComputer() {
        pool.busy = true
        online += "a"
        prober.watch("a") { throw AssertionError("old watch ended") }
        time.pass(HostProber.WATCH_EVERY_MS)
        pool.drain() // HTTP finished, but the answer is still waiting on the main thread.
        val ends = ArrayList<Boolean>()
        prober.watch("a") { ends += it }
        time.pass(0)
        assertTrue(seen.isEmpty())
        assertTrue(prober.isWatched("a"))
        time.pass(HostProber.WATCH_EVERY_MS)
        assertEquals(listOf(true), ends)
        assertEquals(listOf("a" to true), seen)
    }

    @Test
    fun returningResumesWakeChecksOnlyUntilTheOriginalDeadline() {
        val ends = ArrayList<Boolean>()
        prober.watch("a") { ends += it }
        time.pass(2_000)
        prober.pause()
        prober.pause()
        time.pass(111_000)
        assertTrue(asked.isEmpty())
        prober.probeAll(listOf("a"))
        time.pass(6_999)
        assertEquals(listOf("a", "a"), asked)
        assertTrue(ends.isEmpty())
        time.pass(1)
        assertEquals(listOf(false), ends)
        assertFalse(prober.isWatched("a"))
        assertEquals(0, time.waiting)
    }

    @Test
    fun returningAfterTheDeadlineOnlyRefreshesTheList() {
        prober.watch("a") { throw AssertionError("expired while away") }
        prober.pause()
        time.pass(HostProber.WATCH_MS)
        prober.probeAll(listOf("a"))
        time.pass(10_000)
        assertEquals(listOf("a"), asked)
        assertFalse(prober.isWatched("a"))
    }

    @Test
    fun wakeSentWhileAwayCanFinishOnTheFirstRefresh() {
        val ends = ArrayList<Boolean>()
        prober.pause()
        prober.watch("a", startPaused = true) { ends += it }
        time.pass(20_000)
        assertTrue(asked.isEmpty())
        assertTrue(prober.isStale)
        online += "a"
        prober.probeAll(listOf("a"))
        time.pass(10_000)
        assertEquals(listOf("a"), asked)
        assertEquals(listOf(true), ends)
        assertFalse(prober.isWatched("a"))
    }
}
