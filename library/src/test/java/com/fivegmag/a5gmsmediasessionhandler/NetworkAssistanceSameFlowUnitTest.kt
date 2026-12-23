package com.fivegmag.a5gmsmediasessionhandler

import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerEvents
import com.fivegmag.a5gmscommonlibrary.models.ApplicationFlowDescription
import com.fivegmag.a5gmscommonlibrary.models.NetworkAssistanceConfiguration
import com.fivegmag.a5gmscommonlibrary.models.ServiceAccessInformation
import com.fivegmag.a5gmsmediasessionhandler.controller.ClientEvent
import com.fivegmag.a5gmsmediasessionhandler.controller.DynamicPolicyRequests
import com.fivegmag.a5gmsmediasessionhandler.controller.FlowEndpoints
import com.fivegmag.a5gmsmediasessionhandler.controller.NetworkAssistanceService
import com.fivegmag.a5gmsmediasessionhandler.network.INetworkAssistanceApi
import com.fivegmag.a5gmsmediasessionhandler.network.NetworkAssistanceM5Client
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory

/**
 * Case 6ace024b513f (card 39): "A Media Session Handler shall not attempt to instantiate more than one Network Assistance Session at the same
 * time that cites the same packet filter" (clause 5.3.4.2). The Network Assistance Sessions of other media delivery sessions are the flows that
 * the service is given; the flow of its own session is visible to them.
 */
class NetworkAssistanceSameFlowUnitTest {
    private val af = MediaAfDouble()
    private val events = ArrayList<ClientEvent>()
    private val base = "provisioning-sessions/ps1/network-assistance-sessions/"
    private val sai = ServiceAccessInformation("ps1", null, null, null, null, networkAssistanceConfiguration = NetworkAssistanceConfiguration(arrayListOf(af.baseUrl)))
    private val rates = """{"maximumRequestedBitRate":"8 Mbps","minimumDesiredBitRate":"4 Mbps","minimumRequestedBitRate":"4 Mbps"}"""
    private val naJson = """{"naSessionId":"n1","provisioningSessionId":"ps1","sessionId":"s1","applicationFlowDescription":{"filterMethod":"5_TUPLE"}}"""
    private var otherFlows: List<ApplicationFlowDescription> = emptyList()

    private val endpoints = object : FlowEndpoints {
        override fun ueIpv4Address() = "10.0.0.2"
        override fun resolve(domainName: String) = listOf("192.0.2.1", "192.0.2.2")
    }

    private fun service(): NetworkAssistanceService {
        val retrofit = Retrofit.Builder().baseUrl(af.baseUrl).addConverterFactory(GsonConverterFactory.create()).client(OkHttpClient()).build()
        val client = NetworkAssistanceM5Client(retrofit.create(INetworkAssistanceApi::class.java), null)
        return NetworkAssistanceService(
            "s1", { sai }, { client }, { endpoints }, { listOf("media.example") }, { null }, { null }, { events.add(it) }, { null }, { otherFlows }
        )
    }

    private fun answerCreateAndRecommendation() {
        af.answer("POST", base, MediaAfDouble.Response(201, naJson))
        af.answer("GET", base + "n1/recommendation", MediaAfDouble.Response(200, """{"downlinkBitRates":$rates,"uplinkBitRates":$rates}"""))
        af.answer("DELETE", base + "n1", MediaAfDouble.Response(204))
    }

    @After
    fun stop() = af.close()

    @Test
    fun case6ace024b513f_aSessionOfAnotherMediaDeliverySessionWithTheSamePacketFilterBlocksTheCreation() {
        answerCreateAndRecommendation()
        otherFlows = DynamicPolicyRequests.flowDescriptions("10.0.0.2", listOf("192.0.2.1"))
        val s = service()
        assertNull(s.requestBitRateRecommendation("video"))
        assertEquals(emptyList<String>(), af.requests.map { it.method })
        assertEquals(listOf(SessionHandlerEvents.Error.ERROR_BIT_RATE_RECOMMENDATION), events.map { it.name })
        assertNotNull(s.lastFailure)
        assertNull(s.flowInForce)
    }

    @Test
    fun case6ace024b513f_theDeliveryBoostIsBlockedLikewise() {
        answerCreateAndRecommendation()
        otherFlows = DynamicPolicyRequests.flowDescriptions("10.0.0.2", listOf("192.0.2.1"))
        assertEquals(false, service().requestDeliveryBoost("video"))
        assertEquals(emptyList<String>(), af.requests.map { it.method })
        assertEquals(listOf(SessionHandlerEvents.Error.ERROR_DELIVERY_BOOST), events.map { it.name })
    }

    @Test
    fun case6ace024b513f_aSessionWithAnotherPacketFilterIsCreated() {
        answerCreateAndRecommendation()
        otherFlows = DynamicPolicyRequests.flowDescriptions("10.0.0.2", listOf("198.51.100.7"))
        assertNotNull(service().requestBitRateRecommendation("video"))
        assertEquals(listOf("POST", "GET"), af.requests.map { it.method })
    }

    @Test
    fun case6ace024b513f_theFlowOfTheSessionIsVisibleToTheOtherSessionsUntilItEnds() {
        answerCreateAndRecommendation()
        val s = service()
        assertNull(s.flowInForce)
        s.requestBitRateRecommendation("video")
        assertEquals("192.0.2.1", s.flowInForce!!.packetFilter!!.destinationAddress!!.ipv4Addr)
        s.release()
        assertNull(s.flowInForce)
    }
}
