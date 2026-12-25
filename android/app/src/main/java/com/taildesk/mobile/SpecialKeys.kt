package com.taildesk.mobile

/**
 * 特殊鍵列的內容，還有示範模式的狀態和指標速度的選項。純 Kotlin，沒有用到 android.*。
 */
object SpecialKeys {
    /**
     * label 是按鈕上的字；code 是 W3C KeyboardEvent.code；modifier 不是 null 的是黏著的修飾鍵。
     * [repeatable] 的鍵按住會連發（見 [REPEAT_INITIAL_DELAY_MS]）；修飾鍵是黏著切換，不連發，
     * Enter 按住連發會連續送出表單，也不連發。
     */
    class Key(val label: String, val code: String, val modifier: StickyModifiers.Modifier? = null) {
        val repeatable: Boolean
            get() = modifier == null && code in REPEATABLE_CODES
    }

    /** 按住連發的鍵：刪字和移動游標類的，按住不放應該一直有效，跟實體鍵盤一樣 */
    private val REPEATABLE_CODES = setOf(
        "Backspace", "Delete",
        "ArrowLeft", "ArrowDown", "ArrowUp", "ArrowRight",
        "Home", "End", "PageUp", "PageDown"
    )

    /** 連發首延遲：按下先送一次，按住超過這個時間才開始連發 */
    const val REPEAT_INITIAL_DELAY_MS = 400L

    /** 連發間隔 */
    const val REPEAT_INTERVAL_MS = 50L

    /**
     * 最常用的，排在最前面不用捲動就按得到：Enter、Backspace、Esc、Tab、修飾鍵。
     */
    val PRIMARY_ROW: List<Key> = listOf(
        Key("⏎", "Enter"),
        Key("⌫", "Backspace"),
        Key("Esc", "Escape"),
        Key("Tab", "Tab"),
        Key("Ctrl", StickyModifiers.Modifier.CTRL.code, StickyModifiers.Modifier.CTRL),
        Key("Alt", StickyModifiers.Modifier.ALT.code, StickyModifiers.Modifier.ALT),
        Key("Shift", StickyModifiers.Modifier.SHIFT.code, StickyModifiers.Modifier.SHIFT),
        Key("Meta", StickyModifiers.Modifier.META.code, StickyModifiers.Modifier.META)
    )

    /** 方向鍵和功能鍵，往右捲動 */
    val SECONDARY_ROW: List<Key> = buildSecondaryRow()

    /** 按鍵列，從左到右 */
    val ROW: List<Key> = PRIMARY_ROW + SECONDARY_ROW

    private fun buildSecondaryRow(): List<Key> {
        val keys = ArrayList<Key>(21)
        keys.add(Key("←", "ArrowLeft"))
        keys.add(Key("↓", "ArrowDown"))
        keys.add(Key("↑", "ArrowUp"))
        keys.add(Key("→", "ArrowRight"))
        keys.add(Key("Home", "Home"))
        keys.add(Key("End", "End"))
        keys.add(Key("PgUp", "PageUp"))
        keys.add(Key("PgDn", "PageDown"))
        keys.add(Key("Del", "Delete"))
        for (n in 1..12) keys.add(Key("F$n", "F$n"))
        return keys
    }

    /** Meta 鍵在那台電腦上叫什麼 */
    fun metaLabel(platform: String?): String = when (platform?.lowercase()) {
        "macos" -> "⌘"
        "windows" -> "Win"
        "linux" -> "Super"
        else -> "Meta"
    }

    /**
     * 按住修飾鍵時輸入單一個字（例如 Ctrl 加 c）：要送成按鍵，主機才會當成快速鍵。
     * 回傳那個字對應的 W3C code；不是英文字母、數字或空白就回 null，照一般文字送。
     */
    fun codeForChar(char: Char): String? = when (char) {
        in 'a'..'z' -> "Key" + char.uppercaseChar()
        in 'A'..'Z' -> "Key$char"
        in '0'..'9' -> "Digit$char"
        ' ' -> "Space"
        else -> null
    }
}

/**
 * 文字輸入的送法。沒選過（null）時依主機平台決定：Linux 用按鍵、其他用文字。
 * 選過之後以選擇為準，重連也套用同一個選擇。
 * [nativeValue] 是原生那邊 `tr_session_set_text_input_mode` 的值。
 */
enum class TextInputMode(val id: String, val nativeValue: Int) {
    TEXT("text", 0),
    KEYS("keys", 1);

    companion object {
        /** 認不得或沒存過回 null，代表依主機平台決定 */
        fun fromId(id: String?): TextInputMode? = values().firstOrNull { it.id == id }
    }
}

/** 指標速度：乘在觸控板原本的加速上 */
enum class PointerSpeed(val id: String, val multiplier: Float) {
    SLOW("slow", 0.7f),
    NORMAL("normal", 1.0f),
    FAST("fast", 1.4f);

    companion object {
        fun fromId(id: String?): PointerSpeed = values().firstOrNull { it.id == id } ?: NORMAL
    }
}

/**
 * 示範模式的狀態：`adb shell am start -n com.taildesk.mobile/.MainActivity --es demo <id>`。
 * 示範模式不連網路、不建立工作階段，畫面上一直有「示範模式」的標示。
 */
enum class DemoState(val id: String) {
    CONNECT("connect"),
    COMPUTERS("computers"),
    ERROR("error"),
    CONNECTING("connecting"),
    RECONNECTING("reconnecting"),
    UNSTABLE("unstable"),
    SESSION("session"),
    KEYS("keys"),
    SHORTCUTS("shortcuts"),
    COMPUTER_KEYS("computer-keys"),
    SETTINGS("settings");

    /** 這個狀態是不是顯示工作階段的畫面（其他的是連線頁或設定頁） */
    val showsSession: Boolean
        get() = this != CONNECT && this != COMPUTERS && this != ERROR && this != SETTINGS

    companion object {
        const val EXTRA = "demo"

        /** 認不得的值回 null，當成沒有這個 extra */
        fun fromId(id: String?): DemoState? {
            val wanted = id?.trim()?.lowercase() ?: return null
            return values().firstOrNull { it.id == wanted }
        }
    }
}
