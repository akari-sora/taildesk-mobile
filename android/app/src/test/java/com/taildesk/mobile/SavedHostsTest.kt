package com.taildesk.mobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * [SavedHosts] 的 JVM 單元測試。位址都是文件專用或範例網域，不是真實機器。
 * 重點：token 絕對不能被存下來。
 */
class SavedHostsTest {
    @Test
    fun stripTokenRemovesOnlyTheTokenParameter() {
        assertEquals(
            "http://192.168.1.10:7443",
            SavedHosts.stripToken("http://192.168.1.10:7443?token=secret")
        )
        assertEquals(
            "http://192.168.1.10:7443?foo=1",
            SavedHosts.stripToken("http://192.168.1.10:7443?token=secret&foo=1")
        )
        assertEquals(
            "http://192.168.1.10:7443?foo=1",
            SavedHosts.stripToken("http://192.168.1.10:7443?foo=1&TOKEN=secret")
        )
        assertEquals(
            "https://host.example.ts.net:7443",
            SavedHosts.stripToken("  https://host.example.ts.net:7443  ")
        )
    }

    @Test
    fun defaultNameComesFromTheHostPart() {
        assertEquals("host.example.ts.net", SavedHosts.defaultName("https://host.example.ts.net:7443"))
        assertEquals("192.168.1.10", SavedHosts.defaultName("http://192.168.1.10:7443?token=x"))
        assertEquals("host.example.ts.net", SavedHosts.defaultName("host.example.ts.net:7443"))
    }

    @Test
    fun upsertPutsMostRecentFirstAndDeduplicates() {
        var hosts = emptyList<SavedHost>()
        hosts = SavedHosts.upsert(hosts, SavedHost("A", "https://a.example.ts.net"))
        hosts = SavedHosts.upsert(hosts, SavedHost("B", "https://b.example.ts.net"))
        assertEquals(listOf("B", "A"), hosts.map { it.name })

        // 再連 A：回到最前面，不重複；沒給新名稱和螢幕就留舊的
        hosts = SavedHosts.upsert(hosts, SavedHost("", "https://a.example.ts.net", displayId = "2"))
        assertEquals(2, hosts.size)
        assertEquals("A", hosts[0].name)
        assertEquals("2", hosts[0].displayId)

        hosts = SavedHosts.upsert(hosts, SavedHost("A renamed", "https://a.example.ts.net"))
        assertEquals("A renamed", hosts[0].name)
        assertEquals("2", hosts[0].displayId)
    }

    @Test
    fun upsertNeverStoresTheToken() {
        val hosts = SavedHosts.upsert(
            emptyList(),
            SavedHost("A", "http://192.168.1.10:7443?token=secret")
        )
        assertEquals("http://192.168.1.10:7443", hosts[0].address)
        assertFalse(SavedHosts.serialize(hosts).contains("secret"))
    }

    @Test
    fun upsertCapsTheListLength() {
        var hosts = emptyList<SavedHost>()
        for (i in 1..SavedHosts.MAX_HOSTS + 3) {
            hosts = SavedHosts.upsert(hosts, SavedHost("H$i", "https://h$i.example.ts.net"))
        }
        assertEquals(SavedHosts.MAX_HOSTS, hosts.size)
        assertEquals("H${SavedHosts.MAX_HOSTS + 3}", hosts.first().name)
    }

    @Test
    fun removeAndFindIgnoreTokenDifferences() {
        val hosts = listOf(SavedHost("A", "http://192.168.1.10:7443"))
        assertEquals("A", SavedHosts.find(hosts, "http://192.168.1.10:7443?token=x")?.name)
        assertNull(SavedHosts.find(hosts, "https://other.example.ts.net"))
        assertEquals(emptyList<SavedHost>(), SavedHosts.remove(hosts, "http://192.168.1.10:7443?token=x"))
    }

    @Test
    fun serializeRoundTripsNamesWithSpecialCharacters() {
        val hosts = listOf(
            SavedHost("辦公室\tMac\nmini\\", "https://a.example.ts.net:7443", "display-1"),
            SavedHost("B", "http://192.168.1.10:7443")
        )
        assertEquals(hosts, SavedHosts.deserialize(SavedHosts.serialize(hosts)))
    }

    @Test
    fun deserializeSkipsBrokenLinesAndTokens() {
        val text = listOf(
            "broken-line-without-tabs",
            "",
            "A\thttp://192.168.1.10:7443?token=secret\t2",
            "A again\thttp://192.168.1.10:7443\t3",
            "\thttps://b.example.ts.net\t"
        ).joinToString("\n")
        val hosts = SavedHosts.deserialize(text)
        assertEquals(2, hosts.size)
        assertEquals("http://192.168.1.10:7443", hosts[0].address)
        assertEquals("2", hosts[0].displayId)
        assertEquals("b.example.ts.net", hosts[1].name)
        assertNull(hosts[1].displayId)
        assertEquals(emptyList<SavedHost>(), SavedHosts.deserialize(null))
        assertEquals(emptyList<SavedHost>(), SavedHosts.deserialize(""))
    }

    @Test
    fun wolInfoRoundTripsAndOldLinesStillParse() {
        val hosts = listOf(
            SavedHost(
                "mac8", "https://mac8.tail1.ts.net:7443", "1",
                mac = "AA:BB:CC:DD:EE:01", broadcast = "192.168.1.255",
                subnet = "192.168.1.0/24"
            )
        )
        assertEquals(hosts, SavedHosts.deserialize(SavedHosts.serialize(hosts)))
        val old = SavedHosts.deserialize("mac8\thttps://mac8.tail1.ts.net:7443\t1")
        assertNull(old[0].mac)
        val two = hosts + SavedHost("mac9", "https://mac9.tail1.ts.net:7443")
        val updated = SavedHosts.withWolInfo(
            two, "https://mac9.tail1.ts.net:7443", "aa-bb-cc-dd-ee-02", "10.0.0.255"
        )
        assertEquals(listOf("mac8", "mac9"), updated.map { it.name })
        assertEquals("AA:BB:CC:DD:EE:02", updated[1].mac)
        assertEquals(two, SavedHosts.withWolInfo(two, two[1].address, "bad", null))
        // onlyIfNoMac 不覆寫已學到的 MAC
        assertEquals(
            hosts,
            SavedHosts.withWolInfo(
                hosts, hosts[0].address, "3c:22:fb:aa:bb:02", "10.0.0.255",
                "10.0.0.0/24", onlyIfNoMac = true
            )
        )
    }
}
