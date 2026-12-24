package com.taildesk.mobile

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * 縮放和平移的純數學：不碰 View、不碰 android.*，可以在桌面的 JVM 上用單元測試檢查
 * （`app/src/test`）。[RemoteSessionView] 只負責把算出來的結果套到畫面上。
 *
 * 平移（pan）一律用「相對沒有縮放的畫面矩形（basePicture）寬高」的比例表示，
 * 不是像素：旋轉、摺疊展開、鍵盤把畫面壓縮、主機解析度改變之後，
 * 同一個比例指的還是畫面上同一個相對區域，放大看的地方不會漂移。
 * 套用時才乘回當下的 basePicture 寬高換成像素。
 *
 * 每個函式只算一個軸（X 或 Y 分開呼叫），回傳基本型別，
 * 觸控事件裡呼叫不會配置物件。
 */
object ZoomMath {
    /** 畫面縮放倍率上限 */
    const val ZOOM_MAX = 4f

    /** 倍率低於這個就吸附回 1 並置中歸位。只在抬指（手勢結束）時吸附，捏合中不吸附 */
    const val ZOOM_SNAP = 1.05f

    /** 放大跟隨游標的邊距下限（dp）；實際邊距見 [followMargin] */
    const val CURSOR_FOLLOW_MARGIN_DP = 56f

    /** 把倍率夾在 1 到 [ZOOM_MAX] 之間。捏合中用這個，不吸附 */
    fun clampZoom(zoom: Float): Float = zoom.coerceIn(1f, ZOOM_MAX)

    /**
     * 抬指時的吸附：倍率低於 [ZOOM_SNAP] 回 1（呼叫端同時把平移歸零、置中），
     * 其他情況把倍率夾在合法範圍內原樣回傳。
     */
    fun snapZoom(zoom: Float): Float = if (zoom < ZOOM_SNAP) 1f else clampZoom(zoom)

    /**
     * 平移比例的上限（絕對值）。放大後畫面寬是 base 的 zoom 倍，中心最多偏離 (zoom - room) / 2 倍 base 寬，
     * 再多就會露出黑邊。[room] 是 View 在這個軸是 base 的幾倍（沒有黑邊時是 1）：直拿手機看橫的畫面時
     * 上下有黑邊，放大後先把黑邊填滿，超過 View 才需要平移；還沒填滿時上限是 0，畫面留在正中間。
     */
    fun maxPanFraction(zoom: Float, room: Float = 1f): Float =
        ((clampZoom(zoom) - room.coerceAtLeast(1f)) / 2f).coerceAtLeast(0f)

    /** 把平移比例夾住：放大後的畫面要嘛整個在 View 裡、要嘛蓋滿 View，不會一邊露黑邊、一邊還有內容沒顯示 */
    fun clampPanFraction(panFraction: Float, zoom: Float, room: Float = 1f): Float {
        val limit = maxPanFraction(zoom, room)
        return panFraction.coerceIn(-limit, limit)
    }

    /** View 的長度是沒有縮放的畫面的幾倍 */
    fun room(viewSizePx: Float, baseSizePx: Float): Float =
        if (baseSizePx > 0f) (viewSizePx / baseSizePx).coerceAtLeast(1f) else 1f

    /**
     * 螢幕鍵盤蓋住下面一截時，畫面往上移多少（正值，像素）。放得下就整個移上來；
     * 放不下就只移到游標看得見，最多移到畫面底部貼著鍵盤。
     * [visibleBottomPx] 是沒被蓋住的最下面。
     */
    fun shiftAboveKeyboard(
        topPx: Float,
        bottomPx: Float,
        cursorPx: Float,
        visibleBottomPx: Float,
        marginPx: Float
    ): Float {
        val most = bottomPx - visibleBottomPx
        if (most <= 0f || visibleBottomPx <= 0f) return 0f
        if (bottomPx - topPx <= visibleBottomPx) return most
        return (cursorPx + marginPx - visibleBottomPx).coerceIn(0f, most)
    }

    /** 平移像素換成比例。base 尺寸還不知道（0）時回 0 */
    fun panFractionFromPx(panPx: Float, baseSizePx: Float): Float =
        if (baseSizePx > 0f) panPx / baseSizePx else 0f

    /** 平移比例換回當下 base 尺寸的像素 */
    fun panPxFromFraction(panFraction: Float, baseSizePx: Float): Float =
        panFraction * baseSizePx

    /**
     * 把平移像素夾住（[clampPanFraction] 的像素版）。
     * [baseSizePx] 是沒有縮放的畫面矩形在這個軸的長度。
     */
    fun clampPan(panPx: Float, baseSizePx: Float, zoom: Float): Float {
        if (baseSizePx <= 0f) return 0f
        val limit = maxPanFraction(zoom) * baseSizePx
        return panPx.coerceIn(-limit, limit)
    }

    /**
     * 錨點在畫面內容裡的位置比例（0 到 1）：雙指中心底下那一點是畫面的百分之幾。
     * 中心落在畫面矩形外（黑邊上捏合）時夾回邊緣，錨點不會跑到內容外面去。
     */
    fun anchorFraction(centerPx: Float, pictureStartPx: Float, pictureSizePx: Float): Float {
        if (pictureSizePx <= 0f) return 0.5f
        return ((centerPx - pictureStartPx) / pictureSizePx).coerceIn(0f, 1f)
    }

    /**
     * 捏合錨點平移（一個軸，像素）：縮放前錨點比例 [anchorFraction] 指的那一點內容，
     * 縮放後要落在新的雙指中心 [centerPx] 底下，回傳需要的平移像素
     * （相對 base 中心）。中心移動同時就是平移。結果還沒夾，呼叫端用 [clampPan] 夾。
     */
    fun pinchAnchorPan(
        centerPx: Float,
        anchorFraction: Float,
        baseSizePx: Float,
        zoom: Float,
        baseCenterPx: Float
    ): Float {
        val fraction = anchorFraction.coerceIn(0f, 1f)
        val newSize = baseSizePx * clampZoom(zoom)
        return centerPx - fraction * newSize + newSize / 2f - baseCenterPx
    }

    /**
     * 跟隨游標的邊距：取 [minMarginPx]（56dp 換成像素）與可視長度 12% 的較大者，
     * 但最多只能佔可視長度的 25%。小螢幕有絕對下限、大螢幕（摺疊展開）比例跟著放大，
     * 同時邊距不會大到兩邊加起來蓋滿整個畫面、游標一動畫面就跟著抖。
     */
    fun followMargin(visibleSizePx: Float, minMarginPx: Float): Float {
        if (visibleSizePx <= 0f) return 0f
        return min(max(minMarginPx, visibleSizePx * 0.12f), visibleSizePx * 0.25f)
    }

    /**
     * 邊緣跟隨（一個軸）：游標越過可視區邊緣的邊距才平移，
     * 平移量剛好把游標補回邊距線上，不置中。游標還在邊距內回 0，
     * 手動 pinch 平移到別處後移游標不會把畫面搶回來。沒有放大（zoom <= 1）一律回 0。
     *
     * @return 要加到平移像素上的量；正值畫面向右（或向下）移
     */
    fun followShift(
        cursorPx: Float,
        visibleStartPx: Float,
        visibleEndPx: Float,
        marginPx: Float,
        zoom: Float
    ): Float {
        if (zoom <= 1f) return 0f
        if (cursorPx < visibleStartPx + marginPx) return visibleStartPx + marginPx - cursorPx
        if (cursorPx > visibleEndPx - marginPx) return visibleEndPx - marginPx - cursorPx
        return 0f
    }
}

/**
 * 手勢判定的純數學，和 [ZoomMath] 一樣不碰 View，可以在 JVM 上測。
 * 手勢的狀態機在 [GestureLogic]，這裡只有「給數字、回判定」的函式。
 */
object GestureMath {
    /** 雙指這次觸控鎖定的模式 */
    enum class TwoFingerMode { UNDECIDED, SCROLL, PINCH }

    /**
     * 雙指模式判定：指距變化和中心位移哪個先「明顯」超過門檻就鎖定哪個，
     * 這次觸控不再切換，免得縮放時誤捲動、捲動時誤縮放。
     *
     * 兩個方向用同一把尺比：指距門檻是 1.5 倍 touchSlop、中心門檻是 1 倍，
     * 各自除以門檻得到比值。贏的那邊比值要超過 1，而且要領先另一邊
     * [MODE_DOMINANCE] 以上才鎖定；兩邊接近時先不決定，等下一個取樣點。
     * 這樣慢速捏合（中心跟著漂一點、先越過中心門檻）不會先被鎖成捲動，
     * 反過來慢速捲動（指距微微變化）也不會先被鎖成捏合，判定是對稱的。
     * 任一邊比值到 2 以上而且領先，就直接鎖定，不用等領先幅度。
     */
    fun decideTwoFingerMode(
        spanDeltaPx: Float,
        centerDeltaPx: Float,
        touchSlopPx: Float
    ): TwoFingerMode {
        if (touchSlopPx <= 0f) return TwoFingerMode.UNDECIDED
        val spanRatio = abs(spanDeltaPx) / (touchSlopPx * 1.5f)
        val centerRatio = abs(centerDeltaPx) / touchSlopPx
        if (spanRatio <= 1f && centerRatio <= 1f) return TwoFingerMode.UNDECIDED
        if (spanRatio > 1f &&
            (spanRatio >= centerRatio + MODE_DOMINANCE || (spanRatio >= 2f && spanRatio > centerRatio))
        ) {
            return TwoFingerMode.PINCH
        }
        if (centerRatio > 1f &&
            (centerRatio >= spanRatio + MODE_DOMINANCE || (centerRatio >= 2f && centerRatio > spanRatio))
        ) {
            return TwoFingerMode.SCROLL
        }
        return TwoFingerMode.UNDECIDED
    }

    /** 模式判定裡贏家要領先的比值幅度，見 [decideTwoFingerMode] */
    const val MODE_DOMINANCE = 0.5f

    /**
     * 觸控板加速：手指這一步走 [stepPx] 像素，游標走 gain 倍。
     * 慢移接近 1 倍（好瞄準），快滑最高 2.8 倍，再乘上使用者設定的指標速度。
     */
    fun trackpadGain(stepPx: Float, pointerGainMultiplier: Float): Float =
        (1.0f + (stepPx / 18.0f).coerceIn(0f, 1.8f)) * pointerGainMultiplier

    /**
     * 雙指／三指輕點成不成立：從第一指按下到抬指不超過 [maxDurationMs]，
     * 而且每一指的位移都不超過 touchSlop（呼叫端傳進來的是所有指的最大位移）。
     * 按著不放再抬起來不算輕點，不會誤送右鍵／中鍵。
     */
    fun isTap(durationMs: Long, maxDisplacementPx: Float, touchSlopPx: Float, maxDurationMs: Long): Boolean =
        durationMs in 0..maxDurationMs && maxDisplacementPx <= touchSlopPx
}
