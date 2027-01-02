package com.taildesk.mobile

import android.view.Surface

/**
 * Rust 函式庫 `libtr_ffi.so` 的 JNI 入口。
 *
 * 每一個 external 的名稱、參數型別和順序都要和 `crates/tr-ffi/src/android_jni.rs` 一字不差，
 * [Listener] 的方法要和 `crates/tr-ffi/src/jni_logic.rs` 的 `listener` 模組一字不差。
 *
 * 執行緒規則（見 `include/taildesk_ffi.h`）：
 * - 除了 [destroySession] 以外，同一個 handle 的函式可以從任何執行緒同時呼叫。
 * - [destroySession] 會等 IO 執行緒結束再釋放 handle：不能和同一個 handle 的其他呼叫同時進行，
 *   之後這個 handle 不能再傳給任何函式，也不能在 [Listener] 的回呼裡呼叫。
 *   App 的程式一律經過 [SessionHandle] 使用 handle，由它保證這幾點。
 * - handle 傳 0 時所有函式都不做事。
 */
object NativeBridge {
    init {
        System.loadLibrary("tr_ffi")
    }

    /** 只用來觸發上面的 loadLibrary；函式庫不在時會丟 [LinkageError] */
    @JvmStatic
    fun ensureLoaded() = Unit

    // ---- startAndroidSession 的回傳值（Rust 的 start_status）----

    const val START_OK = 0

    /** handle 是 0 */
    const val START_NULL_ARGUMENT = -1

    /** 沒有還沒啟動的工作階段：已經啟動過、啟動失敗過，或已經被 destroy */
    const val START_NOT_PREPARED = -2

    /** answer 不是合法的字串；工作階段還在，可以再試 */
    const val START_BAD_UTF8 = -3

    /** answer 不被接受或 IO 執行緒起不來。這個工作階段已經用掉，要重新 prepareSession */
    const val START_FAILED = -4

    const val START_PANIC = -99

    // ---- Listener.onHostMessage 的 kind（Rust 的 event_kind，只會出現這幾個）----

    /** detail 是游標名稱（CSS 游標名稱，例如 default、text、pointer） */
    const val HOST_CURSOR_SHAPE = 3

    /** 主機的螢幕配置變了；detail 固定是 "display-changed" */
    const val HOST_DISPLAY_CHANGED = 4

    /** Ctrl+Alt+Del 送成功 */
    const val HOST_SAS_OK = 5

    /** Ctrl+Alt+Del 沒送成 */
    const val HOST_SAS_FAIL = 6

    /** 主機有沒有把游標畫進畫面；detail 是 "1" 或 "0" */
    const val HOST_CURSOR_EMBEDDED = 10

    /** 主機的剪貼簿換了文字；detail 是內容 */
    const val HOST_CLIPBOARD_TEXT = 12

    /** 主機的剪貼簿換了，但內容太大或不是純文字：要用 `GET /api/clipboard` 去拿 */
    const val HOST_CLIPBOARD_CHANGED = 13

    /** 別的裝置連上這台主機，這個工作階段馬上會被主機關掉（主機 2.3.0 起） */
    const val HOST_SESSION_REPLACED = 14

    /** 主機上的人開始控制別台，這個工作階段馬上會被主機關掉 */
    const val HOST_DIRECTION_SWITCHED = 15

    /** 主機上複製了檔案；detail 是 JSON 陣列（[HostFiles.parse]），裡面有通行證，不寫紀錄 */
    const val HOST_CLIPBOARD_FILES = 16

    /** [offerSound] 的結果：要送去 `POST /api/sessions/{id}/audio` 的邀請（SDP），回答交給 [acceptSound] */
    const val HOST_SOUND_OFFER = 17

    // ---- Listener.onError 的 kind（Rust 的 decoder_logic::error_kind）----

    /** 引擎錯誤，工作階段已經結束；接著會有 onSessionEnded(END_ENGINE_ERROR) */
    const val ERROR_ENGINE = 1

    /** H.264 解碼器不能用了；工作階段還在跑，但不會再有畫面 */
    const val ERROR_DECODER_H264 = 2

    /** HEVC 解碼器不能用了：App 應該關掉這個工作階段，只用 H.264 重新 offer */
    const val ERROR_DECODER_HEVC = 3

    // ---- Listener.onSessionEnded 的 reason ----

    /** 自己這邊關的（destroySession） */
    const val END_LOCAL_SHUTDOWN = 0

    /** 連線沒了：斷線超過寬限時間，或對方關閉。要重連就 destroy 之後重新 prepare */
    const val END_CONNECTION_LOST = 1

    /** 引擎錯誤（錯誤訊息已經先用 onError(ERROR_ENGINE, …) 報過） */
    const val END_ENGINE_ERROR = 2

    /** 從來沒連上：HTTP 通、UDP 一包都沒有，多半被防火牆或 Tailscale 的規則擋住 */
    const val END_NEVER_CONNECTED = 3

    /** [checkAlive] 之後主機沒有動靜。可以馬上重連 */
    const val END_NO_ANSWER = 4

    // ---- setModifiers 的位元 ----

    const val MOD_SHIFT = 1
    const val MOD_CTRL = 2
    const val MOD_ALT = 4
    const val MOD_META = 8
    const val MOD_CAPS_LOCK = 16

    // ---- mouseButton 的按鈕編號 ----

    const val BUTTON_LEFT = 0
    const val BUTTON_MIDDLE = 1
    const val BUTTON_RIGHT = 2
    const val BUTTON_BACK = 3
    const val BUTTON_FORWARD = 4

    // ---- magnify 的階段 ----

    const val MAGNIFY_BEGIN = 0
    const val MAGNIFY_CHANGE = 1
    const val MAGNIFY_END = 2

    /**
     * 工作階段的回呼。全部在函式庫自己的執行緒上被呼叫（網路一條、畫面輸出一條）：
     * 不能在裡面等東西、不能碰 View，也不能呼叫 [destroySession]。
     *
     * Rust 用方法名稱加 JNI 簽名來找這些方法，括號裡是它要的簽名。
     * 名稱或參數型別不一樣時呼叫會找不到方法，錯誤被 Rust 吃掉，只留一行例外紀錄。
     * 這個介面在位元組碼裡的名字必須是 `com.taildesk.mobile.NativeBridge$Listener`
     * （startAndroidSession 的 JNI 長名稱裡寫死了），所以不能搬出 NativeBridge，也不能被混淆改名。
     */
    interface Listener {
        /** `(Z)V`：true 連上了或在寬限時間內恢復；false ICE 回報斷線（可能自己恢復，工作階段還在） */
        fun onConnectionState(connected: Boolean)

        /** `(ILjava/lang/String;)V`：kind 是 HOST_* */
        fun onHostMessage(kind: Int, detail: String)

        /** `(ILjava/lang/String;)V`：kind 是 ERROR_*（1、2、3） */
        fun onError(kind: Int, message: String)

        /** `(I)V`：reason 是 END_*（0 到 4）。之後這個工作階段不會再有回呼 */
        fun onSessionEnded(reason: Int)

        /** `(II)V`：畫面大小，第一次和每次改變時 */
        fun onVideoSize(width: Int, height: Int)

        /** `(I)V`：有 count 個字元送不出去（主機是 Linux，字元對不到按鍵） */
        fun onTextNotSent(count: Int)

        /**
         * `(IIIII)V`：大約每秒一次。依序是和主機來回的毫秒數、每秒畫面數、影像每秒千位元、
         * 掉包的千分比、每張畫面解碼時間的中位數（十分之一毫秒）。還沒量到的是 -1
         */
        fun onStats(roundTripMs: Int, framesPerSecond: Int, kilobitsPerSecond: Int, lossPermille: Int, decodeTenthsMs: Int)

        /**
         * `(IIIIILjava/lang/String;)V`：跟在 [onStats] 後面，整個工作階段的累計：交給解碼器、顯示、跳過、
         * 還在解碼器裡的畫面（畫面靜止時要是 0）、要了幾次關鍵幀，最後是解碼器的名稱
         */
        fun onDecoderStats(queued: Int, shown: Int, skipped: Int, held: Int, keyframeRequests: Int, decoder: String)

        /** `([B)V`：主機的聲音，一個 Opus 封包。只有 [prepareSession] 要了聲音才會來，每秒大約 50 次 */
        fun onSound(opus: ByteArray)
    }

    /** 本機網路介面的 JSON 陣列；建不出字串時是 null */
    @JvmStatic
    external fun probeInterfacesJson(): String?

    /**
     * 綁 UDP、建立 offer。回傳 `"<handle>|<offer SDP>"`。
     *
     * handle 是指標值印成**無號**十進位：Android 11 之後的堆積指標最高位元組帶標記，
     * 數值會超過 `Long.MAX_VALUE`，要用 `toULong().toLong()` 讀，不能用 `toLong()`。
     * handle 是 0 代表失敗（沒有可用的網路介面，或建不出工作階段），這時 SDP 是空的。
     * 回 null 代表原生那邊建不出這個回傳字串；已經建好的工作階段會在原生那一側先收掉，沒有 handle 要 destroy。
     *
     * @param requireTs 只用 Tailscale 介面的位址（Serve 模式）
     * @param explicitBind true 綁在選到的介面位址上；false 綁萬用位址、由系統選路
     * @param hintIp 平台查到的本機位址，補進候選位址；沒有就傳 null 或空字串
     * @param hevcLevel HEVC 的 level_id（93、120、123、150、153、156…）；0 代表只用 H.264。
     *   不在有效清單裡的值（包括負數和超過 255 的數）也當成 0
     * @param sound 邀請裡要不要主機的聲音；要了才會有 [Listener.onSound]
     */
    @JvmStatic
    external fun prepareSession(
        requireTs: Boolean, explicitBind: Boolean, hintIp: String?, hevcLevel: Int, sound: Boolean
    ): String?

    /** surface 傳 null 代表 Surface 沒了：解碼器會被放掉，下次接上之後從關鍵幀重新開始 */
    @JvmStatic
    external fun attachSurface(handle: Long, surface: Surface?)

    /** App 在 offer 裡要求的畫面大小。只在 SPS 讀不出大小時拿來設定解碼器 */
    @JvmStatic
    external fun setRequestedViewport(handle: Long, width: Int, height: Int)

    /** 沒有 Listener 的舊宣告，Rust 還有匯出（JNI 長名稱 `startAndroidSession__JLjava_lang_String_2`）。回傳 START_* */
    @JvmStatic
    external fun startAndroidSession(handle: Long, answerSdp: String): Int

    /** 用主機回的 answer 啟動工作階段。回傳 START_*；listener 傳 null 等於沒有回呼 */
    @JvmStatic
    external fun startAndroidSession(handle: Long, answerSdp: String, listener: Listener?): Int

    /** x、y 是相對於影像畫面的比例（0 到 1），不是相對於 View */
    @JvmStatic
    external fun pointerMove(handle: Long, x: Float, y: Float)

    /** btn 是 BUTTON_*（0 到 4）；超出範圍的編號會被略過 */
    @JvmStatic
    external fun mouseButton(handle: Long, down: Boolean, btn: Int, x: Float, y: Float)

    /** 舊宣告，Rust 還有匯出（`wheel__JFF`）：單位固定是像素 */
    @JvmStatic
    external fun wheel(handle: Long, dx: Float, dy: Float)

    /** dy 正值是內容往下捲、dx 正值是往右；pixelUnits 是 false 時單位是「行」 */
    @JvmStatic
    external fun wheel(handle: Long, dx: Float, dy: Float, pixelUnits: Boolean)

    /** code 是 W3C KeyboardEvent.code，例如 "KeyA"、"Enter"、"Backspace" */
    @JvmStatic
    external fun sendKey(handle: Long, down: Boolean, repeat: Boolean, code: String)

    /** 雙指捏合，位置是目前的游標。phase 是 MAGNIFY_*；amount 是這一步放大多少（0.1 是一成，負的是縮小） */
    @JvmStatic
    external fun magnify(handle: Long, phase: Int, amount: Float)

    /** 放開所有還按著的滑鼠鍵和按鍵，修飾鍵歸零；工作階段照常 */
    @JvmStatic
    external fun releaseHeld(handle: Long)

    /** App 回到前景：主機 1.2 秒內沒有動靜就用 [Listener.onSessionEnded]（END_NO_ANSWER）結束 */
    @JvmStatic
    external fun checkAlive(handle: Long)

    /** mods 是 MOD_* 的組合，只取低 8 位元 */
    @JvmStatic
    external fun setModifiers(handle: Long, mods: Int)

    @JvmStatic
    external fun requestKeyframe(handle: Long)

    /**
     * 送出已經確定的文字。送法由 [setTextInputMode] 決定；沒設定過依主機平台
     * （Linux 一個字元一組按鍵、其他整段文字）。按鍵模式對不到按鍵的字元
     * 不會送出，數量用 [Listener.onTextNotSent] 回報。
     * 字串裡不能有 U+0000，有的話整段不送。
     */
    @JvmStatic
    external fun sendText(handle: Long, text: String)

    /** platform 是 `/api/status` 的 `platform`（"macos"、"windows"、"linux"）；null 或不認得的當成不知道。啟動前後都可以呼叫 */
    @JvmStatic
    external fun setHostPlatform(handle: Long, platform: String?)

    /**
     * 文字輸入模式：0 文字（整段送）、1 按鍵（一個字元一組按鍵，給不接受文字注入的
     * 欄位用，例如 macOS 鎖定畫面的密碼欄）。啟動前後都可以呼叫；選過之後以選擇為準，
     * 之後 [setHostPlatform] 不會把它重置。其他值當成沒設定。
     */
    @JvmStatic
    external fun setTextInputMode(handle: Long, mode: Int)

    /** 要主機送 Ctrl+Alt+Del（只有 Windows 主機支援），結果用 HOST_SAS_OK／HOST_SAS_FAIL 回報 */
    @JvmStatic
    external fun sendSas(handle: Long)

    /**
     * 連線中途才要主機的聲音，不用重連。邀請從 [Listener.onHostMessage]（[HOST_SOUND_OFFER]）回來；
     * 還沒連上會等連上再做，已經有聲音就什麼都不做。
     */
    @JvmStatic
    external fun offerSound(handle: Long)

    /** 主機對那份邀請的回答（SDP）。讀不懂的話當成沒開成，工作階段照常 */
    @JvmStatic
    external fun acceptSound(handle: Long, answerSdp: String)

    /** 第 attempt 次重連（從 0 算）之前要等幾毫秒；負數代表不要再試 */
    @JvmStatic
    external fun reconnectDelayMs(attempt: Int, isDirectMode: Boolean): Long

    /** 畫面等比例放進 View 之後佔的矩形 `[x, y, width, height]`（View 座標）；參數不合理回 null */
    @JvmStatic
    external fun videoRectInView(videoW: Int, videoH: Int, viewW: Float, viewH: Float): FloatArray?

    /** View 上的一點換成畫面比例座標 `[xNorm, yNorm, inside]`，inside 是 1（在畫面上）或 0（在黑邊上）；參數不合理回 null */
    @JvmStatic
    external fun viewPointToVideo(
        videoW: Int,
        videoH: Int,
        viewW: Float,
        viewH: Float,
        viewX: Float,
        viewY: Float
    ): FloatArray?

    /** 關閉工作階段、等 IO 執行緒結束，然後釋放 handle。只能經過 [SessionHandle.destroy] 呼叫 */
    @JvmStatic
    external fun destroySession(handle: Long)
}
