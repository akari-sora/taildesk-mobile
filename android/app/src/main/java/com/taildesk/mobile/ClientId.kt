// SPDX-License-Identifier: AGPL-3.0-only

package com.taildesk.mobile

import java.util.UUID

/**
 * 穩定裝置 ID（offer 的 `clientId`，上游 v2.3.0 起）：
 * 同一台手機每次連線都帶同一個 ID，主機靠它分辨裝置——
 * 同裝置多視窗共存、不同裝置連入時接管（上游 #81）。
 * ID 本身不是祕密，但跟 token 一樣只存安全儲存（Keystore 加密），
 * 不進一般偏好設定、不寫 log。舊主機忽略未知欄位，向下相容。
 */
object ClientId {
    /** 上游 web/api.js 的 CLIENT_ID_RE：^[A-Za-z0-9_-]{8,64}$ */
    private val RULE = Regex("^[A-Za-z0-9_-]{8,64}$")

    fun isValid(id: String): Boolean = RULE.matches(id)

    /** UUID 去掉連字號：32 個 hex 字元，符合上游規則 */
    fun generate(): String = UUID.randomUUID().toString().replace("-", "")

    /**
     * Process 內快取：安全儲存寫入失敗（fire-and-forget）時，
     * 本次執行期間仍用同一個 ID，不會每次連線換一個被主機當新裝置接管。
     */
    @Volatile
    private var cached: String? = null
    private val lock = Any()

    fun getOrCreate(store: SecureStore): String =
        getOrCreate({ store.get(SecureStore.CLIENT_ID) }, { store.put(SecureStore.CLIENT_ID, it) })

    /** 讀已存的；沒有或格式壞掉就產生一個存回去。存不進去也回傳新 ID，且本次執行固定用它。 */
    internal fun getOrCreate(get: () -> String?, put: (String) -> Unit): String {
        cached?.let { return it }
        synchronized(lock) {
            cached?.let { return it }
            val id = get()?.takeIf { isValid(it) } ?: generate().also(put)
            cached = id
            return id
        }
    }

    internal fun resetCacheForTest() {
        synchronized(lock) { cached = null }
    }
}
