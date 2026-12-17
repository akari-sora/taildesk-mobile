// SPDX-License-Identifier: AGPL-3.0-only

package com.taildesk.mobile

/**
 * 串流模式：offer 裡的 `fps` 和 `maxBitrateMbps`。
 * 主機只接受 30、60、90、120 fps（見 tr-proto 的 VALID_FPS），
 * 碼率上限夾在 1 到 50 Mbps。
 *
 * 模式在 offer 當下就決定了；協定裡沒有已驗證的「連線中改參數」端點
 * （tr-proto 有一個沒人用的 StreamUpdateRequest，但沒有對應的路徑紀錄），
 * 所以連線中改模式走重連，和切換螢幕同一條路。
 */
enum class StreamMode(val id: String, val fps: Int, val maxBitrateMbps: Int) {
    /** 省流量：30 fps、低碼率，網路差或用行動數據時 */
    DATA_SAVER("data-saver", 30, 3),

    /** 預設：60 fps、25 Mbps，和加這個選項之前送出的 offer 一樣 */
    STANDARD("standard", 60, 25),

    /** 高幀率：120 fps、40 Mbps。主機螢幕更新率和解碼器跟不上時，實際幀率會低於這個 */
    HIGH("high", 120, 40);

    companion object {
        /** 認不得或沒存過回 [STANDARD] */
        fun fromId(id: String?): StreamMode = values().firstOrNull { it.id == id } ?: STANDARD
    }
}
