package com.fivegmag.a5gmsmediasessionhandler

import android.os.Handler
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
import com.fivegmag.a5gmsmediasessionhandler.service.OutgoingMessageHandler
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Before
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.util.Properties

/**
 * The Media Session Handling APIs that the Media Session Handler uses at reference point M5 (clause 11.1 of the Media Session Handling specification, which points for each
 * API to clause 9 of the network media session handling specification: the Service Access Information API in clause 9.2, the Dynamic Policy API in clause 9.3, the
 * Network Assistance API in clause 9.4, the Metrics Reporting API in clause 9.5 and the Consumption Reporting API in clause 9.6). The Media AF at M5 is one double that
 * serves the Service Access Information, and the Service Access Information names another double for each of the other four APIs, so that each request is seen to go to
 * the server addresses of its own API and to nowhere else. The Service Access Information is retrieved by the real controller, and each of the other four APIs is then
 * created by the real controller of the Media Session Handler from that Service Access Information, as it is for a media delivery session; one call per API is made and the
 * method and the path of the request line are read from the double. The row of the board is 7cbe8da580cb; the half of its sentence that is about the 5GMS AS at
 * reference point M3 is a duty of the Media AS and is not tried here.
 */
class MediaSessionHandlingApisRowUnitTest {
    private val af = MediaAfDouble()
    private val consumptionAf = MediaAfDouble()
    private val metricsAf = MediaAfDouble()
    private val policyAf = MediaAfDouble()
    private val assistanceAf = MediaAfDouble()
    private val sessions = HashMap<Int, ClientSessionData>()
    private val outgoing: OutgoingMessageHandler = mockk(relaxed = true)
    private val builder get() = Retrofit.Builder().addConverterFactory(GsonConverterFactory.create()).client(OkHttpClient())
    private val serviceAccessInformation = ServiceAccessInformationController(sessions, builder)
    private val root = "/3gpp-maf-session-handling/v1/"
    private val provisioningSession = "provisioning-sessions/ps-7/"

    @Before
    fun retrieveTheServiceAccessInformation() {
        sessions[1] = ClientSessionData(Messenger(null as Handler?), mediaDeliverySessionId = "mds-1")
        sessions[1]!!.accessToken = "t"
        serviceAccessInformation.initialize(Properties().apply { setProperty("defaultServiceAccessInformationTimerInterval", "3600") })
        serviceAccessInformation.setM5Endpoint(1, af.baseUrl)
        af.answer(
            "GET", "service-access-information/svc-ext", MediaAfDouble.Response(
                200,
                """{"provisioningSessionId":"ps-7",
                    "clientConsumptionReportingConfiguration":{"serverAddresses":["${consumptionAf.baseUrl}","${consumptionAf.baseUrl}"],"samplePercentage":100},
                    "clientMetricsReportingConfigurations":[{"metricsReportingConfigurationId":"c1","serverAddresses":["${metricsAf.baseUrl}","${metricsAf.baseUrl}"],"samplingPeriod":1000,"metrics":[]}],
                    "dynamicPolicyInvocationConfiguration":{"serverAddresses":["${policyAf.baseUrl}"]},
                    "networkAssistanceConfiguration":{"serverAddresses":["${assistanceAf.baseUrl}"]}}"""
            )
        )
        runBlocking { serviceAccessInformation.updateServiceAccessInformation(ServiceListEntry("svc-ext", "service", null), 1) }
    }

    @After
    fun stop() {
        serviceAccessInformation.stopUpdateTimer(1)
        listOf(af, consumptionAf, metricsAf, policyAf, assistanceAf).forEach { it.close() }
    }

    private fun held(): ServiceAccessInformation = sessions[1]!!.serviceAccessInformationSessionData.serviceAccessInformation!!

    private fun lines(double: MediaAfDouble) = double.requests.map { it.method + " " + it.path }

    private fun waitForRequests(double: MediaAfDouble, count: Int) {
        val end = System.currentTimeMillis() + 10000
        while (double.requests.size < count && System.currentTimeMillis() < end) Thread.sleep(20)
        Thread.sleep(100)
    }

    /** What each of the doubles was asked for: the Media AF of M5 only the Service Access Information, the others only the requests that the test expects */
    private fun assertRequestLines(consumption: List<String> = emptyList(), metrics: List<String> = emptyList(), policy: List<String> = emptyList(), assistance: List<String> = emptyList()) {
        assertEquals(listOf("GET " + root + "service-access-information/svc-ext"), lines(af))
        assertEquals(consumption, lines(consumptionAf))
        assertEquals(metrics, lines(metricsAf))
        assertEquals(policy, lines(policyAf))
        assertEquals(assistance, lines(assistanceAf))
    }

    // Clause 9.2.2: the Service Access Information resource is retrieved with GET on service-access-information/{externalServiceId} under the base path of the API
    @Test
    fun case_7cbe8da580cb_theServiceAccessInformationIsRetrievedWithGetUnderTheExternalServiceIdentifier() {
        assertRequestLines()
        assertEquals("ps-7", held().provisioningSessionId)
    }

    // Clause 9.6.2: a consumption report is posted to provisioning-sessions/{provisioningSessionId}/consumption-reporting/ of one of the serverAddresses of the
    // clientConsumptionReportingConfiguration, with the Provisioning Session of the same Service Access Information
    @Test
    fun case_7cbe8da580cb_aConsumptionReportIsPostedToTheConsumptionReportingEndpointOfItsServerAddresses() {
        consumptionAf.answer("POST", provisioningSession + "consumption-reporting/", MediaAfDouble.Response(204))
        val controller = ConsumptionReportingController(sessions, builder, outgoing)
        controller.postConsumptionReport(1, """{"sessionId":"mds-1"}""")
        waitForRequests(consumptionAf, 1)
        controller.resetClientSession(1)
        assertRequestLines(consumption = listOf("POST " + root + provisioningSession + "consumption-reporting/"))
    }

    // Clause 9.5.2: a metrics report is posted to provisioning-sessions/{provisioningSessionId}/metrics-reporting/{metricsReportingConfigurationId} of one of the
    // serverAddresses of its client metrics reporting configuration; no API client of the configuration exists before the first report
    @Test
    fun case_7cbe8da580cb_aMetricsReportIsPostedToTheMetricsReportingEndpointOfItsConfigurationServerAddresses() {
        val configuration: ClientMetricsReportingConfiguration = held().clientMetricsReportingConfigurations!!.single()
        sessions[1]!!.qoeMetricsReportingSessionData["c1"] = QoeMetricsReportingSessionDataEntry()
        metricsAf.answer("POST", provisioningSession + "metrics-reporting/c1", MediaAfDouble.Response(204))
        val controller = QoeMetricsReportingController(sessions, builder, outgoing)
        controller.postMetricsReport(1, configuration, "<QoEReport/>")
        waitForRequests(metricsAf, 1)
        controller.resetClientSession(1)
        assertRequestLines(metrics = listOf("POST " + root + provisioningSession + "metrics-reporting/c1"))
    }

    // Clause 9.3.2: a Dynamic Policy is created with POST on provisioning-sessions/{provisioningSessionId}/dynamic-policies/ of one of the serverAddresses of the
    // dynamicPolicyInvocationConfiguration, with the Provisioning Session of the same Service Access Information
    @Test
    fun case_7cbe8da580cb_aDynamicPolicyIsCreatedAtTheDynamicPoliciesCollectionOfItsServerAddresses() {
        policyAf.answer("POST", provisioningSession + "dynamic-policies/", MediaAfDouble.Response(204))
        val client = DynamicPolicyController(sessions, builder, outgoing).clientFor(held(), sessions[1]!!, 1)
        assertNotNull(client)
        client!!.create(held().provisioningSessionId, DynamicPolicy("mds-1", "pt1", arrayListOf()))
        assertRequestLines(policy = listOf("POST " + root + provisioningSession + "dynamic-policies/"))
    }

    // Clause 9.4.2: a Network Assistance Session is fetched with GET on provisioning-sessions/{provisioningSessionId}/network-assistance-sessions/{naSessionId} of one of
    // the serverAddresses of the networkAssistanceConfiguration, with the Provisioning Session of the same Service Access Information
    @Test
    fun case_7cbe8da580cb_aNetworkAssistanceSessionIsFetchedAtTheNetworkAssistanceSessionsCollectionOfItsServerAddresses() {
        assistanceAf.answer("GET", provisioningSession + "network-assistance-sessions/n1", MediaAfDouble.Response(404))
        val controller = NetworkAssistanceController(sessions, builder, outgoing, DynamicPolicyController(sessions, builder, outgoing))
        val client = controller.clientFor(held(), sessions[1]!!, 1)
        assertNotNull(client)
        client!!.retrieve(held().provisioningSessionId, "n1")
        assertRequestLines(assistance = listOf("GET " + root + provisioningSession + "network-assistance-sessions/n1"))
    }
}
