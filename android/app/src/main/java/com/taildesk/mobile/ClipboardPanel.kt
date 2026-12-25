// SPDX-License-Identifier: AGPL-3.0-only

package com.taildesk.mobile

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.PersistableBundle
import android.view.View
import android.widget.TextView

/**
 * 工作階段裡的剪貼簿：鍵盤面板和選單的「貼上」（手機 → 主機），
 * 和主機複製了文字或檔案時的提示（主機 → 手機，規則在 [HostClipboard] 和 [HostFiles]）。
 */
class ClipboardPanel(
    private val activity: Activity,
    page: View,
    private val session: () -> SessionController?,
    /** 送出前先放開黏住的修飾鍵，不然會變成快速鍵 */
    private val releaseModifiers: () -> Unit,
    /** 一句給使用者看的話 */
    private val tell: (String) -> Unit,
    /** 使用者要把電腦上複製的檔案存到手機 */
    private val saveFiles: (List<HostFile>) -> Unit
) {
    private val manager = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    private val bar: View = page.findViewById(R.id.host_copied_bar)

    /** 鍵盤面板第一次打開才有 */
    private var copyButton: View? = null
    private val barText: TextView = page.findViewById(R.id.host_copied_text)
    private val barButton: TextView = page.findViewById(R.id.host_copied_button)
    private val hostClipboard = HostClipboard(::writeToPhone)

    /** 電腦上複製的檔案；傳檔案的面板也看這一份 */
    val hostFiles = HostFiles()
    private val hideBar = Runnable { bar.visibility = View.GONE }

    val hasHostText: Boolean get() = hostClipboard.hasText

    init {
        barButton.setOnClickListener { if (hostFiles.offered.isEmpty()) copyToPhone() else saveToPhone() }
    }

    /** 鍵盤面板建好了：接上那裡的「貼上」和「複製到手機」 */
    fun attachKeys(panel: View) {
        panel.findViewById<View>(R.id.paste_button).setOnClickListener { paste() }
        copyButton = panel.findViewById<View>(R.id.copy_to_phone_button).also {
            it.setOnClickListener { copyToPhone() }
            it.visibility = if (hostClipboard.hasText) View.VISIBLE else View.GONE
        }
    }

    /** 提示幾秒後自己收起來；之後還可以從鍵盤面板複製 */
    fun onHostText(text: String) {
        hostClipboard.onHostText(text)
        // 新的內容取代檔案。檔案來的時候也會先收到一次空的文字
        hostFiles.clear()
        announce()
    }

    /** 電腦上複製了檔案。提示收起來之後，還可以從傳檔案的面板存 */
    fun onHostFiles(files: List<HostFile>) {
        hostFiles.onOffered(files)
        announce()
    }

    /** 電腦上有新的東西：提示出來一下，過一會兒自己收起來 */
    private fun announce() {
        bar.removeCallbacks(hideBar)
        bar.visibility = View.VISIBLE
        bar.postDelayed(hideBar, BAR_MS)
        refresh()
    }

    private fun saveToPhone() {
        val files = hostFiles.take()
        refresh()
        saveFiles(files)
    }

    /** 工作階段開始和結束時：上一台主機的東西不留著 */
    fun clear() {
        hostClipboard.clear()
        hostFiles.clear()
        refresh()
    }

    /** 面板那邊拿走檔案之後也要叫一次。提示已經收起來的話不會再出來 */
    fun refresh() {
        val files = hostFiles.offered.isNotEmpty()
        if (files) barText.text = TransferPanel.offerText(activity, hostFiles) else barText.setText(R.string.host_copied)
        barButton.setText(if (files) R.string.files_save else R.string.copy_to_phone)
        if (!files && !hostClipboard.hasText) {
            bar.removeCallbacks(hideBar)
            bar.visibility = View.GONE
        }
        copyButton?.visibility = if (hostClipboard.hasText) View.VISIBLE else View.GONE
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
        if (controller.viewOnly) return tell(activity.getString(R.string.view_only_on))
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
