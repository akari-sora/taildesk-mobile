// SPDX-License-Identifier: AGPL-3.0-only

package com.taildesk.mobile

/**
 * 串流模式：`fps` 和 `maxBitrateMbps`。
 * 主機只接受 30、60、90、120 fps（見 tr-proto 的 VALID_FPS），碼率上限夾在 1 到 50 Mbps。
 *
 * 連線中可以改（`/api/sessions/{id}/stream`，主機 2.2.0 起）；[DATA_SAVER] 連畫面大小都不一樣，
 * 那只能在 offer 裡談，所以進出省流量要重連（見 [StreamParams.changeTo]）。
 */
enum class StreamMode(val id: String, val fps: Int, val maxBitrateMbps: Int) {
    /** 省流量：30 fps、低碼率，網路差或用行動數據時 */
    DATA_SAVER("data-saver", 30, 3),

    /** 預設：60 fps、25 Mbps，和加這個選項之前送出的 offer 一樣 */
    STANDARD("standard", 60, 25),

    /** 高畫質：40 Mbps，主機的螢幕夠快時 120 fps（見 [fpsFor]） */
    HIGH("high", 120, 40);

    /** 在這台螢幕上實際要的幀率：螢幕一秒只更新 60 次，要 120 張也沒有新的可以給 */
    fun fpsFor(display: HostDisplay?): Int =
        if (fps > 60 && (display == null || display.refreshRate < FAST_DISPLAY_HZ)) 60 else fps

    companion object {
        private const val FAST_DISPLAY_HZ = 100

        /** 認不得或沒存過回 [STANDARD] */
        fun fromId(id: String?): StreamMode = values().firstOrNull { it.id == id } ?: STANDARD
    }
}
