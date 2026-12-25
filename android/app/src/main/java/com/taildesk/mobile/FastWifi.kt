// SPDX-License-Identifier: AGPL-3.0-only

package com.taildesk.mobile

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build

/**
 * 看著遠端畫面時，請系統不要讓 Wi-Fi 在兩個封包之間打瞌睡：省電模式會讓封包晚幾十毫秒才到，而且忽快忽慢。
 * 比較耗電，所以只在畫面看得到的時候要。手機不支援、沒有接 Wi-Fi 時沒有作用。
 */
class FastWifi(context: Context) {
    private val lock = runCatching {
        // Android 10 起有低延遲模式，螢幕亮著、App 在最前面才會生效；之前的只有「不省電」
        @Suppress("DEPRECATION")
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) WifiManager.WIFI_MODE_FULL_LOW_LATENCY
        else WifiManager.WIFI_MODE_FULL_HIGH_PERF
        context.applicationContext.getSystemService(WifiManager::class.java)
            ?.createWifiLock(mode, "TailDesk:picture")
            ?.apply { setReferenceCounted(false) }
    }.getOrNull()

    /** 重複呼叫沒有關係。要不到也不影響連線 */
    @Synchronized
    fun hold(on: Boolean) {
        val lock = lock ?: return
        runCatching { if (on) lock.acquire() else if (lock.isHeld) lock.release() }
    }
}
