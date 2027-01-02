package com.taildesk.mobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [SavedHosts] 的 JVM 單元測試。位址都是文件專用或範例網域，不是真實機器。
 * 重點：token 絕對不能被存下來。
 */
class SavedHostsTest {
    @Test
    fun aFullListIsDecodedOnceAcrossRowUpdatesUntilThePreferenceChanges() {
        val hosts = (1..SavedHosts.MAX_HOSTS).map { SavedHost("Desk $it", "https://desk$it.example") }
        val text = SavedHosts.serialize(hosts)
        val reader = SavedHosts.Reader()
        val first = reader.read(text)
        assertEquals(hosts, first)
        assertEquals(0, hosts.count { reader.read(text) !== first })
        val renamed = SavedHosts.rename(hosts, hosts.last().address, "Studio")
        assertEquals(renamed, reader.read(SavedHosts.serialize(renamed)))
        assertEquals(emptyList<SavedHost>(), reader.read(null))
        assertEquals(hosts, reader.read(text))
    }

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
        assertEquals(
            "http://192.168.1.10:7444",
            SavedHosts.stripToken("http://192.168.1.10:7444/t/A3K9M7")
        )
        assertEquals(
            "http://192.168.1.10:7444?foo=1",
            SavedHosts.stripToken("http://192.168.1.10:7444/T/A3K9M7?foo=1")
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
    fun fifteenComputersAllStay() {
        var hosts = emptyList<SavedHost>()
        for (i in 1..15) {
            hosts = SavedHosts.upsert(
                hosts,
                SavedHost("H$i", "https://h$i.example.ts.net", displayId = "$i", mac = "AA:BB:CC:DD:EE:%02X".format(i))
            )
        }
        assertEquals((15 downTo 1).map { "H$it" }, hosts.map { it.name })
        val read = SavedHosts.deserialize(SavedHosts.serialize(hosts))
        assertEquals(hosts, read)
        assertEquals("AA:BB:CC:DD:EE:01", read.last().mac)
    }

    @Test
    fun aFullListRefusesANewComputerAndKeepsEveryOldOne() {
        val full = (1..SavedHosts.MAX_HOSTS).map { SavedHost("H$it", "https://h$it.example.ts.net") }
        val new = "https://new.example.ts.net"
        assertTrue(SavedHosts.isFull(full, new))
        assertEquals(full, SavedHosts.upsert(full, SavedHost("New", new)))
        assertEquals(full, SavedHosts.afterConnect(full, new, "New", null))
        assertEquals(full, SavedHosts.add(full, listOf(SavedHost("New", new))))
        // 已經在清單裡的照常更新
        assertFalse(SavedHosts.isFull(full, "https://h7.example.ts.net/"))
        assertEquals("H7", SavedHosts.afterConnect(full, "https://h7.example.ts.net", "x", null).first().name)
        assertFalse(SavedHosts.isFull(full.drop(1), new))
    }

    @Test
    fun aSessionWithoutTheChosenDisplayDoesNotForgetTheChoice() {
        val address = "https://a.example.ts.net:7443"
        // 選了 2 號螢幕；它不在時 App 用主螢幕連，連完還是記得 2 號
        val saved = listOf(SavedHost("Mine", address, displayId = "2"))
        assertEquals("2", SavedHosts.afterConnect(saved, address, "Mac", null).single().displayId)
        // 沒選過就不替使用者選；連線前選好的跟著第一次連線存下來
        assertNull(SavedHosts.afterConnect(emptyList(), address, "Mac", null).single().displayId)
        assertEquals("3", SavedHosts.afterConnect(emptyList(), address, "Mac", "3").single().displayId)
        assertEquals("Mine", SavedHosts.afterConnect(saved, address, "Mac", null).single().name)
        assertEquals("Mac", SavedHosts.afterConnect(emptyList(), address, "Mac", null).single().name)
    }

    @Test
    fun addKeepsWhatIsSavedAndRenameKeepsTheOrder() {
        val saved = listOf(SavedHost("Mine", "https://a.example.ts.net:7443", "2"))
        val both = SavedHosts.add(
            saved,
            listOf(SavedHost("Other name", "https://A.example.ts.net:7443/"), SavedHost("B", "https://b.example.ts.net:7443"))
        )
        assertEquals(saved + SavedHost("B", "https://b.example.ts.net:7443"), both)
        val renamed = SavedHosts.rename(both, "https://b.example.ts.net:7443", " 辦公室 ")
        assertEquals(listOf("Mine", "辦公室"), renamed.map { it.name })
        assertEquals(both, SavedHosts.rename(both, "https://b.example.ts.net:7443", "  "))
    }

    @Test
    fun onlyHttpsAndTailscaleAddressesNeedTailscale() {
        assertTrue(SavedHosts.needsTailscale("https://a.example.ts.net:7443"))
        assertTrue(SavedHosts.needsTailscale("http://100.64.0.7:7444"))
        assertTrue(SavedHosts.needsTailscale("100.127.1.2:7444"))
        assertFalse(SavedHosts.needsTailscale("http://192.168.1.10:7444"))
        assertFalse(SavedHosts.needsTailscale("http://100.128.0.1:7444"))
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
                "desk1", "https://desk1.tail1.ts.net:7443", "1",
                mac = "AA:BB:CC:DD:EE:01", broadcast = "192.168.1.255",
                subnet = "192.168.1.0/24"
            )
        )
        assertEquals(hosts, SavedHosts.deserialize(SavedHosts.serialize(hosts)))
        val old = SavedHosts.deserialize("desk1\thttps://desk1.tail1.ts.net:7443\t1")
        assertNull(old[0].mac)
        val two = hosts + SavedHost("desk2", "https://desk2.tail1.ts.net:7443")
        val updated = SavedHosts.withWolInfo(
            two, "https://desk2.tail1.ts.net:7443", "aa-bb-cc-dd-ee-02", "10.0.0.255"
        )
        assertEquals(listOf("desk1", "desk2"), updated.map { it.name })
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
