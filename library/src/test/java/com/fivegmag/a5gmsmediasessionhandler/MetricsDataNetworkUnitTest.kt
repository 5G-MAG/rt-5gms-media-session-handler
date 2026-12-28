package com.fivegmag.a5gmsmediasessionhandler

import android.net.Network
import android.os.Messenger
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerEvents
import com.fivegmag.a5gmscommonlibrary.models.ServiceAccessInformation
import com.fivegmag.a5gmsmediasessionhandler.controller.QoeMetricsReportingController
import com.fivegmag.a5gmsmediasessionhandler.models.ClientSessionData
import com.fivegmag.a5gmsmediasessionhandler.models.GeneralSessionStatus
import com.fivegmag.a5gmsmediasessionhandler.service.OutgoingMessageHandler
import com.google.gson.Gson
import io.mockk.mockk
import io.mockk.verify
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory

/**
 * dataNetworkName of a metrics reporting configuration (table 8.7.3.1-1 of the Media Session Handling specification, clause 4.2 of the metrics): the Data Network that
 * shall be used when sending the metrics reports; without it the default Data Network is used. The controller builds the client of the reports at the start of the session.
 */
class MetricsDataNetworkUnitTest {
    private val sessions = HashMap<Int, ClientSessionData>()
    private val outgoing: OutgoingMessageHandler = mockk(relaxed = true)
    private val recorder = BundleRecorder()
    private val retrofitBuilder = Retrofit.Builder().baseUrl("http://127.0.0.1:1/").addConverterFactory(GsonConverterFactory.create()).client(OkHttpClient())
    private val qoe = QoeMetricsReportingController(sessions, retrofitBuilder, outgoing)
    private val asked = ArrayList<Network>()
    private val network: Network = mockk(relaxed = true)

    @Before
    fun start() {
        recorder.start()
        sessions[1] = ClientSessionData(Messenger(null as android.os.Handler?)).also {
            it.initializedSession = true
            it.generalStatus = GeneralSessionStatus.after("service", null, true)
        }
        qoe.retrofitBuilderForNetwork = { n -> asked.add(n); retrofitBuilder }
    }

    @After
    fun stop() {
        qoe.stopReportingTimer(1)
        recorder.stop()
    }

    private fun begin(dataNetwork: String?) {
        val configuration = "{\"metricsReportingConfigurationId\":\"m1\",\"serverAddresses\":[\"http://127.0.0.1:1/m5/\"],\"scheme\":\"urn:3GPP:ns:PSS:DASH:QM10\",\"samplingPeriod\":1000," +
            "\"reportingInterval\":60,${dataNetwork?.let { "\"dataNetworkName\":\"$it\"," } ?: ""}\"metrics\":[],\"samplePercentage\":100}"
        val sai = Gson().fromJson("{\"provisioningSessionId\":\"ps1\",\"clientMetricsReportingConfigurations\":[$configuration]}", ServiceAccessInformation::class.java)
        sessions[1]!!.serviceAccessInformationSessionData.serviceAccessInformation = sai
        qoe.initializeReporting(1, sai, null)
        qoe.initializeReportingTimer(1, 0)
    }

    private fun entry() = sessions[1]!!.qoeMetricsReportingSessionData["m1"]!!

    // Without a dataNetworkName the default Data Network is used: no network is asked for, and the reports have their client
    @Test
    fun case_e2ee2d34b421_aConfigurationWithoutDataNetworkNameIsReportedOverTheDefaultDataNetwork() {
        begin(null)
        assertEquals(emptyList<Network>(), asked)
        assertNotNull(entry().api)
        // the default Data Network can also be named
        begin("internet")
        assertEquals(emptyList<Network>(), asked)
        assertNotNull(entry().api)
    }

    // A named Data Network that the platform has a network for is the one that the client of the reports is built for
    @Test
    fun case_23e586cf69a7_aNamedDataNetworkIsTheOneThatTheReportsAreSentOver() {
        sessions[1]!!.dataNetworks["ims"] = network
        begin("IMS")
        assertEquals(listOf(network), asked)
        assertNotNull(entry().api)
    }

    // A named Data Network that cannot be selected, or that the platform has no network for, is not replaced by another one: the reports of the configuration are not
    // sent and the application is told with ERROR_METRICS_REPORTING
    @Test
    fun case_23e586cf69a7_aDataNetworkThatCannotBeUsedIsNotReplacedByAnotherAndTheReportsAreNotSent() {
        begin("private.mno.example")
        assertEquals(emptyList<Network>(), asked)
        assertNull(entry().api)
        verify(exactly = 1) { outgoing.sendNotification(SessionHandlerEvents.Error.ERROR_METRICS_REPORTING, any(), any()) }
        // a name with a capability for which the platform gave no network
        begin("ims")
        assertNull(entry().api)
        verify(exactly = 2) { outgoing.sendNotification(SessionHandlerEvents.Error.ERROR_METRICS_REPORTING, any(), any()) }
    }
}
