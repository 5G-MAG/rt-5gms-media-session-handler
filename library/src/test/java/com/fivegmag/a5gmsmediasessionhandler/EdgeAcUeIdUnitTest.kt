package com.fivegmag.a5gmsmediasessionhandler

import android.os.Handler
import android.os.Messenger
import com.fivegmag.a5gmscommonlibrary.helpers.EdgeApplicationClientBundleKeys as Keys
import com.fivegmag.a5gmscommonlibrary.helpers.EdgeApplicationClientMessageTypes
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerBundleKeys
import com.fivegmag.a5gmscommonlibrary.helpers.UeIdTypes
import com.fivegmag.a5gmscommonlibrary.models.EcsConfigurationInformation
import com.fivegmag.a5gmscommonlibrary.models.UeIdEntry
import com.fivegmag.a5gmsmediasessionhandler.controller.AcRegistrationRequest
import com.fivegmag.a5gmsmediasessionhandler.controller.EdgeAcOutcome
import com.fivegmag.a5gmsmediasessionhandler.controller.EdgeApplicationClientController
import com.fivegmag.a5gmsmediasessionhandler.controller.EdgeApplicationClients
import com.fivegmag.a5gmsmediasessionhandler.controller.EdgeController
import com.fivegmag.a5gmsmediasessionhandler.controller.FlowEndpoints
import com.fivegmag.a5gmsmediasessionhandler.controller.UeIdRequest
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

/**
 * The UE ID request of the EDGE-5 API of the EEC in the Media Session Handler (Eeec_UEId_Request, clauses 8.14.4.6.1, 8.14.2.6, 8.14.3.19 and
 * 8.14.3.20 of TS 23.558; case 81b5b6e028a0 of ProjectTrackers issue 249): the EEC checks the security credentials of the AC, validates the request
 * and asks the EES for the UE IDs of the EAS with the UE Identifier API (clause 8.6.5 of TS 23.558, Eees_UEIdentifier_Get of TS 29.558), by the IP
 * address of the UE. The ECS and the EES are doubles.
 */
class EdgeAcUeIdUnitTest {
    private val ecs = EdgeServerDouble()
    private val ecs2 = EdgeServerDouble()
    private val ees = EdgeServerDouble()
    private val ees2 = EdgeServerDouble()
    private val edge = EdgeController(OkHttpClient()).also {
        it.ecsApiRoot = ecs.apiRoot
        it.eecId = "eec-1"
        it.background = { task -> task.run() }
        it.flows = { ueAddress("10.45.0.7") }
    }
    private val clients = EdgeApplicationClients(edge)
    private val provisioning = "/eecs-serviceprovisioning/v1/request"
    private val registration = "/eees-eecregistration/v1/registrations"
    private val ueIdentifier = "/eees-ueidentifier/v1/get"

    private fun ueAddress(address: String?) = object : FlowEndpoints {
        override fun ueIpv4Address(): String? = address
        override fun resolve(domainName: String): List<String> = emptyList()
    }

    @After
    fun stopDoubles() {
        ecs.close()
        ecs2.close()
        ees.close()
        ees2.close()
    }

    private fun answerEcs(server: EdgeServerDouble, vararg servers: Pair<EdgeServerDouble, Boolean>) = server.answer(
        "POST", provisioning,
        EdgeServerDouble.Response(
            200,
            """{"ednCnfgInfo": [{"eess": [${servers.withIndex().joinToString(",") { (i, s) -> """{"eesId": "ees-$i", "endPt": {"uri": "${s.first.apiRoot}"}, "eecRegConf": ${s.second}}""" }}]}]}"""
        )
    )

    private fun answerRegistration(server: EdgeServerDouble) {
        server.answer("POST", registration, EdgeServerDouble.Response(201, """{"eecId": "eec-1", "eecCntxId": "ctx-1"}""", "${server.apiRoot}$registration/ctx-1"))
        server.answer("DELETE", "$registration/ctx-1", EdgeServerDouble.Response(204))
    }

    private fun answerUeIds(server: EdgeServerDouble, vararg ids: String) =
        server.answer("POST", ueIdentifier, EdgeServerDouble.Response(200, """{"ueIds": [${ids.joinToString(",")}]}"""))

    private fun edgeUeId(value: String, easId: String?) = """{"edgeUeId": "$value"${easId?.let { """, "easId": "$it"""" }.orEmpty()}}"""
    private fun afUeId(value: String, easId: String?) = """{"afSpecUeId": "$value"${easId?.let { """, "easId": "$it"""" }.orEmpty()}}"""

    private fun request(credentials: String? = "credentials", easIds: List<String>? = listOf("eas-a")) = UeIdRequest(credentials, easIds)
    private fun ueIds(outcome: EdgeAcOutcome<List<UeIdEntry>>) = (outcome as EdgeAcOutcome.Success).value
    private fun cause(outcome: EdgeAcOutcome<*>) = (outcome as EdgeAcOutcome.Failure).cause
    private fun body(request: EdgeServerDouble.Request): JsonObject = JsonParser().parse(request.body).asJsonObject

    // table 8.14.3.20-1: the UE ID list has the UE ID, its type (Edge UE ID or AF-specific UE ID) and the EAS ID of each element
    @Test
    fun case_81b5b6e028a0_theUeIdsOfTheEesAreTheUeIdListWithTheirTypesAndTheEasIds() {
        answerEcs(ecs, ees to false)
        answerUeIds(ees, edgeUeId("edge-1", "eas-a"), afUeId("123456@example.com", "eas-b"))
        val list = ueIds(clients.requestUeIds(1, request(easIds = listOf("eas-a", "eas-b"))))
        assertEquals(listOf(UeIdEntry("edge-1", UeIdTypes.EDGE_UE_ID, "eas-a"), UeIdEntry("123456@example.com", UeIdTypes.AF_SPECIFIC_UE_ID, "eas-b")), list)
    }

    // clause 8.6.5.2: the EEC invokes the UE Identifier API with the IP address of the UE, and the UE ID of the request is not known to it
    @Test
    fun case_81b5b6e028a0_theEesIsAskedForTheUeIdsOfTheEasByTheIpAddressOfTheUe() {
        answerEcs(ecs, ees to false)
        answerUeIds(ees, edgeUeId("edge-1", "eas-a"))
        clients.requestUeIds(1, request(easIds = listOf("eas-a", "eas-b")))
        val call = ees.requests.single()
        assertEquals("POST", call.method)
        assertEquals(ueIdentifier, call.path)
        val user = body(call)
        assertEquals("eec-1", user.get("requestorId").asString)
        assertEquals(listOf("eas-a", "eas-b"), user.getAsJsonArray("easIds").map { it.asString })
        assertEquals("10.45.0.7", user.getAsJsonObject("ipAddr").get("ipv4Addr").asString)
        assertNull(user.get("ueId"))
    }

    // the EEC asks the ECS for an EES, registers where the ECS says so and ends the registration, as it does for the EAS discovery
    @Test
    fun case_81b5b6e028a0_theEccRegistersWithTheEesWhereTheEcsSaysSoAndEndsTheRegistration() {
        answerEcs(ecs, ees to true)
        answerRegistration(ees)
        answerUeIds(ees, edgeUeId("edge-1", "eas-a"))
        ueIds(clients.requestUeIds(1, request()))
        assertEquals(listOf("POST", "POST", "DELETE"), ees.requests.map { it.method })
        assertEquals(listOf(registration, ueIdentifier, "$registration/ctx-1"), ees.requests.map { it.path })
        assertEquals("eec-1", body(ecs.requests.single()).get("eecId").asString)
        assertNull(body(ecs.requests.single()).get("acProfs"))
    }

    @Test
    fun case_81b5b6e028a0_anEesThatRequiresARegistrationAfterAllGetsOne() {
        answerEcs(ecs, ees to false)
        ees.answerOnce("POST", ueIdentifier, EdgeServerDouble.Response(403, """{"status": 403, "cause": "REGISTRATION_REQUIRED"}"""))
        answerRegistration(ees)
        answerUeIds(ees, edgeUeId("edge-1", "eas-a"))
        assertEquals(1, ueIds(clients.requestUeIds(1, request())).size)
        assertEquals(listOf(ueIdentifier, registration, ueIdentifier, "$registration/ctx-1"), ees.requests.map { it.path })
    }

    // table 8.14.3.20-1: the UE ID list is that of the UE IDs that the AC asked for, so a UE ID of another EAS or of none is not in it
    @Test
    fun case_81b5b6e028a0_aUeIdOfAnEasThatTheAcDidNotAskForIsLeftOut() {
        answerEcs(ecs, ees to false)
        answerUeIds(ees, edgeUeId("edge-1", "eas-a"), edgeUeId("edge-2", "eas-other"), afUeId("123@example.com", null))
        assertEquals(listOf(UeIdEntry("edge-1", UeIdTypes.EDGE_UE_ID, "eas-a")), ueIds(clients.requestUeIds(1, request())))
    }

    @Test
    fun case_81b5b6e028a0_noUeIdForTheEasGivesTheFailureResponseAndLeavesNoRegistration() {
        answerEcs(ecs, ees to true)
        answerRegistration(ees)
        answerUeIds(ees, edgeUeId("edge-2", "eas-other"))
        assertTrue(cause(clients.requestUeIds(1, request())).contains("no UE ID"))
        assertEquals("DELETE", ees.requests.last().method)
    }

    @Test
    fun case_81b5b6e028a0_theNextEesIsAskedWhenTheFirstOneGivesNoUeId() {
        answerEcs(ecs, ees to false, ees2 to false)
        ees.answer("POST", ueIdentifier, EdgeServerDouble.Response(404, """{"status": 404, "cause": "UE_ID_NOT_FOUND"}"""))
        answerUeIds(ees2, afUeId("123@example.com", "eas-a"))
        assertEquals(listOf(UeIdEntry("123@example.com", UeIdTypes.AF_SPECIFIC_UE_ID, "eas-a")), ueIds(clients.requestUeIds(1, request())))
        assertEquals(1, ees.requests.size)
    }

    // clause 8.3.2.1: the ECS configuration information that the AC gave is used for the initial service provisioning for it
    @Test
    fun case_81b5b6e028a0_theEcsThatTheAcGaveWhenItRegisteredIsAskedInsteadOfTheConfiguredOne() {
        clients.register(
            1, AcRegistrationRequest("""{"acId": "com.example.player"}""", "credentials", null, null, listOf(EcsConfigurationInformation(ecs2.apiRoot)))
        )
        answerEcs(ecs2, ees to false)
        answerUeIds(ees, edgeUeId("edge-1", "eas-a"))
        assertEquals(1, ueIds(clients.requestUeIds(1, request())).size)
        assertEquals(0, ecs.requests.size)
        assertEquals(1, ecs2.requests.size)
    }

    @Test
    fun case_81b5b6e028a0_theEcsOfAnotherClientIsNotUsed() {
        clients.register(
            2, AcRegistrationRequest("""{"acId": "com.example.player"}""", "credentials", null, null, listOf(EcsConfigurationInformation(ecs2.apiRoot)))
        )
        answerEcs(ecs, ees to false)
        answerUeIds(ees, edgeUeId("edge-1", "eas-a"))
        ueIds(clients.requestUeIds(1, request()))
        assertEquals(0, ecs2.requests.size)
    }

    // step 2 of clause 8.14.2.6: the EEC checks the security credentials and validates the request before it asks any server
    @Test
    fun case_81b5b6e028a0_aRequestThatIsNotValidAsksNoServer() {
        answerEcs(ecs, ees to false)
        assertTrue(cause(clients.requestUeIds(1, request(credentials = null))).contains("security credentials"))
        assertTrue(cause(clients.requestUeIds(1, request(credentials = " "))).contains("security credentials"))
        assertTrue(cause(clients.requestUeIds(1, request(easIds = null))).contains("EAS ID list"))
        assertTrue(cause(clients.requestUeIds(1, request(easIds = emptyList()))).contains("EAS ID list"))
        assertTrue(cause(clients.requestUeIds(1, request(easIds = listOf("eas-a", " ")))).contains("EAS ID list"))
        assertEquals(0, ecs.requests.size)
        assertEquals(0, ees.requests.size)
    }

    // the request to the EES needs the UE ID or the IP address of the UE, and the EEC has no UE ID: without an IP address no server is asked
    @Test
    fun case_81b5b6e028a0_withoutAnIpAddressOfTheUeNoServerIsAsked() {
        answerEcs(ecs, ees to false)
        edge.flows = { ueAddress(null) }
        assertTrue(cause(clients.requestUeIds(1, request())).contains("IP address of the UE"))
        edge.flows = { null }
        assertTrue(cause(clients.requestUeIds(1, request())).contains("IP address of the UE"))
        assertEquals(0, ecs.requests.size)
        assertEquals(0, ees.requests.size)
    }

    @Test
    fun case_81b5b6e028a0_withoutAnEcsTheFailureResponseHasTheCause() {
        edge.ecsApiRoot = null
        assertTrue(cause(clients.requestUeIds(1, request())).contains("Edge Configuration Server"))
    }

    @Test
    fun case_81b5b6e028a0_anEesThatRefusesGivesTheFailureResponse() {
        answerEcs(ecs, ees to false)
        ees.answer("POST", ueIdentifier, EdgeServerDouble.Response(500))
        assertTrue(cause(clients.requestUeIds(1, request())).contains("500"))
    }

    // ---- the message of the Messenger of the Media Session Handler

    private val recorder = BundleRecorder()
    private val outgoing = mockk<OutgoingMessageHandler>(relaxed = true)
    private val replyTo = Messenger(null as Handler?)

    @Before
    fun start() = recorder.start()

    @After
    fun stop() = recorder.stop()

    private fun controller() = EdgeApplicationClientController(HashMap<Int, ClientSessionData>(), outgoing, clients).also {
        it.background = { task -> task.run() }
    }

    private fun send(vararg entries: Pair<String, Any?>) {
        recorder.clear()
        controller().handleUeIdRequest(edgeMessage(EdgeApplicationClientMessageTypes.UE_ID_REQUEST, replyTo, *entries))
        verify(exactly = 1) { outgoing.sendMessage(EdgeApplicationClientMessageTypes.UE_ID_REQUEST_REPLY, any(), replyTo) }
    }

    @Test
    fun case_81b5b6e028a0_theUeIdMessageIsAnsweredWithTheUeIdList() {
        answerEcs(ecs, ees to false)
        answerUeIds(ees, edgeUeId("edge-1", "eas-a"))
        send(Keys.SECURITY_CREDENTIALS to "credentials", Keys.EAS_IDS to listOf("eas-a"))
        assertEquals(true, recorder.values[SessionHandlerBundleKeys.SUCCEEDED])
        assertEquals(arrayListOf(UeIdEntry("edge-1", UeIdTypes.EDGE_UE_ID, "eas-a")), recorder.values[Keys.UE_IDS])
        assertNull(recorder.values[Keys.CAUSE])
    }

    @Test
    fun case_81b5b6e028a0_theUeIdMessageThatFailsIsAnsweredWithTheCause() {
        send(Keys.EAS_IDS to listOf("eas-a"))
        assertEquals(false, recorder.values[SessionHandlerBundleKeys.SUCCEEDED])
        assertTrue((recorder.values[Keys.CAUSE] as String).contains("security credentials"))
        assertNull(recorder.values[Keys.UE_IDS])
    }

    // the Messenger of the Media Session Handler hands the message to the operation: here the device has no network context, so there is no IP address
    @Test
    fun case_81b5b6e028a0_theMessengerOfTheMediaSessionHandlerAnswersTheUeIdMessage() {
        val sessions = HashMap<Int, ClientSessionData>()
        val handler = IncomingMessageHandler(sessions, outgoing)
        handler.initialize(Properties().apply { setProperty("defaultServiceAccessInformationTimerInterval", "3600") })
        try {
            recorder.clear()
            handler.IncomingHandler().handleMessage(
                edgeMessage(EdgeApplicationClientMessageTypes.UE_ID_REQUEST, replyTo, Keys.SECURITY_CREDENTIALS to "credentials", Keys.EAS_IDS to listOf("eas-a"))
            )
            verify(timeout = 10000, exactly = 1) { outgoing.sendMessage(EdgeApplicationClientMessageTypes.UE_ID_REQUEST_REPLY, any(), replyTo) }
            assertEquals(false, recorder.values[SessionHandlerBundleKeys.SUCCEEDED])
        } finally {
            handler.reset()
        }
    }
}
