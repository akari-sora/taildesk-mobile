package com.taildesk.mobile

import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** `/api/peers`：格式照上游 v2.4.0 的 PeerDiscovery.peersJSONPayload 和 Windows 的 registerPeersRoute */
class PeerListTest {
    @Test
    fun aHostOf240ListsTheOtherComputers() {
        FakeServer { FakeServer.Response(200, PEERS) }.use { server ->
            val found = PeerList.fetch(server.url, tailnet = TAILNET)!!
            assertEquals("/api/peers", server.requests.single().path)
            assertEquals(listOf("Work Mac", "Desk PC", "old-mac.tail1234.ts.net"), found.map { it.host.name })
            assertEquals(
                SavedHost(
                    "Work Mac", "https://work.tail1234.ts.net:7443",
                    mac = "3C:22:FB:AA:BB:01", broadcast = "192.168.1.255", subnet = "192.168.1.0/24"
                ),
                found[0].host
            )
            assertEquals(listOf(true, false, true), found.map { it.online })
            // 沒有 url 時從 dns 組；MAC 不合法就當沒有
            assertEquals("https://desk.tail1234.ts.net:7443", found[1].host.address)
            assertNull(found[1].host.mac)
            assertNull(found[1].host.broadcast)
        }
    }

    @Test
    fun olderHostsAndDirectModeSimplyDoNotOfferIt() {
        for (status in listOf(401, 403, 404, 500)) {
            FakeServer { FakeServer.Response(status, """{"error":"Tailnet access required."}""") }.use {
                assertNull(PeerList.fetch(it.url, tailnet = TAILNET))
            }
        }
        FakeServer { FakeServer.Response(200, "{}") }.use { assertNull(PeerList.fetch(it.url, tailnet = TAILNET)) }
        FakeServer { FakeServer.Response(200, "[]") }.use { assertEquals(emptyList<FoundHost>(), PeerList.fetch(it.url, tailnet = TAILNET)) }
    }

    @Test
    fun aSlowHostGetsMoreTimeThanAnOrdinaryRequestButNotForever() {
        FakeServer { FakeServer.Response(200, PEERS, delayMs = 400) }.use {
            assertEquals(3, PeerList.fetch(it.url, tailnet = TAILNET)?.size)
            assertNull(PeerList.fetch(it.url, timeoutMs = 100, tailnet = TAILNET))
        }
        assertEquals(15_000, PeerList.TIMEOUT_MS)
    }

    @Test
    fun onlyHttpsHostsFrom240AreAsked() {
        val https = "https://work.tail1234.ts.net:7443"
        for (version in listOf("2.4.0", "v2.4.0", "2.4.1", "2.10.0", "3.0", "2.4.0-beta1")) {
            assertTrue(version, PeerList.offeredBy(https, version))
        }
        for (version in listOf("2.3.2", "", "unknown", "1.9.9")) {
            assertFalse(version, PeerList.offeredBy(https, version))
        }
        assertFalse(PeerList.offeredBy("http://192.168.1.10:7444", "2.4.0"))
        assertFalse(PeerList.offeredBy("http://100.64.0.7:7444", "2.4.0"))
    }

    @Test
    fun savedAndUnwantedComputersAreNotOfferedAgain() {
        val found = PeerList.parse(JSONArray(PEERS), TAILNET)
        assertEquals(
            listOf("old-mac.tail1234.ts.net", "Work Mac", "Desk PC"),
            PeerList.unknown(found, emptyList()).map { it.host.name }
        )
        val saved = listOf(SavedHost("Mine", "https://work.tail1234.ts.net:7443"))
        assertEquals(
            listOf("Desk PC"),
            PeerList.unknown(found, saved, setOf("https://old-mac.tail1234.ts.net:7443")).map { it.host.name }
        )
    }

    @Test
    fun onlyComputersOfTheSameTailnetAreOffered() {
        val rows = JSONArray(
            """[{"name":"Mine","url":"https://work.tail1234.ts.net:7443"},
                {"name":"Elsewhere","url":"https://evil.example.com:7443"},
                {"name":"Other tailnet","url":"https://work.tail9999.ts.net:7443"},
                {"name":"Looks alike","url":"https://work.tail1234.ts.net.example.com:7443"},
                {"name":"Tail in front","url":"https://xtail1234.ts.net:7443"},
                {"name":"Other tailnet by dns","dns":"desk.tail9999.ts.net"}]"""
        )
        assertEquals(listOf("Mine"), PeerList.parse(rows, TAILNET).map { it.host.name })
        // 不知道自己在哪個 tailnet：什麼都不收
        assertEquals(emptyList<FoundHost>(), PeerList.parse(rows, null))
        FakeServer { FakeServer.Response(200, PEERS) }.use {
            assertEquals(emptyList<FoundHost>(), PeerList.fetch(it.url))
        }
    }

    private companion object {
        const val TAILNET = "tail1234.ts.net"

        const val PEERS = """[
            {"id":"1","name":"Work Mac","dns":"work.tail1234.ts.net","os":"macOS",
             "url":"https://work.tail1234.ts.net:7443","deviceType":"desktop","available":true,"canWake":true,
             "viewing":false,"mac":"3c:22:fb:aa:bb:01","broadcast":"192.168.1.255","subnet":"192.168.1.0/24",
             "latencyMs":12,"networkPath":"direct"},
            {"id":"2","name":"Desk PC","dns":"desk.tail1234.ts.net","os":"windows","url":"","available":false,
             "canWake":true,"viewing":false,"mac":"00:00:00:00:00:00","broadcast":"192.168.1.255"},
            {"id":"3","name":"","dns":"","url":"https://old-mac.tail1234.ts.net:7443/","available":true},
            {"id":"4","name":"Same again","url":"https://work.tail1234.ts.net:7443","available":false},
            {"id":"5","name":"No address","dns":null,"url":null,"available":true},
            {"id":"6","name":"Plain http","url":"http://192.168.1.9:7444","available":true},
            "not a row"]"""
    }
}
