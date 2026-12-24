// SPDX-License-Identifier: AGPL-3.0-only

package com.taildesk.mobile

import org.json.JSONArray
import org.json.JSONException
import java.io.IOException

/** 找到、但還沒加進「我的裝置」的一台電腦（Tailscale 匯入或主機的 `/api/peers`） */
data class FoundHost(val host: SavedHost, val online: Boolean)

/**
 * 從任何一台連過的主機讀整個 tailnet 的 TailRemote 電腦：`GET /api/peers`。
 * 主機 2.4.0 起才給經 Tailscale 來的觀看端；Direct 模式和舊版回 403，更舊的回 404，都當成「這台不提供」。
 * 除了 [fetch] 以外都是純邏輯。
 */
object PeerList {
    /** 主機會先把每台電腦探測一遍才回答，所以比一般請求等得久 */
    const val TIMEOUT_MS = 15_000

    private val FIRST_VERSION = listOf(2, 4, 0)

    fun offeredBy(address: String, hostVersion: String): Boolean {
        if (!SavedHosts.identity(address).startsWith("https://")) return false
        val parts = hostVersion.trim().removePrefix("v").split('.')
            .map { part -> part.takeWhile { it.isDigit() }.toIntOrNull() ?: return false }
        for (i in FIRST_VERSION.indices) {
            val part = parts.getOrElse(i) { 0 }
            if (part != FIRST_VERSION[i]) return part > FIRST_VERSION[i]
        }
        return true
    }

    /**
     * 阻塞呼叫，放背景執行緒。不提供、逾時或讀不懂都回 null。
     * 只收和 [address] 同一個 tailnet 的電腦：主機說的話不能讓別處的位址混進清單。
     */
    fun fetch(
        address: String,
        timeoutMs: Int = TIMEOUT_MS,
        tailnet: String? = Discovery.tailnetSuffixFromStatusUrl(address)
    ): List<FoundHost>? {
        val conn = TailRemoteApiClient(address).openWithOrigin("/api/peers", "GET", sendCookies = false)
        conn.readTimeout = timeoutMs
        return try {
            if (conn.responseCode != 200) return null
            parse(JSONArray(conn.inputStream.bufferedReader().use { it.readText() }), tailnet)
        } catch (e: IOException) {
            null
        } catch (e: JSONException) {
            null
        } finally {
            conn.disconnect()
        }
    }

    /** 每一列的位址要在 [tailnet] 裡、MAC 要合法才用；壞掉的一列跳過，不影響其他列 */
    fun parse(rows: JSONArray, tailnet: String?): List<FoundHost> {
        val out = LinkedHashMap<String, FoundHost>()
        if (tailnet == null) return emptyList()
        for (i in 0 until rows.length()) {
            val row = rows.optJSONObject(i) ?: continue
            fun text(name: String) = if (row.isNull(name)) "" else row.optString(name).trim()
            val url = text("url").ifEmpty { "https://${text("dns")}:7443" }
            val address = Discovery.normalizeOrigin(url)?.takeIf { it.startsWith("https://") } ?: continue
            if (!Discovery.isValidDnsHost(address.substringAfter("://").substringBefore(':'))) continue
            if (Discovery.tailnetSuffixFromStatusUrl(address) != tailnet) continue
            val mac = Discovery.normalizeMac(text("mac"))
            val subnet = Discovery.normalizeSubnet(text("subnet"))
            val broadcast = text("broadcast").takeIf { Discovery.isValidBroadcast(it, subnet.orEmpty()) }
            out.putIfAbsent(
                address,
                FoundHost(
                    SavedHost(
                        name = text("name").ifEmpty { SavedHosts.defaultName(address) },
                        address = address,
                        mac = mac,
                        broadcast = broadcast.takeIf { mac != null },
                        subnet = subnet.takeIf { mac != null }
                    ),
                    online = row.optBoolean("available", false)
                )
            )
        }
        return out.values.toList()
    }

    /** 拿掉已經存的和使用者不要的（[ignored] 放的是位址），在線的排前面 */
    fun unknown(found: List<FoundHost>, saved: List<SavedHost>, ignored: Set<String> = emptySet()): List<FoundHost> =
        found.filter { SavedHosts.find(saved, it.host.address) == null && it.host.address !in ignored }
            .sortedWith(compareBy({ !it.online }, { it.host.name.lowercase() }))
}
