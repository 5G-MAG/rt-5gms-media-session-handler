package com.fivegmag.a5gmsmediasessionhandler

import android.os.Handler
import android.os.Messenger
import com.fivegmag.a5gmscommonlibrary.helpers.MediaPlayerCapabilities
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerBundleKeys as Keys
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerEvents
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerMessageTypes
import com.fivegmag.a5gmscommonlibrary.models.BdtWindow
import com.fivegmag.a5gmscommonlibrary.models.DynamicPolicy
import com.fivegmag.a5gmscommonlibrary.models.DynamicPolicyInvocationConfiguration
import com.fivegmag.a5gmscommonlibrary.models.PolicyTemplateBinding
import com.fivegmag.a5gmscommonlibrary.models.ServiceAccessInformation
import com.fivegmag.a5gmscommonlibrary.models.TimeWindow
import com.fivegmag.a5gmsmediasessionhandler.controller.ClientEvent
import com.fivegmag.a5gmsmediasessionhandler.controller.ClientKey
import com.fivegmag.a5gmsmediasessionhandler.controller.DynamicPolicyController
import com.fivegmag.a5gmsmediasessionhandler.controller.DynamicPolicyService
import com.fivegmag.a5gmsmediasessionhandler.controller.FlowEndpoints
import com.fivegmag.a5gmsmediasessionhandler.models.ClientSessionData
import com.fivegmag.a5gmsmediasessionhandler.models.GeneralSessionStatus
import com.fivegmag.a5gmsmediasessionhandler.models.ServiceAccessInformationSessionData
import com.fivegmag.a5gmsmediasessionhandler.network.DynamicPolicyM5Client
import com.fivegmag.a5gmsmediasessionhandler.network.IDynamicPolicyApi
import com.fivegmag.a5gmsmediasessionhandler.service.OutgoingMessageHandler
import com.google.gson.Gson
import com.google.gson.JsonParser
import io.mockk.every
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
import java.time.OffsetDateTime
import kotlin.concurrent.thread

/**
 * The Dynamic Policy client of the Media Session Handler at reference points M5, M6 and M11, as clauses 5.3.3, 5.4.3, 11.3 and 9.3 of TS 26.510 specify
 * them. The Media AF is the double of the tests (MediaAfDouble), the Media Session Handler is the real service and controller; what it sends is read
 * from the double and from the events that it emits. Rows of the board that the read audit judged implemented and no test named (ProjectTrackers
 * issues 45, 49 and 57): 0976f0f2036e, 0b5133f65af7, 3797dad15619, 744e3da7567f, 776f8ab8d581, 82de56808fa6, a7adcab26e7d, 558573d2d204,
 * 5be1c0901865, 7e1821ead8ef, 8b8bcaf3864d, 8df8ec0a0730, bb571f00afc5, c1cc99c92f46, c7f207666e6f, ce08e291f6c5, d730e21b469e, dff22e31b39d, e7da75f33079,
 * and, from lane UT-RES, 502c40448743.
 * The other rows of those cards are named in DynamicPolicyServiceUnitTest, DynamicPolicyRequestsUnitTest and M5ClientsUnitTest.
 */
class DynamicPolicyRowsUnitTest {
    private val af = MediaAfDouble()
    private val otherAf = MediaAfDouble()
    private val events = ArrayList<ClientEvent>()
    private val now = OffsetDateTime.parse("2026-10-28T10:30:00Z")
    private val base = "provisioning-sessions/ps1/dynamic-policies/"
    private val root = "/3gpp-maf-session-handling/v1/" + base

    private val qosBinding = PolicyTemplateBinding("sop-qos", "pt-qos", l4SEnablementPreference = true, qoSMonitoringEnablementPreference = true)
    private val plainBinding = PolicyTemplateBinding("sop-plain", "pt-plain")
    private val current = BdtWindow(TimeWindow("2026-10-28T10:00:00Z", "2026-10-28T11:00:00Z"), "5 Mbps")
    private val later = BdtWindow(TimeWindow("2026-10-28T13:00:00Z", "2026-10-28T14:00:00Z"), "5 Mbps")
    private val ended = BdtWindow(TimeWindow("2026-10-28T06:00:00Z", "2026-10-28T07:00:00Z"), "5 Mbps")
    private val bdtBinding = PolicyTemplateBinding("sop-bdt", "pt-bdt", bdtWindows = arrayListOf(ended, later, current))
    // the controller reads the clock of the device: the window of its tests surrounds the time of the test
    private val liveBdtBinding get() = PolicyTemplateBinding(
        "sop-bdt", "pt-bdt",
        bdtWindows = arrayListOf(BdtWindow(TimeWindow(OffsetDateTime.now().minusHours(1).toString(), OffsetDateTime.now().plusHours(1).toString())))
    )
    private val otherBinding = PolicyTemplateBinding("sop-other", "pt-other")

    private fun saiOf(vararg bindings: PolicyTemplateBinding, servers: List<String> = listOf(af.baseUrl)) = ServiceAccessInformation(
        "ps1", null, null, null, null,
        dynamicPolicyInvocationConfiguration = DynamicPolicyInvocationConfiguration(ArrayList(servers), arrayListOf(*bindings), arrayListOf("5_TUPLE"))
    )

    private var capabilities = setOf(MediaPlayerCapabilities.CAPABILITY_L4S, MediaPlayerCapabilities.CAPABILITY_QOS)

    private val endpoints = object : FlowEndpoints {
        override fun ueIpv4Address() = "10.0.0.2"
        override fun resolve(domainName: String) = when (domainName) {
            "media.example" -> listOf("192.0.2.1")
            "media2.example" -> listOf("192.0.2.2")
            else -> emptyList()
        }
    }

    private fun policyJson(template: String, l4s: Boolean = false, qosMonitoring: Boolean = false, withWindow: Boolean = false, rate: String = "6 Mbps") = """{
        "dynamicPolicyId":"d1","provisioningSessionId":"ps1","sessionId":"s1","policyTemplateId":"$template",
        "applicationFlowBindings":[{"componentReference":"c","applicationFlowDescription":{"filterMethod":"5_TUPLE"},"qosSpecification":{"downlinkBitRates":{"maximumRequestedBitRate":"$rate","minimumDesiredBitRate":"$rate","minimumRequestedBitRate":"$rate"},"uplinkBitRates":{"maximumRequestedBitRate":"1 Mbps","minimumDesiredBitRate":"1 Mbps","minimumRequestedBitRate":"1 Mbps"}}}],
        ${if (withWindow) """"bdtSpecification":{"windows":[{"timeWindow":{"startTime":"2026-10-28T10:00:00Z","stopTime":"2026-10-28T11:00:00Z"},"maximumDownlinkBitRate":"5 Mbps"}]},""" else ""}
        "qosEnforcement":true,"l4SEnabled":$l4s,"qoSMonitoringEnabled":$qosMonitoring}"""

    // ---- the service of one media delivery session, with the Media Player as a double that has the capabilities of the test ----

    private fun service(access: ServiceAccessInformation): DynamicPolicyService {
        val retrofit = Retrofit.Builder().baseUrl(af.baseUrl).addConverterFactory(GsonConverterFactory.create()).client(OkHttpClient()).build()
        val client = DynamicPolicyM5Client(retrofit.create(IDynamicPolicyApi::class.java), null)
        return DynamicPolicyService("s1", { access }, { client }, { endpoints }, { listOf("media.example") }, { now }, { events.add(it) }, playerCapabilities = { capabilities })
    }

    // ---- the controller, with the messages of the application ----

    private val sessions = HashMap<Int, ClientSessionData>()
    private val outgoing: OutgoingMessageHandler = mockk(relaxed = true)
    private val recorder = BundleRecorder()
    private val replyTo = Messenger(null as Handler?)
    private val builder get() = Retrofit.Builder().addConverterFactory(GsonConverterFactory.create()).client(OkHttpClient())
    private val controller = DynamicPolicyController(sessions, builder, outgoing)

    private val playerUids = ArrayList<Int>()

    private fun message(what: Int, uid: Int = 0, vararg entries: Pair<String, Any?>) = edgeMessage(what, replyTo, *entries).also { it.sendingUid = uid }

    // a media delivery session s1 of the client with this uid, started; the Media Player answers the interrogation with the capabilities of the test
    private fun started(access: ServiceAccessInformation, uid: Int = 0, domain: String = "media.example"): Int {
        val clientId = ClientKey.of(message(SessionHandlerMessageTypes.ACTIVATE_POLICY, uid))
        val session = ClientSessionData(replyTo, mediaDeliverySessionId = "s1")
        session.accessToken = "t"
        session.generalStatus = GeneralSessionStatus.after("service", "http://media.example/manifest.mpd", true)
        session.domainNames = listOf(domain)
        session.serviceAccessInformationSessionData = ServiceAccessInformationSessionData(serviceAccessInformation = access)
        sessions[clientId] = session
        controller.endpoints = { endpoints }
        playerUids.add(uid)
        every { outgoing.sendMessage(SessionHandlerMessageTypes.GET_PLAYER_CAPABILITIES, any(), any()) } answers {
            thread {
                // the reply of each Media Stream Handler that has a session; one that is not asked ignores its reply
                for (each in playerUids) controller.handleGetPlayerCapabilitiesReply(
                    message(SessionHandlerMessageTypes.GET_PLAYER_CAPABILITIES_REPLY, each, Keys.MEDIA_DELIVERY_SESSION_IDENTIFIER to "s1", Keys.CAPABILITIES to capabilities.toList())
                )
            }
        }
        return clientId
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

    // ---- the events ----

    // Table 11.3.2-2 of TS 26.510 names the parameters of each notification event; the events carry these and no other
    @Test
    fun case_0b5133f65af7_theNotificationEventsCarryTheParametersOfTable11322AndNoOtherOnes() {
        af.answer("POST", base, MediaAfDouble.Response(201, policyJson("pt-bdt", l4s = true, qosMonitoring = true, withWindow = true)))
        af.answer("DELETE", base + "d1", MediaAfDouble.Response(204))
        val s = service(saiOf(bdtBinding, qosBinding))
        assertNotNull(s.activate("sop-bdt", 5000L, null, "6 Mbps", "1 Mbps"))
        assertEquals(
            listOf(SessionHandlerEvents.DynamicPolicy.POLICY_ACTIVATED, SessionHandlerEvents.DynamicPolicy.L4S_ENABLED, SessionHandlerEvents.DynamicPolicy.QOS_MONITORING_ENABLED),
            events.map { it.name }
        )
        // POLICY_ACTIVATED: the session, the point, the window start and end of a Background Data Transfer policy, the recommended bit rates
        assertEquals(
            setOf(Keys.MEDIA_DELIVERY_SESSION_IDENTIFIER, Keys.SERVICE_OPERATION_POINT_REFERENCE, Keys.WINDOW_START, Keys.WINDOW_END, Keys.RECOMMENDED_DOWNLINK_BIT_RATE, Keys.RECOMMENDED_UPLINK_BIT_RATE),
            events[0].payload.keys
        )
        assertEquals("sop-bdt", events[0].payload[Keys.SERVICE_OPERATION_POINT_REFERENCE])
        assertEquals("2026-10-28T10:00:00Z", events[0].payload[Keys.WINDOW_START])
        assertEquals("2026-10-28T11:00:00Z", events[0].payload[Keys.WINDOW_END])
        assertEquals("6 Mbps", events[0].payload[Keys.RECOMMENDED_DOWNLINK_BIT_RATE])
        assertEquals("1 Mbps", events[0].payload[Keys.RECOMMENDED_UPLINK_BIT_RATE])
        // L4S_ENABLED and QOS_MONITORING_ENABLED: the session
        assertEquals(setOf(Keys.MEDIA_DELIVERY_SESSION_IDENTIFIER), events[1].payload.keys)
        assertEquals(setOf(Keys.MEDIA_DELIVERY_SESSION_IDENTIFIER), events[2].payload.keys)

        // QOS_MONITORING_RESULTS: the session and the results
        events.clear()
        val results = policyJson("pt-bdt", l4s = true, qosMonitoring = true, withWindow = true).replace("\"qosEnforcement\"", "\"qoSMonitoringResults\":{\"dlDelays\":[9]},\"qosEnforcement\"")
        s.onNotification(Gson().fromJson(results, DynamicPolicy::class.java), DynamicPolicyService.REASON_QOS_MONITORING_RESULTS)
        assertEquals(listOf(SessionHandlerEvents.DynamicPolicy.QOS_MONITORING_RESULTS), events.map { it.name })
        assertEquals(setOf(Keys.MEDIA_DELIVERY_SESSION_IDENTIFIER, Keys.QOS_MONITORING_RESULTS), events[0].payload.keys)

        // BACKGROUND_DATA_TRANSFER_OPPORTUNITY: the session, the point, the window start and end
        events.clear()
        s.onServiceAccessInformationUpdated(saiOf(bdtBinding), saiOf(PolicyTemplateBinding("sop-bdt", "pt-bdt", bdtWindows = arrayListOf(ended, later, current, BdtWindow(TimeWindow("2026-10-28T15:00:00Z", "2026-10-28T16:00:00Z"))))))
        assertEquals(listOf(SessionHandlerEvents.DynamicPolicy.BACKGROUND_DATA_TRANSFER_OPPORTUNITY), events.map { it.name })
        assertEquals(setOf(Keys.MEDIA_DELIVERY_SESSION_IDENTIFIER, Keys.SERVICE_OPERATION_POINT_REFERENCE, Keys.WINDOW_START, Keys.WINDOW_END), events[0].payload.keys)

        // POLICY_DEACTIVATED: the session and the point
        events.clear()
        assertTrue(s.deactivate())
        assertEquals(listOf(SessionHandlerEvents.DynamicPolicy.POLICY_DEACTIVATED), events.map { it.name })
        assertEquals(setOf(Keys.MEDIA_DELIVERY_SESSION_IDENTIFIER, Keys.SERVICE_OPERATION_POINT_REFERENCE), events[0].payload.keys)
        assertEquals("s1", events[0].payload[Keys.MEDIA_DELIVERY_SESSION_IDENTIFIER])
    }

    // Table 11.3.2-3 of TS 26.510 names the parameters of each error event; the events carry these and no other
    @Test
    fun case_8b8bcaf3864d_theErrorEventsCarryTheParametersOfTable11323AndNoOtherOnes() {
        val s = service(saiOf(plainBinding, bdtBinding))
        // ERROR_INVALID_SERVICE_OPERATION_POINT: the session and the reference that was not valid
        assertNull(s.activate("nope", null))
        assertEquals(listOf(SessionHandlerEvents.Error.ERROR_INVALID_SERVICE_OPERATION_POINT), events.map { it.name })
        assertEquals(mapOf<String, Any?>(Keys.MEDIA_DELIVERY_SESSION_IDENTIFIER to "s1", Keys.SERVICE_OPERATION_POINT_REFERENCE to "nope"), events[0].payload)

        // ERROR_UNAUTHORISED: the session and the point
        events.clear()
        af.answer("POST", base, MediaAfDouble.Response(403, """{"title":"no"}"""))
        assertNull(s.activate("sop-plain", null))
        assertEquals(listOf(SessionHandlerEvents.Error.ERROR_UNAUTHORISED), events.map { it.name })
        assertEquals(mapOf<String, Any?>(Keys.MEDIA_DELIVERY_SESSION_IDENTIFIER to "s1", Keys.SERVICE_OPERATION_POINT_REFERENCE to "sop-plain"), events[0].payload)

        // ERROR_BACKGROUND_DATA_TRANSFER: the session and the reason
        events.clear()
        af.answer("POST", base, MediaAfDouble.Response(500, """{"title":"x","detail":"the window is full"}"""))
        assertNull(s.activate("sop-bdt", 100L))
        assertEquals(listOf(SessionHandlerEvents.Error.ERROR_BACKGROUND_DATA_TRANSFER), events.map { it.name })
        assertEquals(mapOf<String, Any?>(Keys.MEDIA_DELIVERY_SESSION_IDENTIFIER to "s1", Keys.ERROR_REASON to "the window is full"), events[0].payload)
    }

    // ---- the request ----

    // Table 9.3.3.3-1: windows has at least one window, "Windows when Background Data Transfers are requested by the Media Session Handler"; the
    // estimate of the volume is that of the current time window, in both directions (totalVolume)
    @Test
    fun case_5be1c0901865_8df8ec0a0730_1c8e13d462b9_aBackgroundDataTransferPolicyAsksForTheOneWindowThatComesNextWithTheEstimatedVolume() {
        af.answer("POST", base, MediaAfDouble.Response(201, policyJson("pt-bdt", withWindow = true)))
        val s = service(saiOf(bdtBinding))
        assertNotNull(s.activate("sop-bdt", 123456L))
        val sent = JsonParser().parse(af.requests.single().body).asJsonObject["bdtSpecification"].asJsonObject
        // three windows are offered (one has ended, one is later): the one that has not ended and starts first is requested
        val windows = sent["windows"].asJsonArray
        assertEquals(1, windows.size())
        assertEquals("2026-10-28T10:00:00Z", windows[0].asJsonObject["timeWindow"].asJsonObject["startTime"].asString)
        assertEquals("2026-10-28T11:00:00Z", windows[0].asJsonObject["timeWindow"].asJsonObject["stopTime"].asString)
        val volume = sent["estimatedDataTransferVolume"].asJsonObject
        assertEquals(123456L, volume["totalVolume"].asLong)
        assertEquals(setOf("totalVolume"), volume.keySet())
        assertEquals(setOf("windows", "estimatedDataTransferVolume"), sent.keySet())

        // when no window is left, there is no request without a window: the activation is refused
        events.clear()
        val none = service(saiOf(PolicyTemplateBinding("sop-bdt", "pt-bdt", bdtWindows = arrayListOf(ended))))
        assertNull(none.activate("sop-bdt", 100L))
        assertEquals(1, af.requests.size)
        assertEquals(listOf(SessionHandlerEvents.Error.ERROR_BACKGROUND_DATA_TRANSFER), events.map { it.name })
    }

    // Table 9.3.1-1 (DynamicPolicy), 9.3.3.2-1 (ApplicationFlowBinding) and 9.3.3.3-1 (ClientBdtSpecification) of the Dynamic Policy API: the request holds the
    // members of the Dynamic Policy Instance that the invoker supplies (the media delivery session, the Policy Template, the application flow bindings with
    // their component reference, the QoS and the window) and none that the Media AF owns
    @Test
    fun case_0976f0f2036e_776f8ab8d581_a7adcab26e7d_a62d3754e254_1300c475ed98_9c39b45818c0_a6401910f47e_theRequestHoldsTheTemplateTheFlowsAndTheQosAndLeavesOutWhatTheMediaAfOwns() {
        af.answer("POST", base, MediaAfDouble.Response(201, policyJson("pt-qos", l4s = true, qosMonitoring = true)))
        val s = service(saiOf(qosBinding))
        assertNotNull(s.activate("sop-qos", null, "video", "6 Mbps", "1 Mbps"))
        val sent = JsonParser().parse(af.requests.single().body).asJsonObject
        assertEquals(setOf("sessionId", "policyTemplateId", "applicationFlowBindings"), sent.keySet())
        assertEquals("s1", sent["sessionId"].asString)
        assertEquals("pt-qos", sent["policyTemplateId"].asString)
        val flowBinding = sent["applicationFlowBindings"].asJsonArray.single().asJsonObject
        assertEquals(setOf("componentReference", "applicationFlowDescription", "qosSpecification"), flowBinding.keySet())
        assertEquals("video", flowBinding["componentReference"].asString)
        assertEquals("5_TUPLE", flowBinding["applicationFlowDescription"].asJsonObject["filterMethod"].asString)
        val qos = flowBinding["qosSpecification"].asJsonObject
        assertEquals("6 Mbps", qos["downlinkBitRates"].asJsonObject["maximumRequestedBitRate"].asString)
        assertEquals("1 Mbps", qos["uplinkBitRates"].asJsonObject["maximumRequestedBitRate"].asString)
        // the Policy Template prefers L4S and QoS monitoring and the Media Player is capable of both
        assertTrue(qos["l4SRequired"].asBoolean)
        assertTrue(qos["qoSMonitoringRequired"].asBoolean)

        // without a component of the application, the component reference (mandatory) is that of the Service Operation Point
        af.requests.clear()
        service(saiOf(qosBinding)).activate("sop-qos", null, null, "6 Mbps", "1 Mbps")
        val named = JsonParser().parse(af.requests.single().body).asJsonObject["applicationFlowBindings"].asJsonArray.single().asJsonObject
        assertEquals("sop-qos", named["componentReference"].asString)
    }

    // ---- the operations at the Media AF (clause 5.3.3) ----

    // Clause 9.3.2 and clauses 5.3.3.2, 5.3.3.4, 5.3.3.5: one of the serverAddresses of the dynamic policy invocation configuration (here the first),
    // under the Provisioning Session of the Service Access Information; a Dynamic Policy Instance is created, replaced and destroyed there
    @Test
    fun case_558573d2d204_ce08e291f6c5_82de56808fa6_5e9f8443c013_367089d6666a_61183d71bfca_e990a2b60414_fff564ecd382_a532df07b1e5_e0b65bddaf7e_c24a9833c05b_e9908d1be182_25351de3c4b4_thePolicyTemplateIsInstantiatedReplacedAndDestroyedAtTheFirstServerAddress() {
        af.answer("POST", base, MediaAfDouble.Response(201, policyJson("pt-plain"), headers = mapOf("ETag" to "\"v1\"")))
        af.answer("PUT", base + "d1", MediaAfDouble.Response(200, policyJson("pt-other"), headers = mapOf("ETag" to "\"v2\"")))
        af.answer("DELETE", base + "d1", MediaAfDouble.Response(204))
        val clientId = started(saiOf(plainBinding, otherBinding, servers = listOf(af.baseUrl, otherAf.baseUrl)))
        val s = controller.serviceOf(clientId, "s1")!!
        assertNotNull(s.activate("sop-plain", null, "c", "6 Mbps", "1 Mbps"))
        assertNotNull(s.activate("sop-other", null, "c", "6 Mbps", "1 Mbps"))
        assertTrue(s.deactivate())
        assertEquals(listOf("POST " + root, "PUT " + root + "d1", "DELETE " + root + "d1"), af.requests.map { it.method + " " + it.path })
        assertEquals(listOf(null, "\"v1\"", "\"v2\""), af.requests.map { it.ifMatch })
        assertTrue(otherAf.requests.isEmpty())
        assertEquals("Bearer t", af.requests[0].authorization)
        assertEquals("pt-plain", JsonParser().parse(af.requests[0].body).asJsonObject["policyTemplateId"].asString)
        assertEquals("pt-other", JsonParser().parse(af.requests[1].body).asJsonObject["policyTemplateId"].asString)
    }

    // Clause 9.3.2: "where the first three path elements shall be substituted by the Dynamic Policy invoker with one of the URLs selected from the
    // dynamicPolicyInvocationConfiguration.serverAddresses array of the ServiceAccessInformation resource (see clause 9.2.3.1) and the fifth path element
    // shall be substituted with the value of the relevant Provisioning Session identifier obtained from the same resource." The address is an opaque base
    // URL up to and including the apiVersion (clause 9.2.3.1), here one with a deployment prefix in the apiRoot and no trailing slash, the other without
    // a prefix. The text does not say which of the addresses is taken (any one of them), so the test reads the one that the requests reached; all the
    // requests of the session reach the same one. The Provisioning Session identifier is that of the Service Access Information (psX) and not another
    // identifier of the session (the media delivery session s1, the Dynamic Policy Instance d1), and the fourth and the sixth path elements are
    // provisioning-sessions and dynamic-policies.
    @Test
    fun case_502c40448743_theRequestUrlIsOneOfTheServerAddressesFollowedByTheProvisioningSessionOfTheSameServiceAccessInformation() {
        val prefixed = "${af.apiRoot}/deployment-x/3gpp-maf-session-handling/v1"
        val bases = mapOf(af to "/deployment-x/3gpp-maf-session-handling/v1/", otherAf to "/3gpp-maf-session-handling/v1/")
        bases.forEach { (double, path) ->
            val policies = path + "provisioning-sessions/psX/dynamic-policies/"
            double.answerPath("POST", policies, MediaAfDouble.Response(201, policyJson("pt-plain"), headers = mapOf("ETag" to "\"v1\"")))
            double.answerPath("PUT", policies + "d1", MediaAfDouble.Response(200, policyJson("pt-other"), headers = mapOf("ETag" to "\"v2\"")))
            double.answerPath("DELETE", policies + "d1", MediaAfDouble.Response(204))
        }
        val access = ServiceAccessInformation(
            "psX", null, null, null, null,
            dynamicPolicyInvocationConfiguration = DynamicPolicyInvocationConfiguration(arrayListOf(prefixed, otherAf.baseUrl), arrayListOf(plainBinding, otherBinding), arrayListOf("5_TUPLE"))
        )
        val clientId = started(access)
        val s = controller.serviceOf(clientId, "s1")!!
        assertNotNull(s.activate("sop-plain", null, "c", "6 Mbps", "1 Mbps"))
        assertNotNull(s.activate("sop-other", null, "c", "6 Mbps", "1 Mbps"))
        assertTrue(s.deactivate())
        val reached = bases.filter { it.key.requests.isNotEmpty() }
        assertEquals(1, reached.size)
        val used = reached.entries.single()
        val policies = used.value + "provisioning-sessions/psX/dynamic-policies/"
        assertEquals(listOf("POST " + policies, "PUT " + policies + "d1", "DELETE " + policies + "d1"), used.key.requests.map { it.method + " " + it.path })
    }

    // Clause 5.3.3.2 and clause 11.3.1.2: the bounds of the Policy Template are not in the Service Access Information, so a target QoS outside them is
    // refused by the Media AF when the Dynamic Policy is requested; that is a failure of the activation with the reason of the Media AF, and not the
    // reference of the Service Operation Point being invalid
    @Test
    fun case_7e1821ead8ef_aTargetQosThatTheMediaAfRefusesIsAFailureOfTheActivationWithItsReason() {
        af.answer("POST", base, MediaAfDouble.Response(400, """{"title":"Bad request","detail":"the target QoS is outside the bounds","invalidParams":[{"param":"applicationFlowBindings[0].qosSpecification","reason":"above the maximum"}]}"""))
        val s = service(saiOf(plainBinding))
        assertNull(s.activate("sop-plain", null, null, "900 Gbps", "1 Mbps"))
        // the request was made for the Policy Template of the point with the target QoS
        val sent = JsonParser().parse(af.requests.single().body).asJsonObject
        assertEquals("pt-plain", sent["policyTemplateId"].asString)
        assertEquals("900 Gbps", sent["applicationFlowBindings"].asJsonArray[0].asJsonObject["qosSpecification"].asJsonObject["downlinkBitRates"].asJsonObject["maximumRequestedBitRate"].asString)
        assertEquals("the target QoS is outside the bounds", s.lastFailure)
        val reply = s.activationReply("sop-plain", null)
        assertEquals(false, reply[Keys.SUCCEEDED])
        assertEquals("the target QoS is outside the bounds", reply[Keys.ERROR_REASON])
        assertTrue(events.isEmpty())
        assertNull(s.status())
    }

    // ---- the messages of the application at M6 and of the Media Access Function at M11 ----

    // Clause 11.3.1: the Service Operation Points of the media delivery session are the policy template bindings of the Service Access Information, and a
    // Dynamic Policy is only instantiated for one of them
    @Test
    fun case_744e3da7567f_3797dad15619_theBindingsAreTheServiceOperationPointsAndAnActivationForAnotherReferenceIsRefused() {
        started(saiOf(plainBinding, bdtBinding))
        controller.handleGetServiceOperationPoints(message(SessionHandlerMessageTypes.GET_SERVICE_OPERATION_POINTS, 0, Keys.MEDIA_DELIVERY_SESSION_IDENTIFIER to "s1"))
        verify { outgoing.sendMessage(SessionHandlerMessageTypes.GET_SERVICE_OPERATION_POINTS_REPLY, any(), replyTo) }
        assertEquals(true, recorder.values[Keys.SUCCEEDED])
        assertEquals(listOf("sop-plain", "sop-bdt"), (recorder.values[Keys.SERVICE_OPERATION_POINTS] as List<*>).map { (it as PolicyTemplateBinding).externalReference })
        assertEquals(listOf("pt-plain", "pt-bdt"), (recorder.values[Keys.SERVICE_OPERATION_POINTS] as List<*>).map { (it as PolicyTemplateBinding).policyTemplateId })

        recorder.clear()
        controller.handleActivatePolicy(message(SessionHandlerMessageTypes.ACTIVATE_POLICY, 0, Keys.MEDIA_DELIVERY_SESSION_IDENTIFIER to "s1", Keys.SERVICE_OPERATION_POINT_REFERENCE to "pt-plain"))
        verify(timeout = 5000) { outgoing.sendMessage(SessionHandlerMessageTypes.ACTIVATE_POLICY_REPLY, any(), replyTo) }
        // the identifier of the Policy Template is not the external reference of a Service Operation Point
        assertEquals(false, recorder.values[Keys.SUCCEEDED])
        verify { outgoing.sendNotification(SessionHandlerEvents.Error.ERROR_INVALID_SERVICE_OPERATION_POINT, any(), replyTo) }
        assertTrue(af.requests.isEmpty())
    }

    // Clause 11.3.1.2 and table 11.3.1.2-1: activatePolicy() names the Service Operation Point (the external reference) and, from the Media Access Function,
    // the target QoS; the estimated transfer volume is optional (required for a Background Data Transfer policy, at least 1 byte); the Media Session
    // Handler conveys the request to the Media AF and returns the outcome in the reply
    @Test
    fun case_c7f207666e6f_d730e21b469e_bb571f00afc5_dff22e31b39d_c1cc99c92f46_7ff12d1d4f06_activatePolicyConveysTheRequestToTheMediaAfAndReturnsItsOutcome() {
        af.answer("POST", base, MediaAfDouble.Response(201, policyJson("pt-plain", rate = "5 Mbps")))
        started(saiOf(plainBinding, liveBdtBinding))
        controller.handleActivatePolicy(
            message(
                SessionHandlerMessageTypes.ACTIVATE_POLICY, 0, Keys.MEDIA_DELIVERY_SESSION_IDENTIFIER to "s1", Keys.SERVICE_OPERATION_POINT_REFERENCE to "sop-plain",
                Keys.COMPONENT_REFERENCE to "video", Keys.TARGET_DOWNLINK_BIT_RATE to "6 Mbps", Keys.TARGET_UPLINK_BIT_RATE to "1 Mbps", Keys.ESTIMATED_TRANSFER_VOLUME to 777L
            )
        )
        verify(timeout = 5000) { outgoing.sendMessage(SessionHandlerMessageTypes.ACTIVATE_POLICY_REPLY, any(), replyTo) }
        val sent = JsonParser().parse(af.requests.single().body).asJsonObject
        assertEquals("pt-plain", sent["policyTemplateId"].asString)
        val flowBinding = sent["applicationFlowBindings"].asJsonArray.single().asJsonObject
        assertEquals("video", flowBinding["componentReference"].asString)
        // the target QoS of the Media Access Function is the QoS of the request
        assertEquals("6 Mbps", flowBinding["qosSpecification"].asJsonObject["downlinkBitRates"].asJsonObject["maximumRequestedBitRate"].asString)
        assertEquals("1 Mbps", flowBinding["qosSpecification"].asJsonObject["uplinkBitRates"].asJsonObject["maximumRequestedBitRate"].asString)
        // a volume for a Policy Template without Background Data Transfer windows is ignored
        assertFalse(sent.has("bdtSpecification"))
        // the reply carries what the Media AF returned (it granted 5 Mbps downlink), for the point
        assertEquals(true, recorder.values[Keys.SUCCEEDED])
        assertEquals("s1", recorder.values[Keys.MEDIA_DELIVERY_SESSION_IDENTIFIER])
        assertEquals("sop-plain", recorder.values[Keys.SERVICE_OPERATION_POINT_REFERENCE])
        assertEquals("5 Mbps", recorder.values[Keys.RECOMMENDED_DOWNLINK_BIT_RATE])
        assertEquals("1 Mbps", recorder.values[Keys.RECOMMENDED_UPLINK_BIT_RATE])

        // a Background Data Transfer policy takes the volume (a window is requested with it), and needs at least 1 byte
        recorder.clear()
        af.answer("PUT", base + "d1", MediaAfDouble.Response(200, policyJson("pt-bdt", withWindow = true)))
        controller.handleActivatePolicy(
            message(SessionHandlerMessageTypes.ACTIVATE_POLICY, 0, Keys.MEDIA_DELIVERY_SESSION_IDENTIFIER to "s1", Keys.SERVICE_OPERATION_POINT_REFERENCE to "sop-bdt", Keys.ESTIMATED_TRANSFER_VOLUME to 0L)
        )
        verify(timeout = 5000, exactly = 2) { outgoing.sendMessage(SessionHandlerMessageTypes.ACTIVATE_POLICY_REPLY, any(), replyTo) }
        assertEquals(false, recorder.values[Keys.SUCCEEDED])
        verify { outgoing.sendNotification(SessionHandlerEvents.Error.ERROR_BACKGROUND_DATA_TRANSFER, any(), replyTo) }
        assertEquals(1, af.requests.size)
        recorder.clear()
        controller.handleActivatePolicy(
            message(SessionHandlerMessageTypes.ACTIVATE_POLICY, 0, Keys.MEDIA_DELIVERY_SESSION_IDENTIFIER to "s1", Keys.SERVICE_OPERATION_POINT_REFERENCE to "sop-bdt", Keys.ESTIMATED_TRANSFER_VOLUME to 1L)
        )
        verify(timeout = 5000, exactly = 3) { outgoing.sendMessage(SessionHandlerMessageTypes.ACTIVATE_POLICY_REPLY, any(), replyTo) }
        assertEquals(true, recorder.values[Keys.SUCCEEDED])
        assertEquals(1L, JsonParser().parse(af.requests.last().body).asJsonObject["bdtSpecification"].asJsonObject["estimatedDataTransferVolume"].asJsonObject["totalVolume"].asLong)
    }

    // Clause 5.4.3: the Media Session Handler takes the notifications of changes to the Service Operation Point from the Media Access Function; the
    // messenger API has no separate subscription step, so a notification of any client is taken (each client has its own media delivery session)
    @Test
    fun case_e7da75f33079_aChangeOfTheOperationPointIsTakenFromEveryClient() {
        af.answer("POST", base, MediaAfDouble.Response(201, policyJson("pt-plain")))
        val first = started(saiOf(plainBinding), uid = 10101)
        // the flows of one Media Client do not overlap (clause 5.3.3.2), so the second client has another Media AS
        val second = started(saiOf(plainBinding), uid = 10202, domain = "media2.example")
        assertTrue(first != second)
        for (uid in listOf(10101, 10202)) {
            controller.handleOperationPointChanged(
                message(
                    SessionHandlerMessageTypes.OPERATION_POINT_CHANGED, uid, Keys.MEDIA_DELIVERY_SESSION_IDENTIFIER to "s1", Keys.SERVICE_OPERATION_POINT_REFERENCE to "sop-plain",
                    Keys.TARGET_DOWNLINK_BIT_RATE to "6 Mbps", Keys.TARGET_UPLINK_BIT_RATE to "1 Mbps"
                )
            )
        }
        val end = System.currentTimeMillis() + 5000
        while (af.requests.size < 2 && System.currentTimeMillis() < end) Thread.sleep(20)
        assertEquals(listOf("POST", "POST"), af.requests.map { it.method })
        assertNotNull(sessions[first]!!.dynamicPolicyService!!.status())
        assertNotNull(sessions[second]!!.dynamicPolicyService!!.status())
        assertEquals("sop-plain", sessions[first]!!.dynamicPolicyService!!.status()!!.serviceOperationPointReference)
    }

    // Clause 11.3.1.2 and clause 5.4.3: QOS_MONITORING_ENABLED follows the qoSMonitoringEnabled flag that the Media AF returned and QOS_MONITORING_RESULTS the
    // results that it notified, for a Media Player that declares no CAPABILITY_QOS as well (clause 4.9.3 has the Media Player subscribe if it can consume the
    // results). The messenger API has no separate subscription step: the events of a media delivery session go to the Messenger of the client that holds it
    // and to no other client, whatever the capabilities of its Media Player
    @Test
    fun case_437085d45d0b_1f978f1666c3_theQosMonitoringEventsGoToTheClientThatHoldsTheSessionWhateverItsCapabilitiesAndToNoOtherClient() {
        capabilities = emptySet()
        val holder = mockk<Messenger>(relaxed = true)
        val bystander = mockk<Messenger>(relaxed = true)
        af.answer("POST", base, MediaAfDouble.Response(201, policyJson("pt-plain", qosMonitoring = true)))
        val first = started(saiOf(plainBinding), uid = 10101)
        sessions[first]!!.messenger = holder
        val second = started(saiOf(plainBinding), uid = 10202, domain = "media2.example")
        sessions[second]!!.messenger = bystander

        controller.handleActivatePolicy(
            message(
                SessionHandlerMessageTypes.ACTIVATE_POLICY, 10101, Keys.MEDIA_DELIVERY_SESSION_IDENTIFIER to "s1", Keys.SERVICE_OPERATION_POINT_REFERENCE to "sop-plain",
                Keys.TARGET_DOWNLINK_BIT_RATE to "6 Mbps", Keys.TARGET_UPLINK_BIT_RATE to "1 Mbps"
            )
        )
        verify(timeout = 5000) { outgoing.sendNotification(SessionHandlerEvents.DynamicPolicy.QOS_MONITORING_ENABLED, any(), holder) }
        val withResults = Gson().fromJson(
            policyJson("pt-plain", qosMonitoring = true).replace("\"qosEnforcement\"", "\"qoSMonitoringResults\":{\"dlDelays\":[7]},\"qosEnforcement\""), DynamicPolicy::class.java
        )
        controller.handleNotification(first, withResults, DynamicPolicyService.REASON_QOS_MONITORING_RESULTS, null)
        verify(timeout = 5000) { outgoing.sendNotification(SessionHandlerEvents.DynamicPolicy.QOS_MONITORING_RESULTS, any(), holder) }
        // the other client, which holds another media delivery session, is sent none of it
        verify(exactly = 0) { outgoing.sendNotification(any(), any(), bystander) }
    }
}
