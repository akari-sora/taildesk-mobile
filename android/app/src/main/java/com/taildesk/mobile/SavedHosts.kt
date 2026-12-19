// SPDX-License-Identifier: AGPL-3.0-only

package com.taildesk.mobile

/**
 * 記住的主機：名稱、位址，還有上次在這台主機選的螢幕 id（可以沒有）。
 * 這裡絕對不存 token：位址進來之前先經過 [SavedHosts.stripToken]，
 * 把網址裡的 `?token=…` 拿掉。純 Kotlin，序列化規則可以在 JVM 上測。
 */
data class SavedHost(
    val name: String,
    val address: String,
    val displayId: String? = null
)

object SavedHosts {
    /** 最多記幾台；超過就把最舊的（清單尾巴）丟掉 */
    const val MAX_HOSTS = 12

    /**
     * 把位址裡的 token 參數拿掉，其他查詢參數留著。
     * 使用者貼上帶 token 的網址連線時，存下來的只能是沒有 token 的版本。
     */
    fun stripToken(address: String): String {
        val text = address.trim()
        val queryStart = text.indexOf('?')
        if (queryStart < 0) return text
        val base = text.substring(0, queryStart)
        val kept = text.substring(queryStart + 1)
            .split('&')
            .filter { it.isNotEmpty() && !it.substringBefore('=').equals("token", ignoreCase = true) }
        return if (kept.isEmpty()) base else base + "?" + kept.joinToString("&")
    }

    /** 沒給名稱時，從位址猜一個：主機部分（去掉協定、埠和路徑） */
    fun defaultName(address: String): String {
        val withoutScheme = stripToken(address).substringAfter("://", stripToken(address))
        val host = withoutScheme.substringBefore('/').substringBefore('?').substringBefore(':')
        return host.ifBlank { stripToken(address) }
    }

    /**
     * 把一台主機放進清單最前面（最近使用的在最上面）。
     * 同一個位址已經在清單裡就更新它、不重複：名稱有給新的才換，
     * 螢幕 id 有給新的才換，沒給就留舊的。
     */
    /** 裝置身分：正規化 origin；解析不了就退回拿掉 token 的原字串 */
    fun identity(address: String): String =
        Discovery.normalizeOrigin(address) ?: stripToken(address)

    fun upsert(hosts: List<SavedHost>, host: SavedHost): List<SavedHost> {
        val address = identity(host.address)
        if (address.isEmpty()) return hosts
        val existing = hosts.firstOrNull { identity(it.address) == address }
        val merged = SavedHost(
            name = host.name.trim().ifBlank { existing?.name ?: defaultName(address) },
            address = address,
            displayId = host.displayId?.trim()?.takeIf { it.isNotEmpty() } ?: existing?.displayId
        )
        return (listOf(merged) + hosts.filter { identity(it.address) != address })
            .take(MAX_HOSTS)
    }

    fun remove(hosts: List<SavedHost>, address: String): List<SavedHost> =
        hosts.filter { identity(it.address) != identity(address) }

    fun find(hosts: List<SavedHost>, address: String): SavedHost? =
        hosts.firstOrNull { identity(it.address) == identity(address) }

    // ---- 序列化 ----
    // 一台一行，欄位用 tab 分開；欄位裡的反斜線、tab、換行跳脫成 \\、\t、\n。
    // 讀不回來的行直接跳過，不要因為一筆壞資料整份清單都不見。

    fun serialize(hosts: List<SavedHost>): String =
        hosts.joinToString("\n") { host ->
            listOf(host.name, host.address, host.displayId.orEmpty())
                .joinToString("\t") { escape(it) }
        }

    fun deserialize(text: String?): List<SavedHost> {
        if (text.isNullOrEmpty()) return emptyList()
        val out = ArrayList<SavedHost>()
        for (line in text.split('\n')) {
            if (line.isEmpty()) continue
            val fields = line.split('\t').map { unescape(it) }
            if (fields.size < 2) continue
            val address = identity(fields[1])
            if (address.isEmpty() || out.any { it.address == address }) continue
            out += SavedHost(
                name = fields[0].trim().ifBlank { defaultName(address) },
                address = address,
                displayId = fields.getOrNull(2)?.trim()?.takeIf { it.isNotEmpty() }
            )
            if (out.size >= MAX_HOSTS) break
        }
        return out
    }

    private fun escape(field: String): String = buildString(field.length) {
        for (char in field) {
            when (char) {
                '\\' -> append("\\\\")
                '\t' -> append("\\t")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                else -> append(char)
            }
        }
    }

    private fun unescape(field: String): String {
        if (!field.contains('\\')) return field
        val out = StringBuilder(field.length)
        var i = 0
        while (i < field.length) {
            val char = field[i]
            if (char == '\\' && i + 1 < field.length) {
                when (field[i + 1]) {
                    't' -> out.append('\t')
                    'n' -> out.append('\n')
                    'r' -> out.append('\r')
                    '\\' -> out.append('\\')
                    else -> {
                        out.append(char)
                        out.append(field[i + 1])
                    }
                }
                i += 2
            } else {
                out.append(char)
                i += 1
            }
        }
        return out.toString()
    }
}
