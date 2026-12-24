package com.taildesk.mobile

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

class SoundBufferTest {
    /** 20 毫秒、立體聲、一個 frame，後面帶編號 */
    private fun packet(n: Int) = byteArrayOf(0xFC.toByte(), (n shr 16).toByte(), (n shr 8).toByte(), n.toByte())
    private fun number(p: ByteArray) =
        (p[1].toInt() and 0xFF shl 16) or (p[2].toInt() and 0xFF shl 8) or (p[3].toInt() and 0xFF)

    @Test
    fun `the first byte says how long a packet is`() {
        fun frames(vararg bytes: Int) = OpusPacket.frames(ByteArray(bytes.size) { bytes[it].toByte() })
        assertEquals(960, frames(0xFC)) // 主機送的：CELT 20 毫秒
        assertEquals(480, frames(0xF4))
        assertEquals(120, frames(0xE4))
        assertEquals(1920, frames(0xFD)) // 兩個 frame
        assertEquals(2880, frames(0xFF, 3))
        assertEquals(2880, frames(0x18)) // SILK 60 毫秒
        assertEquals(480, frames(0x60)) // 混合 10 毫秒
        assertEquals(0, frames())
        assertEquals(0, frames(0xFF)) // 沒寫有幾個
        assertEquals(0, frames(0xFF, 63)) // 超過 120 毫秒是壞的
    }

    @Test
    fun `the decoder is told stereo at 48 kHz and to skip nothing`() {
        val head = OpusPacket.stereoHead()
        assertEquals("OpusHead", String(head, 0, 8, Charsets.US_ASCII))
        assertArrayEquals(byteArrayOf(1, 2, 0, 0, 0x80.toByte(), 0xBB.toByte(), 0, 0, 0, 0, 0), head.copyOfRange(8, 19))
        assertEquals(19, head.size)
    }

    @Test
    fun `packets come out in order`() {
        val buffer = SoundBuffer()
        for (n in 0..2) buffer.offer(packet(n))
        for (n in 0..2) assertArrayEquals(packet(n), buffer.next(0))
        assertNull(buffer.next(0))
        assertEquals(0, buffer.dropped)
    }

    @Test
    fun `what waits plus what the speaker still has never exceeds 60 ms and the oldest goes first`() {
        val buffer = SoundBuffer()
        for (n in 0..9) buffer.offer(packet(n))
        assertEquals("waiting alone stays under the limit too", 7, buffer.dropped)
        assertEquals(8, number(buffer.next(aheadFrames = 960)!!))
        assertEquals(9, number(buffer.next(aheadFrames = 1920)!!))
        assertEquals(8, buffer.dropped)
    }

    @Test
    fun `the newest packet is played even when the speaker is full`() {
        val buffer = SoundBuffer()
        buffer.offer(packet(1))
        assertEquals(1, number(buffer.next(aheadFrames = 48_000)!!))
    }

    @Test
    fun `broken packets never reach the decoder`() {
        val buffer = SoundBuffer()
        buffer.offer(byteArrayOf())
        assertNull(buffer.next(0))
    }

    /** 假的喇叭和假的時鐘：時間由測試推進，記下每個封包到了之後多久才響 */
    private inner class Speaker(private val arrivedAt: (Int) -> Double) : SoundPump.Speaker {
        var now = 0.0
        val heard = ArrayList<Pair<Int, Double>>()
        private var playedUntil = 0.0

        override fun aheadFrames() = ((playedUntil - now).coerceAtLeast(0.0) * 48).toInt()

        override fun play(packet: ByteArray) {
            val at = maxOf(playedUntil, now)
            heard.add(number(packet) to at - arrivedAt(number(packet)))
            playedUntil = at + 20.0
        }
    }

    /** [heard]：響起的封包編號，和它到了之後等了幾毫秒 */
    private class Outcome(val heard: List<Pair<Int, Double>>, val dropped: Int) {
        fun worst(which: (Int) -> Boolean) = heard.filter { which(it.first) }.maxOf { it.second }
    }

    /**
     * 十分鐘的聲音。[drift] 是主機的時鐘比手機快多少，[jitter] 是封包最多晚到幾毫秒，
     * [stall] 說某個封包要不要因為網路停住而晚到
     */
    private fun tenMinutes(drift: Double, jitter: Double, stall: (Int) -> Double = { 0.0 }): Outcome {
        val random = Random(1)
        var arrival = 0.0
        val arrivals = DoubleArray(TEN_MINUTES) {
            // 路上不會超車：一個晚到，後面的也跟著晚
            arrival = maxOf(arrival, it * 20.0 / (1 + drift) + random.nextDouble() * jitter + stall(it))
            arrival
        }
        val buffer = SoundBuffer()
        val speaker = Speaker { arrivals[it] }
        val pump = SoundPump(buffer, speaker)
        var next = 0
        while (next < TEN_MINUTES) {
            speaker.now += 1.0
            while (next < TEN_MINUTES && arrivals[next] <= speaker.now) buffer.offer(packet(next++))
            while (pump.step() == SoundPump.PLAYED) Unit
        }
        return Outcome(speaker.heard, buffer.dropped)
    }

    @Test
    fun `ten quiet minutes lose nothing and stay close`() {
        val run = tenMinutes(drift = 0.0, jitter = 10.0)
        assertEquals(0, run.dropped)
        assertTrue("${run.worst { true }}", run.worst { true } <= 40.0)
    }

    @Test
    fun `a host clock that runs fast does not make the delay grow`() {
        // 0.1 %：十分鐘多出 600 毫秒的聲音，沒有上限的話全部變成延遲
        val run = tenMinutes(drift = 0.001, jitter = 10.0)
        val worst = run.worst { true }
        assertTrue("$worst ms", worst <= 60.0)
        val (fifth, tenth) = run.worst { it / 3000 == 4 } to run.worst { it / 3000 == 9 }
        assertTrue("fifth minute $fifth ms, tenth $tenth ms", tenth <= fifth + 2.0)
        assertTrue("${run.dropped} dropped", run.dropped in 25..32)
    }

    @Test
    fun `after the network stood still the sound catches up at once`() {
        // 每 30 秒停 400 毫秒，之後一口氣到
        val run = tenMinutes(drift = 0.0, jitter = 5.0) { n -> if (n % 1500 == 1499) 400.0 else 0.0 }
        val worst = run.worst { true }
        assertTrue("$worst ms", worst <= 60.0)
        assertTrue("${run.dropped} dropped", run.dropped in 19 * 14..20 * 20)
    }

    @Test
    fun `the pump says how long to wait instead of spinning`() {
        val buffer = SoundBuffer()
        val speaker = Speaker { 0.0 }
        val pump = SoundPump(buffer, speaker)
        assertEquals(SoundPump.NOTHING_THERE, pump.step())
        for (n in 0..3) buffer.offer(packet(n))
        assertEquals(SoundPump.PLAYED, pump.step())
        assertEquals(SoundPump.PLAYED, pump.step())
        val wait = pump.step()
        assertTrue("$wait", wait in 1..21)
    }

    @Test
    fun `sound is only wanted in the foreground and while no other app took over`() {
        val gate = SoundGate()
        assertTrue(gate.wanted)
        gate.foreground(false)
        assertFalse(gate.wanted)
        gate.foreground(true)
        assertTrue(gate.wanted)
        gate.focus(false) // 來電話，或手機上開始播別的
        assertFalse(gate.wanted)
        gate.focus(true)
        assertTrue(gate.wanted)
        gate.focus(false)
        gate.foreground(false)
        gate.foreground(true) // 回到這個 App 就是又要聽主機
        assertTrue(gate.wanted)
        gate.release()
        gate.foreground(true)
        gate.focus(true)
        assertFalse(gate.wanted)
        assertTrue(gate.released)
    }

    private companion object {
        const val TEN_MINUTES = 10 * 60 * 50
    }
}
