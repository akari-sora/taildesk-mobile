// SPDX-License-Identifier: AGPL-3.0-only

package com.taildesk.mobile

/** 請在線的電腦代送 Wake-on-LAN 封包 */
object HostWaker {
    sealed class Result {
        /** 封包從 [via] 送出去了；不代表電腦已經醒了 */
        data class Sent(val via: String) : Result()

        /** [kind] 是最後一台的失敗原因 */
        data class Failed(val kind: WakeErrorKind) : Result()
    }

    /**
     * 依 [relays] 的順序試，失敗換下一台。MAC 格式不對（400）換台也沒用，直接停。
     * 阻塞呼叫，放背景執行緒。
     */
    fun send(
        mac: String,
        broadcast: String?,
        relays: List<SavedHost>,
        wake: (relay: String, mac: String, broadcast: String?) -> String =
            { relay, m, b -> TailRemoteApiClient(relay).wake(m, b) }
    ): Result {
        var last = WakeErrorKind.OTHER
        for (relay in relays) {
            last = try {
                return Result.Sent(wake(relay.address, mac, broadcast).ifBlank { relay.name })
            } catch (e: WakeException) {
                e.kind
            } catch (e: Exception) {
                WakeErrorKind.OTHER
            }
            if (last == WakeErrorKind.BAD_MAC) break
        }
        return Result.Failed(last)
    }
}
