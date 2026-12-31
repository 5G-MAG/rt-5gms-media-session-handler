package com.fivegmag.a5gmsmediasessionhandler

import android.os.Handler
import android.os.Messenger
import com.fivegmag.a5gmscommonlibrary.helpers.PlayerStates
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerEvents
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerMessageTypes
import com.fivegmag.a5gmscommonlibrary.models.ServiceAccessInformation
import com.fivegmag.a5gmsmediasessionhandler.controller.ConsumptionReportingController
import com.fivegmag.a5gmsmediasessionhandler.controller.QoeMetricsReportingController
import com.fivegmag.a5gmsmediasessionhandler.eventbus.ServiceAccessInformationUpdatedEvent
import com.fivegmag.a5gmsmediasessionhandler.models.ClientSessionData
import com.fivegmag.a5gmsmediasessionhandler.models.GeneralSessionStatus
import com.fivegmag.a5gmsmediasessionhandler.models.QoeMetricsReportingSessionDataEntry
import com.fivegmag.a5gmsmediasessionhandler.service.OutgoingMessageHandler
import com.google.gson.Gson
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.util.concurrent.atomic.AtomicInteger

/**
 * The Media AF changes a Client Consumption Reporting Configuration or a Client Metrics Reporting Configuration before the first READY of the Media Player, that
 * is before the reporting of the media delivery session has started. The decision is made again whenever the configuration changes (clauses 5.3.6.1 and 5.3.5.1
 * of TS 26.510), but the session has not started reporting yet: it activates the procedure with the rest of its configurations when the Media Player is ready,
 * the window of reportingStartOffset and reportingDuration counts from that start (table 9.2.3.1-1), and the first consumption report is the one of the start
 * of consumption. So the change arms no timer and sends no activation event; the READY that follows starts the reporting as if there had been no change.
 */
class ReportingConfigurationChangeBeforeFirstReadyUnitTest {
    private val sessions = HashMap<Int, ClientSessionData>()
    private val outgoing: OutgoingMessageHandler = mockk(relaxed = true)
    private val retrofitBuilder = Retrofit.Builder().baseUrl("http://127.0.0.1:1/").addConverterFactory(GsonConverterFactory.create()).client(OkHttpClient())
    private val consumption = ConsumptionReportingController(sessions, retrofitBuilder, outgoing)
    private val qoe = QoeMetricsReportingController(sessions, retrofitBuilder, outgoing)
    private val metricsRequested = AtomicInteger()
    private val consumptionRequested = AtomicInteger()

    private fun consumptionSai(reportingInterval: Int, percentage: Int, accessReporting: Boolean = false): ServiceAccessInformation = Gson().fromJson(
        "{\"provisioningSessionId\":\"ps1\",\"clientConsumptionReportingConfiguration\":{\"serverAddresses\":[\"http://127.0.0.1:1/m5/\"],\"samplePercentage\":$percentage," +
            "\"accessReporting\":$accessReporting,\"reportingInterval\":$reportingInterval}}",
        ServiceAccessInformation::class.java
    )

    private fun metricsSai(
        reportingInterval: Int, samplingPeriod: Int = 1000, percentage: Int = 100, reportingStartOffset: Int? = null, reportingDuration: Int? = null
    ): ServiceAccessInformation {
        val offset = if (reportingStartOffset == null) "" else ",\"reportingStartOffset\":$reportingStartOffset"
        val duration = if (reportingDuration == null) "" else ",\"reportingDuration\":$reportingDuration"
        return Gson().fromJson(
            "{\"provisioningSessionId\":\"ps1\",\"clientMetricsReportingConfigurations\":[{\"metricsReportingConfigurationId\":\"c1\"," +
                "\"serverAddresses\":[\"http://127.0.0.1:1/m5/\"],\"scheme\":\"urn:3GPP:ns:PSS:DASH:QM10\",\"samplingPeriod\":$samplingPeriod,\"metrics\":[]," +
                "\"samplePercentage\":$percentage,\"reportingInterval\":$reportingInterval$offset$duration}]}",
            ServiceAccessInformation::class.java
        )
    }

    /** A session whose Media Player has not been READY yet (reporting not started), or one that is running, with the Service Access Information [sai] */
    private fun session(sai: ServiceAccessInformation, started: Boolean) {
        every { outgoing.sendMessage(any(), any(), any()) } answers {
            when (firstArg<Int>()) {
                SessionHandlerMessageTypes.GET_QOE_METRICS_REPORT -> metricsRequested.incrementAndGet()
                SessionHandlerMessageTypes.GET_CONSUMPTION_REPORT -> consumptionRequested.incrementAndGet()
            }
        }
        sessions[1] = ClientSessionData(Messenger(null as Handler?)).also {
            it.initializedSession = started
            it.playbackState = if (started) PlayerStates.PLAYING else PlayerStates.IDLE
            it.generalStatus = GeneralSessionStatus.after("service", null, true)
            it.serviceAccessInformationSessionData.serviceAccessInformation = sai
        }
    }

    /** The entry of the configuration c1 as it is when the draw has been made already (the draw is made when the playback request is built) */
    private fun entryOfC1(sai: ServiceAccessInformation, selected: Boolean, active: Boolean = false): QoeMetricsReportingSessionDataEntry {
        qoe.initializeReporting(1, sai, null)
        return sessions[1]!!.qoeMetricsReportingSessionData["c1"]!!.also {
            it.selected = selected
            it.drawn = true
            it.active = active
            it.drawnFor = sai.clientMetricsReportingConfigurations!!.first()
        }
    }

    private fun changed(previous: ServiceAccessInformation, updated: ServiceAccessInformation) {
        sessions[1]!!.serviceAccessInformationSessionData.serviceAccessInformation = updated
        val event = ServiceAccessInformationUpdatedEvent(1, previous, updated)
        consumption.handleServiceAccessInformationChanges(event)
        qoe.handleServiceAccessInformationChanges(event)
    }

    @After
    fun stop() {
        consumption.stopReportingTimer(1)
        qoe.stopReportingTimer(1)
        consumption.resetClientSession(1)
        qoe.resetClientSession(1)
    }

    private fun waitFor(counter: AtomicInteger, count: Int, millis: Long = 8000) {
        val end = System.currentTimeMillis() + millis
        while (counter.get() < count && System.currentTimeMillis() < end) Thread.sleep(10)
    }

    // The consumption configuration changes before the first READY: no consumption interval timer is armed, so no report is requested before the start
    @Test
    fun aChangeOfTheConsumptionConfigurationBeforeTheFirstReadyArmsNoTimer() {
        val before = consumptionSai(1, 100)
        session(before, started = false)
        changed(before, consumptionSai(1, 100, accessReporting = true))
        assertNull(sessions[1]!!.consumptionReportingSessionData.reportingTimer)
        Thread.sleep(1700)
        assertEquals("a consumption report was requested before the reporting of the session had started", 0, consumptionRequested.get())
    }

    // The READY that follows the change starts the consumption reporting as it would have without it: the report of the start of consumption is requested at once
    // (the interval is long, so this is not a tick of the interval)
    @Test
    fun theFirstReadyAfterAChangeOfTheConsumptionConfigurationRequestsTheReportOfTheStartAtOnce() {
        val before = consumptionSai(60, 100)
        session(before, started = false)
        changed(before, consumptionSai(60, 100, accessReporting = true))
        consumption.initializeReportingTimer(1, 0)
        sessions[1]!!.initializedSession = true
        waitFor(consumptionRequested, 1, 3000)
        assertEquals("the report of the start of consumption was not requested at the first READY", 1, consumptionRequested.get())
    }

    // The new draw selects the client before the first READY: the reporting is not active yet, and no activation event is sent (the READY activates it)
    @Test
    fun aChangeOfTheConsumptionConfigurationBeforeTheFirstReadyDoesNotActivateTheReporting() {
        val before = consumptionSai(5, 0)
        session(before, started = false)
        changed(before, consumptionSai(10, 100))
        val data = sessions[1]!!.consumptionReportingSessionData
        assertTrue(data.selected)
        assertFalse("the consumption reporting is active before the session has started it", data.active)
        verify(exactly = 0) { outgoing.sendNotification(SessionHandlerEvents.ConsumptionReporting.CONSUMPTION_REPORTING_ACTIVATED, any(), any()) }
    }

    // The control: the same change when the session is running activates the reporting, with the event
    @Test
    fun aChangeOfTheConsumptionConfigurationOfARunningSessionActivatesTheReporting() {
        val before = consumptionSai(5, 0)
        session(before, started = true)
        changed(before, consumptionSai(10, 100))
        assertTrue(sessions[1]!!.consumptionReportingSessionData.active)
        verify(exactly = 1) { outgoing.sendNotification(SessionHandlerEvents.ConsumptionReporting.CONSUMPTION_REPORTING_ACTIVATED, any(), any()) }
    }

    // The client is active already (the draw at the start selected it): a change whose new draw selects it again does not activate it a second time, so no second event
    @Test
    fun aChangeOfTheConsumptionConfigurationThatTheNewDrawSelectsAgainSendsNoSecondActivationEvent() {
        val before = consumptionSai(5, 100)
        session(before, started = true)
        consumption.initializeReportingTimer(1, null)
        assertTrue(sessions[1]!!.consumptionReportingSessionData.active)
        changed(before, consumptionSai(10, 100))
        assertTrue(sessions[1]!!.consumptionReportingSessionData.active)
        verify(exactly = 1) { outgoing.sendNotification(SessionHandlerEvents.ConsumptionReporting.CONSUMPTION_REPORTING_ACTIVATED, any(), any()) }
    }

    // The metrics configuration changes before the first READY: no timer is armed, so no report is requested before the start (the window counts from the start)
    @Test
    fun aChangeOfAMetricsConfigurationBeforeTheFirstReadyArmsNoTimer() {
        val before = metricsSai(1, reportingStartOffset = 0, reportingDuration = 120)
        session(before, started = false)
        val entry = entryOfC1(before, selected = true)
        changed(before, metricsSai(1, samplingPeriod = 2000, reportingStartOffset = 0, reportingDuration = 120))
        assertNull(entry.reportingTimer)
        Thread.sleep(1700)
        assertEquals("a metrics report was requested before the reporting of the session had started", 0, metricsRequested.get())
    }

    // The READY that follows the change starts the metrics reporting of the window as it would have without the change: the first report is requested at once. A timer
    // armed by the change would have counted the window from no start at all (so it was over), and would have kept the READY from arming its own
    @Test
    fun theFirstReadyAfterAChangeOfAMetricsConfigurationStartsTheReportingOfItsWindow() {
        val before = metricsSai(60, reportingStartOffset = 0, reportingDuration = 120)
        session(before, started = false)
        entryOfC1(before, selected = true)
        changed(before, metricsSai(60, samplingPeriod = 2000, reportingStartOffset = 0, reportingDuration = 120))
        // the Media Player is ready some time after the change
        Thread.sleep(500)
        sessions[1]!!.initializedSession = true
        qoe.initializeReportingTimer(1, 0)
        waitFor(metricsRequested, 1, 3000)
        assertEquals("the metrics reporting did not start at the first READY", 1, metricsRequested.get())
    }

    // The new draw selects the configuration before the first READY: it is not active yet, and no activation event is sent
    @Test
    fun aChangeOfAMetricsConfigurationBeforeTheFirstReadyDoesNotActivateTheReporting() {
        val before = metricsSai(5, percentage = 0)
        session(before, started = false)
        val entry = entryOfC1(before, selected = false)
        changed(before, metricsSai(5, samplingPeriod = 2000, percentage = 100))
        assertTrue(entry.selected)
        assertFalse("the metrics reporting is active before the session has started it", entry.active)
        verify(exactly = 0) { outgoing.sendNotification(SessionHandlerEvents.MetricsReporting.METRICS_REPORTING_ACTIVATED, any(), any()) }
    }

    // The control: the same change when the session is running activates the reporting, with the event
    @Test
    fun aChangeOfAMetricsConfigurationOfARunningSessionActivatesTheReporting() {
        val before = metricsSai(5, percentage = 0)
        session(before, started = true)
        val entry = entryOfC1(before, selected = false)
        changed(before, metricsSai(5, samplingPeriod = 2000, percentage = 100))
        assertTrue(entry.active)
        verify(exactly = 1) { outgoing.sendNotification(SessionHandlerEvents.MetricsReporting.METRICS_REPORTING_ACTIVATED, any(), any()) }
    }

    // A configuration that was not selected and is not by the new draw was never active: nothing stops, so no stop event is sent
    @Test
    fun aMetricsConfigurationThatWasNeverActiveSendsNoStopEventWhenTheNewDrawDoesNotSelectIt() {
        val before = metricsSai(5, percentage = 0)
        session(before, started = true)
        val entry = entryOfC1(before, selected = false)
        changed(before, metricsSai(5, samplingPeriod = 2000, percentage = 0))
        assertFalse(entry.selected)
        assertFalse(entry.active)
        verify(exactly = 0) { outgoing.sendNotification(SessionHandlerEvents.MetricsReporting.METRICS_REPORTING_STOPPED, any(), any()) }
    }

    // The same for the consumption reporting
    @Test
    fun aClientThatWasNeverActiveSendsNoStopEventWhenTheNewDrawDoesNotSelectIt() {
        val before = consumptionSai(5, 0)
        session(before, started = true)
        changed(before, consumptionSai(10, 0))
        assertFalse(sessions[1]!!.consumptionReportingSessionData.selected)
        verify(exactly = 0) { outgoing.sendNotification(SessionHandlerEvents.ConsumptionReporting.CONSUMPTION_REPORTING_STOPPED, any(), any()) }
    }
}
