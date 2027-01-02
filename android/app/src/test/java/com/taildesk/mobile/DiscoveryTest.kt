// SPDX-License-Identifier: AGPL-3.0-only

package com.taildesk.mobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DiscoveryTest {

    @Test
    fun suffixLearnedOnlyFromTsNetStatusUrl() {
        assertEquals(
            "tail1234.ts.net",
            Discovery.tailnetSuffixFromStatusUrl("https://desk1.tail1234.ts.net:7443")
        )
        assertNull(Discovery.tailnetSuffixFromStatusUrl("https://example.com:7443"))
        assertNull(Discovery.tailnetSuffixFromStatusUrl(""))
    }

    @Test
    fun candidateOriginValidatesShortName() {
        assertEquals(
            "https://desk2.tail1234.ts.net:7443",
            Discovery.candidateOrigin("Desk2", "tail1234.ts.net")
        )
        assertNull(Discovery.candidateOrigin("a.b", "tail1234.ts.net"))
        assertNull(Discovery.candidateOrigin("-bad", "tail1234.ts.net"))
        assertNull(Discovery.candidateOrigin("desk2", "example.com"))
        assertNull(Discovery.candidateOrigin("desk2", "tail..ts.net"))
        assertNull(Discovery.candidateOrigin("desk2", "-tail.ts.net"))
        assertNull(Discovery.candidateOrigin("desk2", "tail-.ts.net"))
    }

    @Test
    fun normalizeOriginDedupesSameHost() {
        val expected = "https://desk1.tail1234.ts.net:7443"
        assertEquals(expected, Discovery.normalizeOrigin("https://DESK1.tail1234.ts.net:7443/"))
        assertEquals(
            expected,
            Discovery.normalizeOrigin("https://desk1.tail1234.ts.net:7443/?token=secret")
        )
        assertEquals(expected, Discovery.normalizeOrigin("desk1.tail1234.ts.net:7443"))
        assertEquals(
            "https://desk1.tail1234.ts.net",
            Discovery.normalizeOrigin("https://desk1.tail1234.ts.net:443")
        )
        assertEquals(
            "http://192.168.1.10:7444",
            Discovery.normalizeOrigin("192.168.1.10:7444/")
        )
        assertNull(Discovery.normalizeOrigin(""))
        // 同一台不同寫法在已存清單只留一份
        val hosts = SavedHosts.upsert(
            SavedHosts.upsert(
                emptyList(),
                SavedHost("a", "https://DESK1.tail1234.ts.net:7443/")
            ),
            SavedHost("b", "desk1.tail1234.ts.net:7443?token=x")
        )
        assertEquals(1, hosts.size)
        assertEquals(expected, hosts[0].address)
    }

    @Test
    fun extractTokenParsesQuery() {
        assertEquals(
            "a b+c",
            Discovery.extractToken("http://192.168.1.10:7444/?Token=a%20b%2Bc")
        )
        assertNull(Discovery.extractToken("http://192.168.1.10:7444/?xtoken=nope"))
        assertEquals(
            "t",
            Discovery.extractToken("http://192.168.1.10:7444/?x=1&token=t&y=2")
        )
        assertNull(Discovery.extractToken("https://desk1.tail1234.ts.net:7443"))
        assertNull(Discovery.extractToken("http://192.168.1.10:7444/?token="))
        assertEquals(
            "A3K9M7",
            Discovery.extractToken("http://192.168.1.10:7444/t/A3K9M7")
        )
        assertEquals(
            "A3K9M7",
            Discovery.extractToken("http://192.168.1.10:7444/T/A3K9M7?id=test#frag")
        )
        assertEquals(
            "ao-klm7",
            Discovery.extractToken("192.168.1.10:7444/t/ao-klm7")
        )
        assertNull(Discovery.extractToken("http://192.168.1.10:7444/t/pair"))
        assertNull(Discovery.extractToken("http://192.168.1.10:7444/T/pair"))
        assertNull(Discovery.extractToken("http://192.168.1.10:7444/t/"))
        assertNull(Discovery.extractToken("http://192.168.1.10:7444/t/A3K9M7/"))
        assertNull(Discovery.extractToken("http://192.168.1.10:7444/T/A3K9M7/extra"))
        assertNull(Discovery.extractToken("/t/A3K9M7"))
    }

    @Test
    fun apiDevicesFilterDesktopAndDedupe() {
        val devices = listOf(
            Discovery.ApiDevice("desk2.tail1234.ts.net", "desk2", "macOS", true),
            Discovery.ApiDevice("phone.tail1234.ts.net", "phone", "iOS", true),
            Discovery.ApiDevice("desk1.tail1234.ts.net", "desk1", "macos", true),
            Discovery.ApiDevice("desk1.tail1234.ts.net", "desk1", "macos", true),
            Discovery.ApiDevice("", "noname", "linux", false)
        )
        assertEquals(
            listOf("desk1", "desk2"),
            Discovery.desktopCandidates(devices).map { it.displayName }
        )
    }

    @Test
    fun normalizeMacAcceptsColonAndDash() {
        assertEquals("AA:BB:CC:DD:EE:01", Discovery.normalizeMac("aa:bb:cc:dd:ee:01"))
        assertEquals("AA:BB:CC:DD:EE:01", Discovery.normalizeMac("AA-BB-CC-DD-EE-01"))
        assertNull(Discovery.normalizeMac("00:00:00:00:00:00"))
        assertNull(Discovery.normalizeMac("FF:FF:FF:FF:FF:FF"))
        assertNull(Discovery.normalizeMac("aa:bb:cc"))
        // multicast MAC：WoL 無效
        assertNull(Discovery.normalizeMac("01:00:5e:00:00:01"))
    }

    @Test
    fun wakeTargetPrefersPhysicalInterfaceWithSubnet() {
        val lan = listOf(
            Discovery.LanInterface(mac = "bad", broadcast = "192.168.1.255"),
            Discovery.LanInterface(mac = "aa:bb:cc:dd:ee:01", broadcast = "127.0.0.1"),
            // Docker 虛擬介面排在實體網卡前面也不能選它
            Discovery.LanInterface(
                mac = "02:42:ac:11:00:02", ip = "172.17.0.1",
                broadcast = "172.17.255.255", subnet = "172.17.0.0/16"
            ),
            Discovery.LanInterface(
                mac = "3c:22:fb:aa:bb:02", ip = "10.0.0.8",
                broadcast = "10.0.0.255", subnet = "10.0.0.0/24"
            )
        )
        assertEquals(
            Discovery.WakeTarget("3C:22:FB:AA:BB:02", "10.0.0.255", "10.0.0.0/24"),
            Discovery.wakeTarget(lan)
        )
        assertTrue(Discovery.isValidBroadcast("255.255.255.255"))
        assertFalse(Discovery.isValidBroadcast("0.0.0.0"))
        assertFalse(Discovery.isValidBroadcast("0.1.2.255"))
        assertFalse(Discovery.isValidBroadcast("224.0.0.1"))
        assertTrue(Discovery.isValidBroadcast("192.168.1.255", "192.168.1.8/24"))
        assertFalse(Discovery.isValidBroadcast("192.168.1.8", "192.168.1.0/24"))
        assertFalse(Discovery.isValidBroadcast("192.168.2.255", "192.168.1.0/24"))
        assertEquals("192.168.1.0/24", Discovery.normalizeSubnet("192.168.1.8/24"))
    }

    @Test
    fun pickRelayHostsOrdersSameLanFirstAndExcludesSelf() {
        val target = SavedHost(
            "desk1", "https://desk1.tail1.ts.net:7443",
            mac = "3C:22:FB:AA:BB:02", broadcast = "192.168.1.255",
            subnet = "192.168.1.0/24"
        )
        val hosts = listOf(
            target,
            SavedHost(
                "work", "https://work.tail1.ts.net:7443",
                broadcast = "10.9.0.255", subnet = "10.9.0.0/24"
            ),
            SavedHost("lan", "http://192.168.1.9:7443"),
            SavedHost(
                "home", "HTTPS://home.tail1.ts.net:7443",
                broadcast = "192.168.1.255", subnet = "192.168.1.9/24"
            ),
            // 同機另一個 entry：MAC 相同，不能當自己的 relay
            SavedHost(
                "desk1 lan", "https://desk1-lan.tail1.ts.net:7443",
                mac = "3c-22-fb-aa-bb-02"
            ),
            SavedHost("down", "https://down.tail1.ts.net:7443")
        )
        val results = hosts.associate { host ->
            host.address to Discovery.ProbeResult(
                online = host.name != "desk1" && host.name != "down",
                needsPairing = host.name == "lan",
                deviceName = if (host.name == "desk1 lan") "desk1" else host.name
            )
        }
        assertEquals(
            listOf("home", "work"),
            Discovery.pickRelayHosts(hosts, results, target).map { it.name }
        )
    }

    @Test
    fun wakeablePeerMatchRequiresUniqueNameAndNoExistingMac() {
        val peer = Discovery.WakeablePeer(
            name = "MacBook Pro", mac = "3c:22:fb:aa:bb:02",
            broadcast = "192.168.1.255", subnet = "192.168.1.0/24"
        )
        val dup = listOf(
            SavedHost("MacBook Pro", "https://a.ts.net:7443"),
            SavedHost("macbook pro", "https://b.ts.net:7443")
        )
        assertNull(Discovery.wakeablePeerMatch(dup, listOf(peer), peer))
        val saved = listOf(dup[0])
        assertEquals(
            "https://a.ts.net:7443",
            Discovery.wakeablePeerMatch(saved, listOf(peer), peer)?.address
        )
        val withMac = listOf(saved[0].copy(mac = "AA:BB:CC:DD:EE:01"))
        assertNull(Discovery.wakeablePeerMatch(withMac, listOf(peer), peer))
        assertNull(
            Discovery.wakeablePeerMatch(saved, listOf(peer), peer, "https://a.ts.net:7443")
        )
        assertNull(Discovery.wakeablePeerMatch(saved, listOf(peer, peer), peer))
    }

    @Test
    fun wakeResponseRequiresOkTrue() {
        assertEquals("desk2", Discovery.wakeSentVia(true, "desk2"))
        assertNull(Discovery.wakeSentVia(false, "desk2"))
        assertNull(Discovery.wakeSentVia(null, "desk2"))
    }
}
