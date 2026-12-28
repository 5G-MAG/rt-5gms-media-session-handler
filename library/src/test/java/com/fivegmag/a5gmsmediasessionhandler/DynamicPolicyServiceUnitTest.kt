package com.fivegmag.a5gmsmediasessionhandler

import com.fivegmag.a5gmscommonlibrary.helpers.MediaPlayerCapabilities
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerBundleKeys as Keys
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerEvents
import com.fivegmag.a5gmscommonlibrary.models.BdtWindow
import com.fivegmag.a5gmscommonlibrary.models.DynamicPolicyInvocationConfiguration
import com.fivegmag.a5gmscommonlibrary.models.PolicyTemplateBinding
import com.fivegmag.a5gmscommonlibrary.models.ServiceAccessInformation
import com.fivegmag.a5gmscommonlibrary.models.TimeWindow
import com.fivegmag.a5gmsmediasessionhandler.controller.ClientEvent
import com.fivegmag.a5gmsmediasessionhandler.controller.DynamicPolicyService
import com.fivegmag.a5gmsmediasessionhandler.controller.FlowEndpoints
import com.fivegmag.a5gmsmediasessionhandler.network.DynamicPolicyM5Client
import com.fivegmag.a5gmsmediasessionhandler.network.IDynamicPolicyApi
import com.google.gson.JsonParser
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.time.OffsetDateTime

class DynamicPolicyServiceUnitTest {
    private val af = MediaAfDouble()
    private val events = ArrayList<ClientEvent>()
    private val now = OffsetDateTime.parse("2026-10-28T10:30:00Z")
    private val base = "provisioning-sessions/ps1/dynamic-policies/"

    private val qosBinding = PolicyTemplateBinding("sop-qos", "pt-qos", l4SEnablementPreference = true, qoSMonitoringEnablementPreference = true)
    private val bdtBinding = PolicyTemplateBinding(
        "sop-bdt", "pt-bdt",
        bdtWindows = arrayListOf(BdtWindow(TimeWindow("2026-10-28T10:00:00Z", "2026-10-28T11:00:00Z"), "5 Mbps"))
    )
    private val sai = ServiceAccessInformation(
        "ps1", null, null, null, null,
        dynamicPolicyInvocationConfiguration = DynamicPolicyInvocationConfiguration(arrayListOf(af.baseUrl), arrayListOf(qosBinding, bdtBinding), arrayListOf("5_TUPLE"))
    )
    private var domains = listOf("media.example")
    private var ueAddress: String? = "10.0.0.2"
    private var resolved = listOf("192.0.2.1")
    // what the Media Player reports when it is interrogated, and how often it was; qosBinding prefers QoS monitoring, which a Media Player without
    // CAPABILITY_QOS cannot be given (TS 26.512 V19.3.0 clause 4.7.3), so the player of the tests can consume the results unless a test says otherwise
    private var capabilities = setOf(MediaPlayerCapabilities.CAPABILITY_QOS)
    private var interrogations = 0

    private val endpoints = object : FlowEndpoints {
        override fun ueIpv4Address() = ueAddress
        override fun resolve(domainName: String) = if (domainName == "media.example") resolved else emptyList()
    }

    private fun service(
        access: ServiceAccessInformation = sai,
        flowsOfOtherSessions: () -> List<com.fivegmag.a5gmscommonlibrary.models.ApplicationFlowDescription> = { emptyList() }
    ): DynamicPolicyService {
        val retrofit = Retrofit.Builder().baseUrl(af.baseUrl).addConverterFactory(GsonConverterFactory.create()).client(OkHttpClient()).build()
        val client = DynamicPolicyM5Client(retrofit.create(IDynamicPolicyApi::class.java), null)
        return DynamicPolicyService("s1", { access }, { client }, { endpoints }, { domains }, { now }, { events.add(it) }, playerCapabilities = { interrogations++; capabilities }, flowsOfOtherSessions = flowsOfOtherSessions)
    }

    @After
    fun stop() = af.close()

    private fun policyJson(template: String, l4s: Boolean = false, qosMonitoring: Boolean = false, withWindow: Boolean = false, withQos: Boolean = true) = """{
        "dynamicPolicyId":"d1","provisioningSessionId":"ps1","sessionId":"s1","policyTemplateId":"$template",
        "applicationFlowBindings":[{"componentReference":"c","applicationFlowDescription":{"filterMethod":"5_TUPLE"}${
        if (withQos) ""","qosSpecification":{"downlinkBitRates":{"maximumRequestedBitRate":"6 Mbps","minimumDesiredBitRate":"6 Mbps","minimumRequestedBitRate":"6 Mbps"},"uplinkBitRates":{"maximumRequestedBitRate":"1 Mbps","minimumDesiredBitRate":"1 Mbps","minimumRequestedBitRate":"1 Mbps"}}""" else ""}}],
        ${if (withWindow) """"bdtSpecification":{"windows":[{"timeWindow":{"startTime":"2026-10-28T10:00:00Z","stopTime":"2026-10-28T11:00:00Z"},"maximumDownlinkBitRate":"5 Mbps"}]},""" else ""}
        "qosEnforcement":true,"l4SEnabled":$l4s,"qoSMonitoringEnabled":$qosMonitoring}"""

    private fun names() = events.map { it.name }

    // TS 26.510 V19.2.0 clause 11.3.1: the Service Operation Points are the policy template bindings of the Service Access Information
    @Test
    fun case_744e3da7567f_theServiceOperationPointsShowWhichOnesPreferL4s() {
        val points = service().serviceOperationPoints()
        assertEquals(listOf("sop-qos", "sop-bdt"), points.map { it.externalReference })
        assertTrue(points[0].l4SEnablementPreference)
        assertFalse(points[1].l4SEnablementPreference)
    }

    // Table 11.3.1.1-2
    @Test
    fun getBdtInfoReturnsTheNextWindow() {
        val s = service()
        val info = s.getBdtInfo("sop-bdt")!!
        assertEquals("2026-10-28T10:00:00Z", info.windowStart)
        assertEquals("2026-10-28T11:00:00Z", info.windowEnd)
        assertTrue(events.isEmpty())
        val reply = s.bdtInfoReply("sop-bdt", info)
        assertEquals(true, reply[Keys.SUCCEEDED])
        assertEquals("2026-10-28T11:00:00Z", reply[Keys.WINDOW_END])
    }

    // Implementation choice, text silent, see CR-023 (O-7): table 11.3.1.1-2 makes maximumDataTransferVolume mandatory but no source has a volume
    // for a window; the reply carries none, not a made-up value
    @Test
    fun theReplyOfGetBdtInfoCarriesNoMadeUpMaximumDataTransferVolume() {
        val s = service()
        val reply = s.bdtInfoReply("sop-bdt", s.getBdtInfo("sop-bdt"))
        assertEquals(true, reply[Keys.SUCCEEDED])
        assertFalse(reply.containsKey(Keys.MAXIMUM_DATA_TRANSFER_VOLUME))
    }

    // Implementation choices, text silent or in conflict, see CR-011 and CR-002 (O-8, O-9): the recommended rates are the maximumRequestedBitRate of
    // the qosSpecification of the policy, and both directions are returned (table 11.3.1.2-2 makes both mandatory)
    @Test
    fun theRecommendedRatesAreTheMaximumRequestedRatesOfBothDirections() {
        val json = policyJson("pt-qos").replace(
            """"downlinkBitRates":{"maximumRequestedBitRate":"6 Mbps","minimumDesiredBitRate":"6 Mbps","minimumRequestedBitRate":"6 Mbps"}""",
            """"downlinkBitRates":{"maximumRequestedBitRate":"8 Mbps","minimumDesiredBitRate":"4 Mbps","minimumRequestedBitRate":"2 Mbps"}"""
        ).replace(
            """"uplinkBitRates":{"maximumRequestedBitRate":"1 Mbps","minimumDesiredBitRate":"1 Mbps","minimumRequestedBitRate":"1 Mbps"}""",
            """"uplinkBitRates":{"maximumRequestedBitRate":"3 Mbps","minimumDesiredBitRate":"2 Mbps","minimumRequestedBitRate":"1 Mbps"}"""
        )
        af.answer("POST", base, MediaAfDouble.Response(201, json, "http://af/d1"))
        val result = service().activate("sop-qos", null)!!
        assertEquals("8 Mbps", result.recommendedDownlinkBitRate)
        assertEquals("3 Mbps", result.recommendedUplinkBitRate)
    }

    @Test
    fun getBdtInfoOfAnUnknownPointIsAnError() {
        val s = service()
        assertNull(s.getBdtInfo("nope"))
        assertEquals(listOf(SessionHandlerEvents.Error.ERROR_INVALID_SERVICE_OPERATION_POINT), names())
        assertEquals("nope", events[0].payload[Keys.SERVICE_OPERATION_POINT_REFERENCE])
        assertEquals("s1", events[0].payload[Keys.MEDIA_DELIVERY_SESSION_IDENTIFIER])
        assertEquals(false, s.bdtInfoReply("nope", null)[Keys.SUCCEEDED])
    }

    @Test
    fun getBdtInfoOfAPointWithoutWindowsIsUnsuccessful() {
        val s = service()
        assertNull(s.getBdtInfo("sop-qos"))
        assertNotNull(s.lastFailure)
        assertTrue(events.isEmpty())
    }

    // Table 11.3.1.2-2 and 11.3.2-2: return values, POLICY_ACTIVATED, L4S_ENABLED and QOS_MONITORING_ENABLED (clause 11.3.1.2: the notification is sent if the flag is true)
    @Test
    fun case_0930e3e99e2c_de5197af8bb3_1f978f1666c3_437085d45d0b_activatePolicyReturnsTheRatesAndTheFlagsAndSendsTheEvents() {
        capabilities = setOf(MediaPlayerCapabilities.CAPABILITY_L4S, MediaPlayerCapabilities.CAPABILITY_QOS)
        af.answer("POST", base, MediaAfDouble.Response(201, policyJson("pt-qos", l4s = true, qosMonitoring = true), "http://af/d1"))
        val s = service()
        val result = s.activate("sop-qos", null, null, "6 Mbps", "1 Mbps")!!
        assertEquals("6 Mbps", result.recommendedDownlinkBitRate)
        assertEquals("1 Mbps", result.recommendedUplinkBitRate)
        assertTrue(result.grantedBackgroundDataTransferWindows.isEmpty())
        assertTrue(result.l4SEnabled)
        assertTrue(result.qoSMonitoringEnabled)
        assertEquals(
            listOf(SessionHandlerEvents.DynamicPolicy.POLICY_ACTIVATED, SessionHandlerEvents.DynamicPolicy.L4S_ENABLED, SessionHandlerEvents.DynamicPolicy.QOS_MONITORING_ENABLED),
            names()
        )
        val activated = events[0].payload
        assertEquals("s1", activated[Keys.MEDIA_DELIVERY_SESSION_IDENTIFIER])
        assertEquals("sop-qos", activated[Keys.SERVICE_OPERATION_POINT_REFERENCE])
        assertEquals("6 Mbps", activated[Keys.RECOMMENDED_DOWNLINK_BIT_RATE])
        assertEquals(mapOf(Keys.MEDIA_DELIVERY_SESSION_IDENTIFIER to "s1"), events[1].payload)
        val reply = s.activationReply("sop-qos", result)
        assertEquals(true, reply[Keys.L4S_ENABLED])
        assertEquals(true, reply[Keys.QOS_MONITORING_ENABLED])
        assertEquals(true, reply[Keys.SUCCEEDED])
    }

    // What is sent: the template of the point, a 5_TUPLE to each address of the Media AS, the QoS of the point, none of the Media AF's properties
    @Test
    fun case_776f8ab8d581_0976f0f2036e_activatePolicySendsTheFlowsOfTheMediaAs() {
        af.answer("POST", base, MediaAfDouble.Response(201, policyJson("pt-qos")))
        resolved = listOf("192.0.2.1", "192.0.2.9")
        service().activate("sop-qos", null, "video", "6 Mbps", null)
        val sent = JsonParser().parse(af.requests.single().body).asJsonObject
        assertEquals("pt-qos", sent["policyTemplateId"].asString)
        assertEquals("s1", sent["sessionId"].asString)
        val bindings = sent["applicationFlowBindings"].asJsonArray
        assertEquals(2, bindings.size())
        val filter = bindings[1].asJsonObject["applicationFlowDescription"].asJsonObject["packetFilter"].asJsonObject
        assertEquals("192.0.2.9", filter["destinationAddress"].asJsonObject["ipv4Addr"].asString)
        assertEquals("10.0.0.2", filter["sourceAddress"].asJsonObject["ipv4Addr"].asString)
        assertEquals("video", bindings[0].asJsonObject["componentReference"].asString)
        assertTrue(bindings[0].asJsonObject.has("qosSpecification"))
        assertFalse(sent.has("l4SEnabled"))
        assertFalse(sent.toString().contains("l4SRequired"))
    }

    @Test
    fun noEventsForFlagsThatAreFalse() {
        af.answer("POST", base, MediaAfDouble.Response(201, policyJson("pt-qos")))
        val result = service().activate("sop-qos", null, null, "6 Mbps", null)!!
        assertFalse(result.l4SEnabled)
        assertFalse(result.qoSMonitoringEnabled)
        assertEquals(listOf(SessionHandlerEvents.DynamicPolicy.POLICY_ACTIVATED), names())
    }

    // Table 11.3.1.2-1: estimatedTransferVolume is required for a Background Data Transfer policy
    @Test
    fun case_c1cc99c92f46_aBackgroundDataTransferPolicyNeedsTheEstimatedVolume() {
        val s = service()
        assertNull(s.activate("sop-bdt", null))
        assertEquals(listOf(SessionHandlerEvents.Error.ERROR_BACKGROUND_DATA_TRANSFER), names())
        assertNotNull(events[0].payload[Keys.ERROR_REASON])
        assertTrue(af.requests.isEmpty())
    }

    @Test
    fun case_0df16a76343b_aBackgroundDataTransferPolicyIsRequestedForTheNextWindowAndTheGrantIsReturned() {
        af.answer("POST", base, MediaAfDouble.Response(201, policyJson("pt-bdt", withWindow = true, withQos = false)))
        val result = service().activate("sop-bdt", 5000L)!!
        assertEquals("2026-10-28T11:00:00Z", result.grantedBackgroundDataTransferWindows.single().timeWindow.stopTime)
        val sent = JsonParser().parse(af.requests.single().body).asJsonObject["bdtSpecification"].asJsonObject
        assertEquals(5000L, sent["estimatedDataTransferVolume"].asJsonObject["totalVolume"].asLong)
        assertEquals("2026-10-28T10:00:00Z", sent["windows"].asJsonArray[0].asJsonObject["timeWindow"].asJsonObject["startTime"].asString)
        val activated = events[0].payload
        assertEquals("2026-10-28T10:00:00Z", activated[Keys.WINDOW_START])
        assertEquals("2026-10-28T11:00:00Z", activated[Keys.WINDOW_END])
        assertFalse(activated.containsKey(Keys.RECOMMENDED_DOWNLINK_BIT_RATE))
    }

    // Table 11.3.2-3
    @Test
    fun aRefusalOfAuthorisationIsErrorUnauthorised() {
        for (code in listOf(401, 403)) {
            events.clear()
            af.answer("POST", base, MediaAfDouble.Response(code, """{"title":"no"}"""))
            val s = service()
            assertNull(s.activate("sop-qos", null))
            assertEquals(listOf(SessionHandlerEvents.Error.ERROR_UNAUTHORISED), names())
            assertEquals("sop-qos", events[0].payload[Keys.SERVICE_OPERATION_POINT_REFERENCE])
            assertEquals(false, s.activationReply("sop-qos", null)[Keys.SUCCEEDED])
        }
    }

    @Test
    fun case_3797dad15619_anUnknownPointOrATemplateThatTheMediaAfDoesNotKnowIsErrorInvalidServiceOperationPoint() {
        assertNull(service().activate("nope", null))
        assertTrue(af.requests.isEmpty())
        assertEquals(listOf(SessionHandlerEvents.Error.ERROR_INVALID_SERVICE_OPERATION_POINT), names())
        events.clear()
        af.answer("POST", base, MediaAfDouble.Response(400, """{"title":"bad","invalidParams":[{"param":"policyTemplateId","reason":"unknown"}]}"""))
        assertNull(service().activate("sop-qos", null))
        assertEquals(listOf(SessionHandlerEvents.Error.ERROR_INVALID_SERVICE_OPERATION_POINT), names())
    }

    @Test
    fun aFailureOfABackgroundDataTransferPolicyIsErrorBackgroundDataTransferWithTheReason() {
        af.answer("POST", base, MediaAfDouble.Response(500, """{"title":"x","detail":"the window is full"}"""))
        assertNull(service().activate("sop-bdt", 100L))
        assertEquals(listOf(SessionHandlerEvents.Error.ERROR_BACKGROUND_DATA_TRANSFER), names())
        assertEquals("the window is full", events[0].payload[Keys.ERROR_REASON])
    }

    @Test
    fun aFailureOfAnotherPolicyIsUnsuccessfulWithoutAnEvent() {
        af.answer("POST", base, MediaAfDouble.Response(500, """{"title":"x"}"""))
        val s = service()
        assertNull(s.activate("sop-qos", null))
        assertTrue(events.isEmpty())
        assertEquals("x", s.lastFailure)
    }

    // Clause 11.3.1.2: the scope is the Media AS domain name of the media delivery session
    @Test
    fun withoutAMediaAsAddressNothingIsSent() {
        domains = emptyList()
        assertNull(service().activate("sop-qos", null))
        domains = listOf("other.example")
        assertNull(service().activate("sop-qos", null))
        domains = listOf("media.example")
        ueAddress = null
        assertNull(service().activate("sop-qos", null))
        assertTrue(af.requests.isEmpty())
    }

    // Clause 5.3.3.1: the flows of one media delivery session do not overlap, so a policy in force is replaced
    @Test
    fun case_45ae130d3ffa_aSecondActivationReplacesThePolicyInForce() {
        af.answer("POST", base, MediaAfDouble.Response(201, policyJson("pt-qos")))
        af.answer("PUT", base + "d1", MediaAfDouble.Response(200, policyJson("pt-bdt", withWindow = true)))
        val s = service()
        s.activate("sop-qos", null, null, "6 Mbps", null)
        s.activate("sop-bdt", 10L, null, "6 Mbps", null)
        assertEquals(listOf("POST", "PUT"), af.requests.map { it.method })
        assertEquals("sop-bdt", s.status()!!.serviceOperationPointReference)
    }

    // Table 11.3.1.3-2 and 11.3.2-2
    @Test
    fun case_620a34576b68_deactivatePolicyDestroysThePolicyAndSendsPolicyDeactivated() {
        af.answer("POST", base, MediaAfDouble.Response(201, policyJson("pt-qos")))
        af.answer("DELETE", base + "d1", MediaAfDouble.Response(204))
        val s = service()
        var changed = 0
        s.onPolicyChanged = { changed++ }
        s.activate("sop-qos", null, null, "6 Mbps", null)
        events.clear()
        assertTrue(s.deactivate())
        assertEquals(1, changed)
        assertEquals(listOf(SessionHandlerEvents.DynamicPolicy.POLICY_DEACTIVATED), names())
        assertEquals("sop-qos", events[0].payload[Keys.SERVICE_OPERATION_POINT_REFERENCE])
        assertEquals("DELETE", af.requests.last().method)
        assertNull(s.status())
        assertEquals(true, s.deactivationReply(true)[Keys.SUCCEEDED])
    }

    @Test
    fun deactivateWithoutAPolicyIsFalse() {
        val s = service()
        var changed = 0
        s.onPolicyChanged = { changed++ }
        assertFalse(s.deactivate())
        assertEquals(0, changed)
        assertTrue(events.isEmpty())
        assertEquals(false, s.deactivationReply(false)[Keys.SUCCEEDED])
    }

    @Test
    fun deactivateOfAPolicyThatTheMediaAfNoLongerHasIsTrueAndAFailureIsFalse() {
        af.answer("POST", base, MediaAfDouble.Response(201, policyJson("pt-qos")))
        af.answer("DELETE", base + "d1", MediaAfDouble.Response(404))
        val s = service()
        s.activate("sop-qos", null, null, "6 Mbps", null)
        assertTrue(s.deactivate())
        s.activate("sop-qos", null, null, "6 Mbps", null)
        af.answer("DELETE", base + "d1", MediaAfDouble.Response(500))
        events.clear()
        var changed = 0
        s.onPolicyChanged = { changed++ }
        assertFalse(s.deactivate())
        assertEquals(0, changed)
        assertTrue(events.isEmpty())
        assertNotNull(s.status())
    }

    // Table 11.3.2-1
    @Test
    fun case_5c25f41c6c45_theStatusHoldsThePointTheQuotaTheFlagsAndTheResults() {
        capabilities = setOf(MediaPlayerCapabilities.CAPABILITY_L4S)
        assertNull(service().status())
        val withResults = policyJson("pt-bdt", l4s = true, qosMonitoring = true, withWindow = true).replace("\"qosEnforcement\"", "\"qoSMonitoringResults\":{\"dlDelays\":[7]},\"qosEnforcement\"")
        af.answer("POST", base, MediaAfDouble.Response(201, withResults))
        val s = service()
        s.activate("sop-bdt", 10L)
        val status = s.status()!!
        assertEquals("s1", status.sessionId)
        assertEquals("sop-bdt", status.serviceOperationPointReference)
        assertEquals("d1", status.dynamicPolicyId)
        assertEquals("5 Mbps", status.grantedBackgroundDataTransferWindows.single().maximumDownlinkBitRate)
        assertTrue(status.l4SEnabled)
        assertTrue(status.qoSMonitoringEnabled)
        assertEquals(7, status.qoSMonitoringResults!!.dlDelays!![0])
    }

    // The policy is released at the Media AF when the media delivery session ends, without an event
    @Test
    fun case_620a34576b68_releaseDestroysThePolicyWithoutAnEvent() {
        af.answer("POST", base, MediaAfDouble.Response(201, policyJson("pt-qos")))
        af.answer("DELETE", base + "d1", MediaAfDouble.Response(204))
        val s = service()
        s.activate("sop-qos", null, null, "6 Mbps", null)
        events.clear()
        s.release()
        assertEquals("DELETE", af.requests.last().method)
        assertTrue(events.isEmpty())
        assertNull(s.status())
    }

    // Clause 7.1.4.4: the strong entity tag that the Media AF gave for the instance is supplied as If-Match on update and delete
    @Test
    fun case_45ae130d3ffa_d06e45285a76_anUpdateAndTheDeletionCarryTheStrongEntityTagOfTheInstance() {
        af.answer("POST", base, MediaAfDouble.Response(201, policyJson("pt-qos"), headers = mapOf("ETag" to "\"v1\"")))
        af.answer("PUT", base + "d1", MediaAfDouble.Response(200, policyJson("pt-bdt", withWindow = true), headers = mapOf("ETag" to "\"v2\"")))
        af.answer("DELETE", base + "d1", MediaAfDouble.Response(204))
        val s = service()
        s.activate("sop-qos", null, null, "6 Mbps", null)
        s.activate("sop-bdt", 10L, null, "6 Mbps", null)
        assertTrue(s.deactivate())
        assertEquals(listOf(null, "\"v1\"", "\"v2\""), af.requests.map { it.ifMatch })
    }

    // Implementation choices, text silent, see CR-028 (O-37, O-38): a creation carries no If-Match, and a 412 on an update is an ordinary failure
    // (no retry, no request but the update itself)
    @Test
    fun aCreationCarriesNoIfMatchAndAFailedPreconditionIsAnOrdinaryFailureThatIsNotRetried() {
        af.answer("POST", base, MediaAfDouble.Response(201, policyJson("pt-qos"), headers = mapOf("ETag" to "\"v1\"")))
        af.answer("PUT", base + "d1", MediaAfDouble.Response(412))
        val s = service()
        assertNotNull(s.activate("sop-qos", null, null, "6 Mbps", null))
        assertNull(s.activate("sop-bdt", 10L, null, "6 Mbps", null))
        assertNotNull(s.lastFailure)
        assertEquals(listOf("POST", "PUT"), af.requests.map { it.method })
        assertNull(af.requests[0].ifMatch)
        assertEquals("\"v1\"", af.requests[1].ifMatch)
    }

    // RFC 9110 clause 13.1.1: a weak entity tag is not supplied; nor is one when the Media AF gave none
    @Test
    fun aWeakEntityTagOrNoneIsNotSuppliedAsIfMatch() {
        af.answer("POST", base, MediaAfDouble.Response(201, policyJson("pt-qos"), headers = mapOf("ETag" to "W/\"v1\"")))
        af.answer("DELETE", base + "d1", MediaAfDouble.Response(204))
        val s = service()
        s.activate("sop-qos", null, null, "6 Mbps", null)
        s.release()
        assertNull(af.requests.last().ifMatch)
    }

    // Clause 10.2.3: the entityTag of a notification is the ETag of the instance that it carries, which has replaced the one that was held
    @Test
    fun theEntityTagOfANotificationReplacesTheOneHeld() {
        af.answer("POST", base, MediaAfDouble.Response(201, policyJson("pt-qos"), headers = mapOf("ETag" to "\"v1\"")))
        af.answer("DELETE", base + "d1", MediaAfDouble.Response(204))
        val s = service()
        s.activate("sop-qos", null, null, "6 Mbps", null)
        s.onNotification(notified(policyJson("pt-qos", qosMonitoring = true)), DynamicPolicyService.REASON_QOS_MONITORING_RESULTS, "\"v3\"")
        s.release()
        assertEquals("\"v3\"", af.requests.last().ifMatch)
        // a notification without an entityTag leaves no tag, because the one held is out of date
        af.requests.clear()
        s.activate("sop-qos", null, null, "6 Mbps", null)
        s.onNotification(notified(policyJson("pt-qos", qosMonitoring = true)), DynamicPolicyService.REASON_QOS_MONITORING_RESULTS)
        s.release()
        assertNull(af.requests.last().ifMatch)
    }

    // Clause 5.3.3.2: a Media Client shall not attempt to instantiate more than one Dynamic Policy Instance at the same time that cites the same flow
    @Test
    fun case_06bb19b5826d_a69d49b69711_aFlowThatAnotherSessionOfTheClientHasAPolicyForIsNotInstantiatedAgain() {
        af.answer("POST", base, MediaAfDouble.Response(201, policyJson("pt-qos")))
        val first = service()
        assertNotNull(first.activate("sop-qos", null, null, "6 Mbps", null))
        val second = service { first.flowsInForce }
        assertNull(second.activate("sop-qos", null, null, "6 Mbps", null))
        assertEquals(1, af.requests.size)
        assertTrue(second.lastFailure!!.contains("same application flow"))
        // once the other session has released its policy the flow is free
        af.answer("DELETE", base + "d1", MediaAfDouble.Response(204))
        first.release()
        assertNotNull(second.activate("sop-qos", null, null, "6 Mbps", null))
    }

    // the policy in force of the session itself is replaced, not refused
    @Test
    fun case_06bb19b5826d_aSessionMayReplaceItsOwnPolicyForTheSameFlow() {
        af.answer("POST", base, MediaAfDouble.Response(201, policyJson("pt-qos")))
        af.answer("PUT", base + "d1", MediaAfDouble.Response(200, policyJson("pt-qos")))
        val s = service { emptyList() }
        s.activate("sop-qos", null, null, "6 Mbps", null)
        assertNotNull(s.activate("sop-qos", null, null, "7 Mbps", null))
    }

    // ---- the notification channel ----

    private fun activated(topics: MutableList<String>? = null): DynamicPolicyService {
        af.answer("POST", base, MediaAfDouble.Response(201, policyJson("pt-qos")))
        val s = service()
        if (topics != null) s.subscribeTopic = { topics.add("+$it") }
        if (topics != null) s.unsubscribeTopic = { topics.add("-$it") }
        s.activate("sop-qos", null, null, "6 Mbps", null)
        events.clear()
        return s
    }

    private fun notified(json: String) = com.google.gson.Gson().fromJson(json, com.fivegmag.a5gmscommonlibrary.models.DynamicPolicy::class.java)

    // Clauses 5.3.3.2 and 5.3.3.5: the sub-topic of the instance is subscribed to when it is created and left when it is destroyed
    @Test
    fun case_01a937744174_5322e0dd4591_ed452fb04a39_theSubTopicOfTheInstanceIsSubscribedAndLeft() {
        val topics = ArrayList<String>()
        af.answer("DELETE", base + "d1", MediaAfDouble.Response(204))
        val s = activated(topics)
        assertEquals(listOf("+d1"), topics)
        s.deactivate()
        assertEquals(listOf("+d1", "-d1"), topics)
        val again = activated(topics)
        again.release()
        assertEquals("-d1", topics.last())
    }

    // Table 11.3.2-2: QOS_MONITORING_RESULTS carries the results; the status shows the latest
    @Test
    fun case_ddcaf32b8956_qosMonitoringResultsAreSignalledAndKept() {
        capabilities = setOf(MediaPlayerCapabilities.CAPABILITY_QOS)
        val s = activated()
        s.onNotification(notified(policyJson("pt-qos", qosMonitoring = true).replace("\"qosEnforcement\"", "\"qoSMonitoringResults\":{\"dlDelays\":[9],\"pdmf\":true},\"qosEnforcement\"")),
            "NOTIFICATION_REASON_QOS_MONITORING_RESULTS")
        assertEquals(
            listOf(SessionHandlerEvents.DynamicPolicy.QOS_MONITORING_ENABLED, SessionHandlerEvents.DynamicPolicy.QOS_MONITORING_RESULTS),
            names()
        )
        val results = events[1].payload[Keys.QOS_MONITORING_RESULTS] as com.fivegmag.a5gmscommonlibrary.models.QosMonitoringReport
        assertEquals(9, results.dlDelays!![0])
        assertEquals("s1", events[1].payload[Keys.MEDIA_DELIVERY_SESSION_IDENTIFIER])
        assertEquals(9, s.status()!!.qoSMonitoringResults!!.dlDelays!![0])
    }

    // A flag that becomes true in a notification is signalled once
    @Test
    fun aFlagThatBecomesTrueInANotificationIsSignalledOnce() {
        capabilities = setOf(MediaPlayerCapabilities.CAPABILITY_L4S, MediaPlayerCapabilities.CAPABILITY_QOS)
        val s = activated()
        val update = notified(policyJson("pt-qos", l4s = true))
        s.onNotification(update, "NOTIFICATION_REASON_PROVISIONING_UPDATE")
        s.onNotification(update, "NOTIFICATION_REASON_PROVISIONING_UPDATE")
        assertEquals(listOf(SessionHandlerEvents.DynamicPolicy.L4S_ENABLED), names())
        assertTrue(s.status()!!.l4SEnabled)
    }

    // Table 10.2.3-3 and 11.3.2-3: a cancelled window is ERROR_BACKGROUND_DATA_TRANSFER, and the policy is gone with it
    @Test
    fun aCancelledWindowIsErrorBackgroundDataTransferAndEndsThePolicy() {
        val topics = ArrayList<String>()
        val s = activated(topics)
        var changed = 0
        s.onPolicyChanged = { changed++ }
        s.onNotification(notified(policyJson("pt-qos")), "NOTIFICATION_REASON_BACKGROUND_DATA_TRANSFER_WINDOW_CANCELLATION")
        assertEquals(1, changed)
        assertEquals(
            listOf(SessionHandlerEvents.Error.ERROR_BACKGROUND_DATA_TRANSFER, SessionHandlerEvents.DynamicPolicy.POLICY_DEACTIVATED),
            names()
        )
        assertNotNull(events[0].payload[Keys.ERROR_REASON])
        assertEquals("sop-qos", events[1].payload[Keys.SERVICE_OPERATION_POINT_REFERENCE])
        assertNull(s.status())
        assertEquals("-d1", topics.last())
    }

    @Test
    fun aNotificationForAnotherInstanceIsIgnored() {
        val s = activated()
        s.onNotification(notified(policyJson("pt-qos").replace("\"d1\"", "\"other\"")), "NOTIFICATION_REASON_QOS_MONITORING_RESULTS")
        assertTrue(events.isEmpty())
    }

    // Table 11.3.2-2: BACKGROUND_DATA_TRANSFER_OPPORTUNITY when an update of the Service Access Information offers a new window
    private fun saiWith(vararg windows: BdtWindow) = ServiceAccessInformation(
        "ps1", null, null, null, null,
        dynamicPolicyInvocationConfiguration = DynamicPolicyInvocationConfiguration(
            arrayListOf(af.baseUrl), arrayListOf(PolicyTemplateBinding("sop-bdt", "pt-bdt", bdtWindows = arrayListOf(*windows))), arrayListOf("5_TUPLE")
        )
    )

    private val earlier = BdtWindow(TimeWindow("2026-10-28T10:00:00Z", "2026-10-28T11:00:00Z"))
    private val later = BdtWindow(TimeWindow("2026-10-28T13:00:00Z", "2026-10-28T14:00:00Z"))
    private val ended = BdtWindow(TimeWindow("2026-10-28T06:00:00Z", "2026-10-28T07:00:00Z"))

    @Test
    fun case_a9aaf2313eca_b08580c769b1_aNewWindowIsABackgroundDataTransferOpportunity() {
        service().onServiceAccessInformationUpdated(saiWith(earlier), saiWith(earlier, later))
        assertEquals(listOf(SessionHandlerEvents.DynamicPolicy.BACKGROUND_DATA_TRANSFER_OPPORTUNITY), names())
        val payload = events[0].payload
        assertEquals("sop-bdt", payload[Keys.SERVICE_OPERATION_POINT_REFERENCE])
        assertEquals("2026-10-28T13:00:00Z", payload[Keys.WINDOW_START])
        assertEquals("2026-10-28T14:00:00Z", payload[Keys.WINDOW_END])
        assertEquals("s1", payload[Keys.MEDIA_DELIVERY_SESSION_IDENTIFIER])
    }

    @Test
    fun knownEndedAndFirstWindowsAreNoOpportunity() {
        val s = service()
        s.onServiceAccessInformationUpdated(saiWith(earlier), saiWith(earlier))
        s.onServiceAccessInformationUpdated(saiWith(earlier), saiWith(earlier, ended))
        s.onServiceAccessInformationUpdated(null, saiWith(earlier, later))
        assertTrue(events.isEmpty())
    }

    private fun sentSpecification(): String {
        val sent = JsonParser().parse(af.requests.last { it.method == "POST" }.body).asJsonObject
        return sent["applicationFlowBindings"].asJsonArray[0].asJsonObject["qosSpecification"]?.toString() ?: ""
    }

    // TS 26.512 V19.3.0 clause 4.7.3: l4SRequired only if the Media Player declares CAPABILITY_L4S (table 13.2.4-2) and the point prefers L4S
    @Test
    fun case_37c935fe991c_a34808515134_2619440daaa8_8d2a82618799_l4sRequiredIsSetForAPreferringPointAndAPlayerThatDeclaresTheCapability() {
        capabilities = setOf(MediaPlayerCapabilities.CAPABILITY_L4S, MediaPlayerCapabilities.CAPABILITY_QOS)
        af.answer("POST", base, MediaAfDouble.Response(201, policyJson("pt-qos")))
        service().activate("sop-qos", null, null, "6 Mbps", "1 Mbps")
        assertTrue(sentSpecification().contains("\"l4SRequired\":true"))
    }

    @Test
    fun case_a34808515134_l4sRequiredIsNotSetWhenThePlayerDoesNotDeclareTheCapability() {
        capabilities = setOf(MediaPlayerCapabilities.CAPABILITY_QOS)
        af.answer("POST", base, MediaAfDouble.Response(201, policyJson("pt-qos")))
        service().activate("sop-qos", null, null, "6 Mbps", "1 Mbps")
        assertTrue(sentSpecification().isNotEmpty())
        assertFalse(sentSpecification().contains("l4SRequired"))
    }

    @Test
    fun case_a34808515134_l4sRequiredIsNotSetForAPointThatDoesNotPreferL4s() {
        capabilities = setOf(MediaPlayerCapabilities.CAPABILITY_L4S, MediaPlayerCapabilities.CAPABILITY_QOS)
        val plain = PolicyTemplateBinding("sop-plain", "pt-plain")
        val saiPlain = ServiceAccessInformation(
            "ps1", null, null, null, null,
            dynamicPolicyInvocationConfiguration = DynamicPolicyInvocationConfiguration(arrayListOf(af.baseUrl), arrayListOf(plain), arrayListOf("5_TUPLE"))
        )
        val retrofit = Retrofit.Builder().baseUrl(af.baseUrl).addConverterFactory(GsonConverterFactory.create()).client(OkHttpClient()).build()
        val client = DynamicPolicyM5Client(retrofit.create(IDynamicPolicyApi::class.java), null)
        af.answer("POST", base, MediaAfDouble.Response(201, policyJson("pt-plain")))
        DynamicPolicyService("s1", { saiPlain }, { client }, { endpoints }, { domains }, { now }, { events.add(it) }, playerCapabilities = { capabilities })
            .activate("sop-plain", null, null, "6 Mbps", "1 Mbps")
        assertFalse(sentSpecification().contains("l4SRequired"))
    }

    // Without a qosSpecification there is nowhere to put the flag (clause 5.3.3.2 item 4: the bit rates of the specification are mandatory)
    @Test
    fun l4sRequiredIsNotSentWithoutAQosSpecification() {
        capabilities = setOf(MediaPlayerCapabilities.CAPABILITY_L4S, MediaPlayerCapabilities.CAPABILITY_QOS)
        af.answer("POST", base, MediaAfDouble.Response(201, policyJson("pt-qos", withQos = false)))
        service().activate("sop-qos", null, null, null, null)
        assertFalse(af.requests.last { it.method == "POST" }.body.contains("l4SRequired"))
    }

    // Clause 4.7.3: "shall interrogate the capabilities of the Media Player": once per media delivery session, at the first activation
    @Test
    fun case_d98b8bb62392_984f825724e9_thePlayerIsInterrogatedOnceAtTheFirstActivation() {
        af.answer("POST", base, MediaAfDouble.Response(201, policyJson("pt-qos")))
        af.answer("PUT", base + "d1", MediaAfDouble.Response(204))
        val s = service()
        assertEquals(0, interrogations)
        s.activate("sop-qos", null, null, "6 Mbps", "1 Mbps")
        assertEquals(1, interrogations)
        s.activate("sop-qos", null, null, "7 Mbps", "1 Mbps")
        assertEquals(1, interrogations)
    }

    // Table 11.3.1.2-2: l4SEnabled is the activation "by both the Media AF and by the Media Access Function"
    @Test
    fun case_62a1cc8f353e_l4sEnabledIsReportedOnlyForAPlayerWithTheCapability() {
        af.answer("POST", base, MediaAfDouble.Response(201, policyJson("pt-qos", l4s = true)))
        val s = service()
        val result = s.activate("sop-qos", null, null, "6 Mbps", "1 Mbps")!!
        assertFalse(result.l4SEnabled)
        assertFalse(names().contains(SessionHandlerEvents.DynamicPolicy.L4S_ENABLED))
        assertFalse(s.status()!!.l4SEnabled)
    }

    // The Network Assistance Session requests the QoS of the policy in force, without the requirements of the Dynamic Policy request
    @Test
    fun theQosOfANetworkAssistanceSessionCarriesNoL4sRequirement() {
        capabilities = setOf(MediaPlayerCapabilities.CAPABILITY_L4S, MediaPlayerCapabilities.CAPABILITY_QOS)
        // the Media AF returns the representation with the requirement in it
        val echoed = policyJson("pt-qos").replace("\"uplinkBitRates\"", "\"l4SRequired\":true,\"qoSMonitoringRequired\":true,\"uplinkBitRates\"")
        af.answer("POST", base, MediaAfDouble.Response(201, echoed))
        val s = service()
        s.activate("sop-qos", null, null, "6 Mbps", "1 Mbps")
        assertTrue(sentSpecification().contains("l4SRequired"))
        assertNull(s.activeRequestedQoS!!.l4SRequired)
        assertNull(s.activeRequestedQoS!!.qoSMonitoringRequired)
    }

    // TS 26.512 V19.3.0 clause 4.7.3: qoSMonitoringRequired only if the Media Player is capable of consuming QoS monitoring results (CAPABILITY_QOS)
    @Test
    fun case_51ee35322742_37c935fe991c_4a080b42e37a_1e1170147e32_ed452fb04a39_qosMonitoringRequiredIsSetOnlyForAPlayerThatDeclaresCapabilityQos() {
        capabilities = setOf(MediaPlayerCapabilities.CAPABILITY_QOS)
        af.answer("POST", base, MediaAfDouble.Response(201, policyJson("pt-qos")))
        service().activate("sop-qos", null, null, "6 Mbps", "1 Mbps")
        assertTrue(sentSpecification().contains("\"qoSMonitoringRequired\":true"))
        assertFalse(sentSpecification().contains("l4SRequired"))
    }

    // Case 6cc11479b559, TS 26.510 V19.2.0 clause 5.3.3.2: what is sent for a point whose binding enables expedited transfer indication marking
    @Test
    fun case6cc11479b559_theRequestOfAPointWithExpeditedTransferIndicationMarkingCarriesThePairOfBindings() {
        val saiExpedited = ServiceAccessInformation(
            "ps1", null, null, null, null,
            dynamicPolicyInvocationConfiguration = DynamicPolicyInvocationConfiguration(
                arrayListOf(af.baseUrl),
                arrayListOf(PolicyTemplateBinding("sop-exp", "pt-exp", downlinkExpeditedTransferIndicationMarkingRequired = true)),
                arrayListOf("5_TUPLE")
            )
        )
        af.answer("POST", base, MediaAfDouble.Response(201, policyJson("pt-exp")))
        val s = service(access = saiExpedited)
        assertNotNull(s.activate("sop-exp", null, "video", "6 Mbps", "1 Mbps"))
        val bindings = JsonParser().parse(af.requests.single().body).asJsonObject["applicationFlowBindings"].asJsonArray
        assertEquals(2, bindings.size())
        val indications = bindings.map { it.asJsonObject["qosSpecification"].asJsonObject["downlinkExpeditedTransferIndication"].asBoolean }
        assertEquals(setOf(true, false), indications.toSet())
        assertEquals(1, bindings.map { it.asJsonObject["applicationFlowDescription"] }.toSet().size)
        // the Network Assistance Session asks for the QoS of the policy, not for an indication of the pair
        assertNull(s.activeRequestedQoS!!.downlinkExpeditedTransferIndication)
    }

    // Case 5926f4ddc5dd, TS 26.512 V19.3.0 clause 4.7.3: the Media Session Handler "shall select a Policy Template that indicates the preference for
    // QoS monitoring functionality only if the Media Player has this capability": for a Media Player that cannot consume the results the Service
    // Operation Point is not valid for the media delivery session and nothing is sent to the Media AF
    @Test
    fun case5926f4ddc5dd_aPolicyTemplateThatPrefersQosMonitoringIsNotSelectedForAPlayerWithoutTheCapability() {
        capabilities = setOf(MediaPlayerCapabilities.CAPABILITY_L4S)
        af.answer("POST", base, MediaAfDouble.Response(201, policyJson("pt-qos")))
        val s = service()
        assertNull(s.activate("sop-qos", null, null, "6 Mbps", "1 Mbps"))
        assertTrue(af.requests.isEmpty())
        assertEquals(listOf(SessionHandlerEvents.Error.ERROR_INVALID_SERVICE_OPERATION_POINT), names())
        assertEquals("sop-qos", events[0].payload[Keys.SERVICE_OPERATION_POINT_REFERENCE])
        assertNull(s.status())
    }

    @Test
    fun case_5926f4ddc5dd_984f825724e9_aPolicyTemplateThatPrefersQosMonitoringIsSelectedForAPlayerWithTheCapability() {
        capabilities = setOf(MediaPlayerCapabilities.CAPABILITY_QOS)
        af.answer("POST", base, MediaAfDouble.Response(201, policyJson("pt-qos", qosMonitoring = true)))
        assertNotNull(service().activate("sop-qos", null, null, "6 Mbps", "1 Mbps"))
        assertEquals("pt-qos", JsonParser().parse(af.requests.single().body).asJsonObject["policyTemplateId"].asString)
    }

    // the change of the Service Operation Point at M11 selects a Policy Template in the same way
    @Test
    fun case5926f4ddc5dd_aChangeToAPointThatPrefersQosMonitoringIsNotFollowedByAPlayerWithoutTheCapability() {
        capabilities = setOf(MediaPlayerCapabilities.CAPABILITY_L4S)
        af.answer("POST", base, MediaAfDouble.Response(201, policyJson("pt-qos")))
        assertNull(service().onOperationPointChanged("sop-qos", "6 Mbps", "1 Mbps"))
        assertTrue(af.requests.isEmpty())
        assertEquals(listOf(SessionHandlerEvents.Error.ERROR_INVALID_SERVICE_OPERATION_POINT), names())
    }

    // a point that does not prefer QoS monitoring needs no capability
    @Test
    fun case5926f4ddc5dd_aPolicyTemplateThatDoesNotPreferQosMonitoringNeedsNoCapability() {
        capabilities = emptySet()
        af.answer("POST", base, MediaAfDouble.Response(201, policyJson("pt-bdt", withWindow = true, withQos = false)))
        assertNotNull(service().activate("sop-bdt", 1000L))
    }

    // Clause 11.3.1.2: QOS_MONITORING_ENABLED is sent if the qoSMonitoringEnabled flag of the return value is true, and clause 5.4.3: QOS_MONITORING_RESULTS
    // when the Media AF notifies the results. The capabilities of the Media Player do not enter: whether a Media Player consumes them is decided by
    // its subscription (clause 4.9.3), and the Media AF enabled monitoring here although the point does not prefer it
    private fun plainAccess() = ServiceAccessInformation(
        "ps1", null, null, null, null,
        dynamicPolicyInvocationConfiguration = DynamicPolicyInvocationConfiguration(arrayListOf(af.baseUrl), arrayListOf(PolicyTemplateBinding("sop-plain", "pt-plain")), arrayListOf("5_TUPLE"))
    )

    @Test
    fun case_437085d45d0b_1f978f1666c3_qosMonitoringEnabledIsSentWhenTheMediaAfEnabledItWhateverTheCapabilitiesOfThePlayer() {
        capabilities = emptySet()
        af.answer("POST", base, MediaAfDouble.Response(201, policyJson("pt-plain", qosMonitoring = true)))
        val s = service(access = plainAccess())
        val result = s.activate("sop-plain", null, null, "6 Mbps", "1 Mbps")!!
        assertTrue(result.qoSMonitoringEnabled)
        assertEquals(listOf(SessionHandlerEvents.DynamicPolicy.POLICY_ACTIVATED, SessionHandlerEvents.DynamicPolicy.QOS_MONITORING_ENABLED), names())
        assertEquals(mapOf(Keys.MEDIA_DELIVERY_SESSION_IDENTIFIER to "s1"), events[1].payload)
    }

    // the Media AF confirms the monitoring later, in a notification that turns the flag to true
    @Test
    fun case_437085d45d0b_qosMonitoringEnabledIsSentWhenANotificationTurnsTheFlagOnWhateverTheCapabilitiesOfThePlayer() {
        capabilities = emptySet()
        af.answer("POST", base, MediaAfDouble.Response(201, policyJson("pt-plain")))
        val s = service(access = plainAccess())
        assertFalse(s.activate("sop-plain", null, null, "6 Mbps", "1 Mbps")!!.qoSMonitoringEnabled)
        events.clear()
        val withResults = notified(policyJson("pt-plain", qosMonitoring = true).replace("\"qosEnforcement\"", "\"qoSMonitoringResults\":{\"dlDelays\":[5]},\"qosEnforcement\""))
        s.onNotification(withResults, DynamicPolicyService.REASON_QOS_MONITORING_RESULTS)
        assertEquals(listOf(SessionHandlerEvents.DynamicPolicy.QOS_MONITORING_ENABLED, SessionHandlerEvents.DynamicPolicy.QOS_MONITORING_RESULTS), names())
    }

    @Test
    fun case_437085d45d0b_1f978f1666c3_qosMonitoringResultsAreSentWhateverTheCapabilitiesOfThePlayerAndKeptInTheStatus() {
        capabilities = emptySet()
        af.answer("POST", base, MediaAfDouble.Response(201, policyJson("pt-plain", qosMonitoring = true)))
        val s = service(access = plainAccess())
        assertTrue(s.activate("sop-plain", null, null, "6 Mbps", "1 Mbps")!!.qoSMonitoringEnabled)
        events.clear()
        val withResults = notified(policyJson("pt-plain", qosMonitoring = true).replace("\"qosEnforcement\"", "\"qoSMonitoringResults\":{\"dlDelays\":[7]},\"qosEnforcement\""))
        s.onNotification(withResults, DynamicPolicyService.REASON_QOS_MONITORING_RESULTS)
        assertEquals(listOf(SessionHandlerEvents.DynamicPolicy.QOS_MONITORING_RESULTS), names())
        val sent = events[0].payload[Keys.QOS_MONITORING_RESULTS] as com.fivegmag.a5gmscommonlibrary.models.QosMonitoringReport
        assertEquals(7, sent.dlDelays!![0])
        assertEquals(7, s.status()!!.qoSMonitoringResults!!.dlDelays!![0])
    }

    // Clause 5.4.3: the Media Access Function names the new Service Operation Point; a Dynamic Policy is instantiated unless the one in force satisfies it
    @Test
    fun case_4a8078443f06_aChangeOfTheServiceOperationPointInstantiatesAPolicyForIt() {
        af.answer("POST", base, MediaAfDouble.Response(201, policyJson("pt-qos")))
        val s = service()
        val result = s.onOperationPointChanged("sop-qos", "6 Mbps", "1 Mbps")
        assertNotNull(result)
        assertEquals("sop-qos", s.status()!!.serviceOperationPointReference)
        assertEquals(listOf("POST"), af.requests.map { it.method })
        assertEquals(listOf(SessionHandlerEvents.DynamicPolicy.POLICY_ACTIVATED), names())
    }

    @Test
    fun case_4a8078443f06_aChangeToThePointThatIsInForceWithTheSameTargetInstantiatesNothing() {
        af.answer("POST", base, MediaAfDouble.Response(201, policyJson("pt-qos")))
        val s = service()
        s.onOperationPointChanged("sop-qos", "6 Mbps", "1 Mbps")
        assertNull(s.onOperationPointChanged("sop-qos", "6 Mbps", "1 Mbps"))
        assertEquals(listOf("POST"), af.requests.map { it.method })
        // another target QoS of the same point is not satisfied by it: the policy is replaced
        af.answer("PUT", base + "d1", MediaAfDouble.Response(200, policyJson("pt-qos")))
        assertNotNull(s.onOperationPointChanged("sop-qos", "3 Mbps", "1 Mbps"))
        assertEquals(listOf("POST", "PUT"), af.requests.map { it.method })
    }

    @Test
    fun aChangeToAPointWithoutAPolicyTemplateInstantiatesNothing() {
        val s = service()
        assertNull(s.onOperationPointChanged("unknown", "6 Mbps", "1 Mbps"))
        assertTrue(af.requests.isEmpty())
        assertNotNull(s.lastFailure)
    }

    @Test
    fun aBackgroundDataTransferPointIsNotInstantiatedByAChangeBecauseTheVolumeIsUnknown() {
        val s = service()
        assertNull(s.onOperationPointChanged("sop-bdt", "6 Mbps", null))
        assertTrue(af.requests.isEmpty())
    }

    @Test
    fun aChangeOfPointReplacesThePolicyOfTheOtherPoint() {
        af.answer("POST", base, MediaAfDouble.Response(201, policyJson("pt-qos")))
        af.answer("PUT", base + "d1", MediaAfDouble.Response(200, policyJson("pt-other")))
        val other = PolicyTemplateBinding("sop-other", "pt-other")
        val saiBoth = ServiceAccessInformation(
            "ps1", null, null, null, null,
            dynamicPolicyInvocationConfiguration = DynamicPolicyInvocationConfiguration(arrayListOf(af.baseUrl), arrayListOf(qosBinding, other), arrayListOf("5_TUPLE"))
        )
        val retrofit = Retrofit.Builder().baseUrl(af.baseUrl).addConverterFactory(GsonConverterFactory.create()).client(OkHttpClient()).build()
        val client = DynamicPolicyM5Client(retrofit.create(IDynamicPolicyApi::class.java), null)
        val s = DynamicPolicyService("s1", { saiBoth }, { client }, { endpoints }, { domains }, { now }, { events.add(it) }, playerCapabilities = { capabilities })
        s.onOperationPointChanged("sop-qos", "6 Mbps", "1 Mbps")
        s.onOperationPointChanged("sop-other", "2 Mbps", "1 Mbps")
        assertEquals(listOf("POST", "PUT"), af.requests.map { it.method })
        assertEquals("sop-other", s.status()!!.serviceOperationPointReference)
    }
}
