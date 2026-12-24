package com.taildesk.mobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class HostClipboardTest {
    private val phone = ArrayList<String>()

    @Test
    fun nothingReachesThePhoneWithoutATap() {
        val clipboard = HostClipboard { phone.add(it) }
        clipboard.onHostText("hello 你好")
        clipboard.onHostText("password")
        assertTrue(clipboard.hasText)
        assertEquals(emptyList<String>(), phone)
        assertTrue(clipboard.copyToPhone())
        assertEquals(listOf("password"), phone)
        // 一次點按只寫一次
        assertFalse(clipboard.copyToPhone())
        assertEquals(1, phone.size)
    }

    @Test
    fun textIsForgottenWhenTheHostHasNoneOrTheSessionEnds() {
        val clipboard = HostClipboard { phone.add(it) }
        for (forget in listOf<() -> Unit>({ clipboard.onHostText("") }, { clipboard.clear() }, { clipboard.onHostText(" \n") })) {
            clipboard.onHostText("secret")
            forget()
            assertFalse(clipboard.hasText)
            assertFalse(clipboard.copyToPhone())
        }
        assertEquals(emptyList<String>(), phone)
    }

    @Test
    fun textThePhoneRefusesStaysAvailable() {
        val clipboard = HostClipboard { false }
        clipboard.onHostText("x")
        assertFalse(clipboard.copyToPhone())
        assertTrue(clipboard.hasText)
    }

    private fun running(isDirectMode: Boolean) = SessionLogic(isDirectMode) { _, _ -> 0L }.apply {
        handle(SessionLogic.Event.Connect)
        handle(SessionLogic.Event.AttemptSucceeded(1, usesHevc = false))
    }

    @Test
    fun longTextIsFetchedOnlyOverHttps() {
        val text = SessionLogic.Event.HostMessage(1, NativeBridge.HOST_CLIPBOARD_TEXT, "hello 你好")
        val changed = SessionLogic.Event.HostMessage(1, NativeBridge.HOST_CLIPBOARD_CHANGED, "")
        for (direct in listOf(true, false)) {
            assertEquals(listOf(SessionLogic.Action.HostText("hello 你好")), running(direct).handle(text))
        }
        assertEquals(listOf(SessionLogic.Action.FetchHostText), running(isDirectMode = false).handle(changed))
        assertEquals(listOf(SessionLogic.Action.HostText("")), running(isDirectMode = true).handle(changed))
    }

    @Test
    fun theHostsClipboardIsRead() {
        val long = "你好\n".repeat(50_000)
        FakeServer { FakeServer.Response(200, org.json.JSONObject().put("text", long).toString()) }.use {
            assertEquals(long, TailRemoteApiClient(it.url).fetchClipboard())
            assertEquals("GET /api/clipboard", it.requests.single().run { "$method $path" })
        }
        FakeServer { FakeServer.Response(200, """{"text":"${"x".repeat(5 * 1024 * 1024)}"}""") }.use {
            assertEquals("", TailRemoteApiClient(it.url).fetchClipboard())
        }
        FakeServer { FakeServer.Response(403) }.use {
            assertThrows(HttpStatusException::class.java) { TailRemoteApiClient(it.url).fetchClipboard() }
        }
    }
}
