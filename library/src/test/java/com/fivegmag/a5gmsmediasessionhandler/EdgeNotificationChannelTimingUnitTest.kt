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
 * The two numbers of the channel that the notifications of an EAS discovery subscription arrive on (clause 5.2.5.4 of TS 29.122, which says a configurable time
 * interval for the duplicates and periodic for the PING frames; case 81b5b6e028a0 of ProjectTrackers issue 249): the window of the duplicates and the interval of
 * the PING frames. The WebSocket peers are doubles.
 */
class EdgeNotificationChannelTimingUnitTest {
    private val socket = NotificationSocketDouble()
    private val client = EdgeEnablerClient(OkHttpClient(), "eec-1")

    @After
    fun stopServers() {
        socket.close()
    }

    private fun notification() =
        """{"subId": "sub-1", "eventType": "EAS_AVAILABILITY_CHANGE", "discoveredEas": [{"eas": {"easId": "5gms-as", "endPt": {"fqdn": "eas1.example"}}}]}"""

    // notifications with the same sequence number count as duplicates when they arrive within the interval; one that arrives after it is a notification of its own
    @Test
    fun case_81b5b6e028a0_aNotificationWithTheSameSequenceNumberAfterTheWindowIsPassedOnAgain() {
        val received = LinkedBlockingQueue<JsonObject>()
        val channel = client.openNotificationChannel(socket.uri, duplicateWindowMillis = 200L) { received.add(it) }
        assertTrue(socket.awaitOpen())
        socket.sendNotification("5", notification())
        assertEquals("3GPP-WS-Notif-Seq: 5\r\n204 No Content\r\n\r\n", socket.nextFromEec())
        Thread.sleep(500)
        socket.sendNotification("5", notification())
        assertEquals("3GPP-WS-Notif-Seq: 5\r\n204 No Content\r\n\r\n", socket.nextFromEec())
        assertEquals(2, received.size)
        channel.close()
    }

    // the PING frames keep the connection alive: they go out at the interval that is given, not at the default of 30 seconds
    @Test
    fun case_81b5b6e028a0_thePingFramesGoOutAtTheIntervalThatIsGiven() {
        WebSocketPingCounter().use { peer ->
            val channel = client.openNotificationChannel(peer.uri, pingIntervalMillis = 100L) { }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while (peer.pings.get() < 2 && System.nanoTime() < deadline) Thread.sleep(20)
            assertTrue(peer.pings.get() >= 2)
            channel.close()
        }
    }
}
