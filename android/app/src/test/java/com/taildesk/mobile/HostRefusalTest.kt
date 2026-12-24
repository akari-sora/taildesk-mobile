package com.taildesk.mobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test

/** 主機拒絕時附的說明（回應的 `error`）要一路傳到畫面，不能只剩 HTTP 的數字 */
class HostRefusalTest {
    private fun refusal(status: Int, body: String): HttpStatusException =
        FakeServer { FakeServer.Response(status, body) }.use { server ->
            assertThrows(HttpStatusException::class.java) { TailRemoteApiClient(server.url).fetchStatus() }
        }

    @Test
    fun theHostsOwnWordsAreKept() {
        val refused = refusal(403, """{"error":"Not in the allowed list"}""")
        assertEquals("Not in the allowed list", refused.detail)
        assertEquals(403, refused.status)
        assertFalse("the text must not end up in logs", refused.message!!.contains("allowed"))
    }

    @Test
    fun anAnswerWithoutWordsLeavesOnlyTheNumber() {
        for (body in listOf("", "<html>", "[]", "{}")) assertEquals("", refusal(500, body).detail)
    }

    @Test
    fun wordsAreShortAndOnOneLine() {
        val detail = refusal(400, """{"error":" two\nlines ${"x".repeat(500)}"}""").detail
        assertEquals("two lines", detail.take(9))
        assertEquals(200, detail.length)
    }

    @Test
    fun theReasonForTheEndCarriesTheWords() {
        val logic = SessionLogic(isDirectMode = true) { _, _ -> -1L }
        logic.handle(SessionLogic.Event.Connect)
        val actions = logic.handle(
            SessionLogic.Event.AttemptFailed(1, SessionLogic.Failure.Http(403, "Not in the allowed list"))
        )
        val ended = SessionLogic.Status.Ended(SessionLogic.EndReason.HostRefused(403, "Not in the allowed list"))
        assertEquals(SessionLogic.Action.Report(ended), actions.last())
    }
}
