package com.taildesk.mobile

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import kotlin.concurrent.thread
import kotlin.random.Random

/** 送檔案、收檔案的 HTTP，對著本機的假主機 */
class FileApiTest {
    private val content = Random(7).nextBytes(300_000)

    private fun server(answer: (FakeServer.Request) -> FakeServer.Response) = FakeServer(answer)
    private fun uploaded(path: String) = FakeServer.Response(200, """{"name":"a","path":"$path","destination":"downloads"}""")

    @Test
    fun `an upload carries the name, the destination and every byte`() {
        server { uploaded("/Users/me/Downloads/報告.pdf") }.use { host ->
            val steps = ArrayList<Long>()
            val path = TailRemoteApiClient(host.url).upload(
                "報告 1+2.pdf", SendTo.DESKTOP, "tr-1", content.size.toLong(), ByteArrayInputStream(content), TransferCall(), steps::add
            )
            assertEquals("/Users/me/Downloads/報告.pdf", path)
            val request = host.requests.single()
            assertEquals("POST" to "/api/files/upload", request.method to request.path)
            assertArrayEquals(content, request.bytes)
            assertEquals("%E5%A0%B1%E5%91%8A%201%2B2.pdf", request.headers["x-filename"])
            assertEquals("desktop", request.headers["x-destination"])
            assertEquals("tr-1", request.headers["x-transfer-id"])
            // 沒有這個，主機回 403
            assertEquals(host.url, request.headers["origin"])
            assertEquals(content.size.toLong(), steps.last())
            assertEquals(steps.sorted(), steps)
        }
    }

    @Test
    fun `a file of unknown length goes in pieces`() {
        server { uploaded("x") }.use { host ->
            TailRemoteApiClient(host.url)
                .upload("a", SendTo.DOWNLOADS, "tr-1", -1, ByteArrayInputStream(content), TransferCall()) {}
            assertNull(host.requests.single().headers["content-length"])
            assertArrayEquals(content, host.requests.single().bytes)
        }
    }

    @Test
    fun `an empty file is a file too`() {
        server { uploaded("x") }.use { host ->
            TailRemoteApiClient(host.url)
                .upload("empty", SendTo.DOWNLOADS, "tr-1", 0, ByteArrayInputStream(ByteArray(0)), TransferCall()) {}
            assertEquals(0, host.requests.single().bytes.size)
        }
    }

    @Test
    fun `a file that changed while it was read does not count as sent`() {
        server { uploaded("x") }.use { host ->
            for (claimed in listOf(content.size + 1L, content.size - 1L)) {
                assertThrows(UnreadableException::class.java) {
                    TailRemoteApiClient(host.url)
                        .upload("a", SendTo.DOWNLOADS, "tr-1", claimed, ByteArrayInputStream(content), TransferCall()) {}
                }
            }
        }
    }

    @Test
    fun `the reason of a refusal gets through`() {
        server { FakeServer.Response(507, """{"error":"Disk full"}""") }.use { host ->
            val refused = assertThrows(HttpStatusException::class.java) {
                TailRemoteApiClient(host.url)
                    .upload("a", SendTo.DOWNLOADS, "tr-1", 3, ByteArrayInputStream(ByteArray(3)), TransferCall()) {}
            }
            assertEquals(507 to "Disk full", refused.status to refused.detail)
        }
    }

    @Test
    fun `cutting the call ends an upload that is stuck`() {
        server { uploaded("x") }.use { host ->
            val call = TransferCall()
            val endless = object : InputStream() {
                override fun read(): Int = 0
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    Thread.sleep(5)
                    return len
                }
            }
            val cutter = thread {
                Thread.sleep(200)
                call.cut()
            }
            assertThrows(IOException::class.java) {
                TailRemoteApiClient(host.url).upload("a", SendTo.DOWNLOADS, "tr-1", -1, endless, call) {}
            }
            cutter.join()
            assertTrue(call.isCut)
        }
    }

    @Test
    fun `cancelled before there is a connection, nothing is sent`() {
        server { uploaded("x") }.use { host ->
            val call = TransferCall()
            call.cut()
            assertThrows(IOException::class.java) {
                TailRemoteApiClient(host.url).upload("a", SendTo.DOWNLOADS, "tr-1", 3, ByteArrayInputStream(ByteArray(3)), call) {}
            }
            assertThrows(IOException::class.java) {
                TailRemoteApiClient(host.url).download("token", call, { ByteArrayOutputStream() }) {}
            }
            assertTrue(host.requests.isEmpty())
        }
    }

    @Test
    fun `files for the clipboard are put there by their paths`() {
        server { FakeServer.Response(200, "{}") }.use { host ->
            TailRemoteApiClient(host.url).putFilesOnClipboard(listOf("tr-1/a", "tr-1/b"))
            val request = host.requests.single()
            assertEquals("/api/clipboard", request.path)
            assertEquals("""{"files":["tr-1/a","tr-1/b"]}""", request.body)
        }
    }

    @Test
    fun `a download gives the length first and then every byte`() {
        server { FakeServer.Response(200, bytes = content) }.use { host ->
            val out = ByteArrayOutputStream()
            var length = 0L
            var moved = 0L
            TailRemoteApiClient(host.url).download("a+/b=", TransferCall(), { length = it; out }) { moved = it }
            assertEquals("/api/files/download?token=a%2B%2Fb%3D", host.requests.single().path)
            assertEquals(content.size.toLong(), length)
            assertEquals(content.size.toLong(), moved)
            assertArrayEquals(content, out.toByteArray())
        }
    }

    @Test
    fun `half a download is an error`() {
        server { FakeServer.Response(200, bytes = content, claimedLength = content.size + 10) }.use { host ->
            assertThrows(IOException::class.java) {
                TailRemoteApiClient(host.url).download("t", TransferCall(), { ByteArrayOutputStream() }) {}
            }
        }
    }

    @Test
    fun `nothing is created on the phone when the computer no longer has the file`() {
        server { FakeServer.Response(404, """{"error":"File is no longer available."}""") }.use { host ->
            var opened = false
            val gone = assertThrows(HttpStatusException::class.java) {
                TailRemoteApiClient(host.url).download("t", TransferCall(), { opened = true; ByteArrayOutputStream() }) {}
            }
            assertEquals(404, gone.status)
            assertFalse(opened)
            // 訊息會進紀錄，裡面不能有 token
            assertFalse(gone.message.orEmpty().contains("token"))
        }
    }

    @Test
    fun `thirty silent seconds are a dead line, but the last bytes may take minutes on a slow one`() {
        val seconds = 1_000_000_000L
        val sending = TransferCall()
        assertFalse("still signing in, or waiting for a file in the cloud", sending.isStalled(System.nanoTime() + 31 * seconds))
        // 全部交給系統了，還沒真的到電腦
        server { uploaded("x") }.use { host ->
            TailRemoteApiClient(host.url)
                .upload("a", SendTo.DOWNLOADS, "tr-1", content.size.toLong(), ByteArrayInputStream(content), sending) {
                    assertFalse(sending.isStalled(System.nanoTime() + 29 * seconds))
                    assertTrue(sending.isStalled(System.nanoTime() + 31 * seconds))
                }
        }
        assertFalse(sending.isStalled(System.nanoTime() + 200 * seconds))
        assertTrue(sending.isStalled(System.nanoTime() + 301 * seconds))
    }

    @Test
    fun `sound is asked for on the running session`() {
        server { FakeServer.Response(200, """{"sdp":"v=0 answer"}""") }.use { host ->
            assertEquals("v=0 answer", TailRemoteApiClient(host.url).enableSound("s-1", "v=0\r\noffer"))
            val request = host.requests.single()
            assertEquals("POST" to "/api/sessions/s-1/audio", request.method to request.path)
            assertEquals("v=0\r\noffer", org.json.JSONObject(request.body).getString("sdp"))
            assertEquals(host.url, request.headers["origin"])
        }
    }
}
