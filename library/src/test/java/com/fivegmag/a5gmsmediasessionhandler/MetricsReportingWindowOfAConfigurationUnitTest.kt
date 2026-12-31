package com.fivegmag.a5gmsmediasessionhandler

import android.os.Handler
import android.os.Messenger
import com.fivegmag.a5gmscommonlibrary.helpers.PlayerStates
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerMessageTypes
import com.fivegmag.a5gmscommonlibrary.models.ServiceAccessInformation
import com.fivegmag.a5gmsmediasessionhandler.controller.QoeMetricsReportingController
import com.fivegmag.a5gmsmediasessionhandler.controller.SessionController
import com.fivegmag.a5gmsmediasessionhandler.eventbus.ServiceAccessInformationUpdatedEvent
import com.fivegmag.a5gmsmediasessionhandler.models.ClientSessionData
import com.fivegmag.a5gmsmediasessionhandler.models.GeneralSessionStatus
import com.fivegmag.a5gmsmediasessionhandler.service.OutgoingMessageHandler
import com.google.gson.Gson
import io.mockk.every
import io.mockk.mockk
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.util.concurrent.atomic.AtomicInteger

/**
 * The part of the media delivery session for which metrics are reported: the reportingStartOffset is the time offset, in seconds, from the start of a media
 * delivery session, and the reportingDuration is measured relative to that reporting start point (table 9.2.3.1-1 of TS 26.510; clause 5.3.5.1 has the reporting
 * start when the offset has passed since the start of the media delivery session and the reporting end when the duration has passed since the offset). Both
 * count from the start of the media delivery session, whatever the moment at which the configuration became known to the Media Session Handler.
 */
class MetricsReportingWindowOfAConfigurationUnitTest {
    private val sessions = HashMap<Int, ClientSessionData>()
    private val outgoing: OutgoingMessageHandler = mockk(relaxed = true)
    private val retrofitBuilder = Retrofit.Builder().baseUrl("http://127.0.0.1:1/").addConverterFactory(GsonConverterFactory.create()).client(OkHttpClient())
    private val qoe = QoeMetricsReportingController(sessions, retrofitBuilder, outgoing)
    private val requested = AtomicInteger()

    private fun configuration(id: String, reportingInterval: Int?, reportingStartOffset: Int? = null, reportingDuration: Int? = null): String {
        val interval = if (reportingInterval == null) "" else ",\"reportingInterval\":$reportingInterval"
        val offset = if (reportingStartOffset == null) "" else ",\"reportingStartOffset\":$reportingStartOffset"
        val duration = if (reportingDuration == null) "" else ",\"reportingDuration\":$reportingDuration"
        return "{\"metricsReportingConfigurationId\":\"$id\",\"serverAddresses\":[\"http://127.0.0.1:1/m5/\"],\"scheme\":\"urn:3GPP:ns:PSS:DASH:QM10\"," +
            "\"samplingPeriod\":1000,\"metrics\":[],\"samplePercentage\":100$interval$offset$duration}"
    }

    private fun sai(vararg configurations: String): ServiceAccessInformation =
        Gson().fromJson("{\"provisioningSessionId\":\"ps1\",\"clientMetricsReportingConfigurations\":[${configurations.joinToString(",")}]}", ServiceAccessInformation::class.java)

    /** The session is running and its reporting has started with the configurations of [first], as at the first READY of the Media Player */
    private fun started(first: ServiceAccessInformation, delay: Long? = null) {
        every { outgoing.sendMessage(any(), any(), any()) } answers { if (firstArg<Int>() == SessionHandlerMessageTypes.GET_QOE_METRICS_REPORT) requested.incrementAndGet() }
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

    @After
    fun stop() {
        qoe.stopReportingTimer(1)
        qoe.resetClientSession(1)
    }

    private fun waitForRequests(count: Int, millis: Long = 8000) {
        val end = System.currentTimeMillis() + millis
        while (requested.get() < count && System.currentTimeMillis() < end) Thread.sleep(10)
    }

    // A configuration that the Media AF adds when the session is 3.3 s old, with an interval of 1 s and a window of 3 s from the start of the session: the window is over,
    // so no periodic report is requested for it (the window does not start again at the moment of the addition)
    @Test
    fun theWindowOfAConfigurationThatIsAddedLaterCountsFromTheStartOfTheSession() {
        val first = sai(configuration("c1", null))
        started(first)
        Thread.sleep(3300)
        changed(first, sai(configuration("c1", null), configuration("c2", 1, reportingStartOffset = 0, reportingDuration = 3)))
        Thread.sleep(2200)
        assertEquals("a report was requested outside the window of the configuration", 0, requested.get())
    }

    // The control: the same configuration at the start of the session is requested within its window of 3 s
    @Test
    fun aConfigurationOfTheStartOfTheSessionIsRequestedWithinItsWindow() {
        val first = sai(configuration("c2", 1, reportingStartOffset = 0, reportingDuration = 3))
        started(first)
        waitForRequests(1)
        assertTrue("no report was requested within the window", requested.get() >= 1)
    }

    // The session began without any metrics reporting configuration; the Media AF adds one when the session is 3.3 s old: the session began when its reporting began, not
    // when the first configuration was activated
    @Test
    fun theStartOfTheSessionIsTheStartOfItsReportingAlsoWhenItBeganWithoutConfigurations() {
        val first = sai()
        started(first)
        Thread.sleep(3300)
        changed(first, sai(configuration("c2", 1, reportingStartOffset = 0, reportingDuration = 3)))
        Thread.sleep(2200)
        assertEquals("a report was requested outside the window of the configuration", 0, requested.get())
    }

    // A new media delivery session of the client has its own start: the window of a configuration of the new session counts from the new start
    @Test
    fun aNewSessionOfTheClientCountsItsWindowsFromItsOwnStart() {
        val first = sai(configuration("c1", null))
        started(first)
        Thread.sleep(3300)
        // the client begins another media delivery session (as IncomingMessageHandler does: every controller resets the client, then the session starts again)
        SessionController(sessions).resetClientSession(1)
        qoe.resetClientSession(1)
        val second = sai(configuration("c2", 1, reportingStartOffset = 0, reportingDuration = 3))
        sessions[1]!!.playbackState = PlayerStates.PLAYING
        sessions[1]!!.serviceAccessInformationSessionData.serviceAccessInformation = second
        qoe.initializeReporting(1, second, null)
        sessions[1]!!.initializedSession = true
        qoe.initializeReportingTimer(1, null)
        waitForRequests(1)
        assertTrue("no report was requested within the window of the new session", requested.get() >= 1)
    }
}
