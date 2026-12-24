// SPDX-License-Identifier: AGPL-3.0-only

package com.taildesk.mobile

import kotlin.math.max
import kotlin.math.min

/** 畫面要多大：主機螢幕自己的大小，或這支裝置的大小 */
enum class PictureChoice(val id: String) {
    /** 主機螢幕有多少點就傳多少，放大時還是清楚 */
    SHARP("sharp"),

    /** 這支裝置有多少點就傳多少，編碼和傳輸都比較省 */
    FAST("fast");

    companion object {
        val DEFAULT = FAST

        fun fromId(id: String?): PictureChoice? = entries.firstOrNull { it.id == id }
    }
}

/** 寬和高，單位是像素 */
data class PixelSize(val width: Int, val height: Int)

/**
 * offer 裡的 `maxWidth`、`maxHeight`：主機把螢幕等比縮小到放得進這個框，不會放大。
 * 編碼等級允許的大小由主機自己算（它照 `hevcLevel` 或 SDP 的等級再縮），這裡只管要多大的框。
 * 這個框在整個工作階段裡不能改，所以 [SHARP][PictureChoice.SHARP] 用全部螢幕裡最寬的和最高的：
 * 之後換到哪一台都不用重連。
 */
object PictureSize {
    /** 主機接受的範圍 */
    private const val MIN = 320
    private const val MAX = 16384

    private val DATA_SAVER = PixelSize(1920, 1080)

    /**
     * @param device 這支裝置的螢幕，直的橫的都可以
     * @param decoder 解碼器接受的最大寬和高；null 是不知道
     */
    fun request(
        mode: StreamMode,
        choice: PictureChoice,
        displays: List<HostDisplay>,
        chosen: HostDisplay?,
        device: PixelSize,
        decoder: PixelSize? = null
    ): PixelSize {
        val box = when {
            mode == StreamMode.DATA_SAVER -> turnedFor(chosen, DATA_SAVER)
            choice == PictureChoice.SHARP -> largest(displays) ?: turnedFor(chosen, device)
            else -> turnedFor(chosen, device)
        }
        return PixelSize(
            fit(min(box.width, decoder?.width ?: MAX)),
            fit(min(box.height, decoder?.height ?: MAX))
        )
    }

    /** 有任何一台沒說自己幾個像素，就不能保證換過去時夠大 */
    private fun largest(displays: List<HostDisplay>): PixelSize? {
        if (displays.isEmpty() || displays.any { it.pixelWidth <= 0 || it.pixelHeight <= 0 }) return null
        return PixelSize(displays.maxOf { it.pixelWidth }, displays.maxOf { it.pixelHeight })
    }

    /** 主機的螢幕是直的就把框轉直，不然直的螢幕會被短邊壓小 */
    private fun turnedFor(display: HostDisplay?, size: PixelSize): PixelSize {
        val long = max(size.width, size.height)
        val short = min(size.width, size.height)
        return if (display != null && display.height > display.width) PixelSize(short, long) else PixelSize(long, short)
    }

    private fun fit(value: Int): Int = value.coerceIn(MIN, MAX) / 2 * 2
}

/** 一個工作階段是用哪些參數談成的，或使用者現在要的是哪些 */
data class StreamParams(val displayId: String, val fps: Int, val maxBitrateMbps: Int, val size: PixelSize) {
    /** 從 [this] 換到 [wanted] 要怎麼做 */
    fun changeTo(wanted: StreamParams): StreamChange = when {
        wanted == this -> StreamChange.NONE
        // 畫面的框只在 offer 裡談
        wanted.size != size -> StreamChange.RECONNECT
        wanted.displayId != displayId -> StreamChange.DISPLAY
        else -> StreamChange.STREAM
    }
}

enum class StreamChange {
    NONE,

    /** `/api/sessions/{id}/stream`：只換幀率和碼率 */
    STREAM,

    /** `/api/sessions/{id}/display`：換螢幕，幀率和碼率一起給 */
    DISPLAY,

    /** 主機沒辦法在連線中換，重新 offer */
    RECONNECT
}
