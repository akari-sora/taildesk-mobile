// SPDX-License-Identifier: AGPL-3.0-only

package com.taildesk.mobile

/**
 * 同一件事一次只跑一個：正在跑的時候不管又被叫幾次，跑完只再補一次。
 * 主機一直說「剪貼簿換了」時，執行緒和請求才不會跟著一直變多。
 */
class LatestOnly {
    private var running = false
    private var again = false

    /** 回 true 才開始跑；false 代表已經有一個在跑，它會自己補 */
    @Synchronized
    fun request(): Boolean {
        if (running) {
            again = true
            return false
        }
        running = true
        return true
    }

    /** 跑完一次之後叫；回 true 代表中間又有人叫過，要再跑一次 */
    @Synchronized
    fun finishedAndAgain(): Boolean {
        running = again
        again = false
        return running
    }
}
