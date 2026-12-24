// SPDX-License-Identifier: AGPL-3.0-only

package com.taildesk.mobile

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Tailscale API 唯讀匯入：用使用者在 Admin console 建的 OAuth client
 * （只需要 `devices:core:read` scope）換短期 Bearer token，再列裝置。
 * Secret 和 token 絕對不寫 log、不進錯誤訊息；錯誤只回狀態碼。
 * 這是可選功能，預設關閉，沒有憑證就不會呼叫。
 */
object TailscaleApiClient {

    class ApiException(val status: Int) : IllegalStateException("Tailscale API HTTP $status")

    const val BASE_URL = "https://api.tailscale.com"

    /** 阻塞呼叫，呼叫端放背景執行緒。回傳全部裝置，篩選在 [Discovery]。[baseUrl] 只有測試會換 */
    fun fetchDevices(
        clientId: String, clientSecret: String, baseUrl: String = BASE_URL
    ): List<Discovery.ApiDevice> {
        val token = exchangeToken(clientId, clientSecret, baseUrl)
        val conn = open("$baseUrl/api/v2/tailnet/-/devices", "GET")
        try {
            conn.setRequestProperty("Authorization", "Bearer $token")
            val code = conn.responseCode
            if (code != 200) throw ApiException(code)
            val json = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
            return parseDevices(json)
        } finally {
            conn.disconnect()
        }
    }

    private fun exchangeToken(clientId: String, clientSecret: String, baseUrl: String): String {
        val conn = open("$baseUrl/api/v2/oauth/token", "POST")
        try {
            conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            conn.doOutput = true
            val body = listOf(
                "grant_type" to "client_credentials",
                "client_id" to clientId,
                "client_secret" to clientSecret,
                // 最小權限：就算使用者多勾了別的 scope，token 也只有唯讀
                "scope" to "devices:core:read"
            ).joinToString("&") { (k, v) ->
                URLEncoder.encode(k, "UTF-8") + "=" + URLEncoder.encode(v, "UTF-8")
            }
            conn.outputStream.use { it.write(body.toByteArray()) }
            val code = conn.responseCode
            if (code != 200) throw ApiException(code)
            val json = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
            return json.optString("access_token").takeIf { it.isNotEmpty() }
                ?: throw ApiException(code)
        } finally {
            conn.disconnect()
        }
    }

    /** 解析 devices 回應；欄位缺失用預設，不要一台壞掉整份失敗 */
    fun parseDevices(json: JSONObject): List<Discovery.ApiDevice> {
        val array = json.optJSONArray("devices") ?: return emptyList()
        val out = ArrayList<Discovery.ApiDevice>()
        for (i in 0 until array.length()) {
            val d = array.optJSONObject(i) ?: continue
            out += Discovery.ApiDevice(
                name = d.optString("name"),
                hostname = d.optString("hostname"),
                os = d.optString("os"),
                connectedToControl = d.optBoolean("connectedToControl", false)
            )
        }
        return out
    }

    private fun open(url: String, method: String): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 10_000
            readTimeout = 10_000
            instanceFollowRedirects = false
        }
}
