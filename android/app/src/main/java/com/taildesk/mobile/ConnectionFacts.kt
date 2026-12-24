// SPDX-License-Identifier: AGPL-3.0-only

package com.taildesk.mobile

import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/** 主機看到的連線路徑（`/api/sessions/{id}/stats` 的 `networkPath`，2.1.0 起，只有經過 Tailscale 才有） */
sealed class NetworkPath {
    data object Direct : NetworkPath()

    /** @property region Tailscale 中繼站的代號，例如 "tok"；主機沒說是空字串 */
    data class Relayed(val region: String) : NetworkPath()

    /** 主機沒有報（Direct 模式），或報了不認得的字 */
    data object NotReported : NetworkPath()

    companion object {
        fun parse(raw: String?): NetworkPath {
            val text = raw?.trim()?.lowercase(Locale.ROOT).orEmpty()
            return when {
                text == "direct" -> Direct
                text == "relay" || text.startsWith("relay:") -> Relayed(text.removePrefix("relay").removePrefix(":"))
                else -> NotReported
            }
        }
    }
}

/** 解碼器那一側的累計（[NativeBridge.Listener.onDecoderStats]） */
data class DecoderStats(
    /** 交給解碼器的畫面 */
    val queued: Int,
    val shown: Int,
    /** 解好了但有更新的，沒有顯示 */
    val skipped: Int,
    /** 進去了還沒出來 */
    val held: Int,
    val keyframeRequests: Int,
    val decoder: String
)

/** 連線面板要的東西，全部是 App 自己有的 */
data class ConnectionNumbers(val live: LiveStats?, val decoder: DecoderStats?, val picture: Pair<Int, Int>?)

/** 連線面板上的數字怎麼寫。沒有 `android.*`，標題和句子由 [ConnectionPanel] 從字串資源拿 */
object ConnectionFacts {
    private const val UNKNOWN = "–"

    fun roundTrip(live: LiveStats?): String = live?.roundTripMs?.let { "$it ms" } ?: UNKNOWN

    fun frameRate(live: LiveStats?): String = live?.let { "${it.framesPerSecond} fps" } ?: UNKNOWN

    fun bitrate(live: LiveStats?, locale: Locale): String =
        live?.let { String.format(locale, "%.1f Mbit/s", it.kilobitsPerSecond / 1000.0) } ?: UNKNOWN

    fun loss(live: LiveStats?, locale: Locale): String =
        live?.lossPermille?.let { String.format(locale, "%.1f %%", it / 10.0) } ?: UNKNOWN

    fun decodeTime(live: LiveStats?, locale: Locale): String =
        live?.decodeTenthsMs?.let { String.format(locale, "%.1f ms", it / 10.0) } ?: UNKNOWN

    fun picture(size: Pair<Int, Int>?): String = size?.let { "${it.first} × ${it.second}" } ?: UNKNOWN

    fun decoderName(stats: DecoderStats?): String = stats?.decoder?.takeIf { it.isNotEmpty() } ?: UNKNOWN

    fun count(value: Int?): String = value?.toString() ?: UNKNOWN
}

/**
 * 面板開著時每隔一段時間問主機一次路徑，關著就什麼都不送。用自己的執行緒：主機沒回應時要等逾時，
 * 不能擋到工作階段。[fetch] 和 [report] 都在那條執行緒上呼叫；[fetch] 丟例外就等下一次。
 */
class PathPoller(
    private val intervalMs: Long,
    private val fetch: () -> String?,
    private val report: (NetworkPath) -> Unit
) {
    private var worker: ScheduledExecutorService? = null

    fun open() {
        if (worker != null) return
        val own = Executors.newSingleThreadScheduledExecutor { Thread(it, "taildesk-path").apply { isDaemon = true } }
        own.scheduleWithFixedDelay({
            try {
                val path = NetworkPath.parse(fetch())
                if (!own.isShutdown) report(path)
            } catch (e: Exception) {
                // 問不到就留著上一次的，下一次再問
            }
        }, 0, intervalMs, TimeUnit.MILLISECONDS)
        worker = own
    }

    fun close() {
        worker?.shutdownNow()
        worker = null
    }
}
