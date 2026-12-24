package com.taildesk.mobile

import org.junit.Assert.assertEquals
import org.junit.Test

class LiveStatsTest {
    @Test
    fun `minus one means not measured yet`() {
        assertEquals(LiveStats(null, 0, 0, null, null), LiveStats.fromNative(-1, 0, 0, -1, -1))
        assertEquals(LiveStats(24, 60, 8250, 13, 73), LiveStats.fromNative(24, 60, 8250, 13, 73))
        assertEquals(LiveStats(0, 0, 0, 0, 0), LiveStats.fromNative(0, -3, -1, 0, 0))
    }
}
