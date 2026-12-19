package com.taildesk.mobile

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL

/**
 * 主機回了 200 以外的狀態碼。呼叫端看 [status] 決定怎麼辦：401 回到輸入 token，
 * 其他 4xx 不自動重試，5xx 可以退避後再試。訊息裡只有路徑和狀態碼，沒有網址、token 或回應內文。
 */
class HttpStatusException(val path: String, val status: Int) :
    IllegalStateException("$path HTTP $status")

/** /api/wake 失敗種類：403 Direct 路徑、400 MAC 格式、200 但 ok:false、其他 */
enum class WakeErrorKind { FORBIDDEN, BAD_MAC, REJECTED, OTHER }

class WakeException(val kind: WakeErrorKind) :
    IllegalStateException("wake failed: $kind")

class TailRemoteApiClient(rawUrl: String) {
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
        val permissionsReady: Boolean,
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

    private fun openWithOrigin(path: String, method: String, sendCookies: Boolean = true): HttpURLConnection {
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

    fun authenticateIfNeeded(savedToken: String? = extractedToken) {
        if (isTailscaleServe || savedToken.isNullOrBlank()) return
        val conn = openWithOrigin("/api/auth", "POST")
        try {
            val body = JSONObject().put("token", savedToken).toString()
            conn.outputStream.use { it.write(body.toByteArray()) }
            // 成功與否只看 200，不解析內文；Set-Cookie 自己收下，之後這個 client 的請求自己帶回去
            val code = conn.responseCode
            collectCookies(conn)
            if (code != 200) throw HttpStatusException("/api/auth", code)
        } finally {
            conn.disconnect()
        }
    }

    fun fetchStatus(): HostStatus {
        val conn = openWithOrigin("/api/status", "GET")
        val json = try {
            val code = conn.responseCode
            collectCookies(conn)
            if (code != 200) throw HttpStatusException("/api/status", code)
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
                    isVirtual = d.optBoolean("isVirtual", false)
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
        return HostStatus(
            platform = json.optString("platform", "unknown"),
            hostName = json.optString("name", "").trim(),
            displays = Displays.parse(rawDisplays),
            supportsHevc = hevc,
            hostVersion = ver,
            permissionsReady = rec && acc,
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
                            latencyMs = (System.nanoTime() - started) / 1_000_000,
                            viewing = json.optBoolean("viewing", false),
                            deviceName = json.optString("name").trim(),
                            deviceType = json.optString("deviceType").trim(),
                            lan = parseLan(json.optJSONArray("lan"))
                        )
                    }
                }
                401, 403 -> Discovery.ProbeResult(online = true, needsPairing = true)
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

    fun sendOffer(
        sdp: String,
        displayId: String,
        streamMode: StreamMode,
        hevcLevel: Int,
        maxW: Int,
        maxH: Int,
        clientId: String = ""
    ): Pair<String, String> {
        val payload = JSONObject().apply {
            put("sdp", sdp)
            put("displayID", displayId)
            put("fps", streamMode.fps)
            put("audio", false)
            put("showCursor", false)
            put("maxBitrateMbps", streamMode.maxBitrateMbps)
            // v2.3.0 起的穩定裝置 ID；舊主機忽略未知欄位
            if (ClientId.isValid(clientId)) put("clientId", clientId)
            put("maxWidth", (maxW / 2) * 2)
            put("maxHeight", (maxH / 2) * 2)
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
            if (code != 200) throw HttpStatusException("/api/offer", code)
            JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
        } finally {
            conn.disconnect()
        }
        return ans.getString("sessionID") to ans.getString("sdp")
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
}
