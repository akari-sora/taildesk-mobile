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
        val broadcast: String = ""
    )

    /** MAC 正規化成 AA:BB:…；接受 : 或 - 分隔，全 0／全 FF 回 null */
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
        if (bytes.all { it == 0 } || bytes.all { it == 0xFF }) return null
        return bytes.joinToString(":") { "%02X".format(it) }
    }

    /** broadcast 合法 IPv4 且不是 0.0.0.0／127.x（比照上游） */
    fun isValidBroadcast(ip: String): Boolean {
        val parts = ip.trim().split('.')
        if (parts.size != 4) return false
        val octets = IntArray(4)
        for (i in parts.indices) {
            val v = parts[i].toIntOrNull() ?: return false
            if (v !in 0..255 || parts[i] != v.toString()) return false
            octets[i] = v
        }
        return !(octets.all { it == 0 }) && octets[0] != 127
    }

    /** 從 LAN 清單挑喚醒目標：第一個 MAC 與 broadcast 都合法的，回 (MAC, broadcast) */
    fun wakeTarget(lan: List<LanInterface>): Pair<String, String>? {
        for (iface in lan) {
            val mac = normalizeMac(iface.mac) ?: continue
            if (isValidBroadcast(iface.broadcast)) return mac to iface.broadcast.trim()
        }
        return null
    }

    /**
     * 挑一台在線已存 host 幫忙送 magic packet：不能是目標自己、要在線、
     * 不能是 Direct 路徑（上游 /api/wake 對 Direct 回 403）、要是 https。
     * 沒有回 null，UI 明確提示先讓任一台裝置在線。
     */
    fun pickRelayHost(
        hosts: List<SavedHost>,
        results: Map<String, ProbeResult>,
        targetAddress: String
    ): SavedHost? = hosts.firstOrNull { host ->
        val result = results[host.address]
        host.address != targetAddress &&
            host.address.startsWith("https://") &&
            result?.online == true && !result.needsPairing
    }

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

    /** 短名 + suffix 組候選 origin；短名只接受單一 DNS label */
    fun candidateOrigin(shortName: String, suffix: String): String? {
        val name = shortName.trim().lowercase()
        val cleanSuffix = suffix.trim().trim('.').lowercase()
        if (name.isEmpty() || name.length > 63 || name.startsWith('-') || name.endsWith('-')) return null
        if (!name.all { it.isLetterOrDigit() && it.code < 128 || it == '-' }) return null
        if (!cleanSuffix.endsWith(".ts.net")) return null
        if (!cleanSuffix.all { it.isLetterOrDigit() && it.code < 128 || it == '-' || it == '.' }) return null
        return "https://$name.$cleanSuffix:7443"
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
                if (host.isEmpty() || !host.contains('.')) return null
                if (!host.all { it.isLetterOrDigit() && it.code < 128 || it == '-' || it == '.' }) return null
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
     * 把 API 匯入的裝置併進已存清單：同 origin 已存在就保留已存的
     * （名稱、螢幕選擇不被蓋掉），新的加在後面。回傳合併後清單。
     */
    fun mergeImported(saved: List<SavedHost>, imported: List<ApiDevice>): List<SavedHost> {
        var result = saved
        for (device in desktopCandidates(imported)) {
            val origin = device.probeOrigin ?: continue
            if (SavedHosts.find(result, origin) != null) continue
            result = result + SavedHost(name = device.displayName, address = origin)
            if (result.size >= SavedHosts.MAX_HOSTS) break
        }
        return result.take(SavedHosts.MAX_HOSTS)
    }
}
