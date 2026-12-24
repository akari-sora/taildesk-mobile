// SPDX-License-Identifier: AGPL-3.0-only

package com.taildesk.mobile

import kotlin.math.roundToInt

/**
 * 主機 `/api/status` 回的一台螢幕。欄位對應上游的 `displays[]`：
 * id、name、width、height、primary、isVirtual、pixelWidth、pixelHeight、refreshRate。
 * 純 Kotlin，沒有 `android.*` 的匯入，解析和挑選的規則可以在 JVM 上測。
 */
data class HostDisplay(
    val id: String,
    val name: String,
    val width: Int,
    val height: Int,
    val primary: Boolean,
    val isVirtual: Boolean,
    /** 真正的像素；Mac 的 [width]、[height] 是縮放過的。0 是主機沒說 */
    val pixelWidth: Int = 0,
    val pixelHeight: Int = 0,
    /** 每秒更新幾次；0 是主機沒說 */
    val refreshRate: Int = 0
) {
    /** 給人看的一行：名稱加解析度；名稱是空的就只剩解析度，連解析度都沒有就用 id */
    fun label(): String {
        val size = if (width > 0 && height > 0) "${width}×${height}" else ""
        return when {
            name.isNotBlank() && size.isNotEmpty() -> "$name · $size"
            name.isNotBlank() -> name
            size.isNotEmpty() -> size
            else -> id
        }
    }
}

object Displays {
    /**
     * `/api/status` 裡一台螢幕的原始欄位，還沒清理。JSON 的讀取在
     * [TailRemoteApiClient]（那邊才有 org.json），清理規則放這裡才測得到。
     */
    data class Raw(
        val id: String?,
        val name: String?,
        val width: Int,
        val height: Int,
        val primary: Boolean,
        val isVirtual: Boolean,
        val pixelWidth: Int = 0,
        val pixelHeight: Int = 0,
        val refreshRate: Double = 0.0
    )

    /**
     * 清理主機回的螢幕清單：id 是空的丟掉（offer 沒辦法指定它），
     * 同一個 id 只留第一台，名稱去掉頭尾空白，寬高負數當成不知道（0）。
     * 順序照主機回的順序，不重排。
     */
    fun parse(raw: List<Raw>): List<HostDisplay> {
        val seen = HashSet<String>()
        val out = ArrayList<HostDisplay>(raw.size)
        for (entry in raw) {
            val id = entry.id?.trim().orEmpty()
            if (id.isEmpty() || !seen.add(id)) continue
            out += HostDisplay(
                id = id,
                name = entry.name?.trim().orEmpty(),
                width = entry.width.coerceAtLeast(0),
                height = entry.height.coerceAtLeast(0),
                primary = entry.primary,
                isVirtual = entry.isVirtual,
                pixelWidth = entry.pixelWidth.coerceAtLeast(0),
                pixelHeight = entry.pixelHeight.coerceAtLeast(0),
                refreshRate = if (entry.refreshRate > 0) entry.refreshRate.roundToInt() else 0
            )
        }
        return out
    }

    /**
     * 這次連線要用哪一台：使用者選過的那台還在就用它，
     * 不在（拔掉了、換主機）就退回主螢幕，再沒有就第一台。
     * 一台都沒有回 null，呼叫端照「主機沒有螢幕」處理。
     */
    fun choose(displays: List<HostDisplay>, preferredId: String?): HostDisplay? {
        if (displays.isEmpty()) return null
        if (!preferredId.isNullOrBlank()) {
            displays.firstOrNull { it.id == preferredId }?.let { return it }
        }
        return displays.firstOrNull { it.primary } ?: displays.first()
    }

    /** 使用者選的那台是不是已經不在清單裡了（要提醒他退回了主螢幕） */
    fun preferredMissing(displays: List<HostDisplay>, preferredId: String?): Boolean =
        !preferredId.isNullOrBlank() && displays.isNotEmpty() && displays.none { it.id == preferredId }
}
