// SPDX-License-Identifier: AGPL-3.0-only

package com.taildesk.mobile

import android.annotation.SuppressLint
import android.content.Context
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TableLayout
import android.widget.TableRow
import android.widget.TextView
import java.util.Locale

/**
 * 連線的數字：路徑、延遲、張數、流量、解碼器。點控制列的狀態點打開，再點一次或點面板關掉；平常是關的。
 * 開著時每秒重畫一次 App 自己有的數字，每 5 秒問主機一次路徑；關著什麼都不做。
 *
 * @param session 目前的工作階段；沒有就全部顯示「–」
 */
@SuppressLint("ViewConstructor")
class ConnectionPanel(context: Context, private val session: () -> SessionController?) : TableLayout(context) {
    private var path: NetworkPath = NetworkPath.NotReported
    private val poller = PathPoller(PATH_INTERVAL_MS, { session()?.networkPath() }) { found ->
        post {
            path = found
            if (isOpen) draw()
        }
    }
    private val redraw = object : Runnable {
        override fun run() {
            draw()
            postDelayed(this, REDRAW_MS)
        }
    }

    private val facts = ArrayList<Pair<TextView, TextView>>()
    private val pathText = fact(R.string.panel_path)
    private val roundTripText = fact(R.string.panel_round_trip)
    private val lossText = fact(R.string.panel_loss)
    private val rateText = fact(R.string.panel_frame_rate)
    private val bitrateText = fact(R.string.panel_bitrate)
    private val pictureText = fact(R.string.panel_picture)
    private val decoderText = fact(R.string.panel_decoder)
    private val decodeTimeText = fact(R.string.panel_decode_time)
    private val shownText = fact(R.string.panel_shown)
    private val skippedText = fact(R.string.panel_skipped)
    private val heldText = fact(R.string.panel_held)
    private val keyframesText = fact(R.string.panel_keyframes)

    /** 一列放幾組：橫放的手機放不下十二列 */
    private var perRow = 0

    val isOpen: Boolean get() = visibility == View.VISIBLE

    init {
        setBackgroundResource(R.drawable.bg_overlay_card)
        setPadding(dp(14), dp(10), dp(14), dp(10))
        visibility = View.GONE
        setOnClickListener { close() }
    }

    /** 放在畫面的左上角、控制列底下。[container] 變小或內縮改變時再叫一次 */
    fun place(container: View, left: Int, top: Int, right: Int) {
        val params = layoutParams as? FrameLayout.LayoutParams
            ?: FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        params.gravity = Gravity.TOP or Gravity.START
        params.setMargins(left, top, right, 0)
        layoutParams = params
        arrange(if (container.height < dp(SHORT_DP)) 2 else 1)
    }

    fun toggle() = if (isOpen) close() else open()

    fun open() {
        if (isOpen) return
        path = NetworkPath.NotReported
        visibility = View.VISIBLE
        poller.open()
        redraw.run()
    }

    fun close() {
        visibility = View.GONE
        removeCallbacks(redraw)
        poller.close()
    }

    override fun onDetachedFromWindow() {
        close()
        super.onDetachedFromWindow()
    }

    private fun draw() {
        val now = session()?.connectionNumbers()
        val locale = Locale.getDefault()
        pathText.text = describe(path)
        roundTripText.text = ConnectionFacts.roundTrip(now?.live)
        lossText.text = ConnectionFacts.loss(now?.live, locale)
        rateText.text = ConnectionFacts.frameRate(now?.live)
        bitrateText.text = ConnectionFacts.bitrate(now?.live, locale)
        pictureText.text = ConnectionFacts.picture(now?.picture)
        decoderText.text = ConnectionFacts.decoderName(now?.decoder)
        decodeTimeText.text = ConnectionFacts.decodeTime(now?.live, locale)
        shownText.text = ConnectionFacts.count(now?.decoder?.shown)
        skippedText.text = ConnectionFacts.count(now?.decoder?.skipped)
        heldText.text = ConnectionFacts.count(now?.decoder?.held)
        keyframesText.text = ConnectionFacts.count(now?.decoder?.keyframeRequests)
    }

    private fun describe(path: NetworkPath): String = when (path) {
        NetworkPath.Direct -> context.getString(R.string.panel_path_direct)
        is NetworkPath.Relayed ->
            if (path.region.isEmpty()) {
                context.getString(R.string.panel_path_relay)
            } else {
                context.getString(R.string.panel_path_relay_region, path.region)
            }
        NetworkPath.NotReported -> context.getString(R.string.panel_path_not_reported)
    }

    /** 加一組：左邊標題、右邊數字，回傳數字那格。排進表格是 [arrange] 的事 */
    private fun fact(label: Int): TextView {
        val title = TextView(context, null, 0, R.style.Text_Caption)
        title.setText(label)
        val value = TextView(context, null, 0, R.style.Text_Caption)
        value.setTextColor(context.getColor(R.color.text_primary))
        facts += title to value
        return value
    }

    private fun arrange(wanted: Int) {
        if (perRow == wanted) return
        perRow = wanted
        for (i in 0 until childCount) (getChildAt(i) as ViewGroup).removeAllViews()
        removeAllViews()
        for (line in facts.chunked(wanted)) {
            val row = TableRow(context)
            for ((i, fact) in line.withIndex()) {
                val (title, value) = fact
                title.setPadding(if (i > 0) dp(24) else 0, 0, dp(16), 0)
                row.addView(title)
                row.addView(value)
            }
            addView(row)
        }
        // 解碼器的名稱可能很長：數字那格放不下時折行
        for (i in 0 until wanted) setColumnShrinkable(i * 2 + 1, true)
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()

    private companion object {
        const val PATH_INTERVAL_MS = 5_000L
        const val REDRAW_MS = 1_000L
        const val SHORT_DP = 480
    }
}
