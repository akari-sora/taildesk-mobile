// SPDX-License-Identifier: AGPL-3.0-only

package com.taildesk.mobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ClientIdTest {
    @Test
    fun generatedIdMatchesUpstreamRule() {
        repeat(20) {
            val id = ClientId.generate()
            assertEquals(32, id.length)
            assertTrue(ClientId.isValid(id))
        }
    }

    @Test
    fun validationMatchesUpstreamRule() {
        assertTrue(ClientId.isValid("taildesk-desktop-smoke"))
        assertTrue(ClientId.isValid("AbC_123-xyz"))
        assertFalse(ClientId.isValid("short"))
        assertFalse(ClientId.isValid("has space in it"))
        assertFalse(ClientId.isValid("a".repeat(65)))
        assertFalse(ClientId.isValid(""))
    }

    @Test
    fun getOrCreateReusesStoredId() {
        ClientId.resetCacheForTest()
        var puts = 0
        val id = ClientId.getOrCreate({ "stored-id-1234" }, { puts++ })
        assertEquals("stored-id-1234", id)
        assertEquals(0, puts)
        // 快取命中：第二次連 store 都不讀
        assertEquals(id, ClientId.getOrCreate({ null }, { puts++ }))
        ClientId.resetCacheForTest()
    }

    @Test
    fun getOrCreatePersistsFreshIdAndStaysStableWhenPutFails() {
        ClientId.resetCacheForTest()
        var stored: String? = "bad id!"
        val first = ClientId.getOrCreate({ stored }, { stored = it })
        assertTrue(ClientId.isValid(first))
        assertEquals(first, stored)
        ClientId.resetCacheForTest()
        // put 什麼都不存（寫入失敗）：本次執行仍固定同一個，不 churn
        val a = ClientId.getOrCreate({ null }, { })
        val b = ClientId.getOrCreate({ null }, { })
        assertEquals(a, b)
        ClientId.resetCacheForTest()
    }
}
