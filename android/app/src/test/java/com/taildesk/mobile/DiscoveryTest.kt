// SPDX-License-Identifier: AGPL-3.0-only

package com.taildesk.mobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DiscoveryTest {

    @Test
    fun suffixLearnedOnlyFromTsNetStatusUrl() {
        assertEquals(
            "tail1234.ts.net",
            Discovery.tailnetSuffixFromStatusUrl("https://mac8.tail1234.ts.net:7443")
        )
        assertNull(Discovery.tailnetSuffixFromStatusUrl("https://example.com:7443"))
        assertNull(Discovery.tailnetSuffixFromStatusUrl(""))
    }

    @Test
    fun candidateOriginValidatesShortName() {
        assertEquals(
            "https://mac9.tail1234.ts.net:7443",
            Discovery.candidateOrigin("Mac9", "tail1234.ts.net")
        )
        assertNull(Discovery.candidateOrigin("a.b", "tail1234.ts.net"))
        assertNull(Discovery.candidateOrigin("-bad", "tail1234.ts.net"))
        assertNull(Discovery.candidateOrigin("mac9", "example.com"))
        assertNull(Discovery.candidateOrigin("mac9", "tail..ts.net"))
        assertNull(Discovery.candidateOrigin("mac9", "-tail.ts.net"))
        assertNull(Discovery.candidateOrigin("mac9", "tail-.ts.net"))
    }

    @Test
    fun normalizeOriginDedupesSameHost() {
        val expected = "https://mac8.tail1234.ts.net:7443"
        assertEquals(expected, Discovery.normalizeOrigin("https://MAC8.tail1234.ts.net:7443/"))
        assertEquals(
            expected,
            Discovery.normalizeOrigin("https://mac8.tail1234.ts.net:7443/?token=secret")
        )
        assertEquals(expected, Discovery.normalizeOrigin("mac8.tail1234.ts.net:7443"))
        assertEquals(
            "https://mac8.tail1234.ts.net",
            Discovery.normalizeOrigin("https://mac8.tail1234.ts.net:443")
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
                SavedHost("a", "https://MAC8.tail1234.ts.net:7443/")
            ),
            SavedHost("b", "mac8.tail1234.ts.net:7443?token=x")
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
        assertNull(Discovery.extractToken("https://mac8.tail1234.ts.net:7443"))
        assertNull(Discovery.extractToken("http://192.168.1.10:7444/?token="))
    }

    @Test
    fun apiDevicesFilterDesktopAndDedupe() {
        val devices = listOf(
            Discovery.ApiDevice("mac9.tail1234.ts.net", "mac9", "macOS", true),
            Discovery.ApiDevice("phone.tail1234.ts.net", "phone", "iOS", true),
            Discovery.ApiDevice("mac8.tail1234.ts.net", "mac8", "macos", true),
            Discovery.ApiDevice("mac8.tail1234.ts.net", "mac8", "macos", true),
            Discovery.ApiDevice("", "noname", "linux", false)
        )
        assertEquals(
            listOf("mac8", "mac9"),
            Discovery.desktopCandidates(devices).map { it.displayName }
        )
    }

    @Test
    fun mergeImportedKeepsSavedAndAddsNew() {
        val saved = listOf(
            SavedHost("My Mac", "https://mac8.tail1234.ts.net:7443", "display-1")
        )
        val imported = listOf(
            Discovery.ApiDevice("mac8.tail1234.ts.net", "mac8", "macOS", true),
            Discovery.ApiDevice("mac9.tail1234.ts.net", "mac9", "macOS", true)
        )
        val merged = Discovery.mergeImported(
            saved, imported, setOf("https://mac9.tail1234.ts.net:7443")
        )
        assertEquals(2, merged.size)
        assertEquals("My Mac", merged[0].name)
        assertEquals("display-1", merged[0].displayId)
        assertEquals("mac9", merged[1].name)
        assertTrue(Discovery.isTailRemoteDevice("tailremote"))
    }

    @Test
    fun mergeImportedSkipsUnconfirmedAndRespectsCap() {
        // 未探測確認的不存，不會灌滿清單
        val imported = (1..20).map {
            Discovery.ApiDevice("mac$it.tail1234.ts.net", "mac$it", "macOS", true)
        }
        val none = Discovery.mergeImported(emptyList(), imported, emptySet())
        assertEquals(0, none.size)
        // 全部確認也只到上限，且已存的連過裝置不被擠掉
        val saved = listOf(SavedHost("Mine", "https://mine.tail1234.ts.net:7443"))
        val confirmed = imported.mapNotNull { it.probeOrigin }.toSet()
        val merged = Discovery.mergeImported(saved, imported, confirmed)
        assertEquals(SavedHosts.MAX_HOSTS, merged.size)
        assertEquals("Mine", merged[0].name)
    }
}
