// SPDX-License-Identifier: AGPL-3.0-only

package com.taildesk.mobile

import java.io.IOException

/**
 * 認證過的 client，傳檔案時重複使用；第一次用、認證過期時才呼叫 [signIn]。[C] 在測試裡是假的。
 * 任何執行緒都可以呼叫，同時只有一個在認證。
 */
class SignedIn<C : Any>(private val signIn: () -> C) {
    private var client: C? = null

    @Synchronized
    fun ready(): C = client ?: signIn().also { client = it }

    /** [old] 已經不能用了。別的執行緒可能已經換了新的，那就留著 */
    @Synchronized
    fun forget(old: C) {
        if (client === old) client = null
    }

    /**
     * 做 [work]。認證過期（401）就重新認證，再做一次；token 本身不對時第一次認證就會丟 401，不再試，
     * 免得電腦因為太多次失敗把整支手機擋在外面。
     *
     * [refusalMayBeLost]：送大檔案時，電腦可以還沒收完就拒絕並關掉連線，這裡只看得到連線中斷。
     * 重新認證一次，token 過期的話就知道真正的原因，下一個檔案也有新的認證可以用。
     */
    fun <T> run(refusalMayBeLost: (IOException) -> Boolean = { false }, work: (C) -> T): T {
        val first = ready()
        return try {
            work(first)
        } catch (e: HttpStatusException) {
            if (e.status != 401) throw e
            forget(first)
            work(ready())
        } catch (e: IOException) {
            if (refusalMayBeLost(e)) {
                forget(first)
                ready()
            }
            throw e
        }
    }
}
