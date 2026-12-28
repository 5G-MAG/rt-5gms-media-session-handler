package com.fivegmag.a5gmsmediasessionhandler

import android.os.Handler
import android.os.Messenger
import com.fivegmag.a5gmscommonlibrary.helpers.ContentTypes
import com.fivegmag.a5gmscommonlibrary.helpers.PlayerStates
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerEvents
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerMessageTypes
import com.fivegmag.a5gmscommonlibrary.models.EntryPoint
import com.fivegmag.a5gmscommonlibrary.models.ServiceListEntry
import com.fivegmag.a5gmscommonlibrary.session.PlaybackRequest
import com.fivegmag.a5gmsmediasessionhandler.controller.ClientKey
import com.fivegmag.a5gmsmediasessionhandler.models.ClientSessionData
import com.fivegmag.a5gmsmediasessionhandler.network.IServiceAccessInformationApi
import com.fivegmag.a5gmsmediasessionhandler.service.IncomingMessageHandler
import com.fivegmag.a5gmsmediasessionhandler.service.OutgoingMessageHandler
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.util.Properties

/**
 * The draw of samplePercentage and the metrics collection job (clause 4.9.2 of TS 26.512, clause 5.3.5.1 of TS 26.510): a job is requested from the Media
 * Player only for a configuration that the draw selects. Rows 6effdf2a871d, 8769d565ba7c, 4228cc69facc and 97c2522f118f of the board (ProjectTrackers issue 72).
 */
class QoeMetricsJobDrawUnitTest {
    private val af = MediaAfDouble()
    private val sessions = HashMap<Int, ClientSessionData>()
    private val outgoing: OutgoingMessageHandler = mockk(relaxed = true)
    private val recorder = BundleRecorder()
    private val handler = IncomingMessageHandler(sessions, outgoing)
    private val replyTo = Messenger(null as Handler?)
    private val clientId = ClientKey.of(edgeMessage(SessionHandlerMessageTypes.STATUS_MESSAGE, replyTo))
    private val entry get() = ServiceListEntry("ps1", "service", arrayListOf(EntryPoint(af.apiRoot + "/content/clip.mpd", ContentTypes.DASH, null)))

    @Before
    fun start() {
        recorder.start()
        handler.initialize(Properties().apply { setProperty("defaultServiceAccessInformationTimerInterval", "3600") })
        sessions[clientId] = ClientSessionData(replyTo)
        val data = sessions[clientId]!!.serviceAccessInformationSessionData
        data.api = Retrofit.Builder().addConverterFactory(GsonConverterFactory.create()).client(OkHttpClient()).baseUrl(af.baseUrl).build().create(IServiceAccessInformationApi::class.java)
        data.m5BaseUrl = af.baseUrl
    }

    @After
    fun stop() {
        handler.reset()
        recorder.stop()
        af.close()
    }

    private fun metrics(id: String, percentage: Int) =
        """{"metricsReportingConfigurationId":"$id","serverAddresses":["${af.baseUrl}"],"scheme":"urn:3GPP:ns:PSS:DASH:QM10","samplingPeriod":1000,
        "metrics":["urn:3GPP:ns:PSS:DASH:QM10#BufferLevel"],"samplePercentage":$percentage}"""

    private fun begin(vararg configurations: String): PlaybackRequest {
        af.answer("GET", "service-access-information/ps1", MediaAfDouble.Response(200, """{"provisioningSessionId":"ps1","clientMetricsReportingConfigurations":[${configurations.joinToString(",")}]}"""))
        assertTrue(runBlocking { handler.startMediaDeliverySession(entry, clientId, replyTo) })
        return recorder.values["playbackRequest"] as PlaybackRequest
    }

    private fun ready() {
        val msg = edgeMessage(SessionHandlerMessageTypes.STATUS_MESSAGE, replyTo)
        every { msg.data.getString("playbackState", "") } returns PlayerStates.READY
        handler.IncomingHandler().handleMessage(msg)
    }

    // Clause 4.9.2 of TS 26.512: "The Media Session Handler shall first determine whether metrics from this session shall be reported. The determination
    // shall be based on the samplePercentage attribute", and "If metrics are reported for the session, the Media Session Handler shall request the Media Player to
    // create a metrics collection job"
    @Test
    fun case_6effdf2a871d_8769d565ba7c_4228cc69facc_97c2522f118f_6b67d85bff94_789e24a835ae_aJobIsRequestedOnlyForAConfigurationThatTheDrawSelectsAndTheDrawIsMadeWhenTheSessionStarts() {
        val playback = begin(metrics("selected", 100), metrics("left-out", 0))
        assertEquals(listOf("selected"), playback.qoeMetricsRequests.map { it.metricsReportingConfigurationId })
        ready()
        assertTrue(sessions[clientId]!!.qoeMetricsReportingSessionData["selected"]!!.selected)
        assertFalse(sessions[clientId]!!.qoeMetricsReportingSessionData["left-out"]!!.selected)
        verify(exactly = 1) { outgoing.sendNotification(SessionHandlerEvents.MetricsReporting.METRICS_REPORTING_ACTIVATED, any(), replyTo) }
    }
}
