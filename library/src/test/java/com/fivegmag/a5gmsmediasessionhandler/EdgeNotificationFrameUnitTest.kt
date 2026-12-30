package com.fivegmag.a5gmsmediasessionhandler

import com.fivegmag.a5gmsmediasessionhandler.controller.EdgeEnablerClient
import com.google.gson.JsonObject
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * The frame of a notification of the WebSocket of an EAS discovery subscription (clause 5.2.5.4 of TS 29.122: the sequence number, the HTTP headers with the
 * Content-Length, an empty line and the content; the syntax and the semantics of the headers are those of the HTTP specification; case 81b5b6e028a0 of
 * ProjectTrackers issue 249). The WebSocket peer is a double.
 */
class EdgeNotificationFrameUnitTest {
    private val socket = NotificationSocketDouble()
    private val client = EdgeEnablerClient(OkHttpClient(), "eec-1")

    @After
    fun stopServers() {
        socket.close()
    }

    private fun notification() =
        """{"subId": "sub-1", "eventType": "EAS_AVAILABILITY_CHANGE", "discoveredEas": [{"eas": {"easId": "5gms-as", "endPt": {"fqdn": "eas1.example"}}}]}"""

    // the content is as long as the Content-Length says, whatever the case of the name of the header, and what follows it is not the content
    @Test
    fun case_81b5b6e028a0_theContentOfANotificationEndsWhereItsContentLengthSays() {
        val received = LinkedBlockingQueue<JsonObject>()
        val channel = client.openNotificationChannel(socket.uri) { received.add(it) }
        assertTrue(socket.awaitOpen())
        val content = notification()
        socket.sendRaw("3GPP-WS-Notif-Seq: 8\r\ncontent-type: application/json\r\ncontent-length: ${content.toByteArray().size}\r\n\r\n${content}trailing bytes")
        assertEquals("sub-1", received.poll(10, TimeUnit.SECONDS)!!.get("subId").asString)
        assertEquals("3GPP-WS-Notif-Seq: 8\r\n204 No Content\r\n\r\n", socket.nextFromEec())
        channel.close()
    }
}
