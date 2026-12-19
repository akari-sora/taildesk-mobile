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

    /** 讀已存的；沒有或格式壞掉就產生一個存回去。存不進去也回傳新 ID，這次連線照用。 */
    fun getOrCreate(store: SecureStore): String {
        store.get(SecureStore.CLIENT_ID)?.takeIf { isValid(it) }?.let { return it }
        val fresh = generate()
        store.put(SecureStore.CLIENT_ID, fresh)
        return fresh
    }
}
