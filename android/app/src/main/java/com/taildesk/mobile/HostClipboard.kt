// SPDX-License-Identifier: AGPL-3.0-only

package com.taildesk.mobile

/**
 * 主機上複製的文字：先收在記憶體裡，使用者按了「複製到手機」（[copyToPhone]）才寫進手機的剪貼簿。
 * 不自動寫，因為 2.2.0 的 Mac 連密碼管理程式的內容也會送過來。工作階段結束就忘掉，不寫紀錄。
 */
class HostClipboard(private val write: (String) -> Boolean) {
    private var text = ""

    /** 有文字可以複製 */
    val hasText: Boolean
        get() = text.isNotBlank()

    /** 主機的剪貼簿換了；空的代表現在沒有文字，之前那段也不再提供 */
    fun onHostText(new: String) {
        text = new
    }

    /** 寫不進去（多半是太長）回 false，文字留著 */
    fun copyToPhone(): Boolean {
        if (!hasText || !write(text)) return false
        clear()
        return true
    }

    fun clear() {
        text = ""
    }
}
