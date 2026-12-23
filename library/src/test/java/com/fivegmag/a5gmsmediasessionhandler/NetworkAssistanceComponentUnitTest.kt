package com.fivegmag.a5gmsmediasessionhandler

import com.fivegmag.a5gmscommonlibrary.models.NetworkAssistanceConfiguration
import com.fivegmag.a5gmscommonlibrary.models.ServiceAccessInformation
import com.fivegmag.a5gmsmediasessionhandler.controller.ClientEvent
import com.fivegmag.a5gmsmediasessionhandler.controller.FlowEndpoints
import com.fivegmag.a5gmsmediasessionhandler.controller.NetworkAssistanceService
import com.fivegmag.a5gmsmediasessionhandler.network.INetworkAssistanceApi
import com.fivegmag.a5gmsmediasessionhandler.network.NetworkAssistanceM5Client
import com.google.gson.JsonParser
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory

/**
 * Case bb0726b26270 (card 40), the Media Session Handler's part: the Media Stream Handler requests the initial bit rate recommendation when the
 * media delivery session starts and, unless the application names a service component, with an empty component reference (table 11.4.1.1-1).
 * A Network Assistance Session that cites the Policy Template of a dynamic QoS policy cites the service component as well (clause 11.4.1.1), so
 * with no component named it cites the one that the policy is for.
 */
class NetworkAssistanceComponentUnitTest {
    private val af = MediaAfDouble()
    private val base = "provisioning-sessions/ps1/network-assistance-sessions/"
    private val sai = ServiceAccessInformation("ps1", null, null, null, null, networkAssistanceConfiguration = NetworkAssistanceConfiguration(arrayListOf(af.baseUrl)))
    private val rates = """{"maximumRequestedBitRate":"8 Mbps","minimumDesiredBitRate":"4 Mbps","minimumRequestedBitRate":"4 Mbps"}"""
    private var template: String? = null
    private var componentOfPolicy: String? = null

    private val endpoints = object : FlowEndpoints {
        override fun ueIpv4Address() = "10.0.0.2"
        override fun resolve(domainName: String) = listOf("192.0.2.1")
    }

    private fun service(): NetworkAssistanceService {
        val retrofit = Retrofit.Builder().baseUrl(af.baseUrl).addConverterFactory(GsonConverterFactory.create()).client(OkHttpClient()).build()
        val client = NetworkAssistanceM5Client(retrofit.create(INetworkAssistanceApi::class.java), null)
        return NetworkAssistanceService(
            "s1", { sai }, { client }, { endpoints }, { listOf("media.example") }, { template }, { null }, { _: ClientEvent -> }, { null }, { emptyList() }, { componentOfPolicy }
        )
    }

    private fun requestAndReadTheCitedComponent(requested: String): String? {
        af.answer("POST", base, MediaAfDouble.Response(201, """{"naSessionId":"n1","provisioningSessionId":"ps1","sessionId":"s1","applicationFlowDescription":{"filterMethod":"5_TUPLE"}}"""))
        af.answer("GET", base + "n1/recommendation", MediaAfDouble.Response(200, """{"downlinkBitRates":$rates,"uplinkBitRates":$rates}"""))
        service().requestBitRateRecommendation(requested)
        val body = JsonParser().parse(af.requests.first { it.method == "POST" }.body).asJsonObject
        return body.get("componentReference")?.asString
    }

    @After
    fun stop() = af.close()

    @Test
    fun case_bb0726b26270_withNoComponentNamedTheSessionCitesTheComponentOfThePolicyInForce() {
        template = "tpl-1"
        componentOfPolicy = "video"
        assertEquals("video", requestAndReadTheCitedComponent(""))
    }

    @Test
    fun case_bb0726b26270_aComponentThatTheRequestNamesIsCitedAsItIs() {
        template = "tpl-1"
        componentOfPolicy = "video"
        assertEquals("audio", requestAndReadTheCitedComponent("audio"))
    }

    // no dynamic QoS policy in force: neither the template nor a component is cited
    @Test
    fun case_bb0726b26270_withoutAPolicyNoComponentIsCited() {
        componentOfPolicy = "video"
        assertNull(requestAndReadTheCitedComponent(""))
    }
}
