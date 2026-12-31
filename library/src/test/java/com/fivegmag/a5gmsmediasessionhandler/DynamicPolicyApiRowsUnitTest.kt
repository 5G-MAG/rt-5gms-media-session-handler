package com.fivegmag.a5gmsmediasessionhandler

import android.os.Handler
import android.os.Messenger
import com.fivegmag.a5gmscommonlibrary.models.DynamicPolicy
import com.fivegmag.a5gmscommonlibrary.models.ServiceAccessInformation
import com.fivegmag.a5gmsmediasessionhandler.controller.DynamicPolicyController
import com.fivegmag.a5gmsmediasessionhandler.models.ClientSessionData
import com.fivegmag.a5gmsmediasessionhandler.service.OutgoingMessageHandler
import com.google.gson.Gson
import io.mockk.mockk
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory

/**
 * The Dynamic Policy API that the Media Session Handler invokes on the Media AF at reference point M5 (clause 9.3 of the network media session handling specification, to which
 * clause 11.5.1 of the Media Session Handling specification points). The Media AF is a double that records the request lines; the API client is the one that the real
 * Dynamic Policy controller creates from the Service Access Information, as it does for a media delivery session. The rows of the board are 48d2f9a2c06a (the API
 * invoked with RESTful operations on the Media AF at M5, clause 9.3.1) and 77890ff63afe (the API of clause 9, whose resource structure is clause 9.3.2). The direction of
 * the Provisioning Session plays no part in the client: it names a Provisioning Session identifier and nothing else, which the tests do not vary by direction.
 */
class DynamicPolicyApiRowsUnitTest {
    private val af = MediaAfDouble()
    private val second = MediaAfDouble()
    private val sessions = HashMap<Int, ClientSessionData>()
    private val outgoing: OutgoingMessageHandler = mockk(relaxed = true)
    private val builder get() = Retrofit.Builder().addConverterFactory(GsonConverterFactory.create()).client(OkHttpClient())
    private val root = "/3gpp-maf-session-handling/v1/"

    @Before
    fun aMediaDeliverySessionOfTheClient() {
        sessions[1] = ClientSessionData(Messenger(null as Handler?), mediaDeliverySessionId = "mds-1")
    }

    @After
    fun stop() {
        af.close()
        second.close()
    }

    /** The Service Access Information whose dynamicPolicyInvocationConfiguration names the server addresses (clause 9.2.3.1) of the Provisioning Session given */
    private fun sai(provisioningSession: String, vararg serverAddresses: String): ServiceAccessInformation = Gson().fromJson(
        """{"provisioningSessionId":"$provisioningSession","dynamicPolicyInvocationConfiguration":{"serverAddresses":[${serverAddresses.joinToString(",") { "\"$it\"" }}]}}""",
        ServiceAccessInformation::class.java
    )

    private fun policyJson(provisioningSession: String) =
        """{"dynamicPolicyId":"d1","provisioningSessionId":"$provisioningSession","sessionId":"mds-1","policyTemplateId":"pt-1","applicationFlowBindings":[],"qosEnforcement":true}"""

    private fun lines(double: MediaAfDouble) = double.requests.map { it.method + " " + it.path }

    // Clause 9.3.1: the Media Session Handler requests a policy and charging treatment by invoking RESTful operations on the Media AF at reference point M5. The four
    // operations that it uses, one after the other for one Dynamic Policy Instance resource, reach the Media AF as POST (create), GET (retrieve), PUT (replace) and DELETE
    // (destroy), and each carries the resource representation that the operation needs (the creation and the replacement a body, the retrieval and the destruction none)
    @Test
    fun case_48d2f9a2c06a_theMediaSessionHandlerCreatesRetrievesReplacesAndDestroysADynamicPolicyOnTheMediaAfWithPostGetPutAndDelete() {
        val dynamicPolicies = "provisioning-sessions/ps-7/dynamic-policies/"
        af.answer("POST", dynamicPolicies, MediaAfDouble.Response(201, policyJson("ps-7"), "${af.baseUrl}${dynamicPolicies}d1"))
        af.answer("GET", dynamicPolicies + "d1", MediaAfDouble.Response(200, policyJson("ps-7")))
        af.answer("PUT", dynamicPolicies + "d1", MediaAfDouble.Response(200, policyJson("ps-7")))
        af.answer("DELETE", dynamicPolicies + "d1", MediaAfDouble.Response(204))
        val client = DynamicPolicyController(sessions, builder, outgoing).clientFor(sai("ps-7", af.baseUrl), sessions[1]!!, 1)
        assertNotNull(client)

        val created = client!!.create("ps-7", DynamicPolicy("mds-1", "pt-1", arrayListOf()))
        assertEquals(201, created.code)
        assertEquals("d1", created.resource!!.dynamicPolicyId)
        assertTrue(client.retrieve("ps-7", "d1").isSuccess)
        assertEquals(200, client.replace("ps-7", "d1", DynamicPolicy("mds-1", "pt-2", arrayListOf())).code)
        assertTrue(client.destroy("ps-7", "d1").isSuccess)

        assertEquals(
            listOf(
                "POST ${root}${dynamicPolicies}", "GET ${root}${dynamicPolicies}d1",
                "PUT ${root}${dynamicPolicies}d1", "DELETE ${root}${dynamicPolicies}d1"
            ),
            lines(af)
        )
        assertTrue(af.requests[0].body.contains("\"policyTemplateId\":\"pt-1\""))
        assertTrue(af.requests[2].body.contains("\"policyTemplateId\":\"pt-2\""))
        assertEquals("", af.requests[1].body)
        assertEquals("", af.requests[3].body)
    }

    // Clause 9.3.2: the API is accessible under {apiRoot}/3gpp-maf-session-handling/{apiVersion}/provisioning-sessions/{provisioningSessionId}/dynamic-policies/, where "the
    // first three path elements shall be substituted by the Dynamic Policy invoker with one of the URLs selected from the dynamicPolicyInvocationConfiguration.serverAddresses
    // array of the ServiceAccessInformation resource" and the fifth with the Provisioning Session identifier "obtained from the same resource". The operations of table
    // 9.3.2-1 that the Media Session Handler uses are on the collection (POST) or on the sub-resource {dynamicPolicyId} (GET, PUT, DELETE); the Media Session Handler does not
    // use PATCH. Which of the server addresses is used is left to the invoker: the test only requires that all the requests go to one of them
    @Test
    fun case_77890ff63afe_everyRequestOfTheDynamicPolicyApiGoesToOneServerAddressOfTheServiceAccessInformationUnderItsProvisioningSessionAndTheDynamicPoliciesPath() {
        for (provisioningSession in listOf("ps-7", "ps-other")) {
            af.requests.clear()
            second.requests.clear()
            val dynamicPolicies = "provisioning-sessions/$provisioningSession/dynamic-policies/"
            for (server in listOf(af, second)) {
                server.answer("POST", dynamicPolicies, MediaAfDouble.Response(201, policyJson(provisioningSession)))
                server.answer("GET", dynamicPolicies + "d1", MediaAfDouble.Response(200, policyJson(provisioningSession)))
                server.answer("PUT", dynamicPolicies + "d1", MediaAfDouble.Response(200, policyJson(provisioningSession)))
                server.answer("DELETE", dynamicPolicies + "d1", MediaAfDouble.Response(204))
            }
            val client = DynamicPolicyController(sessions, builder, outgoing).clientFor(sai(provisioningSession, af.baseUrl, second.baseUrl), sessions[1]!!, 1)!!
            client.create(provisioningSession, DynamicPolicy("mds-1", "pt-1", arrayListOf()))
            client.retrieve(provisioningSession, "d1")
            client.replace(provisioningSession, "d1", DynamicPolicy("mds-1", "pt-1", arrayListOf()))
            client.destroy(provisioningSession, "d1")
            val used = listOf(af, second).filter { it.requests.isNotEmpty() }
            assertEquals("the requests of $provisioningSession went to more than one server address", 1, used.size)
            assertEquals(
                provisioningSession,
                listOf(
                    "POST ${root}${dynamicPolicies}", "GET ${root}${dynamicPolicies}d1",
                    "PUT ${root}${dynamicPolicies}d1", "DELETE ${root}${dynamicPolicies}d1"
                ),
                lines(used.single())
            )
        }
        // a Service Access Information that names no server address for the Dynamic Policy API gives the Media Session Handler no API to invoke
        assertEquals(null, DynamicPolicyController(sessions, builder, outgoing).clientFor(Gson().fromJson("""{"provisioningSessionId":"ps-7"}""", ServiceAccessInformation::class.java), sessions[1]!!, 1))
    }
}
