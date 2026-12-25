package com.taildesk.mobile

import com.taildesk.mobile.HostRows.State
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HostRowsTest {
    private val tailnet = SavedHost("mac", "https://mac.tail1234.ts.net:7443")
    private val lan = SavedHost("lan", "http://192.168.1.10:7444")
    private val offline = Discovery.ProbeResult(online = false)

    @Test
    fun returningFromAQuickConnectionChecksANewlySavedComputer() {
        val answers = mapOf(tailnet.address to offline)
        assertFalse(HostRows.needsProbe(listOf(tailnet), answers, stale = false))
        assertTrue(HostRows.needsProbe(listOf(tailnet, lan), answers, stale = false))
        assertTrue(HostRows.needsProbe(listOf(tailnet), answers, stale = true))
    }

    @Test
    fun withoutTailscaleAComputerIsWaitingNotOffline() {
        assertEquals(State.WAITING_FOR_TAILSCALE, HostRows.state(tailnet, offline, tailscaleUp = false, waking = false))
        assertEquals(State.WAITING_FOR_TAILSCALE, HostRows.state(tailnet, null, tailscaleUp = false, waking = false))
        assertEquals(State.OFFLINE, HostRows.state(tailnet, offline, tailscaleUp = true, waking = false))
        assertEquals(State.OFFLINE, HostRows.state(lan, offline, tailscaleUp = false, waking = false))
        // 路由器上的 Tailscale 手機看不到，但電腦有回答就是在線
        val answer = Discovery.ProbeResult(online = true)
        assertEquals(State.ONLINE, HostRows.state(tailnet, answer, tailscaleUp = false, waking = false))
    }

    @Test
    fun theOtherStates() {
        assertEquals(State.CHECKING, HostRows.state(lan, null, tailscaleUp = true, waking = false))
        assertEquals(State.WAKING, HostRows.state(lan, offline, tailscaleUp = true, waking = true))
        val viewing = Discovery.ProbeResult(online = true, viewing = true)
        assertEquals(State.VIEWING, HostRows.state(lan, viewing, tailscaleUp = true, waking = true))
        val pairing = Discovery.ProbeResult(online = true, needsPairing = true)
        assertEquals(State.NEEDS_PAIRING, HostRows.state(lan, pairing, tailscaleUp = true, waking = false))
        assertEquals(State.ONLINE, HostRows.state(lan, pairing, tailscaleUp = true, waking = false, hasToken = true))
    }

    @Test
    fun onlineComesFirstAndEachGroupKeepsItsOrder() {
        val hosts = ('a'..'e').map { SavedHost("$it", "http://192.168.1.${it - 'a' + 1}:7444") }
        val known = mapOf(
            hosts[1].address to Discovery.ProbeResult(online = true),
            hosts[3].address to Discovery.ProbeResult(online = true),
            hosts[0].address to offline
        )
        assertEquals("bdace", HostRows.ordered(hosts, known).joinToString("") { it.name })
        assertEquals("abcde", HostRows.ordered(hosts, emptyMap()).joinToString("") { it.name })
    }

    @Test
    fun columnsFollowTheWidth() {
        // S24 Ultra 直放、橫放，Tab S9 直放、橫放
        assertEquals(listOf(1, 2, 2, 3), listOf(412, 832, 800, 1280).map(HostRows::columns))
        assertEquals(listOf(1, 2), listOf(599, 600).map(HostRows::columns))
    }

    @Test
    fun theDemoListHasFifteenComputersThatCannotBeReal() {
        val demo = HostRows.demo()
        assertEquals(15, demo.map { it.first.address }.toSet().size)
        assertTrue(demo.all { it.first.address.contains(".example.ts.net") })
        assertTrue(demo.any { it.second.online } && demo.any { !it.second.online })
    }
}
