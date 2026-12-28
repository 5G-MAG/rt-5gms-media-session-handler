package com.fivegmag.a5gmsmediasessionhandler

import android.os.Handler
import android.os.Messenger
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerMessageTypes
import com.fivegmag.a5gmscommonlibrary.models.EntryPoint
import com.fivegmag.a5gmscommonlibrary.models.ServiceListEntry
import com.fivegmag.a5gmsmediasessionhandler.controller.MbsClient
import com.fivegmag.a5gmsmediasessionhandler.controller.MbsClients
import com.fivegmag.a5gmsmediasessionhandler.controller.NoMbsClient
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
 * A media delivery session whose Service Access Information has the external service identifier of an MBS User Service invokes the MBS Client
 * (clause 4.9.2.5 of TS 26.501) and the end of the session deactivates the service; without MBS Client the session starts as it does without the
 * identifier (cases c37207744681, 849d31be8779 and 28584701be6f of ProjectTrackers issue 128, 3be70964fdcf of issue 270 and 36808f8c98d7 of issue 391).
 */
class MbsSessionStartUnitTest {
    private val af = MediaAfDouble()
    private val calls = ArrayList<String>()
    private val mbs = object : MbsClient {
        override fun activateUserService(externalServiceId: String): Boolean {
            calls.add("activate($externalServiceId)")
            return true
        }

        override fun deactivateUserService(externalServiceId: String) {
            calls.add("deactivate($externalServiceId)")
        }
    }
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
            MediaAfDouble.Response(200, """{"provisioningSessionId": "ps1", "streamingAccess": {"mbsExternalServiceIdentifier": "com.example.service"}}""")
        )
    }

    @After
    fun stop() {
        MbsClients.current = NoMbsClient
        handler.reset()
        af.close()
    }

    private fun begin() = runBlocking { handler.startMediaDeliverySession(entry, 1, replyTo) }

    @Test
    fun case_356831e73d7e_6b278c7fd93f_theMbsClientIsInvokedWhenTheSessionStarts() {
        MbsClients.current = mbs
        assertTrue(begin())
        assertEquals(listOf("activate(com.example.service)"), calls)
    }

    @Test
    fun theEndOfTheSessionDeactivatesTheService() {
        MbsClients.current = mbs
        assertTrue(begin())
        handler.endReplacedSession(1, replyTo)
        assertEquals(listOf("activate(com.example.service)", "deactivate(com.example.service)"), calls)
    }

    @Test
    fun withoutAnMbsClientTheSessionStartsAsItDoesWithoutTheIdentifier() {
        assertTrue(begin())
        verify(exactly = 1) { outgoing.sendMessage(SessionHandlerMessageTypes.TRIGGER_PLAYBACK, any(), replyTo) }
        assertEquals(emptyList<String>(), calls)
    }
}
