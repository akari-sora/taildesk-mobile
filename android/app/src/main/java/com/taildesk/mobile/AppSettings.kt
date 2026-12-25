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

    /** 串流模式（幀率和碼率） */
    var streamMode: StreamMode
        get() = StreamMode.fromId(prefs.getString(KEY_STREAM_MODE, null))
        set(value) = prefs.edit().putString(KEY_STREAM_MODE, value.id).apply()

    /** 畫面要主機螢幕的大小還是這支裝置的大小 */
    var pictureChoice: PictureChoice
        get() = PictureChoice.fromId(prefs.getString(KEY_PICTURE, null)) ?: PictureChoice.DEFAULT
        set(value) = prefs.edit().putString(KEY_PICTURE, value.id).apply()

    /** 手指：關是觸控板，開是指哪點哪 */
    var directTouch: Boolean
        get() = prefs.getBoolean(KEY_DIRECT_TOUCH, false)
        set(value) = prefs.edit().putBoolean(KEY_DIRECT_TOUCH, value).apply()

    /** 播主機的聲音；預設關 */
    var hostSound: Boolean
        get() = prefs.getBoolean(KEY_HOST_SOUND, false)
        set(value) = prefs.edit().putBoolean(KEY_HOST_SOUND, value).apply()

    /** 檔案送到電腦的哪裡 */
    var sendTo: SendTo
        get() = SendTo.fromId(prefs.getString(KEY_SEND_TO, null))
        set(value) = prefs.edit().putString(KEY_SEND_TO, value.id).apply()

    /** 問過能不能顯示傳檔案的通知了 */
    var askedToNotify: Boolean
        get() = prefs.getBoolean(KEY_ASKED_TO_NOTIFY, false)
        set(value) = prefs.edit().putBoolean(KEY_ASKED_TO_NOTIFY, value).apply()

    /** 黑邊夠寬時把常用的按鈕放在上面 */
    var sideButtons: Boolean
        get() = prefs.getBoolean(KEY_SIDE_BUTTONS, true)
        set(value) = prefs.edit().putBoolean(KEY_SIDE_BUTTONS, value).apply()

    /** 鍵盤面板上次開在哪一頁（[KeyPanel.Tab]） */
    var keyTab: String?
        get() = prefs.getString(KEY_KEY_TAB, null)
        set(value) = prefs.edit().putString(KEY_KEY_TAB, value).apply()

    /** 使用者排過的快捷鍵，每一種電腦各一份；沒改過是 null。格式見 [ShortcutGrid] */
    fun shortcuts(platform: String?): String? = prefs.getString(shortcutsKey(platform), null)

    fun setShortcuts(platform: String?, value: String?) = prefs.edit().putString(shortcutsKey(platform), value).apply()

    private fun shortcutsKey(platform: String?) = "shortcuts_${platform?.lowercase()}"

    /** 工作階段的控制列一直顯示 */
    var barPinned: Boolean
        get() = prefs.getBoolean(KEY_BAR_PINNED, false)
        set(value) = prefs.edit().putBoolean(KEY_BAR_PINNED, value).apply()

    /** 控制列收起來時的把手放在哪裡，寬和高的比例。預設在右邊：橫放時那裡多半是黑邊 */
    var handlePosition: Pair<Float, Float>
        get() = prefs.getFloat(KEY_HANDLE_X, 1f).coerceIn(0f, 1f) to prefs.getFloat(KEY_HANDLE_Y, 0.25f).coerceIn(0f, 1f)
        set(value) = prefs.edit().putFloat(KEY_HANDLE_X, value.first).putFloat(KEY_HANDLE_Y, value.second).apply()

    /** 實體鍵盤的 Ctrl 和 Win／⌘ 要不要對調 */
    var modifierMapping: ModifierMapping
        get() = ModifierMapping.fromId(prefs.getString(KEY_MODIFIER_MAPPING, null))
        set(value) = prefs.edit().putString(KEY_MODIFIER_MAPPING, value.id).apply()

    /** 實體鍵盤的字先經過這支裝置的輸入法 */
    var keyboardUsesIme: Boolean
        get() = prefs.getBoolean(KEY_KEYBOARD_IME, false)
        set(value) = prefs.edit().putBoolean(KEY_KEYBOARD_IME, value).apply()

    /** 跟系統要 Win／⌘ 這類它自己留著的鍵 */
    var captureSystemKeys: Boolean
        get() = prefs.getBoolean(KEY_SYSTEM_KEYS, true)
        set(value) = prefs.edit().putBoolean(KEY_SYSTEM_KEYS, value).apply()

    /** 「這台 Mac 上 Ctrl 當 ⌘ 用」講過了 */
    var ctrlNoticeShown: Boolean
        get() = prefs.getBoolean(KEY_CTRL_NOTICE, false)
        set(value) = prefs.edit().putBoolean(KEY_CTRL_NOTICE, value).apply()

    /** 提醒過的主機版本 */
    var noticedHostVersions: Set<String>
        get() = prefs.getStringSet(KEY_NOTICED_VERSIONS, null).orEmpty().toSet()
        set(value) = prefs.edit().putStringSet(KEY_NOTICED_VERSIONS, value).apply()

    private val hostReader = SavedHosts.Reader()

    /** 記住的主機清單，最近使用的在最前面。序列化規則在 [SavedHosts] */
    var savedHosts: List<SavedHost>
        get() = hostReader.read(prefs.getString(KEY_SAVED_HOSTS, null))
        set(value) = prefs.edit().putString(KEY_SAVED_HOSTS, SavedHosts.serialize(value)).apply()

    /** 從主機 /api/status 學到的 tailnet suffix（例如 tail1234.ts.net）；沒學到是 null */
    var tailnetSuffix: String?
        get() = prefs.getString(KEY_TAILNET_SUFFIX, null)?.takeIf { it.isNotEmpty() }
        set(value) = prefs.edit().putString(KEY_TAILNET_SUFFIX, value).apply()

    /** 找到了但使用者沒加、或已經忘記的電腦（位址）：不再自動提起。從匯入或表單還是加得進來 */
    var ignoredPeers: Set<String>
        get() = prefs.getStringSet(KEY_IGNORED_PEERS, null)?.toSet() ?: emptySet()
        set(value) = prefs.edit().putStringSet(KEY_IGNORED_PEERS, value).apply()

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
        const val KEY_PICTURE = "picture"
        const val KEY_HOST_SOUND = "host_sound"
        const val KEY_DIRECT_TOUCH = "direct_touch"
        const val KEY_SIDE_BUTTONS = "side_buttons"
        const val KEY_KEY_TAB = "key_tab"
        const val KEY_SEND_TO = "send_to"
        const val KEY_ASKED_TO_NOTIFY = "asked_to_notify"
        const val KEY_BAR_PINNED = "bar_pinned"
        const val KEY_HANDLE_X = "handle_x"
        const val KEY_HANDLE_Y = "handle_y"
        const val KEY_MODIFIER_MAPPING = "modifier_mapping"
        const val KEY_KEYBOARD_IME = "keyboard_ime"
        const val KEY_SYSTEM_KEYS = "system_keys"
        const val KEY_CTRL_NOTICE = "ctrl_notice"
        const val KEY_NOTICED_VERSIONS = "noticed_host_versions"
        const val KEY_SAVED_HOSTS = "saved_hosts"
        const val KEY_PREFERRED_DISPLAY_HOST = "preferred_display_host"
        const val KEY_PREFERRED_DISPLAY_ID = "preferred_display_id"
        const val KEY_TAILNET_SUFFIX = "tailnet_suffix"
        const val KEY_IGNORED_PEERS = "ignored_peers"
    }
}
