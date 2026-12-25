// SPDX-License-Identifier: AGPL-3.0-only

package com.taildesk.mobile

/**
 * 一個按得住的鍵：什麼時候送、什麼時候連發、什麼時候停。計時和觸控由呼叫端做，可以在 JVM 上測。
 *
 * [atOnce] 是 true 時按下就送，跟實體鍵盤一樣。false 給可以橫向捲動的那一列用：放開時確認是輕點才送一次，
 * 按住到首延遲確認是長按才送第一次並開始連發；開始捲動時呼叫 [stop]，什麼都不送。
 *
 * [send] 裡面可以呼叫 [stop]（例如送了這個鍵之後面板就關了），之後不會再送。
 */
class KeyRepeat(
    private val atOnce: Boolean,
    private val post: (Runnable, Long) -> Unit,
    private val remove: (Runnable) -> Unit,
    private val send: (repeat: Boolean) -> Unit
) {
    private var pending: Runnable? = null
    private var sentOnce = false

    /** 手指按下 */
    fun down() {
        stop()
        sentOnce = atOnce
        val next = object : Runnable {
            override fun run() {
                if (pending !== this) return
                val repeat = sentOnce
                sentOnce = true
                send(repeat)
                // 送的途中可能已經喊停
                if (pending === this) post(this, SpecialKeys.REPEAT_INTERVAL_MS)
            }
        }
        pending = next
        post(next, SpecialKeys.REPEAT_INITIAL_DELAY_MS)
        if (atOnce) send(false)
    }

    /** 手指放開 */
    fun up() {
        val tapped = pending != null && !sentOnce
        stop()
        if (tapped) send(false)
    }

    /** 滑出去、觸控被拿走、面板關了：不再送 */
    fun stop() {
        pending?.let(remove)
        pending = null
    }
}
