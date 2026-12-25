// SPDX-License-Identifier: AGPL-3.0-only

package com.taildesk.mobile

/**
 * 送給電腦的組合鍵，做成按鈕讓人點：系統會攔下來的，或手邊沒有鍵盤時按不出來的。
 * [keys] 是 W3C code，照順序按下、反過來放開。
 *
 * @property meaning 內建的有意義，名稱跟著 App 的語言；使用者自己加的是 null，名稱是 [name]
 */
class RemoteShortcut(val label: String, val meaning: Meaning?, val keys: List<String>, val name: String = "") {
    enum class Meaning {
        COPY, PASTE, CUT, SELECT_ALL, UNDO, SAVE, FIND, SWITCH_WINDOW, START_MENU, TASK_VIEW, SHOW_DESKTOP, FILES,
        TASK_MANAGER, CLOSE_WINDOW, SCREENSHOT, SCREENSHOT_AREA, SETTINGS, SEARCH, LOCK, FORCE_QUIT, FULL_SCREEN, TERMINAL
    }

    /** 送出去的順序；遮罩跟著每一步更新 */
    fun ops(): List<HardwareKeyboard.Op> {
        val ops = ArrayList<HardwareKeyboard.Op>(keys.size * 4)
        var mask = 0
        for (code in keys) {
            val bit = modifierBit(code)
            if (bit != 0) {
                mask = mask or bit
                ops.add(HardwareKeyboard.Op.Mask(mask))
            }
            ops.add(HardwareKeyboard.Op.Key(code, down = true))
        }
        for (code in keys.asReversed()) {
            val bit = modifierBit(code)
            if (bit != 0) {
                mask = mask and bit.inv()
                ops.add(HardwareKeyboard.Op.Mask(mask))
            }
            ops.add(HardwareKeyboard.Op.Key(code, down = false))
        }
        return ops
    }

    private fun modifierBit(code: String): Int =
        StickyModifiers.Modifier.entries.firstOrNull { it.code == code }?.bit ?: 0

    companion object {
        private const val CTRL = "ControlLeft"
        private const val ALT = "AltLeft"
        private const val SHIFT = "ShiftLeft"
        private const val META = "MetaLeft"

        /** 每一種電腦都有的編輯動作，差別只在用 Ctrl 還是 ⌘ */
        private fun editing(main: String, label: (String) -> String) = listOf(
            Meaning.COPY to "C", Meaning.PASTE to "V", Meaning.CUT to "X",
            Meaning.SELECT_ALL to "A", Meaning.UNDO to "Z", Meaning.SAVE to "S", Meaning.FIND to "F"
        ).map { (meaning, letter) -> RemoteShortcut(label(letter), meaning, listOf(main, "Key$letter")) }

        /** Win+L 不在裡面：沒有在主機上試過程式送的 Win+L 會不會鎖定；要鎖定走 Ctrl+Alt+Del */
        private val WINDOWS = editing(CTRL) { "Ctrl + $it" } + listOf(
            RemoteShortcut("Alt + Tab", Meaning.SWITCH_WINDOW, listOf(ALT, "Tab")),
            RemoteShortcut("Win", Meaning.START_MENU, listOf(META)),
            RemoteShortcut("Win + Tab", Meaning.TASK_VIEW, listOf(META, "Tab")),
            RemoteShortcut("Win + D", Meaning.SHOW_DESKTOP, listOf(META, "KeyD")),
            RemoteShortcut("Win + E", Meaning.FILES, listOf(META, "KeyE")),
            RemoteShortcut("Win + I", Meaning.SETTINGS, listOf(META, "KeyI")),
            RemoteShortcut("Ctrl + Shift + Esc", Meaning.TASK_MANAGER, listOf(CTRL, SHIFT, "Escape")),
            RemoteShortcut("Alt + F4", Meaning.CLOSE_WINDOW, listOf(ALT, "F4")),
            RemoteShortcut("Win + Shift + S", Meaning.SCREENSHOT_AREA, listOf(META, SHIFT, "KeyS")),
            RemoteShortcut("Win + PrtSc", Meaning.SCREENSHOT, listOf(META, "PrintScreen"))
        )

        /** F11 是 macOS 預設的「顯示桌面」；主機送 F 鍵時會自己補上 fn 的旗標 */
        private val MACOS = editing(META) { "⌘ $it" } + listOf(
            RemoteShortcut("⌘ Tab", Meaning.SWITCH_WINDOW, listOf(META, "Tab")),
            RemoteShortcut("⌘ Space", Meaning.SEARCH, listOf(META, "Space")),
            RemoteShortcut("⌃ ↑", Meaning.TASK_VIEW, listOf(CTRL, "ArrowUp")),
            RemoteShortcut("F11", Meaning.SHOW_DESKTOP, listOf("F11")),
            RemoteShortcut("⌘ W", Meaning.CLOSE_WINDOW, listOf(META, "KeyW")),
            RemoteShortcut("⌘ ,", Meaning.SETTINGS, listOf(META, "Comma")),
            RemoteShortcut("⌃ ⌘ F", Meaning.FULL_SCREEN, listOf(CTRL, META, "KeyF")),
            RemoteShortcut("⌥ ⌘ Esc", Meaning.FORCE_QUIT, listOf(ALT, META, "Escape")),
            RemoteShortcut("⇧ ⌘ 3", Meaning.SCREENSHOT, listOf(SHIFT, META, "Digit3")),
            RemoteShortcut("⇧ ⌘ 4", Meaning.SCREENSHOT_AREA, listOf(SHIFT, META, "Digit4")),
            RemoteShortcut("⌃ ⌘ Q", Meaning.LOCK, listOf(CTRL, META, "KeyQ"))
        )

        private val LINUX = editing(CTRL) { "Ctrl + $it" } + listOf(
            RemoteShortcut("Alt + Tab", Meaning.SWITCH_WINDOW, listOf(ALT, "Tab")),
            RemoteShortcut("Super", Meaning.TASK_VIEW, listOf(META)),
            RemoteShortcut("Super + D", Meaning.SHOW_DESKTOP, listOf(META, "KeyD")),
            RemoteShortcut("Ctrl + Alt + T", Meaning.TERMINAL, listOf(CTRL, ALT, "KeyT")),
            RemoteShortcut("Alt + F4", Meaning.CLOSE_WINDOW, listOf(ALT, "F4")),
            RemoteShortcut("PrtSc", Meaning.SCREENSHOT, listOf("PrintScreen")),
            RemoteShortcut("Super + L", Meaning.LOCK, listOf(META, "KeyL"))
        )

        /** 還不知道主機是哪一種時回空的 */
        fun forHost(platform: String?): List<RemoteShortcut> = when (platform?.lowercase()) {
            "windows" -> WINDOWS
            "macos" -> MACOS
            "linux" -> LINUX
            else -> emptyList()
        }

        fun find(platform: String?, meaning: Meaning): RemoteShortcut? =
            forHost(platform).firstOrNull { it.meaning == meaning }
    }
}

/**
 * 使用者排過的快捷鍵：哪些、什麼順序，每一種電腦各一份。不可變，每次改都回一份新的。
 * 沒改過就是 [RemoteShortcut.forHost] 的樣子，之後的版本加了新的也看得到；
 * 改過之後就照使用者的，新的內建快捷鍵在「加入」裡找得到。
 */
class ShortcutGrid private constructor(private val platform: String?, val items: List<RemoteShortcut>) {
    /** 內建裡沒有放出來的，「加入」時可以挑 */
    val hidden: List<RemoteShortcut>
        get() = RemoteShortcut.forHost(platform).filter { all -> items.none { it.meaning == all.meaning } }

    fun add(shortcut: RemoteShortcut): ShortcutGrid =
        if (items.size >= MAX_ITEMS || items.any { it.meaning == shortcut.meaning && it.keys == shortcut.keys && it.name == shortcut.name }) this
        else ShortcutGrid(platform, items + shortcut)

    fun remove(index: Int): ShortcutGrid =
        if (index !in items.indices) this else ShortcutGrid(platform, items.filterIndexed { i, _ -> i != index })

    fun move(from: Int, to: Int): ShortcutGrid {
        if (from !in items.indices || to !in items.indices || from == to) return this
        val moved = items.toMutableList()
        moved.add(to, moved.removeAt(from))
        return ShortcutGrid(platform, moved)
    }

    /** 一行一個。內建的只寫意義；自己加的是名稱和按鍵 */
    fun serialize(): String = items.joinToString("\n") { item ->
        item.meaning?.name ?: "$OWN\t${item.name.replace(Regex("[\\t\\n\\r]"), " ")}\t${item.keys.joinToString("+")}"
    }

    companion object {
        const val MAX_ITEMS = 60
        private const val OWN = "*"

        fun default(platform: String?) = ShortcutGrid(platform, RemoteShortcut.forHost(platform))

        /** [stored] 是 null 代表沒改過。讀不懂的行跳過，全部刪光是使用者的選擇 */
        fun of(platform: String?, stored: String?): ShortcutGrid {
            if (stored == null) return default(platform)
            val items = ArrayList<RemoteShortcut>()
            for (line in stored.split('\n')) {
                val fields = line.split('\t')
                val item = if (fields[0] == OWN) {
                    fields.getOrNull(2)?.split('+')?.takeIf { keys -> keys.isNotEmpty() && keys.all { KeyNames.isKnown(it) } }
                        ?.let { own(platform, fields[1], it) }
                } else {
                    RemoteShortcut.Meaning.entries.firstOrNull { it.name == fields[0] }?.let { RemoteShortcut.find(platform, it) }
                }
                if (item != null && items.size < MAX_ITEMS) items += item
            }
            return ShortcutGrid(platform, items)
        }

        /** 使用者自己按出來的組合 */
        fun own(platform: String?, name: String, keys: List<String>) =
            RemoteShortcut(KeyNames.label(platform, keys), null, keys, name.trim())
    }
}

/** 按鍵在按鈕上寫什麼。照那台電腦的習慣：Mac 用符號，其他用字 */
object KeyNames {
    private val SPECIAL = mapOf(
        "Escape" to "Esc", "Backspace" to "⌫", "Enter" to "⏎", "Tab" to "Tab", "Space" to "Space", "CapsLock" to "Caps",
        "Delete" to "Del", "Insert" to "Ins", "Home" to "Home", "End" to "End", "PageUp" to "PgUp", "PageDown" to "PgDn",
        "PrintScreen" to "PrtSc", "ArrowLeft" to "←", "ArrowRight" to "→", "ArrowUp" to "↑", "ArrowDown" to "↓",
        "Backquote" to "`", "Minus" to "-", "Equal" to "=", "BracketLeft" to "[", "BracketRight" to "]", "Backslash" to "\\",
        "Semicolon" to ";", "Quote" to "'", "Comma" to ",", "Period" to ".", "Slash" to "/"
    )

    private val SHIFTED = mapOf(
        "Backquote" to "~", "Minus" to "_", "Equal" to "+", "BracketLeft" to "{", "BracketRight" to "}", "Backslash" to "|",
        "Semicolon" to ":", "Quote" to "\"", "Comma" to "<", "Period" to ">", "Slash" to "?"
    ) + ")!@#$%^&*(".mapIndexed { digit, char -> "Digit$digit" to char.toString() }

    private fun modifier(code: String) = StickyModifiers.Modifier.entries.firstOrNull { it.code == code }

    fun isKnown(code: String): Boolean = modifier(code) != null || plain(code) != null

    /** 一般鍵上的字；[shifted] 是按著 Shift 時（美式配置） */
    fun plain(code: String, shifted: Boolean = false): String? {
        if (shifted) SHIFTED[code]?.let { return it }
        return SPECIAL[code] ?: when {
            Regex("Key[A-Z]").matches(code) -> code.takeLast(1)
            Regex("Digit[0-9]").matches(code) -> code.takeLast(1)
            Regex("F([1-9]|1[0-9]|2[0-4])").matches(code) -> code
            else -> null
        }
    }

    fun modifier(platform: String?, which: StickyModifiers.Modifier): String {
        val mac = platform.equals("macos", ignoreCase = true)
        return when (which) {
            StickyModifiers.Modifier.CTRL -> if (mac) "⌃" else "Ctrl"
            StickyModifiers.Modifier.ALT -> if (mac) "⌥" else "Alt"
            StickyModifiers.Modifier.SHIFT -> if (mac) "⇧" else "Shift"
            StickyModifiers.Modifier.META -> SpecialKeys.metaLabel(platform)
        }
    }

    fun label(platform: String?, keys: List<String>): String {
        val separator = if (platform.equals("macos", ignoreCase = true)) " " else " + "
        return keys.joinToString(separator) { code -> modifier(code)?.let { modifier(platform, it) } ?: plain(code) ?: code }
    }
}
