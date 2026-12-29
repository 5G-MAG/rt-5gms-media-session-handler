package com.fivegmag.a5gmsmediasessionhandler

import android.os.Handler
import android.os.Messenger
import com.fivegmag.a5gmscommonlibrary.helpers.EdgeApplicationClientBundleKeys as Keys
import com.fivegmag.a5gmscommonlibrary.helpers.EdgeApplicationClientMessageTypes
import com.fivegmag.a5gmscommonlibrary.helpers.EecServices
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerBundleKeys
import com.fivegmag.a5gmscommonlibrary.models.EcsConfigurationInformation
import com.fivegmag.a5gmsmediasessionhandler.controller.AcRegistrationRequest
import com.fivegmag.a5gmsmediasessionhandler.controller.EdgeAcOutcome
import com.fivegmag.a5gmsmediasessionhandler.controller.EdgeApplicationClients
import com.fivegmag.a5gmsmediasessionhandler.controller.EdgeController
import com.fivegmag.a5gmsmediasessionhandler.controller.ServicesNotification
import com.fivegmag.a5gmsmediasessionhandler.controller.ServicesSubscriptionRequest
import com.fivegmag.a5gmsmediasessionhandler.controller.ServicesSubscriptionUpdateRequest
import com.fivegmag.a5gmsmediasessionhandler.models.ClientSessionData
import com.fivegmag.a5gmsmediasessionhandler.service.IncomingMessageHandler
import com.fivegmag.a5gmsmediasessionhandler.service.OutgoingMessageHandler
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.mockk.mockk
import io.mockk.verify
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Before
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Properties
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * The EEC services subscription of an Application Client follows the events at the Edge Enabler Server (clauses 8.14.1, 8.14.2.5.2 step 4 and 8.14.2.5.3
 * of TS 23.558, with clause 8.5.2.3: the subscribe-notify model of the EAS discovery; case 81b5b6e028a0 of ProjectTrackers issue 249): the EEC creates an
 * EAS discovery subscription at the EES for the EAS availability change, receives the EAS discovery notification, and notifies the AC with the EAS
 * profiles of it. The ECS, the EES and the WebSocket of the notifications are doubles.
 */
class EdgeAcServicesEventsUnitTest {
    private val ecs = EdgeServerDouble()
    private val ees = EdgeServerDouble()
    private val ees2 = EdgeServerDouble()
    private val socket = NotificationSocketDouble()
    private val socket2 = NotificationSocketDouble()
    private val edge = EdgeController(OkHttpClient()).also {
        it.ecsApiRoot = ecs.apiRoot
        it.eecId = "eec-1"
        it.background = { task -> task.run() }
    }
    private val clients = EdgeApplicationClients(edge)
    private val profile = """{"acId": "com.example.player", "acType": "media", "prefEcsps": ["ecsp-1"]}"""
    private val provisioning = "/eecs-serviceprovisioning/v1/request"
    private val registration = "/eees-eecregistration/v1/registrations"
    private val discovery = "/eees-easdiscovery/v1/eas-profiles/request-discovery"
    private val subscriptions = "/eees-easdiscovery/v1/subscriptions"
    private val notificationDetails = mockk<Messenger>()
    private val delivered = LinkedBlockingQueue<ServicesNotification>()

    @After
    fun stopDoubles() {
        ecs.close()
        ees.close()
        ees2.close()
        socket.close()
        socket2.close()
    }

    private fun answerEcs(vararg servers: Pair<EdgeServerDouble, Boolean>) = ecs.answer(
        "POST", provisioning,
        EdgeServerDouble.Response(200, """{"ednCnfgInfo": [{"eess": [${
            servers.withIndex().joinToString(",") { (i, s) -> """{"eesId": "ees-$i", "endPt": {"uri": "${s.first.apiRoot}"}, "eecRegConf": ${s.second}}""" }
        }]}]}""")
    )

    private fun answerRegistration(server: EdgeServerDouble, id: String = "ctx-1") {
        server.answer("POST", registration, EdgeServerDouble.Response(201, """{"eecId": "eec-1", "eecCntxId": "$id"}""", "${server.apiRoot}$registration/$id"))
        server.answer("DELETE", "$registration/$id", EdgeServerDouble.Response(204))
    }

    private fun eas(id: String, host: String) = """{"eas": {"easId": "$id", "endPt": {"fqdn": "$host"}, "provId": "provider-1"}, "lifeTime": "2027-01-01T00:00:00Z"}"""

    private fun answerDiscovery(server: EdgeServerDouble, vararg found: String) =
        server.answer("POST", discovery, EdgeServerDouble.Response(200, """{"discoveredEas": [${found.joinToString(",")}]}"""))

    private fun answerSubscription(server: EdgeServerDouble, websocket: NotificationSocketDouble?, id: String = "ees-sub-1") {
        val config = websocket?.let { """"websockNotifConfig": {"websocketUri": "${it.uri}", "requestWebsocketUri": true},""" }.orEmpty()
        server.answer(
            "POST", subscriptions,
            EdgeServerDouble.Response(201, """{"eecId": "eec-1", $config "easEventType": "EAS_AVAILABILITY_CHANGE", "suppFeat": "3"}""", "${server.apiRoot}$subscriptions/$id")
        )
        server.answer("DELETE", "$subscriptions/$id", EdgeServerDouble.Response(204))
    }

    private fun notification(subId: String = "ees-sub-1", vararg found: String) =
        """{"subId": "$subId", "eventType": "EAS_AVAILABILITY_CHANGE", "discoveredEas": [${found.joinToString(",")}]}"""

    private fun body(request: EdgeServerDouble.Request): JsonObject = JsonParser().parse(request.body).asJsonObject

    private fun subscribed(easCharacteristics: String? = null, services: List<String> = listOf(EecServices.EAS_DISCOVERY)): String {
        val outcome = clients.subscribe(1, notificationDetails, ServicesSubscriptionRequest(profile, "credentials", easCharacteristics, services))
        return (outcome as EdgeAcOutcome.Success).value.subscriptionId
    }

    private fun follow(id: String) = clients.follow(id) { delivered.add(it) }

    // step 4 of clause 8.14.2.5.2: the EEC executes the EAS discovery service of the subscription; the EES that the ECS gave is subscribed at with the
    // AC profile and the EAS characteristics of the subscription, for the event of the EAS availability
    @Test
    fun case_81b5b6e028a0_theEasDiscoveryServiceSubscribesAtTheEesForTheEasAvailabilityChange() {
        answerEcs(ees to false)
        answerSubscription(ees, socket)
        val id = subscribed(easCharacteristics = """[{"easId": "5gms-as"}]""")
        follow(id)
        val sent = body(ees.requests.single { it.path == subscriptions })
        assertEquals("EAS_AVAILABILITY_CHANGE", sent.get("easEventType").asString)
        val filter = sent.getAsJsonObject("easDiscoveryFilter")
        assertEquals("com.example.player", filter.getAsJsonArray("acChars")[0].asJsonObject.getAsJsonObject("acProf").get("acId").asString)
        assertNull(filter.getAsJsonArray("acChars")[0].asJsonObject.getAsJsonObject("acProf").get("prefEcsps"))
        assertEquals("5gms-as", filter.getAsJsonArray("easChars")[0].asJsonObject.get("easId").asString)
        assertEquals("com.example.player", body(ecs.requests.single()).getAsJsonArray("acProfs")[0].asJsonObject.get("acId").asString)
    }

    // clause 8.14.2.5.3 steps 1 and 2: an event at the EEC that satisfies the trigger conditions makes the EEC send the EEC services notification to the AC;
    // the event is the EAS discovery notification of the EES, and the notification has the subscription ID of the AC, not the one of the EES
    @Test
    fun case_81b5b6e028a0_anEasDiscoveryNotificationOfTheEesIsNotifiedToTheAcWithTheEasProfiles() {
        answerEcs(ees to false)
        answerSubscription(ees, socket)
        val id = subscribed()
        follow(id)
        assertTrue(socket.awaitOpen())
        socket.sendNotification("1", notification("ees-sub-1", eas("5gms-as", "eas7.example")))
        val notified = delivered.poll(10, TimeUnit.SECONDS)!!
        assertEquals(id, notified.subscriptionId)
        assertSame(notificationDetails, notified.notificationDetails)
        assertEquals(EecServices.EAS_DISCOVERY, notified.service)
        val list = JsonParser().parse(notified.easProfiles).asJsonArray
        assertEquals("eas7.example", list[0].asJsonObject.getAsJsonObject("eas").getAsJsonObject("endPt").get("fqdn").asString)
        assertEquals("2027-01-01T00:00:00Z", list[0].asJsonObject.get("lifeTime").asString)
        assertEquals(setOf("eas", "lifeTime"), list[0].asJsonObject.keySet())
    }

    // a notification of another subscription of the EES is not one of this subscription
    @Test
    fun case_81b5b6e028a0_aNotificationOfAnotherEesSubscriptionIsNotNotified() {
        answerEcs(ees to false)
        answerSubscription(ees, socket)
        follow(subscribed())
        assertTrue(socket.awaitOpen())
        socket.sendNotification("1", notification("other-subscription", eas("5gms-as", "eas8.example")))
        socket.sendNotification("2", notification("ees-sub-1", eas("5gms-as", "eas7.example")))
        assertEquals("eas7.example", JsonParser().parse(delivered.poll(10, TimeUnit.SECONDS)!!.easProfiles).asJsonArray[0].asJsonObject
            .getAsJsonObject("eas").getAsJsonObject("endPt").get("fqdn").asString)
        assertEquals(0, delivered.size)
    }

    // clause 8.5.2.3.2: the EEC that the EES needs registered is registered before the subscription, with its AC profile, and stays registered while the
    // subscription lasts; clause 8.14.2.5.5: the unsubscribe ends the EES subscription and the registration
    @Test
    fun case_81b5b6e028a0_theRegistrationAndTheEesSubscriptionLastUntilTheAcUnsubscribes() {
        answerEcs(ees to true)
        answerRegistration(ees)
        answerSubscription(ees, socket)
        val id = subscribed()
        follow(id)
        assertEquals(listOf("POST", "POST"), ees.requests.map { it.method })
        assertEquals(listOf(registration, subscriptions), ees.requests.map { it.path })
        assertEquals("com.example.player", body(ees.requests[0]).getAsJsonArray("acProfs")[0].asJsonObject.get("acId").asString)
        assertTrue(clients.unsubscribe(1, id, "credentials") is EdgeAcOutcome.Success)
        assertEquals(listOf("POST", "POST", "DELETE", "DELETE"), ees.requests.map { it.method })
        assertEquals("$subscriptions/ees-sub-1", ees.requests[2].path)
        assertEquals("$registration/ctx-1", ees.requests[3].path)
        assertTrue(socket.awaitClosed())
    }

    // clause 5.3.2.3.2 of TS 24.558: an EES that rejects the subscription with REGISTRATION_REQUIRED gets the registration of the EEC before the request is sent again
    @Test
    fun case_81b5b6e028a0_anEesThatNeedsTheRegistrationAfterAllGetsItBeforeTheSubscriptionIsSentAgain() {
        answerEcs(ees to false)
        ees.answerOnce("POST", subscriptions, EdgeServerDouble.Response(403, """{"status": 403, "cause": "REGISTRATION_REQUIRED"}"""))
        answerRegistration(ees)
        answerSubscription(ees, socket)
        val id = subscribed()
        follow(id)
        assertEquals(listOf(subscriptions, registration, subscriptions), ees.requests.map { it.path })
        assertEquals("com.example.player", body(ees.requests[1]).getAsJsonArray("acProfs")[0].asJsonObject.get("acId").asString)
        clients.unsubscribe(1, id, "credentials")
        assertEquals("$registration/ctx-1", ees.requests.last().path)
    }

    // the EES that gives no WebSocket URI cannot deliver the notifications: the next EES is tried, and the registration that was made is ended
    @Test
    fun case_81b5b6e028a0_anEesThatGivesNoWebsocketUriLeavesTheNextEesToBeTried() {
        answerEcs(ees to true, ees2 to false)
        answerRegistration(ees)
        answerSubscription(ees, null)
        answerSubscription(ees2, socket2, "ees2-sub")
        val id = subscribed()
        follow(id)
        assertEquals(listOf(registration, subscriptions, "$subscriptions/ees-sub-1", "$registration/ctx-1"), ees.requests.map { it.path })
        assertTrue(socket2.awaitOpen())
        socket2.sendNotification("1", notification("ees2-sub", eas("5gms-as", "eas9.example")))
        assertNotNull(delivered.poll(10, TimeUnit.SECONDS))
    }

    // clause 8.14.2.5.4: the subscription update makes the EEC execute the services again, which gives the subscription at the EES a new state
    @Test
    fun case_81b5b6e028a0_aSubscriptionUpdateEndsTheEesSubscriptionAndCreatesTheNextOne() {
        answerEcs(ees to false)
        answerSubscription(ees, socket)
        val id = subscribed()
        follow(id)
        answerSubscription(ees, socket2, "ees-sub-2")
        val updated = clients.updateSubscription(
            1, null, ServicesSubscriptionUpdateRequest(id, "credentials", listOf(EecServices.EAS_DISCOVERY), """[{"easId": "other"}]""", null)
        )
        assertTrue(updated is EdgeAcOutcome.Success)
        // the subscription at the EES that the old state of the AC subscription made is ended by the update itself, before the services are followed again
        assertTrue(socket.awaitClosed())
        follow(id)
        val methods = ees.requests.map { it.method + " " + it.path }
        assertEquals(listOf("POST $subscriptions", "DELETE $subscriptions/ees-sub-1", "POST $subscriptions"), methods)
        assertEquals("other", body(ees.requests[2]).getAsJsonObject("easDiscoveryFilter").getAsJsonArray("easChars")[0].asJsonObject.get("easId").asString)
    }

    // a client that unregisters from the Media Session Handler leaves no subscription at the EES
    @Test
    fun case_81b5b6e028a0_aClientThatUnregistersLeavesNoEesSubscription() {
        answerEcs(ees to false)
        answerSubscription(ees, socket)
        follow(subscribed())
        clients.unregisterClient(1)
        assertEquals("DELETE", ees.requests.last().method)
        assertEquals("$subscriptions/ees-sub-1", ees.requests.last().path)
        assertTrue(socket.awaitClosed())
    }

    // the services of a subscription that does not exist any more are not followed
    @Test
    fun case_81b5b6e028a0_aSubscriptionThatHasEndedIsNotFollowed() {
        answerEcs(ees to false)
        answerSubscription(ees, socket)
        val id = subscribed()
        clients.unsubscribe(1, id, "credentials")
        follow(id)
        assertEquals(0, ecs.requests.size)
        assertEquals(0, ees.requests.size)
    }

    // the ECS information that the AC gave when it registered is asked for the EES, as the EAS discovery does
    @Test
    fun case_81b5b6e028a0_theEcsThatTheAcGaveIsAskedForTheEesOfTheSubscription() {
        val ecsOfTheAc = EdgeServerDouble()
        try {
            clients.register(1, AcRegistrationRequest(profile, "credentials", null, null, listOf(EcsConfigurationInformation(ecsOfTheAc.apiRoot))))
            ecsOfTheAc.answer(
                "POST", provisioning,
                EdgeServerDouble.Response(200, """{"ednCnfgInfo": [{"eess": [{"eesId": "ees-0", "endPt": {"uri": "${ees.apiRoot}"}, "eecRegConf": false}]}]}""")
            )
            answerSubscription(ees, socket)
            follow(subscribed())
            assertEquals(0, ecs.requests.size)
            assertEquals(1, ecsOfTheAc.requests.size)
            assertEquals(1, ees.requests.count { it.path == subscriptions })
        } finally {
            ecsOfTheAc.close()
        }
    }

    // no clause gives the window of the duplicates and the interval of the PING frames of the channel (clause 5.2.5.4 of TS 29.122 says configurable and
    // periodic): they are properties of the device, in seconds, and a value that is not a positive number leaves the default
    @Test
    fun case_81b5b6e028a0_theDuplicateWindowAndThePingIntervalOfTheChannelAreProperties() {
        val configured = EdgeController(OkHttpClient())
        assertEquals(60_000L, configured.notificationDuplicateWindowMillis)
        assertEquals(30_000L, configured.notificationPingIntervalMillis)
        configured.initialize(
            Properties().apply {
                setProperty("edgeNotificationDuplicateInterval", "5")
                setProperty("edgeNotificationPingInterval", "7")
            }
        ) { null }
        assertEquals(5_000L, configured.notificationDuplicateWindowMillis)
        assertEquals(7_000L, configured.notificationPingIntervalMillis)
        val unchanged = EdgeController(OkHttpClient())
        unchanged.initialize(
            Properties().apply {
                setProperty("edgeNotificationDuplicateInterval", "0")
                setProperty("edgeNotificationPingInterval", "soon")
            }
        ) { null }
        assertEquals(60_000L, unchanged.notificationDuplicateWindowMillis)
        assertEquals(30_000L, unchanged.notificationPingIntervalMillis)
    }

    // ---- the messages of the Messenger of the Media Session Handler

    private val recorder = BundleRecorder()
    private val outgoing = mockk<OutgoingMessageHandler>(relaxed = true)
    private val sessions = HashMap<Int, ClientSessionData>()
    private val handler = IncomingMessageHandler(sessions, outgoing)
    private val replyTo = Messenger(null as Handler?)

    @Before
    fun startHandler() {
        recorder.start()
        handler.initialize(Properties().apply {
            setProperty("defaultServiceAccessInformationTimerInterval", "3600")
            setProperty("edgeConfigurationServer", ecs.apiRoot)
        })
    }

    @After
    fun stopHandler() {
        handler.reset()
        recorder.stop()
    }

    // the subscribe message is answered first; the EEC then follows the service at the EES, and the event that the EES notifies reaches the AC as the
    // EEC services notification of the Messenger, with the subscription ID of the AC and the EAS profiles
    @Test
    fun case_81b5b6e028a0_theSubscribeMessageIsAnsweredAndAnEventOfTheEesIsNotifiedToTheAcWithTheEasProfiles() {
        answerEcs(ees to false)
        answerSubscription(ees, socket)
        recorder.clear()
        handler.IncomingHandler().handleMessage(
            edgeMessage(
                EdgeApplicationClientMessageTypes.SERVICES_SUBSCRIBE, replyTo,
                Keys.AC_PROFILE to profile, Keys.SECURITY_CREDENTIALS to "credentials", Keys.REQUESTED_EEC_SERVICES to listOf(EecServices.EAS_DISCOVERY)
            )
        )
        verify(timeout = 10000, exactly = 1) { outgoing.sendMessage(EdgeApplicationClientMessageTypes.SERVICES_SUBSCRIBE_REPLY, any(), replyTo) }
        assertEquals(true, recorder.values[SessionHandlerBundleKeys.SUCCEEDED])
        val id = recorder.values[Keys.SUBSCRIPTION_ID] as String
        assertTrue(socket.awaitOpen())
        recorder.clear()
        socket.sendNotification("1", notification("ees-sub-1", eas("5gms-as", "eas7.example")))
        verify(timeout = 10000, exactly = 1) { outgoing.sendMessage(EdgeApplicationClientMessageTypes.SERVICES_NOTIFY, any(), replyTo) }
        assertEquals(id, recorder.values[Keys.SUBSCRIPTION_ID])
        val list = JsonParser().parse(recorder.values[Keys.EAS_PROFILES] as String).asJsonArray
        assertEquals("eas7.example", list[0].asJsonObject.getAsJsonObject("eas").getAsJsonObject("endPt").get("fqdn").asString)
    }
}
