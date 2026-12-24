package com.taildesk.mobile

import android.view.KeyEvent

/**
 * 實體鍵盤的狀態：哪個鍵按著、當初送了什麼 code。純 Kotlin，回傳要送的 [Op] 清單，送出由呼叫端做。
 *
 * 幾件一定要成立的事：
 * - 放開一個鍵，送的是按下時送過的同一個 code，中途改了設定或配置也一樣，主機上才不會留下卡住的鍵。
 * - 每個事件帶的修飾鍵遮罩是事件發生之後的狀態（跟瀏覽器一樣）；macOS 主機看遮罩，Windows 主機看真的按鍵。
 * - 系統有時吃掉修飾鍵的事件（Android 的 Meta、焦點在別的視窗時按下的 Ctrl），只留在 metaState 裡。
 *   這時補按一個，跟著的一般鍵放開之後就補放開：補按的鍵不會收到自己的「放開」。
 * - 失去焦點、暫停、鍵盤拔掉：[releaseAll] 或 [releaseDevice]。
 */
class HardwareKeyboard {
    sealed class Op {
        /** 之後的事件要帶的修飾鍵遮罩（NativeBridge.MOD_*） */
        data class Mask(val mods: Int) : Op()

        data class Key(val code: String, val down: Boolean, val repeat: Boolean = false) : Op()
    }

    /** 一個實體鍵：同一台裝置的同一個位置 */
    private data class Physical(val deviceId: Int, val key: Int)

    /** [family] 是鍵盤上的修飾鍵（對調之前），一般鍵是 null */
    private class Held(val sent: String, val family: Family?, val madeUp: Boolean)

    private enum class Family(val anySide: Int, val rightSide: Int, val left: String, val right: String) {
        SHIFT(KeyEvent.META_SHIFT_ON, KeyEvent.META_SHIFT_RIGHT_ON, "ShiftLeft", "ShiftRight"),
        CTRL(KeyEvent.META_CTRL_ON, KeyEvent.META_CTRL_RIGHT_ON, "ControlLeft", "ControlRight"),
        ALT(KeyEvent.META_ALT_ON, KeyEvent.META_ALT_RIGHT_ON, "AltLeft", "AltRight"),
        META(KeyEvent.META_META_ON, KeyEvent.META_META_RIGHT_ON, "MetaLeft", "MetaRight");

        companion object {
            fun of(code: String): Family? = entries.firstOrNull { code == it.left || code == it.right }
        }
    }

    private val held = LinkedHashMap<Physical, Held>()

    /** 手已經放開，但「按下」可能還在輸入法那裡的鍵（[beforeInputMethod]） */
    private val alreadyUp = HashSet<Physical>()
    private var capsLock = false

    /** 上一次 [Op.Mask] 送出去的值；一樣就不重送 */
    private var lastMask = 0

    /** 對調 Ctrl 和 Meta（[ModifierMapping]）。只影響之後按下的鍵 */
    var swapCtrlMeta = false

    val anyHeld: Boolean get() = held.isNotEmpty()

    /** 目前按住的修飾鍵，主機看到的樣子（對調之後） */
    val mask: Int
        get() {
            var mods = if (capsLock) NativeBridge.MOD_CAPS_LOCK else 0
            for (key in held.values) mods = mods or bitOf(key.sent)
            return mods
        }

    /**
     * 交給輸入法之前每個鍵先來這裡一次。輸入法可以把「按下」還給 App、卻把「放開」留著
     * （Gboard 的 Backspace 就是），所以放開在這裡就送；「按下」晚一步才回來的話，[press] 會馬上補放開。
     */
    fun beforeInputMethod(deviceId: Int, keyCode: Int, scanCode: Int, metaState: Int, down: Boolean): List<Op> {
        val physical = physicalOf(deviceId, keyCode, scanCode)
        if (down) {
            alreadyUp.remove(physical)
            return emptyList()
        }
        alreadyUp.add(physical)
        return release(deviceId, keyCode, scanCode, metaState).orEmpty()
    }

    /** 按下或連發。回 null 代表這個鍵不歸這裡管（系統自己處理），空的清單代表收下了但不用送 */
    fun press(deviceId: Int, keyCode: Int, scanCode: Int, metaState: Int): List<Op>? {
        val ops = pressed(deviceId, keyCode, scanCode, metaState) ?: return null
        if (physicalOf(deviceId, keyCode, scanCode) !in alreadyUp) return ops
        return ops + release(deviceId, keyCode, scanCode, metaState).orEmpty()
    }

    private fun pressed(deviceId: Int, keyCode: Int, scanCode: Int, metaState: Int): List<Op>? {
        val code = HardwareKeys.codeFor(keyCode, scanCode) ?: return null
        val ops = ArrayList<Op>(4)
        capsLock = metaState and KeyEvent.META_CAPS_LOCK_ON != 0
        val physical = physicalOf(deviceId, keyCode, scanCode)
        val already = held[physical]
        if (already != null) {
            // 修飾鍵按住時系統也會連發；主機不需要
            if (already.family == null) ops.add(Op.Key(already.sent, down = true, repeat = true))
            return ops
        }
        val family = Family.of(code)
        if (family == null) reconcile(metaState, ops) else dropMadeUp(family, ops)
        val sent = if (swapCtrlMeta) ModifierMapping.swapped(code) else code
        held[physical] = Held(sent, family, madeUp = false)
        pushMask(ops)
        ops.add(Op.Key(sent, down = true))
        return ops
    }

    /** 放開。沒有按下過的鍵（在別的視窗按下、捷徑吃掉了）回空的清單；不歸這裡管的回 null */
    fun release(deviceId: Int, keyCode: Int, scanCode: Int, metaState: Int): List<Op>? {
        val key = held.remove(physicalOf(deviceId, keyCode, scanCode))
        if (key == null) return if (HardwareKeys.codeFor(keyCode, scanCode) == null) null else emptyList()
        val ops = ArrayList<Op>(4)
        capsLock = metaState and KeyEvent.META_CAPS_LOCK_ON != 0
        pushMask(ops)
        pushUp(key, ops)
        // 補按的修飾鍵只活到最後一個一般鍵放開
        if (key.family == null && held.values.none { it.family == null }) dropMadeUp(null, ops)
        return ops
    }

    /**
     * 按滑鼠鍵或轉滾輪之前把修飾鍵對齊 metaState：Ctrl 在別的視窗按下、再點進來，
     * 主機也要看到 Ctrl。滑鼠鍵全部放開時再叫一次 [mouseDone]。
     */
    fun syncModifiers(metaState: Int): List<Op> {
        val ops = ArrayList<Op>(2)
        capsLock = metaState and KeyEvent.META_CAPS_LOCK_ON != 0
        reconcile(metaState, ops)
        pushMask(ops)
        return ops
    }

    fun mouseDone(): List<Op> {
        if (held.values.none { it.madeUp } || held.values.any { it.family == null }) return emptyList()
        return ArrayList<Op>(2).also { dropMadeUp(null, it) }
    }

    /** 放開全部。遮罩歸零 */
    fun releaseAll(): List<Op> {
        alreadyUp.clear()
        return releaseWhere { _, _ -> true }
    }

    /** 這台鍵盤拔掉了，或藍牙斷了：它按著的鍵不會再有「放開」 */
    fun releaseDevice(deviceId: Int): List<Op> = releaseWhere { physical, _ -> physical.deviceId == deviceId }

    /** 主機那邊的工作階段已經不在了：只清本地的狀態 */
    fun forget() {
        held.clear()
        alreadyUp.clear()
        capsLock = false
        lastMask = 0
    }

    private inline fun releaseWhere(matches: (Physical, Held) -> Boolean): List<Op> {
        if (held.isEmpty()) return emptyList()
        val gone = held.filter { matches(it.key, it.value) }
        if (gone.isEmpty()) return emptyList()
        held.keys.removeAll(gone.keys)
        if (held.isEmpty()) capsLock = false
        val ops = ArrayList<Op>(gone.size + 1)
        pushMask(ops)
        // 一般鍵先放、修飾鍵後放：反過來的話主機會看到「沒有 Ctrl 的 C」
        for (key in gone.values.sortedBy { it.family != null }) pushUp(key, ops)
        return ops
    }

    /** metaState 和按著的修飾鍵對不上時補按或補放 */
    private fun reconcile(metaState: Int, ops: MutableList<Op>) {
        for (family in Family.entries) {
            val on = metaState and family.anySide != 0
            val mine = held.filterValues { it.family == family }
            if (on && mine.isEmpty()) {
                val code = if (metaState and family.rightSide != 0) family.right else family.left
                val sent = if (swapCtrlMeta) ModifierMapping.swapped(code) else code
                held[Physical(MADE_UP_DEVICE, family.ordinal)] = Held(sent, family, madeUp = true)
                pushMask(ops)
                ops.add(Op.Key(sent, down = true))
            } else if (!on && mine.isNotEmpty()) {
                // 「放開」沒送到這裡
                held.keys.removeAll(mine.keys)
                pushMask(ops)
                for (key in mine.values) pushUp(key, ops)
            }
        }
    }

    private fun dropMadeUp(family: Family?, ops: MutableList<Op>) {
        val gone = held.filterValues { it.madeUp && (family == null || it.family == family) }
        if (gone.isEmpty()) return
        held.keys.removeAll(gone.keys)
        pushMask(ops)
        for (key in gone.values) pushUp(key, ops)
    }

    /** 兩個實體鍵送同一個 code（兩支鍵盤、補按的那個）：最後一個放開才送 */
    private fun pushUp(key: Held, ops: MutableList<Op>) {
        if (held.values.none { it.sent == key.sent }) ops.add(Op.Key(key.sent, down = false))
    }

    private fun pushMask(ops: MutableList<Op>) {
        val now = mask
        if (now == lastMask) return
        lastMask = now
        ops.add(Op.Mask(now))
    }

    /** 同一個實體鍵的「放開」可能帶不同的 keyCode（中途切了配置），掃描碼不會變 */
    private fun physicalOf(deviceId: Int, keyCode: Int, scanCode: Int) =
        Physical(deviceId, if (scanCode != 0) scanCode else NO_SCAN_CODE or keyCode)

    private fun bitOf(code: String): Int = when (code) {
        "ShiftLeft", "ShiftRight" -> NativeBridge.MOD_SHIFT
        "ControlLeft", "ControlRight" -> NativeBridge.MOD_CTRL
        "AltLeft", "AltRight" -> NativeBridge.MOD_ALT
        "MetaLeft", "MetaRight" -> NativeBridge.MOD_META
        else -> 0
    }

    private companion object {
        const val MADE_UP_DEVICE = Int.MIN_VALUE
        const val NO_SCAN_CODE = 0x40000000
    }
}

/**
 * 輸入法會吃掉 Esc，就算沒有字正在組（Gboard 的日文鍵盤）。那時它對輸入法沒有用處，
 * 對主機卻有：手放開了還沒從輸入法回來，就自己送給主機。有字在組的時候不管，那是取消組字。
 */
class SwallowedEscape {
    private enum class State { IDLE, INSIDE, SENT }

    private var state = State.IDLE

    /** 「按下」交給輸入法 */
    fun goesIn(composing: Boolean) {
        state = if (composing) State.IDLE else State.INSIDE
    }

    /** 「按下」從輸入法回來了。回 false：已經替它送過，不要再送 */
    fun comesBack(): Boolean {
        if (state == State.SENT) return false
        state = State.IDLE
        return true
    }

    /** 手放開了。回 true：被吃掉了，替它送一次 */
    fun fingerUp(): Boolean {
        if (state != State.INSIDE) return false
        state = State.SENT
        return true
    }
}

/**
 * App 自己用的組合鍵：Ctrl+Alt+Shift 加一個字母，三個都要按、沒有 Meta。
 * 主機上幾乎沒有程式用這三個一起按，鍵盤的鍵又都要送給主機，所以選這一組。
 */
enum class LocalShortcut(val keyCode: Int, val letter: String) {
    /** 鎖住或放開滑鼠 */
    MOUSE_LOCK(KeyEvent.KEYCODE_Z, "Z"),
    FULL_SCREEN(KeyEvent.KEYCODE_X, "X"),
    KEY_PANEL(KeyEvent.KEYCODE_K, "K"),
    INPUT_METHOD(KeyEvent.KEYCODE_I, "I"),
    SHORTCUTS(KeyEvent.KEYCODE_S, "S"),
    LEAVE(KeyEvent.KEYCODE_Q, "Q");

    val label: String get() = "Ctrl+Alt+Shift+$letter"

    companion object {
        private const val NEEDED = KeyEvent.META_CTRL_ON or KeyEvent.META_ALT_ON or KeyEvent.META_SHIFT_ON

        fun match(keyCode: Int, metaState: Int): LocalShortcut? {
            if (metaState and NEEDED != NEEDED || metaState and KeyEvent.META_META_ON != 0) return null
            return entries.firstOrNull { it.keyCode == keyCode }
        }
    }
}

/**
 * 系統會攔下來、或手邊沒有鍵盤時按不出來的組合鍵，做成選單讓人點。
 * [keys] 是 W3C code，照順序按下、反過來放開。
 */
class RemoteShortcut(val label: String, val meaning: Meaning, val keys: List<String>) {
    enum class Meaning {
        SWITCH_WINDOW, START_MENU, TASK_VIEW, SHOW_DESKTOP, FILES, TASK_MANAGER, CLOSE_WINDOW, SCREENSHOT,
        SCREENSHOT_AREA, SETTINGS, SEARCH, LOCK, FORCE_QUIT, FULL_SCREEN, TERMINAL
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

        /** Win+L 不在裡面：沒有在主機上試過程式送的 Win+L 會不會鎖定；要鎖定走 Ctrl+Alt+Del */
        private val WINDOWS = listOf(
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

        private val MACOS = listOf(
            RemoteShortcut("⌘ Tab", Meaning.SWITCH_WINDOW, listOf(META, "Tab")),
            RemoteShortcut("⌘ Space", Meaning.SEARCH, listOf(META, "Space")),
            RemoteShortcut("⌃ ↑", Meaning.TASK_VIEW, listOf(CTRL, "ArrowUp")),
            RemoteShortcut("⌘ W", Meaning.CLOSE_WINDOW, listOf(META, "KeyW")),
            RemoteShortcut("⌘ ,", Meaning.SETTINGS, listOf(META, "Comma")),
            RemoteShortcut("⌃ ⌘ F", Meaning.FULL_SCREEN, listOf(CTRL, META, "KeyF")),
            RemoteShortcut("⌥ ⌘ Esc", Meaning.FORCE_QUIT, listOf(ALT, META, "Escape")),
            RemoteShortcut("⇧ ⌘ 3", Meaning.SCREENSHOT, listOf(SHIFT, META, "Digit3")),
            RemoteShortcut("⇧ ⌘ 4", Meaning.SCREENSHOT_AREA, listOf(SHIFT, META, "Digit4")),
            RemoteShortcut("⌃ ⌘ Q", Meaning.LOCK, listOf(CTRL, META, "KeyQ"))
        )

        private val LINUX = listOf(
            RemoteShortcut("Alt + Tab", Meaning.SWITCH_WINDOW, listOf(ALT, "Tab")),
            RemoteShortcut("Super", Meaning.TASK_VIEW, listOf(META)),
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
    }
}
