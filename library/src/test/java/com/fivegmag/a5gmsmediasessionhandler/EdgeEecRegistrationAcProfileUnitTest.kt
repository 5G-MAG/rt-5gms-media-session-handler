package com.fivegmag.a5gmsmediasessionhandler

import android.os.Messenger
import com.fivegmag.a5gmscommonlibrary.helpers.EecServices
import com.fivegmag.a5gmsmediasessionhandler.controller.EasDiscoveryRequest
import com.fivegmag.a5gmsmediasessionhandler.controller.EdgeAcOutcome
import com.fivegmag.a5gmsmediasessionhandler.controller.EdgeApplicationClients
import com.fivegmag.a5gmsmediasessionhandler.controller.EdgeController
import com.fivegmag.a5gmsmediasessionhandler.controller.FlowEndpoints
import com.fivegmag.a5gmsmediasessionhandler.controller.ServicesSubscriptionRequest
import com.fivegmag.a5gmsmediasessionhandler.controller.UeIdRequest
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.mockk.mockk
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The AC profile at the EES (case 81b5b6e028a0 of ProjectTrackers issue 249): when the EEC registers with an EES (EDGE-1) for an operation that an
 * Application Client asked for, the EEC registration request carries the profile of that AC (clause 8.4.2.3.2 of TS 23.558: "AC Profile(s) ... Profiles
 * of ACs for which the EEC provides edge enabling services"). The ECS and the EES are doubles.
 */
class EdgeEecRegistrationAcProfileUnitTest {
    private val ecs = EdgeServerDouble()
    private val ees = EdgeServerDouble()
    private val ees2 = EdgeServerDouble()
    private val edge = EdgeController(OkHttpClient()).also {
        it.ecsApiRoot = ecs.apiRoot
        it.eecId = "eec-1"
        it.flows = {
            object : FlowEndpoints {
                override fun ueIpv4Address(): String = "10.0.0.5"
                override fun resolve(domainName: String): List<String> = emptyList()
            }
        }
        it.background = { task -> task.run() }
    }
    private val clients = EdgeApplicationClients(edge)
    private val profile = """{"acId": "com.example.player", "acType": "media", "prefEcsps": ["ecsp-1"]}"""
    private val provisioning = "/eecs-serviceprovisioning/v1/request"
    private val registration = "/eees-eecregistration/v1/registrations"
    private val discovery = "/eees-easdiscovery/v1/eas-profiles/request-discovery"
    private val ueIdentifier = "/eees-ueidentifier/v1/get"

    @After
    fun stopDoubles() {
        ecs.close()
        ees.close()
        ees2.close()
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

    private fun body(request: EdgeServerDouble.Request): JsonObject = JsonParser().parse(request.body).asJsonObject
    private fun registrationBodies(server: EdgeServerDouble) = server.requests.filter { it.method == "POST" && it.path == registration }.map { body(it) }

    @Test
    fun case_81b5b6e028a0_theEecRegistrationAtTheEesCarriesTheAcProfileOfTheDiscoveryRequest() {
        answerEcs(ees to true)
        answerRegistration(ees)
        answerDiscovery(ees, eas("5gms-as", "eas1.example"))
        assertTrue(clients.discoverEas(1, EasDiscoveryRequest(profile, "credentials", null)) is EdgeAcOutcome.Success)
        val sent = registrationBodies(ees).single()
        assertEquals("eec-1", sent.get("eecId").asString)
        assertEquals(1, sent.getAsJsonArray("acProfs").size())
        assertEquals("com.example.player", sent.getAsJsonArray("acProfs")[0].asJsonObject.get("acId").asString)
        assertEquals("media", sent.getAsJsonArray("acProfs")[0].asJsonObject.get("acType").asString)
    }

    // the AC profile is the one that the AC gave, the preferred ECSP list included (the ACProfile of the registration has it)
    @Test
    fun case_81b5b6e028a0_theAcProfileAtTheEesIsTheOneThatTheAcGave() {
        answerEcs(ees to true)
        answerRegistration(ees)
        answerDiscovery(ees, eas("5gms-as", "eas1.example"))
        clients.discoverEas(1, EasDiscoveryRequest(profile, "credentials", null))
        assertEquals(JsonParser().parse(profile), registrationBodies(ees).single().getAsJsonArray("acProfs")[0])
    }

    // an EES that needs the EEC registered before it answers gets the registration with the AC profile as well
    @Test
    fun case_81b5b6e028a0_theRegistrationThatTheEesAsksForAfterAllCarriesTheAcProfile() {
        answerEcs(ees to false)
        ees.answerOnce("POST", discovery, EdgeServerDouble.Response(403, """{"status": 403, "cause": "REGISTRATION_REQUIRED"}"""))
        answerRegistration(ees)
        answerDiscovery(ees, eas("5gms-as", "eas1.example"))
        assertTrue(clients.discoverEas(1, EasDiscoveryRequest(profile, "credentials", null)) is EdgeAcOutcome.Success)
        assertEquals("com.example.player", registrationBodies(ees).single().getAsJsonArray("acProfs")[0].asJsonObject.get("acId").asString)
    }

    // the EEC services subscription executes the EAS discovery for the AC profile of the subscription: its registration carries that profile
    @Test
    fun case_81b5b6e028a0_theEasDiscoveryServiceOfASubscriptionRegistersTheEecWithTheAcProfileOfTheSubscription() {
        answerEcs(ees to true)
        answerRegistration(ees)
        answerDiscovery(ees, eas("5gms-as", "eas1.example"))
        val subscribed = clients.subscribe(1, mockk<Messenger>(), ServicesSubscriptionRequest(profile, "credentials", null, listOf(EecServices.EAS_DISCOVERY)))
        clients.execute((subscribed as EdgeAcOutcome.Success).value.subscriptionId)
        assertEquals("com.example.player", registrationBodies(ees).single().getAsJsonArray("acProfs")[0].asJsonObject.get("acId").asString)
    }

    // an EES that cannot match the AC profile refuses the registration (the EES has no EAS for the AC): the next EES is asked
    @Test
    fun case_81b5b6e028a0_anEesThatRefusesTheRegistrationLeavesTheNextEesToBeAsked() {
        answerEcs(ees to true, ees2 to true)
        ees.answer("POST", registration, EdgeServerDouble.Response(404, """{"status": 404, "cause": "RESOURCE_NOT_FOUND"}"""))
        answerRegistration(ees2, "ctx-2")
        answerDiscovery(ees2, eas("5gms-as", "eas9.example"))
        val outcome = clients.discoverEas(1, EasDiscoveryRequest(profile, "credentials", null))
        assertTrue(outcome is EdgeAcOutcome.Success)
        assertEquals(0, ees.requests.count { it.path == discovery })
        assertEquals("com.example.player", registrationBodies(ees2).single().getAsJsonArray("acProfs")[0].asJsonObject.get("acId").asString)
    }

    // the UE ID request has no AC profile (table 8.14.3.19-1), so the registration that it needs has none either
    @Test
    fun case_81b5b6e028a0_theRegistrationForAUeIdRequestHasNoAcProfile() {
        answerEcs(ees to true)
        answerRegistration(ees)
        ees.answer("POST", ueIdentifier, EdgeServerDouble.Response(200, """{"ueIds": [{"easId": "5gms-as", "edgeUeId": "edge-ue-1"}]}"""))
        assertTrue(clients.requestUeIds(1, UeIdRequest("credentials", listOf("5gms-as"))) is EdgeAcOutcome.Success)
        assertNull(registrationBodies(ees).single().get("acProfs"))
    }
}
