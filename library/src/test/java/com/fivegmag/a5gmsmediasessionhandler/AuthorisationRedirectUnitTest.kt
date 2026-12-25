package com.fivegmag.a5gmsmediasessionhandler

import android.os.Bundle
import android.os.Handler
import android.os.Messenger
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerBundleKeys
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerEvents
import com.fivegmag.a5gmscommonlibrary.models.ServiceListEntry
import com.fivegmag.a5gmsmediasessionhandler.controller.ServiceAccessInformationController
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
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.util.Properties

/**
 * The authorisation flow of the uplink procedures (clause 6.3.3.3 of TS 26.501 V19.4.0): "The 5GMSu AF sends a redirect to the Media Session Handler,
 * which is forwarded to the 5GMSu-Aware Application." Implementation choice (the specification is silent): the redirect (an answer 301, 302, 303, 307 or
 * 308 with a Location to the request for the Service Access Information) is not followed by the Media Session Handler; the application gets the event
 * ERROR_SESSION_HANDLING with the Location in the additional payload AUTHORISATION_REDIRECT_URL. Case 6528f37e0c1e of ProjectTrackers issue 189.
 */
class AuthorisationRedirectUnitTest {
    private val af = MediaAfDouble()
    private val retrofitBuilder = Retrofit.Builder().addConverterFactory(GsonConverterFactory.create()).client(OkHttpClient())
    private val sessions = HashMap<Int, ClientSessionData>()
    private val controller = ServiceAccessInformationController(sessions, retrofitBuilder)
    private val entry = ServiceListEntry("ps1", "service", null)
    private val path = "service-access-information/ps1"
    private val authorise = "http://auth.example.invalid/authorize?service=ps1"
    private val handed = ArrayList<Pair<Int, String>>()

    init {
        controller.initialize(Properties().apply { setProperty("defaultServiceAccessInformationTimerInterval", "3600") })
        controller.onAuthorisationRedirect = { client, url -> handed.add(client to url) }
        sessions[1] = ClientSessionData(Messenger(null as Handler?))
        controller.setM5Endpoint(1, af.baseUrl)
    }

    @After
    fun stop() {
        sessions.keys.forEach { controller.stopUpdateTimer(it) }
        unmockkConstructor(Bundle::class)
        af.close()
    }

    private fun acquire() = runBlocking { controller.updateServiceAccessInformation(entry, 1) }

    @Test
    fun case_6528f37e0c1e_aRedirectIsHandedOverAndNotFollowed() {
        for (code in listOf(301, 302, 303, 307, 308)) {
            handed.clear()
            af.answer("GET", path, MediaAfDouble.Response(code, location = authorise))
            assertNull(acquire())
            assertEquals(listOf(1 to authorise), handed)
        }
    }

    // a redirect to the Media AF itself is not followed either: the request goes once
    @Test
    fun case_6528f37e0c1e_theRedirectIsNotFollowedWhereverItPoints() {
        af.answer("GET", path, MediaAfDouble.Response(302, location = af.baseUrl + "elsewhere"))
        af.answer("GET", "elsewhere", MediaAfDouble.Response(200, """{"provisioningSessionId":"ps1","provisioningSessionType":"MS_UPLINK"}"""))
        assertNull(acquire())
        assertEquals(1, af.requests.size)
        assertEquals(listOf(1 to af.baseUrl + "elsewhere"), handed)
    }

    @Test
    fun case_6528f37e0c1e_anAnswerWithoutARedirectHandsNothingOver() {
        af.answer("GET", path, MediaAfDouble.Response(200, """{"provisioningSessionId":"ps1","provisioningSessionType":"MS_UPLINK"}"""))
        assertEquals("ps1", acquire()!!.provisioningSessionId)
        assertTrue(handed.isEmpty())
    }

    @Test
    fun case_6528f37e0c1e_anAnswerThatIsNotFoundHandsNothingOver() {
        af.answer("GET", path, MediaAfDouble.Response(404))
        assertNull(acquire())
        assertTrue(handed.isEmpty())
    }

    // the handler forwards it to the application: ERROR_SESSION_HANDLING with the media delivery session identifier and the URL
    @Test
    fun case_6528f37e0c1e_theApplicationIsToldWithTheUrl() {
        val outgoing = mockk<OutgoingMessageHandler>(relaxed = true)
        val handler = IncomingMessageHandler(sessions, outgoing)
        handler.initialize(Properties().apply { setProperty("defaultServiceAccessInformationTimerInterval", "3600") })
        val messenger = sessions[1]!!.messenger
        mockkConstructor(Bundle::class)
        val strings = HashMap<String, String?>()
        every { anyConstructed<Bundle>().putString(any(), any()) } answers { strings[firstArg()] = secondArg(); Unit }
        handler.forwardAuthorisationRedirect(1, authorise)
        verify(exactly = 1) { outgoing.sendNotification(SessionHandlerEvents.Error.ERROR_SESSION_HANDLING, any(), messenger) }
        assertEquals(authorise, strings[SessionHandlerBundleKeys.AUTHORISATION_REDIRECT_URL])
        handler.reset()
    }
}
