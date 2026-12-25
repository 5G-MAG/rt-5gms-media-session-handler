package com.fivegmag.a5gmsmediasessionhandler

import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerBundleKeys
import com.fivegmag.a5gmscommonlibrary.models.DynamicPolicyInvocationConfiguration
import com.fivegmag.a5gmscommonlibrary.models.MriTransferInfo
import com.fivegmag.a5gmscommonlibrary.models.PolicyTemplateBinding
import com.fivegmag.a5gmscommonlibrary.models.ProtocolDescription
import com.fivegmag.a5gmscommonlibrary.models.RtpHeaderExtInfo
import com.fivegmag.a5gmscommonlibrary.models.RtpPayloadInfo
import com.fivegmag.a5gmscommonlibrary.models.ServiceAccessInformation
import com.fivegmag.a5gmsmediasessionhandler.controller.DynamicPolicyController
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
 * TS 26.510 V19.2.0 clause 5.3.3.2: the Dynamic Policy invoker populates mediaTransportParameters in the application flows of the Dynamic Policy
 * Instance, whether the policy binding says that PDU Set marking is enabled or not. The Media Session Handler is the invoker at M5; the parameters
 * are the ones that the application gives to activatePolicy().
 */
class MediaTransportParametersUnitTest {
    private val af = MediaAfDouble()
    private val base = "provisioning-sessions/ps1/dynamic-policies/"
    private val response = """{"dynamicPolicyId":"d1","provisioningSessionId":"ps1","sessionId":"s1","policyTemplateId":"pt-qos",
        "applicationFlowBindings":[{"componentReference":"c","applicationFlowDescription":{"filterMethod":"5_TUPLE"}}],"qosEnforcement":true}"""

    private val endpoints = object : FlowEndpoints {
        override fun ueIpv4Address() = "10.0.0.2"
        override fun resolve(domainName: String) = listOf("192.0.2.1", "192.0.2.2")
    }

    private val payload = ProtocolDescription(
        transportProto = "RTP",
        rtpPayloadInfoList = arrayListOf(RtpPayloadInfo(arrayListOf(96), "H264"))
    )
    private val marking = ProtocolDescription(
        transportProto = "RTP",
        rtpHeaderExtInfo = RtpHeaderExtInfo("PDU_SET_MARKING", 5, false, true, true),
        addRtpHeaderExtInfo = arrayListOf(RtpHeaderExtInfo("EXPEDITED_TRANSFER_IND", 6)),
        rtpPayloadInfoList = arrayListOf(RtpPayloadInfo(arrayListOf(96, 97), "H265")),
        mriTransferInfo = MriTransferInfo("UDP_OPTION")
    )

    @After
    fun stop() = af.close()

    private fun service(pduSetMarking: Boolean): DynamicPolicyService {
        val sai = ServiceAccessInformation(
            "ps1", null, null, null, null,
            dynamicPolicyInvocationConfiguration = DynamicPolicyInvocationConfiguration(
                arrayListOf(af.baseUrl),
                arrayListOf(PolicyTemplateBinding("sop-qos", "pt-qos", pduSetMarking = pduSetMarking), PolicyTemplateBinding("sop-qos2", "pt-qos2", pduSetMarking = pduSetMarking)),
                arrayListOf("5_TUPLE")
            )
        )
        val retrofit = Retrofit.Builder().baseUrl(af.baseUrl).addConverterFactory(GsonConverterFactory.create()).client(OkHttpClient()).build()
        val client = DynamicPolicyM5Client(retrofit.create(IDynamicPolicyApi::class.java), null)
        af.answer("POST", base, MediaAfDouble.Response(201, response, "http://af/d1"))
        return DynamicPolicyService("s1", { sai }, { client }, { endpoints }, { listOf("media.example") }, { OffsetDateTime.now() }, {})
    }

    private fun sentFlows(index: Int = 0) =
        JsonParser().parse(af.requests[index].body).asJsonObject["applicationFlowBindings"].asJsonArray.map { it.asJsonObject["applicationFlowDescription"].asJsonObject }

    // "the pduSetMarking flag is set to false in Service Access Information but specific QoS handling based on PDU Sets is nevertheless desired": the RTP
    // payload information of the application is conveyed
    @Test
    fun case_86447c0d012f_thePayloadInformationIsConveyedWhenThePolicyBindingHasNoPduSetMarking() {
        val result = service(pduSetMarking = false).activate("sop-qos", null, mediaTransportParameters = payload)
        assertNotNull(result)
        val flows = sentFlows()
        assertEquals(2, flows.size)
        for (flow in flows) {
            val parameters = flow["mediaTransportParameters"].asJsonObject
            assertEquals("RTP", parameters["transportProto"].asString)
            assertEquals(96, parameters["rtpPayloadInfoList"].asJsonArray[0].asJsonObject["rtpPayloadTypeList"].asJsonArray[0].asInt)
            assertEquals("H264", parameters["rtpPayloadInfoList"].asJsonArray[0].asJsonObject["rtpPayloadFormat"].asString)
            assertTrue(!parameters.has("rtpHeaderExtInfo"))
        }
    }

    // "the pduSetMarking flag is set to true": the parameters to label the PDUs of one PDU Set are conveyed on every application flow
    @Test
    fun case_c275ce8dcf46_theMarkingParametersAreConveyedOnEveryFlowWhenThePolicyBindingHasPduSetMarking() {
        assertNotNull(service(pduSetMarking = true).activate("sop-qos", null, mediaTransportParameters = marking))
        val flows = sentFlows()
        assertEquals(2, flows.size)
        for (flow in flows) {
            val parameters = flow["mediaTransportParameters"].asJsonObject
            val header = parameters["rtpHeaderExtInfo"].asJsonObject
            assertEquals("PDU_SET_MARKING", header["rtpHeaderExtType"].asString)
            assertEquals(5, header["rtpHeaderExtId"].asInt)
            assertTrue(header["pduSetSizeActive"].asBoolean && header["pduSetPduCountActive"].asBoolean)
            assertEquals("EXPEDITED_TRANSFER_IND", parameters["addRtpHeaderExtInfo"].asJsonArray[0].asJsonObject["rtpHeaderExtType"].asString)
        }
    }

    // the same parameters serve the Media AS at M4 (downlink); the Media Session Handler conveys them as the application gave them
    @Test
    fun case_2d13ece985f4_theParametersAreConveyedAsTheApplicationGaveThem() {
        assertNotNull(service(pduSetMarking = true).activate("sop-qos", null, mediaTransportParameters = marking))
        val sent = sentFlows()[0]["mediaTransportParameters"].asJsonObject
        assertEquals(com.google.gson.Gson().toJsonTree(marking), sent)
    }

    // without parameters nothing changes: the flows have no mediaTransportParameters
    @Test
    fun case_c275ce8dcf46_withoutParametersTheFlowsHaveNone() {
        assertNotNull(service(pduSetMarking = false).activate("sop-qos", null))
        for (flow in sentFlows()) assertTrue(!flow.has("mediaTransportParameters"))
    }

    // the policy that replaces the one in force at a change of the Service Operation Point (clause 5.4.3) carries the parameters of the one it replaces
    @Test
    fun case_c275ce8dcf46_aReplacementForAnotherServiceOperationPointKeepsTheParameters() {
        val s = service(pduSetMarking = true)
        assertNotNull(s.activate("sop-qos", null, mediaTransportParameters = marking))
        af.answer("PUT", base + "d1", MediaAfDouble.Response(200, response))
        assertNotNull(s.onOperationPointChanged("sop-qos2", "6 Mbps", "1 Mbps"))
        assertEquals(listOf("POST", "PUT"), af.requests.map { it.method })
        assertEquals(com.google.gson.Gson().toJsonTree(marking), sentFlows(1)[0]["mediaTransportParameters"].asJsonObject)
    }

    @Test
    fun case_c275ce8dcf46_theMessageCarriesTheParametersToTheService() {
        assertEquals(marking, DynamicPolicyController.mediaTransportParametersOf(requestBundle(SessionHandlerBundleKeys.MEDIA_TRANSPORT_PARAMETERS to marking)))
        assertNull(DynamicPolicyController.mediaTransportParametersOf(requestBundle()))
    }
}
