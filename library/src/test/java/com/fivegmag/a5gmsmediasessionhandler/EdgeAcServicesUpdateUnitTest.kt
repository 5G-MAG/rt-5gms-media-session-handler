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
import com.fivegmag.a5gmsmediasessionhandler.controller.ServicesSubscriptionRequest
import com.fivegmag.a5gmsmediasessionhandler.controller.ServicesSubscriptionUpdateRequest
import com.fivegmag.a5gmsmediasessionhandler.controller.ServicesSubscriptionUpdateResponse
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
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Properties

/**
 * The update of the EEC services subscription of the EDGE-5 API of the EEC in the Media Session Handler (Eeec_Services_UpdateSubscription, clauses
 * 8.14.4.5.3, 8.14.2.5.4, 8.14.3.15 and 8.14.3.16 of TS 23.558; case 81b5b6e028a0 of ProjectTrackers issue 249): the EEC checks the security
 * credentials of the AC and validates the request, updates the subscription, answers with the services that it will handle and executes the services
 * again. The ECS and the EES are doubles.
 */
class EdgeAcServicesUpdateUnitTest {
    private val ecs = EdgeServerDouble()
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
    private val otherDetails = mockk<Messenger>()

    @After
    fun stopDoubles() {
        ecs.close()
        ees.close()
    }

    private fun answerEcs() = ecs.answer(
        "POST", provisioning,
        EdgeServerDouble.Response(200, """{"ednCnfgInfo": [{"eess": [{"eesId": "ees-0", "endPt": {"uri": "${ees.apiRoot}"}, "eecRegConf": false}]}]}""")
    )

    private fun answerDiscovery(id: String = "5gms-as") = ees.answer(
        "POST", discovery,
        EdgeServerDouble.Response(200, """{"discoveredEas": [{"eas": {"easId": "$id", "endPt": {"fqdn": "eas.example"}}, "lifeTime": "2027-01-01T00:00:00Z"}]}""")
    )

    private fun subscribe(easCharacteristics: String? = """[{"easId": "first-eas"}]"""): String {
        val outcome = clients.subscribe(
            1, notificationDetails, ServicesSubscriptionRequest(profile, "credentials", easCharacteristics, listOf(EecServices.EAS_DISCOVERY))
        )
        return (outcome as EdgeAcOutcome.Success).value.subscriptionId
    }

    private fun update(
        id: String?,
        owner: Int = 1,
        details: Messenger? = null,
        credentials: String? = "credentials",
        services: List<String>? = null,
        easCharacteristics: String? = null,
        preferredEcsps: List<String>? = null
    ) = clients.updateSubscription(owner, details, ServicesSubscriptionUpdateRequest(id, credentials, services, easCharacteristics, preferredEcsps))

    private fun updated(outcome: EdgeAcOutcome<ServicesSubscriptionUpdateResponse>) = (outcome as EdgeAcOutcome.Success).value
    private fun cause(outcome: EdgeAcOutcome<*>) = (outcome as EdgeAcOutcome.Failure).cause
    private fun body(request: EdgeServerDouble.Request): JsonObject = JsonParser().parse(request.body).asJsonObject

    // step 3 of clause 8.14.2.5.4: the EEC updates the subscription and the response has the services that the EEC confirms to handle (table 8.14.3.16-1)
    @Test
    fun case_81b5b6e028a0_anUpdateWithNothingButTheIdAndTheCredentialsConfirmsTheServicesAsTheyWere() {
        val id = subscribe()
        assertEquals(listOf(EecServices.EAS_DISCOVERY), updated(update(id)).confirmedServices)
        assertEquals("first-eas", clients.subscriptionOf(1, id)!!.easCharacteristics!![0].asJsonObject.get("easId").asString)
    }

    @Test
    fun case_81b5b6e028a0_theUpdatedEasCharacteristicsReplaceThoseOfTheSubscription() {
        answerEcs()
        answerDiscovery()
        val id = subscribe()
        updated(update(id, easCharacteristics = """[{"easId": "second-eas"}]"""))
        clients.execute(id)
        val characteristics = body(ees.requests.single()).getAsJsonObject("easDiscoveryFilter").getAsJsonArray("easChars")
        assertEquals(1, characteristics.size())
        assertEquals("second-eas", characteristics[0].asJsonObject.get("easId").asString)
    }

    // step 4: the EEC executes the services again, with the information that the subscription has now
    @Test
    fun case_81b5b6e028a0_theServicesAreExecutedWithTheUpdatedSubscription() {
        answerEcs()
        answerDiscovery("second-eas")
        val id = subscribe()
        updated(update(id, easCharacteristics = """[{"easId": "second-eas"}]"""))
        val notification = clients.execute(id)!!
        assertEquals("second-eas", JsonParser().parse(notification.easProfiles).asJsonArray[0].asJsonObject.getAsJsonObject("eas").get("easId").asString)
    }

    // table 8.14.3.15-1: the preferred ECSP list is an information element of the update request, where the subscription request has it in the AC profile
    @Test
    fun case_81b5b6e028a0_theUpdatedPreferredEcspListGoesToTheEcsAndNotToTheEes() {
        answerEcs()
        answerDiscovery()
        val id = subscribe()
        updated(update(id, preferredEcsps = listOf("ecsp-7", "ecsp-8")))
        clients.execute(id)
        val acProfile = body(ecs.requests.single()).getAsJsonArray("acProfs")[0].asJsonObject
        assertEquals(listOf("ecsp-7", "ecsp-8"), acProfile.getAsJsonArray("prefEcsps").map { it.asString })
        assertEquals("media", acProfile.get("acType").asString)
        val acProf = body(ees.requests.single()).getAsJsonObject("easDiscoveryFilter").getAsJsonArray("acChars")[0].asJsonObject.getAsJsonObject("acProf")
        assertNull(acProf.get("prefEcsps"))
    }

    @Test
    fun case_81b5b6e028a0_aPreferredEcspListThatTheUpdateDoesNotHaveStaysAsItWas() {
        answerEcs()
        answerDiscovery()
        val id = subscribe()
        updated(update(id, easCharacteristics = """[{"easId": "second-eas"}]"""))
        clients.execute(id)
        assertEquals("ecsp-1", body(ecs.requests.single()).getAsJsonArray("acProfs")[0].asJsonObject.getAsJsonArray("prefEcsps")[0].asString)
    }

    // table 8.14.3.15-1: the required EEC services of the update replace those of the subscription; the response confirms those that the EEC handles
    @Test
    fun case_81b5b6e028a0_theUpdatedServicesAreConfirmedWhenTheEecHandlesThem() {
        val id = subscribe()
        val response = updated(update(id, services = listOf(EecServices.ACR, EecServices.EAS_DISCOVERY)))
        assertEquals(listOf(EecServices.EAS_DISCOVERY), response.confirmedServices)
        assertEquals(listOf(EecServices.EAS_DISCOVERY), clients.subscriptionOf(1, id)!!.confirmedServices)
    }

    @Test
    fun case_81b5b6e028a0_anUpdateForServicesThatTheEecDoesNotHandleFailsAndChangesNothing() {
        val id = subscribe()
        val before = clients.subscriptionOf(1, id)
        val outcome = update(id, services = listOf(EecServices.ACR), easCharacteristics = """[{"easId": "second-eas"}]""")
        assertTrue(cause(outcome).contains("none of the"))
        assertEquals(before, clients.subscriptionOf(1, id))
    }

    // table 8.14.3.15-1: the notification details are optional in the update request; the updated ones replace the details of the subscription
    @Test
    fun case_81b5b6e028a0_theUpdatedNotificationDetailsReplaceThoseOfTheSubscription() {
        answerEcs()
        answerDiscovery()
        val id = subscribe()
        updated(update(id, details = otherDetails))
        assertSame(otherDetails, clients.execute(id)!!.notificationDetails)
    }

    @Test
    fun case_81b5b6e028a0_notificationDetailsThatTheUpdateDoesNotHaveStayAsTheyWere() {
        answerEcs()
        answerDiscovery()
        val id = subscribe()
        updated(update(id))
        assertSame(notificationDetails, clients.execute(id)!!.notificationDetails)
    }

    // step 2: the EEC checks the security credentials and validates the request; the pre-condition is that the AC has subscribed to the EEC
    @Test
    fun case_81b5b6e028a0_anUpdateThatIsNotValidFailsWithTheCauseAndChangesNothing() {
        val id = subscribe()
        val before = clients.subscriptionOf(1, id)
        assertTrue(cause(update(id, credentials = null)).contains("security credentials"))
        assertTrue(cause(update(id, credentials = " ")).contains("security credentials"))
        assertTrue(cause(update(null)).contains("subscription ID"))
        assertTrue(cause(update(" ")).contains("subscription ID"))
        assertTrue(cause(update("none")).contains("does not exist"))
        assertTrue(cause(update(id, owner = 2)).contains("does not exist"))
        assertTrue(cause(update(id, easCharacteristics = "[]")).contains("EAS characteristics"))
        assertTrue(cause(update(id, easCharacteristics = "not json")).contains("EAS characteristics"))
        assertTrue(cause(update(id, services = listOf("MAPS"))).contains("MAPS"))
        assertTrue(cause(update(id, services = emptyList())).contains("required EEC services"))
        assertTrue(cause(update(id, preferredEcsps = listOf("ecsp-7", " "))).contains("preferred ECSP list"))
        assertEquals(before, clients.subscriptionOf(1, id))
    }

    // ---- the message of the Messenger of the Media Session Handler

    private val recorder = BundleRecorder()
    private val outgoing = mockk<OutgoingMessageHandler>(relaxed = true)
    private val sessions = HashMap<Int, ClientSessionData>()
    private val handler = IncomingMessageHandler(sessions, outgoing)
    private val replyTo = Messenger(null as Handler?)
    private val otherReplyTo = Messenger(null as Handler?)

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

    private fun send(what: Int, to: Messenger, vararg entries: Pair<String, Any?>) {
        recorder.clear()
        handler.IncomingHandler().handleMessage(edgeMessage(what, to, *entries))
    }

    private fun subscribeByMessage(): String {
        answerEcs()
        answerDiscovery("first-eas")
        send(
            EdgeApplicationClientMessageTypes.SERVICES_SUBSCRIBE, replyTo,
            Keys.AC_PROFILE to profile, Keys.SECURITY_CREDENTIALS to "credentials", Keys.REQUESTED_EEC_SERVICES to listOf(EecServices.EAS_DISCOVERY)
        )
        verify(timeout = 10000, exactly = 1) { outgoing.sendMessage(EdgeApplicationClientMessageTypes.SERVICES_NOTIFY, any(), replyTo) }
        return recorder.values[Keys.SUBSCRIPTION_ID] as String
    }

    @Test
    fun case_81b5b6e028a0_theUpdateMessageIsAnsweredWithTheConfirmedServicesAndTheNotificationFollows() {
        val id = subscribeByMessage()
        answerDiscovery("second-eas")
        send(
            EdgeApplicationClientMessageTypes.SERVICES_UPDATE_SUBSCRIPTION, replyTo,
            Keys.SUBSCRIPTION_ID to id, Keys.SECURITY_CREDENTIALS to "credentials", Keys.EAS_CHARACTERISTICS to """[{"easId": "second-eas"}]""",
            Keys.REQUESTED_EEC_SERVICES to listOf(EecServices.EAS_DISCOVERY, EecServices.ACR)
        )
        verify(timeout = 10000, exactly = 1) { outgoing.sendMessage(EdgeApplicationClientMessageTypes.SERVICES_UPDATE_SUBSCRIPTION_REPLY, any(), replyTo) }
        verify(timeout = 10000, exactly = 2) { outgoing.sendMessage(EdgeApplicationClientMessageTypes.SERVICES_NOTIFY, any(), replyTo) }
        assertEquals(true, recorder.values[SessionHandlerBundleKeys.SUCCEEDED])
        assertEquals(arrayListOf(EecServices.EAS_DISCOVERY), recorder.values[Keys.CONFIRMED_EEC_SERVICES])
        assertEquals(id, recorder.values[Keys.SUBSCRIPTION_ID])
        assertEquals("second-eas", JsonParser().parse(recorder.values[Keys.EAS_PROFILES] as String).asJsonArray[0].asJsonObject.getAsJsonObject("eas").get("easId").asString)
    }

    // the Messenger that the update names in replyTo is also the notification details that the update gives
    @Test
    fun case_81b5b6e028a0_theNotificationOfAnUpdateGoesToTheMessengerThatTheUpdateNames() {
        val id = subscribeByMessage()
        send(
            EdgeApplicationClientMessageTypes.SERVICES_UPDATE_SUBSCRIPTION, otherReplyTo, Keys.SUBSCRIPTION_ID to id, Keys.SECURITY_CREDENTIALS to "credentials"
        )
        verify(timeout = 10000, exactly = 1) { outgoing.sendMessage(EdgeApplicationClientMessageTypes.SERVICES_NOTIFY, any(), otherReplyTo) }
        verify(exactly = 1) { outgoing.sendMessage(EdgeApplicationClientMessageTypes.SERVICES_UPDATE_SUBSCRIPTION_REPLY, any(), otherReplyTo) }
    }

    @Test
    fun case_81b5b6e028a0_theUpdateMessageThatFailsIsAnsweredWithTheCauseAndNothingIsNotified() {
        val id = subscribeByMessage()
        send(EdgeApplicationClientMessageTypes.SERVICES_UPDATE_SUBSCRIPTION, replyTo, Keys.SUBSCRIPTION_ID to id)
        verify(timeout = 10000, exactly = 1) { outgoing.sendMessage(EdgeApplicationClientMessageTypes.SERVICES_UPDATE_SUBSCRIPTION_REPLY, any(), replyTo) }
        assertEquals(false, recorder.values[SessionHandlerBundleKeys.SUCCEEDED])
        assertTrue((recorder.values[Keys.CAUSE] as String).contains("security credentials"))
        verify(exactly = 1) { outgoing.sendMessage(EdgeApplicationClientMessageTypes.SERVICES_NOTIFY, any(), any()) }
    }
}
