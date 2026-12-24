// SPDX-License-Identifier: AGPL-3.0-only

package com.taildesk.mobile

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Process
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 播主機的聲音：解碼和播放都在自己的執行緒上，不佔原生的 IO 執行緒，也不碰主執行緒。
 * 要播什麼、丟什麼由 [SoundBuffer] 和 [SoundPump] 決定，什麼時候該安靜由 [SoundGate] 決定；
 * 安靜的時候解碼器、喇叭和音訊焦點都放掉。
 *
 * 一次連線一個，重連沿用同一個。[release] 之後就丟掉。
 */
class SoundPlayer(context: Context) {
    private val audio = context.applicationContext.getSystemService(AudioManager::class.java)
    private val buffer = SoundBuffer()
    private val gate = SoundGate()
    private val attributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
        .build()
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
        .setAudioAttributes(attributes)
        .setAcceptsDelayedFocusGain(true)
        .setOnAudioFocusChangeListener { change ->
            when (change) {
                AudioManager.AUDIOFOCUS_GAIN -> gate.focus(true)
                AudioManager.AUDIOFOCUS_LOSS, AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> gate.focus(false)
                // 只是要小聲一點（導航講話）：系統自己會調低
            }
        }
        .build()

    init {
        Thread({ run() }, "taildesk-sound").start()
    }

    /** 一個 Opus 封包。在原生的 IO 執行緒上呼叫，馬上就回來 */
    fun offer(opus: ByteArray) {
        if (gate.wanted) buffer.offer(opus)
    }

    fun setForeground(value: Boolean) {
        gate.foreground(value)
        if (!value) giveBackFocus()
    }

    /** 聲音馬上停。可以重複呼叫 */
    fun release() {
        gate.release()
        giveBackFocus()
    }

    /** 還留著請求的話，電話講完系統會把焦點還給我們，原本在播的 App 就不會接著播 */
    private fun giveBackFocus() {
        audio.abandonAudioFocusRequest(focus)
    }

    private fun run() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
        var failures = 0
        while (true) {
            gate.await()
            if (gate.released) return
            buffer.clear()
            // 有聲音來才去拿解碼器和音訊焦點：主機可能一直是安靜的
            while (gate.wanted && !buffer.await(IDLE_MS)) Unit
            if (!gate.wanted) continue
            val started = System.nanoTime()
            try {
                play()
                failures = 0
            } catch (e: IOException) {
                failures += 1
                DebugLog.d { "sound: no decoder (${e.javaClass.simpleName})" }
            } catch (e: RuntimeException) {
                // MediaCodec 和 AudioTrack 的錯誤都是 RuntimeException：喇叭被拔掉、解碼器被系統收走
                failures += 1
                DebugLog.d { "sound: stopped (${e.javaClass.simpleName})" }
            }
            if (failures == 0) continue
            if (System.nanoTime() - started > REPORT_NS) failures = 1 // 播了一陣子才壞，不算連續失敗
            // 一開就壞的話不要一直試：畫面和輸入不受影響，只是沒有聲音
            if (failures >= MAX_FAILURES) return
            Thread.sleep(RETRY_MS)
        }
    }

    /** 播到不該再播為止 */
    private fun play() {
        when (audio.requestAudioFocus(focus)) {
            AudioManager.AUDIOFOCUS_REQUEST_GRANTED -> Unit
            // 正在講電話：拿到之後系統會通知
            else -> return gate.focus(false)
        }
        var speaker: OpusSpeaker? = null
        try {
            speaker = OpusSpeaker(attributes)
            val pump = SoundPump(buffer, speaker)
            var report = System.nanoTime() + REPORT_NS
            while (gate.wanted) {
                when (val wait = pump.step()) {
                    SoundPump.PLAYED -> Unit
                    SoundPump.NOTHING_THERE -> buffer.await(IDLE_MS)
                    else -> Thread.sleep(wait)
                }
                if (System.nanoTime() > report) {
                    report += REPORT_NS
                    DebugLog.d { "sound: dropped=${buffer.dropped} ${speaker.state()}" }
                }
            }
        } finally {
            speaker?.close()
            // 焦點是別人拿走的話，請求要留著才收得到「還給你」
            if (gate.hasFocus()) giveBackFocus()
        }
    }

    private companion object {
        const val IDLE_MS = 100L
        const val MAX_FAILURES = 3
        const val RETRY_MS = 1000L
        const val REPORT_NS = 10_000_000_000L
    }
}

/** Opus 解碼器接到喇叭。只在播放執行緒上用 */
private class OpusSpeaker(private val attributes: AudioAttributes) : SoundPump.Speaker {
    private val codec: MediaCodec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS)
    private val info = MediaCodec.BufferInfo()
    private var track: AudioTrack? = null
    private var bytesPerFrame = 4
    private var sentUs = 0L

    /** 交給 [track] 的取樣數和它播到哪裡。兩個都會繞回來，只能相減 */
    private var written = 0
    private var lastHead = 0
    private var movedAt = System.nanoTime()

    init {
        try {
            codec.configure(opusFormat(), null, null, 0)
            codec.start()
        } catch (e: RuntimeException) {
            codec.release()
            throw e
        }
    }

    override fun aheadFrames(): Int {
        val track = track ?: return 0
        val head = track.playbackHeadPosition
        val now = System.nanoTime()
        if (head != lastHead) {
            lastHead = head
            movedAt = now
        } else if (written != head && now - movedAt > STUCK_NS) {
            // 有些手機的緩衝區比我們要的大，裝滿才會開始播；剩下的用靜音補滿
            write(ByteBuffer.allocateDirect(track.bufferSizeInFrames * bytesPerFrame))
            movedAt = now
        }
        return written - head
    }

    override fun play(packet: ByteArray) {
        val input = codec.dequeueInputBuffer(CODEC_TIMEOUT_US)
        if (input < 0) return
        val space = codec.getInputBuffer(input)
        if (space == null || space.capacity() < packet.size) {
            codec.queueInputBuffer(input, 0, 0, sentUs, 0)
            return
        }
        space.clear()
        space.put(packet)
        codec.queueInputBuffer(input, 0, packet.size, sentUs, 0)
        sentUs += OpusPacket.frames(packet) * 1000L / OpusPacket.FRAMES_PER_MS

        // 一進一出：等這一個解出來，再把其他已經好的一起拿走
        var timeout = CODEC_TIMEOUT_US
        while (true) {
            val output = codec.dequeueOutputBuffer(info, timeout)
            if (output == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                openTrack(codec.outputFormat)
            } else if (output >= 0) {
                codec.getOutputBuffer(output)?.let { pcm ->
                    pcm.position(info.offset)
                    pcm.limit(info.offset + info.size)
                    if (track == null) openTrack(codec.outputFormat)
                    write(pcm)
                }
                codec.releaseOutputBuffer(output, false)
                timeout = 0
            } else {
                return
            }
        }
    }

    fun state() = "ahead=${track?.let { written - it.playbackHeadPosition } ?: 0} " +
        "track=${track?.bufferSizeInFrames ?: 0} underruns=${track?.underrunCount ?: 0}"

    fun close() {
        track?.release()
        track = null
        try {
            codec.stop()
        } catch (e: IllegalStateException) {
            // 已經出錯的解碼器不能 stop，直接 release
        }
        codec.release()
    }

    private fun openTrack(format: MediaFormat) {
        val channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        val rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        val mask = if (channels == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
        track?.release()
        track = null
        bytesPerFrame = channels * Short.SIZE_BYTES
        val wanted = SoundPump.AHEAD_MS * OpusPacket.FRAMES_PER_MS
        val least = AudioTrack.getMinBufferSize(rate, mask, AudioFormat.ENCODING_PCM_16BIT)
        val opened = AudioTrack.Builder()
            .setAudioAttributes(attributes)
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(rate)
                    .setChannelMask(mask)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .build()
            )
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .setBufferSizeInBytes(maxOf(least, wanted * bytesPerFrame))
            .build()
        opened.setBufferSizeInFrames(wanted)
        opened.play()
        track = opened
        written = 0
        lastHead = 0
        movedAt = System.nanoTime()
    }

    private fun write(pcm: ByteBuffer) {
        val bytes = track?.write(pcm, pcm.remaining(), AudioTrack.WRITE_NON_BLOCKING) ?: return
        check(bytes >= 0) { "write $bytes" }
        written += bytes / bytesPerFrame
    }

    private companion object {
        const val CODEC_TIMEOUT_US = 20_000L
        const val STUCK_NS = 100_000_000L

        /** 解碼器要的三段開頭：OpusHead、要跳過多久、往回找時要先解多久。直播從頭播到尾，後兩段都是 0 */
        fun opusFormat(): MediaFormat {
            val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, OpusPacket.SAMPLE_RATE, 2)
            format.setByteBuffer("csd-0", ByteBuffer.wrap(OpusPacket.stereoHead()))
            for (name in arrayOf("csd-1", "csd-2")) {
                format.setByteBuffer(name, ByteBuffer.allocate(Long.SIZE_BYTES).order(ByteOrder.nativeOrder()))
            }
            return format
        }
    }
}
