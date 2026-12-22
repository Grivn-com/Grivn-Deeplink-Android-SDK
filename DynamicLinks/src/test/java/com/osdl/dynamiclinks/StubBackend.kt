package com.osdl.dynamiclinks

import java.io.Closeable
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * A local HTTP server for ApiService tests. Each request gets the next reply
 * queued with [reply] or [stall]; with none queued it gets a 500.
 */
internal class StubBackend : Closeable {
    private val server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
    private val replies = LinkedBlockingQueue<Reply>()
    private val open = mutableListOf<Socket>()

    /** How many requests have arrived. */
    val requests = AtomicInteger()

    val baseUrl: String get() = "http://127.0.0.1:${server.localPort}"

    private class Reply(val status: Int, val body: String)

    init {
        thread(isDaemon = true) {
            while (!server.isClosed) {
                val socket = try { server.accept() } catch (e: Exception) { break }
                synchronized(open) { open += socket }
                thread(isDaemon = true) { serve(socket) }
            }
        }
    }

    /** Queues a reply with this HTTP status and body. */
    fun reply(status: Int, body: String = "{}"): StubBackend {
        replies += Reply(status, body)
        return this
    }

    /** Queues a reply that never comes: the request times out. */
    fun stall(): StubBackend {
        replies += Reply(STALL, "")
        return this
    }

    private fun serve(socket: Socket) {
        try {
            val input = socket.getInputStream().bufferedReader()
            var contentLength = 0
            while (true) {
                val line = input.readLine() ?: return
                if (line.isEmpty()) break
                if (line.startsWith("Content-Length:", ignoreCase = true)) {
                    contentLength = line.substringAfter(":").trim().toInt()
                }
            }
            repeat(contentLength) { input.read() }
            requests.incrementAndGet()
            val reply = replies.poll() ?: Reply(500, "{}")
            if (reply.status == STALL) return // left open until close()
            val body = reply.body.toByteArray()
            val head = "HTTP/1.1 ${reply.status} Stub\r\nContent-Type: application/json\r\n" +
                "Content-Length: ${body.size}\r\nConnection: close\r\n\r\n"
            socket.getOutputStream().apply {
                write(head.toByteArray())
                write(body)
                flush()
            }
            socket.close()
        } catch (e: Exception) {
            // the client gave up (a timeout); nothing to do
        }
    }

    override fun close() {
        server.close()
        synchronized(open) { open.forEach { runCatching { it.close() } } }
    }

    companion object {
        private const val STALL = -1

        /** A closed local port: connecting is refused at once. */
        fun closedPortUrl(): String {
            val port = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }
            return "http://127.0.0.1:$port"
        }

        /** The backend's envelope around a deferred lookup's answer. */
        fun deferredBody(found: Boolean): String =
            if (found) """{"code":0,"message":"ok","data":{"found":true,"link_data":{"deeplink_id":"AbCd1234"},"match_tier":"exact"}}"""
            else """{"code":0,"message":"ok","data":{"found":false}}"""
    }
}
