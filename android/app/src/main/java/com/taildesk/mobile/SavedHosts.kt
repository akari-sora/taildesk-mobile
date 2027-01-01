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
    val displayId: String? = null,
    /** Wake-on-LAN 用的 MAC（正規化後）；還沒學到是 null。不是 secret */
    val mac: String? = null,
    /** WoL broadcast 位址；還沒學到是 null */
    val broadcast: String? = null,
    /** WoL subnet（正規化 CIDR）；挑同 LAN relay 用，還沒學到是 null */
    val subnet: String? = null
)

object SavedHosts {
    /** 最多記幾台。滿了就不收新的（[isFull]），已經在清單裡的不會被擠掉 */
    const val MAX_HOSTS = 100

    /**
     * 把位址裡的 token 參數拿掉，其他查詢參數留著。
     * 使用者貼上帶 token 的網址連線時，存下來的只能是沒有 token 的版本。
     */
    fun stripToken(address: String): String {
        val text = address.trim()
        val fragStart = text.indexOf('#')
        val withoutFrag = if (fragStart < 0) text else text.substring(0, fragStart)
        val frag = if (fragStart < 0) "" else text.substring(fragStart)
        val queryStart = withoutFrag.indexOf('?')
        val beforeQuery = if (queryStart < 0) withoutFrag else withoutFrag.substring(0, queryStart)
        val base = stripPathToken(beforeQuery)
        if (queryStart < 0) return base + frag
        val kept = withoutFrag.substring(queryStart + 1)
            .split('&')
            .filter { it.isNotEmpty() && !it.substringBefore('=').equals("token", ignoreCase = true) }
        return (if (kept.isEmpty()) base else base + "?" + kept.joinToString("&")) + frag
    }

    private fun stripPathToken(beforeQuery: String): String {
        val schemeEnd = beforeQuery.indexOf("://")
        val authorityStart = if (schemeEnd >= 0) schemeEnd + 3 else 0
        val slash = beforeQuery.indexOf('/', authorityStart)
        if (slash <= authorityStart) return beforeQuery
        val path = beforeQuery.substring(slash)
        if (!path.startsWith("/t/") && !path.startsWith("/T/")) return beforeQuery
        val seg = path.substring(3)
        if (seg.isEmpty() || seg.contains('/') || seg.equals("pair", ignoreCase = true)) return beforeQuery
        return beforeQuery.substring(0, slash)
    }

    /** 沒給名稱時，從位址猜一個：主機部分（去掉協定、埠和路徑） */
    fun defaultName(address: String): String {
        val withoutScheme = stripToken(address).substringAfter("://", stripToken(address))
        val host = withoutScheme.substringBefore('/').substringBefore('?').substringBefore(':')
        return host.ifBlank { stripToken(address) }
    }

    /** 裝置身分：正規化 origin；解析不了就退回拿掉 token 的原字串 */
    fun identity(address: String): String =
        Discovery.normalizeOrigin(address) ?: stripToken(address)

    /** 清單滿了而且這個位址不在裡面：[upsert] 不會收它，呼叫端要告訴使用者 */
    fun isFull(hosts: List<SavedHost>, address: String): Boolean =
        hosts.size >= MAX_HOSTS && find(hosts, address) == null

    /**
     * 把一台主機放進清單最前面（最近使用的在最上面）。
     * 同一個位址已經在清單裡就更新它、不重複：名稱有給新的才換，
     * 螢幕 id 有給新的才換，沒給就留舊的。清單滿了（[isFull]）就原樣回傳。
     */
    fun upsert(hosts: List<SavedHost>, host: SavedHost): List<SavedHost> {
        val address = identity(host.address)
        if (address.isEmpty() || isFull(hosts, address)) return hosts
        val existing = hosts.firstOrNull { identity(it.address) == address }
        val merged = SavedHost(
            name = host.name.trim().ifBlank { existing?.name ?: defaultName(address) },
            address = address,
            displayId = host.displayId?.trim()?.takeIf { it.isNotEmpty() } ?: existing?.displayId,
            mac = host.mac?.let { Discovery.normalizeMac(it) } ?: existing?.mac,
            broadcast = host.broadcast?.trim()
                ?.takeIf { Discovery.isValidBroadcast(it, host.subnet ?: "") }
                ?: existing?.broadcast,
            subnet = host.subnet?.let { Discovery.normalizeSubnet(it) } ?: existing?.subnet
        )
        return listOf(merged) + hosts.filter { identity(it.address) != address }
    }

    /**
     * 連上一台主機之後記下它。使用者自己取的名字不會被主機報的名字蓋掉。
     * 這次實際看的是哪個螢幕不記：選好的螢幕可能只是暫時不在，退回主螢幕看一次不算改選。
     * [chosenDisplay] 是連線前就選好、還沒跟著主機存下來的那一個（沒有就是 null）。
     */
    fun afterConnect(
        hosts: List<SavedHost>,
        address: String,
        hostName: String,
        chosenDisplay: String?
    ): List<SavedHost> {
        val existing = find(hosts, address)
        return upsert(
            hosts,
            SavedHost(existing?.name ?: hostName, address, existing?.displayId ?: chosenDisplay)
        )
    }

    /** 加進確認過的電腦，排在已存的後面；已經有的略過，放不下的不加 */
    fun add(hosts: List<SavedHost>, found: List<SavedHost>): List<SavedHost> {
        var result = hosts
        for (host in found) {
            val address = identity(host.address)
            if (address.isEmpty() || find(result, address) != null || result.size >= MAX_HOSTS) continue
            result = result + host.copy(address = address)
        }
        return result
    }

    /** 改名，不動順序；空白的名字不算 */
    fun rename(hosts: List<SavedHost>, address: String, name: String): List<SavedHost> {
        val clean = name.trim().ifEmpty { return hosts }
        return hosts.map { if (identity(it.address) == identity(address)) it.copy(name = clean) else it }
    }

    /** 這個位址要先開 Tailscale 才連得到：https（Serve 模式）或 100.64/10 */
    fun needsTailscale(address: String): Boolean {
        val origin = identity(address)
        return origin.startsWith("https://") ||
            HostEndpoint.isTailscaleIpv4(origin.substringAfter("://").substringBefore(':'))
    }

    fun remove(hosts: List<SavedHost>, address: String): List<SavedHost> =
        hosts.filter { identity(it.address) != identity(address) }

    fun find(hosts: List<SavedHost>, address: String): SavedHost? =
        hosts.firstOrNull { identity(it.address) == identity(address) }

    /** 更新某台的 WoL 資訊，不改變清單順序（探測時用，不要把裝置往前跳） */
    fun withWolInfo(
        hosts: List<SavedHost>,
        address: String,
        mac: String?,
        broadcast: String?,
        subnet: String? = null,
        onlyIfNoMac: Boolean = false
    ): List<SavedHost> {
        val cleanMac = mac?.let { Discovery.normalizeMac(it) } ?: return hosts
        val cleanSubnet = subnet?.let { Discovery.normalizeSubnet(it) }
        val cleanBroadcast = broadcast?.trim()
            ?.takeIf { Discovery.isValidBroadcast(it, cleanSubnet ?: "") }
        return hosts.map { host ->
            if (identity(host.address) == identity(address) &&
                !(onlyIfNoMac && host.mac?.let { Discovery.normalizeMac(it) } != null)
            ) {
                host.copy(
                    mac = cleanMac,
                    broadcast = cleanBroadcast ?: host.broadcast,
                    subnet = cleanSubnet ?: host.subnet
                )
            } else host
        }
    }

    // ---- 序列化 ----
    // 欄位依序 name/address/displayId/mac/broadcast/subnet，後加的欄位
    // 舊版讀到只取前面幾欄：降版會遺失 MAC/broadcast/subnet（WoL 要重學），
    // 不會壞清單本身。
    // 一台一行，欄位用 tab 分開；欄位裡的反斜線、tab、換行跳脫成 \\、\t、\n。
    // 讀不回來的行直接跳過，不要因為一筆壞資料整份清單都不見。

    fun serialize(hosts: List<SavedHost>): String =
        hosts.joinToString("\n") { host ->
            listOf(
                host.name, host.address, host.displayId.orEmpty(),
                host.mac.orEmpty(), host.broadcast.orEmpty(), host.subnet.orEmpty()
            )
                .joinToString("\t") { escape(it) }
        }

    /** Probe replies update rows one at a time. Reuse the last decoded list while the preference is unchanged. */
    class Reader {
        private var previous: String? = null
        private var hosts: List<SavedHost> = emptyList()

        @Synchronized
        fun read(text: String?): List<SavedHost> {
            if (text != previous) {
                hosts = java.util.Collections.unmodifiableList(deserialize(text))
                previous = text
            }
            return hosts
        }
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
                displayId = fields.getOrNull(2)?.trim()?.takeIf { it.isNotEmpty() },
                mac = fields.getOrNull(3)?.let { Discovery.normalizeMac(it) },
                broadcast = fields.getOrNull(4)?.trim()
                    ?.takeIf {
                        Discovery.isValidBroadcast(
                            it, fields.getOrNull(5)?.trim().orEmpty()
                        )
                    },
                subnet = fields.getOrNull(5)?.let { Discovery.normalizeSubnet(it) }
            )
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
