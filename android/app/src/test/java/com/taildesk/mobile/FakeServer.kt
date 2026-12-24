package com.taildesk.mobile

import java.io.Closeable
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import kotlin.concurrent.thread

/** 單元測試用的本機 HTTP 伺服器：一個請求一條連線，答案由 [answer] 決定。收到的請求都記在 [requests] */
class FakeServer(private val answer: (Request) -> Response) : Closeable {
    data class Request(val method: String, val path: String, val headers: Map<String, String>, val body: String)
    data class Response(val status: Int, val body: String = "", val delayMs: Long = 0)

    private val socket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    val url = "http://127.0.0.1:${socket.localPort}"
    val requests: MutableList<Request> = Collections.synchronizedList(ArrayList())

    init {
        thread(isDaemon = true) {
            while (!socket.isClosed) {
                val client = runCatching { socket.accept() }.getOrNull() ?: break
                thread(isDaemon = true) { runCatching { client.use { serve(it) } } }
            }
        }
    }

    private fun serve(client: Socket) {
        val input = client.getInputStream()
        fun line(): String {
            val out = StringBuilder()
            while (true) {
                val byte = input.read()
                if (byte < 0 || byte == '\n'.code) return out.toString().trimEnd('\r')
                out.append(byte.toChar())
            }
        }
        val (method, path) = line().split(' ')
        val headers = generateSequence { line().ifEmpty { null } }
            .associate { it.substringBefore(':').lowercase() to it.substringAfter(':').trim() }
        val body = String(input.readNBytes(headers["content-length"]?.toInt() ?: 0), Charsets.UTF_8)
        val request = Request(method, path, headers, body)
        requests += request
        val response = answer(request)
        Thread.sleep(response.delayMs)
        val bytes = response.body.toByteArray()
        client.getOutputStream().apply {
            write("HTTP/1.1 ${response.status} X\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
            write(bytes)
            flush()
        }
    }

    override fun close() = socket.close()
}
