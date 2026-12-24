package com.taildesk.mobile

/**
 * 工作階段的控制列什麼時候看得到。純邏輯，時間由呼叫端給（毫秒，只要一直往前走）。
 *
 * 平常叫出來三秒後自己收掉，畫面才不會被蓋住。連線不穩、選單開著、使用者釘住、TalkBack 開著時不收。
 * 指標移到畫面上緣不會叫它出來：那裡是遠端電腦自己的選單和分頁。
 */
class BarLogic(private val stayMs: Long = STAY_MS) {
    /** 使用者要它一直在 */
    var pinned = false

    /** 連著而且穩定；連線中、不穩、重連中都是 false */
    var steady = false

    /** 選單開著 */
    var menuOpen = false

    /** TalkBack 開著：會自己消失的東西讀不到 */
    var forReader = false

    /** 橫放打字時畫面只剩一條，控制列讓開 */
    var crowded = false

    private var until = 0L

    fun show(now: Long, stay: Long = stayMs) {
        until = maxOf(until, now + stay)
    }

    fun dismiss() {
        until = 0L
    }

    fun isVisible(now: Long): Boolean = when {
        menuOpen || !steady -> true
        crowded -> false
        else -> pinned || forReader || now < until
    }

    /** 再過多久要重新看一次 [isVisible]；不會自己變就是 null */
    fun recheckIn(now: Long): Long? =
        if (steady && !menuOpen && !crowded && !pinned && !forReader && now < until) until - now else null

    companion object {
        const val STAY_MS = 3000L
    }
}

/**
 * 輸入框的 Enter 只能算一次。實體鍵盤按 Enter，系統會用按下和放開各叫一次 listener，有些版本再加一次「送出」動作；
 * 螢幕鍵盤只有「送出」動作、沒有按鍵事件。
 */
class EnterOnce {
    enum class Verdict { ACT, SWALLOW, IGNORE }

    private var handledDownTime = -1L

    /**
     * [actionId] 和 [wantedAction] 是 EditorInfo.IME_ACTION_*；沒有按鍵事件時 [downTime] 是 null。
     */
    fun judge(actionId: Int, wantedAction: Int, isKeyDown: Boolean, repeatCount: Int, downTime: Long?): Verdict {
        if (downTime == null) return if (actionId == wantedAction) Verdict.ACT else Verdict.IGNORE
        if (actionId != wantedAction && actionId != NO_ACTION) return Verdict.IGNORE
        if (!isKeyDown || repeatCount > 0 || downTime == handledDownTime) return Verdict.SWALLOW
        handledDownTime = downTime
        return Verdict.ACT
    }

    private companion object {
        /** EditorInfo.IME_NULL */
        const val NO_ACTION = 0
    }
}
