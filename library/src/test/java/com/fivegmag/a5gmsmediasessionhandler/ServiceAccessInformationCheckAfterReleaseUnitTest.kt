package com.fivegmag.a5gmsmediasessionhandler

import android.os.Messenger
import com.fivegmag.a5gmscommonlibrary.models.ServiceListEntry
import com.fivegmag.a5gmsmediasessionhandler.controller.ServiceAccessInformationController
import com.fivegmag.a5gmsmediasessionhandler.models.ClientSessionData
import com.fivegmag.a5gmsmediasessionhandler.network.IServiceAccessInformationApi
import com.fivegmag.a5gmsmediasessionhandler.network.OAuthClientCredentials
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.util.Properties
import java.util.concurrent.CountDownLatch

/**
 * The checks for updated Service Access Information (clause 5.3.2.3 of TS 26.510) belong to a media delivery session. When the session ends, no check
 * follows (clause 11.2.2.2: the destroyed session releases its resources and its properties are no longer maintained). A check that was already sent when
 * the session ended is answered by the Media AF afterwards: that answer does not start the checking again, and it does not put the information back
 * into the properties of the session that ended. The Media AF double holds the answer of the check until the test lets it go, so that the order is fixed.
 */
class ServiceAccessInformationCheckAfterReleaseUnitTest {
    private val af = MediaAfDouble()
    private val retrofitBuilder = Retrofit.Builder().addConverterFactory(GsonConverterFactory.create()).client(OkHttpClient())
    private val sessions = HashMap<Int, ClientSessionData>()
    private val controller = ServiceAccessInformationController(sessions, retrofitBuilder)
    private val entry = ServiceListEntry("svc-ext", "content", null)
    private val resource = "service-access-information/svc-ext"
    private val lastModified = "Wed, 21 Oct 2026 07:28:00 GMT"

    init {
        controller.initialize(Properties().apply { setProperty("defaultServiceAccessInformationTimerInterval", "3600") })
        sessions[1] = ClientSessionData(Messenger(null as android.os.Handler?))
        val data = sessions[1]!!.serviceAccessInformationSessionData
        data.api = retrofitBuilder.baseUrl(af.baseUrl).build().create(IServiceAccessInformationApi::class.java)
        data.m5BaseUrl = af.baseUrl
    }

    @After
    fun stop() {
        controller.stopUpdateTimer(1)
        af.close()
    }

    private fun headers(tag: String) = mapOf("Cache-Control" to "max-age=1", "ETag" to tag, "Last-Modified" to lastModified)

    private fun saiJson(provisioningSessionId: String) = """{"provisioningSessionId":"$provisioningSessionId"}"""

    private fun waitForRequests(count: Int, millis: Long): Boolean {
        val end = System.currentTimeMillis() + millis
        while (af.requests.size < count && System.currentTimeMillis() < end) Thread.sleep(20)
        return af.requests.size >= count
    }

    /** The first retrieval, then the check that falls due after the max-age of 1 s and that the Media AF double holds: the request is in flight */
    private fun checkInFlight(answer: MediaAfDouble.Response): CountDownLatch {
        af.answerOnce("GET", resource, MediaAfDouble.Response(200, saiJson("ps1"), headers = headers("\"v1\"")))
        runBlocking { controller.updateServiceAccessInformation(entry, 1) }
        val data = sessions[1]!!.serviceAccessInformationSessionData
        assertNotNull(data.requestTimer)
        val gate = CountDownLatch(1)
        af.answer("GET", resource, answer.copy(gate = gate))
        assertTrue("no check followed the retrieval", waitForRequests(2, 8_000))
        return gate
    }

    // Clause 5.3.2.3 and clause 11.2.2.2: when the session has ended (the Media Stream Handler reports ENDED, which stops the checks), the answer to a check that
    // was already in flight does not arm the timer of the next check, so that no further check goes to the Media AF for a session that is over
    @Test
    fun case_3956f69b3259_c0a062d84710_theAnswerToACheckThatWasInFlightWhenTheSessionEndedDoesNotStartTheChecksAgain() {
        val gate = checkInFlight(MediaAfDouble.Response(304, headers = headers("\"v1\"")))
        val data = sessions[1]!!.serviceAccessInformationSessionData
        controller.stopUpdateTimer(1)
        assertNull(data.requestTimer)
        gate.countDown()
        // the max-age of the answer is 1 s: a timer that was armed again would send the next check within this time
        Thread.sleep(2_500)
        assertEquals("a check went to the Media AF after the end of the session", 2, af.requests.size)
        assertNull("the timer of the next check was armed after the end of the session", data.requestTimer)
    }

    // Clause 11.2.2.2: destroyMediaDeliverySession() releases the resources and the Media Session Handler no longer maintains the properties of the session: the
    // answer of a check that was in flight neither arms the timer again nor puts the Service Access Information (here a changed one) back into the properties
    @Test
    fun case_3956f69b3259_c0a062d84710_theAnswerToACheckThatWasInFlightWhenTheSessionWasDestroyedPutsNothingBackAndStartsNoTimer() {
        val gate = checkInFlight(MediaAfDouble.Response(200, saiJson("ps2"), headers = headers("\"v2\"")))
        val data = sessions[1]!!.serviceAccessInformationSessionData
        controller.resetClientSession(1)
        assertNull(data.requestTimer)
        assertNull(data.serviceAccessInformation)
        gate.countDown()
        Thread.sleep(2_500)
        assertNull("the Service Access Information was put back after the session was destroyed", data.serviceAccessInformation)
        assertNull("the timer of the next check was armed after the session was destroyed", data.requestTimer)
        assertEquals("a check went to the Media AF after the session was destroyed", 2, af.requests.size)
    }

    // RFC 6750 clause 3.1: a check that the Media AF refuses with 401 invalid_token is answered by a new access token and a check again at once. When the session ends
    // while the new token is being obtained, no check is made after it
    @Test
    fun case_3956f69b3259_c0a062d84710_aSessionThatEndsWhileANewTokenIsObtainedMakesNoCheckAfterIt() {
        controller.oAuthClient = OAuthClientCredentials(af.baseUrl + "token", "client", "secret", "scope-a", OkHttpClient())
        sessions[1]!!.accessToken = "t0"
        af.answerOnce("GET", resource, MediaAfDouble.Response(200, saiJson("ps1"), headers = headers("\"v1\"")))
        runBlocking { controller.updateServiceAccessInformation(entry, 1) }
        val data = sessions[1]!!.serviceAccessInformationSessionData
        assertNotNull(data.requestTimer)
        val tokenGate = CountDownLatch(1)
        af.answerOnce("GET", resource, MediaAfDouble.Response(401, "{}", wwwAuthenticate = "Bearer error=\"invalid_token\""))
        af.answer("POST", "token", MediaAfDouble.Response(200, """{"access_token":"t1","token_type":"Bearer","expires_in":3600}""", gate = tokenGate))
        // the check that falls due is refused, and the request for a new token is on its way
        val end = System.currentTimeMillis() + 8_000
        while (af.requests.none { it.method == "POST" } && System.currentTimeMillis() < end) Thread.sleep(20)
        assertTrue("no new token was requested", af.requests.any { it.method == "POST" })
        controller.stopUpdateTimer(1)
        tokenGate.countDown()
        Thread.sleep(1_500)
        assertEquals("a check went to the Media AF after the end of the session", 2, af.requests.count { it.method == "GET" })
        assertNull("the timer of the next check was armed after the end of the session", data.requestTimer)
    }
}
