package com.fivegmag.a5gmsmediasessionhandler

import android.os.Handler
import android.os.Messenger
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerEvents
import com.fivegmag.a5gmscommonlibrary.models.ServiceListEntry
import com.fivegmag.a5gmsmediasessionhandler.models.ClientSessionData
import com.fivegmag.a5gmsmediasessionhandler.network.IServiceAccessInformationApi
import com.fivegmag.a5gmsmediasessionhandler.service.IncomingMessageHandler
import com.fivegmag.a5gmsmediasessionhandler.service.OutgoingMessageHandler
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.util.Properties

/**
 * "The Provisioning Session refers to the time period during which the 5GMSu Client is permitted to upload stream media content" (clause 6.1 of TS 26.501
 * V19.4.0). The Media AF destroys the Provisioning Session at the end of that period, and its Service Access Information is no longer there when the Media
 * Session Handler checks for an update. Implementation choice (the specification is silent): an answer 404 or 410 to such a check ends the media delivery
 * session (it is released and SESSION_HANDLING_TERMINATED is sent, table 11.2.3-2 of TS 26.510 V19.2.0), so that nothing more is uploaded; an answer to the
 * first request is not the end of a period that has begun. Case d527a22695ef of ProjectTrackers issue 443.
 */
class ProvisioningSessionEndUnitTest {
    private val af = MediaAfDouble()
    private val sessions = HashMap<Int, ClientSessionData>()
    private val outgoing = mockk<OutgoingMessageHandler>(relaxed = true)
    private val handler = IncomingMessageHandler(sessions, outgoing)
    private val replyTo = Messenger(null as Handler?)
    private val m5 = "service-access-information/ps1"
    private val sai = """{"provisioningSessionId": "ps1", "provisioningSessionType": "MS_UPLINK", "streamingAccess": {"entryPoints": [{"locator": "http://127.0.0.1:9/ingest/"}]}}"""

    @Before
    fun start() {
        handler.initialize(Properties().apply { setProperty("defaultServiceAccessInformationTimerInterval", "1") })
        sessions[1] = ClientSessionData(replyTo)
        val data = sessions[1]!!.serviceAccessInformationSessionData
        data.api = Retrofit.Builder().addConverterFactory(GsonConverterFactory.create()).client(OkHttpClient()).baseUrl(af.baseUrl).build()
            .create(IServiceAccessInformationApi::class.java)
        data.m5BaseUrl = af.baseUrl
        af.answer("GET", m5, MediaAfDouble.Response(200, sai))
    }

    @After
    fun stop() {
        handler.reset()
        af.close()
    }

    private fun begin() = runBlocking { handler.startMediaDeliverySession(ServiceListEntry("ps1", "service", null), 1, replyTo) }

    private fun terminated(times: Int, timeoutMs: Long) =
        verify(exactly = times, timeout = timeoutMs) { outgoing.sendNotification(SessionHandlerEvents.Notification.SESSION_HANDLING_TERMINATED, any(), replyTo) }

    @Test
    fun case_d527a22695ef_aCheckThatFindsTheProvisioningSessionGoneEndsTheMediaDeliverySession() {
        assertTrue(begin())
        assertNotNull(sessions[1]!!.generalStatus)
        af.answer("GET", m5, MediaAfDouble.Response(404))
        terminated(1, 8000)
        assertNull(sessions[1]!!.generalStatus)
    }

    @Test
    fun case_d527a22695ef_anAnswerOfGoneEndsItToo() {
        assertTrue(begin())
        af.answer("GET", m5, MediaAfDouble.Response(410))
        terminated(1, 8000)
        assertNull(sessions[1]!!.generalStatus)
    }

    // a check that finds the information unchanged or fails for another reason does not end the session
    @Test
    fun case_d527a22695ef_anotherAnswerDoesNotEndIt() {
        assertTrue(begin())
        af.answer("GET", m5, MediaAfDouble.Response(500))
        Thread.sleep(2500)
        terminated(0, 1)
        assertNotNull(sessions[1]!!.generalStatus)
    }

    // the first request is no check on a period that has begun: the session does not start, and nothing is terminated
    @Test
    fun case_d527a22695ef_aProvisioningSessionThatIsNotThereAtTheStartDoesNotStartTheSession() {
        af.answer("GET", m5, MediaAfDouble.Response(404))
        assertTrue(!begin())
        terminated(0, 1)
    }
}
