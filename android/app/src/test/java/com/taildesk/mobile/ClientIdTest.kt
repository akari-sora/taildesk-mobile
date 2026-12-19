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
}
