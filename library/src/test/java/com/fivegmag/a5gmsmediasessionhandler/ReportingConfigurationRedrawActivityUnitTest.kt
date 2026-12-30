package com.fivegmag.a5gmsmediasessionhandler

import android.os.Messenger
import com.fivegmag.a5gmscommonlibrary.helpers.PlayerStates
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerEvents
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
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory

/**
 * A configuration of the Service Access Information that changes during the media delivery session is decided on again: "shall decide whether to activate
 * the consumption reporting procedure for a particular media delivery session at the start of that session and whenever the Client Consumption Reporting
 * Configuration changes in the related Service Access Information" (clause 5.3.6.1 of TS 26.510), and the same for the metrics reporting procedure (clause
 * 5.3.5.1). The new draw of samplePercentage selects the client or does not; the events of tables 11.5.2-2 and 11.6.2-2 say that the reporting has been
 * activated or stopped. The draw at the start of the session activates the reporting when it selects the client, and the change of the configuration that
 * makes the draw not select it stops it; the change that makes the draw select it activates the reporting, with the event.
 */
class ReportingConfigurationRedrawActivityUnitTest {
    private val sessions = HashMap<Int, ClientSessionData>()
    private val outgoing: OutgoingMessageHandler = mockk(relaxed = true)
    private val retrofitBuilder = Retrofit.Builder().baseUrl("http://127.0.0.1:1/").addConverterFactory(GsonConverterFactory.create()).client(OkHttpClient())
    private val consumption = ConsumptionReportingController(sessions, retrofitBuilder, outgoing)
    private val qoe = QoeMetricsReportingController(sessions, retrofitBuilder, outgoing)

    private fun session() {
        sessions[1] = ClientSessionData(Messenger(null as android.os.Handler?)).also {
            it.initializedSession = true
            it.playbackState = PlayerStates.PLAYING
            it.generalStatus = GeneralSessionStatus.after("service", null, true)
        }
    }

    private fun consumptionSai(reportingInterval: Int, percentage: Int): ServiceAccessInformation = Gson().fromJson(
        "{\"provisioningSessionId\":\"ps1\",\"clientConsumptionReportingConfiguration\":{\"serverAddresses\":[\"http://127.0.0.1:1/m5/\"],\"samplePercentage\":$percentage," +
            "\"accessReporting\":false,\"reportingInterval\":$reportingInterval}}",
        ServiceAccessInformation::class.java
    )

    /** One configuration for each identifier, with its own samplePercentage */
    private fun metricsSai(samplingPeriod: Int, vararg percentages: Pair<String, Int>): ServiceAccessInformation {
        val configurations = percentages.joinToString(",") { (id, percentage) ->
            "{\"metricsReportingConfigurationId\":\"$id\",\"serverAddresses\":[\"http://127.0.0.1:1/m5/\"],\"scheme\":\"urn:3GPP:ns:PSS:DASH:QM10\"," +
                "\"samplingPeriod\":$samplingPeriod,\"metrics\":[],\"samplePercentage\":$percentage,\"reportingInterval\":5}"
        }
        return Gson().fromJson("{\"provisioningSessionId\":\"ps1\",\"clientMetricsReportingConfigurations\":[$configurations]}", ServiceAccessInformation::class.java)
    }

    private fun changed(previous: ServiceAccessInformation, updated: ServiceAccessInformation) {
        sessions[1]!!.serviceAccessInformationSessionData.serviceAccessInformation = updated
        val event = ServiceAccessInformationUpdatedEvent(1, previous, updated)
        consumption.handleServiceAccessInformationChanges(event)
        qoe.handleServiceAccessInformationChanges(event)
    }

    private fun entry(selected: Boolean, active: Boolean, drawnFor: com.fivegmag.a5gmscommonlibrary.models.ClientMetricsReportingConfiguration) = QoeMetricsReportingSessionDataEntry(
        selected = selected, drawn = true, active = active, drawnFor = drawnFor, sessionStartMs = System.nanoTime() / 1_000_000L
    )

    @After
    fun stop() {
        consumption.stopReportingTimer(1)
        qoe.stopReportingTimer(1)
        consumption.resetClientSession(1)
        qoe.resetClientSession(1)
    }

    // The client that the first draw did not select is selected by the draw that a change of the configuration brings: the consumption reporting is activated
    @Test
    fun case_7ddd962b7151_aChangeOfTheConsumptionConfigurationThatTheNewDrawSelectsActivatesTheReporting() {
        session()
        val before = consumptionSai(5, 0)
        sessions[1]!!.serviceAccessInformationSessionData.serviceAccessInformation = before
        changed(before, consumptionSai(10, 100))
        val data = sessions[1]!!.consumptionReportingSessionData
        assertTrue(data.selected)
        assertTrue("the consumption reporting is selected but not active", data.active)
        verify(exactly = 1) { outgoing.sendNotification(SessionHandlerEvents.ConsumptionReporting.CONSUMPTION_REPORTING_ACTIVATED, any(), any()) }
    }

    // The control: the client that was selected and is not by the new draw has the consumption reporting stopped, with the event
    @Test
    fun case_7ddd962b7151_aChangeOfTheConsumptionConfigurationThatTheNewDrawDoesNotSelectStopsTheReporting() {
        session()
        val before = consumptionSai(5, 100)
        sessions[1]!!.serviceAccessInformationSessionData.serviceAccessInformation = before
        consumption.initializeReportingTimer(1, null)
        assertTrue(sessions[1]!!.consumptionReportingSessionData.active)
        changed(before, consumptionSai(10, 0))
        assertFalse(sessions[1]!!.consumptionReportingSessionData.selected)
        assertFalse(sessions[1]!!.consumptionReportingSessionData.active)
        verify(exactly = 1) { outgoing.sendNotification(SessionHandlerEvents.ConsumptionReporting.CONSUMPTION_REPORTING_STOPPED, any(), any()) }
    }

    // The same for the metrics reporting: the configuration that the new draw selects is active, and the event says so
    @Test
    fun aChangeOfTheMetricsConfigurationThatTheNewDrawSelectsActivatesTheReporting() {
        session()
        val before = metricsSai(1000, "c1" to 0)
        sessions[1]!!.serviceAccessInformationSessionData.serviceAccessInformation = before
        sessions[1]!!.qoeMetricsReportingSessionData["c1"] = entry(selected = false, active = false, drawnFor = before.clientMetricsReportingConfigurations!!.first())
        changed(before, metricsSai(2000, "c1" to 100))
        val entry = sessions[1]!!.qoeMetricsReportingSessionData["c1"]!!
        assertTrue(entry.selected)
        assertTrue("the metrics reporting of the configuration is selected but not active", entry.active)
        verify(exactly = 1) { outgoing.sendNotification(SessionHandlerEvents.MetricsReporting.METRICS_REPORTING_ACTIVATED, any(), any()) }
    }

    // The configuration that the new draw does not select is no longer active, and when it was the last active one METRICS_REPORTING_STOPPED is sent
    @Test
    fun aChangeOfTheMetricsConfigurationThatTheNewDrawDoesNotSelectStopsTheReporting() {
        session()
        val before = metricsSai(1000, "c1" to 100)
        sessions[1]!!.serviceAccessInformationSessionData.serviceAccessInformation = before
        sessions[1]!!.qoeMetricsReportingSessionData["c1"] = entry(selected = true, active = true, drawnFor = before.clientMetricsReportingConfigurations!!.first())
        changed(before, metricsSai(2000, "c1" to 0))
        val entry = sessions[1]!!.qoeMetricsReportingSessionData["c1"]!!
        assertFalse(entry.selected)
        assertFalse("the metrics reporting of the configuration is not selected but still active", entry.active)
        verify(exactly = 1) { outgoing.sendNotification(SessionHandlerEvents.MetricsReporting.METRICS_REPORTING_STOPPED, any(), any()) }
    }

    // With a second configuration that stays active the metrics reporting has not stopped: no event
    @Test
    fun aMetricsConfigurationThatTheNewDrawDoesNotSelectDoesNotStopTheReportingOfTheOthers() {
        session()
        val before = metricsSai(1000, "c1" to 100, "c2" to 100)
        sessions[1]!!.serviceAccessInformationSessionData.serviceAccessInformation = before
        val configurations = before.clientMetricsReportingConfigurations!!
        sessions[1]!!.qoeMetricsReportingSessionData["c1"] = entry(selected = true, active = true, drawnFor = configurations[0])
        sessions[1]!!.qoeMetricsReportingSessionData["c2"] = entry(selected = true, active = true, drawnFor = configurations[1])
        // only c1 changes, and its new draw does not select it
        changed(before, metricsSai(1000, "c1" to 0, "c2" to 100))
        assertFalse(sessions[1]!!.qoeMetricsReportingSessionData["c1"]!!.active)
        assertTrue(sessions[1]!!.qoeMetricsReportingSessionData["c2"]!!.active)
        verify(exactly = 0) { outgoing.sendNotification(SessionHandlerEvents.MetricsReporting.METRICS_REPORTING_STOPPED, any(), any()) }
    }
}
