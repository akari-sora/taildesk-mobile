package com.taildesk.mobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LatestOnlyTest {
    @Test
    fun aThousandCallsDuringOneRunMakeOneMoreRun() {
        val once = LatestOnly()
        assertTrue(once.request())
        val started = (1..1000).count { once.request() }
        assertEquals(0, started)
        assertTrue(once.finishedAndAgain())
        assertFalse(once.finishedAndAgain())
    }

    @Test
    fun afterAQuietRunTheNextCallStartsAgain() {
        val once = LatestOnly()
        assertTrue(once.request())
        assertFalse(once.finishedAndAgain())
        assertTrue(once.request())
    }
}
