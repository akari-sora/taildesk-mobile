package com.taildesk.mobile

import org.json.JSONArray
import org.json.JSONObject
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.net.URLEncoder

/**
 * 主機回了 200 以外的狀態碼。呼叫端看 [status] 決定怎麼辦：401 回到輸入 token，
 * 其他 4xx 不自動重試，5xx 可以退避後再試。訊息裡只有路徑和狀態碼，沒有網址、token 或回應內文；
 * [detail] 是主機給人看的說明（回應的 `error`），只拿來顯示，不寫紀錄。
 */
class HttpStatusException(val path: String, val status: Int, val detail: String = "") :
    IllegalStateException("$path HTTP $status")

/** /api/wake 失敗種類：403 Direct 路徑、400 MAC 格式、200 但 ok:false、其他 */
enum class WakeErrorKind { FORBIDDEN, BAD_MAC, REJECTED, OTHER }

class WakeException(val kind: WakeErrorKind) :
    IllegalStateException("wake failed: $kind")

/** 手機上的來源讀不出來，或讀出來的長度跟說好的不一樣 */
class UnreadableException(message: String) : IOException(message)

/** 收到的內容寫不進手機 */
class NotSavedException(val noSpace: Boolean) : IOException("not saved")

/**
 * 一次檔案傳輸的連線：別的執行緒用 [cut] 切斷它。讀寫檔案內容沒有逾時，
 * 網路斷了會一直等下去，所以由 [TransferCenter] 看 [isStalled] 決定要不要切。
 */
class TransferCall {
    @Volatile
    private var connection: HttpURLConnection? = null

    /** 被 [cut] 過：之後的錯誤是我們自己造成的 */
    @Volatile
    var isCut = false
        private set

    /** 最近一次有資料動的時間（System.nanoTime） */
    @Volatile
    private var lastMove = System.nanoTime()

    /** 內容全部交給系統了，在等主機回答 */
    @Volatile
    private var allHandedOver = false

    /**
     * 太久沒有動靜，可以當成連線死了。送完之後要等久一點：「送完」只是交給系統的緩衝區，
     * 裡面可以有好幾 MB，慢的網路要好幾分鐘才真的送到電腦，這段時間這裡看不到進度。
     * 還沒有連線時不算：那時是在認證（自己有逾時），或在等雲端硬碟把檔案拿來。
     */
    fun isStalled(now: Long = System.nanoTime()): Boolean = connection != null &&
        now - lastMove > if (allHandedOver) TailRemoteApiClient.UPLOAD_ANSWER_TIMEOUT_MS * 1_000_000L else SILENCE_NS

    internal fun handedOver() {
        moved()
        allHandedOver = true
    }

    @Synchronized
    internal fun use(conn: HttpURLConnection) {
        checkNotCut()
        moved()
        connection = conn
    }

    /** 還沒連上之前 disconnect 沒有作用，所以動手之前都要自己看一次 */
    internal fun checkNotCut() {
        if (isCut) throw IOException("cancelled")
    }

    internal fun moved() {
        lastMove = System.nanoTime()
    }

    /** 會碰網路，不要在主執行緒呼叫 */
    @Synchronized
    fun cut() {
        isCut = true
        connection?.disconnect()
    }

    private companion object {
        const val SILENCE_NS = 30_000_000_000L
    }
}

class TailRemoteApiClient(rawUrl: String) {
    internal companion object {
        /** 主機的說明最多顯示幾個字 */
        private const val MAX_ERROR_LENGTH = 200
        private const val CHANGE_TIMEOUT_MS = 10_000

        /** 主機自己的上限是 2 MB 的文字；多留一點給 JSON 的跳脫字元 */
        private const val MAX_CLIPBOARD_JSON = 4 * 1024 * 1024
        private const val COPY_BUFFER = 64 * 1024

        /** 檔案送完之後最多等主機多久才回答，見 [TransferCall.isStalled] */
        const val UPLOAD_ANSWER_TIMEOUT_MS = 300_000
        private const val DOWNLOAD_ANSWER_TIMEOUT_MS = 30_000
    }

    val originHeader: String
    val baseUrl: String
    val isTailscaleServe: Boolean
    private val extractedToken: String?

    /**
     * Auth cookie 只存在這個 client 裡、自己帶自己收。
     * 絕對不用全域 CookieHandler：平行探測建一堆 client 會把 session 的
     * cookie jar 換掉（連線中途 401），探測也可能帶上等同 token 的 cookie。
     * 探測 client 是新建的、cookie 是空的，所以探測不帶任何認證。
     */
    private val cookies = LinkedHashMap<String, String>()

    init {
        val uri = URI(rawUrl.trim())
        val scheme = (uri.scheme ?: "http").lowercase()
        val host = (uri.host ?: throw IllegalArgumentException("Missing host")).lowercase()
        val portPart = if (uri.port != -1) ":${uri.port}" else ""
        originHeader = "$scheme://$host$portPart"
        baseUrl = originHeader
        isTailscaleServe = scheme == "https"
        extractedToken = Discovery.extractToken(rawUrl)
    }

    data class HostStatus(
        val platform: String,
        /** 主機自己報的名稱（`/api/status` 的 name）；沒報是空字串 */
        val hostName: String,
        /** 主機的全部螢幕，順序照主機回的；清理規則在 [Displays.parse] */
        val displays: List<HostDisplay>,
        val supportsHevc: Boolean,
        val hostVersion: String,
        val access: SessionLogic.Companion.Access,
        /** 主機上現在的工作階段，用來看是不是被別的裝置接手了 */
        val sessionIds: List<String> = emptyList(),
        /** 主機自己的 Serve 網址，裝置發現用它學 tailnet suffix；沒有是空字串 */
        val statusUrl: String = "",
        /** 主機自己的 LAN 介面（Tailnet 路徑才有），WoL 記 MAC 用 */
        val lan: List<Discovery.LanInterface> = emptyList(),
        /** 同 LAN 的離線可喚醒裝置（Tailnet 路徑才有） */
        val wakeablePeers: List<Discovery.WakeablePeer> = emptyList()
    ) {
        /** 沒選過螢幕時的預設：主螢幕，沒有標主螢幕就第一台 */
        val primaryDisplayId: String
            get() = Displays.choose(displays, null)?.id ?: ""
    }

    internal fun openWithOrigin(path: String, method: String, sendCookies: Boolean = true): HttpURLConnection {
        val conn = (URL("$baseUrl$path").openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 5_000
            readTimeout = 5_000
            // 不跟著轉址走：主機的 API 不會轉址，跟著走只會把 Origin 和請求內文送到別的地方
            instanceFollowRedirects = false
            // 關鍵：每個請求皆附帶小寫 Origin，防止 macOS / Windows 回 403
            setRequestProperty("Origin", originHeader)
            synchronized(cookies) {
                if (sendCookies && cookies.isNotEmpty()) {
                    setRequestProperty(
                        "Cookie",
                        cookies.entries.joinToString("; ") { "${it.key}=${it.value}" }
                    )
                }
            }
            if (method == "POST") {
                setRequestProperty("Content-Type", "application/json")
                doOutput = true
            }
        }
        return conn
    }

    /** 主機拒絕時會用 JSON 的 error 說原因（例如「另一個檢視端正在使用」），帶回去給使用者看 */
    private fun refused(path: String, status: Int, conn: HttpURLConnection): HttpStatusException {
        val detail = runCatching {
            JSONObject(conn.errorStream.bufferedReader().use { it.readText() }).optString("error")
        }.getOrDefault("")
        return HttpStatusException(
            path, status, detail.map { if (it.isISOControl()) ' ' else it }.joinToString("").trim().take(MAX_ERROR_LENGTH)
        )
    }

    /** 收下回應的 Set-Cookie（只取 name=value，屬性不管）；值等同 token，不寫 log */
    private fun collectCookies(conn: HttpURLConnection) {
        val headers = conn.headerFields ?: return
        for ((name, values) in headers) {
            if (name == null || !name.equals("Set-Cookie", ignoreCase = true)) continue
            for (value in values) {
                val pair = value.substringBefore(';').trim()
                val eq = pair.indexOf('=')
                if (eq > 0) {
                    synchronized(cookies) {
                        cookies[pair.substring(0, eq).trim()] = pair.substring(eq + 1).trim()
                    }
                }
            }
        }
    }

    /** TailRemote 2.6+ Direct：/api/auth 依 method 分派，先問 /api/auth-info。
     *  有 methods 就送 {"method":"code","code":...}；舊 host 無此端點，fallback 舊 body。 */
    private fun authBody(savedToken: String): JSONObject {
        val methods = runCatching {
            val conn = openWithOrigin("/api/auth-info", "GET")
            try {
                if (conn.responseCode != 200) return@runCatching null
                collectCookies(conn)
                JSONObject(conn.inputStream.bufferedReader().use { it.readText() }).optJSONArray("methods")
            } finally { conn.disconnect() }
        }.getOrNull()
        val hasMethods = methods != null && methods.length() > 0
        return if (hasMethods) JSONObject().put("method", "code").put("code", savedToken)
               else JSONObject().put("token", savedToken)
    }

    fun authenticateIfNeeded(savedToken: String? = extractedToken) {
        if (isTailscaleServe || savedToken.isNullOrBlank()) return
        val conn = openWithOrigin("/api/auth", "POST")
        try {
            val body = authBody(savedToken).toString()
            conn.outputStream.use { it.write(body.toByteArray()) }
            // 成功與否只看 200，不解析內文；Set-Cookie 自己收下，之後這個 client 的請求自己帶回去
            val code = conn.responseCode
            collectCookies(conn)
            if (code != 200) throw refused("/api/auth", code, conn)
        } finally {
            conn.disconnect()
        }
    }

    fun fetchStatus(): HostStatus {
        val conn = openWithOrigin("/api/status", "GET")
        val json = try {
            val code = conn.responseCode
            collectCookies(conn)
            if (code != 200) throw refused("/api/status", code, conn)
            JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
        } finally {
            conn.disconnect()
        }

        // 螢幕清單：這裡只把 JSON 欄位讀出來，清理和挑選在 Displays（測得到的地方）。
        // 欄位缺了或型別不對就用預設值，不要因為一台螢幕的欄位壞掉整次連線失敗。
        val rawDisplays = ArrayList<Displays.Raw>()
        val displaysJson = json.optJSONArray("displays")
        if (displaysJson != null) {
            for (i in 0 until displaysJson.length()) {
                val d = displaysJson.optJSONObject(i) ?: continue
                rawDisplays += Displays.Raw(
                    id = d.optString("id").takeIf { it.isNotEmpty() },
                    name = d.optString("name").takeIf { it.isNotEmpty() },
                    width = d.optInt("width", 0),
                    height = d.optInt("height", 0),
                    primary = d.optBoolean("primary", false),
                    isVirtual = d.optBoolean("isVirtual", false),
                    pixelWidth = d.optInt("pixelWidth", 0),
                    pixelHeight = d.optInt("pixelHeight", 0),
                    refreshRate = d.optDouble("refreshRate", 0.0)
                )
            }
        }
        val codecs = json.optJSONArray("codecs")
        var hevc = false
        if (codecs != null) {
            for (i in 0 until codecs.length()) {
                if (codecs.getString(i).equals("H265", true)) hevc = true
            }
        }
        val rec = json.optBoolean("screenRecording", true)
        val acc = json.optBoolean("accessibility", true)
        val ver = json.optJSONObject("update")?.optString("current") ?: ""
        val platform = json.optString("platform", "unknown")
        val sessions = json.optJSONArray("sessions")
        val sessionIds = (0 until (sessions?.length() ?: 0)).mapNotNull { i ->
            sessions?.optJSONObject(i)?.optString("id")?.takeIf { it.isNotEmpty() }
        }
        return HostStatus(
            platform = platform,
            hostName = json.optString("name", "").trim(),
            displays = Displays.parse(rawDisplays),
            supportsHevc = hevc,
            hostVersion = ver,
            access = SessionLogic.access(platform, screenRecording = rec, accessibility = acc),
            sessionIds = sessionIds,
            statusUrl = json.optString("url", "").trim(),
            lan = parseLan(json.optJSONArray("lan")),
            wakeablePeers = parseWakeablePeers(json.optJSONArray("wakeablePeers"))
        )
    }

    /**
     * 裝置發現探測：`GET /api/device`，不帶 token、不認證。
     * Tailnet 路徑靠來源 peer 身分放行；Direct 路徑回 401，
     * 那表示主機在但需要配對。量的是這次請求的往返時間。
     * 連不到或不是 TailRemote 就回 offline，不丟例外給清單 UI。
     */
    fun probeDevice(): Discovery.ProbeResult {
        val started = System.nanoTime()
        fun elapsedMs() = (System.nanoTime() - started) / 1_000_000
        val conn = openWithOrigin("/api/device", "GET", sendCookies = false)
        conn.connectTimeout = 3_000
        conn.readTimeout = 3_000
        return try {
            when (val code = conn.responseCode) {
                200 -> {
                    val json = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
                    if (!Discovery.isTailRemoteDevice(json.optString("service"))) {
                        Discovery.ProbeResult(online = false)
                    } else {
                        Discovery.ProbeResult(
                            online = true,
                            latencyMs = elapsedMs(),
                            viewing = json.optBoolean("viewing", false),
                            deviceName = json.optString("name").trim(),
                            deviceType = json.optString("deviceType").trim(),
                            lan = parseLan(json.optJSONArray("lan"))
                        )
                    }
                }
                401, 403 -> Discovery.ProbeResult(online = true, latencyMs = elapsedMs(), needsPairing = true)
                else -> Discovery.ProbeResult(online = false)
            }
        } catch (e: Exception) {
            Discovery.ProbeResult(online = false)
        } finally {
            conn.disconnect()
        }
    }

    private fun parseLan(array: org.json.JSONArray?): List<Discovery.LanInterface> {
        if (array == null) return emptyList()
        val out = ArrayList<Discovery.LanInterface>()
        for (i in 0 until array.length()) {
            val row = array.optJSONObject(i) ?: continue
            out += Discovery.LanInterface(
                mac = row.optString("mac").trim(),
                ip = row.optString("ip").trim(),
                broadcast = row.optString("broadcast").trim(),
                subnet = row.optString("subnet").trim()
            )
        }
        return out
    }

    private fun parseWakeablePeers(array: org.json.JSONArray?): List<Discovery.WakeablePeer> {
        if (array == null) return emptyList()
        val out = ArrayList<Discovery.WakeablePeer>()
        for (i in 0 until array.length()) {
            val row = array.optJSONObject(i) ?: continue
            out += Discovery.WakeablePeer(
                name = row.optString("name").trim(),
                mac = row.optString("mac").trim(),
                broadcast = row.optString("broadcast").trim(),
                subnet = row.optString("subnet").trim()
            )
        }
        return out
    }

    /**
     * Wake-on-LAN：請這台（在線的）host 送 magic packet。
     * 上游 `POST /api/wake {mac, broadcast?}` 回 `{ok, mac, via, relayed}`；
     * Direct 路徑回 403（Tailnet access required）。回 via 名稱。
     */
    fun wake(mac: String, broadcast: String?): String {
        val payload = JSONObject().put("mac", mac)
        if (!broadcast.isNullOrBlank()) payload.put("broadcast", broadcast)
        val conn = openWithOrigin("/api/wake", "POST")
        try {
            conn.outputStream.use { it.write(payload.toString().toByteArray()) }
            when (val code = conn.responseCode) {
                200 -> {
                    val json = JSONObject(
                        conn.inputStream.bufferedReader().use { it.readText() }
                    )
                    val ok = if (json.has("ok")) json.optBoolean("ok") else null
                    return Discovery.wakeSentVia(ok, json.optString("via"))
                        ?: throw WakeException(WakeErrorKind.REJECTED)
                }
                403 -> throw WakeException(WakeErrorKind.FORBIDDEN)
                400 -> throw WakeException(WakeErrorKind.BAD_MAC)
                else -> throw WakeException(WakeErrorKind.OTHER)
            }
        } finally {
            conn.disconnect()
        }
    }

    /**
     * 主機剪貼簿的文字；裡面不是文字、或長到不合理時回空字串。
     * 內容可能是密碼：只在 https 上呼叫（[SessionLogic] 決定），不寫紀錄。
     */
    fun fetchClipboard(): String {
        val conn = openWithOrigin("/api/clipboard", "GET")
        try {
            val code = conn.responseCode
            if (code != 200) throw refused("/api/clipboard", code, conn)
            val out = StringBuilder()
            conn.inputStream.bufferedReader().use { reader ->
                val buffer = CharArray(8192)
                while (true) {
                    val count = reader.read(buffer)
                    if (count < 0) break
                    out.append(buffer, 0, count)
                    if (out.length > MAX_CLIPBOARD_JSON) return ""
                }
            }
            return JSONObject(out.toString()).optString("text")
        } finally {
            conn.disconnect()
        }
    }

    fun sendOffer(
        sdp: String,
        params: StreamParams,
        hevcLevel: Int,
        clientId: String = "",
        sound: Boolean = false
    ): Pair<String, String> {
        val payload = JSONObject().apply {
            put("sdp", sdp)
            put("displayID", params.displayId)
            put("fps", params.fps)
            put("audio", sound)
            put("showCursor", false)
            put("maxBitrateMbps", params.maxBitrateMbps)
            // v2.3.0 起的穩定裝置 ID；舊主機忽略未知欄位
            if (ClientId.isValid(clientId)) put("clientId", clientId)
            put("maxWidth", params.size.width)
            put("maxHeight", params.size.height)
            if (hevcLevel > 0) {
                put("preferredCodec", "H265")
                put("hevcLevel", hevcLevel)
            } else {
                put("codec", "H264")
            }
        }
        val conn = openWithOrigin("/api/offer", "POST")
        val ans = try {
            conn.outputStream.use { it.write(payload.toString().toByteArray()) }
            val code = conn.responseCode
            collectCookies(conn)
            if (code != 200) throw refused("/api/offer", code, conn)
            JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
        } finally {
            conn.disconnect()
        }
        return ans.getString("sessionID") to ans.getString("sdp")
    }

    /**
     * 不重連就換螢幕（[StreamChange.DISPLAY]）或只換幀率和碼率（[StreamChange.STREAM]）。
     * 主機要等擷取和編碼都換好才回，所以等久一點。
     */
    fun changeStream(sessionId: String, change: StreamChange, params: StreamParams) {
        val switchesDisplay = change == StreamChange.DISPLAY
        val payload = JSONObject().apply {
            if (switchesDisplay) put("displayId", params.displayId)
            put("fps", params.fps)
            put("maxBitrateMbps", params.maxBitrateMbps)
            // 沒有這個，主機會忽略碼率
            put("updateBitrate", true)
            put("showCursor", false)
        }
        val path = "/api/sessions/$sessionId/${if (switchesDisplay) "display" else "stream"}"
        val conn = openWithOrigin(path, "POST")
        conn.readTimeout = CHANGE_TIMEOUT_MS
        try {
            conn.outputStream.use { it.write(payload.toString().toByteArray()) }
            val code = conn.responseCode
            collectCookies(conn)
            if (code != 200) throw refused("/api/sessions/…", code, conn)
        } finally {
            conn.disconnect()
        }
    }

    /** 連線中途要主機的聲音：送新的邀請，回主機的回答（都是 SDP）。整條連線照舊，畫面不中斷 */
    fun enableSound(sessionId: String, offerSdp: String): String {
        val conn = openWithOrigin("/api/sessions/$sessionId/audio", "POST")
        conn.readTimeout = CHANGE_TIMEOUT_MS
        try {
            conn.outputStream.use { it.write(JSONObject().put("sdp", offerSdp).toString().toByteArray()) }
            val code = conn.responseCode
            collectCookies(conn)
            if (code != 200) throw refused("/api/sessions/…", code, conn)
            return JSONObject(conn.inputStream.bufferedReader().use { it.readText() }).getString("sdp")
        } finally {
            conn.disconnect()
        }
    }

    /**
     * 主機看到的連線路徑（`GET /api/sessions/{id}/stats` 的 `networkPath`）。主機沒報是 null，
     * Direct 模式一定沒有。連線面板開著時才會呼叫
     */
    fun fetchNetworkPath(sessionId: String): String? {
        val conn = openWithOrigin("/api/sessions/$sessionId/stats", "GET")
        try {
            val code = conn.responseCode
            if (code != 200) throw refused("/api/sessions/stats", code, conn)
            val json = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
            return if (json.isNull("networkPath")) null else json.optString("networkPath")
        } finally {
            conn.disconnect()
        }
    }

    fun deleteSessionBestEffort(sessionId: String) {
        runCatching {
            val conn = openWithOrigin("/api/sessions/$sessionId", "DELETE")
            try {
                conn.responseCode
            } finally {
                conn.disconnect()
            }
        }
    }

    // ---- 檔案 ----

    /**
     * 送一個檔案（`POST /api/files/upload`），回主機上的路徑。[length] 是 -1 代表不知道，用分段傳送。
     * 主機寫到一半斷線會自己刪掉不完整的檔案。[transferId] 相同的算同一批。
     */
    fun upload(
        name: String,
        to: SendTo,
        transferId: String,
        length: Long,
        input: InputStream,
        call: TransferCall,
        onSent: (Long) -> Unit
    ): String {
        val conn = openWithOrigin("/api/files/upload", "POST")
        call.use(conn)
        try {
            conn.readTimeout = UPLOAD_ANSWER_TIMEOUT_MS
            conn.setRequestProperty("Content-Type", "application/octet-stream")
            conn.setRequestProperty("X-Filename", percentEncode(name))
            conn.setRequestProperty("X-Destination", to.id)
            conn.setRequestProperty("X-Transfer-Id", transferId)
            // 不要先整個讀進記憶體再送
            if (length >= 0) conn.setFixedLengthStreamingMode(length) else conn.setChunkedStreamingMode(COPY_BUFFER)
            conn.outputStream.use { copy(input, it, call, onSent, length) }
            call.handedOver()
            val code = conn.responseCode
            if (code != 200) throw refused("/api/files/upload", code, conn)
            val json = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
            return json.optString("path")
        } finally {
            conn.disconnect()
        }
    }

    /** 送到剪貼簿的那一批都到了之後，請主機放上它的剪貼簿 */
    fun putFilesOnClipboard(paths: List<String>) {
        val conn = openWithOrigin("/api/clipboard", "POST")
        try {
            conn.readTimeout = CHANGE_TIMEOUT_MS
            val files = JSONArray()
            for (path in paths) files.put(path)
            conn.outputStream.use { it.write(JSONObject().put("files", files).toString().toByteArray()) }
            val code = conn.responseCode
            if (code != 200) throw refused("/api/clipboard", code, conn)
        } finally {
            conn.disconnect()
        }
    }

    /**
     * 拿主機上複製的一個檔案。主機答應了才呼叫 [open]（參數是長度，不知道是 -1），寫完由呼叫端關。
     * 內容比說好的短就丟例外，不會把半個檔案當成好的。
     */
    fun download(token: String, call: TransferCall, open: (Long) -> OutputStream, onReceived: (Long) -> Unit) {
        val conn = openWithOrigin("/api/files/download?token=${percentEncode(token)}", "GET")
        call.use(conn)
        try {
            conn.readTimeout = DOWNLOAD_ANSWER_TIMEOUT_MS
            // 不要讓系統自己加 gzip：那樣長度就不知道了
            conn.setRequestProperty("Accept-Encoding", "identity")
            val code = conn.responseCode
            if (code != 200) throw refused("/api/files/download", code, conn)
            val length = conn.contentLengthLong
            val received = open(length).use { out -> conn.inputStream.use { copy(it, out, call, onReceived) } }
            if (length >= 0 && received != length) throw EOFException("download cut short")
        } finally {
            conn.disconnect()
        }
    }

    /** [expected] 不是 -1 時，來源的長度一定要剛好：送到一半檔案被改過，就不能當成送好了 */
    private fun copy(
        from: InputStream, to: OutputStream, call: TransferCall, onMoved: (Long) -> Unit, expected: Long = -1
    ): Long {
        val buffer = ByteArray(COPY_BUFFER)
        var total = 0L
        while (true) {
            call.checkNotCut()
            val count = from.read(buffer)
            if (expected >= 0 && (if (count < 0) total != expected else total + count > expected)) {
                throw UnreadableException("length changed")
            }
            if (count < 0) return total
            to.write(buffer, 0, count)
            total += count
            call.moved()
            onMoved(total)
        }
    }

    private fun percentEncode(text: String) = URLEncoder.encode(text, "UTF-8").replace("+", "%20")
}
