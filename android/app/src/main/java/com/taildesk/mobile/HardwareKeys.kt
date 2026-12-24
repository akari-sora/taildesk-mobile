package com.taildesk.mobile

import android.view.KeyEvent

/**
 * 實體鍵盤的一個鍵換成主機要的 W3C KeyboardEvent.code。純 Kotlin：用到的 [KeyEvent] 只有常數，
 * 編譯時就換成數字。
 *
 * 兩個來源：
 * - 掃描碼（Linux evdev 的編號）說的是「鍵盤上的哪個位置」，跟瀏覽器的 code 是同一件事。
 *   會因為鍵盤配置而改字的那幾排（字母、數字、符號）以它為準：法文鍵盤的 A 在 Q 的位置，
 *   Android 會把 keyCode 換掉，但主機那邊會再套一次自己的配置，送位置才不會換兩次。
 * - 其他的鍵以 keyCode 為準：使用者在系統設定把 Caps Lock 改成 Ctrl、廠商把 F 鍵改成別的，都照改過的走。
 *   keyCode 不認得時（舊系統的 F13 到 F24 是 0）才退回掃描碼。
 */
object HardwareKeys {
    /** 對不到就回 null：不是鍵盤上的鍵（返回、遊戲手把……），留給系統處理 */
    fun codeFor(keyCode: Int, scanCode: Int): String? {
        PRINTING_BY_SCAN[scanCode]?.let { byPosition ->
            // 位置上是符號鍵，keyCode 卻是修飾鍵或別的功能鍵：使用者自己改過鍵，照改過的
            val byName = BY_KEY_CODE[keyCode]
            if (byName == null || byName in PRINTING_CODES) return byPosition
            return byName
        }
        return BY_KEY_CODE[keyCode] ?: OTHER_BY_SCAN[scanCode]
    }

    /** 音量和媒體鍵：手機側邊的音量鍵也是同一個 keyCode，要看是不是外接鍵盤才送給主機 */
    fun isMediaCode(code: String): Boolean = code.startsWith("AudioVolume") || code.startsWith("Media")

    private val PRINTING_BY_SCAN: Map<Int, String> = HashMap<Int, String>().apply {
        for (n in 1..9) put(n + 1, "Digit$n")
        put(11, "Digit0")
        put(12, "Minus")
        put(13, "Equal")
        putRow(16, "QWERTYUIOP")
        put(26, "BracketLeft")
        put(27, "BracketRight")
        putRow(30, "ASDFGHJKL")
        put(39, "Semicolon")
        put(40, "Quote")
        put(41, "Backquote")
        put(43, "Backslash")
        putRow(44, "ZXCVBNM")
        put(51, "Comma")
        put(52, "Period")
        put(53, "Slash")
        put(86, "IntlBackslash")
        put(89, "IntlRo")
        put(124, "IntlYen")
    }

    private fun HashMap<Int, String>.putRow(first: Int, letters: String) {
        for ((index, letter) in letters.withIndex()) put(first + index, "Key$letter")
    }

    private val OTHER_BY_SCAN: Map<Int, String> = HashMap<Int, String>().apply {
        put(1, "Escape")
        put(14, "Backspace")
        put(15, "Tab")
        put(28, "Enter")
        put(29, "ControlLeft")
        put(42, "ShiftLeft")
        put(54, "ShiftRight")
        put(55, "NumpadMultiply")
        put(56, "AltLeft")
        put(57, "Space")
        put(58, "CapsLock")
        for (n in 1..10) put(58 + n, "F$n")
        put(69, "NumLock")
        put(70, "ScrollLock")
        put(87, "F11")
        put(88, "F12")
        put(92, "Convert")
        put(93, "KanaMode")
        put(94, "NonConvert")
        put(96, "NumpadEnter")
        put(97, "ControlRight")
        put(98, "NumpadDivide")
        put(99, "PrintScreen")
        put(100, "AltRight")
        put(102, "Home")
        put(103, "ArrowUp")
        put(104, "PageUp")
        put(105, "ArrowLeft")
        put(106, "ArrowRight")
        put(107, "End")
        put(108, "ArrowDown")
        put(109, "PageDown")
        put(110, "Insert")
        put(111, "Delete")
        put(119, "Pause")
        put(122, "Lang1")
        put(123, "Lang2")
        put(125, "MetaLeft")
        put(126, "MetaRight")
        put(127, "ContextMenu")
        for (n in 13..24) put(170 + n, "F$n")
    }

    /** Android 16 才有名字的按鍵；compileSdk 還沒到，直接寫數字 */
    private const val KEYCODE_SCREENSHOT = 318
    private const val KEYCODE_F13 = 326

    private val BY_KEY_CODE: Map<Int, String> = HashMap<Int, String>().apply {
        for (n in 0..25) put(KeyEvent.KEYCODE_A + n, "Key" + ('A' + n))
        for (n in 0..9) put(KeyEvent.KEYCODE_0 + n, "Digit$n")
        for (n in 0..11) put(KeyEvent.KEYCODE_F1 + n, "F${n + 1}")
        for (n in 0..11) put(KEYCODE_F13 + n, "F${n + 13}")
        for (n in 0..9) put(KeyEvent.KEYCODE_NUMPAD_0 + n, "Numpad$n")

        put(KeyEvent.KEYCODE_MINUS, "Minus")
        put(KeyEvent.KEYCODE_EQUALS, "Equal")
        put(KeyEvent.KEYCODE_LEFT_BRACKET, "BracketLeft")
        put(KeyEvent.KEYCODE_RIGHT_BRACKET, "BracketRight")
        put(KeyEvent.KEYCODE_SEMICOLON, "Semicolon")
        put(KeyEvent.KEYCODE_APOSTROPHE, "Quote")
        put(KeyEvent.KEYCODE_GRAVE, "Backquote")
        put(KeyEvent.KEYCODE_BACKSLASH, "Backslash")
        put(KeyEvent.KEYCODE_COMMA, "Comma")
        put(KeyEvent.KEYCODE_PERIOD, "Period")
        put(KeyEvent.KEYCODE_SLASH, "Slash")
        put(KeyEvent.KEYCODE_YEN, "IntlYen")
        put(KeyEvent.KEYCODE_RO, "IntlRo")

        put(KeyEvent.KEYCODE_ESCAPE, "Escape")
        put(KeyEvent.KEYCODE_TAB, "Tab")
        put(KeyEvent.KEYCODE_SPACE, "Space")
        put(KeyEvent.KEYCODE_ENTER, "Enter")
        put(KeyEvent.KEYCODE_DEL, "Backspace")
        put(KeyEvent.KEYCODE_FORWARD_DEL, "Delete")
        put(KeyEvent.KEYCODE_INSERT, "Insert")
        put(KeyEvent.KEYCODE_MOVE_HOME, "Home")
        put(KeyEvent.KEYCODE_MOVE_END, "End")
        put(KeyEvent.KEYCODE_PAGE_UP, "PageUp")
        put(KeyEvent.KEYCODE_PAGE_DOWN, "PageDown")
        put(KeyEvent.KEYCODE_DPAD_UP, "ArrowUp")
        put(KeyEvent.KEYCODE_DPAD_DOWN, "ArrowDown")
        put(KeyEvent.KEYCODE_DPAD_LEFT, "ArrowLeft")
        put(KeyEvent.KEYCODE_DPAD_RIGHT, "ArrowRight")
        put(KeyEvent.KEYCODE_MENU, "ContextMenu")
        put(KeyEvent.KEYCODE_SYSRQ, "PrintScreen")
        put(KEYCODE_SCREENSHOT, "PrintScreen")
        put(KeyEvent.KEYCODE_BREAK, "Pause")

        put(KeyEvent.KEYCODE_CTRL_LEFT, "ControlLeft")
        put(KeyEvent.KEYCODE_CTRL_RIGHT, "ControlRight")
        put(KeyEvent.KEYCODE_SHIFT_LEFT, "ShiftLeft")
        put(KeyEvent.KEYCODE_SHIFT_RIGHT, "ShiftRight")
        put(KeyEvent.KEYCODE_ALT_LEFT, "AltLeft")
        put(KeyEvent.KEYCODE_ALT_RIGHT, "AltRight")
        put(KeyEvent.KEYCODE_META_LEFT, "MetaLeft")
        put(KeyEvent.KEYCODE_META_RIGHT, "MetaRight")
        put(KeyEvent.KEYCODE_CAPS_LOCK, "CapsLock")
        put(KeyEvent.KEYCODE_NUM_LOCK, "NumLock")
        put(KeyEvent.KEYCODE_SCROLL_LOCK, "ScrollLock")

        put(KeyEvent.KEYCODE_NUMPAD_ADD, "NumpadAdd")
        put(KeyEvent.KEYCODE_NUMPAD_SUBTRACT, "NumpadSubtract")
        put(KeyEvent.KEYCODE_NUMPAD_MULTIPLY, "NumpadMultiply")
        put(KeyEvent.KEYCODE_NUMPAD_DIVIDE, "NumpadDivide")
        put(KeyEvent.KEYCODE_NUMPAD_DOT, "NumpadDecimal")
        put(KeyEvent.KEYCODE_NUMPAD_COMMA, "NumpadComma")
        put(KeyEvent.KEYCODE_NUMPAD_ENTER, "NumpadEnter")
        put(KeyEvent.KEYCODE_NUMPAD_EQUALS, "NumpadEqual")

        // 日文鍵盤：變換、無變換、假名。KANA 在 Android 是「かな」，EISU 是「英数」
        put(KeyEvent.KEYCODE_HENKAN, "Convert")
        put(KeyEvent.KEYCODE_MUHENKAN, "NonConvert")
        put(KeyEvent.KEYCODE_KATAKANA_HIRAGANA, "KanaMode")
        put(KeyEvent.KEYCODE_KANA, "Lang1")
        put(KeyEvent.KEYCODE_EISU, "Lang2")

        put(KeyEvent.KEYCODE_VOLUME_UP, "AudioVolumeUp")
        put(KeyEvent.KEYCODE_VOLUME_DOWN, "AudioVolumeDown")
        put(KeyEvent.KEYCODE_VOLUME_MUTE, "AudioVolumeMute")
        put(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, "MediaPlayPause")
        put(KeyEvent.KEYCODE_MEDIA_PLAY, "MediaPlayPause")
        put(KeyEvent.KEYCODE_MEDIA_PAUSE, "MediaPlayPause")
        put(KeyEvent.KEYCODE_MEDIA_STOP, "MediaStop")
        put(KeyEvent.KEYCODE_MEDIA_NEXT, "MediaTrackNext")
        put(KeyEvent.KEYCODE_MEDIA_PREVIOUS, "MediaTrackPrevious")
    }

    private val PRINTING_CODES: Set<String> = PRINTING_BY_SCAN.values.toHashSet()
}

/**
 * Ctrl 和 Cmd（Win）要不要對調。
 *
 * Mac 的快速鍵在 Cmd 上，一般鍵盤的習慣在 Ctrl 上；鍵盤和主機是不同一邊的，
 * 手指按的「Ctrl+C」就到不了對的鍵。[AUTO] 看鍵盤和主機是不是同一邊，不同邊才對調。
 */
enum class ModifierMapping(val id: String) {
    AUTO("auto"),
    PRINTED("printed"),
    SWAPPED("swapped");

    fun swaps(hostPlatform: String?, appleKeyboard: Boolean): Boolean = when (this) {
        PRINTED -> false
        SWAPPED -> true
        AUTO -> hostPlatform != null && hostPlatform.equals("macos", ignoreCase = true) != appleKeyboard
    }

    companion object {
        fun fromId(id: String?): ModifierMapping = entries.firstOrNull { it.id == id } ?: AUTO

        /** Apple 的 USB 廠商編號和藍牙公司編號 */
        fun isAppleVendor(vendorId: Int): Boolean = vendorId == 0x05AC || vendorId == 0x004C

        /**
         * 右 Ctrl 不換：Android 多半自己留著 Win 鍵，全部對調的話 Mac 就按不出 Control 了。
         * 右 ⌘ 換成 Ctrl：Apple 鍵盤常常沒有右 Ctrl，兩邊的 ⌘ 都要當快速鍵用。
         */
        fun swapped(code: String): String = when (code) {
            "ControlLeft" -> "MetaLeft"
            "MetaLeft" -> "ControlLeft"
            "MetaRight" -> "ControlRight"
            else -> code
        }
    }
}
