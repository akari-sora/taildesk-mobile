// SPDX-License-Identifier: AGPL-3.0-only

package com.taildesk.mobile

/**
 * 裝置發現的純邏輯，鏡射 Rust `crates/tr-proto/src/discovery.rs` 的規則。
 * 手機讀不到 Tailscale peer 清單，所以發現分兩條：已存裝置自動探測
 * `GET /api/device`，和 Tailscale API 唯讀匯入清單後再探測。
 * 這裡不碰網路、不碰儲存，JVM 上測得到。
 */
object Discovery {

    /** 一台裝置探測後的狀態。`viewing` 是主機回報「正被觀看」。 */
    data class ProbeResult(
        val online: Boolean,
        val latencyMs: Long? = null,
        val viewing: Boolean = false,
        val deviceName: String = "",
        val deviceType: String = "",
        /** 401：主機在，但這條路徑要 token（Direct/LAN），需要配對 */
        val needsPairing: Boolean = false
    )

    fun isTailRemoteDevice(service: String): Boolean = service == "tailremote"

    /** 從 `/api/status` 的 url 學 tailnet suffix；不是 *.ts.net 回 null */
    fun tailnetSuffixFromStatusUrl(url: String): String? {
        val host = url.trim()
            .substringAfter("://", url.trim())
            .substringBefore('/')
            .substringBefore(':')
            .trimEnd('.')
            .lowercase()
        if (!host.endsWith(".ts.net")) return null
        val labels = host.split('.')
        if (labels.size < 4) return null
        return labels.drop(1).joinToString(".")
    }

    /** 單一 DNS label 是否合法：1–63 字元、英數和連字號、不以連字號開頭結尾 */
    fun isValidDnsLabel(label: String): Boolean =
        label.isNotEmpty() && label.length <= 63 &&
            !label.startsWith('-') && !label.endsWith('-') &&
            label.all { it.isLetterOrDigit() && it.code < 128 || it == '-' }

    /** 完整主機名是否合法：每個 label 都合法（空 label 不算）、總長不超過 253 */
    fun isValidDnsHost(host: String): Boolean {
        val clean = host.trim().trimEnd('.')
        return clean.isNotEmpty() && clean.length <= 253 &&
            clean.split('.').all { isValidDnsLabel(it) }
    }

    /** 短名 + suffix 組候選 origin；短名和 suffix 的每個 label 都要合法 */
    fun candidateOrigin(shortName: String, suffix: String): String? {
        val name = shortName.trim().lowercase()
        val cleanSuffix = suffix.trim().trim('.').lowercase()
        if (!isValidDnsLabel(name)) return null
        if (!cleanSuffix.endsWith(".ts.net") || !isValidDnsHost(cleanSuffix)) return null
        return "https://$name.$cleanSuffix:7443"
    }

    /**
     * 把位址正規化成 origin（`scheme://host[:port]`）當已存裝置的身分：
     * scheme/host 小寫、去尾點、去路徑/query/fragment（含 token）、預設埠省略。
     * 沒寫 scheme 時照連線規則補：IPv4 補 http、其他補 https。
     * 解析不出主機回 null，呼叫端保留原字串。
     */
    fun normalizeOrigin(address: String): String? {
        val text = address.trim()
        if (text.isEmpty()) return null
        val scheme: String
        val rest: String
        val schemeEnd = text.indexOf("://")
        if (schemeEnd >= 0) {
            scheme = text.substring(0, schemeEnd).lowercase()
            rest = text.substring(schemeEnd + 3)
        } else {
            val hostPart = text.substringBefore('/').substringBefore('?').substringBefore('#')
                .substringAfterLast('@').substringBefore(':')
            val isIpv4 = hostPart.split('.').let { parts ->
                parts.size == 4 && parts.all { it.isNotEmpty() && it.all { c -> c.isDigit() } }
            }
            scheme = if (isIpv4) "http" else "https"
            rest = text
        }
        if (scheme != "http" && scheme != "https") return null
        val authority = rest.substringBefore('/').substringBefore('?').substringBefore('#')
            .substringAfterLast('@')
        val host: String
        val port: Int?
        if (authority.startsWith('[')) {
            val end = authority.indexOf(']')
            if (end < 0) return null
            host = authority.substring(0, end + 1).lowercase()
            val tail = authority.substring(end + 1)
            port = if (tail.startsWith(':')) tail.substring(1).toIntOrNull() else null
            if (tail.isNotEmpty() && port == null) return null
        } else {
            val colon = authority.lastIndexOf(':')
            val portText = if (colon >= 0) authority.substring(colon + 1) else ""
            if (colon >= 0 && portText.isNotEmpty() && portText.all { it.isDigit() }) {
                host = authority.substring(0, colon).lowercase()
                port = portText.toIntOrNull() ?: return null
            } else {
                host = authority.lowercase()
                port = null
            }
        }
        val cleanHost = host.trimEnd('.')
        if (cleanHost.isEmpty()) return null
        if (port != null && (port <= 0 || port > 65535)) return null
        val portPart = when {
            port == null -> ""
            scheme == "https" && port == 443 -> ""
            scheme == "http" && port == 80 -> ""
            else -> ":$port"
        }
        return "$scheme://$cleanHost$portPart"
    }

    /**
     * 從位址 query 取 token：參數名不分大小寫、必須整段等於 `token`
     * （`xtoken=` 不算），值做 URL 解碼。沒有或空的回 null。
     */
    fun extractToken(address: String): String? {
        val queryStart = address.indexOf('?')
        if (queryStart < 0) return null
        val query = address.substring(queryStart + 1).substringBefore('#')
        for (pair in query.split('&')) {
            val name = pair.substringBefore('=')
            if (name.equals("token", ignoreCase = true)) {
                val raw = pair.substringAfter('=', "")
                val decoded = runCatching {
                    java.net.URLDecoder.decode(raw, "UTF-8")
                }.getOrDefault(raw)
                return decoded.ifEmpty { null }
            }
        }
        return null
    }

    /** Tailscale API 回的一台裝置（只取發現需要的欄位） */
    data class ApiDevice(
        val name: String,
        val hostname: String,
        val os: String,
        val connectedToControl: Boolean
    ) {
        val isDesktop: Boolean
            get() = os.trim().lowercase() in setOf("macos", "windows", "linux")

        val probeOrigin: String?
            get() {
                val host = name.trim().trimEnd('.').lowercase()
                if (!host.contains('.') || !isValidDnsHost(host)) return null
                return "https://$host:7443"
            }

        val displayName: String
            get() = hostname.trim().ifEmpty { name.substringBefore('.').trim() }
    }

    /** 篩桌面裝置、origin 去重、依名稱排序 */
    fun desktopCandidates(devices: List<ApiDevice>): List<ApiDevice> {
        val seen = HashSet<String>()
        return devices
            .filter { it.isDesktop }
            .filter { device ->
                val origin = device.probeOrigin ?: return@filter false
                seen.add(origin)
            }
            .sortedBy { it.displayName.lowercase() }
    }

    /**
     * 把 API 匯入、且探測確認是 TailRemote 的裝置併進已存清單：
     * [confirmedOrigins] 之外的不存，避免沒跑 TailRemote 或離線的裝置
     * 灌滿上限、把連過的擠掉。同 origin 已存在就保留已存的
     * （名稱、螢幕選擇不被蓋掉），新的加在後面。
     */
    fun mergeImported(
        saved: List<SavedHost>,
        imported: List<ApiDevice>,
        confirmedOrigins: Set<String>
    ): List<SavedHost> {
        var result = saved
        for (device in desktopCandidates(imported)) {
            val origin = device.probeOrigin ?: continue
            if (origin !in confirmedOrigins) continue
            if (SavedHosts.find(result, origin) != null) continue
            if (result.size >= SavedHosts.MAX_HOSTS) break
            result = result + SavedHost(name = device.displayName, address = origin)
        }
        return result.take(SavedHosts.MAX_HOSTS)
    }
}
