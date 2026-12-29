package com.fivegmag.a5gmsmediasessionhandler

import android.os.Handler
import android.os.Messenger
import com.fivegmag.a5gmscommonlibrary.helpers.EdgeApplicationClientBundleKeys as Keys
import com.fivegmag.a5gmscommonlibrary.helpers.EdgeApplicationClientMessageTypes
import com.fivegmag.a5gmscommonlibrary.helpers.EecServices
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerBundleKeys
import com.fivegmag.a5gmsmediasessionhandler.controller.EdgeAcOutcome
import com.fivegmag.a5gmsmediasessionhandler.controller.EdgeApplicationClients
import com.fivegmag.a5gmsmediasessionhandler.controller.EdgeController
import com.fivegmag.a5gmsmediasessionhandler.controller.ServicesNotification
import com.fivegmag.a5gmsmediasessionhandler.controller.ServicesSubscriptionRequest
import com.fivegmag.a5gmsmediasessionhandler.controller.ServicesSubscriptionResponse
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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Properties
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * The EAS dynamic information service of the EEC services subscription of the EDGE-5 API (clauses 8.14.2.5.2, 8.14.3.12, 8.14.3.13, 8.14.3.14 and 8.14.3.15
 * of TS 23.558, with clause 8.5.2.3: the subscription for the change of the EAS dynamic information; case 81b5b6e028a0 of ProjectTrackers issue 249): an AC
 * that requires the service gives the list of EAS dynamic information filters, the EEC confirms the service, subscribes at the EES for the event
 * EAS_DYNAMIC_INFO_CHANGE with the filters and notifies the AC with the EAS profiles of the notification of the EES. The ECS, the EES and the WebSocket of the
 * notifications are doubles.
 */
class EdgeAcEasDynamicInformationUnitTest {
    private val ecs = EdgeServerDouble()
    private val ees = EdgeServerDouble()
    private val socket = NotificationSocketDouble()
    private val socket2 = NotificationSocketDouble()
    private val edge = EdgeController(OkHttpClient()).also {
        it.ecsApiRoot = ecs.apiRoot
        it.eecId = "eec-1"
        it.background = { task -> task.run() }
    }
    private val clients = EdgeApplicationClients(edge)
    private val profile = """{"acId": "com.example.player", "acType": "media"}"""
    private val filters = """[{"eecId": "5gms-as", "easStatus": true, "easDesc": true}]"""
    private val provisioning = "/eecs-serviceprovisioning/v1/request"
    private val discovery = "/eees-easdiscovery/v1/eas-profiles/request-discovery"
    private val subscriptions = "/eees-easdiscovery/v1/subscriptions"
    private val notificationDetails = mockk<Messenger>()
    private val delivered = LinkedBlockingQueue<ServicesNotification>()

    @After
    fun stopDoubles() {
        ecs.close()
        ees.close()
        socket.close()
        socket2.close()
    }

    private fun answerEcs() = ecs.answer(
        "POST", provisioning,
        EdgeServerDouble.Response(200, """{"ednCnfgInfo": [{"eess": [{"eesId": "ees-0", "endPt": {"uri": "${ees.apiRoot}"}, "eecRegConf": false}]}]}""")
    )

    private fun eas(id: String, host: String) = """{"eas": {"easId": "$id", "endPt": {"fqdn": "$host"}, "provId": "provider-1"}, "lifeTime": "2027-01-01T00:00:00Z"}"""

    private fun answerSubscription(id: String, websocket: NotificationSocketDouble, once: Boolean = false) {
        val response = EdgeServerDouble.Response(
            201, """{"eecId": "eec-1", "websockNotifConfig": {"websocketUri": "${websocket.uri}", "requestWebsocketUri": true}, "suppFeat": "3"}""",
            "${ees.apiRoot}$subscriptions/$id"
        )
        if (once) ees.answerOnce("POST", subscriptions, response) else ees.answer("POST", subscriptions, response)
        ees.answer("DELETE", "$subscriptions/$id", EdgeServerDouble.Response(204))
    }

    private fun notification(id: String, event: String, vararg found: String) =
        """{"subId": "$id", "eventType": "$event", "discoveredEas": [${found.joinToString(",")}]}"""

    private fun body(request: EdgeServerDouble.Request): JsonObject = JsonParser().parse(request.body).asJsonObject

    private fun request(services: List<String>, dynamicFilters: String? = filters) =
        ServicesSubscriptionRequest(profile, "credentials", null, services, dynamicFilters)

    private fun created(outcome: EdgeAcOutcome<ServicesSubscriptionResponse>) = (outcome as EdgeAcOutcome.Success).value
    private fun cause(outcome: EdgeAcOutcome<*>) = (outcome as EdgeAcOutcome.Failure).cause

    // table 8.14.3.13-1: the EEC confirms the services that it will handle; the EAS dynamic information service is one of them
    @Test
    fun case_81b5b6e028a0_theResponseConfirmsTheEasDynamicInformationService() {
        val response = created(clients.subscribe(1, notificationDetails, request(listOf(EecServices.EAS_DYNAMIC_INFORMATION))))
        assertEquals(listOf(EecServices.EAS_DYNAMIC_INFORMATION), response.confirmedServices)
    }

    @Test
    fun case_81b5b6e028a0_bothServicesAreConfirmedInTheOrderOfTheRequest() {
        val response = created(clients.subscribe(1, notificationDetails, request(listOf(EecServices.EAS_DYNAMIC_INFORMATION, EecServices.EAS_DISCOVERY, EecServices.ACR))))
        assertEquals(listOf(EecServices.EAS_DYNAMIC_INFORMATION, EecServices.EAS_DISCOVERY), response.confirmedServices)
    }

    // table 8.14.3.12-1: the list of EAS dynamic information filters of the service is mandatory (M), and the filters are those of table 8.5.3.4-2 (an EAS ID each)
    @Test
    fun case_81b5b6e028a0_aRequestForTheServiceWithoutTheFiltersFailsAndCreatesNoSubscription() {
        assertTrue(cause(clients.subscribe(1, notificationDetails, request(listOf(EecServices.EAS_DYNAMIC_INFORMATION), null))).contains("EAS dynamic information filters"))
        assertEquals(0, clients.subscriptionCount())
    }

    @Test
    fun case_81b5b6e028a0_filtersThatAreNotAListOfFiltersWithAnEasIdFail() {
        for (bad in listOf("not json", "[]", """{"eecId": "5gms-as"}""", """[{"easStatus": true}]""", """["5gms-as"]""")) {
            assertTrue(bad, cause(clients.subscribe(1, notificationDetails, request(listOf(EecServices.EAS_DYNAMIC_INFORMATION), bad))).contains("EAS dynamic information filters"))
        }
        assertEquals(0, clients.subscriptionCount())
    }

    // the filters belong to the service: a request for the EAS discovery alone does not need them
    @Test
    fun case_81b5b6e028a0_theEasDiscoveryAloneNeedsNoDynamicInformationFilters() {
        assertEquals(listOf(EecServices.EAS_DISCOVERY), created(clients.subscribe(1, notificationDetails, request(listOf(EecServices.EAS_DISCOVERY), null))).confirmedServices)
    }

    // clause 8.5.2.3.2: the subscription at the EES is for the event of the EAS dynamic information change, with the filters as the AC gave them
    @Test
    fun case_81b5b6e028a0_theEesIsSubscribedAtForTheEasDynamicInformationChangeWithTheFilters() {
        answerEcs()
        answerSubscription("dyn-1", socket)
        val id = created(clients.subscribe(1, notificationDetails, request(listOf(EecServices.EAS_DYNAMIC_INFORMATION)))).subscriptionId
        clients.follow(id) { delivered.add(it) }
        val sent = body(ees.requests.single { it.path == subscriptions })
        assertEquals("EAS_DYNAMIC_INFO_CHANGE", sent.get("easEventType").asString)
        assertEquals(JsonParser().parse(filters), sent.getAsJsonObject("easDynInfoFilter").getAsJsonArray("dynInfoFilter"))
        assertNull(sent.get("easDiscoveryFilter"))
        assertEquals(0, ees.requests.count { it.path == discovery })
    }

    // clause 8.14.3.14: the notification that relates to EAS dynamic information has the EAS profiles with the lifetime, and is told apart from the EAS discovery
    @Test
    fun case_81b5b6e028a0_aDynamicInformationNotificationIsNotifiedToTheAcAsEasDynamicInformation() {
        answerEcs()
        answerSubscription("dyn-1", socket)
        val id = created(clients.subscribe(1, notificationDetails, request(listOf(EecServices.EAS_DYNAMIC_INFORMATION)))).subscriptionId
        clients.follow(id) { delivered.add(it) }
        assertTrue(socket.awaitOpen())
        socket.sendNotification("1", notification("dyn-1", "EAS_DYNAMIC_INFO_CHANGE", eas("5gms-as", "eas3.example")))
        val notified = delivered.poll(10, TimeUnit.SECONDS)!!
        assertEquals(id, notified.subscriptionId)
        assertEquals(EecServices.EAS_DYNAMIC_INFORMATION, notified.service)
        val list = JsonParser().parse(notified.easProfiles).asJsonArray
        assertEquals("eas3.example", list[0].asJsonObject.getAsJsonObject("eas").getAsJsonObject("endPt").get("fqdn").asString)
        assertEquals("2027-01-01T00:00:00Z", list[0].asJsonObject.get("lifeTime").asString)
    }

    // the two services of one subscription have a subscription at the EES each, and a notification goes to the service of its own subscription
    @Test
    fun case_81b5b6e028a0_eachServiceHasItsOwnEesSubscriptionAndItsOwnNotifications() {
        answerEcs()
        answerSubscription("av-1", socket, once = true)
        answerSubscription("dyn-1", socket2)
        val id = created(clients.subscribe(1, notificationDetails, request(listOf(EecServices.EAS_DISCOVERY, EecServices.EAS_DYNAMIC_INFORMATION)))).subscriptionId
        clients.follow(id) { delivered.add(it) }
        assertEquals(
            listOf("EAS_AVAILABILITY_CHANGE", "EAS_DYNAMIC_INFO_CHANGE"),
            ees.requests.filter { it.path == subscriptions }.map { body(it).get("easEventType").asString }
        )
        assertTrue(socket.awaitOpen())
        assertTrue(socket2.awaitOpen())
        socket2.sendNotification("1", notification("dyn-1", "EAS_DYNAMIC_INFO_CHANGE", eas("5gms-as", "eas3.example")))
        socket.sendNotification("1", notification("av-1", "EAS_AVAILABILITY_CHANGE", eas("5gms-as", "eas4.example")))
        val services = (1..2).map { delivered.poll(10, TimeUnit.SECONDS)!!.service }.toSet()
        assertEquals(setOf(EecServices.EAS_DYNAMIC_INFORMATION, EecServices.EAS_DISCOVERY), services)
    }

    // the service has nothing to ask once: it is the subscription at the EES that tells (clause 8.14.2.5.2 step 4)
    @Test
    fun case_81b5b6e028a0_theDynamicInformationServiceAsksNoServerWhenTheSubscriptionIsExecuted() {
        val id = created(clients.subscribe(1, notificationDetails, request(listOf(EecServices.EAS_DYNAMIC_INFORMATION)))).subscriptionId
        assertNull(clients.execute(id))
        assertEquals(0, ecs.requests.size)
        assertEquals(0, ees.requests.size)
    }

    // clause 8.14.2.5.4: the subscription update with other filters makes the EEC subscribe again at the EES with them, and the earlier subscription ends
    @Test
    fun case_81b5b6e028a0_aSubscriptionUpdateWithOtherFiltersSubscribesAgainWithThem() {
        answerEcs()
        answerSubscription("dyn-1", socket)
        val id = created(clients.subscribe(1, notificationDetails, request(listOf(EecServices.EAS_DYNAMIC_INFORMATION)))).subscriptionId
        clients.follow(id) { delivered.add(it) }
        answerSubscription("dyn-2", socket2)
        val newFilters = """[{"eecId": "other-as", "easEndPoint": {"fqdn": "eas9.example"}}]"""
        val updated = clients.updateSubscription(
            1, null, ServicesSubscriptionUpdateRequest(id, "credentials", listOf(EecServices.EAS_DYNAMIC_INFORMATION), null, null, newFilters)
        )
        assertTrue(updated is EdgeAcOutcome.Success)
        clients.follow(id) { delivered.add(it) }
        assertEquals(listOf("POST", "DELETE", "POST"), ees.requests.map { it.method })
        assertEquals("other-as", body(ees.requests[2]).getAsJsonObject("easDynInfoFilter").getAsJsonArray("dynInfoFilter")[0].asJsonObject.get("eecId").asString)
    }

    // an update that requires the service must give the filters again (table 8.14.3.15-1: M under the service)
    @Test
    fun case_81b5b6e028a0_aSubscriptionUpdateThatRequiresTheServiceWithoutFiltersFailsAndChangesNothing() {
        val id = created(clients.subscribe(1, notificationDetails, request(listOf(EecServices.EAS_DISCOVERY)))).subscriptionId
        val outcome = clients.updateSubscription(1, null, ServicesSubscriptionUpdateRequest(id, "credentials", listOf(EecServices.EAS_DYNAMIC_INFORMATION), null, null, null))
        assertTrue(cause(outcome).contains("EAS dynamic information filters"))
        assertEquals(listOf(EecServices.EAS_DISCOVERY), clients.subscriptionOf(1, id)!!.confirmedServices)
    }

    // ---- the messages of the Messenger of the Media Session Handler

    private val recorder = BundleRecorder()
    private val outgoing = mockk<OutgoingMessageHandler>(relaxed = true)
    private val sessions = HashMap<Int, ClientSessionData>()
    private val handler = IncomingMessageHandler(sessions, outgoing)
    private val replyTo = Messenger(null as Handler?)

    @Before
    fun start() {
        recorder.start()
        handler.initialize(Properties().apply {
            setProperty("defaultServiceAccessInformationTimerInterval", "3600")
            setProperty("edgeConfigurationServer", ecs.apiRoot)
        })
    }

    @After
    fun stop() {
        handler.reset()
        recorder.stop()
    }

    @Test
    fun case_81b5b6e028a0_theSubscribeMessageWithTheFiltersIsAnsweredAndTheNotificationHasTheDynamicInformationProfiles() {
        answerEcs()
        answerSubscription("dyn-1", socket)
        recorder.clear()
        handler.IncomingHandler().handleMessage(
            edgeMessage(
                EdgeApplicationClientMessageTypes.SERVICES_SUBSCRIBE, replyTo,
                Keys.AC_PROFILE to profile, Keys.SECURITY_CREDENTIALS to "credentials",
                Keys.REQUESTED_EEC_SERVICES to listOf(EecServices.EAS_DYNAMIC_INFORMATION), Keys.EAS_DYNAMIC_INFORMATION_FILTERS to filters
            )
        )
        verify(timeout = 10000, exactly = 1) { outgoing.sendMessage(EdgeApplicationClientMessageTypes.SERVICES_SUBSCRIBE_REPLY, any(), replyTo) }
        assertEquals(true, recorder.values[SessionHandlerBundleKeys.SUCCEEDED])
        assertEquals(arrayListOf(EecServices.EAS_DYNAMIC_INFORMATION), recorder.values[Keys.CONFIRMED_EEC_SERVICES])
        val id = recorder.values[Keys.SUBSCRIPTION_ID] as String
        assertTrue(socket.awaitOpen())
        recorder.clear()
        socket.sendNotification("1", notification("dyn-1", "EAS_DYNAMIC_INFO_CHANGE", eas("5gms-as", "eas3.example")))
        verify(timeout = 10000, exactly = 1) { outgoing.sendMessage(EdgeApplicationClientMessageTypes.SERVICES_NOTIFY, any(), replyTo) }
        assertEquals(id, recorder.values[Keys.SUBSCRIPTION_ID])
        val list = JsonParser().parse(recorder.values[Keys.EAS_DYNAMIC_INFORMATION_PROFILES] as String).asJsonArray
        assertEquals("5gms-as", list[0].asJsonObject.getAsJsonObject("eas").get("easId").asString)
        assertNull(recorder.values[Keys.EAS_PROFILES])
    }
}
