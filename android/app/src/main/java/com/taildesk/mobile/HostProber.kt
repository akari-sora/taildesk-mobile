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
    /** 本輪還沒回覆的請求。移除之後，已在路上的答案也作廢。 */
    private val pending = mutableSetOf<() -> Unit>()
    private var lastRoundAt: Long? = null

    // 暫停時只保留期限和回呼，回到清單再排探測。
    private class Watch(val deadline: Long, val onEnd: (Boolean) -> Unit)
    private val watches = mutableMapOf<String, Watch>()

    /** 正在等它醒來的電腦：位址 -> 取消下一次探測 */
    private val activeChecks = HashMap<String, () -> Unit>()

    /** 上一輪太久以前（或還沒有過）：回到清單時要再問一次 */
    val isStale: Boolean
        get() = lastRoundAt?.let { later.now() - it >= STALE_MS } ?: true

    /** 新的一輪會讓上一輪還沒回來的答案作廢 */
    fun probeAll(addresses: List<String>) {
        if (closed) return
        cancelRound()
        lastRoundAt = later.now()
        for ((address, watch) in watches.toMap()) {
            if (isWatched(address)) continue
            if (address in addresses && later.now() < watch.deadline) {
                schedule(address, watch)
            } else {
                watches.remove(address)
            }
        }
        for (address in addresses) {
            lateinit var cancel: () -> Unit
            val watch = watches[address]
            cancel = ask(address) { result ->
                if (!pending.remove(cancel)) return@ask
                listener.onProbed(address, result)
                if (result.online && watch != null && watches[address] === watch) {
                    finish(address, true)
                }
                if (pending.isEmpty()) listener.onRoundDone()
            }
            pending += cancel
        }
    }

    private fun cancelRound() {
        pending.forEach { it() }
        pending.clear()
    }

    fun isWatched(address: String): Boolean = address in activeChecks

    /** 每 5 秒問一次，最多 2 分鐘；醒了或時間到就呼叫 [onEnd]。已經在等的那台重新計時 */
    fun watch(address: String, startPaused: Boolean = false, onEnd: (awake: Boolean) -> Unit) {
        if (closed) return
        activeChecks.remove(address)?.invoke()
        val watch = Watch(later.now() + WATCH_MS, onEnd)
        watches[address] = watch
        if (startPaused) lastRoundAt = null else schedule(address, watch)
    }

    private fun schedule(address: String, watch: Watch) {
        lateinit var cancel: () -> Unit
        val remaining = (watch.deadline - later.now()).coerceAtLeast(0)
        cancel = later.post(minOf(WATCH_EVERY_MS, remaining)) {
            if (activeChecks[address] !== cancel) return@post
            cancel = ask(address) { result ->
                if (activeChecks[address] !== cancel) return@ask
                listener.onProbed(address, result)
                if (result.online || later.now() >= watch.deadline) {
                    finish(address, result.online)
                } else {
                    schedule(address, watch)
                }
            }
            activeChecks[address] = cancel
        }
        activeChecks[address] = cancel
    }

    private fun finish(address: String, awake: Boolean) {
        activeChecks.remove(address)?.invoke()
        watches.remove(address)?.onEnd?.invoke(awake)
    }

    /** 清單不在畫面上了（正在連線或退到背景）：不再問，還沒回來的答案也不要 */
    fun pause() {
        if (pending.isNotEmpty() || activeChecks.isNotEmpty()) lastRoundAt = null
        cancelRound()
        activeChecks.values.forEach { it() }
        activeChecks.clear()
    }

    fun close() {
        if (closed) return
        pause()
        watches.clear()
        closed = true
        pool.shutdownNow()
    }

    // The pool also handles user actions. Skip obsolete queued requests without
    // interrupting an HTTP call that has already started.
    private fun ask(address: String, onAnswer: (Discovery.ProbeResult) -> Unit): () -> Unit {
        val request = pool.submit {
            val result = runCatching { probe(address) }.getOrElse { Discovery.ProbeResult(online = false) }
            later.post(0) { if (!closed) onAnswer(result) }
        }
        return { request.cancel(false) }
    }

    companion object {
        /** 一台離線的電腦要等滿 3 秒逾時，15 台才不會排隊 */
        const val THREADS = 16
        const val STALE_MS = 15_000L
        const val WATCH_EVERY_MS = 5_000L
        const val WATCH_MS = 120_000L
    }
}
