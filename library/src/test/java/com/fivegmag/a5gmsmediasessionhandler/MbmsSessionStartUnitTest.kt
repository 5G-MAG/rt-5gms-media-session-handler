package com.fivegmag.a5gmsmediasessionhandler

import android.os.Handler
import android.os.Messenger
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerMessageTypes
import com.fivegmag.a5gmscommonlibrary.models.EntryPoint
import com.fivegmag.a5gmscommonlibrary.models.ServiceListEntry
import com.fivegmag.a5gmsmediasessionhandler.controller.MbmsClients
import com.fivegmag.a5gmsmediasessionhandler.controller.NoMbmsClient
import com.fivegmag.a5gmsmediasessionhandler.models.ClientSessionData
import com.fivegmag.a5gmsmediasessionhandler.network.IServiceAccessInformationApi
import com.fivegmag.a5gmsmediasessionhandler.service.IncomingMessageHandler
import com.fivegmag.a5gmsmediasessionhandler.service.OutgoingMessageHandler
import io.mockk.mockk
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
}
