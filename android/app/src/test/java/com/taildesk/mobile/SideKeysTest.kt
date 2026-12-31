package com.taildesk.mobile

import com.taildesk.mobile.SideKeys.Edges
import com.taildesk.mobile.SideKeys.Side
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 黑邊按鈕的位置。尺寸取自 Samsung SM-F9660（外螢幕 2520x1080，內螢幕 2184x1968），每 dp 2.625 像素 */
class SideKeysTest {
    private val size = 126
    private val gap = 21
    private val length = 4 * size + 3 * gap
    private val none = Edges(0, 0, 0, 0)

    private fun place(width: Int, height: Int, picture: Edges?, safe: Edges = none) =
        SideKeys.place(width, height, picture, safe, size, length, gap)

    /** 跟 RemoteSessionView 一樣：等比例縮到最大、置中 */
    private fun fitted(width: Int, height: Int, w: Int, h: Int): Edges {
        val scale = minOf(width.toFloat() / w, height.toFloat() / h)
        val (pw, ph) = (w * scale).toInt() to (h * scale).toInt()
        return Edges((width - pw) / 2, (height - ph) / 2, (width + pw) / 2, (height + ph) / 2)
    }

    /** 沒蓋到畫面、沒跑到螢幕外、也沒進瀏海 */
    private fun checkFree(spot: SideKeys.Spot, width: Int, height: Int, picture: Edges, safe: Edges = none) {
        val across = spot.side == Side.BOTTOM
        val right = spot.x + if (across) length else size
        val bottom = spot.y + if (across) size else length
        assertTrue("$spot", spot.x >= safe.left && right <= width - safe.right && spot.y >= safe.top && bottom <= height - safe.bottom)
        assertTrue("$spot", right <= picture.left || spot.x >= picture.right || bottom <= picture.top || spot.y >= picture.bottom)
    }

    @Test
    fun `outer screen held sideways has a column on the right`() {
        val picture = fitted(2520, 1080, 1920, 1080)
        val spot = place(2520, 1080, picture)!!
        assertEquals(Side.RIGHT, spot.side)
        checkFree(spot, 2520, 1080, picture)
    }

    @Test
    fun `the camera hole decides the side`() {
        val picture = fitted(2520, 1080, 1920, 1080)
        // 挖孔在右邊佔掉的地方也算：剩下的左邊比較寬
        val safe = Edges(0, 0, 105, 0)
        val spot = place(2520, 1080, picture, safe)!!
        assertEquals(Side.LEFT, spot.side)
        checkFree(spot, 2520, 1080, picture, safe)
    }

    @Test
    fun `inner screen has a row below the picture`() {
        for ((width, height) in listOf(2184 to 1968, 1968 to 2184)) {
            val picture = fitted(width, height, 1920, 1080)
            val spot = place(width, height, picture)!!
            assertEquals(Side.BOTTOM, spot.side)
            checkFree(spot, width, height, picture)
        }
    }

    @Test
    fun `a phone held upright has room below too`() {
        val picture = fitted(1080, 2520, 3024, 1964)
        assertEquals(Side.BOTTOM, place(1080, 2520, picture)!!.side)
    }

    @Test
    fun `nothing when the picture leaves no edge`() {
        assertNull(place(2520, 1080, fitted(2520, 1080, 3440, 1440)))
        assertNull(place(1920, 1080, Edges(0, 0, 1920, 1080)))
        // 一邊差一個像素
        assertNull(place(2000, 1080, Edges(0, 0, 2000 - (size + 2 * gap) + 1, 1080)))
        assertEquals(Side.RIGHT, place(2000, 1080, Edges(0, 0, 2000 - (size + 2 * gap), 1080))!!.side)
    }

    @Test
    fun `zooming in takes the buttons away, folding asks again`() {
        val picture = fitted(2520, 1080, 1920, 1080)
        val zoomed = Edges(picture.left - 400, -300, picture.right + 400, 1380)
        assertNull(place(2520, 1080, zoomed))
        // 影像大小還不知道、視窗還沒排好
        assertNull(place(2520, 1080, null))
        assertNull(place(0, 0, picture))
    }

    @Test
    fun `a window too short for the column does not cut it off`() {
        assertNull(place(1600, 500, fitted(1600, 500, 1280, 800)))
    }

    @Test
    fun `the small window keeps the shape of the picture as far as the system allows`() {
        assertEquals(1920 to 1080, SmallWindow.ratio(1920, 1080))
        assertEquals(16 to 9, SmallWindow.ratio(0, 0))
        for ((w, h) in listOf(5120 to 1440, 1080 to 2520, 3440 to 1440, 1080 to 5120)) {
            val (a, b) = SmallWindow.ratio(w, h)
            assertTrue("$w x $h", a / b.toFloat() in 1 / 2.39f..2.39f)
        }
    }

    @Test
    fun `the way from the picture to the buttons belongs to the buttons`() {
        // 回報 #16 的那台：1920 x 1080，兩邊各 128 的黑邊
        val picture = Edges(128, 0, 1791, 1080)
        fun beside(x: Float, y: Float, spot: SideKeys.Spot?) = SideKeys.isBeside(x, y, spot, picture, 216, 24)
        val right = SideKeys.Spot(Side.RIGHT, 1864, 432)
        assertTrue(beside(1800f, 540f, right))
        assertTrue(beside(1919f, 410f, right))
        assertFalse(beside(1800f, 400f, right))
        assertFalse(beside(1800f, 680f, right))
        assertFalse(beside(1700f, 540f, right))
        assertFalse("the other edge", beside(60f, 540f, right))
        val left = SideKeys.Spot(Side.LEFT, 8, 432)
        assertTrue(beside(60f, 540f, left))
        assertFalse(beside(1800f, 540f, left))
        assertFalse("no buttons", beside(1800f, 540f, null))
        assertFalse(SideKeys.isBeside(1800f, 540f, right, null, 216, 24))

        val upright = Edges(0, 700, 1080, 1400)
        val below = SideKeys.Spot(Side.BOTTOM, 432, 2100)
        assertTrue(SideKeys.isBeside(500f, 1500f, below, upright, 216, 24))
        assertFalse(SideKeys.isBeside(300f, 1500f, below, upright, 216, 24))
        assertFalse(SideKeys.isBeside(500f, 600f, below, upright, 216, 24))
    }
}
