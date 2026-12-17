package com.taildesk.mobile

import android.content.Context
import android.content.SharedPreferences

/**
 * 使用者的偏好設定，存在 SharedPreferences("taildesk_settings")。
 * 這裡只有操作手感的選項，沒有任何祕密：主機位址和權杖都不存。
 */
class AppSettings(context: Context) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    var pointerSpeed: PointerSpeed
        get() = PointerSpeed.fromId(prefs.getString(KEY_POINTER_SPEED, null))
        set(value) = prefs.edit().putString(KEY_POINTER_SPEED, value.id).apply()

    /** false 是「自然」（內容跟著手指走），true 是「反向」 */
    var reverseScroll: Boolean
        get() = prefs.getBoolean(KEY_REVERSE_SCROLL, false)
        set(value) = prefs.edit().putBoolean(KEY_REVERSE_SCROLL, value).apply()

    var haptics: Boolean
        get() = prefs.getBoolean(KEY_HAPTICS, true)
        set(value) = prefs.edit().putBoolean(KEY_HAPTICS, value).apply()

    /** 文字輸入模式；null 是還沒選過，依主機平台決定 */
    var textInputMode: TextInputMode?
        get() = TextInputMode.fromId(prefs.getString(KEY_TEXT_INPUT_MODE, null))
        set(value) = prefs.edit().putString(KEY_TEXT_INPUT_MODE, value?.id).apply()

    var keepScreenOn: Boolean
        get() = prefs.getBoolean(KEY_KEEP_SCREEN_ON, true)
        set(value) = prefs.edit().putBoolean(KEY_KEEP_SCREEN_ON, value).apply()

    private companion object {
        const val FILE = "taildesk_settings"
        const val KEY_POINTER_SPEED = "pointer_speed"
        const val KEY_REVERSE_SCROLL = "reverse_scroll"
        const val KEY_HAPTICS = "haptics"
        const val KEY_KEEP_SCREEN_ON = "keep_screen_on"
        const val KEY_TEXT_INPUT_MODE = "text_input_mode"
    }
}
