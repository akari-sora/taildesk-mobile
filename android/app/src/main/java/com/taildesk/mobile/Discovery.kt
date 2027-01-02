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
        val needsPairing: Boolean = false,
        /** Tailnet 路徑才有：主機的 LAN 介面，WoL 靠它記 MAC */
        val lan: List<LanInterface> = emptyList()
    )

    /** `/api/device`／`/api/status` 的 `lan[]` 一列 */
    data class LanInterface(
        val mac: String = "",
        val ip: String = "",
        val broadcast: String = "",
        val subnet: String = ""
    )

    /** `/api/status` 的 `wakeablePeers[]` 一列：同 LAN 的離線裝置 */
    data class WakeablePeer(
        val name: String = "",
        val mac: String = "",
        val broadcast: String = "",
        val subnet: String = ""
    )

    /** 喚醒目標：正規化 MAC、broadcast、subnet（挑同 LAN relay 的依據） */
    data class WakeTarget(
        val mac: String,
        val broadcast: String,
        val subnet: String = ""
    )

    /**
     * MAC 正規化成 AA:BB:…；接受 : 或 - 分隔，全 0／全 FF／multicast
     * （第一 byte 最低 bit = 1，WoL 無效）回 null
     */
    fun normalizeMac(raw: String): String? {
        val text = raw.trim()
        val sep = if (text.contains(':')) ':' else '-'
        val parts = text.split(sep)
        if (parts.size != 6) return null
        val bytes = IntArray(6)
        for (i in parts.indices) {
            if (parts[i].length != 2) return null
            bytes[i] = parts[i].toIntOrNull(16) ?: return null
        }
        if (bytes.all { it == 0 } || bytes.all { it == 0xFF } || bytes[0] and 1 == 1) {
            return null
        }
        return bytes.joinToString(":") { "%02X".format(it) }
    }

    private fun parseIpv4(ip: String): IntArray? {
        val parts = ip.trim().split('.')
        if (parts.size != 4) return null
        val octets = IntArray(4)
        for (i in parts.indices) {
            val v = parts[i].toIntOrNull() ?: return null
            if (v !in 0..255 || parts[i] != v.toString()) return null
            octets[i] = v
        }
        return octets
    }

    private fun ipv4ToLong(octets: IntArray): Long =
        octets.fold(0L) { acc, v -> (acc shl 8) or v.toLong() }

    /** subnet（CIDR）正規化成 network 形式，192.168.1.8/24 -> 192.168.1.0/24 */
    fun normalizeSubnet(raw: String): String? {
        val parts = raw.trim().split('/')
        if (parts.size != 2) return null
        val prefix = parts[1].trim().toIntOrNull() ?: return null
        if (prefix !in 0..32) return null
        val addr = ipv4ToLong(parseIpv4(parts[0]) ?: return null)
        val mask = if (prefix == 0) 0L else (0xFFFFFFFFL shl (32 - prefix)) and 0xFFFFFFFFL
        val network = addr and mask
        return listOf(24, 16, 8, 0).joinToString(".") {
            ((network shr it) and 0xFF).toString()
        } + "/" + prefix
    }

    /**
     * broadcast 合法性：擋 0.x、127.x、multicast（224–239）、保留段
     * （240+，255.255.255.255 除外）。有 subnet 時必須剛好是該
     * subnet 的 broadcast，host IP 混進來會被擋；subnet 壞掉也回 false。
     */
    fun isValidBroadcast(ip: String, subnet: String = ""): Boolean {
        val octets = parseIpv4(ip) ?: return false
        if (octets[0] == 0 || octets[0] == 127 || octets[0] in 224..239) return false
        if (octets[0] >= 240 && !octets.all { it == 255 }) return false
        if (subnet.isBlank()) return true
        val normalized = normalizeSubnet(subnet) ?: return false
        val prefix = normalized.substringAfter('/').toInt()
        val mask = if (prefix == 0) 0L else (0xFFFFFFFFL shl (32 - prefix)) and 0xFFFFFFFFL
        val network = ipv4ToLong(parseIpv4(normalized.substringBefore('/')) ?: return false)
        return ipv4ToLong(octets) == (network or (mask.inv() and 0xFFFFFFFFL))
    }

    /**
     * 從 LAN 清單挑喚醒目標。虛擬介面（Docker/VM/VPN）也「合法」，
     * 所以評分不取第一個：subnet 完整、ip 在 subnet 內、
     * globally-administered MAC（實體網卡）分數高。同分取先出現的。
     */
    fun wakeTarget(lan: List<LanInterface>): WakeTarget? {
        var best: Pair<Int, WakeTarget>? = null
        for (iface in lan) {
            val mac = normalizeMac(iface.mac) ?: continue
            if (!isValidBroadcast(iface.broadcast, iface.subnet)) continue
            val subnet = normalizeSubnet(iface.subnet) ?: ""
            var score = 0
            if (subnet.isNotEmpty()) {
                score += 4
                val ip = parseIpv4(iface.ip)
                val prefix = subnet.substringAfter('/').toInt()
                val mask = if (prefix == 0) 0L
                    else (0xFFFFFFFFL shl (32 - prefix)) and 0xFFFFFFFFL
                val network = parseIpv4(subnet.substringBefore('/'))
                if (ip != null && network != null &&
                    ipv4ToLong(ip) and mask == ipv4ToLong(network)
                ) score += 2
            }
            if (mac.substring(0, 2).toInt(16) and 2 == 0) score += 1
            val target = WakeTarget(mac, iface.broadcast.trim(), subnet)
            val current = best
            if (current == null || score > current.first) best = score to target
        }
        return best?.second
    }

    /**
     * 挑能幫忙送 magic packet 的在線 host，依同 LAN 把握排序：
     * 同 subnet 最前、同 broadcast 次之、其他最後（封包可能到不了）。
     * 呼叫端依序嘗試、失敗換下一台。排除目標自己（同位址、同 MAC、
     * 探測報的名字就是目標名＝同機另一個 entry）、離線、Direct 路徑
     * （/api/wake 對 Direct 回 403）、非 https。
     */
    fun pickRelayHosts(
        hosts: List<SavedHost>,
        results: Map<String, ProbeResult>,
        target: SavedHost
    ): List<SavedHost> {
        val targetMac = target.mac?.let { normalizeMac(it) }
        val targetSubnet = target.subnet?.let { normalizeSubnet(it) } ?: ""
        fun lanScore(host: SavedHost): Int = when {
            targetSubnet.isNotEmpty() &&
                host.subnet?.let { normalizeSubnet(it) } == targetSubnet -> 2
            !target.broadcast.isNullOrBlank() &&
                host.broadcast?.trim() == target.broadcast.trim() -> 1
            else -> 0
        }
        return hosts.filter { host ->
            val result = results[host.address]
            host.address != target.address &&
                host.address.startsWith("https://", ignoreCase = true) &&
                result?.online == true && !result.needsPairing &&
                !(targetMac != null && host.mac?.let { normalizeMac(it) } == targetMac) &&
                !(target.name.isNotBlank() &&
                    result.deviceName.trim().equals(target.name.trim(), ignoreCase = true))
        }.sortedByDescending { lanScore(it) }
    }

    /**
     * wakeablePeer 的 MAC 配給哪台已存裝置。名稱配對易寫錯台，條件收緊：
     * peer 名稱唯一、已存同名唯一、目標還沒有 MAC（不覆寫）、
     * 不是目前連著的那台、peer 的 MAC/broadcast 合法。
     */
    fun wakeablePeerMatch(
        saved: List<SavedHost>,
        peers: List<WakeablePeer>,
        peer: WakeablePeer,
        excludeAddress: String = ""
    ): SavedHost? {
        val name = peer.name.trim()
        if (name.isEmpty()) return null
        if (peers.count { it.name.trim().equals(name, ignoreCase = true) } != 1) return null
        if (normalizeMac(peer.mac) == null) return null
        if (peer.broadcast.isNotBlank() &&
            !isValidBroadcast(peer.broadcast, peer.subnet)
        ) return null
        val matches = saved.filter { it.name.trim().equals(name, ignoreCase = true) }
        if (matches.size != 1) return null
        val target = matches[0]
        if (target.address == excludeAddress) return null
        if (target.mac?.let { normalizeMac(it) } != null) return null
        return target
    }

    /** `/api/wake` 回應判讀：HTTP 200 不算數，ok 必須是 true 才回 via */
    fun wakeSentVia(ok: Boolean?, via: String): String? =
        if (ok == true) via.trim() else null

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
     * 從位址取 token：先看 query 的 `token`（不分大小寫、`xtoken=` 不算），
     * 沒有再看 TailRemote 2.6+ Direct 分享／QR 路徑 `/t/<code>` 或 `/T/<code>`
     * （排除無短碼配對保留字 `pair` 與多段路徑）。值做 URL 解碼，沒有或空的回 null。
     */
    fun extractToken(address: String): String? {
        val withoutFrag = address.trim().substringBefore('#')
        val queryStart = withoutFrag.indexOf('?')
        if (queryStart >= 0) {
            val query = withoutFrag.substring(queryStart + 1)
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
        }
        val beforeQuery = if (queryStart >= 0) withoutFrag.substring(0, queryStart) else withoutFrag
        val rest = beforeQuery.substringAfter("://", beforeQuery)
        val slash = rest.indexOf('/')
        if (slash <= 0) return null
        val path = rest.substring(slash)
        val raw = when {
            path.startsWith("/t/") || path.startsWith("/T/") -> path.substring(3)
            else -> return null
        }
        if (raw.isEmpty() || raw.contains('/')) return null
        val decoded = runCatching {
            java.net.URLDecoder.decode(raw, "UTF-8")
        }.getOrDefault(raw)
        return decoded.takeIf { it.isNotEmpty() && !it.equals("pair", ignoreCase = true) }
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
}
