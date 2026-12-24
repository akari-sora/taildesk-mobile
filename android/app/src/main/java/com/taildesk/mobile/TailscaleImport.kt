// SPDX-License-Identifier: AGPL-3.0-only

package com.taildesk.mobile

import org.json.JSONException
import java.io.IOException
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorService
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit

/**
 * 從 Tailscale API 匯入：拿憑證換清單 → 探測每台桌機 → 留下確認在跑 TailRemote 的。
 * 只回報找到什麼，要加哪幾台由使用者選。沒有 `android.*` 的匯入，整段流程在 JVM 上測得到。
 */
class TailscaleImport(
    private val stored: Credentials,
    private val pool: ExecutorService,
    private val fetch: (id: String, secret: String) -> List<Discovery.ApiDevice> =
        { id, secret -> TailscaleApiClient.fetchDevices(id, secret) },
    private val probe: (address: String) -> Discovery.ProbeResult = { TailRemoteApiClient(it).probeDevice() },
    private val timeoutMs: Long = 30_000
) {
    /** 存在 [SecureStore] 裡的那組 OAuth 憑證 */
    interface Credentials {
        val id: String?
        val secret: String?
        fun save(id: String, secret: String): Boolean
        fun clear()
    }

    sealed class Outcome {
        /** [skipped] 是清單上沒有回答、或不是 TailRemote 的桌機數；[credentialSaved] 是 false 代表新憑證存不起來 */
        data class Found(val hosts: List<FoundHost>, val skipped: Int, val credentialSaved: Boolean) : Outcome()

        /** 400 或 401：憑證不對。存著的那一組就是被拒絕的這一組時已經清掉，別組不動 */
        data object CredentialRefused : Outcome()

        /** 403：多半是少了 scope。憑證留著，去後台改 scope 就能用 */
        data object ScopeMissing : Outcome()
        data object Failed : Outcome()
    }

    /** 阻塞呼叫，不要在 [pool] 裡跑（探測用的是同一個池子） */
    fun run(id: String, secret: String): Outcome {
        val isStored = id == stored.id && secret == stored.secret
        val devices = try {
            fetch(id, secret)
        } catch (e: TailscaleApiClient.ApiException) {
            return when (e.status) {
                400, 401 -> {
                    if (isStored) stored.clear()
                    Outcome.CredentialRefused
                }
                403 -> Outcome.ScopeMissing
                else -> Outcome.Failed
            }
        } catch (e: IOException) {
            return Outcome.Failed
        } catch (e: JSONException) {
            return Outcome.Failed
        }
        val saved = isStored || stored.save(id, secret)
        val candidates = Discovery.desktopCandidates(devices)
        val answers = try {
            pool.invokeAll(
                candidates.map { device -> Callable { confirm(device) } }, timeoutMs, TimeUnit.MILLISECONDS
            )
        } catch (e: RejectedExecutionException) {
            // App 已經關了，池子不收新工作
            return Outcome.Failed
        }
        val found = answers.mapNotNull { answer -> if (answer.isCancelled) null else answer.get() }
        return Outcome.Found(found, candidates.size - found.size, saved)
    }

    private fun confirm(device: Discovery.ApiDevice): FoundHost? {
        val origin = device.probeOrigin ?: return null
        val result = runCatching { probe(origin) }.getOrNull() ?: return null
        if (!result.online || result.needsPairing) return null
        val wake = Discovery.wakeTarget(result.lan)
        return FoundHost(
            SavedHost(
                device.displayName, origin,
                mac = wake?.mac, broadcast = wake?.broadcast, subnet = wake?.subnet?.ifEmpty { null }
            ),
            online = true
        )
    }
}
