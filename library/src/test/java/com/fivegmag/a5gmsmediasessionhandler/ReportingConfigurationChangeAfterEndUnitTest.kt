package com.fivegmag.a5gmsmediasessionhandler

import android.os.Messenger
import com.fivegmag.a5gmscommonlibrary.helpers.PlayerStates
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
import io.mockk.mockk
import io.mockk.verify
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory

/**
 * A Client Consumption Reporting Configuration or a Client Metrics Reporting Configuration that changes after the media delivery session has come to an end
 * (the Media Stream Handler reported the playback state ENDED, which stops the reporting timers; the notification channel of the Media AF is still open).
 * Clause 5.3.6.1 of TS 26.510 says: "When the media delivery session comes to an end, the consumption reporting entity shall disable its consumption reporting
 * interval timer", and clause 5.3.5.1 says the same of the metrics reporting interval timers. A change of the configuration made known by the Media AF later must
 * not arm a timer again: the Media Player would be asked for reports of a session that is over.
 */
class ReportingConfigurationChangeAfterEndUnitTest {
    private val sessions = HashMap<Int, ClientSessionData>()
    private val outgoing: OutgoingMessageHandler = mockk(relaxed = true)
    private val retrofitBuilder = Retrofit.Builder().baseUrl("http://127.0.0.1:1/").addConverterFactory(GsonConverterFactory.create()).client(OkHttpClient())
    private val consumption = ConsumptionReportingController(sessions, retrofitBuilder, outgoing)
    private val qoe = QoeMetricsReportingController(sessions, retrofitBuilder, outgoing)

    private fun session(playbackState: String) {
        sessions[1] = ClientSessionData(Messenger(null as android.os.Handler?)).also {
            it.initializedSession = true
            it.playbackState = playbackState
            it.generalStatus = GeneralSessionStatus.after("service", null, true)
        }
    }

    private fun consumptionSai(reportingInterval: Int?): ServiceAccessInformation {
        val configuration = if (reportingInterval == null) "" else
            ",\"clientConsumptionReportingConfiguration\":{\"serverAddresses\":[\"http://127.0.0.1:1/m5/\"],\"samplePercentage\":100,\"accessReporting\":false," +
                "\"reportingInterval\":$reportingInterval}"
        return Gson().fromJson("{\"provisioningSessionId\":\"ps1\"$configuration}", ServiceAccessInformation::class.java)
    }

    private fun metricsSai(reportingInterval: Int?, samplingPeriod: Int = 1000, reportingStartOffset: Int? = null, reportingDuration: Int? = null): ServiceAccessInformation {
        if (reportingInterval == null) return Gson().fromJson("{\"provisioningSessionId\":\"ps1\"}", ServiceAccessInformation::class.java)
        val offset = if (reportingStartOffset == null) "" else ",\"reportingStartOffset\":$reportingStartOffset"
        val duration = if (reportingDuration == null) "" else ",\"reportingDuration\":$reportingDuration"
        val configuration = "{\"metricsReportingConfigurationId\":\"c1\",\"serverAddresses\":[\"http://127.0.0.1:1/m5/\"],\"scheme\":\"urn:3GPP:ns:PSS:DASH:QM10\"," +
            "\"samplingPeriod\":$samplingPeriod,\"metrics\":[],\"samplePercentage\":100,\"reportingInterval\":$reportingInterval$offset$duration}"
        return Gson().fromJson("{\"provisioningSessionId\":\"ps1\",\"clientMetricsReportingConfigurations\":[$configuration]}", ServiceAccessInformation::class.java)
    }

    private fun changed(previous: ServiceAccessInformation, updated: ServiceAccessInformation) {
        sessions[1]!!.serviceAccessInformationSessionData.serviceAccessInformation = updated
        val event = ServiceAccessInformationUpdatedEvent(1, previous, updated)
        consumption.handleServiceAccessInformationChanges(event)
        qoe.handleServiceAccessInformationChanges(event)
    }

    /** The metrics reporting of the configuration c1 is as it is after the start of the session: drawn and selected; active while the session runs */
    private fun metricsRunning(before: ServiceAccessInformation, active: Boolean) {
        sessions[1]!!.qoeMetricsReportingSessionData["c1"] = QoeMetricsReportingSessionDataEntry(
            selected = true, drawn = true, active = active, drawnFor = before.clientMetricsReportingConfigurations!!.first(), sessionStartMs = System.nanoTime() / 1_000_000L
        )
    }

    @After
    fun stop() {
        consumption.stopReportingTimer(1)
        qoe.stopReportingTimer(1)
        consumption.resetClientSession(1)
        qoe.resetClientSession(1)
    }

    // The control: while the session is running, the same change of the configuration arms the interval timer again with the new interval
    @Test
    fun case_ba6469f9d492_aChangedConsumptionConfigurationOfARunningSessionArmsTheIntervalTimer() {
        session(PlayerStates.PLAYING)
        val before = consumptionSai(5)
        sessions[1]!!.serviceAccessInformationSessionData.serviceAccessInformation = before
        sessions[1]!!.consumptionReportingSessionData.selected = true
        changed(before, consumptionSai(10))
        assertNotNull(sessions[1]!!.consumptionReportingSessionData.reportingTimer)
    }

    // Clause 5.3.6.1: after the end of the session the interval timer is disabled; the change of the configuration that the Media AF notifies later does not arm it
    @Test
    fun case_ba6469f9d492_aChangedConsumptionConfigurationAfterTheEndDoesNotArmTheIntervalTimer() {
        session(PlayerStates.ENDED)
        val before = consumptionSai(5)
        sessions[1]!!.serviceAccessInformationSessionData.serviceAccessInformation = before
        sessions[1]!!.consumptionReportingSessionData.selected = true
        changed(before, consumptionSai(10))
        assertNull("the interval timer was armed after the end of the session", sessions[1]!!.consumptionReportingSessionData.reportingTimer)
        // the end stopped the reporting, and the change that the Media AF notifies later does not activate it again
        assertFalse(sessions[1]!!.consumptionReportingSessionData.active)
    }

    // The same for a configuration that the Media AF adds after the end of the session
    @Test
    fun case_ba6469f9d492_aConsumptionConfigurationAddedAfterTheEndDoesNotArmTheIntervalTimer() {
        session(PlayerStates.ENDED)
        changed(consumptionSai(null), consumptionSai(5))
        assertNull("the interval timer was armed after the end of the session", sessions[1]!!.consumptionReportingSessionData.reportingTimer)
    }

    // Clause 5.3.5.1: "When the media delivery session comes to an end, the metrics reporting entity shall disable its reporting interval timer for all client metrics
    // reporting configurations": a configuration that changes after the end does not arm it, and the Media Player is asked for no metrics report
    @Test
    fun aChangedMetricsConfigurationAfterTheEndDoesNotArmTheIntervalTimerAndAsksForNoReport() {
        session(PlayerStates.ENDED)
        val before = metricsSai(5)
        sessions[1]!!.serviceAccessInformationSessionData.serviceAccessInformation = before
        metricsRunning(before, active = false)
        changed(before, metricsSai(5, samplingPeriod = 2000))
        Thread.sleep(300)
        assertNull("the interval timer was armed after the end of the session", sessions[1]!!.qoeMetricsReportingSessionData["c1"]!!.reportingTimer)
        assertFalse(sessions[1]!!.qoeMetricsReportingSessionData["c1"]!!.active)
        verify(exactly = 0) { outgoing.sendMessage(SessionHandlerMessageTypes.GET_QOE_METRICS_REPORT, any(), any()) }
    }

    // The control: the same change in a running session arms the timer
    @Test
    fun aChangedMetricsConfigurationOfARunningSessionArmsTheIntervalTimer() {
        session(PlayerStates.PLAYING)
        val before = metricsSai(5)
        sessions[1]!!.serviceAccessInformationSessionData.serviceAccessInformation = before
        metricsRunning(before, active = true)
        changed(before, metricsSai(5, samplingPeriod = 2000))
        assertNotNull(sessions[1]!!.qoeMetricsReportingSessionData["c1"]!!.reportingTimer)
    }

    // The same for a metrics configuration that the Media AF adds after the end of the session
    @Test
    fun aMetricsConfigurationAddedAfterTheEndDoesNotArmTheIntervalTimer() {
        session(PlayerStates.ENDED)
        changed(metricsSai(null), metricsSai(5))
        assertNull("the interval timer was armed after the end of the session", sessions[1]!!.qoeMetricsReportingSessionData["c1"]!!.reportingTimer)
    }

    // The metrics reporting of a configuration that has reportingDuration zero is a single report at reportingStartOffset: its one-shot timer is a timer of the session
    // too, and a configuration added after the end does not arm it
    @Test
    fun aMetricsConfigurationWithASingleReportAddedAfterTheEndDoesNotArmItsTimer() {
        session(PlayerStates.ENDED)
        changed(metricsSai(null), metricsSai(5, reportingStartOffset = 10_000, reportingDuration = 0))
        assertNull("the timer of the single report was armed after the end of the session", sessions[1]!!.qoeMetricsReportingSessionData["c1"]!!.singleReportTimer)
    }

    // The control: the same configuration in a running session arms the timer of the single report
    @Test
    fun aMetricsConfigurationWithASingleReportAddedToARunningSessionArmsItsTimer() {
        session(PlayerStates.PLAYING)
        changed(metricsSai(null), metricsSai(5, reportingStartOffset = 10_000, reportingDuration = 0))
        assertNotNull(sessions[1]!!.qoeMetricsReportingSessionData["c1"]!!.singleReportTimer)
    }
}
