package com.taildesk.mobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** [StreamMode] 的 JVM 單元測試：參數要落在主機接受的範圍裡。 */
class StreamModeTest {
    @Test
    fun modesMapToOfferParameters() {
        assertEquals(30, StreamMode.DATA_SAVER.fps)
        assertEquals(3, StreamMode.DATA_SAVER.maxBitrateMbps)
        // 標準模式和加這個選項之前送出的 offer 一樣
        assertEquals(60, StreamMode.STANDARD.fps)
        assertEquals(25, StreamMode.STANDARD.maxBitrateMbps)
        assertEquals(120, StreamMode.HIGH.fps)
        assertEquals(40, StreamMode.HIGH.maxBitrateMbps)
    }

    @Test
    fun everyModeIsWithinHostLimits() {
        // 主機只接受 30/60/90/120 fps，碼率夾在 1..50 Mbps（tr-proto）
        for (mode in StreamMode.values()) {
            assertTrue(mode.fps in listOf(30, 60, 90, 120))
            assertTrue(mode.maxBitrateMbps in 1..50)
        }
    }

    @Test
    fun fromIdFallsBackToStandard() {
        assertEquals(StreamMode.DATA_SAVER, StreamMode.fromId("data-saver"))
        assertEquals(StreamMode.HIGH, StreamMode.fromId("high"))
        assertEquals(StreamMode.STANDARD, StreamMode.fromId("standard"))
        assertEquals(StreamMode.STANDARD, StreamMode.fromId(null))
        assertEquals(StreamMode.STANDARD, StreamMode.fromId("whatever"))
    }
}
