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
        val merged = Discovery.mergeImported(saved, imported)
        assertEquals(2, merged.size)
        assertEquals("My Mac", merged[0].name)
        assertEquals("display-1", merged[0].displayId)
        assertEquals("mac9", merged[1].name)
        assertTrue(Discovery.isTailRemoteDevice("tailremote"))
    }
}
