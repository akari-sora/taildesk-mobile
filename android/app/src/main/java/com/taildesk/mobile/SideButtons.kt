// SPDX-License-Identifier: AGPL-3.0-only

package com.taildesk.mobile

import android.app.Activity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.LinearLayout

/**
 * 黑邊上的四個按鈕：操作、鍵盤、顯示桌面、所有視窗，點一下就做。
 * 位置由 [SideKeys] 算；放不下的時候整排不見，用原本浮著的把手。
 */
class SideButtons(private val activity: Activity, private val row: LinearLayout, private val actions: Actions) {
    interface Actions {
        fun onOperations()
        fun onKeyboard()

        /** 送一個組合鍵 */
        fun onShortcut(meaning: RemoteShortcut.Meaning)
    }

    private val density = activity.resources.displayMetrics.density
    private val size = dp(SIZE_DP)
    private val gap = dp(GAP_DP)
    private var spot: SideKeys.Spot? = null

    val isShown: Boolean get() = spot != null

    /** 滑鼠在按鈕那一段的黑邊裡：從畫面的邊到按鈕都算 */
    fun isBeside(x: Float, y: Float, picture: SideKeys.Edges?, slop: Int): Boolean =
        SideKeys.isBeside(x, y, spot, picture, COUNT * size + (COUNT - 1) * gap, slop)

    /** 重新決定放哪裡；[allowed] 是 false 就收起來。回傳有沒有變 */
    fun update(allowed: Boolean, width: Int, height: Int, picture: SideKeys.Edges?, safe: SideKeys.Edges): Boolean {
        val length = COUNT * size + (COUNT - 1) * gap
        val next = if (allowed) SideKeys.place(width, height, picture, safe, size, length, gap) else null
        if (next == spot) return false
        val wasShown = isShown
        spot = next
        if (next == null) {
            row.visibility = View.GONE
            return wasShown
        }
        if (row.childCount == 0) build()
        val across = next.side == SideKeys.Side.BOTTOM
        row.orientation = if (across) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        for (i in 1 until row.childCount) {
            val button = row.getChildAt(i)
            val params = button.layoutParams as LinearLayout.LayoutParams
            params.marginStart = if (across) gap else 0
            params.topMargin = if (across) 0 else gap
            // 要指派回去才算數：只改 marginStart，實際用的左邊距還是舊的，手機轉向後間距會不見或多出來
            button.layoutParams = params
        }
        // 用絕對座標，不受從右到左的排版影響
        row.translationX = next.x.toFloat() - row.left
        row.translationY = next.y.toFloat() - row.top
        row.visibility = View.VISIBLE
        return !wasShown
    }

    private fun build() {
        add(R.drawable.ic_more, R.string.side_operations) { actions.onOperations() }
        add(R.drawable.ic_keyboard, R.string.keyboard) { actions.onKeyboard() }
        add(R.drawable.ic_desktop, R.string.shortcut_show_desktop) { actions.onShortcut(RemoteShortcut.Meaning.SHOW_DESKTOP) }
        add(R.drawable.ic_windows, R.string.shortcut_task_view) { actions.onShortcut(RemoteShortcut.Meaning.TASK_VIEW) }
    }

    private fun add(icon: Int, label: Int, run: () -> Unit) {
        val button = ImageButton(activity)
        button.setImageResource(icon)
        button.setBackgroundResource(R.drawable.bg_side_key)
        button.contentDescription = activity.getString(label)
        button.tooltipText = button.contentDescription
        // 不要把實體鍵盤的焦點從遠端畫面拿走
        button.isFocusable = false
        button.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            run()
        }
        row.addView(button, ViewGroup.LayoutParams(size, size))
    }

    private fun dp(value: Int): Int = (value * density + 0.5f).toInt()

    private companion object {
        const val COUNT = 4
        const val SIZE_DP = 48
        const val GAP_DP = 8
    }
}
