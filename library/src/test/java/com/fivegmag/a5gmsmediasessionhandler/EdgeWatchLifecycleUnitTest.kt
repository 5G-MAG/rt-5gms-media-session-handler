package com.fivegmag.a5gmsmediasessionhandler

import android.os.Messenger
import com.fivegmag.a5gmscommonlibrary.helpers.EecServices
import com.fivegmag.a5gmsmediasessionhandler.controller.EdgeAcOutcome
import com.fivegmag.a5gmsmediasessionhandler.controller.EdgeApplicationClients
import com.fivegmag.a5gmsmediasessionhandler.controller.EdgeController
import com.fivegmag.a5gmsmediasessionhandler.controller.ServicesSubscriptionRequest
import io.mockk.mockk
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What an EEC services subscription leaves at the Edge Enabler Server when it ends in the ways that no other test of the EDGE-5 API ends it (clauses 8.14.2.5.5
 * and 8.5.2.3.5 of TS 23.558; case 81b5b6e028a0 of ProjectTrackers issue 249): the Media Session Handler is reset when the last client unbinds, the AC unsubscribes
 * while the EEC is still asking the servers, and an EES gives a WebSocket URI that cannot be opened. The ECS, the EES and the WebSocket of the notifications are doubles.
 */
class EdgeWatchLifecycleUnitTest {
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
    private val discovery = "/eees-easdiscovery/v1/eas-profiles/request-discovery"
    private val notificationDetails = mockk<Messenger>()

    @After
    fun stopDoubles() {
        ecs.close()
        ees.close()
        socket.close()
    }

    private fun answerEcs() = ecs.answer(
        "POST", "/eecs-serviceprovisioning/v1/request",
        EdgeServerDouble.Response(200, """{"ednCnfgInfo": [{"eess": [{"eesId": "ees-0", "endPt": {"uri": "${ees.apiRoot}"}, "eecRegConf": false}]}]}""")
    )

    private fun answerSubscription(websocketUri: String) {
        ees.answer(
            "POST", subscriptions,
            EdgeServerDouble.Response(
                201, """{"eecId": "eec-1", "websockNotifConfig": {"websocketUri": "$websocketUri", "requestWebsocketUri": true}, "suppFeat": "3"}""",
                "${ees.apiRoot}$subscriptions/ees-sub-1"
            )
        )
        ees.answer("DELETE", "$subscriptions/ees-sub-1", EdgeServerDouble.Response(204))
    }

    private fun subscribed(): String {
        val request = ServicesSubscriptionRequest(profile, "credentials", null, listOf(EecServices.EAS_DISCOVERY))
        return (clients.subscribe(1, notificationDetails, request) as EdgeAcOutcome.Success).value.subscriptionId
    }

    private fun requests() = ees.requests.map { it.method + " " + it.path }

    // the service that has no client any more is reset: the subscriptions of the Application Clients end, and so do the subscriptions that the EEC made for them
    @Test
    fun case_81b5b6e028a0_resettingTheMediaSessionHandlerEndsTheEesSubscriptionAndItsChannel() {
        answerEcs()
        answerSubscription(socket.uri)
        clients.follow(subscribed()) { }
        assertTrue(socket.awaitOpen())
        clients.reset()
        assertEquals(listOf("POST $subscriptions", "DELETE $subscriptions/ees-sub-1"), requests())
        assertTrue(socket.awaitClosed())
        assertEquals(0, clients.subscriptionCount())
    }

    // the AC unsubscribes while the Edge Enabler Server answers the subscription request of the EEC: what the EEC made at the EES for it is ended at once
    @Test
    fun case_81b5b6e028a0_aSubscriptionThatEndsWhileTheEesIsAskedLeavesNothingAtTheEes() {
        answerEcs()
        answerSubscription(socket.uri)
        val id = subscribed()
        ees.onRequest = { if (it.method == "POST" && it.path == subscriptions) clients.unsubscribe(1, id, "credentials") }
        clients.follow(id) { }
        assertEquals(listOf("POST $subscriptions", "DELETE $subscriptions/ees-sub-1"), requests())
        assertTrue(socket.awaitOpen())
        assertTrue(socket.awaitClosed())
    }

    // the AC unsubscribes while the EEC asks the servers for the EAS of the subscription: the AC is not notified of what it finds
    @Test
    fun case_81b5b6e028a0_aSubscriptionThatEndsWhileTheEasDiscoveryRunsIsNotNotified() {
        answerEcs()
        ees.answer("POST", discovery, EdgeServerDouble.Response(200, """{"discoveredEas": [{"eas": {"easId": "5gms-as", "endPt": {"fqdn": "eas1.example"}}}]}"""))
        val id = subscribed()
        ees.onRequest = { if (it.path == discovery) clients.unsubscribe(1, id, "credentials") }
        assertNull(clients.execute(id))
    }

    // an EES that gives a WebSocket URI that cannot be opened cannot deliver the notifications: the subscription that it created is removed again
    @Test
    fun case_81b5b6e028a0_aWebsocketUriThatCannotBeOpenedRemovesTheEesSubscription() {
        answerEcs()
        answerSubscription("not a uri")
        clients.follow(subscribed()) { }
        assertEquals(listOf("POST $subscriptions", "DELETE $subscriptions/ees-sub-1"), requests())
    }
}
