package com.fivegmag.a5gmsmediasessionhandler

import com.fivegmag.a5gmscommonlibrary.models.DynamicPolicyInvocationConfiguration
import com.fivegmag.a5gmscommonlibrary.models.PolicyTemplateBinding
import com.fivegmag.a5gmscommonlibrary.models.ServiceAccessInformation
import com.fivegmag.a5gmsmediasessionhandler.controller.DynamicPolicyService
import com.fivegmag.a5gmsmediasessionhandler.controller.FlowEndpoints
import com.fivegmag.a5gmsmediasessionhandler.network.DynamicPolicyM5Client
import com.fivegmag.a5gmsmediasessionhandler.network.IDynamicPolicyApi
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.time.OffsetDateTime

/**
 * Case bb0726b26270 (card 40), the Media Session Handler's part: the service component that a Network Assistance Session cites when the request names
 * none is the one that the dynamic QoS policy in force is for, so the service exposes it (null when no policy is in force).
 */
class DynamicPolicyActiveComponentUnitTest {
    private val af = MediaAfDouble()
    private val sai = ServiceAccessInformation(
        "ps1", null, null, null, null,
        dynamicPolicyInvocationConfiguration = DynamicPolicyInvocationConfiguration(arrayListOf(af.baseUrl), arrayListOf(PolicyTemplateBinding("sop-qos", "pt-qos")), arrayListOf("5_TUPLE"))
    )
    private val endpoints = object : FlowEndpoints {
        override fun ueIpv4Address() = "10.0.0.2"
        override fun resolve(domainName: String) = listOf("192.0.2.1")
    }
    private val policy = """{"dynamicPolicyId":"d1","provisioningSessionId":"ps1","sessionId":"s1","policyTemplateId":"pt-qos",
        "applicationFlowBindings":[{"componentReference":"video","applicationFlowDescription":{"filterMethod":"5_TUPLE"}}],"qosEnforcement":true}"""

    private fun service(): DynamicPolicyService {
        val retrofit = Retrofit.Builder().baseUrl(af.baseUrl).addConverterFactory(GsonConverterFactory.create()).client(OkHttpClient()).build()
        val client = DynamicPolicyM5Client(retrofit.create(IDynamicPolicyApi::class.java), null)
        return DynamicPolicyService("s1", { sai }, { client }, { endpoints }, { listOf("media.example") }, { OffsetDateTime.parse("2026-10-28T10:30:00Z") }, {})
    }

    @After
    fun stop() = af.close()

    @Test
    fun case_bb0726b26270_theComponentOfThePolicyInForceIsExposed() {
        af.answer("POST", "provisioning-sessions/ps1/dynamic-policies/", MediaAfDouble.Response(201, policy))
        val service = service()
        assertNull(service.activeComponentReference)
        assertNotNull(service.activate("sop-qos", null))
        assertEquals("video", service.activeComponentReference)
    }
}
