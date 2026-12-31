// SPDX-License-Identifier: AGPL-3.0-only

package com.taildesk.mobile

/**
 * 黑邊上那一排按鈕（操作、鍵盤、顯示桌面、所有視窗）放在哪裡。純計算，單位都是像素。
 *
 * 畫面兩邊有黑邊（橫放、外螢幕）就排成一直欄，放在比較寬的那一邊，一樣寬就放右邊；
 * 上下有黑邊（直放、摺疊機的內螢幕）就排成一橫列，放在下面。放不下就不放，用原本浮著的把手。
 * 摺疊、旋轉、放大之後黑邊會變，每次都重算一次；永遠不蓋到畫面。
 */
object SideKeys {
    enum class Side { LEFT, RIGHT, BOTTOM }

    /** 左上角的位置 */
    data class Spot(val side: Side, val x: Int, val y: Int)

    /** 左、上、右、下 */
    data class Edges(val left: Int, val top: Int, val right: Int, val bottom: Int)

    /**
     * @param width 整個視窗
     * @param picture 遠端畫面現在佔的矩形（含縮放，可以超出視窗）；還不知道是 null
     * @param safe 瀏海這類要讓開的距離
     * @param thickness 按鈕那一條的寬（直欄）或高（橫列）
     * @param length 按鈕那一條的長度
     * @param gap 和畫面、螢幕邊緣至少留多少
     */
    fun place(width: Int, height: Int, picture: Edges?, safe: Edges, thickness: Int, length: Int, gap: Int): Spot? {
        if (picture == null || width <= 0 || height <= 0) return null
        val need = thickness + 2 * gap
        val left = picture.left - safe.left
        val right = width - safe.right - picture.right
        val below = height - safe.bottom - picture.bottom
        val tallEnough = height - safe.top - safe.bottom >= length + 2 * gap
        if (tallEnough && maxOf(left, right) >= need) {
            val y = safe.top + (height - safe.top - safe.bottom - length) / 2
            return if (right >= left) {
                // 靠著螢幕邊緣，大拇指比較好按，離畫面也遠
                Spot(Side.RIGHT, width - safe.right - gap - thickness, y)
            } else {
                Spot(Side.LEFT, safe.left + gap, y)
            }
        }
        if (below >= need && width - safe.left - safe.right >= length + 2 * gap) {
            val x = safe.left + (width - safe.left - safe.right - length) / 2
            return Spot(Side.BOTTOM, x, height - safe.bottom - gap - thickness)
        }
        return null
    }

    /**
     * (x, y) 是不是在按鈕那一段的黑邊裡，從畫面的邊一直到按鈕。滑鼠要走過這一段才點得到按鈕，指標不能藏起來。
     * [slop] 是兩頭各多算多少。
     */
    fun isBeside(x: Float, y: Float, spot: Spot?, picture: Edges?, length: Int, slop: Int): Boolean {
        if (spot == null || picture == null) return false
        fun along(at: Float, start: Int) = at >= start - slop && at < start + length + slop
        return when (spot.side) {
            Side.LEFT -> x < picture.left && along(y, spot.y)
            Side.RIGHT -> x >= picture.right && along(y, spot.y)
            Side.BOTTOM -> y >= picture.bottom && along(x, spot.x)
        }
    }
}

/** 小窗（子母畫面）的長寬比 */
object SmallWindow {
    /** 系統只收 1:2.39 到 2.39:1，留一點餘裕 */
    private const val LONGEST = 2.35f

    /** 寬和高的比，兩個整數。超寬螢幕夾在系統收的範圍裡，多出來的是黑邊；還不知道大小時當成 16:9 */
    fun ratio(width: Int, height: Int): Pair<Int, Int> {
        if (width <= 0 || height <= 0) return 16 to 9
        val ratio = width.toFloat() / height
        return when {
            ratio > LONGEST -> 235 to 100
            ratio < 1f / LONGEST -> 100 to 235
            else -> width to height
        }
    }
}
