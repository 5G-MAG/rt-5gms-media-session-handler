package com.fivegmag.a5gmsmediasessionhandler

import android.os.Handler
import android.os.Messenger
import com.fivegmag.a5gmscommonlibrary.helpers.PlayerStates
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerMessageTypes
import com.fivegmag.a5gmscommonlibrary.models.ServiceAccessInformation
import com.fivegmag.a5gmscommonlibrary.qoeMetricsReporting.QoeMetricsRequest
import com.fivegmag.a5gmsmediasessionhandler.controller.QoeMetricsReportingController
import com.fivegmag.a5gmsmediasessionhandler.eventbus.ServiceAccessInformationUpdatedEvent
import com.fivegmag.a5gmsmediasessionhandler.models.ClientSessionData
import com.fivegmag.a5gmsmediasessionhandler.models.GeneralSessionStatus
import com.fivegmag.a5gmsmediasessionhandler.service.OutgoingMessageHandler
import com.google.gson.Gson
import io.mockk.every
import io.mockk.mockk
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Before
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.util.concurrent.atomic.AtomicInteger

/**
 * A periodic report is requested only while the window of reportingStartOffset and reportingDuration is open, for the configuration that is in force (clause 5.3.5.1
 * of TS 26.510: the decision is made again whenever the configuration changes). The timer that is running when the Media AF changes the configuration is not
 * armed again by the change; its next tick applies the configuration as it is then, not the one that it was armed with.
 */
class MetricsReportingWindowOfAChangedConfigurationUnitTest {
    private val sessions = HashMap<Int, ClientSessionData>()
    private val outgoing: OutgoingMessageHandler = mockk(relaxed = true)
    private val retrofitBuilder = Retrofit.Builder().baseUrl("http://127.0.0.1:1/").addConverterFactory(GsonConverterFactory.create()).client(OkHttpClient())
    private val qoe = QoeMetricsReportingController(sessions, retrofitBuilder, outgoing)
    private val recorder = BundleRecorder()
    private val requested = AtomicInteger()
    private val samplingPeriods = java.util.concurrent.CopyOnWriteArrayList<Long?>()

    private fun configuration(
        id: String, reportingInterval: Int?, reportingStartOffset: Int? = null, reportingDuration: Int? = null, samplingPeriod: Int = 1000, filtered: Boolean = false
    ): String {
        val interval = if (reportingInterval == null) "" else ",\"reportingInterval\":$reportingInterval"
        val offset = if (reportingStartOffset == null) "" else ",\"reportingStartOffset\":$reportingStartOffset"
        val duration = if (reportingDuration == null) "" else ",\"reportingDuration\":$reportingDuration"
        val location = if (filtered) ",\"locationFilter\":[{\"nwAreaInfo\":{\"ncgis\":[{\"plmnId\":{\"mcc\":\"001\",\"mnc\":\"01\"},\"nrCellId\":\"1\"}]}}]" else ""
        return "{\"metricsReportingConfigurationId\":\"$id\",\"serverAddresses\":[\"http://127.0.0.1:1/m5/\"],\"scheme\":\"urn:3GPP:ns:PSS:DASH:QM10\"," +
            "\"samplingPeriod\":$samplingPeriod,\"metrics\":[],\"samplePercentage\":100$interval$offset$duration$location}"
    }

    private fun sai(vararg configurations: String): ServiceAccessInformation =
        Gson().fromJson("{\"provisioningSessionId\":\"ps1\",\"clientMetricsReportingConfigurations\":[${configurations.joinToString(",")}]}", ServiceAccessInformation::class.java)

    /** The session is running and its reporting has started with the configurations of [first], as at the first READY of the Media Player */
    private fun started(first: ServiceAccessInformation, delay: Long? = null) {
        every { outgoing.sendMessage(any(), any(), any()) } answers {
            if (firstArg<Int>() == SessionHandlerMessageTypes.GET_QOE_METRICS_REPORT) {
                // the request that the controller has just put into the Bundle that it sends
                samplingPeriods.add((recorder.values["qoeMetricsRequest"] as QoeMetricsRequest?)?.samplingPeriod)
                requested.incrementAndGet()
            }
        }
        sessions[1] = ClientSessionData(Messenger(null as Handler?)).also {
            it.playbackState = PlayerStates.PLAYING
            it.generalStatus = GeneralSessionStatus.after("service", null, true)
            it.serviceAccessInformationSessionData.serviceAccessInformation = first
        }
        qoe.initializeReporting(1, first, null)
        sessions[1]!!.initializedSession = true
        qoe.initializeReportingTimer(1, delay)
    }

    private fun changed(previous: ServiceAccessInformation, updated: ServiceAccessInformation) {
        sessions[1]!!.serviceAccessInformationSessionData.serviceAccessInformation = updated
        qoe.handleServiceAccessInformationChanges(ServiceAccessInformationUpdatedEvent(1, previous, updated))
    }

    @Before
    fun begin() = recorder.start()

    @After
    fun stop() {
        qoe.stopReportingTimer(1)
        qoe.resetClientSession(1)
        recorder.stop()
    }

    private fun waitForRequests(count: Int, millis: Long = 8000) {
        val end = System.currentTimeMillis() + millis
        while (requested.get() < count && System.currentTimeMillis() < end) Thread.sleep(10)
    }

    // The configuration of a running timer changes to a window that is already over (duration 1 s, the session is a little more than 1 s old): the next ticks of the
    // timer apply the new window and request nothing more
    @Test
    fun aChangedWindowAppliesToTheTimerThatIsRunning() {
        val first = sai(configuration("c1", 1))
        started(first)
        waitForRequests(1)
        assertTrue("the timer did not request the report of its first interval", requested.get() >= 1)
        changed(first, sai(configuration("c1", 1, reportingStartOffset = 0, reportingDuration = 1)))
        val atTheChange = requested.get()
        Thread.sleep(2500)
        assertEquals("a report was requested after the new window had ended", atTheChange, requested.get())
    }

    // The configuration of a running timer changes in what is requested (the sampling period): the next tick requests the report of the configuration as it is now
    @Test
    fun theRequestOfTheTimerThatIsRunningIsThatOfTheChangedConfiguration() {
        val first = sai(configuration("c1", 1))
        started(first)
        waitForRequests(1)
        assertTrue("the timer did not request the report of its first interval", requested.get() >= 1)
        changed(first, sai(configuration("c1", 1, samplingPeriod = 2000)))
        val atTheChange = requested.get()
        waitForRequests(atTheChange + 1)
        assertTrue("the timer did not go on", requested.get() > atTheChange)
        assertEquals("the request is that of the configuration before the change", 2000L, samplingPeriods[atTheChange])
    }

    // The configuration of a running timer changes to one with a locationFilter that the UE is not in (the cell is not known): the next ticks request nothing
    @Test
    fun aLocationFilterThatTheChangeAddsAppliesToTheTimerThatIsRunning() {
        val first = sai(configuration("c1", 1))
        started(first)
        waitForRequests(1)
        assertTrue("the timer did not request the report of its first interval", requested.get() >= 1)
        changed(first, sai(configuration("c1", 1, filtered = true)))
        val atTheChange = requested.get()
        Thread.sleep(2500)
        assertEquals("a report was requested while the UE is outside the locationFilter", atTheChange, requested.get())
    }
}
