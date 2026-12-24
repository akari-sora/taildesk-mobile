package com.taildesk.mobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** [PictureSize] 和 [StreamParams] 的 JVM 單元測試 */
class PictureSizeTest {
    private val s24Ultra = PixelSize(1080, 2340)
    private val s24UltraFull = PixelSize(1440, 3120)

    private fun display(id: String, width: Int, height: Int, scale: Int = 1, hz: Int = 60) = HostDisplay(
        id, id, width, height, primary = id == "1", isVirtual = false,
        pixelWidth = width * scale, pixelHeight = height * scale, refreshRate = hz
    )

    private val macBook = display("1", 1512, 982, scale = 2, hz = 120)
    private val fourK = display("2", 3840, 2160)
    private val portrait = display("3", 1200, 1920)

    private fun request(
        mode: StreamMode = StreamMode.STANDARD,
        choice: PictureChoice = PictureChoice.SHARP,
        displays: List<HostDisplay> = listOf(macBook),
        chosen: HostDisplay? = displays.firstOrNull(),
        device: PixelSize = s24Ultra,
        decoder: PixelSize? = null
    ) = PictureSize.request(mode, choice, displays, chosen, device, decoder)

    /** 主機的算法：等比縮小到放得進框裡（TailRemote 的 fittedPixelSize，不含編碼等級的部分） */
    private fun arrives(display: HostDisplay, box: PixelSize): PixelSize {
        val scale = minOf(1.0, box.width.toDouble() / display.pixelWidth, box.height.toDouble() / display.pixelHeight)
        return PixelSize((display.pixelWidth * scale).toInt() / 2 * 2, (display.pixelHeight * scale).toInt() / 2 * 2)
    }

    @Test
    fun sharpBringsEveryDisplayInItsOwnSize() {
        val all = listOf(macBook, fourK, portrait)
        val box = request(displays = all)
        assertEquals(PixelSize(3840, 2160), box)
        for (display in all) {
            assertEquals(PixelSize(display.pixelWidth, display.pixelHeight), arrives(display, box))
        }
        // 0.2.1 要的是手機的大小：MacBook 只剩四分之一多一點的點
        assertEquals(PixelSize(1662, 1080), arrives(macBook, request(choice = PictureChoice.FAST)))
    }

    @Test
    fun sharpBoxDoesNotDependOnTheChosenDisplay() {
        val all = listOf(macBook, fourK, portrait)
        assertEquals(1, all.map { request(displays = all, chosen = it) }.distinct().size)
    }

    @Test
    fun fastIsTheDeviceTurnedLikeTheDisplay() {
        val fast = PictureChoice.FAST
        assertEquals(PixelSize(3120, 1440), request(choice = fast, device = s24UltraFull))
        assertEquals(PixelSize(3120, 1440), request(choice = fast, device = PixelSize(3120, 1440)))
        assertEquals(
            PixelSize(1080, 2340),
            request(choice = fast, displays = listOf(fourK, portrait), chosen = portrait)
        )
    }

    @Test
    fun dataSaverHasItsOwnSize() {
        for (choice in PictureChoice.entries) {
            assertEquals(PixelSize(1920, 1080), request(StreamMode.DATA_SAVER, choice))
            assertEquals(PixelSize(1080, 1920), request(StreamMode.DATA_SAVER, choice, chosen = portrait))
        }
    }

    @Test
    fun hostThatDoesNotTellItsPixelsGetsTheDeviceSize() {
        val silent = macBook.copy(pixelWidth = 0, pixelHeight = 0)
        assertEquals(PixelSize(2340, 1080), request(displays = listOf(silent)))
        assertEquals(PixelSize(2340, 1080), request(displays = listOf(fourK, silent)))
        assertEquals(PixelSize(2340, 1080), request(displays = emptyList()))
    }

    @Test
    fun staysWithinDecoderAndHostLimits() {
        val wide = display("1", 5120, 1440)
        assertEquals(PixelSize(4096, 1440), request(displays = listOf(wide), decoder = PixelSize(4096, 4096)))
        assertEquals(PixelSize(16384, 320), request(displays = listOf(display("1", 20001, 100))))
        // 主機只收偶數
        assertEquals(PixelSize(1366, 768), request(displays = listOf(display("1", 1367, 769))))
    }

    @Test
    fun fastFrameRateOnlyOnAFastDisplay() {
        assertEquals(120, StreamMode.HIGH.fpsFor(macBook))
        assertEquals(120, StreamMode.HIGH.fpsFor(macBook.copy(refreshRate = 165)))
        assertEquals(60, StreamMode.HIGH.fpsFor(fourK))
        assertEquals(60, StreamMode.HIGH.fpsFor(macBook.copy(refreshRate = 0)))
        assertEquals(60, StreamMode.HIGH.fpsFor(null))
        assertEquals(60, StreamMode.STANDARD.fpsFor(macBook))
        assertEquals(30, StreamMode.DATA_SAVER.fpsFor(macBook))
    }

    @Test
    fun changesThatNeedNoReconnect() {
        val now = StreamParams("1", 60, 25, PixelSize(3840, 2160))
        assertEquals(StreamChange.NONE, now.changeTo(now.copy()))
        assertEquals(StreamChange.STREAM, now.changeTo(now.copy(fps = 120, maxBitrateMbps = 40)))
        assertEquals(StreamChange.DISPLAY, now.changeTo(now.copy(displayId = "2")))
        // 換到另一台又換幀率，一次請求就夠
        assertEquals(StreamChange.DISPLAY, now.changeTo(now.copy(displayId = "2", fps = 120)))
        // 框變了只能重新 offer，不管還有沒有別的
        assertEquals(StreamChange.RECONNECT, now.changeTo(now.copy(size = PixelSize(1920, 1080), fps = 30)))
        assertEquals(StreamChange.RECONNECT, now.changeTo(now.copy(size = PixelSize(1080, 1920), displayId = "2")))
    }

    @Test
    fun choiceIsReadBack() {
        for (choice in PictureChoice.entries) assertEquals(choice, PictureChoice.fromId(choice.id))
        assertNull(PictureChoice.fromId(null))
        assertNull(PictureChoice.fromId("whatever"))
    }

    @Test
    fun displaysKeepPixelsAndRefreshRate() {
        val parsed = Displays.parse(
            listOf(
                Displays.Raw("1", "Built-in", 1512, 982, true, false, 3024, 1964, 119.88),
                Displays.Raw("2", "Odd", 100, 100, false, false, -1, -1, Double.NaN)
            )
        )
        assertEquals(3024, parsed[0].pixelWidth)
        assertEquals(1964, parsed[0].pixelHeight)
        assertEquals(120, parsed[0].refreshRate)
        assertEquals(0, parsed[1].pixelWidth)
        assertEquals(0, parsed[1].refreshRate)
    }
}
