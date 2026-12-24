// SPDX-License-Identifier: AGPL-3.0-only

package com.taildesk.mobile

/** Android 10 以前不會分開說「導覽列多高、螢幕鍵盤多高」，只給一個底部內縮 */
object OldInsets {
    /**
     * 螢幕鍵盤佔的高度，沒開是 0。[bottom] 是整個底部內縮，[navigationBar] 是導覽列的高度：
     * 導覽列藏起來時 [bottom] 仍然可能是它的高度，那不是鍵盤。
     */
    fun keyboard(bottom: Int, navigationBar: Int): Int = if (bottom > navigationBar) bottom else 0
}
