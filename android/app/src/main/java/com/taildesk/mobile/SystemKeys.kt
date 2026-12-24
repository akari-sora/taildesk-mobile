package com.taildesk.mobile

import android.app.Activity
import android.content.ComponentName
import android.view.WindowManager

/**
 * 請系統把它自己留著的鍵（Meta 的組合、Alt+Tab……）也交給這個視窗。兩條路，都用反射，
 * 沒有的系統什麼都不會發生：
 * - Samsung：SemWindowManager.requestMetaKeyEvent，DeX 的遠端桌面程式用的就是它。只給 Meta。
 * - Android 16 的 2025 年第四季更新起：WindowManager.LayoutParams.setKeyboardCaptureEnabled，
 *   要在 manifest 宣告 CAPTURE_KEYBOARD。電源鍵和少數幾個鍵系統永遠留著。
 */
class SystemKeys(private val activity: Activity) {
    private var on = false

    /** 開或關。回傳這台裝置有沒有其中一條路 */
    fun capture(wanted: Boolean): Boolean {
        val samsung = samsungMetaKey(wanted)
        val platform = keyboardCapture(wanted)
        if (wanted != on) {
            on = wanted
            DebugLog.d { "system keys wanted=$wanted samsung=$samsung platform=$platform" }
        }
        return samsung || platform
    }

    private fun samsungMetaKey(wanted: Boolean): Boolean = runCatching {
        val type = Class.forName("com.samsung.android.view.SemWindowManager")
        val manager = type.getMethod("getInstance").invoke(null) ?: return false
        type.getDeclaredMethod("requestMetaKeyEvent", ComponentName::class.java, Boolean::class.javaPrimitiveType)
            .invoke(manager, activity.componentName, wanted)
        true
    }.getOrDefault(false)

    private fun keyboardCapture(wanted: Boolean): Boolean = runCatching {
        val attributes = activity.window.attributes
        WindowManager.LayoutParams::class.java
            .getMethod("setKeyboardCaptureEnabled", Boolean::class.javaPrimitiveType)
            .invoke(attributes, wanted)
        activity.window.attributes = attributes
        true
    }.getOrDefault(false)
}
