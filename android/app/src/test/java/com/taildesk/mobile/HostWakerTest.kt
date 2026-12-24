package com.taildesk.mobile

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.IOException

class HostWakerTest {
    private val relays = listOf(SavedHost("A", "https://a:7443"), SavedHost("B", "https://b:7443"))

    @Test
    fun theNextComputerIsAskedWhenOneCannotSend() {
        val asked = ArrayList<String>()
        val result = HostWaker.send("00:00:5E:00:53:01", null, relays) { relay, _, _ ->
            asked += relay
            if (relay == "https://a:7443") throw IOException() else ""
        }
        assertEquals(listOf("https://a:7443", "https://b:7443"), asked)
        assertEquals(HostWaker.Result.Sent("B"), result)
    }

    @Test
    fun aBadAddressStopsAndTheLastReasonIsReported() {
        var asked = 0
        fun failing(kind: WakeErrorKind) =
            HostWaker.send("x", null, relays) { _, _, _ -> asked += 1; throw WakeException(kind) }
        assertEquals(HostWaker.Result.Failed(WakeErrorKind.BAD_MAC), failing(WakeErrorKind.BAD_MAC))
        assertEquals(1, asked)
        assertEquals(HostWaker.Result.Failed(WakeErrorKind.FORBIDDEN), failing(WakeErrorKind.FORBIDDEN))
        assertEquals(3, asked)
    }
}
