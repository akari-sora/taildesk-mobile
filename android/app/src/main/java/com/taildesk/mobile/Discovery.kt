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
