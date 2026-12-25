// SPDX-License-Identifier: AGPL-3.0-only

package com.taildesk.mobile

/** 「我的裝置」一列要顯示什麼、排在哪裡。純邏輯，畫面在 [ConnectPage] */
object HostRows {
    enum class State { CHECKING, WAITING_FOR_TAILSCALE, ONLINE, VIEWING, NEEDS_PAIRING, OFFLINE, WAKING }

    /** A quick session can add a computer after the last round finished. */
    fun needsProbe(hosts: List<SavedHost>, answers: Map<String, Discovery.ProbeResult>, stale: Boolean): Boolean =
        stale || hosts.any { it.address !in answers }

    /**
     * @param answer 這一輪的答案；還沒回來是 null
     * @param tailscaleUp 手機上看得到 Tailscale 的位址
     * @param hasToken 這台的 token 存著：探測不帶 token，所以主機回 401 只代表它在線
     */
    fun state(
        host: SavedHost, answer: Discovery.ProbeResult?, tailscaleUp: Boolean, waking: Boolean, hasToken: Boolean = false
    ): State = when {
        answer?.online == true -> when {
            answer.needsPairing && !hasToken -> State.NEEDS_PAIRING
            answer.viewing -> State.VIEWING
            else -> State.ONLINE
        }
        waking -> State.WAKING
        // 沒有 Tailscale 就問不到，不能說它離線
        !tailscaleUp && SavedHosts.needsTailscale(host.address) -> State.WAITING_FOR_TAILSCALE
        answer == null -> State.CHECKING
        else -> State.OFFLINE
    }

    /** 在線的在前面，兩組裡面都照最近使用排。[known] 是每台最近一次的答案，新的一輪還沒回來時清單不會跳 */
    fun ordered(hosts: List<SavedHost>, known: Map<String, Discovery.ProbeResult>): List<SavedHost> =
        hosts.sortedBy { known[it.address]?.online != true }

    fun columns(widthDp: Int): Int = when {
        widthDp >= 960 -> 3
        widthDp >= 600 -> 2
        else -> 1
    }

    /** 示範模式用的 15 台假電腦：不會存、不會探測，網域是文件專用的 */
    fun demo(): List<Pair<SavedHost, Discovery.ProbeResult>> {
        val names = listOf(
            "MacBook Pro", "MacBook Air", "Work Mac 1", "Work Mac 2", "Work Mac 3",
            "Work Mac 4", "Work Mac 5", "Work Mac 6", "Work Mac 7", "Work Mac 8",
            "Work Mac 9", "Windows Desktop", "Windows Laptop", "Render PC", "Linux Server"
        )
        return names.mapIndexed { i, name ->
            SavedHost(name, "https://demo${i + 1}.example.ts.net:7443", mac = "00:00:5E:00:53:%02X".format(i + 1)) to
                Discovery.ProbeResult(online = i % 4 != 3, latencyMs = 8L + i * 3, viewing = i == 0)
        }
    }
}
