package com.fivegmag.a5gmsmediasessionhandler

import android.os.Handler
import android.os.Messenger
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerMessageTypes
import com.fivegmag.a5gmscommonlibrary.models.EntryPoint
import com.fivegmag.a5gmscommonlibrary.models.ServiceAccessInformation
import com.fivegmag.a5gmscommonlibrary.models.ServiceListEntry
import com.fivegmag.a5gmsmediasessionhandler.controller.QoeMetricsReportingController
import com.fivegmag.a5gmsmediasessionhandler.eventbus.ServiceAccessInformationUpdatedEvent
import com.google.gson.Gson
import com.fivegmag.a5gmsmediasessionhandler.controller.MbmsClients
import com.fivegmag.a5gmsmediasessionhandler.controller.MbmsStreamingClient
import com.fivegmag.a5gmsmediasessionhandler.controller.NoMbmsClient
import com.fivegmag.a5gmsmediasessionhandler.models.ClientSessionData
import com.fivegmag.a5gmsmediasessionhandler.network.IServiceAccessInformationApi
import com.fivegmag.a5gmsmediasessionhandler.service.IncomingMessageHandler
import com.fivegmag.a5gmsmediasessionhandler.service.OutgoingMessageHandler
import android.os.Bundle
import android.os.Parcelable
import com.fivegmag.a5gmscommonlibrary.session.PlaybackRequest
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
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
 * A media delivery session whose Service Access Information has the eMBMS Service Announcement Locator invokes the MBMS Client (clause 4.6.2.5 of
 * TS 26.501) and the end of the session releases it; without MBMS Client the session starts as it does without a locator (cases 44b7f7e7d09f,
 * 08f88f9ddb0d, 1efa911c61de and bd4fef9cd30e of ProjectTrackers issues 96 and 101).
 */
class MbmsSessionStartUnitTest {
    private val af = MediaAfDouble()
    private val mbms = FakeMbmsClient()
    private val sessions = HashMap<Int, ClientSessionData>()
    private val outgoing = mockk<OutgoingMessageHandler>(relaxed = true)
    private val handler = IncomingMessageHandler(sessions, outgoing)
    private val replyTo = Messenger(null as Handler?)
    private val entry = ServiceListEntry("ps1", "service", arrayListOf(EntryPoint("https://media.example/live/manifest.m3u8", "application/x-mpegURL", null)))

    @Before
    fun start() {
        handler.initialize(Properties().apply { setProperty("defaultServiceAccessInformationTimerInterval", "3600") })
        sessions[1] = ClientSessionData(replyTo)
        val data = sessions[1]!!.serviceAccessInformationSessionData
        data.api = Retrofit.Builder().addConverterFactory(GsonConverterFactory.create()).client(OkHttpClient()).baseUrl(af.baseUrl).build()
            .create(IServiceAccessInformationApi::class.java)
        data.m5BaseUrl = af.baseUrl
        af.answer(
            "GET", "service-access-information/ps1",
            MediaAfDouble.Response(200, """{"provisioningSessionId": "ps1", "streamingAccess": {"eMBMSServiceAnnouncementLocator": "https://bmsc.example/usd.xml"}}""")
        )
    }

    @After
    fun stop() {
        unmockkConstructor(Bundle::class)
        MbmsClients.current = NoMbmsClient
        handler.reset()
        af.close()
    }

    private fun begin() = runBlocking { handler.startMediaDeliverySession(entry, 1, replyTo) }

    @Test
    fun theMbmsClientIsInvokedWhenTheSessionStarts() {
        MbmsClients.current = mbms
        assertTrue(begin())
        assertEquals(listOf("registerStreamingApp", "addSA", "getStreamingServices", "startStreamingService"), mbms.names())
        assertEquals("addSA(https://bmsc.example/usd.xml, null)", mbms.calls[1])
    }

    @Test
    fun theEndOfTheSessionReleasesTheMbmsClient() {
        MbmsClients.current = mbms
        assertTrue(begin())
        handler.endReplacedSession(1, replyTo)
        assertEquals(listOf("stopStreamingService", "deregisterStreamingApp"), mbms.names().takeLast(2))
    }

    @Test
    fun withoutAnMbmsClientTheSessionStartsAsItDoesWithoutALocator() {
        assertTrue(begin())
        verify(exactly = 1) { outgoing.sendMessage(SessionHandlerMessageTypes.TRIGGER_PLAYBACK, any(), replyTo) }
        assertEquals(emptyList<String>(), mbms.calls)
    }

    // ---- the metrics that the MBMS Client collects follow the client metrics reporting configurations (clause 5.10.4 of TS 26.501, steps 8 and 10)

    private fun configuration(id: String, metrics: String, interval: Int? = null, scheme: String = "urn:3GPP:ns:PSS:DASH:QM10") =
        """{"metricsReportingConfigurationId":"$id","serverAddresses":[],"scheme":"$scheme","samplingPeriod":1000,"metrics":$metrics""" +
            (interval?.let { ""","reportingInterval":$it""" } ?: "") + "}"

    private fun answerWith(vararg configurations: String) = af.answer(
        "GET", "service-access-information/ps1",
        MediaAfDouble.Response(
            200,
            """{"provisioningSessionId": "ps1", "streamingAccess": {"eMBMSServiceAnnouncementLocator": "https://bmsc.example/usd.xml"}, "clientMetricsReportingConfigurations": [${configurations.joinToString(",")}]}"""
        )
    )

    @Test
    fun case_47f71e928883_theSessionConfiguresTheMbmsClientForTheMetricsOfTheConfigurations() {
        answerWith(
            configuration("c1", """["BufferLevel","HttpList"]""", 3600),
            configuration("c2", """["BufferLevel","RepSwitchList"]""")
        )
        MbmsClients.current = mbms
        assertTrue(begin())
        assertEquals(listOf("startStreamingService(svc-1)", "metricsCollection(true, [BufferLevel, HttpList, RepSwitchList])"), mbms.calls.takeLast(2))
    }

    @Test
    fun case_47f71e928883_theConfigurationsOfCmcdAreForThePlayerAndNotForTheMbmsClient() {
        answerWith(configuration("c1", """["sid"]""", scheme = com.fivegmag.a5gmscommonlibrary.helpers.CmcdSchemes.SESSION))
        MbmsClients.current = mbms
        assertTrue(begin())
        assertEquals(emptyList<String>(), mbms.names().filter { it == "metricsCollection" })
    }

    @Test
    fun case_47f71e928883_withoutConfigurationsTheMbmsClientIsNotConfiguredForMetrics() {
        MbmsClients.current = mbms
        assertTrue(begin())
        assertEquals(emptyList<String>(), mbms.names().filter { it == "metricsCollection" })
    }

    private fun sai(metrics: String?): ServiceAccessInformation = Gson().fromJson(
        """{"provisioningSessionId":"ps1","clientMetricsReportingConfigurations":[${metrics?.let { configuration("c1", it) } ?: ""}]}""",
        ServiceAccessInformation::class.java
    )

    private fun updateOfTheConfigurations(previous: ServiceAccessInformation, updated: ServiceAccessInformation) {
        val field = IncomingMessageHandler::class.java.getDeclaredField("qoeMetricsReportingController").also { it.isAccessible = true }
        val qoe = field.get(handler) as QoeMetricsReportingController
        sessions[1]!!.serviceAccessInformationSessionData.serviceAccessInformation = updated
        qoe.handleServiceAccessInformationChanges(ServiceAccessInformationUpdatedEvent(1, previous, updated))
    }

    @Test
    fun case_47f71e928883_anUpdateOfTheConfigurationsIsGivenToTheMbmsClient() {
        answerWith(configuration("c1", """["BufferLevel"]"""))
        MbmsClients.current = mbms
        assertTrue(begin())
        updateOfTheConfigurations(sai("""["BufferLevel"]"""), sai("""["BufferLevel","HttpList"]"""))
        assertEquals("metricsCollection(true, [BufferLevel, HttpList])", mbms.calls.last())
        updateOfTheConfigurations(sai("""["BufferLevel","HttpList"]"""), sai(null))
        assertEquals("metricsCollection(false, [])", mbms.calls.last())
    }

    // ---- the manifest of the MBMS Client is the Media Entry Point that the Media Player gets (clause 4.13 of TS 26.512, clause 5.10.2 of TS 26.501 step 12)

    /** What the Media Session Handler puts in the Bundles: the PlaybackRequest of TRIGGER_PLAYBACK and the strings of the notifications (the Bundle of the unit tests keeps nothing) */
    private fun recordBundles(requests: ArrayList<PlaybackRequest>, strings: HashMap<String, String?>) {
        mockkConstructor(Bundle::class)
        every { anyConstructed<Bundle>().putParcelable(any(), any<Parcelable>()) } answers {
            (secondArg<Parcelable>() as? PlaybackRequest)?.let { requests.add(it) }
        }
        every { anyConstructed<Bundle>().putString(any(), any()) } answers { strings[firstArg()] = secondArg() }
    }

    // TS 26.501 clause 5.10.2, step 12: the Media Session Handler provides the MPD URL to the Media Player directly (TRIGGER_PLAYBACK) and to the application (the notification)
    @Test
    fun case_797f961b0fba_0f8fe2b5702c_theMediaPlayerGetsTheManifestOfTheMbmsClient() {
        val requests = ArrayList<PlaybackRequest>()
        val strings = HashMap<String, String?>()
        recordBundles(requests, strings)
        mbms.services = listOf(MbmsStreamingClient.StreamingServiceInfo("svc-1", "class", listOf("application/vnd.apple.mpegurl" to "http://127.0.0.1/m.m3u8")))
        MbmsClients.current = mbms
        assertTrue(begin())
        // directly to the Media Player: the message of the playback request
        verify(exactly = 1) { outgoing.sendMessage(SessionHandlerMessageTypes.TRIGGER_PLAYBACK, any(), replyTo) }
        assertEquals(1, requests.size)
        assertEquals(listOf("http://127.0.0.1/m.m3u8"), requests[0].entryPoints.map { it.locator })
        assertEquals("http://127.0.0.1/m.m3u8", strings[com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerBundleKeys.MEDIA_ENTRY_POINT_URL])
    }

    @Test
    fun case_56ad684410a7_withoutTheMbmsUserServiceTheManifestRequestGoesToTheMediaAsOverM4d() {
        val requests = ArrayList<PlaybackRequest>()
        val strings = HashMap<String, String?>()
        recordBundles(requests, strings)
        assertTrue(begin()) // no MBMS Client on the device
        assertEquals(listOf("https://media.example/live/manifest.m3u8"), requests[0].entryPoints.map { it.locator })
        assertEquals("https://media.example/live/manifest.m3u8", strings[com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerBundleKeys.MEDIA_ENTRY_POINT_URL])
    }
}
