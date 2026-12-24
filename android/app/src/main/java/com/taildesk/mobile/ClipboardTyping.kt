// SPDX-License-Identifier: AGPL-3.0-only

package com.taildesk.mobile

/**
 * 「把剪貼簿逐字打過去」的計畫：送之前先算好要送什麼、幾個字打得出去、
 * 幾個打不出去。實際打字走既有的按鍵模式（原生那邊一個字元一組按鍵事件，
 * 鎖定畫面的密碼欄也收），打不出去的字元數量由原生回報，這裡的計算
 * 是給送出前的回饋和「一個字都打不出去就不要送」用的。
 *
 * 打得出去的定義和原生 tr-input 的 us_key_for_char 一樣：
 * 可列印 ASCII（0x20 到 0x7E）加上換行和 tab，假設主機是美式鍵盤配置。
 */
object ClipboardTyping {
    /** 一次最多打幾個字元；剪貼簿再長也只打前面這段，剩下的在回報裡講清楚 */
    const val MAX_CHARS = 4096

    /** 「貼上」是整段文字送，不是一鍵一鍵打，可以長一點 */
    const val PASTE_MAX_CHARS = 16_384

    data class Plan(
        /** 真正要送出去的文字（已正規化換行、去掉結尾換行、截到上限） */
        val text: String,
        /** [text] 裡打得出去的字元數 */
        val typeable: Int,
        /** [text] 裡打不出去的字元數（原生會跳過並回報這個數量） */
        val untypeable: Int,
        /** 因為超過上限沒送的字元數 */
        val truncated: Int
    ) {
        val isEmpty: Boolean get() = text.isEmpty()
    }

    /**
     * 正規化規則：
     * - CRLF 和 CR 都變成 LF（不然 Windows 複製來的文字會按兩次 Enter）
     * - 結尾的換行去掉（複製時常多帶一個；打過去等於多按一次 Enter，
     *   在密碼欄就是直接送出，不該由剪貼簿決定）
     * - NUL 去掉（原生遇到 NUL 會整段不送）
     * 字元數以 Unicode code point 算，和原生那邊數 char 的方式一致。
     */
    fun plan(raw: String?, maxChars: Int = MAX_CHARS): Plan {
        if (raw.isNullOrEmpty()) return Plan("", 0, 0, 0)
        val normalized = raw
            .replace("\r\n", "\n")
            .replace('\r', '\n')
            .replace("\u0000", "")
            .trimEnd('\n')
        if (normalized.isEmpty()) return Plan("", 0, 0, 0)

        var typeable = 0
        var untypeable = 0
        var truncated = 0
        var kept = 0
        val out = StringBuilder()
        var index = 0
        while (index < normalized.length) {
            val codePoint = normalized.codePointAt(index)
            index += Character.charCount(codePoint)
            if (kept >= maxChars) {
                truncated += 1
                continue
            }
            kept += 1
            out.appendCodePoint(codePoint)
            if (isTypeable(codePoint)) typeable += 1 else untypeable += 1
        }
        return Plan(out.toString(), typeable, untypeable, truncated)
    }

    /** 和 tr-input 的 us_key_for_char 同一張表：可列印 ASCII、換行、tab */
    fun isTypeable(codePoint: Int): Boolean =
        codePoint in 0x20..0x7E || codePoint == '\n'.code || codePoint == '\t'.code
}
