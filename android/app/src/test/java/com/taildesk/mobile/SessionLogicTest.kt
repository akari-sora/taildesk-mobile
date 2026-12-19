package com.taildesk.mobile

import com.taildesk.mobile.SessionLogic.Action
import com.taildesk.mobile.SessionLogic.EndReason
import com.taildesk.mobile.SessionLogic.Event
import com.taildesk.mobile.SessionLogic.Failure
import com.taildesk.mobile.SessionLogic.Notice
import com.taildesk.mobile.SessionLogic.Phase
import com.taildesk.mobile.SessionLogic.Status
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [SessionLogic] 的 JVM 單元測試：不需要裝置、原生函式庫或網路。
 * 重連間隔用測試自己給的函式，不呼叫 NativeBridge。
 */
class SessionLogicTest {
    /** 每次被問到的 (attempt, isDirectMode) */
    private val asked = mutableListOf<Pair<Int, Boolean>>()

    /** 預設的間隔：第 n 次（從 0 算）等 (n + 1) × 100 ms，永遠不放棄 */
    private fun logic(
        isDirectMode: Boolean = false,
        delay: (Int) -> Long = { (it + 1) * 100L }
    ) = SessionLogic(isDirectMode) { attempt, direct ->
        asked += attempt to direct
        delay(attempt)
    }

    /** 連線並讓第一次嘗試成功（編號 1），還沒收到 onConnectionState */
    private fun SessionLogic.started(usesHevc: Boolean = true): SessionLogic {
        handle(Event.Connect)
        handle(Event.AttemptSucceeded(1, usesHevc))
        return this
    }

    private fun SessionLogic.connected(usesHevc: Boolean = true): SessionLogic {
        started(usesHevc)
        handle(Event.ConnectionState(1, true))
        return this
    }

    private fun lost(generation: Int) = Event.SessionEnded(generation, NativeBridge.END_CONNECTION_LOST)

    // ---- 第一次連線 ----

    @Test
    fun connectReportsConnectingAndStartsFirstAttemptWithAuthAndHevc() {
        val logic = logic()
        assertEquals(Phase.IDLE, logic.phase)
        assertEquals(
            listOf(Action.Report(Status.Connecting), Action.StartAttempt(1, authenticate = true, allowHevc = true)),
            logic.handle(Event.Connect)
        )
        assertEquals(Phase.CONNECTING, logic.phase)
    }

    @Test
    fun secondConnectIsIgnored() {
        val logic = logic()
        logic.handle(Event.Connect)
        assertEquals(emptyList<Action>(), logic.handle(Event.Connect))
        logic.handle(Event.AttemptSucceeded(1, true))
        assertEquals(emptyList<Action>(), logic.handle(Event.Connect))
    }

    @Test
    fun attemptSuccessMovesToRunningWithoutActions() {
        val logic = logic()
        logic.handle(Event.Connect)
        assertEquals(emptyList<Action>(), logic.handle(Event.AttemptSucceeded(1, true)))
        assertEquals(Phase.RUNNING, logic.phase)
    }

    @Test
    fun firstAttemptFailureEndsWithoutRetry() {
        val logic = logic()
        logic.handle(Event.Connect)
        assertEquals(
            listOf(Action.TearDown(1), Action.Report(Status.Ended(EndReason.Unreachable))),
            logic.handle(Event.AttemptFailed(1, Failure.Network))
        )
        assertEquals(Phase.ENDED, logic.phase)
        assertTrue("第一次連線失敗不該去問重連間隔", asked.isEmpty())
    }

    @Test
    fun firstAttemptHttp401AsksForToken() {
        val logic = logic()
        logic.handle(Event.Connect)
        assertEquals(
            listOf(Action.TearDown(1), Action.Report(Status.Ended(EndReason.NeedToken))),
            logic.handle(Event.AttemptFailed(1, Failure.Http(401)))
        )
    }

    @Test
    fun firstAttemptServerErrorIsNotRetried() {
        val logic = logic()
        logic.handle(Event.Connect)
        assertEquals(
            listOf(Action.TearDown(1), Action.Report(Status.Ended(EndReason.HostRefused(503)))),
            logic.handle(Event.AttemptFailed(1, Failure.Http(503)))
        )
        assertTrue(asked.isEmpty())
    }

    @Test
    fun resultOfAnotherGenerationIsIgnored() {
        val logic = logic()
        logic.handle(Event.Connect)
        assertEquals(emptyList<Action>(), logic.handle(Event.AttemptSucceeded(2, true)))
        assertEquals(emptyList<Action>(), logic.handle(Event.AttemptFailed(2, Failure.Network)))
        assertEquals(Phase.CONNECTING, logic.phase)
    }

    @Test
    fun sessionEventsBeforeTheAttemptSucceededAreIgnored() {
        val logic = logic()
        logic.handle(Event.Connect)
        assertEquals(emptyList<Action>(), logic.handle(Event.ConnectionState(1, true)))
        assertEquals(emptyList<Action>(), logic.handle(lost(1)))
        assertEquals(Phase.CONNECTING, logic.phase)
    }

    // ---- 連線狀態 ----

    @Test
    fun connectionStateIsReported() {
        val logic = logic().started()
        assertEquals(listOf(Action.Report(Status.Connected)), logic.handle(Event.ConnectionState(1, true)))
        assertEquals(listOf(Action.Report(Status.Unstable)), logic.handle(Event.ConnectionState(1, false)))
        assertEquals(listOf(Action.Report(Status.Connected)), logic.handle(Event.ConnectionState(1, true)))
        assertEquals(Phase.RUNNING, logic.phase)
    }

    // ---- 解碼器錯誤 ----

    @Test
    fun hevcDecoderErrorFallsBackToH264Once() {
        val logic = logic().connected(usesHevc = true)
        assertEquals(
            listOf(
                Action.TearDown(1),
                Action.Tell(Notice.FallingBackToH264),
                Action.Report(Status.Connecting),
                Action.StartAttempt(2, authenticate = false, allowHevc = false)
            ),
            logic.handle(Event.NativeError(1, NativeBridge.ERROR_DECODER_HEVC, "codec died"))
        )
        assertEquals(Phase.CONNECTING, logic.phase)
        assertTrue("退回 H.264 不算重連", asked.isEmpty())
    }

    @Test
    fun secondDecoderErrorAfterFallbackEnds() {
        val logic = logic().connected(usesHevc = true)
        logic.handle(Event.NativeError(1, NativeBridge.ERROR_DECODER_HEVC, "first"))
        logic.handle(Event.AttemptSucceeded(2, false))
        assertEquals(
            listOf(Action.TearDown(2), Action.Report(Status.Ended(EndReason.DecoderFailed("second")))),
            logic.handle(Event.NativeError(2, NativeBridge.ERROR_DECODER_HEVC, "second"))
        )
        assertEquals(Phase.ENDED, logic.phase)
    }

    @Test
    fun fallbackAttemptFailureEndsWithoutRetry() {
        val logic = logic().connected(usesHevc = true)
        logic.handle(Event.NativeError(1, NativeBridge.ERROR_DECODER_HEVC, "first"))
        assertEquals(
            listOf(Action.TearDown(2), Action.Report(Status.Ended(EndReason.Unreachable))),
            logic.handle(Event.AttemptFailed(2, Failure.Network))
        )
    }

    @Test
    fun hevcDecoderErrorOnAnH264SessionEnds() {
        val logic = logic().connected(usesHevc = false)
        assertEquals(
            listOf(Action.TearDown(1), Action.Report(Status.Ended(EndReason.DecoderFailed("odd")))),
            logic.handle(Event.NativeError(1, NativeBridge.ERROR_DECODER_HEVC, "odd"))
        )
    }

    @Test
    fun h264DecoderErrorEnds() {
        val logic = logic().connected(usesHevc = true)
        assertEquals(
            listOf(Action.TearDown(1), Action.Report(Status.Ended(EndReason.DecoderFailed("no codec")))),
            logic.handle(Event.NativeError(1, NativeBridge.ERROR_DECODER_H264, "no codec"))
        )
        assertEquals(Phase.ENDED, logic.phase)
    }

    @Test
    fun h264OnlyIsRememberedAcrossReconnects() {
        val logic = logic().connected(usesHevc = true)
        logic.handle(Event.NativeError(1, NativeBridge.ERROR_DECODER_HEVC, "first"))
        logic.handle(Event.AttemptSucceeded(2, false))
        logic.handle(Event.ConnectionState(2, true))
        logic.handle(lost(2))
        assertEquals(
            listOf(Action.StartAttempt(3, authenticate = false, allowHevc = false)),
            logic.handle(Event.ReconnectTimer(1))
        )
    }

    @Test
    fun hevcFallbackWhileReconnectingKeepsTheReconnectingStatus() {
        val logic = logic().connected(usesHevc = true)
        logic.handle(lost(1))
        logic.handle(Event.ReconnectTimer(1))
        logic.handle(Event.AttemptSucceeded(2, true))
        // 還沒收到 onConnectionState(true)，所以仍然算在重連途中
        assertEquals(
            listOf(
                Action.TearDown(2),
                Action.Tell(Notice.FallingBackToH264),
                Action.StartAttempt(3, authenticate = false, allowHevc = false)
            ),
            logic.handle(Event.NativeError(2, NativeBridge.ERROR_DECODER_HEVC, "codec died"))
        )
    }

    // ---- 引擎錯誤和其他結束原因 ----

    @Test
    fun engineErrorIsReportedWithItsMessageWhenTheSessionEnds() {
        val logic = logic().connected()
        assertEquals(emptyList<Action>(), logic.handle(Event.NativeError(1, NativeBridge.ERROR_ENGINE, "boom")))
        assertEquals(Phase.RUNNING, logic.phase)
        assertEquals(
            listOf(Action.TearDown(1), Action.Report(Status.Ended(EndReason.EngineFailed("boom")))),
            logic.handle(Event.SessionEnded(1, NativeBridge.END_ENGINE_ERROR))
        )
        assertTrue("引擎錯誤不重連", asked.isEmpty())
    }

    @Test
    fun localShutdownWeDidNotAskForEnds() {
        val logic = logic().connected()
        assertEquals(
            listOf(Action.TearDown(1), Action.Report(Status.Ended(EndReason.ClosedUnexpectedly))),
            logic.handle(Event.SessionEnded(1, NativeBridge.END_LOCAL_SHUTDOWN))
        )
    }

    @Test
    fun unknownErrorKindIsIgnored() {
        val logic = logic().connected()
        assertEquals(emptyList<Action>(), logic.handle(Event.NativeError(1, 99, "?")))
        assertEquals(Phase.RUNNING, logic.phase)
    }

    // ---- 重連 ----

    @Test
    fun connectionLostTearsDownAndSchedulesTheFirstReconnect() {
        val logic = logic().connected()
        assertEquals(
            listOf(
                Action.TearDown(1),
                Action.ScheduleReconnect(token = 1, delayMs = 100),
                Action.Report(Status.Reconnecting(attempt = 1, delayMs = 100))
            ),
            logic.handle(lost(1))
        )
        assertEquals(Phase.WAITING_TO_RECONNECT, logic.phase)
        assertEquals(listOf(0 to false), asked)
    }

    @Test
    fun directModeIsPassedToTheDelayFunction() {
        val logic = logic(isDirectMode = true).connected()
        logic.handle(lost(1))
        assertEquals(listOf(0 to true), asked)
    }

    @Test
    fun reconnectTimerStartsAFreshAttemptWithoutAuthAndWithoutConnectingStatus() {
        val logic = logic().connected()
        logic.handle(lost(1))
        assertEquals(
            listOf(Action.StartAttempt(2, authenticate = false, allowHevc = true)),
            logic.handle(Event.ReconnectTimer(1))
        )
        assertEquals(Phase.CONNECTING, logic.phase)
    }

    @Test
    fun failedReconnectAttemptsBackOffWithAGrowingAttemptIndex() {
        val logic = logic().connected()
        logic.handle(lost(1))
        logic.handle(Event.ReconnectTimer(1))
        assertEquals(
            listOf(
                Action.TearDown(2),
                Action.ScheduleReconnect(token = 2, delayMs = 200),
                Action.Report(Status.Reconnecting(attempt = 2, delayMs = 200))
            ),
            logic.handle(Event.AttemptFailed(2, Failure.Network))
        )
        logic.handle(Event.ReconnectTimer(2))
        assertEquals(
            listOf(
                Action.TearDown(3),
                Action.ScheduleReconnect(token = 3, delayMs = 300),
                Action.Report(Status.Reconnecting(attempt = 3, delayMs = 300))
            ),
            logic.handle(Event.AttemptFailed(3, Failure.Http(502)))
        )
        assertEquals(listOf(0 to false, 1 to false, 2 to false), asked)
    }

    @Test
    fun negativeDelayGivesUpAndTellsTheUser() {
        val logic = logic(delay = { if (it >= 2) -1L else 100L }).connected()
        logic.handle(lost(1))
        logic.handle(Event.ReconnectTimer(1))
        logic.handle(Event.AttemptFailed(2, Failure.Network))
        logic.handle(Event.ReconnectTimer(2))
        assertEquals(
            listOf(Action.TearDown(3), Action.Report(Status.Ended(EndReason.GaveUpReconnecting))),
            logic.handle(Event.AttemptFailed(3, Failure.Network))
        )
        assertEquals(Phase.ENDED, logic.phase)
    }

    @Test
    fun negativeDelayOnTheFirstLossGivesUpAtOnce() {
        val logic = logic(delay = { -1L }).connected()
        assertEquals(
            listOf(Action.TearDown(1), Action.Report(Status.Ended(EndReason.GaveUpReconnecting))),
            logic.handle(lost(1))
        )
    }

    @Test
    fun attemptIndexResetsOnlyAfterReallyConnected() {
        val logic = logic().connected()
        logic.handle(lost(1))
        logic.handle(Event.ReconnectTimer(1))
        logic.handle(Event.AttemptSucceeded(2, true))
        // 啟動了但 ICE 還沒連上就又斷：不歸零
        logic.handle(lost(2))
        assertEquals(listOf(0 to false, 1 to false), asked)

        logic.handle(Event.ReconnectTimer(2))
        logic.handle(Event.AttemptSucceeded(3, true))
        logic.handle(Event.ConnectionState(3, true))
        // 真的連上之後再斷：從頭算
        assertEquals(
            listOf(
                Action.TearDown(3),
                Action.ScheduleReconnect(token = 3, delayMs = 100),
                Action.Report(Status.Reconnecting(attempt = 1, delayMs = 100))
            ),
            logic.handle(lost(3))
        )
        assertEquals(listOf(0 to false, 1 to false, 0 to false), asked)
    }

    @Test
    fun http401WhileReconnectingGoesBackToTheTokenScreen() {
        val logic = logic().connected()
        logic.handle(lost(1))
        logic.handle(Event.ReconnectTimer(1))
        assertEquals(
            listOf(Action.TearDown(2), Action.Report(Status.Ended(EndReason.NeedToken))),
            logic.handle(Event.AttemptFailed(2, Failure.Http(401)))
        )
    }

    @Test
    fun other4xxWhileReconnectingEndsWithoutRetry() {
        val logic = logic().connected()
        logic.handle(lost(1))
        logic.handle(Event.ReconnectTimer(1))
        assertEquals(
            listOf(Action.TearDown(2), Action.Report(Status.Ended(EndReason.HostRefused(404)))),
            logic.handle(Event.AttemptFailed(2, Failure.Http(404)))
        )
        assertEquals(listOf(0 to false), asked)
    }

    @Test
    fun startFailedWhileReconnectingIsRetriedButOtherStartCodesAreNot() {
        val retried = logic().connected()
        retried.handle(lost(1))
        retried.handle(Event.ReconnectTimer(1))
        retried.handle(Event.AttemptFailed(2, Failure.StartRejected(NativeBridge.START_FAILED)))
        assertEquals(Phase.WAITING_TO_RECONNECT, retried.phase)

        val ended = logic().connected()
        ended.handle(lost(1))
        ended.handle(Event.ReconnectTimer(1))
        assertEquals(
            listOf(
                Action.TearDown(2),
                Action.Report(Status.Ended(EndReason.StartFailed(NativeBridge.START_BAD_UTF8)))
            ),
            ended.handle(Event.AttemptFailed(2, Failure.StartRejected(NativeBridge.START_BAD_UTF8)))
        )
    }

    @Test
    fun staleOrMisplacedReconnectTimerIsIgnored() {
        val logic = logic().connected()
        // 還在連線中就來的計時
        assertEquals(emptyList<Action>(), logic.handle(Event.ReconnectTimer(1)))
        logic.handle(lost(1))
        logic.handle(Event.ReconnectTimer(1))
        logic.handle(Event.AttemptFailed(2, Failure.Network))
        // 上一輪的計時晚到
        assertEquals(emptyList<Action>(), logic.handle(Event.ReconnectTimer(1)))
        assertEquals(Phase.WAITING_TO_RECONNECT, logic.phase)
        assertEquals(
            listOf(Action.StartAttempt(3, authenticate = false, allowHevc = true)),
            logic.handle(Event.ReconnectTimer(2))
        )
    }

    // ---- 舊工作階段晚到的回呼 ----

    @Test
    fun callbacksOfAnOldGenerationAreIgnored() {
        val logic = logic().connected()
        logic.handle(lost(1))
        logic.handle(Event.ReconnectTimer(1))
        logic.handle(Event.AttemptSucceeded(2, true))

        assertEquals(emptyList<Action>(), logic.handle(lost(1)))
        assertEquals(emptyList<Action>(), logic.handle(Event.ConnectionState(1, true)))
        assertEquals(emptyList<Action>(), logic.handle(Event.NativeError(1, NativeBridge.ERROR_DECODER_HEVC, "old")))
        assertEquals(emptyList<Action>(), logic.handle(Event.HostMessage(1, NativeBridge.HOST_CURSOR_EMBEDDED, "1")))
        assertEquals(emptyList<Action>(), logic.handle(Event.VideoSize(1, 1920, 1080)))
        assertEquals(emptyList<Action>(), logic.handle(Event.TextNotSent(1, 3)))
        assertEquals(Phase.RUNNING, logic.phase)
        assertEquals(listOf(0 to false), asked)
    }

    @Test
    fun callbacksWhileWaitingToReconnectAreIgnored() {
        val logic = logic().connected()
        logic.handle(lost(1))
        assertEquals(emptyList<Action>(), logic.handle(lost(1)))
        assertEquals(emptyList<Action>(), logic.handle(Event.ConnectionState(1, false)))
        assertEquals(emptyList<Action>(), logic.handle(Event.Foregrounded))
        assertEquals(listOf(0 to false), asked)
    }

    // ---- 停止 ----

    @Test
    fun stopWhileRunningCancelsTheTimerAndTearsDown() {
        val logic = logic().connected()
        assertEquals(listOf(Action.CancelReconnect, Action.TearDown(1)), logic.handle(Event.Stop))
        assertEquals(Phase.ENDED, logic.phase)
    }

    @Test
    fun stopWhileConnectingTearsDownThatAttempt() {
        val logic = logic()
        logic.handle(Event.Connect)
        assertEquals(listOf(Action.CancelReconnect, Action.TearDown(1)), logic.handle(Event.Stop))
    }

    @Test
    fun stopWhileWaitingOnlyCancelsTheTimer() {
        val logic = logic().connected()
        logic.handle(lost(1))
        assertEquals(listOf<Action>(Action.CancelReconnect), logic.handle(Event.Stop))
        assertEquals(Phase.ENDED, logic.phase)
    }

    @Test
    fun stopBeforeConnectEndsWithoutTearDown() {
        val logic = logic()
        assertEquals(listOf<Action>(Action.CancelReconnect), logic.handle(Event.Stop))
        assertEquals(emptyList<Action>(), logic.handle(Event.Connect))
    }

    @Test
    fun nothingHappensAfterStop() {
        val logic = logic().connected()
        logic.handle(Event.Stop)
        val late = listOf(
            Event.Stop,
            Event.Connect,
            Event.Foregrounded,
            Event.ReconnectTimer(1),
            Event.AttemptSucceeded(1, true),
            Event.AttemptFailed(1, Failure.Network),
            Event.ConnectionState(1, true),
            Event.HostMessage(1, NativeBridge.HOST_SAS_FAIL, ""),
            Event.NativeError(1, NativeBridge.ERROR_DECODER_HEVC, "late"),
            lost(1),
            Event.VideoSize(1, 1920, 1080),
            Event.TextNotSent(1, 2)
        )
        for (event in late) {
            assertEquals("stop 之後 $event 不該有動作", emptyList<Action>(), logic.handle(event))
        }
        assertTrue(asked.isEmpty())
    }

    @Test
    fun cancelledAttemptWaitsForStopInsteadOfReportingAnError() {
        val logic = logic()
        logic.handle(Event.Connect)
        assertEquals(
            listOf<Action>(Action.TearDown(1)),
            logic.handle(Event.AttemptFailed(1, Failure.Cancelled))
        )
        assertEquals(Phase.CONNECTING, logic.phase)
        assertEquals(listOf(Action.CancelReconnect, Action.TearDown(1)), logic.handle(Event.Stop))
    }

    @Test
    fun nothingHappensAfterTheSessionEndedByItself() {
        val logic = logic().connected()
        logic.handle(Event.NativeError(1, NativeBridge.ERROR_DECODER_H264, "dead"))
        assertEquals(emptyList<Action>(), logic.handle(lost(1)))
        assertEquals(emptyList<Action>(), logic.handle(Event.Stop))
        assertTrue(asked.isEmpty())
    }

    // ---- 前景、文字、主機訊息、畫面大小 ----

    @Test
    fun foregroundRequestsAKeyframeOnlyWhileRunning() {
        val logic = logic()
        assertEquals(emptyList<Action>(), logic.handle(Event.Foregrounded))
        logic.handle(Event.Connect)
        assertEquals(emptyList<Action>(), logic.handle(Event.Foregrounded))
        logic.handle(Event.AttemptSucceeded(1, true))
        assertEquals(listOf<Action>(Action.RequestKeyframe(1)), logic.handle(Event.Foregrounded))
    }

    @Test
    fun textNotSentTellsTheUserHowManyCharacters() {
        val logic = logic().connected()
        assertEquals(
            listOf<Action>(Action.Tell(Notice.TextNotTyped(3))),
            logic.handle(Event.TextNotSent(1, 3))
        )
        assertEquals(emptyList<Action>(), logic.handle(Event.TextNotSent(1, 0)))
    }

    @Test
    fun hostMessagesAreMappedByKind() {
        val logic = logic().connected()
        assertEquals(
            listOf<Action>(Action.ApplyCursorEmbedded(true)),
            logic.handle(Event.HostMessage(1, NativeBridge.HOST_CURSOR_EMBEDDED, "1"))
        )
        assertEquals(
            listOf<Action>(Action.ApplyCursorEmbedded(false)),
            logic.handle(Event.HostMessage(1, NativeBridge.HOST_CURSOR_EMBEDDED, "0"))
        )
        assertEquals(
            listOf<Action>(Action.Tell(Notice.SasFailed)),
            logic.handle(Event.HostMessage(1, NativeBridge.HOST_SAS_FAIL, ""))
        )
        for (kind in listOf(NativeBridge.HOST_CURSOR_SHAPE, NativeBridge.HOST_DISPLAY_CHANGED, NativeBridge.HOST_SAS_OK, 77)) {
            assertEquals(emptyList<Action>(), logic.handle(Event.HostMessage(1, kind, "x")))
        }
    }

    @Test
    fun videoSizeIsAppliedOnlyWhenPositive() {
        val logic = logic().connected()
        assertEquals(
            listOf<Action>(Action.ApplyVideoSize(1920, 1080)),
            logic.handle(Event.VideoSize(1, 1920, 1080))
        )
        assertEquals(emptyList<Action>(), logic.handle(Event.VideoSize(1, 0, 1080)))
        assertEquals(emptyList<Action>(), logic.handle(Event.VideoSize(1, 1920, -1)))
    }

    // ---- 靜態的對照表 ----

    @Test
    fun retryableFailures() {
        assertTrue(SessionLogic.isRetryable(Failure.Network))
        assertTrue(SessionLogic.isRetryable(Failure.NoLocalAddress))
        assertTrue(SessionLogic.isRetryable(Failure.Http(500)))
        assertTrue(SessionLogic.isRetryable(Failure.Http(503)))
        assertTrue(SessionLogic.isRetryable(Failure.StartRejected(NativeBridge.START_FAILED)))

        assertFalse(SessionLogic.isRetryable(Failure.Http(400)))
        assertFalse(SessionLogic.isRetryable(Failure.Http(401)))
        assertFalse(SessionLogic.isRetryable(Failure.Http(403)))
        assertFalse(SessionLogic.isRetryable(Failure.Http(429)))
        assertFalse(SessionLogic.isRetryable(Failure.BadResponse))
        assertFalse(SessionLogic.isRetryable(Failure.HostNotReady))
        assertFalse(SessionLogic.isRetryable(Failure.NoDisplay))
        assertFalse(SessionLogic.isRetryable(Failure.Cancelled))
        assertFalse(SessionLogic.isRetryable(Failure.Unexpected("x")))
        assertFalse(SessionLogic.isRetryable(Failure.StartRejected(NativeBridge.START_NOT_PREPARED)))
        assertFalse(SessionLogic.isRetryable(Failure.StartRejected(NativeBridge.START_PANIC)))
    }

    @Test
    fun endReasons() {
        assertEquals(EndReason.NeedToken, SessionLogic.endReasonFor(Failure.Http(401)))
        assertEquals(EndReason.HostRefused(429), SessionLogic.endReasonFor(Failure.Http(429)))
        assertEquals(EndReason.Unreachable, SessionLogic.endReasonFor(Failure.Network))
        assertEquals(EndReason.BadResponse, SessionLogic.endReasonFor(Failure.BadResponse))
        assertEquals(EndReason.HostNotReady, SessionLogic.endReasonFor(Failure.HostNotReady))
        assertEquals(EndReason.NoDisplay, SessionLogic.endReasonFor(Failure.NoDisplay))
        assertEquals(EndReason.NoLocalAddress, SessionLogic.endReasonFor(Failure.NoLocalAddress))
        assertEquals(EndReason.StartFailed(-4), SessionLogic.endReasonFor(Failure.StartRejected(-4)))
        assertEquals(EndReason.Unexpected("x"), SessionLogic.endReasonFor(Failure.Unexpected("x")))
    }

    @Test
    fun knownHostVersion() {
        assertTrue(SessionLogic.isKnownHostVersion("2.1.0"))
        assertTrue(SessionLogic.isKnownHostVersion("v2.2.0"))
        assertTrue(SessionLogic.isKnownHostVersion(" 2.3.0 "))
        assertTrue(SessionLogic.isKnownHostVersion("2.3.1"))
        assertTrue(SessionLogic.isKnownHostVersion(""))
        assertFalse(SessionLogic.isKnownHostVersion("2.4.0"))
        assertFalse(SessionLogic.isKnownHostVersion("2.3"))
        assertFalse(SessionLogic.isKnownHostVersion("vv2.3.0"))
    }

    @Test
    fun hostVersionNoticeLevels() {
        val checked = SessionLogic.Companion.HostVersionNotice.PROTOCOL_CHECKED
        val unverified = SessionLogic.Companion.HostVersionNotice.UNVERIFIED
        assertEquals(null, SessionLogic.hostVersionNotice("2.1.0"))
        assertEquals(null, SessionLogic.hostVersionNotice("v2.1.0"))
        assertEquals(null, SessionLogic.hostVersionNotice(""))
        assertEquals(checked, SessionLogic.hostVersionNotice("2.2.0"))
        assertEquals(checked, SessionLogic.hostVersionNotice("v2.3.0"))
        assertEquals(checked, SessionLogic.hostVersionNotice(" 2.3.1 "))
        assertEquals(unverified, SessionLogic.hostVersionNotice("2.4.0"))
        assertEquals(unverified, SessionLogic.hostVersionNotice("vv2.3.0"))
    }
}
