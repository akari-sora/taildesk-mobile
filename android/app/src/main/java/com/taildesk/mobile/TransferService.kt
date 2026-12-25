// SPDX-License-Identifier: AGPL-3.0-only

package com.taildesk.mobile

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.os.Build
import android.os.IBinder
import android.os.PowerManager

/**
 * 傳檔案時的前景服務：App 到了背景、螢幕關了也繼續傳，通知上有進度和「取消」。
 * 傳輸本身在 [TransferCenter]，這裡只讓程序活著；全部傳完就自己停。
 */
class TransferService : Service(), TransferCenter.Listener {
    private val center by lazy { TransferCenter.get(this) }
    private val notifications by lazy { getSystemService(NotificationManager::class.java) }
    private var wakeLock: PowerManager.WakeLock? = null
    private var shown: Pair<Int, Int>? = null

    override fun onCreate() {
        super.onCreate()
        makeChannel(this)
        center.addListener(this)
        // 螢幕關掉之後 CPU 會睡著，傳到一半就停了。有時限：萬一哪裡沒放掉，不會把電吃光
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "TailDesk:files")
            .apply { setReferenceCounted(false) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) center.cancelAll()
        // 用 startForegroundService 啟動的，不管有沒有事做都要先上通知
        val notification = progressNotification(TransferSummary(center.round))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(PROGRESS_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(PROGRESS_ID, notification)
        }
        onTransfersChanged()
        // 程序被收掉之後清單就沒了，重開也沒有事做
        return START_NOT_STICKY
    }

    override fun onTransfersChanged() {
        val summary = TransferSummary(center.round)
        if (!center.isActive) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            if (summary.total > 0 && !MainActivity.isVisible) notifications.notify(RESULT_ID, resultNotification(summary))
            return
        }
        wakeLock?.acquire(WAKE_LOCK_MS)
        val now = summary.running to summary.permille / 10
        if (now == shown) return
        shown = now
        notifications.notify(PROGRESS_ID, progressNotification(summary))
    }

    /** Android 15 起一天最多跑六小時；時間到了要馬上停，不然系統會當成當掉 */
    override fun onTimeout(startId: Int, fgsType: Int) {
        center.cancelAll()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        center.removeListener(this)
        wakeLock?.release()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun progressNotification(summary: TransferSummary): Notification {
        val cancel = PendingIntent.getService(
            this, 0, Intent(this, TransferService::class.java).setAction(ACTION_CANCEL), PendingIntent.FLAG_IMMUTABLE
        )
        return base()
            .setContentTitle(getString(R.string.files_notification_progress, summary.done + summary.failed, summary.total))
            .setProgress(1000, summary.permille.coerceAtLeast(0), summary.permille < 0)
            .setOngoing(true)
            .addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, R.drawable.ic_close), getString(R.string.cancel), cancel
                ).build()
            )
            .build()
    }

    private fun resultNotification(summary: TransferSummary): Notification = base()
        .setContentTitle(
            if (summary.failed == 0) getString(R.string.files_notification_done, summary.done)
            else getString(R.string.files_notification_failed, summary.done, summary.failed)
        )
        .setAutoCancel(true)
        .build()

    /** 通知上不寫檔名：鎖定畫面上看得到 */
    private fun base(): Notification.Builder {
        val open = Intent(this, MainActivity::class.java).putExtra(MainActivity.EXTRA_FILES, true)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_files)
            .setColor(getColor(R.color.accent))
            .setOnlyAlertOnce(true)
            .setContentIntent(
                PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            )
    }

    companion object {
        private const val ACTION_CANCEL = "com.taildesk.mobile.CANCEL_FILES"
        private const val CHANNEL = "files"
        private const val PROGRESS_ID = 1
        private const val RESULT_ID = 2
        private const val WAKE_LOCK_MS = 60_000L

        /** 重複建立沒有作用，但會更新成目前語言的名稱 */
        private fun makeChannel(context: Context) {
            val channel = NotificationChannel(
                CHANNEL, context.getString(R.string.files_channel), NotificationManager.IMPORTANCE_LOW
            )
            context.getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }
}
