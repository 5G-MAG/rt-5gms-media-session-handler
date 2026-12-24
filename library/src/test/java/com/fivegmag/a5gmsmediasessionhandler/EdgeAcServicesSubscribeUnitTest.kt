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
import com.fivegmag.a5gmsmediasessionhandler.controller.ServicesSubscriptionRequest
import com.fivegmag.a5gmsmediasessionhandler.controller.ServicesSubscriptionResponse
import com.fivegmag.a5gmsmediasessionhandler.models.ClientSessionData
import com.fivegmag.a5gmsmediasessionhandler.service.IncomingMessageHandler
import com.fivegmag.a5gmsmediasessionhandler.service.OutgoingMessageHandler
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.mockk.mockk
import io.mockk.verify
import io.mockk.verifyOrder
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Properties

/**
 * The EEC services subscription of the EDGE-5 API of the EEC in the Media Session Handler (Eeec_Services_Subscribe and Eeec_Services_Notify,
 * clauses 8.14.4.5.1, 8.14.4.5.2, 8.14.2.5.2, 8.14.2.5.3, 8.14.3.12, 8.14.3.13 and 8.14.3.14 of TS 23.558; case 81b5b6e028a0 of ProjectTrackers
 * issue 249): the EEC checks the security credentials of the AC and validates the request, creates the subscription, answers with the subscription ID
 * and the services that it will handle, executes the services (EAS discovery) and notifies the AC. The ECS and the EES are doubles.
 */
class EdgeAcServicesSubscribeUnitTest {
    private val ecs = EdgeServerDouble()
    private val ecs2 = EdgeServerDouble()
    private val ees = EdgeServerDouble()
    private val edge = EdgeController(OkHttpClient()).also {
        it.ecsApiRoot = ecs.apiRoot
        it.eecId = "eec-1"
        it.background = { task -> task.run() }
    }
    private val clients = EdgeApplicationClients(edge)
    private val profile = """{"acId": "com.example.player", "acType": "media", "prefEcsps": ["ecsp-1"]}"""
    private val provisioning = "/eecs-serviceprovisioning/v1/request"
    private val discovery = "/eees-easdiscovery/v1/eas-profiles/request-discovery"
    private val notificationDetails = mockk<Messenger>()

    @After
    fun stopDoubles() {
        ecs.close()
        ecs2.close()
        ees.close()
    }

    private fun answerEcs(server: EdgeServerDouble = ecs) = server.answer(
        "POST", provisioning,
        EdgeServerDouble.Response(200, """{"ednCnfgInfo": [{"eess": [{"eesId": "ees-0", "endPt": {"uri": "${ees.apiRoot}"}, "eecRegConf": false}]}]}""")
    )

    private fun eas(id: String, host: String) =
        """{"eas": {"easId": "$id", "endPt": {"fqdn": "$host"}, "provId": "provider-1"}, "eesEndPt": {"fqdn": "ees.example"}, "lifeTime": "2027-01-01T00:00:00Z", "trafficInfluenceInd": true}"""

    private fun answerDiscovery(vararg found: String) =
        ees.answer("POST", discovery, EdgeServerDouble.Response(200, """{"discoveredEas": [${found.joinToString(",")}]}"""))

    private fun request(
        acProfile: String? = profile,
        credentials: String? = "credentials",
        easCharacteristics: String? = null,
        services: List<String>? = listOf(EecServices.EAS_DISCOVERY)
    ) = ServicesSubscriptionRequest(acProfile, credentials, easCharacteristics, services)

    private fun created(outcome: EdgeAcOutcome<ServicesSubscriptionResponse>) = (outcome as EdgeAcOutcome.Success).value
    private fun cause(outcome: EdgeAcOutcome<*>) = (outcome as EdgeAcOutcome.Failure).cause
    private fun body(request: EdgeServerDouble.Request): JsonObject = JsonParser().parse(request.body).asJsonObject

    private fun nothingAsked() {
        assertEquals(0, ecs.requests.size)
        assertEquals(0, ees.requests.size)
    }

    // step 3 of clause 8.14.2.5.2: the EEC creates the subscription and the response has the subscription ID (table 8.14.3.13-1)
    @Test
    fun case_81b5b6e028a0_theSubscriptionGetsAnIdThatFindsItAgain() {
        val response = created(clients.subscribe(1, notificationDetails, request()))
        assertTrue(response.subscriptionId.isNotBlank())
        assertEquals(response.subscriptionId, clients.subscriptionOf(1, response.subscriptionId)?.id)
    }

    @Test
    fun case_81b5b6e028a0_everySubscriptionHasAnIdOfItsOwn() {
        val first = created(clients.subscribe(1, notificationDetails, request()))
        val second = created(clients.subscribe(1, notificationDetails, request()))
        assertNotEquals(first.subscriptionId, second.subscriptionId)
    }

    @Test
    fun case_81b5b6e028a0_aSubscriptionIsFoundOnlyByTheClientThatMadeIt() {
        val id = created(clients.subscribe(1, notificationDetails, request())).subscriptionId
        assertNull(clients.subscriptionOf(2, id))
    }

    // table 8.14.3.13-1: the confirmed EEC services are the list of services that the EEC will handle, EAS discovery here
    @Test
    fun case_81b5b6e028a0_theResponseConfirmsTheEasDiscoveryService() {
        assertEquals(listOf(EecServices.EAS_DISCOVERY), created(clients.subscribe(1, notificationDetails, request())).confirmedServices)
    }

    // step 3: "The response includes the list of services that the EEC will handle": the services that the EEC does not handle are not in it
    @Test
    fun case_81b5b6e028a0_aServiceThatTheEecDoesNotHandleIsNotConfirmed() {
        val services = listOf(EecServices.ACR, EecServices.EAS_DISCOVERY, EecServices.EAS_DYNAMIC_INFORMATION)
        assertEquals(listOf(EecServices.EAS_DISCOVERY), created(clients.subscribe(1, notificationDetails, request(services = services))).confirmedServices)
    }

    @Test
    fun case_81b5b6e028a0_aSubscriptionForServicesThatTheEecDoesNotHandleFailsWithTheCause() {
        val outcome = clients.subscribe(1, notificationDetails, request(services = listOf(EecServices.ACR, EecServices.EAS_DYNAMIC_INFORMATION)))
        assertTrue(cause(outcome).contains("none of the"))
        assertEquals(0, clients.subscriptionCount())
    }

    // step 2: the EEC checks the security credentials and validates the request, and creates the subscription only when it is valid
    @Test
    fun case_81b5b6e028a0_aRequestThatIsNotValidCreatesNoSubscriptionAndAsksNoServer() {
        assertTrue(cause(clients.subscribe(1, notificationDetails, request(credentials = null))).contains("security credentials"))
        assertTrue(cause(clients.subscribe(1, notificationDetails, request(credentials = " "))).contains("security credentials"))
        assertTrue(cause(clients.subscribe(1, notificationDetails, request(acProfile = null))).contains("AC profile"))
        assertTrue(cause(clients.subscribe(1, notificationDetails, request(acProfile = """{"acType": "x"}"""))).contains("AC profile"))
        assertTrue(cause(clients.subscribe(1, notificationDetails, request(acProfile = "[]"))).contains("AC profile"))
        assertTrue(cause(clients.subscribe(1, notificationDetails, request(easCharacteristics = "[]"))).contains("EAS characteristics"))
        assertTrue(cause(clients.subscribe(1, notificationDetails, request(easCharacteristics = "not json"))).contains("EAS characteristics"))
        assertTrue(cause(clients.subscribe(1, notificationDetails, request(services = null))).contains("required EEC services"))
        assertTrue(cause(clients.subscribe(1, notificationDetails, request(services = emptyList()))).contains("required EEC services"))
        assertTrue(cause(clients.subscribe(1, notificationDetails, request(services = listOf("MAPS")))).contains("MAPS"))
        assertTrue(cause(clients.subscribe(1, null, request())).contains("notification details"))
        nothingAsked()
        assertEquals(0, clients.subscriptionCount())
    }

    // step 4: the EEC executes the services and notifies the AC with the information, which table 8.14.3.14-1 has as the EAS profiles with the lifetime
    @Test
    fun case_81b5b6e028a0_theEasDiscoveryServiceNotifiesTheEasProfilesToTheNotificationDetails() {
        answerEcs()
        answerDiscovery(eas("5gms-as", "eas1.example"), eas("5gms-as", "eas2.example"))
        val id = created(clients.subscribe(1, notificationDetails, request())).subscriptionId
        val notification = clients.execute(id)!!
        assertEquals(id, notification.subscriptionId)
        assertSame(notificationDetails, notification.notificationDetails)
        val list = JsonParser().parse(notification.easProfiles).asJsonArray
        assertEquals(2, list.size())
        assertEquals("eas1.example", list[0].asJsonObject.getAsJsonObject("eas").getAsJsonObject("endPt").get("fqdn").asString)
        assertEquals("2027-01-01T00:00:00Z", list[0].asJsonObject.get("lifeTime").asString)
        assertEquals(setOf("eas", "lifeTime"), list[1].asJsonObject.keySet())
    }

    @Test
    fun case_81b5b6e028a0_theEasDiscoveryServiceUsesTheAcProfileAndTheEasCharacteristicsOfTheSubscription() {
        answerEcs()
        answerDiscovery(eas("5gms-as", "eas1.example"))
        val id = created(clients.subscribe(1, notificationDetails, request(easCharacteristics = """[{"easId": "5gms-as"}]"""))).subscriptionId
        clients.execute(id)
        assertEquals("com.example.player", body(ecs.requests.single()).getAsJsonArray("acProfs")[0].asJsonObject.get("acId").asString)
        assertEquals("ecsp-1", body(ecs.requests.single()).getAsJsonArray("acProfs")[0].asJsonObject.getAsJsonArray("prefEcsps")[0].asString)
        val filter = body(ees.requests.single()).getAsJsonObject("easDiscoveryFilter")
        assertEquals("media", filter.getAsJsonArray("acChars")[0].asJsonObject.getAsJsonObject("acProf").get("acType").asString)
        assertNull(filter.getAsJsonArray("acChars")[0].asJsonObject.getAsJsonObject("acProf").get("prefEcsps"))
        assertEquals("5gms-as", filter.getAsJsonArray("easChars")[0].asJsonObject.get("easId").asString)
    }

    // clause 8.3.2.1: the ECS configuration information that the AC gave when it registered is used for the initial service provisioning for it
    @Test
    fun case_81b5b6e028a0_theEasDiscoveryServiceAsksTheEcsThatTheAcGaveWhenItRegistered() {
        clients.register(1, AcRegistrationRequest(profile, "credentials", null, null, listOf(EcsConfigurationInformation(ecs2.apiRoot))))
        answerEcs(ecs2)
        answerDiscovery(eas("5gms-as", "eas1.example"))
        val id = created(clients.subscribe(1, notificationDetails, request())).subscriptionId
        assertNotNull(clients.execute(id))
        assertEquals(0, ecs.requests.size)
        assertEquals(1, ecs2.requests.size)
    }

    // 8.14.2.5.2 step 4: the AC is notified "with information as necessary"; with no EAS found there is no EAS profile to tell
    @Test
    fun case_81b5b6e028a0_noEasFoundGivesNoNotification() {
        answerEcs()
        answerDiscovery()
        val id = created(clients.subscribe(1, notificationDetails, request())).subscriptionId
        assertNull(clients.execute(id))
    }

    @Test
    fun case_81b5b6e028a0_aServerThatRefusesGivesNoNotification() {
        ecs.answer("POST", provisioning, EdgeServerDouble.Response(500))
        val id = created(clients.subscribe(1, notificationDetails, request())).subscriptionId
        assertNull(clients.execute(id))
    }

    @Test
    fun case_81b5b6e028a0_aSubscriptionThatDoesNotExistIsNotExecuted() {
        assertNull(clients.execute("none"))
        nothingAsked()
    }

    // a client that unregisters from the Media Session Handler leaves no subscription behind, so no notification goes to it
    @Test
    fun case_81b5b6e028a0_aClientThatUnregistersLeavesNoSubscription() {
        val id = created(clients.subscribe(1, notificationDetails, request())).subscriptionId
        val other = created(clients.subscribe(2, notificationDetails, request())).subscriptionId
        clients.unregisterClient(1)
        assertNull(clients.subscriptionOf(1, id))
        assertNull(clients.execute(id))
        assertNotNull(clients.subscriptionOf(2, other))
        nothingAsked()
    }

    // ---- the message of the Messenger of the Media Session Handler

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

    private fun subscribe(vararg entries: Pair<String, Any?>) {
        recorder.clear()
        handler.IncomingHandler().handleMessage(edgeMessage(EdgeApplicationClientMessageTypes.SERVICES_SUBSCRIBE, replyTo, *entries))
        verify(timeout = 10000, exactly = 1) { outgoing.sendMessage(EdgeApplicationClientMessageTypes.SERVICES_SUBSCRIBE_REPLY, any(), replyTo) }
    }

    @Test
    fun case_81b5b6e028a0_theSubscribeMessageIsAnsweredWithTheSubscriptionIdAndTheConfirmedServices() {
        answerEcs()
        answerDiscovery(eas("5gms-as", "eas1.example"))
        subscribe(Keys.AC_PROFILE to profile, Keys.SECURITY_CREDENTIALS to "credentials", Keys.REQUESTED_EEC_SERVICES to listOf(EecServices.EAS_DISCOVERY, EecServices.ACR))
        assertEquals(true, recorder.values[SessionHandlerBundleKeys.SUCCEEDED])
        assertTrue((recorder.values[Keys.SUBSCRIPTION_ID] as String).isNotBlank())
        assertEquals(arrayListOf(EecServices.EAS_DISCOVERY), recorder.values[Keys.CONFIRMED_EEC_SERVICES])
        assertNull(recorder.values[Keys.CAUSE])
    }

    // step 4 comes after step 3: the notification is sent to the Messenger of the subscriber after the response, with the subscription ID and the EAS profiles
    @Test
    fun case_81b5b6e028a0_theNotificationFollowsTheResponseAndGoesToTheSubscriber() {
        answerEcs()
        answerDiscovery(eas("5gms-as", "eas1.example"))
        subscribe(Keys.AC_PROFILE to profile, Keys.SECURITY_CREDENTIALS to "credentials", Keys.REQUESTED_EEC_SERVICES to listOf(EecServices.EAS_DISCOVERY))
        val id = recorder.values[Keys.SUBSCRIPTION_ID] as String
        verify(timeout = 10000, exactly = 1) { outgoing.sendMessage(EdgeApplicationClientMessageTypes.SERVICES_NOTIFY, any(), replyTo) }
        verifyOrder {
            outgoing.sendMessage(EdgeApplicationClientMessageTypes.SERVICES_SUBSCRIBE_REPLY, any(), replyTo)
            outgoing.sendMessage(EdgeApplicationClientMessageTypes.SERVICES_NOTIFY, any(), replyTo)
        }
        assertEquals(id, recorder.values[Keys.SUBSCRIPTION_ID])
        val list = JsonParser().parse(recorder.values[Keys.EAS_PROFILES] as String).asJsonArray
        assertEquals("5gms-as", list[0].asJsonObject.getAsJsonObject("eas").get("easId").asString)
    }

    @Test
    fun case_81b5b6e028a0_theSubscribeMessageThatFailsIsAnsweredWithTheCauseAndNothingIsNotified() {
        subscribe(Keys.AC_PROFILE to profile, Keys.REQUESTED_EEC_SERVICES to listOf(EecServices.EAS_DISCOVERY))
        assertEquals(false, recorder.values[SessionHandlerBundleKeys.SUCCEEDED])
        assertTrue((recorder.values[Keys.CAUSE] as String).contains("security credentials"))
        assertNull(recorder.values[Keys.SUBSCRIPTION_ID])
        verify(exactly = 0) { outgoing.sendMessage(EdgeApplicationClientMessageTypes.SERVICES_NOTIFY, any(), any()) }
    }
}
