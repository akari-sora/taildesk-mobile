// SPDX-License-Identifier: AGPL-3.0-only

package com.taildesk.mobile

import android.Manifest
import android.app.Activity
import android.app.DownloadManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.text.format.DateUtils
import android.text.format.Formatter
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast

/**
 * 傳檔案的面板（files_panel.xml）：挑照片或檔案送去電腦、收下電腦上複製的檔案、看進度。
 * 連線頁和工作階段都用同一個，疊在頁面上面，不開新視窗。第一次打開才建立畫面。
 */
class TransferPanel(
    private val activity: Activity,
    private val root: ViewGroup,
    private val settings: AppSettings,
    private val onClosed: () -> Unit
) : TransferCenter.Listener {
    /** 目前這台電腦複製的檔案，和它會不會告訴我們；不在工作階段裡是 null */
    class Offer(val files: HostFiles, val supported: Boolean)

    private class Row(val view: View) {
        val name: TextView = view.findViewById(R.id.file_name)
        val progress: ProgressBar = view.findViewById(R.id.file_progress)
        val detail: TextView = view.findViewById(R.id.file_detail)
        val action: ImageButton = view.findViewById(R.id.file_action)
    }

    private var page: View? = null
    private var peer: TransferPeer? = null
    private var offer: Offer? = null
    private var insets = IntArray(4)
    private val rows = HashMap<Int, Row>()

    /** 清單現在的樣子：每一段的標題和編號。一樣就只更新內容，捲動和焦點不會跳 */
    private var layout: List<Pair<Int, List<Int>>> = emptyList()
    private var runningHeader: TextView? = null

    /** 等使用者回答權限的時候先記著要收什麼 */
    private var waitingForStorage: Pair<TransferPeer, List<HostFile>>? = null

    val isOpen: Boolean get() = page?.visibility == View.VISIBLE

    fun open(to: TransferPeer?, offer: Offer? = null) {
        peer = to
        this.offer = offer
        val page = page ?: build().also { page = it }
        layoutCard()
        page.findViewById<TextView>(R.id.files_title).text =
            to?.let { activity.getString(R.string.files_with, it.name) } ?: activity.getString(R.string.files_title)
        page.findViewById<View>(R.id.files_send).visibility = if (to == null) View.GONE else View.VISIBLE
        page.visibility = View.VISIBLE
        TransferCenter.get(activity).addListener(this)
        refreshOffer()
        onTransfersChanged()
        // 觸控時按鈕拿不到焦點，由整頁拿：不然實體鍵盤打的字還會送到面板底下的電腦
        if (!page.findViewById<View>(R.id.files_close).requestFocus()) page.requestFocus()
    }

    fun close() {
        if (!isOpen) return
        page?.visibility = View.GONE
        TransferCenter.existing?.removeListener(this)
        onClosed()
    }

    /** 工作階段結束：那台電腦提供的檔案不再算數 */
    fun forgetOffer() {
        offer = null
        if (isOpen) refreshOffer()
    }

    fun release() {
        TransferCenter.existing?.removeListener(this)
    }

    /** 螢幕邊緣要讓開的距離（系統列、瀏海、螢幕鍵盤） */
    fun onInsets(left: Int, top: Int, right: Int, bottom: Int) {
        insets = intArrayOf(left, top, right, bottom)
        layoutCard()
    }

    private fun build(): View {
        val built = activity.layoutInflater.inflate(R.layout.files_panel, root, false)
        built.isFocusableInTouchMode = true
        built.defaultFocusHighlightEnabled = false
        root.addView(built)
        built.setOnClickListener { close() }
        built.findViewById<View>(R.id.files_close).setOnClickListener { close() }
        built.findViewById<View>(R.id.files_photos).setOnClickListener { pick(photos = true) }
        built.findViewById<View>(R.id.files_pick).setOnClickListener { pick(photos = false) }
        built.findViewById<View>(R.id.files_save).setOnClickListener { offer?.let { saveOffered(it.files) } }
        built.findViewById<View>(R.id.files_clear).setOnClickListener { TransferCenter.get(activity).clearOver() }
        destinationPicker(activity, built.findViewById(R.id.files_destination), settings)
        built.addOnLayoutChangeListener { _, l, _, r, _, oldL, _, oldR, _ -> if (r - l != oldR - oldL) built.post { layoutCard() } }
        return built
    }

    private fun layoutCard() {
        val page = page ?: return
        page.setPadding(insets[0], insets[1], insets[2], insets[3])
        val card = page.findViewById<View>(R.id.files_card)
        val room = (if (page.width > 0) page.width else root.width) - insets[0] - insets[2] - dp(24)
        val width = if (room > dp(MAX_WIDTH_DP)) dp(MAX_WIDTH_DP) else ViewGroup.LayoutParams.MATCH_PARENT
        val params = card.layoutParams as FrameLayout.LayoutParams
        if (params.width == width) return
        params.width = width
        card.layoutParams = params
    }

    private fun note(to: TransferPeer?, offer: Offer?): String = listOfNotNull(
        // http 沒有加密：同一個網路上的人看得到內容
        activity.getString(R.string.files_unencrypted).takeIf { to != null && !to.address.startsWith("https://") },
        when {
            // 已經有檔案可以存，就不用教怎麼做
            offer == null || offer.files.offered.isNotEmpty() -> null
            offer.supported -> activity.getString(R.string.files_copy_hint)
            else -> activity.getString(R.string.files_host_too_old)
        }
    ).joinToString("\n")

    // ---- 電腦上複製的檔案 ----

    fun refreshOffer() {
        val page = page ?: return
        val files = offer?.files?.offered.orEmpty()
        page.findViewById<View>(R.id.files_offered).visibility = if (files.isEmpty()) View.GONE else View.VISIBLE
        page.findViewById<TextView>(R.id.files_offered_text).text = offerText(activity, offer?.files)
        page.findViewById<TextView>(R.id.files_note).apply {
            text = note(peer, offer)
            visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
        }
    }

    private fun saveOffered(files: HostFiles) {
        val from = peer ?: return
        receive(from, files.take())
        refreshOffer()
    }

    /** 收下電腦上複製的檔案。Android 9 要先有儲存權限 */
    fun receive(from: TransferPeer, files: List<HostFile>) {
        if (PhoneDownloads.needsPermission && !granted(Manifest.permission.WRITE_EXTERNAL_STORAGE)) {
            waitingForStorage = from to files
            activity.requestPermissions(arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE), REQUEST_STORAGE)
            return
        }
        askToNotify()
        TransferCenter.get(activity).receive(from, files)
    }

    // ---- 挑檔案 ----

    private fun pick(photos: Boolean) {
        val intents = if (photos) photoPickers() else listOf(
            Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
                .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true),
            anyContent("*/*")
        )
        for (intent in intents) {
            try {
                @Suppress("DEPRECATION")
                activity.startActivityForResult(intent, REQUEST_PICK)
                return
            } catch (e: ActivityNotFoundException) {
                // 這支手機沒有這種選擇器，用下一種
            }
        }
        toast(R.string.files_no_picker)
    }

    private fun photoPickers(): List<Intent> {
        val general = anyContent("*/*").putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("image/*", "video/*"))
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return listOf(general)
        val picker = Intent(MediaStore.ACTION_PICK_IMAGES)
            .putExtra(MediaStore.EXTRA_PICK_IMAGES_MAX, MediaStore.getPickImagesMaxLimit())
        return listOf(picker, general)
    }

    private fun anyContent(type: String) = Intent(Intent.ACTION_GET_CONTENT)
        .addCategory(Intent.CATEGORY_OPENABLE).setType(type).putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)

    /** 回 true 代表是這裡開的選擇器 */
    fun onActivityResult(request: Int, result: Int, data: Intent?): Boolean {
        if (request != REQUEST_PICK) return false
        val to = peer
        if (result != Activity.RESULT_OK || data == null || to == null) return true
        askToNotify()
        TransferCenter.get(activity).send(to, urisIn(data), settings.sendTo)
        if (!isOpen) open(to, offer)
        return true
    }

    fun onPermissionResult(request: Int, results: IntArray) {
        if (request != REQUEST_STORAGE) return
        val (from, files) = waitingForStorage ?: return
        waitingForStorage = null
        if (results.firstOrNull() == PackageManager.PERMISSION_GRANTED) receive(from, files)
        else toast(R.string.files_storage_needed)
    }

    /** 選擇器開著的時候系統可能把 App 收掉；回來時要記得是哪一台 */
    fun save(state: Bundle) {
        peer?.let { state.putStringArray(STATE_PEER, arrayOf(it.address, it.name)) }
    }

    fun restore(state: Bundle?) {
        val (address, name) = state?.getStringArray(STATE_PEER) ?: return
        peer = TransferPeer(address, name)
    }

    /** 沒有通知的權限也照傳，只是看不到進度通知。只問一次 */
    private fun askToNotify() {
        askToNotify(activity, settings)
    }

    private fun granted(permission: String) =
        activity.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    // ---- 清單 ----

    override fun onTransfersChanged() {
        val page = page ?: return
        val items = TransferCenter.get(activity).items
        val (over, running) = items.partition { it.state.isOver }
        val sections = listOf(
            // 一次分享幾百張照片時，每傳完一個就重排幾百列會卡住
            R.string.files_running to running.sortedBy { it.state == TransferState.WAITING }.take(MAX_OPEN),
            R.string.files_received to over.filter { !it.sending }.asReversed().take(MAX_OVER),
            R.string.files_sent to over.filter { it.sending }.asReversed().take(MAX_OVER)
        ).filter { it.second.isNotEmpty() }
        val wanted = sections.map { (title, list) -> title to list.map { it.id } }
        if (wanted != layout) rebuild(page.findViewById(R.id.files_list), sections)
        layout = wanted
        runningHeader?.text = activity.getString(R.string.files_running) + if (running.size > MAX_OPEN) " (${running.size})" else ""
        for ((_, list) in sections) for (item in list) rows[item.id]?.let { bind(it, item) }
        page.findViewById<View>(R.id.files_clear).visibility = if (over.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun rebuild(list: LinearLayout, sections: List<Pair<Int, List<Transfer>>>) {
        list.removeAllViews()
        val old = HashMap(rows)
        rows.clear()
        runningHeader = null
        for ((title, items) in sections) {
            val header = TextView(activity, null, 0, R.style.Text_Section)
            header.setText(title)
            if (title == R.string.files_running) runningHeader = header
            header.setPadding(0, dp(16), 0, dp(4))
            list.addView(header)
            for (item in items) {
                val row = old[item.id] ?: Row(activity.layoutInflater.inflate(R.layout.row_file, list, false))
                rows[item.id] = row
                list.addView(row.view)
            }
        }
    }

    private fun bind(row: Row, item: Transfer) {
        val detail = detail(item)
        row.name.text = item.name
        row.detail.text = detail
        row.detail.setTextColor(
            activity.getColor(if (item.state == TransferState.FAILED) R.color.danger else R.color.text_secondary)
        )
        row.progress.visibility = if (item.state == TransferState.RUNNING) View.VISIBLE else View.GONE
        row.progress.isIndeterminate = item.permille < 0
        if (item.permille >= 0) row.progress.progress = item.permille
        row.view.contentDescription = "${item.name}, $detail"
        val opens = item.state == TransferState.DONE && !item.sending
        row.view.isFocusable = opens
        if (opens) row.view.setOnClickListener { view(item) } else {
            row.view.setOnClickListener(null)
            row.view.isClickable = false
        }
        val center = TransferCenter.get(activity)
        when (item.state) {
            TransferState.WAITING, TransferState.RUNNING -> action(row, item, R.drawable.ic_close, R.string.cancel) { center.cancel(item.id) }
            TransferState.FAILED, TransferState.CANCELLED ->
                action(row, item, R.drawable.ic_refresh, R.string.retry) { center.retry(item.id) }
            TransferState.DONE -> row.action.visibility = View.GONE
        }
    }

    private fun action(row: Row, item: Transfer, icon: Int, label: Int, run: () -> Unit) {
        row.action.visibility = View.VISIBLE
        row.action.setImageResource(icon)
        row.action.contentDescription = "${activity.getString(label)} ${item.name}"
        row.action.setOnClickListener { run() }
    }

    private fun detail(item: Transfer): String = when (item.state) {
        TransferState.WAITING -> activity.getString(R.string.files_waiting)
        TransferState.RUNNING -> listOfNotNull(
            if (item.size > 0) activity.getString(R.string.files_progress, size(item.done), size(item.size)) else size(item.done),
            item.bytesPerSecond.takeIf { it > 0 }?.let { activity.getString(R.string.files_speed, size(it)) },
            item.secondsLeft.takeIf { it >= 0 }?.let { activity.getString(R.string.files_left, DateUtils.formatElapsedTime(it)) }
        ).joinToString(" · ")
        TransferState.DONE -> "${size(item.size)} · ${if (item.sending) sentTo(item) else activity.getString(R.string.files_saved_in, FOLDER)}"
        TransferState.CANCELLED -> activity.getString(R.string.files_cancelled)
        TransferState.FAILED -> when (item.failure ?: TransferFailure.NETWORK) {
            TransferFailure.NETWORK -> activity.getString(R.string.files_failed_network)
            TransferFailure.STALLED -> activity.getString(R.string.files_failed_stalled)
            TransferFailure.REFUSED -> activity.getString(R.string.files_failed_refused, item.detail)
            TransferFailure.NEEDS_TOKEN -> activity.getString(R.string.files_failed_token)
            TransferFailure.GONE -> activity.getString(R.string.files_failed_gone)
            TransferFailure.NO_SPACE -> activity.getString(R.string.files_failed_space)
            TransferFailure.UNREADABLE -> activity.getString(R.string.files_failed_unreadable)
            TransferFailure.NOT_SAVED -> activity.getString(R.string.files_failed_not_saved)
        }
    }

    private fun sentTo(item: Transfer): String =
        "${item.computer}, ${activity.getString(sendToLabel(item.sendTo ?: SendTo.DOWNLOADS))}"

    private fun size(bytes: Long): String = Formatter.formatShortFileSize(activity, bytes.coerceAtLeast(0))

    /** 打開收到的檔案；沒有 App 能開就去下載資料夾 */
    private fun view(item: Transfer) {
        val uri = item.saved?.let { Uri.parse(it) }
        val open = uri?.let {
            Intent(Intent.ACTION_VIEW).setDataAndType(it, activity.contentResolver.getType(it))
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        for (intent in listOfNotNull(open, Intent(DownloadManager.ACTION_VIEW_DOWNLOADS))) {
            if (runCatching { activity.startActivity(intent) }.isSuccess) return
        }
        toast(R.string.files_no_viewer)
    }

    private fun toast(text: Int) = Toast.makeText(activity, text, Toast.LENGTH_LONG).show()

    private fun dp(value: Int): Int = (value * activity.resources.displayMetrics.density + 0.5f).toInt()

    companion object {
        /** 使用者在檔案 App 裡看到的位置 */
        const val FOLDER = "Download/${PhoneDownloads.FOLDER}"
        private const val REQUEST_PICK = 11
        private const val REQUEST_STORAGE = 12
        private const val REQUEST_NOTIFY = 13
        private const val STATE_PEER = "files_peer"
        private const val MAX_WIDTH_DP = 560
        private const val MAX_OVER = 100
        private const val MAX_OPEN = 60

        fun sendToLabel(where: SendTo): Int = when (where) {
            SendTo.DOWNLOADS -> R.string.files_to_downloads
            SendTo.DESKTOP -> R.string.files_to_desktop
            SendTo.CLIPBOARD -> R.string.files_to_clipboard
        }

        fun offerText(context: Context, files: HostFiles?): String {
            val offered = files?.offered.orEmpty()
            val size = Formatter.formatShortFileSize(context, files?.totalSize ?: 0)
            return if (offered.size == 1) "${FileNames.safe(offered[0].name)} · $size"
            else context.getString(R.string.files_offered, offered.size, size)
        }

        /** 沒有通知的權限也照傳，只是看不到進度通知。只問一次；有跳出視窗才回 true */
        fun askToNotify(activity: Activity, settings: AppSettings): Boolean {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || settings.askedToNotify) return false
            settings.askedToNotify = true
            val permission = Manifest.permission.POST_NOTIFICATIONS
            if (activity.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED) return false
            activity.requestPermissions(arrayOf(permission), REQUEST_NOTIFY)
            return true
        }

        /** 選擇器和分享的 Intent 裡的檔案，照順序、不重複 */
        fun urisIn(data: Intent): List<Uri> {
            val clip = data.clipData
            val many = (0 until (clip?.itemCount ?: 0)).mapNotNull { clip?.getItemAt(it)?.uri }
            return many.ifEmpty { listOfNotNull(data.data) }.distinct()
        }

        /** 「存到電腦的哪裡」的三個選項；選了就記住。分享的畫面也用這個 */
        fun destinationPicker(context: Context, row: LinearLayout, settings: AppSettings) {
            val views = SendTo.entries.map { where ->
                TextView(context, null, 0, R.style.Segment).apply {
                    setText(sendToLabel(where))
                    maxLines = 1
                    isFocusable = true
                }
            }
            fun refresh() = SendTo.entries.forEachIndexed { i, where ->
                views[i].isActivated = where == settings.sendTo
                // 朗讀時說得出選的是哪一個
                views[i].isSelected = where == settings.sendTo
            }
            val density = context.resources.displayMetrics.density
            views.forEachIndexed { i, view ->
                view.setOnClickListener {
                    settings.sendTo = SendTo.entries[i]
                    refresh()
                }
                val params = LinearLayout.LayoutParams(0, (48 * density).toInt(), 1f)
                if (i > 0) params.marginStart = (8 * density).toInt()
                row.addView(view, params)
            }
            refresh()
        }
    }
}
