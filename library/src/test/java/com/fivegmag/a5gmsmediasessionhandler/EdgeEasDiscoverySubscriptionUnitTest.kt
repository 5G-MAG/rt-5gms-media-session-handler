package com.fivegmag.a5gmsmediasessionhandler

import com.fivegmag.a5gmsmediasessionhandler.controller.EasDiscoveryEvent
import com.fivegmag.a5gmsmediasessionhandler.controller.EdgeEnablerClient
import com.fivegmag.a5gmsmediasessionhandler.controller.EdgeProtocolException
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * The EEC subscribes at an Edge Enabler Server to EAS discovery information and receives the notifications (Eees_EASDiscovery_Subscribe,
 * Eees_EASDiscovery_Notify, Eees_EASDiscovery_UpdateSubscription and Eees_EASDiscovery_Unsubscribe of TS 24.558, clauses 5.3.2.3 to 5.3.2.6; clause 8.5.2.3
 * of TS 23.558; case 81b5b6e028a0 of ProjectTrackers issue 249). The EEC cannot be reached by an HTTP request of the Edge Enabler Server, so it asks for the
 * delivery of the notifications over a WebSocket that it opens itself (the feature Notification_websocket of clause 6.3.7 of TS 24.558, clause 5.2.5.4 of
 * TS 29.122). The Edge Enabler Server is a double, and so is the WebSocket peer.
 */
class EdgeEasDiscoverySubscriptionUnitTest {
    private val ees = EdgeServerDouble()
    private val socket = NotificationSocketDouble()
    private val client = EdgeEnablerClient(OkHttpClient(), "eec-1")
    private val subscriptions = "/eees-easdiscovery/v1/subscriptions"

    @After
    fun stopServers() {
        ees.close()
        socket.close()
    }

    private val websocketUri get() = socket.uri

    private fun created(websocketUri: String? = this.websocketUri, expTime: String? = "2027-01-01T00:00:00Z", id: String = "sub-1") {
        val config = websocketUri?.let { """"websockNotifConfig": {"websocketUri": "$it", "requestWebsocketUri": true},""" }.orEmpty()
        val exp = expTime?.let { """"expTime": "$it",""" }.orEmpty()
        ees.answer(
            "POST", subscriptions,
            EdgeServerDouble.Response(201, """{"eecId": "eec-1", $exp $config "easEventType": "EAS_AVAILABILITY_CHANGE", "suppFeat": "3"}""", "${ees.apiRoot}$subscriptions/$id")
        )
        ees.answer("DELETE", "$subscriptions/$id", EdgeServerDouble.Response(204))
        ees.answer("PATCH", "$subscriptions/$id", EdgeServerDouble.Response(204))
    }

    private fun body(request: EdgeServerDouble.Request): JsonObject = JsonParser().parse(request.body).asJsonObject

    private fun notification(subId: String = "sub-1") =
        """{"subId": "$subId", "eventType": "EAS_AVAILABILITY_CHANGE", "discoveredEas": [{"eas": {"easId": "5gms-as", "endPt": {"fqdn": "eas1.example"}}}]}"""

    // clause 5.3.2.3.2 of TS 24.558: the EEC sends an HTTP POST on the EAS Discovery Subscriptions resource with the EasDiscoverySubscription
    @Test
    fun case_81b5b6e028a0_theSubscriptionRequestHasTheEecTheEventAndTheFilterAndAsksForAWebsocketUri() {
        created()
        val filter = JsonParser().parse("""{"easChars": [{"easId": "5gms-as"}]}""").asJsonObject
        val resource = client.subscribeEasDiscovery(ees.apiRoot, EasDiscoveryEvent.EAS_AVAILABILITY_CHANGE, filter)
        val sent = body(ees.requests.single())
        assertEquals("POST", ees.requests.single().method)
        assertEquals("eec-1", sent.get("eecId").asString)
        assertEquals("EAS_AVAILABILITY_CHANGE", sent.get("easEventType").asString)
        assertEquals(filter, sent.getAsJsonObject("easDiscoveryFilter"))
        assertNull(sent.get("easDynInfoFilter"))
        assertEquals(true, sent.getAsJsonObject("websockNotifConfig").get("requestWebsocketUri").asBoolean)
        assertNull(sent.get("notificationDestination"))
        assertEquals("${ees.apiRoot}$subscriptions/sub-1", resource.url)
        assertEquals(websocketUri, resource.websocketUri)
        assertEquals("2027-01-01T00:00:00Z", resource.expirationTime)
    }

    // clauses 6.3.7 of TS 24.558 and 5.2.5.4 of TS 29.122: the delivery over WebSocket is the feature 2 and needs the test event, the feature 1
    @Test
    fun case_81b5b6e028a0_theSubscriptionRequestNamesTheFeaturesOfTheWebsocketDeliveryAndAsksForTheTestNotification() {
        created()
        client.subscribeEasDiscovery(ees.apiRoot, EasDiscoveryEvent.EAS_AVAILABILITY_CHANGE, null)
        val sent = body(ees.requests.single())
        assertEquals("3", sent.get("suppFeat").asString)
        assertEquals(true, sent.get("requestTestNotification").asBoolean)
        assertNull(sent.get("easDiscoveryFilter"))
    }

    @Test
    fun case_81b5b6e028a0_theSubscriptionToEasDynamicInformationCarriesTheDynamicInformationFilter() {
        created()
        val filter = JsonParser().parse("""{"dynInfoFilter": [{"eecId": "5gms-as", "easStatus": true}]}""").asJsonObject
        client.subscribeEasDiscovery(ees.apiRoot, EasDiscoveryEvent.EAS_DYNAMIC_INFO_CHANGE, filter)
        val sent = body(ees.requests.single())
        assertEquals("EAS_DYNAMIC_INFO_CHANGE", sent.get("easEventType").asString)
        assertEquals(filter, sent.getAsJsonObject("easDynInfoFilter"))
        assertNull(sent.get("easDiscoveryFilter"))
    }

    // the Edge Enabler Server that gives no WebSocket URI cannot deliver the notifications to the EEC: the subscription is removed again
    @Test
    fun case_81b5b6e028a0_aResponseWithoutAWebsocketUriRemovesTheSubscriptionAndFails() {
        created(websocketUri = null)
        try {
            client.subscribeEasDiscovery(ees.apiRoot, EasDiscoveryEvent.EAS_AVAILABILITY_CHANGE, null)
            fail("no WebSocket URI")
        } catch (e: EdgeProtocolException) {
            assertTrue(e.message!!.contains("WebSocket"))
        }
        assertEquals(listOf("POST", "DELETE"), ees.requests.map { it.method })
        assertEquals("$subscriptions/sub-1", ees.requests[1].path)
    }

    // clause 5.3.2.3.2: an EES that needs the EEC registered rejects with 403 and the cause REGISTRATION_REQUIRED, which the caller acts on
    @Test
    fun case_81b5b6e028a0_aRefusedSubscriptionFailsWithTheStatusAndTheCause() {
        ees.answer("POST", subscriptions, EdgeServerDouble.Response(403, """{"status": 403, "cause": "REGISTRATION_REQUIRED"}"""))
        try {
            client.subscribeEasDiscovery(ees.apiRoot, EasDiscoveryEvent.EAS_AVAILABILITY_CHANGE, null)
            fail("refused")
        } catch (e: EdgeProtocolException) {
            assertEquals(403, e.status)
            assertEquals("REGISTRATION_REQUIRED", e.problemCause)
        }
    }

    // clause 5.3.2.6.2: the EEC sends an HTTP DELETE request to the resource of the subscription
    @Test
    fun case_81b5b6e028a0_unsubscribeDeletesTheResourceOfTheSubscription() {
        created()
        val resource = client.subscribeEasDiscovery(ees.apiRoot, EasDiscoveryEvent.EAS_AVAILABILITY_CHANGE, null)
        client.unsubscribe(resource.url)
        assertEquals(listOf("POST", "DELETE"), ees.requests.map { it.method })
        assertEquals("$subscriptions/sub-1", ees.requests[1].path)
    }

    // clause 5.3.2.5.2: the EEC sends an HTTP PATCH request with the EasDiscoverySubscriptionPatch, a JSON merge patch (clause 5.2.3 of TS 29.122)
    @Test
    fun case_81b5b6e028a0_renewingTheSubscriptionSendsAMergePatchWithTheExpirationTime() {
        created()
        val resource = client.subscribeEasDiscovery(ees.apiRoot, EasDiscoveryEvent.EAS_AVAILABILITY_CHANGE, null)
        client.renewSubscription(resource.url, "2027-02-01T00:00:00Z")
        val patch = ees.requests[1]
        assertEquals("PATCH", patch.method)
        assertEquals("$subscriptions/sub-1", patch.path)
        assertEquals("application/merge-patch+json", patch.contentType)
        assertEquals("""{"expTime":"2027-02-01T00:00:00Z"}""", patch.body)
    }

    // clause 5.2.5.4 of TS 29.122: the notification arrives in a binary frame, with the sequence number, the headers and the content; the EEC acknowledges it
    @Test
    fun case_81b5b6e028a0_aNotificationOfTheWebsocketReachesTheListenerAndIsAcknowledgedWithItsSequenceNumber() {
        val received = LinkedBlockingQueue<JsonObject>()
        val channel = client.openNotificationChannel(websocketUri) { received.add(it) }
        assertTrue(socket.awaitOpen())
        socket.sendNotification("0007", notification())
        val delivered = received.poll(10, TimeUnit.SECONDS)!!
        assertEquals("sub-1", delivered.get("subId").asString)
        assertEquals("5gms-as", delivered.getAsJsonArray("discoveredEas")[0].asJsonObject.getAsJsonObject("eas").get("easId").asString)
        assertEquals("3GPP-WS-Notif-Seq: 0007\r\n204 No Content\r\n\r\n", socket.nextFromEec())
        channel.close()
    }

    // clause 5.2.5.3 of TS 29.122: the test notification checks the delivery; it is acknowledged and is not an EAS discovery notification
    @Test
    fun case_81b5b6e028a0_theTestNotificationIsAcknowledgedAndNotPassedOn() {
        val received = LinkedBlockingQueue<JsonObject>()
        val channel = client.openNotificationChannel(websocketUri) { received.add(it) }
        assertTrue(socket.awaitOpen())
        socket.sendNotification("1", """{"subscription": "${ees.apiRoot}$subscriptions/sub-1"}""")
        socket.sendNotification("2", notification())
        assertEquals("3GPP-WS-Notif-Seq: 1\r\n204 No Content\r\n\r\n", socket.nextFromEec())
        assertEquals("sub-1", received.poll(10, TimeUnit.SECONDS)!!.get("subId").asString)
        assertEquals("3GPP-WS-Notif-Seq: 2\r\n204 No Content\r\n\r\n", socket.nextFromEec())
        assertEquals(0, received.size)
        channel.close()
    }

    // clause 5.2.5.4: a notification that is sent again with the same sequence number is a duplicate, which is acknowledged and passed on once
    @Test
    fun case_81b5b6e028a0_aNotificationWithTheSameSequenceNumberIsPassedOnOnce() {
        val received = LinkedBlockingQueue<JsonObject>()
        val channel = client.openNotificationChannel(websocketUri) { received.add(it) }
        assertTrue(socket.awaitOpen())
        socket.sendNotification("5", notification())
        socket.sendNotification("5", notification())
        socket.sendNotification("6", notification("sub-2"))
        assertEquals("sub-1", received.poll(10, TimeUnit.SECONDS)!!.get("subId").asString)
        assertEquals("sub-2", received.poll(10, TimeUnit.SECONDS)!!.get("subId").asString)
        assertEquals("3GPP-WS-Notif-Seq: 5\r\n204 No Content\r\n\r\n", socket.nextFromEec())
        assertEquals("3GPP-WS-Notif-Seq: 5\r\n204 No Content\r\n\r\n", socket.nextFromEec())
        assertEquals("3GPP-WS-Notif-Seq: 6\r\n204 No Content\r\n\r\n", socket.nextFromEec())
        assertEquals(0, received.size)
        channel.close()
    }

    // a frame that does not have the structure has no sequence number to acknowledge and is dropped; a notification whose content is not JSON gets the
    // status code of a request that cannot be understood, as the HTTP delivery would (clause 5.2.5.4 of TS 29.122, NOTE 5), and is not passed on
    @Test
    fun case_81b5b6e028a0_aFrameWithoutTheStructureIsDroppedAndContentThatIsNotJsonIsAnsweredWithBadRequest() {
        val received = LinkedBlockingQueue<JsonObject>()
        val channel = client.openNotificationChannel(websocketUri) { received.add(it) }
        assertTrue(socket.awaitOpen())
        socket.sendRaw("no sequence number here")
        socket.sendNotification("9", "not json")
        socket.sendNotification("10", notification())
        assertEquals("sub-1", received.poll(10, TimeUnit.SECONDS)!!.get("subId").asString)
        assertEquals("3GPP-WS-Notif-Seq: 9\r\n400 Bad Request\r\n\r\n", socket.nextFromEec())
        assertEquals("3GPP-WS-Notif-Seq: 10\r\n204 No Content\r\n\r\n", socket.nextFromEec())
        assertEquals(0, received.size)
        channel.close()
    }

    // the EEC that closes the channel (the subscription ends) closes the WebSocket
    @Test
    fun case_81b5b6e028a0_closingTheChannelClosesTheWebsocket() {
        val channel = client.openNotificationChannel(websocketUri) { }
        assertTrue(socket.awaitOpen())
        channel.close()
        assertTrue(socket.awaitClosed())
    }
}
