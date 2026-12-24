package com.fivegmag.a5gmsmediasessionhandler

import com.fivegmag.a5gmscommonlibrary.models.ClientEdgeResourcesConfiguration
import com.fivegmag.a5gmscommonlibrary.models.EasDiscoveryTemplate
import com.fivegmag.a5gmscommonlibrary.models.EdgeProcessingEligibilityCriteria
import com.fivegmag.a5gmscommonlibrary.models.ServiceAccessInformation
import com.fivegmag.a5gmscommonlibrary.models.TimeWindow
import com.fivegmag.a5gmsmediasessionhandler.controller.EdgeController
import com.fivegmag.a5gmsmediasessionhandler.controller.FlowEndpoints
import com.google.gson.JsonParser
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.OffsetDateTime

/**
 * The media delivery session of an edge-enabled Media Session Handler, steps 11 to 15 and 22 to 23 of the client-driven flow (clause 8.1 of
 * TS 26.501): it determines the eligibility from the Service Access Information, asks the ECS for an EES, registers with it, asks it for the
 * EAS instances that match the discovery template and selects one (cases f2178a6ba04f, 42a4ecb0102c and 8135333307dd of ProjectTrackers issue 249).
 * A failure of any step leaves the media delivery session as it is.
 */
class EdgeControllerUnitTest {
    private val ecs = EdgeServerDouble()
    private val ees = EdgeServerDouble()
    private val ees2 = EdgeServerDouble()
    private val now = OffsetDateTime.parse("2026-12-24T12:00:00Z")
    private val controller = EdgeController(OkHttpClient()).also {
        it.ecsApiRoot = ecs.apiRoot
        it.eecId = "eec-1"
        it.now = { now }
        it.background = { task -> task.run() }
        it.flows = {
            object : FlowEndpoints {
                override fun ueIpv4Address(): String? = null
                override fun resolve(domainName: String): List<String> = emptyList()
            }
        }
    }
    private val url = "https://media.example/live/manifest.mpd"
    private val template = EasDiscoveryTemplate(easId = "5gms-as", easType = "5GMS AS", easProviderIds = arrayListOf("provider-1"), easFeatures = arrayListOf("hls"))

    @After
    fun stop() {
        ecs.close()
        ees.close()
        ees2.close()
    }

    private fun sai(criteria: EdgeProcessingEligibilityCriteria? = null, configured: Boolean = true) = ServiceAccessInformation(
        "ps-1", "DOWNLINK", null, null, null,
        clientEdgeResourcesConfiguration = if (configured) ClientEdgeResourcesConfiguration(criteria, template) else null
    )

    private fun provisioning(vararg servers: Triple<String, EdgeServerDouble, Boolean>) = """{"ednCnfgInfo": [{"ednConInfo": {"dnn": "edge"}, "eess": [${
        servers.joinToString(",") { """{"eesId": "${it.first}", "endPt": {"uri": "${it.second.apiRoot}"}, "eecRegConf": ${it.third}}""" }
    }]}]}"""

    private fun eas(id: String, host: String) = """{"eas": {"easId": "$id", "endPt": {"fqdn": "$host"}, "provId": "provider-1"}, "lifeTime": "2027-01-01T00:00:00Z"}"""

    private fun answerEcs(vararg servers: Triple<String, EdgeServerDouble, Boolean>) =
        ecs.answer("POST", "/eecs-serviceprovisioning/v1/request", EdgeServerDouble.Response(200, provisioning(*servers)))

    private fun answerRegistration(server: EdgeServerDouble, id: String = "ctx-1") =
        server.answer("POST", "/eees-eecregistration/v1/registrations", EdgeServerDouble.Response(201, """{"eecId": "eec-1", "eecCntxId": "$id"}""", "${server.apiRoot}/eees-eecregistration/v1/registrations/$id"))

    private fun answerDiscovery(server: EdgeServerDouble, vararg found: String) =
        server.answer("POST", "/eees-easdiscovery/v1/eas-profiles/request-discovery", EdgeServerDouble.Response(200, """{"discoveredEas": [${found.joinToString(",")}]}"""))

    private fun nothingAsked() {
        assertEquals(0, ecs.requests.size)
        assertEquals(0, ees.requests.size)
    }

    // ---- step 11: no configuration, no edge resources

    @Test
    fun withoutAClientEdgeResourcesConfigurationNothingIsAskedOfAnyServer() {
        assertNull(controller.discover(1, sai(configured = false), url))
        nothingAsked()
    }

    @Test
    fun aSessionThatIsNotEligibleAsksNothing() {
        val past = TimeWindow("2026-12-01T00:00:00Z", "2026-12-02T00:00:00Z")
        assertNull(controller.discover(1, sai(EdgeProcessingEligibilityCriteria(timeWindows = arrayListOf(past))), url))
        nothingAsked()
    }

    @Test
    fun withoutTheAddressOfAnEdgeConfigurationServerNothingIsAsked() {
        controller.ecsApiRoot = null
        assertNull(controller.discover(1, sai(), url))
        nothingAsked()
    }

    @Test
    fun whenOnlyTheApplicationTriggersTheRequestTheApplicationHasToHaveMadeIt() {
        val criteria = EdgeProcessingEligibilityCriteria(appRequest = true)
        answerEcs(Triple("ees-1", ees, true))
        answerRegistration(ees)
        answerDiscovery(ees, eas("5gms-as", "eas1.example"))
        assertNull(controller.discover(1, sai(criteria), url))
        nothingAsked()
        controller.applicationRequested = { it == 2 }
        assertNull(controller.discover(1, sai(criteria), url))
        assertNotNull(controller.discover(2, sai(criteria), url))
    }

    // ---- steps 13 to 15, 22 and 23

    @Test
    fun theEesOfTheEcsIsRegisteredWithAndAskedForTheEasInstancesOfTheTemplate() {
        answerEcs(Triple("ees-1", ees, true))
        answerRegistration(ees)
        answerDiscovery(ees, eas("5gms-as", "eas1.example"), eas("5gms-as", "eas2.example"))
        val selection = controller.discover(1, sai(), url)!!
        assertEquals(listOf("/eecs-serviceprovisioning/v1/request"), ecs.requests.map { it.path })
        assertEquals(listOf("/eees-eecregistration/v1/registrations", "/eees-easdiscovery/v1/eas-profiles/request-discovery"), ees.requests.map { it.path })
        val characteristics = JsonParser().parse(ees.requests[1].body).asJsonObject.getAsJsonObject("easDiscoveryFilter").getAsJsonArray("easChars").single().asJsonObject
        assertEquals("5gms-as", characteristics.get("easId").asString)
        assertEquals("5GMS AS", characteristics.get("easType").asString)
        assertEquals("provider-1", characteristics.get("easProvId").asString)
        assertEquals("eas1.example", selection.eas.endPt!!.fqdn)
        assertEquals(2, selection.candidates.size)
        assertEquals(selection, controller.selectionOf(1))
    }

    @Test
    fun anEesThatDoesNotAskForARegistrationIsAskedWithoutOne() {
        answerEcs(Triple("ees-1", ees, false))
        answerDiscovery(ees, eas("5gms-as", "eas1.example"))
        assertEquals("eas1.example", controller.discover(1, sai(), url)!!.eas.endPt!!.fqdn)
        assertEquals(listOf("/eees-easdiscovery/v1/eas-profiles/request-discovery"), ees.requests.map { it.path })
    }

    @Test
    fun anEesThatRequiresARegistrationAfterAllGetsOne() {
        answerEcs(Triple("ees-1", ees, false))
        ees.answerOnce("POST", "/eees-easdiscovery/v1/eas-profiles/request-discovery", EdgeServerDouble.Response(403, """{"status": 403, "cause": "REGISTRATION_REQUIRED"}"""))
        answerRegistration(ees)
        answerDiscovery(ees, eas("5gms-as", "eas1.example"))
        assertEquals("eas1.example", controller.discover(1, sai(), url)!!.eas.endPt!!.fqdn)
        assertEquals(
            listOf("/eees-easdiscovery/v1/eas-profiles/request-discovery", "/eees-eecregistration/v1/registrations", "/eees-easdiscovery/v1/eas-profiles/request-discovery"),
            ees.requests.map { it.path }
        )
    }

    @Test
    fun theNextEesIsAskedWhenTheFirstOneFindsNoEas() {
        answerEcs(Triple("ees-1", ees, true), Triple("ees-2", ees2, true))
        answerRegistration(ees)
        answerDiscovery(ees)
        answerRegistration(ees2, "ctx-2")
        answerDiscovery(ees2, eas("5gms-as", "eas9.example"))
        val selection = controller.discover(1, sai(), url)!!
        assertEquals("eas9.example", selection.eas.endPt!!.fqdn)
        // the registration at the first EES, which found nothing, is removed again
        assertEquals("DELETE", ees.requests.last().method)
        assertEquals("/eees-eecregistration/v1/registrations/ctx-1", ees.requests.last().path)
    }

    // ---- a failure never stops the session

    @Test
    fun anEcsThatHasNoConfigurationLeavesTheSessionAsItIs() {
        ecs.answer("POST", "/eecs-serviceprovisioning/v1/request", EdgeServerDouble.Response(204))
        assertNull(controller.discover(1, sai(), url))
        assertEquals(0, ees.requests.size)
    }

    @Test
    fun anEcsThatRefusesLeavesTheSessionAsItIs() {
        ecs.answer("POST", "/eecs-serviceprovisioning/v1/request", EdgeServerDouble.Response(500))
        assertNull(controller.discover(1, sai(), url))
    }

    @Test
    fun anEcsThatCannotBeReachedLeavesTheSessionAsItIs() {
        controller.ecsApiRoot = "http://127.0.0.1:1"
        assertNull(controller.discover(1, sai(), url))
    }

    @Test
    fun anEesThatFindsNoEasLeavesNoRegistrationBehind() {
        answerEcs(Triple("ees-1", ees, true))
        answerRegistration(ees)
        answerDiscovery(ees)
        assertNull(controller.discover(1, sai(), url))
        assertEquals("DELETE", ees.requests.last().method)
        assertNull(controller.selectionOf(1))
    }

    @Test
    fun anEesThatRefusesTheDiscoveryLeavesNoRegistrationBehind() {
        answerEcs(Triple("ees-1", ees, true))
        answerRegistration(ees)
        ees.answer("POST", "/eees-easdiscovery/v1/eas-profiles/request-discovery", EdgeServerDouble.Response(500))
        assertNull(controller.discover(1, sai(), url))
        assertEquals("DELETE", ees.requests.last().method)
    }

    // ---- the end of the session

    @Test
    fun theRegistrationEndsWithTheMediaDeliverySession() {
        answerEcs(Triple("ees-1", ees, true))
        answerRegistration(ees)
        answerDiscovery(ees, eas("5gms-as", "eas1.example"))
        ees.answer("DELETE", "/eees-eecregistration/v1/registrations/ctx-1", EdgeServerDouble.Response(204))
        assertNotNull(controller.discover(1, sai(), url))
        controller.resetClientSession(1)
        assertEquals("DELETE", ees.requests.last().method)
        assertEquals("/eees-eecregistration/v1/registrations/ctx-1", ees.requests.last().path)
        assertNull(controller.selectionOf(1))
        val count = ees.requests.size
        controller.resetClientSession(1)
        assertEquals(count, ees.requests.size)
    }

    @Test
    fun aNewDiscoveryOfTheSameClientEndsTheRegistrationOfTheEarlierOne() {
        answerEcs(Triple("ees-1", ees, true))
        answerRegistration(ees)
        answerDiscovery(ees, eas("5gms-as", "eas1.example"))
        assertNotNull(controller.discover(1, sai(), url))
        assertNotNull(controller.discover(1, sai(), url))
        assertEquals(listOf("POST", "POST", "DELETE", "POST", "POST"), ees.requests.map { it.method })
    }

    // ---- step 24 (ProjectTrackers issue 149, case c984117586d2): the host name of the Media Entry Point resolves to the selected EAS instance

    private fun easAt(endPt: String) = """{"eas": {"easId": "5gms-as", "endPt": $endPt, "provId": "provider-1"}, "lifeTime": "2027-01-01T00:00:00Z"}"""

    private fun discoverWith(endPt: String, resolver: (String) -> List<String> = { emptyList() }) {
        answerEcs(Triple("ees-1", ees, true))
        answerRegistration(ees)
        answerDiscovery(ees, easAt(endPt))
        controller.flows = {
            object : FlowEndpoints {
                override fun ueIpv4Address(): String? = null
                override fun resolve(domainName: String): List<String> = resolver(domainName)
            }
        }
        assertNotNull(controller.discover(1, sai(), url))
    }

    @Test
    fun case_c984117586d2_theHostNameOfTheMediaEntryPointResolvesToTheAddressesOfTheSelectedEas() {
        discoverWith("""{"ipv4Addrs": ["192.0.2.10", "192.0.2.11"], "ipv6Addrs": ["2001:db8::10"]}""")
        val record = controller.hostRecordsOf(1, url)!!.single()
        assertEquals("media.example", record.hostName)
        assertEquals(listOf("192.0.2.10", "192.0.2.11", "2001:db8::10"), record.addresses)
    }

    @Test
    fun case_c984117586d2_anEasThatIsKnownByItsFqdnGivesTheAddressesThatTheFqdnResolvesTo() {
        discoverWith("""{"fqdn": "eas1.example"}""") { if (it == "eas1.example") listOf("192.0.2.20") else emptyList() }
        assertEquals(listOf("192.0.2.20"), controller.hostRecordsOf(1, url)!!.single().addresses)
    }

    @Test
    fun case_c984117586d2_anEasWithoutAnyAddressGivesNoRecordAndTheSystemResolvesTheHostName() {
        discoverWith("""{"fqdn": "eas1.example"}""")
        assertNull(controller.hostRecordsOf(1, url))
    }

    @Test
    fun case_c984117586d2_aMediaEntryPointWithoutAHostNameGivesNoRecord() {
        discoverWith("""{"ipv4Addrs": ["192.0.2.10"]}""")
        assertNull(controller.hostRecordsOf(1, "https://203.0.113.5/live/manifest.mpd"))
        assertNull(controller.hostRecordsOf(1, "https://[2001:db8::5]/live/manifest.mpd"))
        assertNull(controller.hostRecordsOf(1, "not a url"))
    }

    @Test
    fun case_c984117586d2_aSessionWithoutASelectedEasGivesNoRecord() {
        assertNull(controller.hostRecordsOf(1, url))
        discoverWith("""{"ipv4Addrs": ["192.0.2.10"]}""")
        controller.resetClientSession(1)
        assertNull(controller.hostRecordsOf(1, url))
    }
}
