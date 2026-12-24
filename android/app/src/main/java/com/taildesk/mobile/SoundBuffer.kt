// SPDX-License-Identifier: AGPL-3.0-only

package com.taildesk.mobile

/** Opus 封包的長度。第一個位元組寫了每個 frame 多長、有幾個（RFC 6716 第 3.1 節） */
object OpusPacket {
    const val SAMPLE_RATE = 48_000
    const val FRAMES_PER_MS = SAMPLE_RATE / 1000

    /** RFC 的上限：一個封包最多 120 毫秒 */
    private const val MAX_FRAMES = 120 * FRAMES_PER_MS
    private val SILK = intArrayOf(480, 960, 1920, 2880)

    /** 幾個 48 kHz 的取樣；壞的封包是 0 */
    fun frames(packet: ByteArray): Int {
        if (packet.isEmpty()) return 0
        val first = packet[0].toInt() and 0xFF
        val config = first shr 3
        val each = when {
            config < 12 -> SILK[config and 3]
            config < 16 -> if (config and 1 == 0) 480 else 960
            else -> 120 shl (config and 3)
        }
        val count = when (first and 3) {
            0 -> 1
            1, 2 -> 2
            else -> if (packet.size < 2) 0 else packet[1].toInt() and 0x3F
        }
        return (each * count).takeIf { it <= MAX_FRAMES } ?: 0
    }

    /** 解碼器開始前要的 `OpusHead`（RFC 7845 第 5.1 節）：立體聲、48 kHz、不跳過任何聲音、音量照原樣 */
    fun stereoHead(): ByteArray =
        "OpusHead".toByteArray(Charsets.US_ASCII) +
            byteArrayOf(1, 2, 0, 0, 0x80.toByte(), 0xBB.toByte(), 0, 0, 0, 0, 0)
}

/**
 * 到了、還沒交給喇叭的聲音。網路停一下之後會一口氣來一大串，主機的時鐘也可能比手機快一點：
 * 照單全收的話延遲只會越積越多。所以排隊的加上喇叭手上還沒播的超過 [MAX_DELAY_MS] 就丟，從最舊的丟起。
 *
 * [offer] 在原生的 IO 執行緒上，其他的在播放執行緒上。
 */
class SoundBuffer {
    private val lock = Object()
    private val waiting = ArrayDeque<ByteArray>()
    private var waitingFrames = 0

    /** 到目前為止丟掉幾個封包 */
    @Volatile
    var dropped = 0
        private set

    fun offer(packet: ByteArray) {
        val frames = OpusPacket.frames(packet)
        if (frames == 0) return
        synchronized(lock) {
            waiting.addLast(packet)
            waitingFrames += frames
            trim(0)
            lock.notifyAll()
        }
    }

    /** 下一個要播的；沒有就是 null。[aheadFrames] 是喇叭手上還沒播的 */
    fun next(aheadFrames: Int): ByteArray? = synchronized(lock) {
        trim(aheadFrames)
        waiting.removeFirstOrNull()?.also { waitingFrames -= OpusPacket.frames(it) }
    }

    /** 等到有東西，或 [timeoutMs] 過去。有東西是 true */
    fun await(timeoutMs: Long): Boolean = synchronized(lock) {
        if (waiting.isEmpty()) lock.wait(timeoutMs)
        waiting.isNotEmpty()
    }

    fun clear() = synchronized(lock) {
        waiting.clear()
        waitingFrames = 0
    }

    /** 最新的那個一定留著：喇叭慢的手機寧可晚一點，也不要整段沒聲音 */
    private fun trim(aheadFrames: Int) {
        while (waiting.size > 1 && waitingFrames + aheadFrames > MAX_FRAMES) {
            waitingFrames -= OpusPacket.frames(waiting.removeFirst())
            dropped += 1
        }
    }

    companion object {
        const val MAX_DELAY_MS = 60
        private const val MAX_FRAMES = MAX_DELAY_MS * OpusPacket.FRAMES_PER_MS
    }
}

/** 播放的節奏：喇叭手上最多放 [AHEAD_MS]，其餘留在 [SoundBuffer]，要丟的時候才丟得到 */
class SoundPump(private val buffer: SoundBuffer, private val speaker: Speaker) {
    interface Speaker {
        /** 交給喇叭了、還沒播出來的取樣數 */
        fun aheadFrames(): Int

        fun play(packet: ByteArray)
    }

    /** 走一步：[PLAYED]、[NOTHING_THERE]，或是正數：喇叭手上夠了，過這麼多毫秒再來 */
    fun step(): Long {
        val ahead = speaker.aheadFrames()
        val tooMany = ahead - (AHEAD_MS - PACKET_MS) * OpusPacket.FRAMES_PER_MS
        if (tooMany > 0) return (tooMany / OpusPacket.FRAMES_PER_MS + 1L).coerceAtMost(PACKET_MS + 1L)
        val packet = buffer.next(ahead) ?: return NOTHING_THERE
        speaker.play(packet)
        return PLAYED
    }

    companion object {
        const val PLAYED = 0L
        const val NOTHING_THERE = -1L

        /** 喇叭手上最多這麼多：兩個封包，晚到一個也不會斷 */
        const val AHEAD_MS = 40
        private const val PACKET_MS = 20
    }
}

/**
 * 現在要不要出聲。到背景、來電話、手機上別的 App 開始播，都要停；回到這個 App 就再播。
 * 任何執行緒都可以呼叫。
 */
class SoundGate {
    private val lock = Object()
    private var inForeground = true
    private var hasFocus = true

    @Volatile
    var released = false
        private set

    val wanted: Boolean
        get() = synchronized(lock) { inForeground && hasFocus && !released }

    fun foreground(value: Boolean) = change {
        inForeground = value
        if (value) hasFocus = true
    }

    fun focus(value: Boolean) = change { hasFocus = value }

    fun release() = change { released = true }

    /** 焦點還在自己手上（停下來是因為別的原因） */
    fun hasFocus(): Boolean = synchronized(lock) { hasFocus }

    /** 等到要出聲或整個結束 */
    fun await() = synchronized(lock) {
        while (!(inForeground && hasFocus) && !released) lock.wait()
    }

    private fun change(what: () -> Unit) = synchronized(lock) {
        what()
        lock.notifyAll()
    }
}
