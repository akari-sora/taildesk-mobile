package com.taildesk.mobile

/**
 * 連線品質，原生那邊大約每秒報一次（[NativeBridge.Listener.onStats]）。還沒量到的欄位是 null。
 *
 * 沒有 `android.*` 的匯入，可以在桌面的 JVM 上測。
 */
data class LiveStats(
    /** 和主機來回一次 */
    val roundTripMs: Int?,
    val framesPerSecond: Int,
    val kilobitsPerSecond: Int,
    /** 掉的封包，千分比 */
    val lossPermille: Int?,
    /** 一張畫面從收到到送上螢幕的中位數，十分之一毫秒 */
    val decodeTenthsMs: Int?
) {
    companion object {
        fun fromNative(
            roundTripMs: Int,
            framesPerSecond: Int,
            kilobitsPerSecond: Int,
            lossPermille: Int,
            decodeTenthsMs: Int
        ) = LiveStats(
            roundTripMs.takeIf { it >= 0 },
            framesPerSecond.coerceAtLeast(0),
            kilobitsPerSecond.coerceAtLeast(0),
            lossPermille.takeIf { it >= 0 },
            decodeTenthsMs.takeIf { it >= 0 }
        )
    }
}
