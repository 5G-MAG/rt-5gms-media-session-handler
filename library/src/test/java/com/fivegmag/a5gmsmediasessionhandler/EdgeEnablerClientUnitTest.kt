package com.fivegmag.a5gmsmediasessionhandler

import com.fivegmag.a5gmscommonlibrary.models.EasDiscoveryTemplate
import com.fivegmag.a5gmsmediasessionhandler.controller.EdgeEnablerClient
import com.fivegmag.a5gmsmediasessionhandler.controller.EdgeEndpoint
import com.fivegmag.a5gmsmediasessionhandler.controller.EdgeProtocolException
import com.google.gson.JsonParser
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * The EEC of the Media Session Handler towards the Edge Configuration Server (EDGE-4, Eecs_ServiceProvisioning) and the Edge Enabler Server
 * (EDGE-1, Eees_EECRegistration and Eees_EASDiscovery), with the operations of clauses 7.2.2.2, 5.2.2.2 and 5.3.2.2 of TS 24.558 and the data
 * types of its OpenAPI files (cases 42a4ecb0102c and 8135333307dd of ProjectTrackers issue 249).
 */
class EdgeEnablerClientUnitTest {
    private val ecs = EdgeServerDouble()
    private val ees = EdgeServerDouble()
    private val client = EdgeEnablerClient(OkHttpClient(), "eec-1")

    @After
    fun stop() {
        ecs.close()
        ees.close()
    }

    private fun json(text: String) = JsonParser().parse(text).asJsonObject

    private fun provisioningAnswer() = """{"ednCnfgInfo": [{"ednConInfo": {"dnn": "edge"}, "eess": [
        {"eesId": "ees-1", "endPt": {"uri": "${ees.apiRoot}"}, "eecRegConf": true},
        {"eesId": "ees-2", "endPt": {"fqdn": "ees2.example"}, "eecRegConf": false}]}]}"""

    // ---- EDGE-4: clause 7.2.2.2.2 of TS 24.558

    @Test
    fun case_8135333307dd_theServiceProvisioningRequestIsAPostWithTheEecIdToTheRequestResource() {
        ecs.answer("POST", "/eecs-serviceprovisioning/v1/request", EdgeServerDouble.Response(200, provisioningAnswer()))
        client.requestServiceProvisioning(ecs.apiRoot)
        val request = ecs.requests.single()
        assertEquals("POST", request.method)
        assertEquals("/eecs-serviceprovisioning/v1/request", request.path)
        assertTrue(request.contentType!!.startsWith("application/json"))
        assertEquals("eec-1", json(request.body).get("eecId").asString)
    }

    @Test
    fun case_8135333307dd_theEdgeEnablerServersOfTheResponseAreReturned() {
        ecs.answer("POST", "/eecs-serviceprovisioning/v1/request", EdgeServerDouble.Response(200, provisioningAnswer()))
        val servers = client.requestServiceProvisioning(ecs.apiRoot)
        assertEquals(listOf("ees-1", "ees-2"), servers.map { it.eesId })
        assertEquals(true, servers[0].eecRegConf)
        assertEquals(false, servers[1].eecRegConf)
        assertEquals(ees.apiRoot, servers[0].endPt!!.uri)
        assertEquals("ees2.example", servers[1].endPt!!.fqdn)
    }

    @Test
    fun anEdgeConfigurationServerThatHasNoMatchingConfigurationAnswers204AndThereIsNoServer() {
        ecs.answer("POST", "/eecs-serviceprovisioning/v1/request", EdgeServerDouble.Response(204))
        assertTrue(client.requestServiceProvisioning(ecs.apiRoot).isEmpty())
    }

    @Test
    fun aRefusalOfTheServiceProvisioningRequestIsAnError() {
        ecs.answer("POST", "/eecs-serviceprovisioning/v1/request", EdgeServerDouble.Response(403, """{"cause": "UNAUTHORIZED_EEC"}"""))
        try {
            client.requestServiceProvisioning(ecs.apiRoot)
            fail("the refusal has to be an error")
        } catch (e: EdgeProtocolException) {
            assertEquals(403, e.status)
            assertEquals("UNAUTHORIZED_EEC", e.problemCause)
        }
    }

    // ---- the endpoint of a server (EndPoint, clause 6.1 of TS 29.558): the apiRoot is the uri, else the fqdn or an address

    @Test
    fun theApiRootOfAnEndpointIsItsUriElseItsFqdnOrAnAddress() {
        assertEquals("https://ees.example/prefix", EdgeEndpoint(uri = "https://ees.example/prefix/").apiRoot())
        assertEquals("https://ees.example", EdgeEndpoint(fqdn = "ees.example").apiRoot())
        assertEquals("https://192.0.2.5", EdgeEndpoint(ipv4Addrs = listOf("192.0.2.5")).apiRoot())
        assertEquals("https://[2001:db8::5]", EdgeEndpoint(ipv6Addrs = listOf("2001:db8::5")).apiRoot())
        assertNull(EdgeEndpoint().apiRoot())
    }

    // ---- EDGE-1, registration: clause 5.2.2.2.2 of TS 24.558

    @Test
    fun case_42a4ecb0102c_theEecRegistersWithAPostOfTheEecIdOnTheRegistrationsCollectionAndKeepsTheLocation() {
        ees.answer("POST", "/eees-eecregistration/v1/registrations", EdgeServerDouble.Response(201, """{"eecId": "eec-1", "eecCntxId": "ctx-9"}""", "/eees-eecregistration/v1/registrations/r1"))
        val registration = client.register(ees.apiRoot)
        val request = ees.requests.single()
        assertEquals("POST", request.method)
        assertEquals("eec-1", json(request.body).get("eecId").asString)
        assertEquals(ees.apiRoot + "/eees-eecregistration/v1/registrations/r1", registration.url)
        assertEquals("ctx-9", registration.eecContextId)
    }

    @Test
    fun aRefusedRegistrationIsAnError() {
        ees.answer("POST", "/eees-eecregistration/v1/registrations", EdgeServerDouble.Response(403, """{"cause": "UNAUTHORIZED_EEC"}"""))
        try {
            client.register(ees.apiRoot)
            fail("the refusal has to be an error")
        } catch (e: EdgeProtocolException) {
            assertEquals(403, e.status)
        }
    }

    @Test
    fun theRegistrationIsRemovedWithADeleteOnItsResource() {
        ees.answer("DELETE", "/eees-eecregistration/v1/registrations/r1", EdgeServerDouble.Response(204))
        client.deregister(ees.apiRoot + "/eees-eecregistration/v1/registrations/r1")
        assertEquals("DELETE", ees.requests.single().method)
        assertEquals("/eees-eecregistration/v1/registrations/r1", ees.requests.single().path)
    }

    // ---- EDGE-1, discovery: clause 5.3.2.2.2 of TS 24.558

    private val discoveryPath = "/eees-easdiscovery/v1/eas-profiles/request-discovery"
    private val discoveryAnswer = """{"discoveredEas": [
        {"eas": {"easId": "com.example.media", "endPt": {"fqdn": "eas1.example"}, "provId": "p1"}, "lifeTime": "2026-12-24T13:00:00Z"},
        {"eas": {"easId": "com.example.media", "endPt": {"ipv4Addrs": ["192.0.2.7"]}}}]}"""

    @Test
    fun case_42a4ecb0102c_theDiscoveryIsAPostWithTheRequestorAndTheFilterOfTheTemplate() {
        ees.answer("POST", discoveryPath, EdgeServerDouble.Response(200, discoveryAnswer))
        client.discover(ees.apiRoot, EasDiscoveryTemplate(easId = "com.example.media", easType = "media", easFeatures = arrayListOf("f1", "f2")))
        val body = json(ees.requests.single().body)
        assertEquals("eec-1", body.getAsJsonObject("requestorId").get("eecId").asString)
        val characteristics = body.getAsJsonObject("easDiscoveryFilter").getAsJsonArray("easChars")
        assertEquals(1, characteristics.size())
        val one = characteristics[0].asJsonObject
        assertEquals("com.example.media", one.get("easId").asString)
        assertEquals("media", one.get("easType").asString)
        assertEquals(listOf("f1", "f2"), one.getAsJsonArray("svcFeats").map { it.asString })
        assertTrue(!one.has("easProvId"))
    }

    @Test
    fun eachAcceptableProviderIsOneCharacteristicOfTheFilter() {
        ees.answer("POST", discoveryPath, EdgeServerDouble.Response(200, discoveryAnswer))
        client.discover(ees.apiRoot, EasDiscoveryTemplate(easType = "media", easProviderIds = arrayListOf("p1", "p2")))
        val characteristics = json(ees.requests.single().body).getAsJsonObject("easDiscoveryFilter").getAsJsonArray("easChars")
        assertEquals(listOf("p1", "p2"), characteristics.map { it.asJsonObject.get("easProvId").asString })
        assertTrue(characteristics.all { it.asJsonObject.get("easType").asString == "media" })
    }

    @Test
    fun case_42a4ecb0102c_theDiscoveredEasInstancesAreReturnedWithTheirEndpoints() {
        ees.answer("POST", discoveryPath, EdgeServerDouble.Response(200, discoveryAnswer))
        val found = client.discover(ees.apiRoot, EasDiscoveryTemplate(easId = "com.example.media"))
        assertEquals(2, found.size)
        assertEquals("com.example.media", found[0].easId)
        assertEquals("eas1.example", found[0].endPt!!.fqdn)
        assertEquals("p1", found[0].provId)
        assertEquals(listOf("192.0.2.7"), found[1].endPt!!.ipv4Addrs)
    }

    @Test
    fun anEdgeEnablerServerThatKnowsNoSuchInstanceGivesAnEmptyList() {
        ees.answer("POST", discoveryPath, EdgeServerDouble.Response(200, """{"discoveredEas": []}"""))
        assertTrue(client.discover(ees.apiRoot, EasDiscoveryTemplate(easId = "x")).isEmpty())
    }

    @Test
    fun aDiscoveryBeforeTheRegistrationThatThePolicyRequiresIsRefusedWithTheCauseRegistrationRequired() {
        ees.answer("POST", discoveryPath, EdgeServerDouble.Response(403, """{"cause": "REGISTRATION_REQUIRED"}"""))
        try {
            client.discover(ees.apiRoot, EasDiscoveryTemplate(easId = "x"))
            fail("the refusal has to be an error")
        } catch (e: EdgeProtocolException) {
            assertEquals(403, e.status)
            assertEquals("REGISTRATION_REQUIRED", e.problemCause)
        }
    }
}
