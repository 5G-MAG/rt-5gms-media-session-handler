package com.fivegmag.a5gmsmediasessionhandler

import android.os.Messenger
import com.fivegmag.a5gmscommonlibrary.helpers.EecServices
import com.fivegmag.a5gmsmediasessionhandler.controller.EdgeAcOutcome
import com.fivegmag.a5gmsmediasessionhandler.controller.EdgeApplicationClients
import com.fivegmag.a5gmsmediasessionhandler.controller.EdgeController
import com.fivegmag.a5gmsmediasessionhandler.controller.ServicesNotification
import com.fivegmag.a5gmsmediasessionhandler.controller.ServicesSubscriptionRequest
import io.mockk.mockk
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * The numbers of the device that the channel of an EAS discovery subscription of an Application Client is opened with (clause 5.2.5.4 of TS 29.122: a configurable
 * time interval for the duplicates and periodic PING frames; case 81b5b6e028a0 of ProjectTrackers issue 249): the window of the duplicates and the interval of the
 * PING frames of the EdgeController reach the WebSocket that the EEC opens for the subscription. The ECS, the EES and the WebSocket peers are doubles.
 */
class EdgeNotificationChannelWiringUnitTest {
    private val ecs = EdgeServerDouble()
    private val ees = EdgeServerDouble()
    private val edge = EdgeController(OkHttpClient()).also {
        it.ecsApiRoot = ecs.apiRoot
        it.eecId = "eec-1"
        it.background = { task -> task.run() }
    }
    private val clients = EdgeApplicationClients(edge)
    private val profile = """{"acId": "com.example.player", "acType": "media"}"""
    private val subscriptions = "/eees-easdiscovery/v1/subscriptions"
    private val delivered = LinkedBlockingQueue<ServicesNotification>()

    @After
    fun stopDoubles() {
        ecs.close()
        ees.close()
    }

    /** The EEC services subscription of an AC for EAS discovery, followed at an EES that gives [websocketUri] for the notifications; its identifier */
    private fun followedWithChannelAt(websocketUri: String): String {
        ecs.answer(
            "POST", "/eecs-serviceprovisioning/v1/request",
            EdgeServerDouble.Response(200, """{"ednCnfgInfo": [{"eess": [{"eesId": "ees-0", "endPt": {"uri": "${ees.apiRoot}"}, "eecRegConf": false}]}]}""")
        )
        ees.answer(
            "POST", subscriptions,
            EdgeServerDouble.Response(
                201, """{"eecId": "eec-1", "websockNotifConfig": {"websocketUri": "$websocketUri", "requestWebsocketUri": true}, "suppFeat": "3"}""",
                "${ees.apiRoot}$subscriptions/ees-sub-1"
            )
        )
        ees.answer("DELETE", "$subscriptions/ees-sub-1", EdgeServerDouble.Response(204))
        val request = ServicesSubscriptionRequest(profile, "credentials", null, listOf(EecServices.EAS_DISCOVERY))
        val id = (clients.subscribe(1, mockk<Messenger>(), request) as EdgeAcOutcome.Success).value.subscriptionId
        clients.follow(id) { delivered.add(it) }
        return id
    }

    @Test
    fun case_81b5b6e028a0_theIntervalOfThePingFramesOfTheDeviceReachesTheChannelOfAnEesSubscription() {
        edge.notificationPingIntervalMillis = 100L
        WebSocketPingCounter().use { peer ->
            val id = followedWithChannelAt(peer.uri)
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while (peer.pings.get() < 2 && System.nanoTime() < deadline) Thread.sleep(20)
            assertTrue(peer.pings.get() >= 2)
            clients.unsubscribe(1, id, "credentials")
        }
    }

    @Test
    fun case_81b5b6e028a0_theWindowOfTheDuplicatesOfTheDeviceReachesTheChannelOfAnEesSubscription() {
        edge.notificationDuplicateWindowMillis = 200L
        val socket = NotificationSocketDouble()
        try {
            val id = followedWithChannelAt(socket.uri)
            assertTrue(socket.awaitOpen())
            val content = """{"subId": "ees-sub-1", "eventType": "EAS_AVAILABILITY_CHANGE", "discoveredEas": [{"eas": {"easId": "5gms-as", "endPt": {"fqdn": "eas1.example"}}}]}"""
            socket.sendNotification("5", content)
            assertEquals("3GPP-WS-Notif-Seq: 5\r\n204 No Content\r\n\r\n", socket.nextFromEec())
            Thread.sleep(500)
            socket.sendNotification("5", content)
            assertEquals("3GPP-WS-Notif-Seq: 5\r\n204 No Content\r\n\r\n", socket.nextFromEec())
            assertEquals(2, delivered.size)
            clients.unsubscribe(1, id, "credentials")
        } finally {
            socket.close()
        }
    }
}
