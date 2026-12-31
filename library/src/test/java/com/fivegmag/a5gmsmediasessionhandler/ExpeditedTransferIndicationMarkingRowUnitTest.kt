package com.fivegmag.a5gmsmediasessionhandler

import com.fivegmag.a5gmscommonlibrary.models.ServiceAccessInformation
import com.fivegmag.a5gmsmediasessionhandler.controller.ClientEvent
import com.fivegmag.a5gmsmediasessionhandler.controller.DynamicPolicyService
import com.fivegmag.a5gmsmediasessionhandler.controller.FlowEndpoints
import com.fivegmag.a5gmsmediasessionhandler.network.DynamicPolicyM5Client
import com.fivegmag.a5gmsmediasessionhandler.network.IDynamicPolicyApi
import com.google.gson.Gson
import com.google.gson.JsonParser
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.time.OffsetDateTime

/**
 * The property downlinkExpeditedTransferIndicationMarkingRequired of a Policy Template binding of the Service Access Information (the row 61938a9249af of the board is
 * the definition of the property in table 7.3.3.4-1 of the network media session handling specification: a boolean, cardinality 0..1, "Default value false if omitted").
 * What the Media Session Handler does with it is read from the Service Access Information as the Media AF writes it (the JSON of table 9.2.3.1-1) and then seen in the
 * request that goes to the Media AF at reference point M5. The marking of the downlink packets at reference point M4 is a duty of the Media AS, which this component
 * does not tell the Policy Template or the flows (clauses 4.5.6 and 4.5.7 of the Media Session Handling specification), so the row is judged partly and what is shown is the part that the
 * Media Session Handler has.
 */
class ExpeditedTransferIndicationMarkingRowUnitTest {
    private val af = MediaAfDouble()
    private val events = ArrayList<ClientEvent>()
    private val now = OffsetDateTime.parse("2026-10-28T10:30:00Z")
    private val dynamicPolicies = "provisioning-sessions/ps1/dynamic-policies/"
    private val endpoints = object : FlowEndpoints {
        override fun ueIpv4Address() = "10.0.0.2"
        override fun resolve(domainName: String) = if (domainName == "media.example") listOf("192.0.2.1") else emptyList()
    }

    /** The Service Access Information as the Media AF writes it: three Policy Template bindings, with the property true, omitted and false */
    private fun serviceAccessInformation(): ServiceAccessInformation = Gson().fromJson(
        """{"provisioningSessionId":"ps1","dynamicPolicyInvocationConfiguration":{"serverAddresses":["${af.baseUrl}"],"sdfMethods":["5_TUPLE"],"policyTemplateBindings":[
            {"externalReference":"sop-marked","policyTemplateId":"pt-marked","downlinkExpeditedTransferIndicationMarkingRequired":true},
            {"externalReference":"sop-omitted","policyTemplateId":"pt-omitted"},
            {"externalReference":"sop-false","policyTemplateId":"pt-false","downlinkExpeditedTransferIndicationMarkingRequired":false}]}}""",
        ServiceAccessInformation::class.java
    )

    private fun service(access: ServiceAccessInformation): DynamicPolicyService {
        val retrofit = Retrofit.Builder().baseUrl(af.baseUrl).addConverterFactory(GsonConverterFactory.create()).client(OkHttpClient()).build()
        val client = DynamicPolicyM5Client(retrofit.create(IDynamicPolicyApi::class.java), null)
        return DynamicPolicyService("s1", { access }, { client }, { endpoints }, { listOf("media.example") }, { now }, { events.add(it) }, playerCapabilities = { emptySet() })
    }

    @After
    fun stop() = af.close()

    private fun policyJson(template: String) = """{"dynamicPolicyId":"d1","provisioningSessionId":"ps1","sessionId":"s1","policyTemplateId":"$template",
        "applicationFlowBindings":[],"qosEnforcement":true,"l4SEnabled":false,"qoSMonitoringEnabled":false}"""

    /** The applicationFlowBindings of the request that the Media Session Handler sent when it activated the Service Operation Point */
    private fun bindingsSentFor(reference: String, template: String) = JsonParser().parse(run {
        af.requests.clear()
        af.answer("POST", dynamicPolicies, MediaAfDouble.Response(201, policyJson(template)))
        assertNotNull(service(serviceAccessInformation()).activate(reference, null, "video", "6 Mbps", "1 Mbps"))
        af.requests.single().body
    }).asJsonObject["applicationFlowBindings"].asJsonArray

    // Table 7.3.3.4-1: the property is a boolean of cardinality 0..1 whose default is false when it is omitted; the Media AF writes it in the policy template binding of the
    // Service Access Information (table 9.2.3.1-1). A binding that carries it true is read as such by the Media Session Handler, which then populates two
    // ApplicationFlowBinding objects in the Dynamic Policy request, one with downlinkExpeditedTransferIndication true and the other false (clause 5.3.3.2), whereas a binding
    // that omits the property, like one that carries it false, is read as false and the request has one ApplicationFlowBinding that carries no such indication
    @Test
    fun case_61938a9249af_theBindingPropertyIsReadFromTheServiceAccessInformationDefaultsToFalseAndAskedForPairsOfApplicationFlowBindingsOnlyWhenTrue() {
        val bindings = serviceAccessInformation().dynamicPolicyInvocationConfiguration!!.policyTemplateBindings
        assertEquals(listOf(true, false, false), bindings.map { it.downlinkExpeditedTransferIndicationMarkingRequired })

        val marked = bindingsSentFor("sop-marked", "pt-marked")
        assertEquals(2, marked.size())
        assertEquals(setOf(true, false), marked.map { it.asJsonObject["qosSpecification"].asJsonObject["downlinkExpeditedTransferIndication"].asBoolean }.toSet())

        for ((reference, template) in listOf("sop-omitted" to "pt-omitted", "sop-false" to "pt-false")) {
            val plain = bindingsSentFor(reference, template)
            assertEquals(reference, 1, plain.size())
            assertFalse(reference, plain[0].asJsonObject["qosSpecification"].asJsonObject.has("downlinkExpeditedTransferIndication"))
        }
    }
}
