// SPDX-License-Identifier: AGPL-3.0-only

package com.taildesk.mobile

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.PersistableBundle
import android.view.View

/**
 * 工作階段裡的剪貼簿：鍵盤面板和選單的「貼上」（手機 → 主機），
 * 和主機複製了文字時的提示和「複製到手機」（主機 → 手機，規則在 [HostClipboard]）。
 */
class ClipboardPanel(
    private val activity: Activity,
    page: View,
    private val session: () -> SessionController?,
    /** 送出前先放開黏住的修飾鍵，不然會變成快速鍵 */
    private val releaseModifiers: () -> Unit,
    /** 一句給使用者看的話 */
    private val tell: (String) -> Unit
) {
    private val manager = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    private val bar: View = page.findViewById(R.id.host_copied_bar)
    private val copyButton: View = page.findViewById(R.id.copy_to_phone_button)
    private val hostClipboard = HostClipboard(::writeToPhone)
    private val hideBar = Runnable { bar.visibility = View.GONE }

    val hasHostText: Boolean get() = hostClipboard.hasText

    /** The host-copied notice bar, for hit testing by the session screen. */
    val copiedBar: View get() = bar

    init {
        page.findViewById<View>(R.id.paste_button).setOnClickListener { paste() }
        page.findViewById<View>(R.id.host_copied_button).setOnClickListener { copyToPhone() }
        copyButton.setOnClickListener { copyToPhone() }
    }

    /** 提示幾秒後自己收起來；之後還可以從鍵盤面板複製 */
    fun onHostText(text: String) {
        hostClipboard.onHostText(text)
        refresh()
        if (hostClipboard.hasText) bar.postDelayed(hideBar, BAR_MS)
    }

    /** 工作階段開始和結束時：上一台主機的文字不留著 */
    fun clear() {
        hostClipboard.clear()
        refresh()
    }

    private fun refresh() {
        bar.removeCallbacks(hideBar)
        val shown = if (hostClipboard.hasText) View.VISIBLE else View.GONE
        bar.visibility = shown
        copyButton.visibility = shown
    }

    fun copyToPhone() {
        if (!hostClipboard.copyToPhone()) {
            tell(activity.getString(R.string.copy_too_long))
            return
        }
        refresh()
        // Android 13 起系統自己會顯示「已複製」
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) tell(activity.getString(R.string.copied))
    }

    private fun writeToPhone(text: String): Boolean {
        val clip = ClipData.newPlainText("", text)
        // ClipDescription.EXTRA_IS_SENSITIVE（API 33）：可能是密碼，系統的提示不要把內容秀出來
        clip.description.extras = PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
        return try {
            manager.setPrimaryClip(clip)
            true
        } catch (e: RuntimeException) {
            // 太長的文字過不了系統的行程間通訊（TransactionTooLargeException）
            false
        }
    }

    fun paste() {
        val controller = session()
        if (controller == null) {
            tell(activity.getString(R.string.notice_not_sent))
            return
        }
        val clip = manager.primaryClip
        val text = if (clip != null && clip.itemCount > 0) clip.getItemAt(0).coerceToText(activity) else null
        val plan = ClipboardTyping.plan(text?.toString(), ClipboardTyping.PASTE_MAX_CHARS)
        when {
            plan.isEmpty -> tell(activity.getString(R.string.clipboard_empty))
            controller.pasteMode == TextInputMode.KEYS && plan.typeable == 0 ->
                tell(activity.getString(R.string.clipboard_untyped_only, plan.untypeable))
            else -> {
                releaseModifiers()
                if (!controller.paste(plan.text)) {
                    tell(activity.getString(R.string.notice_not_sent))
                } else if (plan.truncated > 0) {
                    val sent = plan.typeable + plan.untypeable
                    tell(activity.getString(R.string.clipboard_typing_truncated, sent, plan.truncated))
                }
            }
        }
    }

    private companion object {
        const val BAR_MS = 10_000L
    }
}
