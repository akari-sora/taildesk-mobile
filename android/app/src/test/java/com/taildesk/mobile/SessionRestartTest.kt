package com.taildesk.mobile

import com.taildesk.mobile.SessionLogic.Action
import com.taildesk.mobile.SessionLogic.Event
import com.taildesk.mobile.SessionLogic.Failure
import com.taildesk.mobile.SessionLogic.Phase
import com.taildesk.mobile.SessionLogic.Status
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 使用者要求重連（切螢幕、改串流模式）的 [SessionLogic] 測試。
 * 協定沒有熱切換，所以重連就是收掉目前的工作階段、重新 offer。
 */
class SessionRestartTest {
    private fun logic() = SessionLogic(isDirectMode = false) { attempt, _ -> (attempt + 1) * 100L }

    private fun SessionLogic.connected(): SessionLogic {
        handle(Event.Connect)
        handle(Event.AttemptSucceeded(1, true))
        handle(Event.ConnectionState(1, true))
        return this
    }

    @Test
    fun restartWhileRunningTearsDownAndOffersAgain() {
        val logic = logic().connected()
        assertEquals(
            listOf(
                Action.TearDown(1),
                Action.Report(Status.Connecting),
                Action.StartAttempt(2, authenticate = false, allowHevc = true)
            ),
            logic.handle(Event.ReconnectRequested)
        )
        assertEquals(Phase.CONNECTING, logic.phase)
    }

    @Test
    fun restartFailureKeepsRetryingLikeAReconnect() {
        val logic = logic().connected()
        logic.handle(Event.ReconnectRequested)
        // 切螢幕後第一次嘗試遇到網路問題：照重連規則退避再試，不結束工作階段
        assertEquals(
            listOf(
                Action.TearDown(2),
                Action.ScheduleReconnect(1, 100L),
                Action.Report(Status.Reconnecting(1, 100L))
            ),
            logic.handle(Event.AttemptFailed(2, Failure.Network))
        )
        assertEquals(Phase.WAITING_TO_RECONNECT, logic.phase)
    }

    @Test
    fun restartWhileWaitingCancelsTheTimerAndStartsNow() {
        val logic = logic().connected()
        logic.handle(Event.SessionEnded(1, NativeBridge.END_CONNECTION_LOST))
        assertEquals(Phase.WAITING_TO_RECONNECT, logic.phase)
        assertEquals(
            listOf(
                Action.CancelReconnect,
                Action.Report(Status.Connecting),
                Action.StartAttempt(2, authenticate = false, allowHevc = true)
            ),
            logic.handle(Event.ReconnectRequested)
        )
    }

    @Test
    fun restartWhileConnectingRunsAfterTheAttemptSucceeds() {
        val logic = logic()
        logic.handle(Event.Connect)
        assertEquals(emptyList<Action>(), logic.handle(Event.ReconnectRequested))
        assertEquals(
            listOf(
                Action.TearDown(1),
                Action.Report(Status.Connecting),
                Action.StartAttempt(2, authenticate = false, allowHevc = true)
            ),
            logic.handle(Event.AttemptSucceeded(1, true))
        )
    }

    @Test
    fun restartWhileConnectingIsDroppedWhenTheAttemptFails() {
        val logic = logic()
        logic.handle(Event.Connect)
        logic.handle(Event.ReconnectRequested)
        // 第一次連線失敗照原本規則結束，不會因為要求過重連就多試一次
        val actions = logic.handle(Event.AttemptFailed(1, Failure.Network))
        assertEquals(Phase.ENDED, logic.phase)
        assertEquals(Action.TearDown(1), actions.first())
    }

    @Test
    fun restartBeforeConnectOrAfterEndIsIgnored() {
        val logic = logic()
        assertEquals(emptyList<Action>(), logic.handle(Event.ReconnectRequested))
        logic.handle(Event.Connect)
        logic.handle(Event.Stop)
        assertEquals(emptyList<Action>(), logic.handle(Event.ReconnectRequested))
    }
}
