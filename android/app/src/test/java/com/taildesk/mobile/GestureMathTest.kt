package com.taildesk.mobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [ZoomMath] 和 [GestureMath] 的純函數測試：吸附、平移夾取、四邊跟隨、
 * 錨點不漂移、雙指模式門檻、加速曲線。
 */
class GestureMathTest {
    private fun assertFloat(expected: Float, actual: Float) {
        assertEquals(expected.toDouble(), actual.toDouble(), 0.001)
    }

    // ---- 吸附和倍率上限 ----

    @Test
    fun snapZoomBelowThresholdReturnsToOne() {
        assertFloat(1f, ZoomMath.snapZoom(1.04f))
        assertFloat(1f, ZoomMath.snapZoom(1f))
        assertFloat(1f, ZoomMath.snapZoom(0.5f))
    }

    @Test
    fun snapZoomAtOrAboveThresholdKeepsZoom() {
        assertFloat(1.05f, ZoomMath.snapZoom(1.05f))
        assertFloat(2.5f, ZoomMath.snapZoom(2.5f))
    }

    @Test
    fun zoomIsClampedBetweenOneAndFour() {
        assertFloat(4f, ZoomMath.clampZoom(10f))
        assertFloat(4f, ZoomMath.clampZoom(2f * 3f))
        assertFloat(1f, ZoomMath.clampZoom(0.2f))
        assertFloat(4f, ZoomMath.snapZoom(10f))
    }

    // ---- 平移夾取（比例和像素，四邊） ----

    @Test
    fun clampPanFractionStopsAtAllFourSides() {
        // zoom 2：平移比例上限 (2 - 1) / 2 = 0.5，X 和 Y 用同一個函式
        assertFloat(0.5f, ZoomMath.clampPanFraction(0.9f, 2f))
        assertFloat(-0.5f, ZoomMath.clampPanFraction(-0.9f, 2f))
        assertFloat(0.3f, ZoomMath.clampPanFraction(0.3f, 2f))
        assertFloat(-0.3f, ZoomMath.clampPanFraction(-0.3f, 2f))
    }

    @Test
    fun clampPanFractionAtZoomOneIsAlwaysZero() {
        assertFloat(0f, ZoomMath.clampPanFraction(0.5f, 1f))
        assertFloat(0f, ZoomMath.clampPanFraction(-0.5f, 1f))
    }

    @Test
    fun clampPanPixelsStopsAtAllFourEdges() {
        // base 1000px、zoom 2：畫面寬 2000，中心最多偏 500
        assertFloat(500f, ZoomMath.clampPan(900f, 1000f, 2f))
        assertFloat(-500f, ZoomMath.clampPan(-900f, 1000f, 2f))
        assertFloat(250f, ZoomMath.clampPan(250f, 1000f, 2f))
        // zoom 4：中心最多偏 (4 - 1) / 2 * 1000 = 1500
        assertFloat(1500f, ZoomMath.clampPan(2000f, 1000f, 4f))
        assertFloat(-1500f, ZoomMath.clampPan(-2000f, 1000f, 4f))
    }

    @Test
    fun panFractionSurvivesBaseSizeChange() {
        // 旋轉／摺疊展開：base 從 1000 變 500，同一個比例換回像素跟著縮，
        // 放大看的相對區域不變
        val fraction = ZoomMath.panFractionFromPx(250f, 1000f)
        assertFloat(0.25f, fraction)
        assertFloat(250f, ZoomMath.panPxFromFraction(fraction, 1000f))
        assertFloat(125f, ZoomMath.panPxFromFraction(fraction, 500f))
        // 鍵盤把高度壓縮一半也一樣
        assertFloat(62.5f, ZoomMath.panPxFromFraction(fraction, 250f))
    }

    // ---- 邊緣跟隨 ----

    @Test
    fun followShiftInsideMarginIsZero() {
        // 可視區 0..1000，邊距 100，游標在中間不動畫面
        assertFloat(0f, ZoomMath.followShift(500f, 0f, 1000f, 100f, 2f))
        assertFloat(0f, ZoomMath.followShift(100f, 0f, 1000f, 100f, 2f))
        assertFloat(0f, ZoomMath.followShift(900f, 0f, 1000f, 100f, 2f))
    }

    @Test
    fun followShiftAtZoomOneNeverTriggers() {
        assertFloat(0f, ZoomMath.followShift(0f, 0f, 1000f, 100f, 1f))
        assertFloat(0f, ZoomMath.followShift(1000f, 0f, 1000f, 100f, 1f))
        assertFloat(0f, ZoomMath.followShift(-50f, 0f, 1000f, 100f, 0.5f))
    }

    @Test
    fun followShiftOnlyBringsCursorBackToMarginLine() {
        // 游標越過左邊距 40px：畫面只補 40，不置中
        assertFloat(40f, ZoomMath.followShift(60f, 0f, 1000f, 100f, 2f))
        // 越過右邊距 40px：往回補 40
        assertFloat(-40f, ZoomMath.followShift(940f, 0f, 1000f, 100f, 2f))
        // 游標在可視區外（角落方向）：補到邊距線為止
        assertFloat(150f, ZoomMath.followShift(-50f, 0f, 1000f, 100f, 2f))
        assertFloat(-150f, ZoomMath.followShift(1050f, 0f, 1000f, 100f, 2f))
    }

    @Test
    fun followShiftInCornerOnlyFillsToMarginOnBothAxes() {
        // 左上角：兩軸各補到邊距線，不多補
        assertFloat(80f, ZoomMath.followShift(20f, 0f, 1000f, 100f, 3f))
        assertFloat(70f, ZoomMath.followShift(30f, 0f, 600f, 100f, 3f))
    }

    @Test
    fun followMarginUsesLargerOfFloorAndRatioCappedAtQuarter() {
        // 56dp 在密度 2 是 112px
        // 大螢幕：12% 比下限大
        assertFloat(120f, ZoomMath.followMargin(1000f, 112f))
        // 中螢幕：下限比 12% 大，用下限
        assertFloat(112f, ZoomMath.followMargin(600f, 112f))
        // 小螢幕：下限超過可視 25%，夾在 25%
        assertFloat(100f, ZoomMath.followMargin(400f, 112f))
        assertFloat(50f, ZoomMath.followMargin(200f, 112f))
    }

    // ---- 捏合錨點 ----

    @Test
    fun pinchAnchorKeepsContentUnderFingers() {
        // base 1000（中心 500），zoom 1 時雙指中心在 250，錨點比例 0.25。
        // 捏到 zoom 2、中心移到 300：平移算出來後，0.25 那一點內容要落在 300
        val fraction = ZoomMath.anchorFraction(250f, 0f, 1000f)
        assertFloat(0.25f, fraction)
        val pan = ZoomMath.pinchAnchorPan(300f, fraction, 1000f, 2f, 500f)
        val pictureLeft = 500f + pan - 1000f * 2f / 2f
        assertFloat(300f, pictureLeft + fraction * 1000f * 2f)
    }

    @Test
    fun pinchAnchorAtCenterStaysCentered() {
        // 錨點在內容正中間、中心不動：平移為 0
        assertFloat(0f, ZoomMath.pinchAnchorPan(500f, 0.5f, 1000f, 3f, 500f))
    }

    @Test
    fun anchorFractionIsClampedToContent() {
        // 雙指中心在畫面矩形外的黑邊上：錨點夾回邊緣
        assertFloat(0f, ZoomMath.anchorFraction(-200f, 0f, 1000f))
        assertFloat(1f, ZoomMath.anchorFraction(1200f, 0f, 1000f))
        // pinchAnchorPan 自己也夾，傳進來的比例超出範圍不算出內容外的平移
        val clamped = ZoomMath.pinchAnchorPan(500f, 1f, 1000f, 2f, 500f)
        val unclamped = ZoomMath.pinchAnchorPan(500f, 1.4f, 1000f, 2f, 500f)
        assertFloat(clamped, unclamped)
    }

    // ---- 雙指模式判定 ----

    @Test
    fun twoFingerModeUndecidedBelowBothThresholds() {
        // touchSlop 10：指距門檻 15、中心門檻 10，剛好等於門檻還不算超過
        assertEquals(
            GestureMath.TwoFingerMode.UNDECIDED,
            GestureMath.decideTwoFingerMode(15f, 10f, 10f)
        )
        assertEquals(
            GestureMath.TwoFingerMode.UNDECIDED,
            GestureMath.decideTwoFingerMode(0f, 0f, 10f)
        )
    }

    @Test
    fun twoFingerModeClearPinchAndClearScroll() {
        assertEquals(
            GestureMath.TwoFingerMode.PINCH,
            GestureMath.decideTwoFingerMode(60f, 2f, 10f)
        )
        assertEquals(
            GestureMath.TwoFingerMode.SCROLL,
            GestureMath.decideTwoFingerMode(2f, 40f, 10f)
        )
    }

    @Test
    fun slowPinchDoesNotLockScrollFirst() {
        // 慢速捏合：中心先漂過門檻（11 > 10），指距還差一點（14 < 15）。
        // 兩邊比值接近，先不決定，不要鎖成捲動
        assertEquals(
            GestureMath.TwoFingerMode.UNDECIDED,
            GestureMath.decideTwoFingerMode(14f, 11f, 10f)
        )
        // 指距繼續拉開就鎖捏合
        assertEquals(
            GestureMath.TwoFingerMode.PINCH,
            GestureMath.decideTwoFingerMode(24f, 11f, 10f)
        )
    }

    @Test
    fun slowScrollDoesNotLockPinchFirst() {
        // 對稱的情況：慢速捲動時指距微微變化先過門檻，中心也接近門檻，先不決定
        assertEquals(
            GestureMath.TwoFingerMode.UNDECIDED,
            GestureMath.decideTwoFingerMode(16f, 9.5f, 10f)
        )
        assertEquals(
            GestureMath.TwoFingerMode.SCROLL,
            GestureMath.decideTwoFingerMode(16f, 20f, 10f)
        )
    }

    // ---- 加速和輕點判定 ----

    @Test
    fun trackpadGainCurve() {
        assertFloat(1f, GestureMath.trackpadGain(0f, 1f))
        assertFloat(2f, GestureMath.trackpadGain(18f, 1f))
        // 快滑封頂 2.8 倍
        assertFloat(2.8f, GestureMath.trackpadGain(500f, 1f))
        // 指標速度設定乘上去
        assertFloat(1.4f, GestureMath.trackpadGain(0f, 1.4f))
        assertFloat(0.7f, GestureMath.trackpadGain(0f, 0.7f))
    }

    @Test
    fun tapNeedsShortDurationAndSmallDisplacement() {
        assertTrue(GestureMath.isTap(400L, 10f, 10f, 400L))
        assertFalse(GestureMath.isTap(401L, 0f, 10f, 400L))
        assertFalse(GestureMath.isTap(100L, 11f, 10f, 400L))
        assertTrue(GestureMath.isTap(100L, 5f, 10f, 400L))
    }

    @Test
    fun aPictureWithBarsFillsTheViewBeforeItPans() {
        // 直拿 1080x2340 看 1920x1080：畫面高 607.5，View 高是它的 3.85 倍
        val room = ZoomMath.room(2340f, 607.5f)
        for (zoom in listOf(1f, 2f, 3.37f, 3.8f)) {
            assertFloat(0f, ZoomMath.clampPanFraction(0.7f, zoom, room))
            // 整個畫面都在 View 裡，沒有內容被推出去
            assertTrue(607.5f * zoom <= 2340f)
        }
        // 4 倍時比 View 高，平移到底剛好貼齊，不露黑邊
        val limit = ZoomMath.clampPanFraction(9f, 4f, room)
        val top = 1170f + limit * 607.5f - 607.5f * 2f
        assertEquals(0f, top, 0.01f)
    }

    @Test
    fun theKeyboardLiftsThePictureOnlyAsFarAsNeeded() {
        // 沒蓋到
        assertFloat(0f, ZoomMath.shiftAboveKeyboard(0f, 500f, 400f, 600f, 50f))
        // 放得下：整個移到鍵盤上面
        assertFloat(300f, ZoomMath.shiftAboveKeyboard(400f, 900f, 450f, 600f, 50f))
        // 放不下：移到游標看得見為止，最多到底部
        assertFloat(0f, ZoomMath.shiftAboveKeyboard(0f, 1000f, 200f, 400f, 50f))
        assertFloat(250f, ZoomMath.shiftAboveKeyboard(0f, 1000f, 600f, 400f, 50f))
        assertFloat(600f, ZoomMath.shiftAboveKeyboard(0f, 1000f, 1000f, 400f, 50f))
    }
}
