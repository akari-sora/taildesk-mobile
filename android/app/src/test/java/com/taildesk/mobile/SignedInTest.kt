package com.taildesk.mobile

import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class SignedInTest {
    private var signIns = 0

    /** 第幾次認證的 client 就叫幾號；[refuse] 裡的那幾次電腦不接受 */
    private fun client(vararg refuse: Int) = SignedIn {
        signIns++
        if (signIns in refuse) throw HttpStatusException("/api/auth", 401)
        "client $signIns"
    }

    @Test
    fun `signs in once and uses it again`() {
        val client = client()
        assertEquals("client 1", client.run { it })
        assertEquals("client 1", client.run { it })
        assertEquals(1, signIns)
    }

    @Test
    fun `an expired sign-in is renewed and the work done again`() {
        val used = ArrayList<String>()
        client().run {
            used += it
            if (used.size == 1) throw HttpStatusException("/api/files/upload", 401)
        }
        assertEquals(listOf("client 1", "client 2"), used)
    }

    @Test
    fun `a wrong token is tried only once`() {
        val client = client(1, 2, 3)
        assertEquals(401, assertThrows(HttpStatusException::class.java) { client.run { it } }.status)
        assertEquals("the computer locks a phone out after a few failures", 1, signIns)
    }

    @Test
    fun `other refusals are not repeated`() {
        var tries = 0
        assertThrows(HttpStatusException::class.java) {
            client().run<Unit> {
                tries++
                throw HttpStatusException("/api/files/upload", 507)
            }
        }
        assertEquals(1 to 1, tries to signIns)
    }

    @Test
    fun `a broken upload finds out whether the token was the reason`() {
        val client = client(2)
        val broken = { _: String -> throw IOException("broken pipe") }
        assertEquals(401, assertThrows(HttpStatusException::class.java) { client.run({ true }, broken) }.status)
        // 認證沒有問題：就是連線斷了，下一次用新的認證
        assertThrows(IOException::class.java) { client.run({ true }, broken) }
        assertEquals(4, signIns)
        // 不是那種中斷就不用多問
        assertThrows(IOException::class.java) { client.run({ false }, broken) }
        assertEquals(4, signIns)
    }

    @Test
    fun `forgetting an old one keeps the new one`() {
        val client = client()
        val old = client.ready()
        client.forget(old)
        val new = client.ready()
        client.forget(old)
        assertEquals(new, client.ready())
    }
}
