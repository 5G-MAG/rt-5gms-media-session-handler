package com.fivegmag.a5gmsmediasessionhandler

import android.os.Messenger
import com.fivegmag.a5gmscommonlibrary.helpers.PlayerStates
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerEvents
import com.fivegmag.a5gmscommonlibrary.models.ClientMetricsReportingConfiguration
import com.fivegmag.a5gmscommonlibrary.models.ServiceAccessInformation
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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory

/**
 * A Client Metrics Reporting Configuration that is removed from the Service Access Information during the media delivery session is deactivated: "shall
 * periodically check if any Metrics Reporting Configurations have been added to or removed from the Service Access Information and shall activate or
 * deactivate the metrics reporting procedure as appropriate for the media delivery session in question" (clause 5.3.5.1 of TS 26.510). The other
 * configurations of the same change are handled as well, and the event METRICS_REPORTING_STOPPED of table 11.6.2-2 is sent when the metrics reporting
 * of the session has stopped, that is when the configuration that was removed was the last one that was active.
 */
class MetricsConfigurationRemovalUnitTest {
    private val sessions = HashMap<Int, ClientSessionData>()
    private val outgoing: OutgoingMessageHandler = mockk(relaxed = true)
    private val retrofitBuilder = Retrofit.Builder().baseUrl("http://127.0.0.1:1/").addConverterFactory(GsonConverterFactory.create()).client(OkHttpClient())
    private val qoe = QoeMetricsReportingController(sessions, retrofitBuilder, outgoing)

    private fun session() {
        sessions[1] = ClientSessionData(Messenger(null as android.os.Handler?)).also {
            it.initializedSession = true
            it.playbackState = PlayerStates.PLAYING
            it.generalStatus = GeneralSessionStatus.after("service", null, true)
        }
    }

    /** One configuration for each identifier, all with samplePercentage 100 unless the percentage is given */
    private fun metricsSai(vararg percentages: Pair<String, Int>): ServiceAccessInformation {
        val configurations = percentages.joinToString(",") { (id, percentage) ->
            "{\"metricsReportingConfigurationId\":\"$id\",\"serverAddresses\":[\"http://127.0.0.1:1/m5/\"],\"scheme\":\"urn:3GPP:ns:PSS:DASH:QM10\"," +
                "\"samplingPeriod\":1000,\"metrics\":[],\"samplePercentage\":$percentage,\"reportingInterval\":5}"
        }
        return Gson().fromJson("{\"provisioningSessionId\":\"ps1\",\"clientMetricsReportingConfigurations\":[$configurations]}", ServiceAccessInformation::class.java)
    }

    private fun entry(active: Boolean, drawnFor: ClientMetricsReportingConfiguration) = QoeMetricsReportingSessionDataEntry(
        selected = active, drawn = true, active = active, drawnFor = drawnFor, sessionStartMs = System.nanoTime() / 1_000_000L
    )

    /** The session has an entry for each configuration of the previous Service Access Information, and the change is announced */
    private fun changed(previous: ServiceAccessInformation, active: Set<String>, updated: ServiceAccessInformation) {
        sessions[1]!!.serviceAccessInformationSessionData.serviceAccessInformation = previous
        for (configuration in previous.clientMetricsReportingConfigurations!!) {
            sessions[1]!!.qoeMetricsReportingSessionData[configuration.metricsReportingConfigurationId] =
                entry(configuration.metricsReportingConfigurationId in active, configuration)
        }
        sessions[1]!!.serviceAccessInformationSessionData.serviceAccessInformation = updated
        qoe.handleServiceAccessInformationChanges(ServiceAccessInformationUpdatedEvent(1, previous, updated))
    }

    @After
    fun stop() {
        qoe.stopReportingTimer(1)
        qoe.resetClientSession(1)
    }

    // The configuration that is removed is the first one of the entries of the session, the other stays and is not touched
    @Test
    fun aMetricsConfigurationThatDisappearsWhileAnotherStaysIsRemovedAndTheOtherIsKept() {
        session()
        changed(metricsSai("c1" to 100, "c2" to 100), setOf("c1", "c2"), metricsSai("c2" to 100))
        assertEquals(setOf("c2"), sessions[1]!!.qoeMetricsReportingSessionData.keys)
        assertTrue(sessions[1]!!.qoeMetricsReportingSessionData["c2"]!!.active)
        verify(exactly = 0) { outgoing.sendNotification(SessionHandlerEvents.MetricsReporting.METRICS_REPORTING_STOPPED, any(), any()) }
    }

    // The control: the configuration that is removed is the last one of the entries
    @Test
    fun aMetricsConfigurationThatDisappearsAfterTheOthersIsRemoved() {
        session()
        changed(metricsSai("c1" to 100, "c2" to 100), setOf("c1", "c2"), metricsSai("c1" to 100))
        assertEquals(setOf("c1"), sessions[1]!!.qoeMetricsReportingSessionData.keys)
        assertTrue(sessions[1]!!.qoeMetricsReportingSessionData["c1"]!!.active)
    }

    // A configuration that replaces another one in the same change is activated: the removal does not end the handling of the change
    @Test
    fun aMetricsConfigurationThatIsAddedInTheChangeThatRemovesAnotherIsActivated() {
        session()
        changed(metricsSai("c1" to 100, "c2" to 100), setOf("c1", "c2"), metricsSai("c2" to 100, "c3" to 100))
        assertEquals(setOf("c2", "c3"), sessions[1]!!.qoeMetricsReportingSessionData.keys)
        val added = sessions[1]!!.qoeMetricsReportingSessionData["c3"]
        assertNotNull(added)
        assertTrue(added!!.active)
    }

    // The configuration that disappears was the only one that was active (the other was not selected by the draw): the metrics reporting has stopped
    @Test
    fun theMetricsConfigurationThatDisappearsWhileItIsTheLastActiveOneStopsTheReporting() {
        session()
        changed(metricsSai("c1" to 0, "c2" to 100), setOf("c2"), metricsSai("c1" to 0))
        assertEquals(setOf("c1"), sessions[1]!!.qoeMetricsReportingSessionData.keys)
        assertFalse(sessions[1]!!.qoeMetricsReportingSessionData["c1"]!!.active)
        verify(exactly = 1) { outgoing.sendNotification(SessionHandlerEvents.MetricsReporting.METRICS_REPORTING_STOPPED, any(), any()) }
    }
}
