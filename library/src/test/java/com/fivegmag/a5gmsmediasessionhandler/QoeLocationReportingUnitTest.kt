package com.fivegmag.a5gmsmediasessionhandler

import android.os.Messenger
import com.fivegmag.a5gmscommonlibrary.models.ServiceAccessInformation
import com.fivegmag.a5gmsmediasessionhandler.controller.QoeMetricsReportingController
import com.fivegmag.a5gmsmediasessionhandler.models.ClientSessionData
import com.fivegmag.a5gmsmediasessionhandler.service.OutgoingMessageHandler
import com.google.gson.Gson
import io.mockk.mockk
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory

/**
 * ProjectTrackers issue 379, case 1d53ffba0d42: the locationReporting of the Service Access Information says whether the UE location is
 * populated in the QoE metrics reporting interactions. The Media Session Handler tells the Media Stream Handler, which writes the QoE reports.
 */
class QoeLocationReportingUnitTest {
    private val sessions = HashMap<Int, ClientSessionData>()
    private val outgoing: OutgoingMessageHandler = mockk(relaxed = true)
    private val retrofitBuilder = Retrofit.Builder().baseUrl("http://127.0.0.1:1/").addConverterFactory(GsonConverterFactory.create()).client(OkHttpClient())
    private val qoe = QoeMetricsReportingController(sessions, retrofitBuilder, outgoing)

    init {
        sessions[1] = ClientSessionData(Messenger(null as android.os.Handler?))
    }

    private fun sai(locationReporting: Boolean?): ServiceAccessInformation {
        val location = if (locationReporting == null) "" else "\"locationReporting\":$locationReporting,"
        return Gson().fromJson(
            "{\"provisioningSessionId\":\"ps1\",$location\"clientMetricsReportingConfigurations\":[" +
                "{\"metricsReportingConfigurationId\":\"c1\",\"serverAddresses\":[\"http://127.0.0.1:1/m5/\"],\"scheme\":\"urn:3GPP:ns:PSS:DASH:QM10\",\"samplingPeriod\":1000,\"metrics\":[],\"samplePercentage\":100}]}",
            ServiceAccessInformation::class.java
        )
    }

    @Test
    fun case_1d53ffba0d42_ba951f4fcc1c_theQoeMetricsRequestsOfThePlaybackRequestSayThatTheLocationIsReported() {
        assertEquals(listOf(true), qoe.getQoeMetricsRequests(1, sai(true), null).map { it.locationReporting })
    }

    @Test
    fun case_1d53ffba0d42_theQoeMetricsRequestsOfThePlaybackRequestSayThatTheLocationIsNotReportedWhenItIsFalseOrOmitted() {
        assertEquals(listOf(false), qoe.getQoeMetricsRequests(1, sai(false), null).map { it.locationReporting })
        assertEquals(listOf(false), qoe.getQoeMetricsRequests(1, sai(null), null).map { it.locationReporting })
    }

    @Test
    fun case_1d53ffba0d42_ba951f4fcc1c_theRequestForAReportSaysWhetherTheLocationIsReported() {
        val configuration = sai(true).clientMetricsReportingConfigurations!![0]
        assertEquals(true, qoe.metricsRequestOf(configuration, sai(true)).locationReporting)
        assertEquals(false, qoe.metricsRequestOf(configuration, sai(false)).locationReporting)
        assertEquals(false, qoe.metricsRequestOf(configuration, null).locationReporting)
    }

    @Test
    fun case_1d53ffba0d42_theRequestForAReportKeepsWhatItCarriedBefore() {
        val configuration = sai(true).clientMetricsReportingConfigurations!![0]
        val request = qoe.metricsRequestOf(configuration, sai(true))
        assertEquals("c1", request.metricsReportingConfigurationId)
        assertEquals("urn:3GPP:ns:PSS:DASH:QM10", request.scheme)
        assertEquals(1000L, request.samplingPeriod)
    }
}
