package com.fivegmag.a5gmsmediasessionhandler

import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * A test double for the WebSocket that an Edge Enabler Server provides for the delivery of notifications (clause 5.2.5.4 of TS 29.122): it accepts the
 * connection of the EEC, sends notification frames with the sequence number, the headers and the content, and records the frames that the EEC answers
 * with. It exists only in the tests.
 */
class NotificationSocketDouble : AutoCloseable {
    private val server = MockWebServer()
    private var socket: WebSocket? = null
    private val opened = CountDownLatch(1)
    private val closed = CountDownLatch(1)

    /** The frames that the EEC sent, as text, in order */
    val fromEec = LinkedBlockingQueue<String>()

    init {
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                socket = webSocket
                opened.countDown()
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                fromEec.add(bytes.utf8())
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, reason)
                closed.countDown()
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                closed.countDown()
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                closed.countDown()
            }
        }))
        server.start()
    }

    /** The WebSocket URI that the Edge Enabler Server gives in the subscription response */
    val uri: String get() = server.url("/notifications").toString().replaceFirst("http", "ws")

    fun awaitOpen(): Boolean = opened.await(10, TimeUnit.SECONDS)

    fun awaitClosed(): Boolean = closed.await(10, TimeUnit.SECONDS)

    /** A notification in a binary frame: the sequence number, the headers, an empty line and the content */
    fun sendNotification(seq: String, content: String, type: String = "application/json") {
        socket!!.send(
            "3GPP-WS-Notif-Seq: $seq\r\nContent-Type: $type\r\nContent-Length: ${content.toByteArray().size}\r\n\r\n$content".toByteArray().toByteString()
        )
    }

    fun sendRaw(text: String) {
        socket!!.send(text.toByteArray().toByteString())
    }

    /** The Edge Enabler Server ends the channel: it sends a Close frame (a normal closure) and waits for the Close frame of the EEC */
    fun closeFromServer() {
        socket!!.close(1000, "the subscription ended")
    }

    /** The next frame of the EEC, or null when none comes */
    fun nextFromEec(): String? = fromEec.poll(10, TimeUnit.SECONDS)

    override fun close() = server.shutdown()
}
