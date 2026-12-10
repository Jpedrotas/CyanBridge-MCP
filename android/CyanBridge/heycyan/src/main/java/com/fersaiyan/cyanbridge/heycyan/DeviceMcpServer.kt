package com.fersaiyan.cyanbridge.heycyan

import java.io.BufferedInputStream
import java.io.DataInputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import kotlin.concurrent.thread

/** A bounded HTTP/1.1 endpoint exclusively for a local companion. Each connection serves one request. */
internal class DeviceMcpServer(
    private val token: String,
    private val protocol: DeviceMcpProtocol,
    private val unexpired: () -> Boolean = { true },
    private val onResponse: (Long, Int) -> Unit = { _, _ -> },
) : AutoCloseable {
    private val listener = ServerSocket().apply {
        bind(InetSocketAddress(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)), 0), 4)
    }
    val port: Int = listener.localPort
    private var active: Socket? = null
    private var closed = false

    init {
        thread(name = "cyanbridge-mcp", isDaemon = true) {
            while (true) {
                val socket = runCatching { listener.accept() }.getOrNull() ?: break
                socket.use {
                    synchronized(this) {
                        if (closed) return@thread
                        active = socket
                    }
                    try {
                        socket.soTimeout = 2_500
                        handle(socket)
                    } catch (_: Exception) {
                        // Closing the socket is also the response to truncated or malformed input.
                    } finally {
                        synchronized(this) { active = null }
                    }
                }
            }
        }
    }

    private fun handle(socket: Socket) {
        val started = System.nanoTime()
        val input = socket.getInputStream().buffered()
        val request = input.line()?.split(' ') ?: return
        if (request.size != 3 || request[1] != "/mcp" || request[2] != "HTTP/1.1") {
            return reply(socket, 404)
        }
        val headers = mutableMapOf<String, String>()
        var bytes = 0
        while (true) {
            val line = input.line() ?: return
            if (line.isEmpty()) break
            bytes += line.length + 2
            val split = line.indexOf(':')
            if (bytes > 8_192 || split <= 0) return reply(socket, 400)
            val name = line.substring(0, split).lowercase()
            if (headers.put(name, line.substring(split + 1).trim()) != null) return reply(socket, 400)
        }
        if ("origin" in headers || headers["host"] != "127.0.0.1:$port") return reply(socket, 403)
        if (!MessageDigest.isEqual(headers["authorization"].orEmpty().toByteArray(), "Bearer $token".toByteArray())) {
            return reply(socket, 401)
        }
        if (!unexpired()) return reply(socket, 401, """{"error":"session_expired"}""".toByteArray())
        if (request[0] != "POST") return reply(socket, 405)
        if ("transfer-encoding" in headers ||
            headers["content-type"]?.substringBefore(';')?.trim() != "application/json"
        ) return reply(socket, 400)
        val length = headers["content-length"]?.toIntOrNull()?.takeIf { it in 1..65_536 }
            ?: return reply(socket, 400)
        val body = ByteArray(length)
        DataInputStream(input).readFully(body)
        val response = protocol.handle(body.decodeToString())
        if (!unexpired()) return reply(socket, 403, """{"error":"session_expired"}""".toByteArray())
        if (response == null) {
            reply(socket, 202)
        } else {
            val encoded = response.toString().toByteArray()
            reply(socket, 200, encoded)
            onResponse((System.nanoTime() - started) / 1_000_000, encoded.size)
        }
    }

    private fun reply(socket: Socket, status: Int, bytes: ByteArray = byteArrayOf()) {
        val text = when (status) {
            200 -> "OK"
            202 -> "Accepted"
            400 -> "Bad Request"
            401 -> "Unauthorized"
            403 -> "Forbidden"
            404 -> "Not Found"
            else -> "Method Not Allowed"
        }
        val output = socket.getOutputStream()
        output.write(
            ("HTTP/1.1 $status $text\r\n" +
                "Content-Type: application/json\r\nContent-Length: ${bytes.size}\r\n" +
                "Cache-Control: no-store\r\nConnection: close\r\n\r\n").toByteArray(),
        )
        output.write(bytes)
        output.flush()
    }

    private fun BufferedInputStream.line(): String? {
        val line = StringBuilder()
        while (line.length <= 2048) {
            when (val byte = read()) {
                -1 -> return null
                13 -> return if (read() == 10) line.toString() else null
                in 32..126 -> line.append(byte.toChar())
                else -> return null
            }
        }
        return null
    }

    @Synchronized
    override fun close() {
        closed = true
        listener.close()
        active?.close()
        active = null
    }
}
