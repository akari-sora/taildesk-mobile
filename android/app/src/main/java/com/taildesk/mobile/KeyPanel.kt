// SPDX-License-Identifier: AGPL-3.0-only

package com.taildesk.mobile

import android.app.Activity
import android.app.AlertDialog
import android.content.res.ColorStateList
import android.graphics.Rect
import android.graphics.Typeface
import android.text.InputType
import android.util.TypedValue
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewStub
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Space
import android.widget.TextView
import java.util.EnumMap

/**
 * 工作階段裡的鍵盤面板（key_panel.xml），三頁：
 * - 輸入法：用這支手機的輸入法打一整段字，加一列特殊鍵。
 * - 快捷鍵：一格一個，點了就送；可以自己加、拿掉、換順序（[ShortcutGrid]）。
 * - 電腦鍵盤：整組按鍵（[ComputerKeys]），修飾鍵可以先點再按，也可以一指按著。
 *
 * 黏著的修飾鍵（[StickyModifiers]）三頁共用。第一次打開才建立畫面。
 */
class KeyPanel(
    private val activity: Activity,
    private val page: View,
    private val settings: AppSettings,
    private val host: Host
) {
    interface Host {
        val controller: SessionController?
        val demo: Boolean
        val platform: String?
        val view: RemoteSessionView

        fun send(shortcut: RemoteShortcut)
        fun reportIfNotSent(sent: Boolean?)

        /** 打開、關掉或換了高度 */
        fun onKeyPanelChanged()

        /** 剛建立：剪貼簿的按鈕在這裡面 */
        fun onKeyPanelBuilt(panel: View)
    }

    enum class Tab(val id: String) {
        IME("ime"), SHORTCUTS("shortcuts"), KEYS("keys");

        companion object {
            fun fromId(id: String?): Tab = entries.firstOrNull { it.id == id } ?: IME
        }
    }

    /** 建好的畫面 */
    private inner class Views(val panel: View) {
        val tabs: View = panel.findViewById(R.id.key_tabs)
        val tab = mapOf<Tab, View>(
            Tab.IME to panel.findViewById(R.id.tab_ime),
            Tab.SHORTCUTS to panel.findViewById(R.id.tab_shortcuts),
            Tab.KEYS to panel.findViewById(R.id.tab_keys)
        )
        val smallTabs = listOf<View>(panel.findViewById(R.id.small_tab_shortcuts), panel.findViewById(R.id.small_tab_keys))
        val keyRowScroll: View = panel.findViewById(R.id.key_row_scroll)
        val keyRow: LinearLayout = panel.findViewById(R.id.key_row)
        val textRow: View = panel.findViewById(R.id.text_row)
        val textInput: EditText = panel.findViewById(R.id.text_input)
        val password: ImageButton = panel.findViewById(R.id.password_button)
        val textMode: Button = panel.findViewById(R.id.text_mode_button)
        val send: Button = panel.findViewById(R.id.send_button)
        val shortcuts: View = panel.findViewById(R.id.shortcuts_page)
        val toolsScroll: View = panel.findViewById(R.id.shortcuts_tools_scroll)
        val tools: LinearLayout = panel.findViewById(R.id.shortcuts_tools)
        val gridScroll: ScrollView = panel.findViewById(R.id.shortcuts_scroll)
        val grid: LinearLayout = panel.findViewById(R.id.shortcuts_grid)
        val computer: View = panel.findViewById(R.id.computer_keys_page)
        val keys: LinearLayout = panel.findViewById(R.id.computer_keys)
        val recordBar: View = panel.findViewById(R.id.record_bar)
    }

    private var views: Views? = null
    private val inputMethods = activity.getSystemService(InputMethodManager::class.java)
    private val density = activity.resources.displayMetrics.density

    private var tab = Tab.IME
    private var safeLeft = 0
    private var safeRight = 0
    private var safeBottom = 0
    private var imeBottom = 0

    private val sticky = StickyModifiers()

    /** 特殊鍵列和電腦鍵盤各有一組修飾鍵 */
    private val rowModifiers = EnumMap<StickyModifiers.Modifier, TextView>(StickyModifiers.Modifier::class.java)
    private val keyCaps = ArrayList<Pair<ComputerKeys.Key, TextView>>()

    /** 連發的取消函式，每個可連發的鍵帽一個 */
    private val rowRepeats = ArrayList<() -> Unit>()
    private val keyRepeats = ArrayList<() -> Unit>()
    private var passwordMode = false

    val isOpen: Boolean get() = views?.panel?.visibility == View.VISIBLE
    val isTyping: Boolean get() = views?.textInput?.isFocused == true

    /** 螢幕鍵盤開著、視窗又矮（橫放的手機）：只留打字那一列，畫面才看得到 */
    val isCrowded: Boolean get() = imeBottom > 0 && isShort

    /** 面板蓋住的高度；沒打開是 0 */
    val covered: Int get() = views?.panel?.takeIf { isOpen && it.height > 0 }?.let { page.height - it.top } ?: 0

    private val isShort: Boolean get() = page.height < dp(SHORT_HEIGHT_DP)

    // ---- 打開、關掉、換頁 ----

    fun open(raiseKeyboard: Boolean) = open(Tab.fromId(settings.keyTab), raiseKeyboard)

    private fun open(which: Tab, raiseKeyboard: Boolean) {
        val v = views ?: build()
        v.panel.visibility = View.VISIBLE
        show(which, raiseKeyboard)
    }

    /** 示範用：開在指定的一頁，Ctrl 看起來按著 */
    fun openInDemo(which: Tab) {
        open(which, raiseKeyboard = false)
        sticky.toggle(StickyModifiers.Modifier.CTRL)
        refreshModifiers()
    }

    fun close() {
        cancelRepeats()
        val v = views ?: return
        if (!isOpen) return
        inputMethods?.hideSoftInputFromWindow(v.textInput.windowToken, 0)
        setPasswordMode(false)
        stopEditing()
        v.panel.visibility = View.GONE
        host.view.requestFocus()
        host.onKeyPanelChanged()
    }

    /** 一層一層退：先離開錄組合鍵、編輯，再關面板 */
    fun back() {
        when {
            recording -> stopRecording(Tab.SHORTCUTS)
            editing -> {
                stopEditing()
                renderShortcuts()
            }
            else -> close()
        }
    }

    /** 換了工作階段：上一次打到一半的東西不留著 */
    fun reset() {
        sticky.forget()
        host.view.stickyMask = 0
        views?.textInput?.setText("")
        setPasswordMode(false)
        close()
        refreshModifiers()
    }

    private fun show(which: Tab, raiseKeyboard: Boolean) {
        val v = views ?: return
        cancelRepeats()
        if (which != Tab.IME) {
            setPasswordMode(false)
            inputMethods?.hideSoftInputFromWindow(v.textInput.windowToken, 0)
            host.view.requestFocus()
        }
        if (which != Tab.SHORTCUTS && !recording) stopEditing()
        if (which != Tab.KEYS) endRecording()
        tab = which
        if (!recording && !host.demo) settings.keyTab = which.id
        for ((key, view) in v.tab) {
            view.isActivated = key == which
            // 朗讀時說得出現在是哪一頁
            view.isSelected = key == which
        }
        when (which) {
            Tab.IME -> Unit
            Tab.SHORTCUTS -> renderShortcuts()
            Tab.KEYS -> renderKeys()
        }
        layout()
        if (which == Tab.IME && raiseKeyboard) {
            v.textInput.requestFocus()
            inputMethods?.showSoftInput(v.textInput, InputMethodManager.SHOW_IMPLICIT)
        }
        host.onKeyPanelChanged()
    }

    fun onInsets(left: Int, right: Int, bottom: Int, ime: Int) {
        safeLeft = left
        safeRight = right
        safeBottom = bottom
        imeBottom = ime
        layout()
    }

    /** 旋轉、摺疊：排法跟著新的大小 */
    fun onResized() {
        if (!isOpen) return
        when (tab) {
            Tab.IME -> Unit
            Tab.SHORTCUTS -> renderShortcuts()
            Tab.KEYS -> renderKeys()
        }
        layout()
    }

    private fun layout() {
        val v = views ?: return
        fun show(view: View, on: Boolean) {
            view.visibility = if (on) View.VISIBLE else View.GONE
        }
        val ime = tab == Tab.IME
        show(v.tabs, !isCrowded)
        for (small in v.smallTabs) show(small, isCrowded)
        show(v.keyRowScroll, ime && !isCrowded)
        show(v.textRow, ime)
        show(v.shortcuts, tab == Tab.SHORTCUTS)
        show(v.computer, tab == Tab.KEYS)
        show(v.recordBar, recording)
        val gap = dp(if (isShort) 3 else 6)
        v.panel.setPadding(safeLeft, gap, safeRight, maxOf(safeBottom, imeBottom) + gap)
    }

    private fun build(): Views {
        val panel = page.findViewById<ViewStub>(R.id.key_panel_stub).inflate()
        val v = Views(panel)
        views = v
        panel.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            if (top != oldTop || bottom != oldBottom) host.onKeyPanelChanged()
        }
        for ((which, view) in v.tab) view.setOnClickListener { show(which, raiseKeyboard = !host.demo) }
        panel.findViewById<View>(R.id.small_tab_shortcuts).setOnClickListener { show(Tab.SHORTCUTS, false) }
        panel.findViewById<View>(R.id.small_tab_keys).setOnClickListener { show(Tab.KEYS, false) }
        panel.findViewById<View>(R.id.keys_close).setOnClickListener { close() }
        panel.findViewById<View>(R.id.record_cancel).setOnClickListener { stopRecording(Tab.SHORTCUTS) }
        for (key in SpecialKeys.ROW) addRowKey(v, key)
        v.send.setOnClickListener { sendTypedText() }
        // 沒打字時送出鈕停用，看得出現在按了沒用
        enableSend(false)
        v.textInput.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) = enableSend(!s.isNullOrEmpty())
        })
        v.textInput.onEnter(EditorInfo.IME_ACTION_SEND) { sendTypedText() }
        v.textMode.setOnClickListener { toggleTextInputMode() }
        v.password.setOnClickListener { setPasswordMode(!passwordMode) }
        refreshTextMode()
        refreshModifiers()
        host.onKeyPanelBuilt(panel)
        return v
    }

    // ---- 修飾鍵 ----

    /** 把 [StickyModifiers] 算出來的動作送到主機。只有全部送出去才回傳 true */
    private fun apply(ops: List<StickyModifiers.Op>): Boolean {
        host.view.stickyMask = sticky.mask
        val session = host.controller ?: return false
        var allSent = true
        for (op in ops) {
            val sent = when (op) {
                is StickyModifiers.Op.Mask -> session.setModifiers(op.mods or host.view.hardware.mask)
                is StickyModifiers.Op.Key -> session.sendKey(op.code, op.down)
            }
            if (!sent) allSent = false
        }
        return allSent
    }

    /** 送修飾鍵的按下。沒送出去就不要顯示成按住 */
    private fun hold(ops: List<StickyModifiers.Op>) {
        if (ops.isNotEmpty() && !apply(ops) && sticky.anyHeld && !host.demo) {
            // 之前按住、已經送出去的也要請電腦放開；這次沒送成的不用
            val unsent = ops.filterIsInstance<StickyModifiers.Op.Key>().filter { it.down }.map { it.code }
            apply(sticky.releaseAll().filterNot { it is StickyModifiers.Op.Key && it.code in unsent })
            host.reportIfNotSent(false)
        }
        refreshModifiers()
    }

    /** 放開所有黏住的修飾鍵。送不出去也把本機的狀態清掉，畫面不會卡在按住 */
    fun releaseModifiers() {
        val ops = sticky.releaseAll()
        if (ops.isEmpty()) return
        apply(ops)
        refreshModifiers()
    }

    /** 送過一個一般鍵：黏著的放開，手指還按著的留著 */
    private fun afterKey() {
        val ops = sticky.afterKey()
        if (ops.isEmpty()) return
        apply(ops)
        refreshModifiers()
    }

    /** 主機平台、按住的狀態變了 */
    fun refreshModifiers() {
        for ((modifier, cap) in rowModifiers) {
            if (modifier == StickyModifiers.Modifier.META) cap.text = SpecialKeys.metaLabel(host.platform)
            markHeld(cap, sticky.isHeld(modifier))
        }
        val shifted = sticky.isHeld(StickyModifiers.Modifier.SHIFT)
        for ((key, cap) in keyCaps) {
            val modifier = key.modifier
            if (modifier != null) {
                cap.text = KeyNames.modifier(host.platform, modifier)
                markHeld(cap, sticky.isHeld(modifier))
            } else if (!key.isFn) {
                cap.text = KeyNames.plain(key.code, shifted)
            }
        }
    }

    private fun markHeld(cap: TextView, held: Boolean) {
        cap.isActivated = held
        cap.contentDescription = if (held) activity.getString(R.string.key_sticky_on, cap.text) else cap.text
    }

    fun cancelRepeats() {
        for (cancel in rowRepeats) cancel()
        for (cancel in keyRepeats) cancel()
    }

    // ---- 第一頁：輸入法 ----

    private fun enableSend(on: Boolean) {
        val send = views?.send ?: return
        send.isEnabled = on
        send.alpha = if (on) 1f else DISABLED_ALPHA
    }

    /** 密碼：字不顯示、用按鍵送（鎖定畫面不收整段文字）、送完就清掉 */
    private fun setPasswordMode(on: Boolean) {
        if (passwordMode == on) return
        passwordMode = on
        val v = views ?: return
        if (!on) v.textInput.setText("")
        v.textInput.inputType = InputType.TYPE_CLASS_TEXT or
            if (on) InputType.TYPE_TEXT_VARIATION_PASSWORD else InputType.TYPE_TEXT_VARIATION_NORMAL
        v.textInput.typeface = Typeface.DEFAULT
        v.textInput.setSelection(v.textInput.text.length)
        v.textInput.setHint(if (on) R.string.text_hint_password else R.string.text_hint)
        v.password.isActivated = on
        v.textMode.visibility = if (on) View.GONE else View.VISIBLE
    }

    private fun cap(text: String): TextView = TextView(activity, null, 0, R.style.KeyCap).also { it.text = text }

    private fun addRowKey(v: Views, key: SpecialKeys.Key) {
        val cap = cap(key.label)
        cap.contentDescription = spokenName(key.code) ?: key.label
        cap.setOnClickListener { onRowKey(key, it) }
        if (key.repeatable) installRepeat(cap, rowRepeats, atOnce = false) { repeat -> onRowKey(key, cap, repeat) }
        val params = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48))
        params.marginEnd = dp(6)
        v.keyRow.addView(cap, params)
        key.modifier?.let { rowModifiers[it] = cap }
    }

    private fun spokenName(code: String): String? = when (code) {
        "Enter" -> activity.getString(R.string.key_enter)
        "Backspace" -> activity.getString(R.string.key_backspace)
        else -> null
    }

    private fun onRowKey(key: SpecialKeys.Key, cap: View, repeat: Boolean = false) {
        // 連發時不每下都震，按下那一下震就夠了
        if (!repeat) tick(cap)
        val modifier = key.modifier
        if (modifier != null) return hold(sticky.toggle(modifier))
        // 輸入框裡還有字就先送字再送 Enter：打完密碼直接按 ⏎ 應該是送出，不是只送一個 Enter
        if (key.code == "Enter" && views?.textInput?.text?.isNotEmpty() == true) sendTypedText()
        sendKey(key.code, repeat)
    }

    private fun sendKey(code: String, repeat: Boolean) {
        // 連發送不出去不要每 50 ms 跳一次提示，按下那一下提示就夠了
        val sent = host.controller?.tapKey(code)
        if (!repeat) host.reportIfNotSent(sent)
        // 一般鍵按完，黏住的修飾鍵就放開
        afterKey()
    }

    private fun tick(view: View) {
        if (host.view.hapticsEnabled) view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
    }

    /** 按住超過首延遲後連發，放開、取消或手指滑出鍵帽就停。規則在 [KeyRepeat] */
    private fun installRepeat(cap: TextView, cancels: MutableList<() -> Unit>, atOnce: Boolean, send: (repeat: Boolean) -> Unit) {
        val repeat = KeyRepeat(atOnce, { run, delay -> cap.postDelayed(run, delay) }, { cap.removeCallbacks(it) }, send)
        cancels += {
            repeat.stop()
            cap.isPressed = false
        }
        cap.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.isPressed = true
                    repeat.down()
                }
                MotionEvent.ACTION_MOVE ->
                    if (event.x < 0f || event.y < 0f || event.x > v.width || event.y > v.height) {
                        v.isPressed = false
                        repeat.stop()
                    }
                MotionEvent.ACTION_UP -> {
                    v.isPressed = false
                    repeat.up()
                }
                MotionEvent.ACTION_CANCEL -> {
                    v.isPressed = false
                    repeat.stop()
                }
            }
            true
        }
    }

    /**
     * 切換文字的送法：文字（整段送）⇄ 按鍵（一個字元一組按鍵）。還沒選過時顯示「自動」（依主機平台），
     * 第一次點就切到跟自動相反的那種。選擇存進設定，重連也套用。
     */
    private fun toggleTextInputMode() {
        val current = settings.textInputMode
            ?: if (host.platform.equals("linux", ignoreCase = true)) TextInputMode.KEYS else TextInputMode.TEXT
        val next = if (current == TextInputMode.TEXT) TextInputMode.KEYS else TextInputMode.TEXT
        settings.textInputMode = next
        host.controller?.setTextInputMode(next)
        refreshTextMode()
    }

    fun refreshTextMode() {
        views?.textMode?.setText(
            when (settings.textInputMode) {
                null -> R.string.text_mode_auto
                TextInputMode.TEXT -> R.string.text_mode_text
                TextInputMode.KEYS -> R.string.text_mode_keys
            }
        )
    }

    private fun sendTypedText() {
        val input = views?.textInput ?: return
        val text = input.text.toString()
        if (text.isEmpty()) return
        val session = host.controller
        // 有修飾鍵黏著、又只打一個字母或數字：當成按鍵送，Ctrl+C 這類快速鍵才會成立
        val code = if (sticky.anyHeld && text.length == 1) SpecialKeys.codeForChar(text[0]) else null
        val sent = when {
            host.demo -> true
            session == null -> false
            code != null -> session.tapKey(code)
            passwordMode -> session.typeClipboardText(text)
            else -> session.sendText(text)
        }
        // 密碼送不出去也不留著
        if (sent || passwordMode) input.setText("")
        host.reportIfNotSent(sent)
        releaseModifiers()
    }

    // ---- 第二頁：快捷鍵 ----

    private var editing = false

    /** 編輯中選到的那一格；-1 是沒選 */
    private var chosen = -1

    /** 正在挑要加哪一個 */
    private var adding = false

    private var grid: ShortcutGrid
        get() = ShortcutGrid.of(host.platform, settings.shortcuts(host.platform))
        set(value) = settings.setShortcuts(host.platform, value.serialize())

    private fun stopEditing() {
        editing = false
        adding = false
        chosen = -1
        endRecording()
    }

    fun title(shortcut: RemoteShortcut): String =
        shortcut.meaning?.let { activity.getString(titleOf(it)) } ?: shortcut.name.ifEmpty { shortcut.label }

    /** 主機平台知道了或變了 */
    fun onPlatform() {
        refreshModifiers()
        refreshTextMode()
        if (isOpen && tab == Tab.SHORTCUTS) renderShortcuts()
    }

    private fun renderShortcuts() {
        val v = views ?: return
        val now = grid
        val cells = ArrayList<View>()
        if (adding) {
            cells += textTile(activity.getString(R.string.shortcuts_own), R.color.accent) { startRecording() }
            for (shortcut in now.hidden) cells += tile(shortcut, active = false) {
                grid = grid.add(shortcut)
                chosen = grid.items.lastIndex
                adding = false
                renderShortcuts()
            }
        } else {
            now.items.forEachIndexed { i, shortcut ->
                cells += tile(shortcut, active = editing && i == chosen) {
                    if (editing) {
                        chosen = if (chosen == i) -1 else i
                        renderShortcuts()
                    } else {
                        tick(v.grid)
                        host.send(shortcut)
                    }
                }
            }
            if (!editing) cells += textTile(activity.getString(R.string.shortcuts_edit), R.color.text_secondary) {
                editing = true
                renderShortcuts()
            }
        }
        val width = (page.width - safeLeft - safeRight - dp(16)).coerceAtLeast(dp(200))
        val columns = (width / dp(TILE_WIDTH_DP)).coerceIn(2, 9)
        v.grid.removeAllViews()
        for (line in cells.chunked(columns)) {
            val row = LinearLayout(activity)
            for (i in 0 until columns) {
                val params = LinearLayout.LayoutParams(0, dp(TILE_HEIGHT_DP), 1f)
                if (i > 0) params.marginStart = dp(TILE_GAP_DP)
                row.addView(line.getOrNull(i) ?: Space(activity), params)
            }
            val params = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            params.bottomMargin = dp(TILE_GAP_DP)
            v.grid.addView(row, params)
        }
        // 不要蓋掉太多畫面：矮的視窗兩列多一點，看得出下面還有
        val rows = (cells.size + columns - 1) / columns
        val most = if (isShort) SHORT_ROWS else TALL_ROWS
        val shown = minOf(rows.toFloat(), most)
        v.gridScroll.layoutParams = v.gridScroll.layoutParams.apply {
            height = (shown * dp(TILE_HEIGHT_DP + TILE_GAP_DP)).toInt()
        }
        renderTools(v, now)
        // 剛加的在最後面，移動的可能跑到看不到的地方
        if (editing && chosen >= 0) cells.getOrNull(chosen)?.let { it.post { it.requestRectangleOnScreen(Rect(0, 0, it.width, it.height), true) } }
    }

    private fun renderTools(v: Views, now: ShortcutGrid) {
        v.toolsScroll.visibility = if (editing) View.VISIBLE else View.GONE
        v.tools.removeAllViews()
        if (!editing) return
        fun tool(text: Int, on: Boolean = true, color: Int = R.color.text_primary, run: () -> Unit) {
            val button = Button(activity, null, 0, R.style.Button_Quiet)
            button.setText(text)
            button.setTextColor(activity.getColor(color))
            button.isEnabled = on
            button.alpha = if (on) 1f else DISABLED_ALPHA
            button.setOnClickListener { run() }
            v.tools.addView(button, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(40)))
        }
        fun change(next: ShortcutGrid, select: Int) {
            grid = next
            chosen = select
            renderShortcuts()
        }
        if (adding) return tool(R.string.back) {
            adding = false
            renderShortcuts()
        }
        tool(R.string.shortcuts_done, color = R.color.accent) {
            stopEditing()
            renderShortcuts()
        }
        tool(R.string.shortcuts_add) {
            adding = true
            renderShortcuts()
        }
        tool(R.string.shortcuts_earlier, chosen > 0) { change(now.move(chosen, chosen - 1), chosen - 1) }
        tool(R.string.shortcuts_later, chosen in 0 until now.items.lastIndex) { change(now.move(chosen, chosen + 1), chosen + 1) }
        tool(R.string.shortcuts_remove, chosen >= 0, R.color.danger) { change(now.remove(chosen), -1) }
        tool(R.string.shortcuts_reset, settings.shortcuts(host.platform) != null) {
            settings.setShortcuts(host.platform, null)
            chosen = -1
            renderShortcuts()
        }
    }

    /** 上面是按鍵，下面是白話的名稱 */
    private fun tile(shortcut: RemoteShortcut, active: Boolean, run: () -> Unit): View {
        val name = title(shortcut)
        val tile = LinearLayout(activity)
        tile.orientation = LinearLayout.VERTICAL
        tile.gravity = android.view.Gravity.CENTER
        tile.setBackgroundResource(R.drawable.bg_keycap)
        tile.isFocusable = true
        tile.isActivated = active
        tile.setPadding(dp(4), 0, dp(4), 0)
        tile.contentDescription = "$name, ${shortcut.label}"
        fun line(text: String, size: Float, color: Int, bold: Boolean) {
            val line = TextView(activity)
            line.text = text
            line.gravity = android.view.Gravity.CENTER
            line.maxLines = 1
            line.setAutoSizeTextTypeUniformWithConfiguration(8, size.toInt(), 1, TypedValue.COMPLEX_UNIT_SP)
            line.setTextColor(activity.getColor(color))
            if (bold) line.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            tile.addView(line, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, if (bold) 1.15f else 1f))
        }
        line(shortcut.label, 14f, if (active) R.color.on_accent else R.color.text_primary, bold = true)
        line(name, 12f, if (active) R.color.on_accent else R.color.text_secondary, bold = false)
        tile.setOnClickListener { run() }
        return tile
    }

    private fun textTile(text: String, color: Int, run: () -> Unit): View {
        val tile = cap(text)
        tile.setTextColor(activity.getColor(color))
        tile.maxLines = 2
        tile.setPadding(dp(4), 0, dp(4), 0)
        tile.setOnClickListener { run() }
        return tile
    }

    // ---- 錄一個自己的組合鍵：在電腦鍵盤那一頁按出來 ----

    private var recording = false

    private fun startRecording() {
        releaseModifiers()
        recording = true
        show(Tab.KEYS, raiseKeyboard = false)
    }

    private fun stopRecording(next: Tab) {
        endRecording()
        editing = next == Tab.SHORTCUTS
        adding = false
        show(next, raiseKeyboard = false)
    }

    /** 錄的時候按的修飾鍵電腦不知道，不能帶到之後的鍵上 */
    private fun endRecording() {
        if (!recording) return
        recording = false
        sticky.forget()
        refreshModifiers()
    }

    /** 錄的時候什麼都不送給電腦 */
    private fun recorded(code: String) {
        val held = StickyModifiers.Modifier.entries.filter { sticky.isHeld(it) }.map { it.code }
        val shortcut = ShortcutGrid.own(host.platform, "", held + code)
        val input = EditText(activity)
        input.setHint(R.string.shortcuts_name_hint)
        input.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        val frame = FrameLayout(activity)
        frame.setPadding(dp(20), dp(8), dp(20), 0)
        frame.addView(input)
        AlertDialog.Builder(activity)
            .setTitle(shortcut.label)
            .setView(frame)
            .setPositiveButton(R.string.shortcuts_add) { _, _ ->
                grid = grid.add(ShortcutGrid.own(host.platform, input.text.toString().take(NAME_LENGTH), shortcut.keys))
                chosen = grid.items.lastIndex
                stopRecording(Tab.SHORTCUTS)
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    // ---- 第三頁：電腦鍵盤 ----

    private var fnOn = false
    private var builtKeys: Triple<ComputerKeys.Form, Boolean, Int>? = null

    private fun renderKeys() {
        val v = views ?: return
        val widthDp = ((page.width - safeLeft - safeRight) / density).toInt()
        val heightDp = (page.height / density).toInt()
        val form = ComputerKeys.formFor(widthDp, heightDp)
        if (form == ComputerKeys.Form.FULL) fnOn = false
        val keyHeight = dp(
            when {
                form == ComputerKeys.Form.SHORT -> 34
                heightDp < 640 -> 38
                else -> 44
            }
        )
        val cap = dp(KEYS_MAX_WIDTH_DP)
        val width = if (page.width - safeLeft - safeRight > cap) cap else ViewGroup.LayoutParams.MATCH_PARENT
        if (v.computer.layoutParams.width != width) {
            v.computer.layoutParams = v.computer.layoutParams.apply { this.width = width }
        }
        val wanted = Triple(form, fnOn, keyHeight)
        if (wanted == builtKeys) return refreshModifiers()
        builtKeys = wanted
        for (cancel in keyRepeats) cancel()
        keyRepeats.clear()
        keyCaps.clear()
        v.keys.removeAllViews()
        for (line in ComputerKeys.rows(form, fnOn)) {
            val row = LinearLayout(activity)
            for (key in line) {
                val params = LinearLayout.LayoutParams(0, keyHeight, key.units)
                params.setMargins(dp(KEY_GAP_DP), dp(KEY_GAP_DP), dp(KEY_GAP_DP), dp(KEY_GAP_DP))
                row.addView(keyCap(key), params)
            }
            v.keys.addView(row)
        }
        refreshModifiers()
    }

    private fun keyCap(key: ComputerKeys.Key): TextView {
        val cap = cap(if (key.isFn) ComputerKeys.FN else "")
        cap.minWidth = 0
        cap.setPadding(0, 0, 0, 0)
        cap.setAutoSizeTextTypeUniformWithConfiguration(8, 15, 1, TypedValue.COMPLEX_UNIT_SP)
        spokenName(key.code)?.let { cap.contentDescription = it }
        keyCaps += key to cap
        val modifier = key.modifier
        when {
            key.isFn -> {
                cap.isActivated = fnOn
                cap.contentDescription = activity.getString(R.string.key_fn)
                cap.setOnClickListener {
                    tick(it)
                    fnOn = !fnOn
                    renderKeys()
                }
            }
            modifier != null -> installModifier(cap, modifier)
            key.repeats -> {
                // 朗讀的時候沒有觸控事件，走點擊
                cap.setOnClickListener { onKey(key, cap, repeat = false) }
                installRepeat(cap, keyRepeats, atOnce = true) { repeat -> onKey(key, cap, repeat) }
            }
            else -> cap.setOnClickListener { onKey(key, cap, repeat = false) }
        }
        return cap
    }

    /** 點一下黏著；一指按著、另一指按別的鍵也可以 */
    private fun installModifier(cap: TextView, modifier: StickyModifiers.Modifier) {
        cap.setOnClickListener {
            tick(it)
            change(sticky.toggle(modifier))
        }
        cap.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.isPressed = true
                    tick(v)
                    change(sticky.press(modifier))
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.isPressed = false
                    change(sticky.lift(modifier, cancelled = event.actionMasked == MotionEvent.ACTION_CANCEL))
                }
            }
            true
        }
    }

    private fun change(ops: List<StickyModifiers.Op>) = if (recording) refreshModifiers() else hold(ops)

    private fun onKey(key: ComputerKeys.Key, cap: View, repeat: Boolean) {
        if (!repeat) tick(cap)
        if (recording) {
            if (!repeat) recorded(key.code)
            cancelRepeats()
            return
        }
        sendKey(key.code, repeat)
    }

    private fun dp(value: Int): Int = (value * density + 0.5f).toInt()

    companion object {
        private const val DISABLED_ALPHA = 0.45f
        private const val SHORT_HEIGHT_DP = 480
        private const val TILE_WIDTH_DP = 104
        private const val TILE_HEIGHT_DP = 50
        private const val TILE_GAP_DP = 6
        private const val SHORT_ROWS = 2.4f
        private const val TALL_ROWS = 5.4f
        private const val KEY_GAP_DP = 2
        private const val KEYS_MAX_WIDTH_DP = 900
        private const val NAME_LENGTH = 40

        fun titleOf(meaning: RemoteShortcut.Meaning): Int = when (meaning) {
            RemoteShortcut.Meaning.COPY -> R.string.shortcut_copy
            RemoteShortcut.Meaning.PASTE -> R.string.shortcut_paste
            RemoteShortcut.Meaning.CUT -> R.string.shortcut_cut
            RemoteShortcut.Meaning.SELECT_ALL -> R.string.shortcut_select_all
            RemoteShortcut.Meaning.UNDO -> R.string.shortcut_undo
            RemoteShortcut.Meaning.SAVE -> R.string.shortcut_save
            RemoteShortcut.Meaning.FIND -> R.string.shortcut_find
            RemoteShortcut.Meaning.SWITCH_WINDOW -> R.string.shortcut_switch_window
            RemoteShortcut.Meaning.START_MENU -> R.string.shortcut_start_menu
            RemoteShortcut.Meaning.TASK_VIEW -> R.string.shortcut_task_view
            RemoteShortcut.Meaning.SHOW_DESKTOP -> R.string.shortcut_show_desktop
            RemoteShortcut.Meaning.FILES -> R.string.shortcut_files
            RemoteShortcut.Meaning.TASK_MANAGER -> R.string.shortcut_task_manager
            RemoteShortcut.Meaning.CLOSE_WINDOW -> R.string.shortcut_close_window
            RemoteShortcut.Meaning.SCREENSHOT -> R.string.shortcut_screenshot
            RemoteShortcut.Meaning.SCREENSHOT_AREA -> R.string.shortcut_screenshot_area
            RemoteShortcut.Meaning.SETTINGS -> R.string.settings
            RemoteShortcut.Meaning.SEARCH -> R.string.shortcut_search
            RemoteShortcut.Meaning.LOCK -> R.string.shortcut_lock
            RemoteShortcut.Meaning.FORCE_QUIT -> R.string.shortcut_force_quit
            RemoteShortcut.Meaning.FULL_SCREEN -> R.string.full_screen
            RemoteShortcut.Meaning.TERMINAL -> R.string.shortcut_terminal
        }
    }
}
