package com.fivegmag.a5gmsmediasessionhandler

import android.os.Bundle
import android.os.Handler
import android.os.Messenger
import android.os.Parcelable
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerMessageTypes
import com.fivegmag.a5gmscommonlibrary.models.EntryPoint
import com.fivegmag.a5gmscommonlibrary.models.ServiceListEntry
import com.fivegmag.a5gmscommonlibrary.session.PlaybackRequest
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.util.Properties

/**
 * The start of a media delivery session by an edge-enabled Media Session Handler (clause 8.1 of TS 26.501): when the Service Access Information
 * carries a Client Edge Resources Configuration the discovery of edge resources comes before the playback request, whatever its outcome; a
 * session without the configuration asks no Edge Configuration Server, and the end of the session ends the registration of the EEC (case
 * f2178a6ba04f, 42a4ecb0102c and 8135333307dd of ProjectTrackers issue 249).
 */
class EdgeSessionStartUnitTest {
    private val af = MediaAfDouble()
    private val ecs = EdgeServerDouble()
    private val ees = EdgeServerDouble()
    private val sessions = HashMap<Int, ClientSessionData>()
    private val outgoing = mockk<OutgoingMessageHandler>(relaxed = true)
    private val handler = IncomingMessageHandler(sessions, outgoing)
    private val replyTo = Messenger(null as Handler?)
    private val entry = ServiceListEntry("ps1", "service", arrayListOf(EntryPoint("https://media.example/live/manifest.m3u8", "application/x-mpegURL", null)))
    private val edge = """"clientEdgeResourcesConfiguration": {"easDiscoveryTemplate": {"easType": "5GMS AS"}}"""

    @Before
    fun start() {
        handler.initialize(Properties().apply {
            setProperty("defaultServiceAccessInformationTimerInterval", "3600")
            setProperty("edgeConfigurationServer", ecs.apiRoot)
            setProperty("edgeEecId", "eec-1")
        })
        sessions[1] = ClientSessionData(replyTo)
        val data = sessions[1]!!.serviceAccessInformationSessionData
        val retrofit = Retrofit.Builder().addConverterFactory(GsonConverterFactory.create()).client(OkHttpClient()).baseUrl(af.baseUrl).build()
        data.api = retrofit.create(IServiceAccessInformationApi::class.java)
        data.m5BaseUrl = af.baseUrl
        ecs.answer("POST", "/eecs-serviceprovisioning/v1/request", EdgeServerDouble.Response(200, """{"ednCnfgInfo": [{"eess": [{"eesId": "ees-1", "endPt": {"uri": "${ees.apiRoot}"}, "eecRegConf": true}]}]}"""))
        ees.answer("POST", "/eees-eecregistration/v1/registrations", EdgeServerDouble.Response(201, """{"eecId": "eec-1", "eecCntxId": "ctx-1"}""", "${ees.apiRoot}/eees-eecregistration/v1/registrations/ctx-1"))
        ees.answer("POST", "/eees-easdiscovery/v1/eas-profiles/request-discovery", EdgeServerDouble.Response(200, """{"discoveredEas": [{"eas": {"easId": "5gms-as", "endPt": {"fqdn": "eas1.example"}}}]}"""))
        ees.answer("DELETE", "/eees-eecregistration/v1/registrations/ctx-1", EdgeServerDouble.Response(204))
    }

    @After
    fun stop() {
        unmockkConstructor(Bundle::class)
        handler.reset()
        af.close()
        ecs.close()
        ees.close()
    }

    private fun serviceAccessInformation(extra: String?) =
        af.answer("GET", "service-access-information/ps1", MediaAfDouble.Response(200, """{"provisioningSessionId": "ps1"${extra?.let { ", $it" } ?: ""}}"""))

    private fun begin() = runBlocking { handler.startMediaDeliverySession(entry, 1, replyTo) }

    private fun playbackRequested() = verify(exactly = 1) { outgoing.sendMessage(SessionHandlerMessageTypes.TRIGGER_PLAYBACK, any(), replyTo) }

    @Test
    fun case_8b955c8a36b9_edgeResourcesAreDiscoveredBeforeThePlaybackIsRequested() {
        serviceAccessInformation(edge)
        assertTrue(begin())
        assertEquals(1, ecs.requests.size)
        assertEquals(listOf("/eees-eecregistration/v1/registrations", "/eees-easdiscovery/v1/eas-profiles/request-discovery"), ees.requests.map { it.path })
        playbackRequested()
    }

    @Test
    fun aSessionWithoutAClientEdgeResourcesConfigurationAsksNoServer() {
        serviceAccessInformation(null)
        assertTrue(begin())
        assertEquals(0, ecs.requests.size)
        assertEquals(0, ees.requests.size)
        playbackRequested()
    }

    @Test
    fun aFailureOfTheEdgeConfigurationServerDoesNotStopTheSession() {
        ecs.answer("POST", "/eecs-serviceprovisioning/v1/request", EdgeServerDouble.Response(500))
        serviceAccessInformation(edge)
        assertTrue(begin())
        assertEquals(1, ecs.requests.size)
        assertEquals(0, ees.requests.size)
        playbackRequested()
    }

    @Test
    fun theEndOfTheSessionRemovesTheRegistrationOfTheEec() {
        serviceAccessInformation(edge)
        assertTrue(begin())
        handler.endReplacedSession(1, replyTo)
        // the registration is removed on a thread of its own, which the caller does not wait for
        val deadline = System.currentTimeMillis() + 5000
        while (ees.requests.none { it.method == "DELETE" } && System.currentTimeMillis() < deadline) Thread.sleep(20)
        assertEquals("/eees-eecregistration/v1/registrations/ctx-1", ees.requests.single { it.method == "DELETE" }.path)
    }

    /** The PlaybackRequest that the Media Session Handler puts in the Bundle of TRIGGER_PLAYBACK (the Bundle of the unit tests keeps nothing) */
    private fun recordPlaybackRequests(requests: ArrayList<PlaybackRequest>) {
        mockkConstructor(Bundle::class)
        every { anyConstructed<Bundle>().putParcelable(any(), any<Parcelable>()) } answers {
            (secondArg<Parcelable>() as? PlaybackRequest)?.let { requests.add(it) }
        }
    }

    // ProjectTrackers issue 149, case c984117586d2: the Media Stream Handler resolves the host name of the Media Entry Point to the selected EAS instance
    @Test
    fun case_c984117586d2_aa2559e28775_thePlaybackRequestCarriesTheRecordOfTheHostNameForTheSelectedEas() {
        ees.answer("POST", "/eees-easdiscovery/v1/eas-profiles/request-discovery", EdgeServerDouble.Response(200, """{"discoveredEas": [{"eas": {"easId": "5gms-as", "endPt": {"ipv4Addrs": ["192.0.2.10"]}}}]}"""))
        val requests = ArrayList<PlaybackRequest>()
        recordPlaybackRequests(requests)
        serviceAccessInformation(edge)
        assertTrue(begin())
        val record = requests.single().hostRecords!!.single()
        assertEquals("media.example", record.hostName)
        assertEquals(listOf("192.0.2.10"), record.addresses)
    }

    @Test
    fun case_c984117586d2_aSessionWithoutEdgeResourcesGivesAPlaybackRequestWithoutRecords() {
        val requests = ArrayList<PlaybackRequest>()
        recordPlaybackRequests(requests)
        serviceAccessInformation(null)
        assertTrue(begin())
        assertNull(requests.single().hostRecords)
    }
}
