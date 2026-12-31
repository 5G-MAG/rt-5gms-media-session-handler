package com.fivegmag.a5gmsmediasessionhandler

import android.os.Bundle
import android.os.Handler
import android.os.Messenger
import android.os.Parcelable
import com.fivegmag.a5gmscommonlibrary.helpers.CmcdSchemes
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerMessageTypes
import com.fivegmag.a5gmscommonlibrary.models.EntryPoint
import com.fivegmag.a5gmscommonlibrary.models.ServiceListEntry
import com.fivegmag.a5gmscommonlibrary.session.PlaybackRequest
import com.fivegmag.a5gmsmediasessionhandler.controller.ImplicitLaunch
import com.fivegmag.a5gmsmediasessionhandler.models.ClientSessionData
import com.fivegmag.a5gmsmediasessionhandler.network.IServiceAccessInformationApi
import com.fivegmag.a5gmsmediasessionhandler.service.IncomingMessageHandler
import com.fivegmag.a5gmsmediasessionhandler.service.OutgoingMessageHandler
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.unmockkConstructor
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.util.Properties

/**
 * Step 4 of the procedure for client data collection reported in band (clause 5.13.2 of the 5G Media Streaming architecture specification), which the row 4edcac203763 of
 * the board describes: "Using a suitable interaction at reference point M11d, the Media Session Handler interrogates the Media Player at reference point M11d on its capability
 * to perform client data collection and in-band reporting at reference point M4d and instructs the player to enable client data collection and in-band reporting, including a
 * session identifier." What the Media Session Handler does is seen in the playback request that it gives the Media Player when the media delivery session starts, with
 * the real message handler and a Media AF double that serves the Service Access Information. The row is judged implemented; the test proves the part of it that exists, the
 * instruction to enable client data collection and in-band reporting with the media delivery session identifier. The interrogation of a capability to perform client data
 * collection is not in the code, and the table of the Media Player capabilities (table 13.2.4-2 of the Media Session Handling specification) has only CAPABILITY_L4S and
 * CAPABILITY_QOS, so there is no capability of that name to interrogate; nothing is asserted about it.
 */
class ClientDataReportingInstructionRowUnitTest {
    private val af = MediaAfDouble()
    private val sessions = HashMap<Int, ClientSessionData>()
    private val outgoing = mockk<OutgoingMessageHandler>(relaxed = true)
    private val handler = IncomingMessageHandler(sessions, outgoing)
    private val replyTo = Messenger(null as Handler?)
    private val locator = "https://media.example/live/manifest.m3u8"
    private val entry = ServiceListEntry("ps1", "service", arrayListOf(EntryPoint(locator, "application/x-mpegURL", null)))
    private val cmcd = CmcdSchemes.REQUEST

    @Before
    fun start() {
        handler.initialize(Properties().apply { setProperty("defaultServiceAccessInformationTimerInterval", "3600") })
        sessions[1] = ClientSessionData(replyTo)
        val data = sessions[1]!!.serviceAccessInformationSessionData
        val retrofit = Retrofit.Builder().addConverterFactory(GsonConverterFactory.create()).client(OkHttpClient()).baseUrl(af.baseUrl).build()
        data.api = retrofit.create(IServiceAccessInformationApi::class.java)
        data.m5BaseUrl = af.baseUrl
        // a client data reporting configuration of the CMCD scheme of the request class, for all clients (samplePercentage 100), with the CMCD keys that it names
        af.answer(
            "GET", "service-access-information/ps1", MediaAfDouble.Response(
                200,
                """{"provisioningSessionId":"ps1","clientMetricsReportingConfigurations":[{"metricsReportingConfigurationId":"cmcd-1","serverAddresses":[],"scheme":"$cmcd","samplingPeriod":1000,"metrics":["bl","mtp"],"samplePercentage":100.0}]}"""
            )
        )
    }

    @After
    fun stop() {
        unmockkConstructor(Bundle::class)
        handler.reset()
        af.close()
    }

    /** The PlaybackRequest that the Media Session Handler puts in the Bundle of TRIGGER_PLAYBACK (the Bundle of the unit tests keeps nothing) */
    private fun recordPlaybackRequests(requests: ArrayList<PlaybackRequest>) {
        mockkConstructor(Bundle::class)
        every { anyConstructed<Bundle>().putParcelable(any(), any<Parcelable>()) } answers {
            (secondArg<Parcelable>() as? PlaybackRequest)?.let { requests.add(it) }
        }
    }

    // Step 4: the Media Session Handler "instructs the player to enable client data collection and in-band reporting, including a session identifier". The instruction is the
    // playback request that triggers the Media Player: it carries the client data reporting configuration of the Service Access Information (the CMCD scheme and the keys), the
    // mode of in-band reporting that the 3GPP Service URL asked for (cmcd-headers) and the media delivery session identifier, which the Media Player reports as the CMCD sid
    // key. The Media Session Handler asks the Media Player for no metrics report of the CMCD scheme over M11d, since the reporting is in band at reference point M4d
    @Test
    fun case_4edcac203763_thePlaybackRequestInstructsTheMediaPlayerToReportClientDataInBandWithTheMediaDeliverySessionIdentifier() {
        val requests = ArrayList<PlaybackRequest>()
        recordPlaybackRequests(requests)
        val launch = ImplicitLaunch.prepare("http://launch.3gppservices.org/ms/ps1?content-type=application%2Fx-mpegURL&client-data-reporting-mode=cmcd-headers").launch!!
        assertTrue(runBlocking { handler.startMediaDeliverySession(entry, 1, replyTo, launch = launch) })
        verify(exactly = 1) { outgoing.sendMessage(SessionHandlerMessageTypes.TRIGGER_PLAYBACK, any(), replyTo) }

        val request = requests.single()
        assertEquals(listOf(locator), request.entryPoints.map { it.locator })
        assertEquals(sessions[1]!!.mediaDeliverySessionId, request.mediaDeliverySessionIdentifier)
        assertEquals(listOf(cmcd), request.qoeMetricsRequests.map { it.scheme })
        assertEquals(listOf("cmcd-1"), request.qoeMetricsRequests.map { it.metricsReportingConfigurationId })
        assertEquals(listOf("bl", "mtp"), request.qoeMetricsRequests.single().metrics)
        assertEquals("cmcd-headers", request.clientDataReportingMode)
        verify(exactly = 0) { outgoing.sendMessage(SessionHandlerMessageTypes.GET_QOE_METRICS_REPORT, any(), any()) }
    }
}
