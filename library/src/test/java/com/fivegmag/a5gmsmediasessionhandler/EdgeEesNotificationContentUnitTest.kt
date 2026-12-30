package com.fivegmag.a5gmsmediasessionhandler

import android.os.Messenger
import com.fivegmag.a5gmscommonlibrary.helpers.EecServices
import com.fivegmag.a5gmsmediasessionhandler.controller.EdgeAcOutcome
import com.fivegmag.a5gmsmediasessionhandler.controller.EdgeApplicationClients
import com.fivegmag.a5gmsmediasessionhandler.controller.EdgeController
import com.fivegmag.a5gmsmediasessionhandler.controller.ServicesNotification
import com.fivegmag.a5gmsmediasessionhandler.controller.ServicesSubscriptionRequest
import com.google.gson.JsonParser
import io.mockk.mockk
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * What of an EAS discovery notification of the Edge Enabler Server reaches the Application Client (clause 8.5.2.3.3 of TS 23.558 and clause 6.3.5.2.5 of
 * TS 24.558; table 8.14.3.14-1 of TS 23.558; case 81b5b6e028a0 of ProjectTrackers issue 249): the EAS profiles of the notification of the EEC services. The ECS, the
 * EES and the WebSocket of the notifications are doubles.
 */
class EdgeEesNotificationContentUnitTest {
    private val ecs = EdgeServerDouble()
    private val ees = EdgeServerDouble()
    private val socket = NotificationSocketDouble()
    private val edge = EdgeController(OkHttpClient()).also {
        it.ecsApiRoot = ecs.apiRoot
        it.eecId = "eec-1"
        it.background = { task -> task.run() }
    }
    private val clients = EdgeApplicationClients(edge)
    private val profile = """{"acId": "com.example.player", "acType": "media"}"""
    private val subscriptions = "/eees-easdiscovery/v1/subscriptions"
    private val notificationDetails = mockk<Messenger>()
    private val delivered = LinkedBlockingQueue<ServicesNotification>()

    @After
    fun stopDoubles() {
        ecs.close()
        ees.close()
        socket.close()
    }

    private fun eas(id: String, host: String) = """{"eas": {"easId": "$id", "endPt": {"fqdn": "$host"}, "provId": "provider-1"}, "lifeTime": "2027-01-01T00:00:00Z"}"""

    private fun notification(vararg found: String) =
        """{"subId": "ees-sub-1", "eventType": "EAS_AVAILABILITY_CHANGE", "discoveredEas": [${found.joinToString(",")}]}"""

    private fun followed() {
        ecs.answer(
            "POST", "/eecs-serviceprovisioning/v1/request",
            EdgeServerDouble.Response(200, """{"ednCnfgInfo": [{"eess": [{"eesId": "ees-0", "endPt": {"uri": "${ees.apiRoot}"}, "eecRegConf": false}]}]}""")
        )
        ees.answer(
            "POST", subscriptions,
            EdgeServerDouble.Response(
                201, """{"eecId": "eec-1", "websockNotifConfig": {"websocketUri": "${socket.uri}", "requestWebsocketUri": true}, "suppFeat": "3"}""",
                "${ees.apiRoot}$subscriptions/ees-sub-1"
            )
        )
        ees.answer("DELETE", "$subscriptions/ees-sub-1", EdgeServerDouble.Response(204))
        val outcome = clients.subscribe(1, notificationDetails, ServicesSubscriptionRequest(profile, "credentials", null, listOf(EecServices.EAS_DISCOVERY)))
        clients.follow((outcome as EdgeAcOutcome.Success).value.subscriptionId) { delivered.add(it) }
        assertTrue(socket.awaitOpen())
    }

    // the FQDN of the endpoint of each EAS profile of the notification (null for an element that has no EAS profile)
    private fun fqdns(notified: ServicesNotification): List<String?> =
        JsonParser().parse(notified.easProfiles).asJsonArray.map { element ->
            element.asJsonObject.get("eas")?.takeIf { it.isJsonObject }?.asJsonObject?.getAsJsonObject("endPt")?.get("fqdn")?.asString
        }

    // the EAS profile is the one information element that a DiscoveredEas must have (table 6.3.5.2.5-1 and the DiscoveredEas of the OpenAPI file): an element
    // without it is no EAS profile, so the list of the notification of the EEC services does not have it (the answer of an EAS discovery request leaves it out too)
    @Test
    fun case_81b5b6e028a0_anElementOfANotificationWithoutAnEasProfileIsLeftOutOfTheEasProfilesOfTheAc() {
        followed()
        socket.sendNotification("1", notification("""{"lifeTime": "2027-01-01T00:00:00Z"}""", eas("5gms-as", "eas7.example")))
        assertEquals(listOf("eas7.example"), fqdns(delivered.poll(10, TimeUnit.SECONDS)!!))
    }

    // a notification that has no EAS profile at all has nothing to tell the AC
    @Test
    fun case_81b5b6e028a0_aNotificationWithoutAnyEasProfileIsNotNotifiedToTheAc() {
        followed()
        socket.sendNotification("1", notification("""{"lifeTime": "2027-01-01T00:00:00Z"}""", "\"not an object\""))
        socket.sendNotification("2", notification(eas("5gms-as", "eas8.example")))
        assertEquals(listOf("eas8.example"), fqdns(delivered.poll(10, TimeUnit.SECONDS)!!))
        assertEquals(0, delivered.size)
    }
}
