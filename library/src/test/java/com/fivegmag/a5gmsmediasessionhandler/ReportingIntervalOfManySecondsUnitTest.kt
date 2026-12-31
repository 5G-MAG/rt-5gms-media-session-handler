package com.fivegmag.a5gmsmediasessionhandler

import android.os.Handler
import android.os.Messenger
import com.fivegmag.a5gmscommonlibrary.helpers.PlayerStates
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerMessageTypes
import com.fivegmag.a5gmscommonlibrary.models.ServiceAccessInformation
import com.fivegmag.a5gmsmediasessionhandler.controller.ConsumptionReportingController
import com.fivegmag.a5gmsmediasessionhandler.controller.QoeMetricsReportingController
import com.fivegmag.a5gmsmediasessionhandler.models.ClientSessionData
import com.fivegmag.a5gmsmediasessionhandler.models.GeneralSessionStatus
import com.fivegmag.a5gmsmediasessionhandler.service.OutgoingMessageHandler
import com.google.gson.Gson
import io.mockk.mockk
import io.mockk.verify
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertNotNull
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory

/**
 * The reportingInterval of the consumption and of the metrics reporting configuration is a number of seconds (DurationSec, an unsigned integer in units of
 * seconds, which shall be greater than zero), so the time between two reports is never shorter than the value says. The consumption value is an Int: 4294968
 * seconds (about 50 days) times 1000 does not fit in 32 bits and wraps to 704 milliseconds, with which a consumption report would be requested from the Media
 * Player about every second. The metrics value is a Long and is the control.
 */
class ReportingIntervalOfManySecondsUnitTest {
    private val sessions = HashMap<Int, ClientSessionData>()
    private val outgoing: OutgoingMessageHandler = mockk(relaxed = true)
    private val retrofitBuilder = Retrofit.Builder().baseUrl("http://127.0.0.1:1/").addConverterFactory(GsonConverterFactory.create()).client(OkHttpClient())
    private val consumption = ConsumptionReportingController(sessions, retrofitBuilder, outgoing)
    private val qoe = QoeMetricsReportingController(sessions, retrofitBuilder, outgoing)
    private val manySeconds = 4294968

    private fun session(sai: ServiceAccessInformation) {
        sessions[1] = ClientSessionData(Messenger(null as Handler?)).also {
            it.initializedSession = true
            it.playbackState = PlayerStates.PLAYING
            it.generalStatus = GeneralSessionStatus.after("service", null, true)
            it.serviceAccessInformationSessionData.serviceAccessInformation = sai
        }
    }

    @After
    fun stop() {
        consumption.stopReportingTimer(1)
        qoe.stopReportingTimer(1)
        consumption.resetClientSession(1)
        qoe.resetClientSession(1)
    }

    // The consumption reporting interval timer of an interval of 4294968 s is armed for that long, not for 704 ms
    @Test
    fun aConsumptionReportingIntervalOfManySecondsIsNotShorterThanItsValue() {
        session(
            Gson().fromJson(
                "{\"provisioningSessionId\":\"ps1\",\"clientConsumptionReportingConfiguration\":{\"serverAddresses\":[\"http://127.0.0.1:1/m5/\"],\"samplePercentage\":100," +
                    "\"accessReporting\":false,\"reportingInterval\":$manySeconds}}",
                ServiceAccessInformation::class.java
            )
        )
        consumption.initializeReportingTimer(1, null)
        // the timer is armed (the interval is positive) ...
        assertNotNull(sessions[1]!!.consumptionReportingSessionData.reportingTimer)
        Thread.sleep(2500)
        // ... and the Media Player is asked for no report within the first seconds
        verify(exactly = 0) { outgoing.sendMessage(SessionHandlerMessageTypes.GET_CONSUMPTION_REPORT, any(), any()) }
    }

    // The control: the metrics reporting interval is a 64 bit number and is not shortened
    @Test
    fun aMetricsReportingIntervalOfManySecondsIsNotShorterThanItsValue() {
        val sai: ServiceAccessInformation = Gson().fromJson(
            "{\"provisioningSessionId\":\"ps1\",\"clientMetricsReportingConfigurations\":[{\"metricsReportingConfigurationId\":\"c1\",\"serverAddresses\":[\"http://127.0.0.1:1/m5/\"]," +
                "\"scheme\":\"urn:3GPP:ns:PSS:DASH:QM10\",\"samplingPeriod\":1000,\"metrics\":[],\"samplePercentage\":100,\"reportingInterval\":$manySeconds}]}",
            ServiceAccessInformation::class.java
        )
        session(sai)
        qoe.initializeReporting(1, sai, null)
        qoe.initializeReportingTimer(1, null)
        assertNotNull(sessions[1]!!.qoeMetricsReportingSessionData["c1"]!!.reportingTimer)
        Thread.sleep(2500)
        verify(exactly = 0) { outgoing.sendMessage(SessionHandlerMessageTypes.GET_QOE_METRICS_REPORT, any(), any()) }
    }
}
