package com.fivegmag.a5gmsmediasessionhandler

import com.fivegmag.a5gmscommonlibrary.helpers.MediaPlayerCapabilities
import com.fivegmag.a5gmscommonlibrary.models.ApplicationFlowDescription
import com.fivegmag.a5gmscommonlibrary.models.DynamicPolicyInvocationConfiguration
import com.fivegmag.a5gmscommonlibrary.models.PolicyTemplateBinding
import com.fivegmag.a5gmscommonlibrary.models.ServiceAccessInformation
import com.fivegmag.a5gmsmediasessionhandler.controller.DynamicPolicyService
import com.fivegmag.a5gmsmediasessionhandler.controller.FlowEndpoints
import com.fivegmag.a5gmsmediasessionhandler.network.DynamicPolicyM5Client
import com.fivegmag.a5gmsmediasessionhandler.network.IDynamicPolicyApi
import com.google.gson.JsonParser
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.time.OffsetDateTime

/**
 * The application flows of a Dynamic Policy Instance that are described by domain name (the Media AS domain names of the media delivery session, clause
 * 5.3.3.2 of TS 26.510 V19.2.0): one flow for each domain name, and a Media Client does not cite the same domain name in two Dynamic Policy Instances at the same
 * time (domain names compare without regard to case, RFC 4343).
 */
class DynamicPolicyDomainNameRowsUnitTest {
    private val af = MediaAfDouble()
    private val base = "provisioning-sessions/ps1/dynamic-policies/"
    private val sai = ServiceAccessInformation(
        "ps1", null, null, null, null,
        dynamicPolicyInvocationConfiguration = DynamicPolicyInvocationConfiguration(arrayListOf(af.baseUrl), arrayListOf(PolicyTemplateBinding("sop-1", "pt-1")), arrayListOf("DOMAIN_NAME"))
    )
    private val endpoints = object : FlowEndpoints {
        override fun ueIpv4Address(): String? = null
        override fun resolve(domainName: String): List<String> = emptyList()
    }
    private val policy = """{"dynamicPolicyId":"d1","provisioningSessionId":"ps1","sessionId":"s","policyTemplateId":"pt-1","applicationFlowBindings":[],"qosEnforcement":true}"""

    private fun service(sessionId: String, domains: List<String>, flowsOfOtherSessions: () -> List<ApplicationFlowDescription> = { emptyList() }): DynamicPolicyService {
        val retrofit = Retrofit.Builder().baseUrl(af.baseUrl).addConverterFactory(GsonConverterFactory.create()).client(OkHttpClient()).build()
        val client = DynamicPolicyM5Client(retrofit.create(IDynamicPolicyApi::class.java), null)
        return DynamicPolicyService(sessionId, { sai }, { client }, { endpoints }, { domains }, { OffsetDateTime.now() }, {}, playerCapabilities = { setOf(MediaPlayerCapabilities.CAPABILITY_QOS) }, flowsOfOtherSessions = flowsOfOtherSessions)
    }

    @After
    fun stop() = af.close()

    // Clause 5.3.3.2: "A Media Client shall not attempt to instantiate more than one Dynamic Policy Instance at the same time that cites the same domainName"
    @Test
    fun case_bb81457f14e9_aDomainNameThatAnotherSessionOfTheClientHasAPolicyForIsNotInstantiatedAgainWhateverItsCase() {
        af.answer("POST", base, MediaAfDouble.Response(201, policy))
        val first = service("s1", listOf("Media.Example"))
        assertNotNull(first.activate("sop-1", null))
        val second = service("s2", listOf("media.EXAMPLE")) { first.flowsInForce }
        assertNull(second.activate("sop-1", null))
        assertEquals(1, af.requests.size)
        assertTrue(second.lastFailure!!.contains("same application flow"))
        // another domain name is another flow
        val third = service("s3", listOf("other.example")) { first.flowsInForce }
        assertNotNull(third.activate("sop-1", null))
        assertEquals(2, af.requests.size)
    }

    // The request describes one application flow for each domain name of the media delivery session
    @Test
    fun case_bb81457f14e9_252e7374b828_theRequestHasOneFlowForEachDomainName() {
        af.answer("POST", base, MediaAfDouble.Response(201, policy))
        assertNotNull(service("s1", listOf("a.example", "b.example", "a.example")).activate("sop-1", null))
        val bindings = JsonParser().parse(af.requests.single().body).asJsonObject["applicationFlowBindings"].asJsonArray.map { it.asJsonObject }
        assertEquals(listOf("a.example", "b.example"), bindings.map { it["applicationFlowDescription"].asJsonObject["domainName"].asString })
    }
}
