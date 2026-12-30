package com.fivegmag.a5gmsmediasessionhandler

import android.os.Messenger
import com.fivegmag.a5gmscommonlibrary.helpers.EecServices
import com.fivegmag.a5gmsmediasessionhandler.controller.EdgeAcOutcome
import com.fivegmag.a5gmsmediasessionhandler.controller.EdgeApplicationClients
import com.fivegmag.a5gmsmediasessionhandler.controller.EdgeController
import com.fivegmag.a5gmsmediasessionhandler.controller.ServicesNotification
import com.fivegmag.a5gmsmediasessionhandler.controller.ServicesSubscriptionRequest
import com.fivegmag.a5gmsmediasessionhandler.controller.ServicesSubscriptionUpdateRequest
import io.mockk.mockk
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * The notifications that an EEC services subscription gives the Application Client after the AC updated it (clauses 8.14.2.5.4 and 8.14.3.16 of TS 23.558: the
 * response of the update lists the services that the EEC confirms to handle; case 81b5b6e028a0 of ProjectTrackers issue 249). An update ends the EAS discovery
 * subscriptions that the EEC made at the EES for the earlier state and makes new ones; the calls that end them run on a thread of their own, and until they have
 * run the channel of the earlier subscription still delivers. The ECS, the EES and the WebSockets of the notifications are doubles; the thread that ends the
 * subscriptions is held back by the test, which is what a slow EES does to it.
 */
class EdgeRetiredWatchUnitTest {
    private val ecs = EdgeServerDouble()
    private val ees = EdgeServerDouble()
    private val socket = NotificationSocketDouble()
    private val socket2 = NotificationSocketDouble()
    private val socket3 = NotificationSocketDouble()
    private val edge = EdgeController(OkHttpClient()).also {
        it.ecsApiRoot = ecs.apiRoot
        it.eecId = "eec-1"
        it.background = { task -> task.run() }
    }
    private val clients = EdgeApplicationClients(edge)
    private val profile = """{"acId": "com.example.player", "acType": "media"}"""
    private val filters = """[{"eecId": "5gms-as", "easStatus": true}]"""
    private val subscriptions = "/eees-easdiscovery/v1/subscriptions"
    private val notificationDetails = mockk<Messenger>()
    private val delivered = LinkedBlockingQueue<ServicesNotification>()
    private val ending = ArrayList<Runnable>()

    @After
    fun stopDoubles() {
        ending.forEach { it.run() }
        ecs.close()
        ees.close()
        socket.close()
        socket2.close()
        socket3.close()
    }

    private fun answerEcs() = ecs.answer(
        "POST", "/eecs-serviceprovisioning/v1/request",
        EdgeServerDouble.Response(200, """{"ednCnfgInfo": [{"eess": [{"eesId": "ees-0", "endPt": {"uri": "${ees.apiRoot}"}, "eecRegConf": false}]}]}""")
    )

    private fun eas(host: String) = """{"eas": {"easId": "5gms-as", "endPt": {"fqdn": "$host"}, "provId": "provider-1"}, "lifeTime": "2027-01-01T00:00:00Z"}"""

    private fun answerSubscription(id: String, websocket: NotificationSocketDouble, once: Boolean = false) {
        val response = EdgeServerDouble.Response(
            201, """{"eecId": "eec-1", "websockNotifConfig": {"websocketUri": "${websocket.uri}", "requestWebsocketUri": true}, "suppFeat": "3"}""",
            "${ees.apiRoot}$subscriptions/$id"
        )
        if (once) ees.answerOnce("POST", subscriptions, response) else ees.answer("POST", subscriptions, response)
        ees.answer("DELETE", "$subscriptions/$id", EdgeServerDouble.Response(204))
    }

    private fun notification(id: String, event: String, host: String) =
        """{"subId": "$id", "eventType": "$event", "discoveredEas": [${eas(host)}]}"""

    private fun ack(seq: String) = "3GPP-WS-Notif-Seq: $seq\r\n204 No Content\r\n\r\n"

    private fun subscribed(services: List<String>): String {
        val request = ServicesSubscriptionRequest(profile, "credentials", null, services, filters)
        return (clients.subscribe(1, notificationDetails, request) as EdgeAcOutcome.Success).value.subscriptionId
    }

    // the update leaves the AC without the EAS dynamic information service: the channel of its subscription at the EES that has not been closed yet must not
    // make the EEC notify the AC of it
    @Test
    fun case_81b5b6e028a0_aNotificationOfAServiceThatTheUpdateRemovedIsNotNotifiedWhileItsEesSubscriptionIsBeingEnded() {
        answerEcs()
        answerSubscription("av-1", socket, once = true)
        answerSubscription("dyn-1", socket2)
        val id = subscribed(listOf(EecServices.EAS_DISCOVERY, EecServices.EAS_DYNAMIC_INFORMATION))
        clients.follow(id) { delivered.add(it) }
        assertTrue(socket.awaitOpen())
        assertTrue(socket2.awaitOpen())
        edge.background = { task -> ending.add(task) }
        val updated = clients.updateSubscription(1, null, ServicesSubscriptionUpdateRequest(id, "credentials", listOf(EecServices.EAS_DISCOVERY), null, null, null))
        assertTrue(updated is EdgeAcOutcome.Success)
        assertEquals(2, ending.size)
        socket2.sendNotification("1", notification("dyn-1", "EAS_DYNAMIC_INFO_CHANGE", "eas3.example"))
        assertEquals(ack("1"), socket2.nextFromEec())
        assertEquals(0, delivered.size)
    }

    // the update gives the subscription other EAS characteristics: what the earlier subscription at the EES tells before it is closed is for the earlier
    // characteristics, and the AC is told what the new subscription tells
    @Test
    fun case_81b5b6e028a0_aNotificationOfTheEesSubscriptionThatTheUpdateReplacedIsNotNotifiedAndTheNewOneIs() {
        answerEcs()
        answerSubscription("av-1", socket)
        val id = subscribed(listOf(EecServices.EAS_DISCOVERY))
        clients.follow(id) { delivered.add(it) }
        assertTrue(socket.awaitOpen())
        edge.background = { task -> ending.add(task) }
        val updated = clients.updateSubscription(
            1, null, ServicesSubscriptionUpdateRequest(id, "credentials", listOf(EecServices.EAS_DISCOVERY), """[{"easId": "other"}]""", null)
        )
        assertTrue(updated is EdgeAcOutcome.Success)
        socket.sendNotification("1", notification("av-1", "EAS_AVAILABILITY_CHANGE", "eas7.example"))
        assertEquals(ack("1"), socket.nextFromEec())
        assertEquals(0, delivered.size)
        answerSubscription("av-2", socket3)
        edge.background = { task -> task.run() }
        clients.follow(id) { delivered.add(it) }
        assertTrue(socket3.awaitOpen())
        socket3.sendNotification("1", notification("av-2", "EAS_AVAILABILITY_CHANGE", "eas8.example"))
        assertEquals(id, delivered.poll(10, TimeUnit.SECONDS)!!.subscriptionId)
    }

    // the AC updates the subscription while the EEC asks the Edge Enabler Server for the subscription of the earlier state: the watch that follow gets from the
    // server afterwards is one of the earlier state, and the AC is not notified for it (a call that follows the services from the state of the update comes next)
    @Test
    fun case_81b5b6e028a0_aNotificationOfAWatchThatWasStartedBeforeTheUpdateIsNotNotified() {
        answerEcs()
        answerSubscription("av-1", socket)
        val id = subscribed(listOf(EecServices.EAS_DISCOVERY))
        ees.onRequest = {
            if (it.method == "POST" && it.path == subscriptions) {
                clients.updateSubscription(1, null, ServicesSubscriptionUpdateRequest(id, "credentials", listOf(EecServices.EAS_DISCOVERY), """[{"easId": "other"}]""", null))
            }
        }
        clients.follow(id) { delivered.add(it) }
        assertTrue(socket.awaitOpen())
        socket.sendNotification("1", notification("av-1", "EAS_AVAILABILITY_CHANGE", "eas7.example"))
        assertEquals(ack("1"), socket.nextFromEec())
        assertEquals(0, delivered.size)
    }
}
