package com.fivegmag.a5gmsmediasessionhandler

import android.os.Messenger
import com.fivegmag.a5gmscommonlibrary.models.ClientMetricsReportingConfiguration
import com.fivegmag.a5gmscommonlibrary.models.DynamicPolicy
import com.fivegmag.a5gmscommonlibrary.models.ServiceAccessInformation
import com.fivegmag.a5gmscommonlibrary.models.ServiceListEntry
import com.fivegmag.a5gmsmediasessionhandler.controller.ConsumptionReportingController
import com.fivegmag.a5gmsmediasessionhandler.controller.DynamicPolicyController
import com.fivegmag.a5gmsmediasessionhandler.controller.NetworkAssistanceController
import com.fivegmag.a5gmsmediasessionhandler.controller.QoeMetricsReportingController
import com.fivegmag.a5gmsmediasessionhandler.controller.ServiceAccessInformationController
import com.fivegmag.a5gmsmediasessionhandler.models.ClientSessionData
import com.fivegmag.a5gmsmediasessionhandler.models.QoeMetricsReportingSessionDataEntry
import com.fivegmag.a5gmsmediasessionhandler.models.ServiceAccessInformationSessionData
import com.fivegmag.a5gmsmediasessionhandler.network.IMetricsReportingApi
import com.fivegmag.a5gmsmediasessionhandler.service.OutgoingMessageHandler
import com.google.gson.Gson
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.util.Properties

/**
 * ProjectTrackers issue 301, case 7ff1b32f48ff: "All interactions between the Media Session Handler and the 5GMS AF at reference point M5 shall cite
 * the relevant media delivery session identifier for logging and audit purposes." The identifier is conveyed in the HTTP header CMCD-Session with
 * the key sid (clause 6.2.3.6 of TS 26.512), in the requests that have no property of their own for it: the retrieval of the Service Access
 * Information and the others of the media delivery session.
 */
class SessionCitationUnitTest {
    private val af = MediaAfDouble()
    private val sessions = HashMap<Int, ClientSessionData>()
    private val outgoing: OutgoingMessageHandler = mockk(relaxed = true)
    private val builder get() = Retrofit.Builder().addConverterFactory(GsonConverterFactory.create()).client(OkHttpClient())
    private val sessionId = "270da3f1-4d4d-4e8e-9c72-d809cd73e97a"
    private val cited = "sid=\"$sessionId\""

    init {
        sessions[1] = ClientSessionData(Messenger(null as android.os.Handler?), mediaDeliverySessionId = sessionId)
        sessions[1]!!.accessToken = "t"
    }

    @After
    fun stop() = af.close()

    private fun sai(json: String): ServiceAccessInformation = Gson().fromJson(json, ServiceAccessInformation::class.java)

    @Test
    fun case_7ff1b32f48ff_theRetrievalOfTheServiceAccessInformationCitesTheMediaDeliverySession() {
        val controller = ServiceAccessInformationController(sessions, builder)
        controller.initialize(Properties().apply { setProperty("defaultServiceAccessInformationTimerInterval", "3600") })
        controller.setM5Endpoint(1, af.baseUrl)
        af.answer("GET", "service-access-information/ps1", MediaAfDouble.Response(200, """{"provisioningSessionId":"ps1"}"""))
        runBlocking { controller.updateServiceAccessInformation(ServiceListEntry("ps1", "service", null), 1) }
        controller.stopUpdateTimer(1)
        assertEquals(cited, af.requests.single { it.method == "GET" }.cmcdSession)
    }

    @Test
    fun case_7ff1b32f48ff_aConsumptionReportCitesTheMediaDeliverySession() {
        sessions[1]!!.serviceAccessInformationSessionData = ServiceAccessInformationSessionData(
            serviceAccessInformation = sai("""{"provisioningSessionId":"ps1","clientConsumptionReportingConfiguration":{"serverAddresses":["${af.baseUrl}","${af.baseUrl}"],"samplePercentage":100}}""")
        )
        af.answer("POST", "provisioning-sessions/ps1/consumption-reporting/", MediaAfDouble.Response(204))
        val controller = ConsumptionReportingController(sessions, builder, outgoing)
        controller.postConsumptionReport(1, """{"sessionId":"$sessionId"}""")
        waitForRequests(1)
        assertEquals(cited, af.requests.single { it.method == "POST" }.cmcdSession)
        controller.resetClientSession(1)
    }

    @Test
    fun case_7ff1b32f48ff_aMetricsReportCitesTheMediaDeliverySession() {
        val configuration = Gson().fromJson(
            """{"metricsReportingConfigurationId":"c1","serverAddresses":["${af.baseUrl}","${af.baseUrl}"],"samplingPeriod":1000,"metrics":[]}""",
            ClientMetricsReportingConfiguration::class.java
        )
        sessions[1]!!.serviceAccessInformationSessionData = ServiceAccessInformationSessionData(
            serviceAccessInformation = sai("""{"provisioningSessionId":"ps1","clientMetricsReportingConfigurations":[{"metricsReportingConfigurationId":"c1","serverAddresses":["${af.baseUrl}","${af.baseUrl}"],"samplingPeriod":1000,"metrics":[]}]}""")
        )
        sessions[1]!!.qoeMetricsReportingSessionData["c1"] = QoeMetricsReportingSessionDataEntry(
            api = Retrofit.Builder().baseUrl(af.baseUrl).build().create(IMetricsReportingApi::class.java)
        )
        af.answer("POST", "provisioning-sessions/ps1/metrics-reporting/c1", MediaAfDouble.Response(204))
        val controller = QoeMetricsReportingController(sessions, builder, outgoing)
        controller.postMetricsReport(1, configuration, "<QoEReport/>")
        waitForRequests(1)
        assertEquals(cited, af.requests.single { it.method == "POST" }.cmcdSession)
        controller.resetClientSession(1)
    }

    @Test
    fun case_7ff1b32f48ff_aDynamicPolicyRequestCitesTheMediaDeliverySession() {
        val saiWithPolicy = sai("""{"provisioningSessionId":"ps1","dynamicPolicyInvocationConfiguration":{"serverAddresses":["${af.baseUrl}"]}}""")
        af.answer("POST", "provisioning-sessions/ps1/dynamic-policies/", MediaAfDouble.Response(204))
        val client = DynamicPolicyController(sessions, builder, outgoing).clientFor(saiWithPolicy, sessions[1]!!, 1)
        assertNotNull(client)
        client!!.create("ps1", DynamicPolicy(sessionId, "pt1", arrayListOf()))
        assertEquals(cited, af.requests.single().cmcdSession)
    }

    @Test
    fun case_7ff1b32f48ff_aNetworkAssistanceRequestCitesTheMediaDeliverySession() {
        val saiWithAssistance = sai("""{"provisioningSessionId":"ps1","networkAssistanceConfiguration":{"serverAddresses":["${af.baseUrl}"]}}""")
        af.answer("GET", "provisioning-sessions/ps1/network-assistance-sessions/n1", MediaAfDouble.Response(404))
        val client = NetworkAssistanceController(sessions, builder, outgoing, DynamicPolicyController(sessions, builder, outgoing)).clientFor(saiWithAssistance, sessions[1]!!, 1)
        assertNotNull(client)
        client!!.retrieve("ps1", "n1")
        assertEquals(cited, af.requests.single().cmcdSession)
    }

    private fun waitForRequests(count: Int) {
        val end = System.currentTimeMillis() + 10000
        while (af.requests.size < count && System.currentTimeMillis() < end) Thread.sleep(20)
        Thread.sleep(100)
    }
}
