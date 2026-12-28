package com.fivegmag.a5gmsmediasessionhandler

import android.os.Messenger
import com.fivegmag.a5gmscommonlibrary.models.ServiceListEntry
import com.fivegmag.a5gmsmediasessionhandler.controller.ServiceAccessInformationController
import com.fivegmag.a5gmsmediasessionhandler.models.ClientSessionData
import com.fivegmag.a5gmsmediasessionhandler.network.IServiceAccessInformationApi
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

/**
 * The retrieval of the Service Access Information at reference point M5 (clauses 5.3.2.3 and 9.2.2) through the real controller and the Media AF double: the request
 * the Media Session Handler sends for the external service identifier, and the periodic check that follows it. The refresh period of the properties is an hour, so that
 * only the headers of the responses can make a check come earlier.
 */
class ServiceAccessInformationRetrievalUnitTest {
    private val af = MediaAfDouble()
    private val retrofitBuilder = Retrofit.Builder().addConverterFactory(GsonConverterFactory.create()).client(OkHttpClient())
    private val sessions = HashMap<Int, ClientSessionData>()
    private val controller = ServiceAccessInformationController(sessions, retrofitBuilder)
    private val entry = ServiceListEntry("svc-ext", "content", null)
    private val path = "/3gpp-maf-session-handling/v1/service-access-information/svc-ext"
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

    private fun acquire() = runBlocking { controller.updateServiceAccessInformation(entry, 1) }

    private fun saiJson(reportingInterval: Int) =
        """{"provisioningSessionId":"ps1","clientConsumptionReportingConfiguration":{"serverAddresses":["http://127.0.0.1:1/m5/"],"samplePercentage":100.0,"reportingInterval":$reportingInterval}}"""

    private fun headers(maxAge: Int, tag: String, vararg more: Pair<String, String>) =
        mapOf("Cache-Control" to "max-age=$maxAge", "ETag" to tag, "Last-Modified" to lastModified) + more

    /** Waits until the Media AF has had the number of requests; false when it did not within the time */
    private fun waitForRequests(count: Int, millis: Long = 8_000): Boolean {
        val end = System.currentTimeMillis() + millis
        while (af.requests.size < count && System.currentTimeMillis() < end) Thread.sleep(20)
        return af.requests.size >= count
    }

    // Clause 9.2.2 (table 9.2.2-1) and clause 5.3.2.3: the Service Access Information is retrieved with the GET method of service-access-information/{externalServiceId}
    // under the base of the Maf_SessionHandling API, citing the external service identifier (not the identifier of the Provisioning Session that the Media AF
    // answers with), the request message body is empty and it is the only request of the operation
    @Test
    fun case_3c9c4a0da7a3_88230986985c_966d6792bfb5_f9949540318f_1926331b6e28_91be8f2c560f_theServiceAccessInformationIsRetrievedWithAGetForTheExternalServiceIdentifierAndAnEmptyBody() {
        af.answer("GET", "service-access-information/svc-ext", MediaAfDouble.Response(200, saiJson(10), headers = headers(3600, "\"v1\"")))
        val received = acquire()
        assertEquals("ps1", received!!.provisioningSessionId)
        val request = af.requests.single()
        assertEquals("GET", request.method)
        assertEquals(path, request.path)
        assertEquals("", request.body)
        // the first retrieval is not conditional: there is no copy to revalidate
        assertNull(request.ifNoneMatch)
        assertNull(request.ifModifiedSince)
    }

    // Clause 5.3.2.3: once it has the initial Service Access Information the Media Session Handler checks periodically by a conditional GET (clause 7.1.4.3: the
    // If-None-Match and If-Modified-Since request headers), citing the entity tag and the modification time that the previous response carried
    @Test
    fun case_e2d71b47dd9b_theCheckForUpdatedServiceAccessInformationIsAConditionalGetWithTheEntityTagAndTheModificationTimeOfTheCopy() {
        af.answerOnce("GET", "service-access-information/svc-ext", MediaAfDouble.Response(200, saiJson(10), headers = headers(1, "\"v1\"")))
        af.answer("GET", "service-access-information/svc-ext", MediaAfDouble.Response(304, headers = headers(1, "\"v1\"")))
        acquire()
        assertTrue("no check followed the retrieval", waitForRequests(2))
        val check = af.requests[1]
        assertEquals("GET", check.method)
        assertEquals(path, check.path)
        assertEquals("\"v1\"", check.ifNoneMatch)
        assertEquals(lastModified, check.ifModifiedSince)
        assertEquals("", check.body)
    }

    // Clause 5.3.2.3: "The periodicity of polling [...] shall be guided by the value of the Expires and/or Cache-control: max-age headers"; clause 7.1.4.3: a client
    // should not revalidate before the time-to-live has elapsed. The check comes after the max-age (2 s here) and not after the refresh period of the properties
    @Test
    fun case_712f0446f05b_theCheckComesWhenTheMaxAgeOfTheResponseHasElapsed() {
        af.answerOnce("GET", "service-access-information/svc-ext", MediaAfDouble.Response(200, saiJson(10), headers = headers(2, "\"v1\"")))
        af.answer("GET", "service-access-information/svc-ext", MediaAfDouble.Response(304, headers = headers(2, "\"v1\"")))
        val start = System.currentTimeMillis()
        acquire()
        assertTrue("no check followed the retrieval", waitForRequests(2))
        val waited = System.currentTimeMillis() - start
        assertTrue("the check came after $waited ms, before the max-age of 2 s", waited >= 1_800)
    }

    // The same for the Expires header of a response that has no max-age
    @Test
    fun case_712f0446f05b_theCheckComesWhenTheExpiresOfTheResponseHasPassed() {
        val expires = java.text.SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", java.util.Locale.ENGLISH).also { it.timeZone = java.util.TimeZone.getTimeZone("UTC") }
            .format(java.util.Date(System.currentTimeMillis() + 3_000))
        val noMaxAge = mapOf("ETag" to "\"v1\"", "Last-Modified" to lastModified, "Expires" to expires)
        af.answerOnce("GET", "service-access-information/svc-ext", MediaAfDouble.Response(200, saiJson(10), headers = noMaxAge))
        af.answer("GET", "service-access-information/svc-ext", MediaAfDouble.Response(304, headers = noMaxAge))
        val start = System.currentTimeMillis()
        acquire()
        assertTrue("no check followed the retrieval", waitForRequests(2))
        val waited = System.currentTimeMillis() - start
        assertTrue("the check came after $waited ms, before the Expires of the response", waited >= 1_500)
    }

    // Step 10 of the flow of the MBS delivery with consumption reporting: the Media Session Handler acquires updated Service Access Information including updated consumption
    // reporting parameters. A check that gets a new representation replaces the one of the session, the next check cites the new entity tag, and a 304 keeps it
    @Test
    fun case_845db868f579_aCheckThatGetsUpdatedServiceAccessInformationReplacesTheOneOfTheSession() {
        af.answerOnce("GET", "service-access-information/svc-ext", MediaAfDouble.Response(200, saiJson(10), headers = headers(1, "\"v1\"")))
        af.answerOnce("GET", "service-access-information/svc-ext", MediaAfDouble.Response(200, saiJson(20), headers = headers(1, "\"v2\"")))
        af.answer("GET", "service-access-information/svc-ext", MediaAfDouble.Response(304, headers = headers(1, "\"v2\"")))
        val first = acquire()
        assertEquals(10, first!!.clientConsumptionReportingConfiguration!!.reportingInterval)
        assertTrue("no third request", waitForRequests(3))
        val held = sessions[1]!!.serviceAccessInformationSessionData.serviceAccessInformation
        assertNotNull(held)
        assertEquals(20, held!!.clientConsumptionReportingConfiguration!!.reportingInterval)
        assertEquals("\"v1\"", af.requests[1].ifNoneMatch)
        assertEquals("\"v2\"", af.requests[2].ifNoneMatch)
        // the answer 304 left the updated information in place
        assertEquals(20, sessions[1]!!.serviceAccessInformationSessionData.serviceAccessInformation!!.clientConsumptionReportingConfiguration!!.reportingInterval)
    }
}
