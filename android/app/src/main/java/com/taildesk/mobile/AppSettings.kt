package com.taildesk.mobile

import android.content.Context
import android.content.SharedPreferences

/**
 * 使用者的偏好設定，存在 SharedPreferences("taildesk_settings")。
 * 這裡沒有任何祕密：token 和 OAuth secret 只進 [SecureStore]
 * （Keystore 加密），位址存進來之前先拿掉 `?token=…`
 * （見 [SavedHosts.stripToken]）。存的只有操作手感、串流模式、
 * 記住的主機清單（名稱加位址）、上次選的螢幕和學到的 tailnet suffix。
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

    /** 串流模式（offer 的 fps 和碼率）；連線中改走重連套用 */
    var streamMode: StreamMode
        get() = StreamMode.fromId(prefs.getString(KEY_STREAM_MODE, null))
        set(value) = prefs.edit().putString(KEY_STREAM_MODE, value.id).apply()

    /** 記住的主機清單，最近使用的在最前面。序列化規則在 [SavedHosts] */
    var savedHosts: List<SavedHost>
        get() = SavedHosts.deserialize(prefs.getString(KEY_SAVED_HOSTS, null))
        set(value) = prefs.edit().putString(KEY_SAVED_HOSTS, SavedHosts.serialize(value)).apply()

    /** 從主機 /api/status 學到的 tailnet suffix（例如 tail1234.ts.net）；沒學到是 null */
    var tailnetSuffix: String?
        get() = prefs.getString(KEY_TAILNET_SUFFIX, null)?.takeIf { it.isNotEmpty() }
        set(value) = prefs.edit().putString(KEY_TAILNET_SUFFIX, value).apply()

    /**
     * 上次選的螢幕（主機位址加螢幕 id）。螢幕 id 只對那一台主機有意義，
     * 所以兩個一起存、一起比對；換主機就不套用。
     */
    var preferredDisplay: Pair<String, String>?
        get() {
            val host = prefs.getString(KEY_PREFERRED_DISPLAY_HOST, null)?.takeIf { it.isNotEmpty() }
            val display = prefs.getString(KEY_PREFERRED_DISPLAY_ID, null)?.takeIf { it.isNotEmpty() }
            return if (host != null && display != null) SavedHosts.identity(host) to display else null
        }
        set(value) = prefs.edit()
            .putString(KEY_PREFERRED_DISPLAY_HOST, value?.first?.let { SavedHosts.identity(it) })
            .putString(KEY_PREFERRED_DISPLAY_ID, value?.second)
            .apply()

    private companion object {
        const val FILE = "taildesk_settings"
        const val KEY_POINTER_SPEED = "pointer_speed"
        const val KEY_REVERSE_SCROLL = "reverse_scroll"
        const val KEY_HAPTICS = "haptics"
        const val KEY_KEEP_SCREEN_ON = "keep_screen_on"
        const val KEY_TEXT_INPUT_MODE = "text_input_mode"
        const val KEY_STREAM_MODE = "stream_mode"
        const val KEY_SAVED_HOSTS = "saved_hosts"
        const val KEY_PREFERRED_DISPLAY_HOST = "preferred_display_host"
        const val KEY_PREFERRED_DISPLAY_ID = "preferred_display_id"
        const val KEY_TAILNET_SUFFIX = "tailnet_suffix"
    }
}
