package com.taildesk.mobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** 連線面板的數字和路徑，以及面板關著時不送請求 */
class ConnectionFactsTest {
    // ---- 路徑 ----

    @Test
    fun theHostNamesADirectOrARelayedPath() {
        assertEquals(NetworkPath.Direct, NetworkPath.parse("direct"))
        assertEquals(NetworkPath.Relayed("tok"), NetworkPath.parse("relay:tok"))
        assertEquals(NetworkPath.Relayed("tok"), NetworkPath.parse(" Relay:tok "))
        assertEquals(NetworkPath.Relayed(""), NetworkPath.parse("relay"))
        assertEquals(NetworkPath.Relayed(""), NetworkPath.parse("relay:"))
    }

    /** Direct 模式的主機不報路徑；不認得的字也不猜 */
    @Test
    fun aMissingPathIsNotGuessed() {
        for (raw in listOf(null, "", "  ", "null", "something-new")) {
            assertEquals("$raw", NetworkPath.NotReported, NetworkPath.parse(raw))
        }
    }

    // ---- 數字 ----

    @Test
    fun numbersAreShownWithTheirUnits() {
        val live = LiveStats(roundTripMs = 24, framesPerSecond = 60, kilobitsPerSecond = 8250, lossPermille = 13, decodeTenthsMs = 73)
        assertEquals("24 ms", ConnectionFacts.roundTrip(live))
        assertEquals("60 fps", ConnectionFacts.frameRate(live))
        assertEquals("8.3 Mbit/s", ConnectionFacts.bitrate(live, Locale.ENGLISH))
        assertEquals("8,3 Mbit/s", ConnectionFacts.bitrate(live, Locale.GERMAN))
        assertEquals("1.3 %", ConnectionFacts.loss(live, Locale.ENGLISH))
        assertEquals("7.3 ms", ConnectionFacts.decodeTime(live, Locale.ENGLISH))
        assertEquals("1920 × 1080", ConnectionFacts.picture(1920 to 1080))
    }

    @Test
    fun whatIsNotMeasuredYetIsADash() {
        val nothing = LiveStats(null, 0, 0, null, null)
        for (live in listOf(null, nothing)) {
            assertEquals("–", ConnectionFacts.roundTrip(live))
            assertEquals("–", ConnectionFacts.loss(live, Locale.ENGLISH))
            assertEquals("–", ConnectionFacts.decodeTime(live, Locale.ENGLISH))
        }
        assertEquals("–", ConnectionFacts.frameRate(null))
        assertEquals("–", ConnectionFacts.bitrate(null, Locale.ENGLISH))
        assertEquals("–", ConnectionFacts.picture(null))
        assertEquals("–", ConnectionFacts.decoderName(null))
        assertEquals("–", ConnectionFacts.decoderName(DecoderStats(0, 0, 0, 0, 0, "")))
        // 畫面靜止時每秒 0 張是量到的，不是沒量到
        assertEquals("0 fps", ConnectionFacts.frameRate(nothing))
    }

    // ---- 面板關著就不送請求 ----

    @Test
    fun thePathIsAskedForOnlyWhileThePanelIsOpen() {
        val asked = AtomicInteger()
        val three = CountDownLatch(3)
        val seen = java.util.Collections.synchronizedList(mutableListOf<NetworkPath>())
        val poller = PathPoller(intervalMs = 20, fetch = {
            asked.incrementAndGet()
            three.countDown()
            "direct"
        }) { seen += it }
        Thread.sleep(80)
        assertEquals("還沒打開", 0, asked.get())

        poller.open()
        poller.open()
        assertTrue(three.await(5, TimeUnit.SECONDS))
        poller.close()
        Thread.sleep(40)
        val whenClosed = asked.get()
        Thread.sleep(120)
        assertEquals("關掉之後", whenClosed, asked.get())
        assertEquals(setOf<NetworkPath>(NetworkPath.Direct), seen.toSet())

        poller.open()
        Thread.sleep(60)
        poller.close()
        assertTrue("可以再打開", asked.get() > whenClosed)
    }

    @Test
    fun aFailedQuestionIsNotReportedAndTheNextOneIsStillAsked() {
        val asked = AtomicInteger()
        val answered = CountDownLatch(1)
        val poller = PathPoller(intervalMs = 10, fetch = {
            if (asked.incrementAndGet() == 1) throw java.io.IOException("offline")
            "relay:fra"
        }) {
            assertEquals(NetworkPath.Relayed("fra"), it)
            answered.countDown()
        }
        poller.open()
        assertTrue(answered.await(5, TimeUnit.SECONDS))
        poller.close()
    }
}
