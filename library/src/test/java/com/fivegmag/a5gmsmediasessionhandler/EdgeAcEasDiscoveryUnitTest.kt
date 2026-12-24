package com.fivegmag.a5gmsmediasessionhandler

import android.os.Handler
import android.os.Messenger
import com.fivegmag.a5gmscommonlibrary.helpers.EdgeApplicationClientBundleKeys as Keys
import com.fivegmag.a5gmscommonlibrary.helpers.EdgeApplicationClientMessageTypes
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerBundleKeys
import com.fivegmag.a5gmscommonlibrary.models.EcsConfigurationInformation
import com.fivegmag.a5gmsmediasessionhandler.controller.AcRegistrationRequest
import com.fivegmag.a5gmsmediasessionhandler.controller.EasDiscoveryRequest
import com.fivegmag.a5gmsmediasessionhandler.controller.EdgeAcOutcome
import com.fivegmag.a5gmsmediasessionhandler.controller.EdgeApplicationClients
import com.fivegmag.a5gmsmediasessionhandler.controller.EdgeController
import com.fivegmag.a5gmsmediasessionhandler.models.ClientSessionData
import com.fivegmag.a5gmsmediasessionhandler.service.IncomingMessageHandler
import com.fivegmag.a5gmsmediasessionhandler.service.OutgoingMessageHandler
import com.google.gson.JsonArray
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
 * The EAS discovery of the EDGE-5 API of the EEC in the Media Session Handler (Eeec_EASDiscovery_Request, clauses 8.14.4.3.1, 8.14.2.3, 8.14.3.8 and
 * 8.14.3.9 of TS 23.558; case 81b5b6e028a0 of ProjectTrackers issue 249): the EEC checks the security credentials of the AC and validates the request,
 * asks the ECS for an EES (EDGE-4), registers with the EES where the ECS says so and asks it for the EAS (EDGE-1), forming the request from the AC
 * profile and the EAS characteristics, and answers with the EAS profiles of the EAS that it found, or with the cause of the failure. The ECS and the
 * EES are doubles.
 */
class EdgeAcEasDiscoveryUnitTest {
    private val ecs = EdgeServerDouble()
    private val ecs2 = EdgeServerDouble()
    private val ees = EdgeServerDouble()
    private val ees2 = EdgeServerDouble()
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

    @After
    fun stopDoubles() {
        ecs.close()
        ecs2.close()
        ees.close()
        ees2.close()
    }

    private fun eess(vararg servers: Pair<EdgeServerDouble, Boolean>) = """{"ednCnfgInfo": [{"eess": [${
        servers.withIndex().joinToString(",") { (i, s) -> """{"eesId": "ees-$i", "endPt": {"uri": "${s.first.apiRoot}"}, "eecRegConf": ${s.second}}""" }
    }]}]}"""

    private fun answerEcs(server: EdgeServerDouble, vararg servers: Pair<EdgeServerDouble, Boolean>) =
        server.answer("POST", provisioning, EdgeServerDouble.Response(200, eess(*servers)))

    private fun answerRegistration(server: EdgeServerDouble, id: String = "ctx-1") {
        server.answer("POST", registration, EdgeServerDouble.Response(201, """{"eecId": "eec-1", "eecCntxId": "$id"}""", "${server.apiRoot}$registration/$id"))
        server.answer("DELETE", "$registration/$id", EdgeServerDouble.Response(204))
    }

    private fun eas(id: String, host: String) =
        """{"eas": {"easId": "$id", "endPt": {"fqdn": "$host"}, "provId": "provider-1"}, "eesEndPt": {"fqdn": "ees.example"}, "lifeTime": "2027-01-01T00:00:00Z", "trafficInfluenceInd": true}"""

    private fun answerDiscovery(server: EdgeServerDouble, vararg found: String) =
        server.answer("POST", discovery, EdgeServerDouble.Response(200, """{"discoveredEas": [${found.joinToString(",")}]}"""))

    private fun request(acProfile: String? = profile, credentials: String? = "credentials", easCharacteristics: String? = null) =
        EasDiscoveryRequest(acProfile, credentials, easCharacteristics)

    private fun found(outcome: EdgeAcOutcome<String>): JsonArray = JsonParser().parse((outcome as EdgeAcOutcome.Success).value).asJsonArray
    private fun cause(outcome: EdgeAcOutcome<*>) = (outcome as EdgeAcOutcome.Failure).cause
    private fun body(request: EdgeServerDouble.Request): JsonObject = JsonParser().parse(request.body).asJsonObject

    private fun nothingAsked() {
        assertEquals(0, ecs.requests.size)
        assertEquals(0, ees.requests.size)
    }

    @Test
    fun case_81b5b6e028a0_theEasThatTheEesListsAreTheDiscoveredEasListOfTheResponse() {
        answerEcs(ecs, ees to true)
        answerRegistration(ees)
        answerDiscovery(ees, eas("5gms-as", "eas1.example"), eas("5gms-as", "eas2.example"))
        val list = found(clients.discoverEas(1, request()))
        assertEquals(2, list.size())
        assertEquals("eas1.example", list[0].asJsonObject.getAsJsonObject("eas").getAsJsonObject("endPt").get("fqdn").asString)
        assertEquals("eas2.example", list[1].asJsonObject.getAsJsonObject("eas").getAsJsonObject("endPt").get("fqdn").asString)
        assertEquals("2027-01-01T00:00:00Z", list[0].asJsonObject.get("lifeTime").asString)
    }

    // table 8.14.3.9-1: an element of the list has the EAS profile and the lifetime, which the EES gives with other information
    @Test
    fun case_81b5b6e028a0_anElementOfTheListHasTheEasProfileAndTheLifetimeOnly() {
        answerEcs(ecs, ees to true)
        answerRegistration(ees)
        answerDiscovery(ees, eas("5gms-as", "eas1.example"))
        val element = found(clients.discoverEas(1, request()))[0].asJsonObject
        assertEquals(setOf("eas", "lifeTime"), element.keySet())
    }

    @Test
    fun case_81b5b6e028a0_theEccAsksTheEcsForAnEesWithTheAcProfileAndTheEesRegistersAndDiscoversWithIt() {
        answerEcs(ecs, ees to true)
        answerRegistration(ees)
        answerDiscovery(ees, eas("5gms-as", "eas1.example"))
        clients.discoverEas(1, request(easCharacteristics = """[{"easId": "5gms-as"}]"""))
        val provisioningBody = body(ecs.requests.single())
        assertEquals("eec-1", provisioningBody.get("eecId").asString)
        assertEquals("com.example.player", provisioningBody.getAsJsonArray("acProfs")[0].asJsonObject.get("acId").asString)
        assertEquals(listOf("POST", "POST", "DELETE"), ees.requests.map { it.method })
        val filter = body(ees.requests[1]).getAsJsonObject("easDiscoveryFilter")
        assertEquals("eec-1", body(ees.requests[1]).getAsJsonObject("requestorId").get("eecId").asString)
        assertEquals("com.example.player", filter.getAsJsonArray("acChars")[0].asJsonObject.getAsJsonObject("acProf").get("acId").asString)
        assertEquals("5gms-as", filter.getAsJsonArray("easChars")[0].asJsonObject.get("easId").asString)
    }

    // clause 6.3.5.2.6 of TS 24.558: the preferred ECSP list is not in the AC characteristics of the discovery request, which the ECS has it in the provisioning request
    @Test
    fun case_81b5b6e028a0_thePreferredEcspListGoesToTheEcsAndNotToTheEes() {
        answerEcs(ecs, ees to false)
        answerDiscovery(ees, eas("5gms-as", "eas1.example"))
        clients.discoverEas(1, request())
        assertEquals("ecsp-1", body(ecs.requests.single()).getAsJsonArray("acProfs")[0].asJsonObject.getAsJsonArray("prefEcsps")[0].asString)
        val acProf = body(ees.requests.single()).getAsJsonObject("easDiscoveryFilter").getAsJsonArray("acChars")[0].asJsonObject.getAsJsonObject("acProf")
        assertEquals("media", acProf.get("acType").asString)
        assertNull(acProf.get("prefEcsps"))
    }

    // without EAS characteristics the filter has the AC characteristics, which is the one of the two that the EES needs (clause 6.3.5.2.6)
    @Test
    fun case_81b5b6e028a0_aRequestWithoutEasCharacteristicsAsksWithTheAcCharacteristics() {
        answerEcs(ecs, ees to false)
        answerDiscovery(ees, eas("5gms-as", "eas1.example"))
        clients.discoverEas(1, request())
        val filter = body(ees.requests.single()).getAsJsonObject("easDiscoveryFilter")
        assertEquals(1, filter.getAsJsonArray("acChars").size())
        assertNull(filter.get("easChars"))
    }

    // step 3 of clause 8.14.2.3: with nothing but the identity of the AC in the request, the EEC may use what the AC registered
    @Test
    fun case_81b5b6e028a0_aRequestWithNothingButTheAcIdUsesTheRegistrationOfTheAc() {
        clients.register(1, AcRegistrationRequest("""{"acId": "com.example.player", "acType": "game"}""", "credentials", """[{"easId": "registered-eas"}]""", null, null))
        answerEcs(ecs, ees to false)
        answerDiscovery(ees, eas("5gms-as", "eas1.example"))
        clients.discoverEas(1, request(acProfile = """{"acId": "com.example.player"}"""))
        val filter = body(ees.requests.single()).getAsJsonObject("easDiscoveryFilter")
        assertEquals("game", filter.getAsJsonArray("acChars")[0].asJsonObject.getAsJsonObject("acProf").get("acType").asString)
        assertEquals("registered-eas", filter.getAsJsonArray("easChars")[0].asJsonObject.get("easId").asString)
    }

    @Test
    fun case_81b5b6e028a0_aRequestWithMoreThanTheAcIdIsNotMergedWithTheRegistration() {
        clients.register(1, AcRegistrationRequest("""{"acId": "com.example.player", "acType": "game"}""", "credentials", """[{"easId": "registered-eas"}]""", null, null))
        answerEcs(ecs, ees to false)
        answerDiscovery(ees, eas("5gms-as", "eas1.example"))
        clients.discoverEas(1, request(acProfile = """{"acId": "com.example.player", "acType": "video"}"""))
        val filter = body(ees.requests.single()).getAsJsonObject("easDiscoveryFilter")
        assertEquals("video", filter.getAsJsonArray("acChars")[0].asJsonObject.getAsJsonObject("acProf").get("acType").asString)
        assertNull(filter.get("easChars"))
    }

    // clause 8.3.2.1: the ECS configuration information that the AC gave is used for the initial service provisioning for it
    @Test
    fun case_81b5b6e028a0_theEcsThatTheAcGaveIsAskedInsteadOfTheConfiguredOne() {
        clients.register(1, AcRegistrationRequest(profile, "credentials", null, null, listOf(EcsConfigurationInformation(ecs2.apiRoot, "ecsp-1"))))
        answerEcs(ecs2, ees to false)
        answerDiscovery(ees, eas("5gms-as", "eas1.example"))
        assertEquals(1, found(clients.discoverEas(1, request())).size())
        assertEquals(0, ecs.requests.size)
        assertEquals(1, ecs2.requests.size)
    }

    @Test
    fun case_81b5b6e028a0_theEcsOfAnotherClientIsNotUsed() {
        clients.register(2, AcRegistrationRequest(profile, "credentials", null, null, listOf(EcsConfigurationInformation(ecs2.apiRoot))))
        answerEcs(ecs, ees to false)
        answerDiscovery(ees, eas("5gms-as", "eas1.example"))
        clients.discoverEas(1, request())
        assertEquals(1, ecs.requests.size)
        assertEquals(0, ecs2.requests.size)
    }

    @Test
    fun case_81b5b6e028a0_theNextEcsAndTheNextEesAreAskedWhenTheFirstOnesFindNothing() {
        clients.register(
            1, AcRegistrationRequest(profile, "credentials", null, null, listOf(EcsConfigurationInformation(ecs2.apiRoot), EcsConfigurationInformation(ecs.apiRoot)))
        )
        ecs2.answer("POST", provisioning, EdgeServerDouble.Response(500))
        answerEcs(ecs, ees to false, ees2 to false)
        answerDiscovery(ees)
        answerDiscovery(ees2, eas("5gms-as", "eas9.example"))
        val list = found(clients.discoverEas(1, request()))
        assertEquals("eas9.example", list[0].asJsonObject.getAsJsonObject("eas").getAsJsonObject("endPt").get("fqdn").asString)
        assertEquals(1, ecs2.requests.size)
        assertEquals(1, ees.requests.size)
    }

    @Test
    fun case_81b5b6e028a0_anEesThatRequiresARegistrationAfterAllGetsOneAndTheRegistrationEnds() {
        answerEcs(ecs, ees to false)
        ees.answerOnce("POST", discovery, EdgeServerDouble.Response(403, """{"status": 403, "cause": "REGISTRATION_REQUIRED"}"""))
        answerRegistration(ees)
        answerDiscovery(ees, eas("5gms-as", "eas1.example"))
        assertEquals(1, found(clients.discoverEas(1, request())).size())
        assertEquals(listOf(discovery, registration, discovery, "$registration/ctx-1"), ees.requests.map { it.path })
    }

    // step 2 of clause 8.14.2.3: the EEC checks the security credentials and validates the request before it asks any server
    @Test
    fun case_81b5b6e028a0_aRequestThatIsNotValidAsksNoServer() {
        answerEcs(ecs, ees to false)
        assertTrue(cause(clients.discoverEas(1, request(credentials = null))).contains("security credentials"))
        assertTrue(cause(clients.discoverEas(1, request(acProfile = null))).contains("AC profile"))
        assertTrue(cause(clients.discoverEas(1, request(acProfile = """{"acType": "x"}"""))).contains("AC profile"))
        assertTrue(cause(clients.discoverEas(1, request(easCharacteristics = "[]"))).contains("EAS characteristics"))
        nothingAsked()
    }

    @Test
    fun case_81b5b6e028a0_withoutAnEcsTheFailureResponseHasTheCause() {
        edge.ecsApiRoot = null
        assertTrue(cause(clients.discoverEas(1, request())).contains("Edge Configuration Server"))
    }

    @Test
    fun case_81b5b6e028a0_anEcsThatRefusesGivesTheFailureResponse() {
        ecs.answer("POST", provisioning, EdgeServerDouble.Response(500))
        assertTrue(cause(clients.discoverEas(1, request())).contains("500"))
    }

    @Test
    fun case_81b5b6e028a0_anEesThatFindsNoEasGivesTheFailureResponseAndLeavesNoRegistration() {
        answerEcs(ecs, ees to true)
        answerRegistration(ees)
        answerDiscovery(ees)
        assertTrue(cause(clients.discoverEas(1, request())).contains("no EAS"))
        assertEquals("DELETE", ees.requests.last().method)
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

    private fun send(vararg entries: Pair<String, Any?>) {
        recorder.clear()
        handler.IncomingHandler().handleMessage(edgeMessage(EdgeApplicationClientMessageTypes.EAS_DISCOVERY_REQUEST, replyTo, *entries))
        // the EEC asks the servers on a thread of its own, which the sender of the message does not wait for
        verify(timeout = 10000, exactly = 1) { outgoing.sendMessage(EdgeApplicationClientMessageTypes.EAS_DISCOVERY_REQUEST_REPLY, any(), replyTo) }
    }

    @Test
    fun case_81b5b6e028a0_theDiscoveryMessageIsAnsweredWithTheDiscoveredEasList() {
        answerEcs(ecs, ees to false)
        answerDiscovery(ees, eas("5gms-as", "eas1.example"))
        send(Keys.AC_PROFILE to profile, Keys.SECURITY_CREDENTIALS to "credentials")
        assertEquals(true, recorder.values[SessionHandlerBundleKeys.SUCCEEDED])
        val list = JsonParser().parse(recorder.values[Keys.DISCOVERED_EAS] as String).asJsonArray
        assertEquals("5gms-as", list[0].asJsonObject.getAsJsonObject("eas").get("easId").asString)
        assertNull(recorder.values[Keys.CAUSE])
    }

    @Test
    fun case_81b5b6e028a0_theDiscoveryMessageThatFailsIsAnsweredWithTheCause() {
        send(Keys.AC_PROFILE to profile)
        assertEquals(false, recorder.values[SessionHandlerBundleKeys.SUCCEEDED])
        assertTrue((recorder.values[Keys.CAUSE] as String).contains("security credentials"))
        assertNull(recorder.values[Keys.DISCOVERED_EAS])
    }
}
