package com.fivegmag.a5gmsmediasessionhandler

import android.os.Handler
import android.os.Messenger
import com.fivegmag.a5gmscommonlibrary.helpers.RecommendationSources
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerBundleKeys as Keys
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerEvents
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerMessageTypes
import com.fivegmag.a5gmscommonlibrary.models.ApplicationFlowDescription
import com.fivegmag.a5gmscommonlibrary.models.ClientPolicySpecification
import com.fivegmag.a5gmscommonlibrary.models.IpAddr
import com.fivegmag.a5gmscommonlibrary.models.IpPacketFilterSet
import com.fivegmag.a5gmscommonlibrary.models.NetworkAssistanceSession
import com.fivegmag.a5gmscommonlibrary.models.ServiceAccessInformation
import com.fivegmag.a5gmsmediasessionhandler.controller.ClientEvent
import com.fivegmag.a5gmsmediasessionhandler.controller.ClientKey
import com.fivegmag.a5gmsmediasessionhandler.controller.DynamicPolicyController
import com.fivegmag.a5gmsmediasessionhandler.controller.DynamicPolicyRequests
import com.fivegmag.a5gmsmediasessionhandler.controller.FlowEndpoints
import com.fivegmag.a5gmsmediasessionhandler.controller.NetworkAssistanceController
import com.fivegmag.a5gmsmediasessionhandler.controller.NetworkAssistanceService
import com.fivegmag.a5gmsmediasessionhandler.models.ClientSessionData
import com.fivegmag.a5gmsmediasessionhandler.models.GeneralSessionStatus
import com.fivegmag.a5gmsmediasessionhandler.models.ServiceAccessInformationSessionData
import com.fivegmag.a5gmsmediasessionhandler.network.INetworkAssistanceApi
import com.fivegmag.a5gmsmediasessionhandler.network.NetworkAssistanceM5Client
import com.fivegmag.a5gmsmediasessionhandler.service.OutgoingMessageHandler
import com.google.gson.Gson
import com.google.gson.JsonParser
import io.mockk.mockk
import io.mockk.verify
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory

/**
 * The Network Assistance client of the Media Session Handler at reference point M5, as clauses 5.3.4 and 9.4 of TS 26.510 specify it. The Media AF is the
 * double of the tests (MediaAfDouble), the Media Session Handler is the real controller and service; the requests that it sends are read from the double.
 * Rows of the board that the read audit judged implemented and no test named: 0daab6f969ae, 0dd295af73f8, 4c59edacfc9e, 50b9e7111ceb, 5d555ff38cee,
 * 6e45fb906e94, 6fc52decdee6, 80305bd595af, 8b5f8402b631, 9b77d82cd704, bcee690a8de0, c166417152a1, c2184d49c017, e4e49aa06996, f0e479ba6f72,
 * fe0553a0ba4a (ProjectTrackers issue 39) and 255ab742e7a7, 2b91480f6e7f, 3dda116f741c, 47bc7663b36a, 8056da51467f, 841577581f16, 8b955be4f394,
 * a9474b1e87e8, bbdd1bf3d726, cfcb43d190c6, eb6d22291437, fa3a55db6823 (issue 41).
 */
class NetworkAssistanceM5RowsUnitTest {
    private val af = MediaAfDouble()
    private val otherAf = MediaAfDouble()
    private val sessions = HashMap<Int, ClientSessionData>()
    private val outgoing: OutgoingMessageHandler = mockk(relaxed = true)
    private val recorder = BundleRecorder()
    private val replyTo = Messenger(null as Handler?)
    private val builder get() = Retrofit.Builder().addConverterFactory(GsonConverterFactory.create()).client(OkHttpClient())
    private val dynamic = DynamicPolicyController(sessions, builder, outgoing)
    private val controller = NetworkAssistanceController(sessions, builder, outgoing, dynamic)
    private val base = "provisioning-sessions/ps1/network-assistance-sessions/"
    private val root = "/3gpp-maf-session-handling/v1/" + base
    private val rates = """{"maximumRequestedBitRate":"8 Mbps","minimumDesiredBitRate":"4 Mbps","minimumRequestedBitRate":"4 Mbps"}"""
    private val events = ArrayList<ClientEvent>()

    private val endpoints = object : FlowEndpoints {
        override fun ueIpv4Address() = "10.0.0.2"
        override fun resolve(domainName: String) = listOf("192.0.2.1")
    }

    private fun sai(vararg addresses: String) = Gson().fromJson(
        """{"provisioningSessionId":"ps1","networkAssistanceConfiguration":{"serverAddresses":[${addresses.joinToString(",") { "\"$it\"" }}]}}""",
        ServiceAccessInformation::class.java
    )

    private fun naJson(id: String = "na-77", template: String? = null, component: String? = null, recommended: String? = null) =
        """{"naSessionId":"$id","provisioningSessionId":"ps1","sessionId":"s1","applicationFlowDescription":{"filterMethod":"5_TUPLE"}${
            if (template != null) ""","policyTemplateId":"$template","componentReference":"$component"""" else ""}${
            if (recommended != null) ""","recommendedQoS":{"downlinkBitRates":{"maximumRequestedBitRate":"$recommended","minimumDesiredBitRate":"1 Mbps","minimumRequestedBitRate":"1 Mbps"},"uplinkBitRates":{"maximumRequestedBitRate":"$recommended","minimumDesiredBitRate":"1 Mbps","minimumRequestedBitRate":"1 Mbps"}}""" else ""}}"""

    private val clientId = ClientKey.of(edgeMessage(SessionHandlerMessageTypes.REQUEST_BIT_RATE_RECOMMENDATION, replyTo))

    // a media delivery session s1 of the client, started: the Service Access Information is held and names the Media AS domain
    private fun startedSession(access: ServiceAccessInformation = sai(af.baseUrl)): ClientSessionData {
        val session = ClientSessionData(replyTo, mediaDeliverySessionId = "s1")
        session.accessToken = "t"
        session.generalStatus = GeneralSessionStatus.after("service", "http://media.example/manifest.mpd", true)
        session.domainNames = listOf("media.example")
        session.serviceAccessInformationSessionData = ServiceAccessInformationSessionData(serviceAccessInformation = access)
        sessions[clientId] = session
        controller.endpoints = { endpoints }
        dynamic.endpoints = { endpoints }
        return session
    }

    @Before
    fun start() = recorder.start()

    @After
    fun stop() {
        controller.reset()
        recorder.stop()
        af.close()
        otherAf.close()
    }

    private fun waitFor(what: () -> Boolean) {
        val end = System.currentTimeMillis() + 5000
        while (!what() && System.currentTimeMillis() < end) Thread.sleep(20)
        Thread.sleep(50)
    }

    private fun service(access: ServiceAccessInformation = sai(af.baseUrl)): NetworkAssistanceService {
        startedSession(access)
        return controller.serviceOf(clientId, "s1")!!
    }

    // ---- the Media AF that the Media Session Handler uses, and the URL of the operations (clause 9.4.2) ----

    // Clause 9.4.2: the base URL is "one of the URLs selected from the networkAssistanceConfiguration.serverAddresses array" and the Provisioning Session identifier is that of the same Service Access Information
    @Test
    fun case_0dd295af73f8_cfcb43d190c6_f9e05a2ec316_c24a9833c05b_e9908d1be182_25351de3c4b4_theSessionIsCreatedAtTheFirstServerAddressUnderTheProvisioningSessionOfTheServiceAccessInformation() {
        af.answer("POST", base, MediaAfDouble.Response(201, naJson()))
        af.answer("GET", base + "na-77/recommendation", MediaAfDouble.Response(200, """{"downlinkBitRates":$rates,"uplinkBitRates":$rates}"""))
        val s = service(sai(af.baseUrl, otherAf.baseUrl))
        assertNotNull(s.requestBitRateRecommendation("video"))
        assertEquals(listOf("POST " + root, "GET " + root + "na-77/recommendation"), af.requests.map { it.method + " " + it.path })
        assertTrue(otherAf.requests.isEmpty())
        // the request goes with the access token of the session
        assertEquals("Bearer t", af.requests[0].authorization)
    }

    // Clause 9.4.2, Table 9.4.2-1: the six operations of the Network Assistance API and the sub-resource path of each
    @Test
    fun case_8b5f8402b631_80305bd595af_theMediaSessionHandlerHasTheSixOperationsOfTheNetworkAssistanceApiAtTheirPaths() {
        af.answer("POST", base, MediaAfDouble.Response(201, naJson("n1")))
        af.answer("GET", base + "n1", MediaAfDouble.Response(200, naJson("n1")))
        af.answer("PUT", base + "n1", MediaAfDouble.Response(200, naJson("n1")))
        af.answer("GET", base + "n1/recommendation", MediaAfDouble.Response(200, """{"downlinkBitRates":$rates,"uplinkBitRates":$rates}"""))
        af.answer("POST", base + "n1/boost-request", MediaAfDouble.Response(200, """{"success":true}"""))
        af.answer("DELETE", base + "n1", MediaAfDouble.Response(204))
        val access = sai(af.baseUrl)
        val session = startedSession(access)
        val client = controller.clientFor(access, session, clientId)!!
        val flow = ApplicationFlowDescription("5_TUPLE", IpPacketFilterSet("BIDIRECTIONAL", IpAddr("10.0.0.2"), IpAddr("192.0.2.1"), 6, 0, 0))
        val submitted = NetworkAssistanceSession("s1", flow)
        assertEquals(201, client.create("ps1", submitted).code)
        assertEquals(200, client.retrieve("ps1", "n1").code)
        assertEquals(200, client.replace("ps1", "n1", submitted).code)
        assertEquals("8 Mbps", client.recommendation("ps1", "n1").resource!!.downlinkBitRates.maximumRequestedBitRate)
        assertTrue(client.boostRequest("ps1", "n1").resource!!.success)
        assertEquals(204, client.destroy("ps1", "n1").code)
        assertEquals(
            listOf(
                "POST " + root, "GET " + root + "n1", "PUT " + root + "n1", "GET " + root + "n1/recommendation",
                "POST " + root + "n1/boost-request", "DELETE " + root + "n1"
            ),
            af.requests.map { it.method + " " + it.path }
        )
    }

    // ---- requestBitRateRecommendation() and requestDeliveryBoost() of the client API (clauses 11.4.1.1, 11.4.1.2, 5.3.4.4, 5.3.4.5) ----

    // Clause 11.4.1.1: the session is created first, then "the operation specified in clause 5.3.4.4"; clause 5.3.4.4: a GET citing the identifier of the existing session with the recommendation sub-resource
    @Test
    fun case_50b9e7111ceb_6e45fb906e94_fe0553a0ba4a_2b91480f6e7f_theRecommendationIsAGetOnTheRecommendationOfTheSessionThatWasCreatedFirst() {
        af.answer("POST", base, MediaAfDouble.Response(201, naJson("na-77")))
        af.answer("GET", base + "na-77/recommendation", MediaAfDouble.Response(200, """{"downlinkBitRates":$rates,"uplinkBitRates":$rates}"""))
        val recommendation = service().requestBitRateRecommendation("video")!!
        assertEquals("8 Mbps", recommendation.recommendedDownlinkBitRate)
        assertEquals(listOf("POST " + root, "GET " + root + "na-77/recommendation"), af.requests.map { it.method + " " + it.path })
        assertTrue(af.requests[0].contentType!!.startsWith("application/json"))
        assertEquals("", af.requests[1].body)
    }

    // Clause 5.3.4.5: a POST citing the identifier of the existing session with the delivery boost sub-resource; table 9.4.2-1 names it boost-request
    @Test
    fun case_0daab6f969ae_6fc52decdee6_47bc7663b36a_theDeliveryBoostIsAPostOnTheBoostRequestOfTheSessionThatWasCreatedFirst() {
        af.answer("POST", base, MediaAfDouble.Response(201, naJson("na-77")))
        af.answer("POST", base + "na-77/boost-request", MediaAfDouble.Response(200, """{"success":true}"""))
        assertTrue(service().requestDeliveryBoost("video"))
        assertEquals(listOf("POST " + root, "POST " + root + "na-77/boost-request"), af.requests.map { it.method + " " + it.path })
        assertEquals("", af.requests[1].body)
    }

    // Clause 11.4.1.1: "the Media Session Handler shall first create a Network Assistance Session ... citing the relevant Policy Template identifier and service component reference if a dynamic QoS policy has been activated"
    // Clause 5.3.4.2: the request carries the Network Assistance Session resource representation of clause 9.4.3.1 with the service data flow information and the media delivery session
    @Test
    fun case_bcee690a8de0_8056da51467f_8b955be4f394_theCreationCarriesTheFlowAndTheSessionAndCitesThePolicyOnlyWhenOneIsInForce() {
        af.answer("POST", base, MediaAfDouble.Response(201, naJson()))
        af.answer("GET", base + "na-77/recommendation", MediaAfDouble.Response(200, """{"downlinkBitRates":$rates,"uplinkBitRates":$rates}"""))
        service().requestBitRateRecommendation("video")
        val sent = JsonParser().parse(af.requests[0].body).asJsonObject
        // the properties that the Media AF assigns are not sent (table 9.4.3.1-1: RO); the others that are mandatory are
        assertEquals(setOf("sessionId", "applicationFlowDescription"), sent.keySet())
        assertEquals("s1", sent["sessionId"].asString)
        val flow = sent["applicationFlowDescription"].asJsonObject
        assertEquals("5_TUPLE", flow["filterMethod"].asString)
        assertEquals("192.0.2.1", flow["packetFilter"].asJsonObject["destinationAddress"].asJsonObject["ipv4Addr"].asString)
        assertEquals("10.0.0.2", flow["packetFilter"].asJsonObject["sourceAddress"].asJsonObject["ipv4Addr"].asString)
        // exactly one of the filtering specifications
        assertFalse(flow.has("domainName"))
        assertFalse(sent.has("policyTemplateId"))
        assertFalse(sent.has("componentReference"))
    }

    // Table 9.4.3.1-1 "This property shall be present if policyTemplate is present"; clause 5.3.4.2 item 4: the Policy Template identifier of the policy in force
    @Test
    fun case_bcee690a8de0_8056da51467f_theCreationCitesThePolicyTemplateAndTheComponentOfTheDynamicPolicyInForce() {
        af.answer("POST", "provisioning-sessions/ps1/dynamic-policies/", MediaAfDouble.Response(
            201,
            """{"dynamicPolicyId":"d1","provisioningSessionId":"ps1","sessionId":"s1","policyTemplateId":"pt1","applicationFlowBindings":[{"componentReference":"video","applicationFlowDescription":{"filterMethod":"5_TUPLE"},"qosSpecification":{"downlinkBitRates":{"maximumRequestedBitRate":"6 Mbps","minimumDesiredBitRate":"6 Mbps","minimumRequestedBitRate":"6 Mbps"},"uplinkBitRates":{"maximumRequestedBitRate":"1 Mbps","minimumDesiredBitRate":"1 Mbps","minimumRequestedBitRate":"1 Mbps"}}}],"qosEnforcement":true}"""
        ))
        af.answer("POST", base, MediaAfDouble.Response(201, naJson("na-77", "pt1", "video")))
        af.answer("GET", base + "na-77/recommendation", MediaAfDouble.Response(200, """{"downlinkBitRates":$rates,"uplinkBitRates":$rates}"""))
        val access = Gson().fromJson(
            """{"provisioningSessionId":"ps1","networkAssistanceConfiguration":{"serverAddresses":["${af.baseUrl}"]},"dynamicPolicyInvocationConfiguration":{"serverAddresses":["${af.baseUrl}"],"policyTemplateBindings":[{"externalReference":"sop1","policyTemplateId":"pt1"}],"sdfMethods":["5_TUPLE"]}}""",
            ServiceAccessInformation::class.java
        )
        startedSession(access)
        val policy = dynamic.serviceOf(clientId, "s1")!!
        assertNotNull(policy.activate("sop1", null, "video", "6 Mbps", "1 Mbps"))
        val na = controller.serviceOf(clientId, "s1")!!
        assertNotNull(na.requestBitRateRecommendation("video"))
        val sent = JsonParser().parse(af.requests.last { it.path == root }.body).asJsonObject
        assertEquals("pt1", sent["policyTemplateId"].asString)
        assertEquals("video", sent["componentReference"].asString)
    }

    // Clause 5.3.4.2: "The mediaTransportParameters property shall be omitted." even when the Dynamic Policy request of the same media delivery session carried them
    @Test
    fun case_eb6d22291437_theSessionNeverCarriesTheMediaTransportParametersThatTheDynamicPolicyRequestCarried() {
        af.answer("POST", "provisioning-sessions/ps1/dynamic-policies/", MediaAfDouble.Response(
            201,
            """{"dynamicPolicyId":"d1","provisioningSessionId":"ps1","sessionId":"s1","policyTemplateId":"pt1","applicationFlowBindings":[{"componentReference":"video","applicationFlowDescription":{"filterMethod":"5_TUPLE"}}],"qosEnforcement":true}"""
        ))
        af.answer("POST", base, MediaAfDouble.Response(201, naJson("na-77", "pt1", "video")))
        af.answer("GET", base + "na-77/recommendation", MediaAfDouble.Response(200, """{"downlinkBitRates":$rates,"uplinkBitRates":$rates}"""))
        val access = Gson().fromJson(
            """{"provisioningSessionId":"ps1","networkAssistanceConfiguration":{"serverAddresses":["${af.baseUrl}"]},"dynamicPolicyInvocationConfiguration":{"serverAddresses":["${af.baseUrl}"],"policyTemplateBindings":[{"externalReference":"sop1","policyTemplateId":"pt1"}],"sdfMethods":["5_TUPLE"]}}""",
            ServiceAccessInformation::class.java
        )
        startedSession(access)
        val parameters = com.fivegmag.a5gmscommonlibrary.models.ProtocolDescription(transportProto = "RTP")
        assertNotNull(dynamic.serviceOf(clientId, "s1")!!.activate("sop1", null, "video", null, null, parameters))
        assertNotNull(controller.serviceOf(clientId, "s1")!!.requestBitRateRecommendation("video"))
        // the request of the Dynamic Policy has them (clause 5.3.3.2) ...
        assertTrue(af.requests.first { it.path.endsWith("dynamic-policies/") }.body.contains("mediaTransportParameters"))
        // ... the Network Assistance Session of the same media delivery session does not
        assertFalse(af.requests.first { it.path == root }.body.contains("mediaTransportParameters"))
    }

    // Clause 5.3.4.2 item 5: "The requestedQoS property may be provided ... to specify an initial network QoS"; with the Policy Template also cited the Media AF answers 400 for a QoS outside the limits
    @Test
    fun case_255ab742e7a7_theQosOfThePolicyIsRequestedAndAnAnswerOf400IsAnErrorWithoutAnySessionToAskForARecommendation() {
        af.answer("POST", base, MediaAfDouble.Response(400, """{"title":"Bad Request","invalidParams":[{"param":"requestedQoS","reason":"outside the limits of the Policy Template"}]}"""))
        val retrofit = Retrofit.Builder().baseUrl(af.baseUrl).addConverterFactory(GsonConverterFactory.create()).client(OkHttpClient()).build()
        val client = NetworkAssistanceM5Client(retrofit.create(INetworkAssistanceApi::class.java), null)
        val qos = DynamicPolicyRequests.qosSpecification("30 Mbps", "1 Mbps")
        val s = NetworkAssistanceService("s1", { sai(af.baseUrl) }, { client }, { endpoints }, { listOf("media.example") }, { "pt1" }, { qos }, { events.add(it) })
        assertNull(s.requestBitRateRecommendation("video"))
        val sent = JsonParser().parse(af.requests.single().body).asJsonObject
        assertEquals("pt1", sent["policyTemplateId"].asString)
        assertEquals("30 Mbps", sent["requestedQoS"].asJsonObject["downlinkBitRates"].asJsonObject["maximumRequestedBitRate"].asString)
        // nothing was created, so nothing is asked of a session
        assertEquals(1, af.requests.size)
        assertEquals(listOf(SessionHandlerEvents.Error.ERROR_BIT_RATE_RECOMMENDATION), events.map { it.name })
        assertEquals(RecommendationSources.MEDIA_AF, events[0].payload[Keys.RECOMMENDATION_SOURCE])
    }

    // ---- the answers of the methods to the application (tables 11.4.1.1-2 and 11.4.1.2-2) ----

    private fun requestMessage(type: Int, session: String, component: String) = edgeMessage(
        type, replyTo, Keys.MEDIA_DELIVERY_SESSION_IDENTIFIER to session, Keys.COMPONENT_REFERENCE to component
    )

    // Clause 11.4.1.1: the method is invoked for "a media delivery session that is known to the Media Session Handler"
    // TS 26.510 clause 5.4.4: the Network Assistance Session is created (POST) and the recommendation of the Media AF is what the Media Access Function gets in the reply (M11)
    @Test
    fun case_4c59edacfc9e_0266ddd89f15_aMediaDeliverySessionThatIsKnownGetsTheRecommendationInTheReplyAndOneThatIsNotIsAFailure() {
        af.answer("POST", base, MediaAfDouble.Response(201, naJson()))
        af.answer("GET", base + "na-77/recommendation", MediaAfDouble.Response(200, """{"downlinkBitRates":$rates,"uplinkBitRates":$rates}"""))
        startedSession()
        controller.handleRequestBitRateRecommendation(requestMessage(SessionHandlerMessageTypes.REQUEST_BIT_RATE_RECOMMENDATION, "s1", "video"))
        verify(timeout = 5000) { outgoing.sendMessage(SessionHandlerMessageTypes.REQUEST_BIT_RATE_RECOMMENDATION_REPLY, any(), replyTo) }
        assertEquals(true, recorder.values[Keys.SUCCEEDED])
        assertEquals("s1", recorder.values[Keys.MEDIA_DELIVERY_SESSION_IDENTIFIER])
        assertEquals("8 Mbps", recorder.values[Keys.RECOMMENDED_DOWNLINK_BIT_RATE])
        assertEquals("8 Mbps", recorder.values[Keys.RECOMMENDED_UPLINK_BIT_RATE])
        assertEquals(2, af.requests.size)

        recorder.clear()
        controller.handleRequestBitRateRecommendation(requestMessage(SessionHandlerMessageTypes.REQUEST_BIT_RATE_RECOMMENDATION, "unknown", "video"))
        assertEquals(false, recorder.values[Keys.SUCCEEDED])
        assertEquals("unknown", recorder.values[Keys.MEDIA_DELIVERY_SESSION_IDENTIFIER])
        assertNotNull(recorder.values[Keys.ERROR_REASON])
        // nothing was asked of the Media AF for it
        assertEquals(2, af.requests.size)
    }

    // Clause 11.4.1.2 and table 11.4.1.2-2: the delivery boost for "a media delivery session that is known", true "if the delivery boost is granted"
    @Test
    fun case_f0e479ba6f72_aKnownMediaDeliverySessionGetsTrueWhenTheBoostIsGrantedAndFalseOtherwise() {
        af.answer("POST", base, MediaAfDouble.Response(201, naJson()))
        af.answer("POST", base + "na-77/boost-request", MediaAfDouble.Response(200, """{"success":true}"""))
        startedSession()
        controller.handleRequestDeliveryBoost(requestMessage(SessionHandlerMessageTypes.REQUEST_DELIVERY_BOOST, "s1", "video"))
        verify(timeout = 5000) { outgoing.sendMessage(SessionHandlerMessageTypes.REQUEST_DELIVERY_BOOST_REPLY, any(), replyTo) }
        assertEquals(true, recorder.values[Keys.SUCCEEDED])
        assertEquals("video", recorder.values[Keys.COMPONENT_REFERENCE])

        // not applied by the Media AF
        recorder.clear()
        af.answer("POST", base + "na-77/boost-request", MediaAfDouble.Response(200, """{"success":false,"reason":"busy"}"""))
        controller.handleRequestDeliveryBoost(requestMessage(SessionHandlerMessageTypes.REQUEST_DELIVERY_BOOST, "s1", "video"))
        verify(timeout = 5000, exactly = 2) { outgoing.sendMessage(SessionHandlerMessageTypes.REQUEST_DELIVERY_BOOST_REPLY, any(), replyTo) }
        assertEquals(false, recorder.values[Keys.SUCCEEDED])

        // a media delivery session that the Media Session Handler does not know
        recorder.clear()
        controller.handleRequestDeliveryBoost(requestMessage(SessionHandlerMessageTypes.REQUEST_DELIVERY_BOOST, "unknown", "video"))
        assertEquals(false, recorder.values[Keys.SUCCEEDED])
        assertEquals(3, af.requests.size)
    }

    // ---- the end of the media delivery session (clause 5.3.4.7) ----

    // Clause 5.3.4.7: "The HTTP DELETE method shall be used ... citing the resource identifier"; "The Network Assistance invoker shall unsubscribe from the sub-topic corresponding to this resource identifier."
    @Test
    fun case_5d555ff38cee_841577581f16_a9474b1e87e8_whenTheMediaDeliverySessionEndsTheSessionIsDeletedAndTheSubTopicIsLeft() {
        af.answer("POST", base, MediaAfDouble.Response(201, naJson("na-77")))
        af.answer("GET", base + "na-77/recommendation", MediaAfDouble.Response(200, """{"downlinkBitRates":$rates,"uplinkBitRates":$rates}"""))
        af.answer("DELETE", base + "na-77", MediaAfDouble.Response(204))
        startedSession()
        val topics = ArrayList<String>()
        controller.subscribeTopic = { id, topic -> topics.add("$id +$topic") }
        controller.unsubscribeTopic = { id, topic -> topics.add("$id -$topic") }
        assertNotNull(controller.serviceOf(clientId, "s1")!!.requestBitRateRecommendation("video"))
        controller.resetClientSession(clientId)
        waitFor { af.requests.any { it.method == "DELETE" } }
        val delete = af.requests.single { it.method == "DELETE" }
        assertEquals(root + "na-77", delete.path)
        assertEquals("", delete.body)
        assertEquals(listOf("$clientId +na-77", "$clientId -na-77"), topics)
        // no other media delivery session ends with a deletion of this one: a second end deletes nothing
        controller.resetClientSession(clientId)
        Thread.sleep(200)
        assertEquals(1, af.requests.count { it.method == "DELETE" })
    }

    // ---- the update of the session (clause 5.3.4.6) and the retrieval (clause 5.3.4.3) ----

    // Clause 5.3.4.6: "The HTTP PUT or PATCH methods shall be used ..., citing the resource identifier of an existing Network Assistance Session"; the new values replace the old ones
    @Test
    fun case_e4e49aa06996_fa3a55db6823_d06e45285a76_aChangeOfThePolicyReplacesTheSessionWithAPutThatCitesItsIdentifierAndCarriesTheNewValues() {
        af.answer("POST", base, MediaAfDouble.Response(201, naJson("na-77"), headers = mapOf("ETag" to "\"v1\"")))
        af.answer("PUT", base + "na-77", MediaAfDouble.Response(200, naJson("na-77", "pt2", "video")))
        af.answer("GET", base + "na-77/recommendation", MediaAfDouble.Response(200, """{"downlinkBitRates":$rates,"uplinkBitRates":$rates}"""))
        var template: String? = null
        val retrofit = Retrofit.Builder().baseUrl(af.baseUrl).addConverterFactory(GsonConverterFactory.create()).client(OkHttpClient()).build()
        val client = NetworkAssistanceM5Client(retrofit.create(INetworkAssistanceApi::class.java), null)
        val s = NetworkAssistanceService("s1", { sai(af.baseUrl) }, { client }, { endpoints }, { listOf("media.example") }, { template }, { null }, { events.add(it) })
        s.requestBitRateRecommendation("video")
        template = "pt2"
        s.requestBitRateRecommendation("video")
        val put = af.requests.single { it.method == "PUT" }
        assertEquals(root + "na-77", put.path)
        assertEquals("\"v1\"", put.ifMatch)
        val sent = JsonParser().parse(put.body).asJsonObject
        assertEquals("pt2", sent["policyTemplateId"].asString)
        assertEquals("video", sent["componentReference"].asString)
        assertEquals("s1", sent["sessionId"].asString)
        // one session only: it was created once
        assertEquals(1, af.requests.count { it.method == "POST" })
    }

    // Clause 5.3.4.3: "The HTTP GET method shall be used for this purpose, citing the resource identifier of the target Network Assistance Session in the request URL."
    @Test
    fun case_9b77d82cd704_bbdd1bf3d726_theRetrievalIsAGetOnTheSessionThatCitesItsIdentifierAndReadsTheState() {
        af.answer("GET", base + "na-5", MediaAfDouble.Response(200, naJson("na-5", recommended = "3 Mbps")))
        val access = sai(af.baseUrl)
        val session = startedSession(access)
        val result = controller.clientFor(access, session, clientId)!!.retrieve("ps1", "na-5")
        assertEquals(200, result.code)
        assertEquals("na-5", result.resource!!.naSessionId)
        assertEquals("3 Mbps", result.resource!!.recommendedQoS!!.downlinkBitRates.maximumRequestedBitRate)
        assertEquals("GET " + root + "na-5", af.requests.single().method + " " + af.requests.single().path)
        assertEquals("", af.requests.single().body)
    }

    // ---- the notifications of the session (clause 5.3.4.2, table 11.4.2-2) ----

    // Clause 5.3.4.2: "the Network Assistance invoker shall subscribe to the MQTT sub-topic corresponding to the resourceId of the Network Assistance Session"
    @Test
    fun case_c166417152a1_3dda116f741c_afterTheCreationTheSubTopicNamedByTheIdentifierOfTheSessionIsSubscribed() {
        af.answer("POST", base, MediaAfDouble.Response(201, naJson("na-77")))
        af.answer("GET", base + "na-77/recommendation", MediaAfDouble.Response(200, """{"downlinkBitRates":$rates,"uplinkBitRates":$rates}"""))
        val topics = ArrayList<String>()
        startedSession()
        controller.subscribeTopic = { id, topic -> topics.add("$id +$topic") }
        val s = controller.serviceOf(clientId, "s1")!!
        // nothing is subscribed before there is a session
        assertTrue(topics.isEmpty())
        s.requestBitRateRecommendation("video")
        s.requestBitRateRecommendation("video")
        // once, for the session that exists
        assertEquals(listOf("$clientId +na-77"), topics)
    }

    // Table 11.4.2-2: BIT_RATE_RECOMMENDATION "Triggered when a bit rate recommendation is received from the Media AF", with the new downlink and uplink bit rates
    @Test
    fun case_c2184d49c017_aNotificationOfTheMediaAfWithANewRecommendationIsSignalledWithTheNewRatesAndOneWithoutChangeIsNot() {
        af.answer("POST", base, MediaAfDouble.Response(201, naJson("na-77")))
        af.answer("GET", base + "na-77/recommendation", MediaAfDouble.Response(200, """{"downlinkBitRates":$rates,"uplinkBitRates":$rates}"""))
        val retrofit = Retrofit.Builder().baseUrl(af.baseUrl).addConverterFactory(GsonConverterFactory.create()).client(OkHttpClient()).build()
        val client = NetworkAssistanceM5Client(retrofit.create(INetworkAssistanceApi::class.java), null)
        val s = NetworkAssistanceService("s1", { sai(af.baseUrl) }, { client }, { endpoints }, { listOf("media.example") }, { null }, { null }, { events.add(it) })
        s.requestBitRateRecommendation("video")
        events.clear()
        val gson = Gson()
        s.onNotification(gson.fromJson(naJson("na-77", recommended = "3 Mbps"), NetworkAssistanceSession::class.java))
        assertEquals(listOf(SessionHandlerEvents.NetworkAssistance.BIT_RATE_RECOMMENDATION), events.map { it.name })
        assertEquals("s1", events[0].payload[Keys.MEDIA_DELIVERY_SESSION_IDENTIFIER])
        assertEquals(RecommendationSources.MEDIA_AF, events[0].payload[Keys.RECOMMENDATION_SOURCE])
        assertEquals("3 Mbps", events[0].payload[Keys.RECOMMENDED_DOWNLINK_BIT_RATE])
        assertEquals("3 Mbps", events[0].payload[Keys.RECOMMENDED_UPLINK_BIT_RATE])
        // the same recommendation again is no update
        s.onNotification(gson.fromJson(naJson("na-77", recommended = "3 Mbps"), NetworkAssistanceSession::class.java))
        assertEquals(1, events.size)
    }
}
