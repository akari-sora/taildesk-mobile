// SPDX-License-Identifier: AGPL-3.0-only

package com.taildesk.mobile

import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * 問已存的電腦在不在：整份清單一輪一輪問（[probeAll]），或在喚醒之後一直問同一台（[watch]）。
 * 探測在 [pool] 裡跑，其他都在主執行緒；[close] 之後什麼都不會再發生，排好的計時也不會。
 * 沒有 `android.*` 的匯入，時間和主執行緒由 [Later] 提供，測試裡可以換掉。
 */
class HostProber(
    private val later: Later,
    private val listener: Listener,
    private val probe: (address: String) -> Discovery.ProbeResult = { TailRemoteApiClient(it).probeDevice() },
    private val pool: ExecutorService = Executors.newFixedThreadPool(THREADS)
) {
    interface Later {
        fun now(): Long

        /** 過 [delayMs] 毫秒後在主執行緒上執行；回傳的函式用來取消 */
        fun post(delayMs: Long, block: () -> Unit): () -> Unit
    }

    interface Listener {
        fun onProbed(address: String, result: Discovery.ProbeResult)

        /** [probeAll] 的每一台都有答案了 */
        fun onRoundDone()
    }

    private var closed = false
    private var round = 0
    private var pending = 0
    private var lastRoundAt: Long? = null

    /** 正在等它醒來的電腦：位址 -> 取消下一次探測 */
    private val watched = HashMap<String, () -> Unit>()

    /** 上一輪太久以前（或還沒有過）：回到清單時要再問一次 */
    val isStale: Boolean
        get() = lastRoundAt?.let { later.now() - it >= STALE_MS } ?: true

    /** 新的一輪會讓上一輪還沒回來的答案作廢 */
    fun probeAll(addresses: List<String>) {
        if (closed) return
        val own = ++round
        lastRoundAt = later.now()
        pending = addresses.size
        for (address in addresses) {
            ask(address) { result ->
                if (own != round) return@ask
                listener.onProbed(address, result)
                pending -= 1
                if (pending == 0) listener.onRoundDone()
            }
        }
    }

    fun isWatched(address: String): Boolean = address in watched

    /** 每 5 秒問一次，最多 2 分鐘；醒了或時間到就呼叫 [onEnd]。已經在等的那台重新計時 */
    fun watch(address: String, onEnd: (awake: Boolean) -> Unit) {
        if (closed) return
        val deadline = later.now() + WATCH_MS
        fun next() {
            watched.remove(address)?.invoke()
            lateinit var cancel: () -> Unit
            cancel = later.post(WATCH_EVERY_MS) {
                ask(address) { result ->
                    if (watched[address] !== cancel) return@ask
                    listener.onProbed(address, result)
                    if (!result.online && later.now() < deadline) {
                        next()
                    } else {
                        watched.remove(address)
                        onEnd(result.online)
                    }
                }
            }
            watched[address] = cancel
        }
        next()
    }

    /** 清單不在畫面上了（正在連線或退到背景）：不再問，還沒回來的答案也不要 */
    fun pause() {
        round += 1
        if (pending > 0) lastRoundAt = null
        pending = 0
        watched.values.forEach { it() }
        watched.clear()
    }

    fun close() {
        if (closed) return
        pause()
        closed = true
        pool.shutdownNow()
    }

    private fun ask(address: String, onAnswer: (Discovery.ProbeResult) -> Unit) {
        if (closed) return
        pool.execute {
            val result = runCatching { probe(address) }.getOrElse { Discovery.ProbeResult(online = false) }
            later.post(0) { if (!closed) onAnswer(result) }
        }
    }

    companion object {
        /** 一台離線的電腦要等滿 3 秒逾時，15 台才不會排隊 */
        const val THREADS = 16
        const val STALE_MS = 15_000L
        const val WATCH_EVERY_MS = 5_000L
        const val WATCH_MS = 120_000L
    }
}
