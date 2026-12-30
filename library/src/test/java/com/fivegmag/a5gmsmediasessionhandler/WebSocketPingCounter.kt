package com.fivegmag.a5gmsmediasessionhandler

import java.net.InetAddress
import java.net.ServerSocket
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger

/** A WebSocket peer by hand: it accepts one connection, completes the upgrade and counts the PING frames that the other end sends (it answers each with a PONG) */
class WebSocketPingCounter : AutoCloseable {
    private val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
    val pings = AtomicInteger()
    val uri: String get() = "ws://127.0.0.1:${server.localPort}/notifications"

    init {
        Thread {
            try {
                server.accept().use { connection ->
                    val input = connection.getInputStream()
                    val output = connection.getOutputStream()
                    val head = StringBuilder()
                    while (!head.endsWith("\r\n\r\n")) {
                        val next = input.read()
                        if (next < 0) return@Thread
                        head.append(next.toChar())
                    }
                    val key = Regex("Sec-WebSocket-Key: (.*)\r\n", RegexOption.IGNORE_CASE).find(head)!!.groupValues[1].trim()
                    val accept = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1").digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray()))
                    output.write("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: $accept\r\n\r\n".toByteArray())
                    output.flush()
                    while (true) {
                        val first = input.read()
                        val second = input.read()
                        if (first < 0 || second < 0) return@Thread
                        // the control frames of the client are masked and have at most 125 bytes
                        if (second and 0x80 != 0) input.readNBytes(4)
                        input.readNBytes(second and 0x7f)
                        if (first and 0x0f == 0x9) {
                            pings.incrementAndGet()
                            output.write(byteArrayOf(0x8A.toByte(), 0))
                            output.flush()
                        }
                    }
                }
            } catch (ignored: Exception) {
            }
        }.also { it.isDaemon = true }.start()
    }

    override fun close() = server.close()
}
