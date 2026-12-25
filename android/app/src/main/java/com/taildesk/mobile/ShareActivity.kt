// SPDX-License-Identifier: AGPL-3.0-only

package com.taildesk.mobile

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

/**
 * 別的 App「分享」過來的檔案：選一台電腦就送過去，不用先連上去看畫面。
 * 小小的一個視窗，送出之後就關掉，進度在通知和 App 的傳檔案面板裡。
 */
class ShareActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val files = shared(intent)
        val settings = AppSettings(this)
        val hosts = settings.savedHosts
        if (files.isEmpty()) {
            Toast.makeText(this, R.string.share_nothing, Toast.LENGTH_LONG).show()
            finish()
            return
        }
        setContentView(R.layout.share_page)
        findViewById<TextView>(R.id.share_title).text = getString(R.string.share_title, files.size)
        findViewById<View>(R.id.share_cancel).setOnClickListener { finish() }
        TransferPanel.destinationPicker(this, findViewById(R.id.share_destination), settings)
        val list = findViewById<LinearLayout>(R.id.share_hosts)
        if (hosts.isEmpty()) {
            findViewById<View>(R.id.share_none).visibility = View.VISIBLE
            return
        }
        for (host in hosts) {
            val row = TextView(this, null, 0, R.style.Text_Body).apply {
                text = host.name
                minimumHeight = (52 * resources.displayMetrics.density).toInt()
                gravity = android.view.Gravity.CENTER_VERTICAL
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                isFocusable = true
                setBackgroundResource(R.drawable.bg_menu_row)
                val side = (12 * resources.displayMetrics.density).toInt()
                setPadding(side, 0, side, 0)
                setOnClickListener {
                    val start = {
                        TransferCenter.get(this@ShareActivity)
                            .send(TransferPeer(host.address, host.name), files, settings.sendTo)
                        Toast.makeText(this@ShareActivity, getString(R.string.share_sending, host.name), Toast.LENGTH_SHORT)
                            .show()
                        finish()
                    }
                    // 這裡送完就沒有畫面了，進度和取消只在通知上，所以先問
                    if (TransferPanel.askToNotify(this@ShareActivity, settings)) afterAsking = start else start()
                }
            }
            list.addView(row)
        }
    }

    private var afterAsking: (() -> Unit)? = null

    /** 答應或拒絕都照送 */
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        afterAsking?.invoke()
        afterAsking = null
    }

    private fun shared(intent: Intent): List<Uri> {
        @Suppress("DEPRECATION")
        val extra = when (intent.action) {
            Intent.ACTION_SEND ->
                if (Build.VERSION.SDK_INT >= 33) listOfNotNull(intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java))
                else listOfNotNull(intent.getParcelableExtra(Intent.EXTRA_STREAM) as? Uri)
            Intent.ACTION_SEND_MULTIPLE ->
                (if (Build.VERSION.SDK_INT >= 33) intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
                else intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM)).orEmpty()
            else -> emptyList()
        }
        // 只收別的 App 用內容提供者交出來的：file:// 可能被用來騙我們把自己的檔案送出去
        return extra.filter { it.scheme == "content" && it.authority?.startsWith(packageName) != true }.distinct()
    }
}
