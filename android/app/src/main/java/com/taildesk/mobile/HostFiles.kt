// SPDX-License-Identifier: AGPL-3.0-only

package com.taildesk.mobile

import org.json.JSONArray

/** 主機上複製的一個檔案。[token] 等於通行證，不寫紀錄；主機只記得最近的幾十個 */
class HostFile(val name: String, val size: Long, val token: String)

/**
 * 主機上複製的檔案：先記著有哪些，使用者按了才下載，不自動拿。工作階段結束就忘掉。
 */
class HostFiles {
    var offered: List<HostFile> = emptyList()
        private set

    val totalSize: Long get() = offered.sumOf { it.size }

    fun onOffered(files: List<HostFile>) {
        offered = files
    }

    /** 使用者要了：交出去，同一批不再提供 */
    fun take(): List<HostFile> = offered.also { offered = emptyList() }

    fun clear() {
        offered = emptyList()
    }

    companion object {
        /** [NativeBridge.HOST_CLIPBOARD_FILES] 的內容；讀不懂就是空的 */
        fun parse(json: String): List<HostFile> {
            val list = runCatching { JSONArray(json) }.getOrNull() ?: return emptyList()
            return (0 until list.length()).mapNotNull { i ->
                val row = list.optJSONObject(i) ?: return@mapNotNull null
                val token = row.optString("token")
                if (token.isEmpty()) null else HostFile(row.optString("name"), row.optLong("size", -1), token)
            }
        }

        /** Linux 主機 2.5.0 起才會說複製了哪些檔案；其他平台一直都會。版本不明時不亂講 */
        fun offeredBy(platform: String?, version: String): Boolean {
            if (!platform.equals("linux", ignoreCase = true)) return true
            val numbers = version.trim().split('.', '-').map { it.toIntOrNull() }
            val major = numbers.getOrNull(0) ?: return true
            val minor = numbers.getOrNull(1) ?: return true
            return major > 2 || (major == 2 && minor >= 5)
        }
    }
}
