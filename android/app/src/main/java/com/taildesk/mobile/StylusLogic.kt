package com.taildesk.mobile

/**
 * 手寫筆（S Pen 等）的純邏輯：不碰 View、不碰原生函式庫，可以在 JVM 上單元測試。
 *
 * 為什麼筆不走 [GestureLogic] 的觸控板模式：筆尖指哪裡游標就該在哪裡（絕對定位），
 * 落筆就是按住、抬筆就是放開，不需要輕點／長按／雙擊拖曳那套判讀，也不會有
 * 加速增益把筆跡拉歪。手指手勢維持原樣，兩條路互不干擾。
 *
 * 主機協定沒有 pressure／tilt 欄位（binary frame 長度固定、未知 opcode 直接丟棄，
 * 見 docs/stylus-and-display.md），所以壓感根本不讀——讀了沒地方送就是死碼。
 * 筆的側鍵與橡皮擦端走既有的滑鼠按鍵，host 吃得到。
 */
object StylusLogic {
    // MotionEvent.getToolType 的值。這裡用字面值是為了不 import android.*，
    // 和 GestureLogic 一樣可以在桌面 JVM 上測。
    const val TOOL_TYPE_FINGER = 1
    const val TOOL_TYPE_STYLUS = 2
    const val TOOL_TYPE_ERASER = 4

    // MotionEvent.getButtonState 的位元
    const val BUTTON_STYLUS_PRIMARY = 32
    const val BUTTON_STYLUS_SECONDARY = 64

    fun isStylus(toolType: Int): Boolean =
        toolType == TOOL_TYPE_STYLUS || toolType == TOOL_TYPE_ERASER

    /**
     * 這一筆要按住哪個滑鼠鍵：橡皮擦端或筆側鍵（primary）是右鍵，
     * secondary 是中鍵，其餘左鍵。落筆當下決定，整筆不換鍵。
     */
    fun buttonFor(toolType: Int, buttonState: Int): Int = when {
        toolType == TOOL_TYPE_ERASER -> NativeBridge.BUTTON_RIGHT
        buttonState and BUTTON_STYLUS_PRIMARY != 0 -> NativeBridge.BUTTON_RIGHT
        buttonState and BUTTON_STYLUS_SECONDARY != 0 -> NativeBridge.BUTTON_MIDDLE
        else -> NativeBridge.BUTTON_LEFT
    }

    /** View 座標換成畫面比例（0 到 1），超出畫面矩形夾到邊緣；矩形還沒量好回 null */
    fun normInPicture(
        x: Float, y: Float,
        pictureLeft: Float, pictureTop: Float,
        pictureWidth: Float, pictureHeight: Float
    ): Pair<Float, Float>? {
        if (pictureWidth <= 0f || pictureHeight <= 0f) return null
        if (!x.isFinite() || !y.isFinite()) return null
        return Pair(
            ((x - pictureLeft) / pictureWidth).coerceIn(0f, 1f),
            ((y - pictureTop) / pictureHeight).coerceIn(0f, 1f)
        )
    }

    /** 點是不是落在畫面矩形內（黑邊不算）。落筆／懸停在黑邊一律忽略，不夾到邊緣誤點 */
    fun isInsidePicture(
        x: Float, y: Float,
        pictureLeft: Float, pictureTop: Float,
        pictureWidth: Float, pictureHeight: Float
    ): Boolean =
        pictureWidth > 0f && pictureHeight > 0f && x.isFinite() && y.isFinite() &&
            x >= pictureLeft && x <= pictureLeft + pictureWidth &&
            y >= pictureTop && y <= pictureTop + pictureHeight

    /**
     * 懸停要不要移游標：筆已落下（拖曳中）不移；手指手勢進行中也不移，
     * 不然手指按住左鍵拖曳時筆一靠近，游標被筆搶走、拖的東西跟著飛。
     */
    fun hoverShouldMove(stylusDown: Boolean, fingerGestureActive: Boolean): Boolean =
        !stylusDown && !fingerGestureActive

    // MotionEvent actionMasked 的值，同樣用字面值避免 import android.*
    const val ACTION_UP = 1
    const val ACTION_CANCEL = 3
    const val ACTION_POINTER_UP = 6

    /**
     * 這個抬起事件要不要放開筆按住的鍵：整串觸控結束（UP／CANCEL）無條件放開並清狀態，
     * 就算 pointerId 對不上（狀態已污染時也不能永遠卡著）；POINTER_UP 只認筆自己那指。
     */
    fun shouldReleaseOnUp(actionMasked: Int, upPointerId: Int, stylusPointerId: Int): Boolean =
        when (actionMasked) {
            ACTION_UP, ACTION_CANCEL -> true
            ACTION_POINTER_UP -> upPointerId == stylusPointerId
            else -> false
        }
}
