package com.fivegmag.a5gmsmediasessionhandler

import android.os.Handler
import android.os.Messenger
import com.fivegmag.a5gmscommonlibrary.consumptionReporting.ConsumptionRequest
import com.fivegmag.a5gmscommonlibrary.helpers.ContentTypes
import com.fivegmag.a5gmscommonlibrary.helpers.PlayerStates
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerBundleKeys as Keys
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerEvents
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerMessageTypes
import com.fivegmag.a5gmscommonlibrary.helpers.Utils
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
import io.mockk.mockkConstructor
import io.mockk.unmockkConstructor
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.util.Properties
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The defaults and the omissions of the Client Consumption Reporting Configuration and of the Client Metrics Reporting Configurations of the Service Access
 * Information (tables 9.2.3.1-1, 8.11.3-1 and 8.12.3.1-1 of TS 26.510), and the events and the final report of consumption reporting, as the Media
 * Session Handler runs them: a media delivery session is started by the real IncomingMessageHandler with the Service Access Information and the manifest
 * of the Media AF double, the messages of the Media Stream Handler come in through its message handler, and what goes to the Media AF is read from the
 * double. The random number of the draw of samplePercentage is the one that the test names.
 */
class ReportingConfigurationRowsUnitTest {
    /** What the Media Session Handler sent to the application: the message type or the event, and the values of the bundle at that time */
    data class Sent(val type: Int?, val event: String?, val values: Map<String, Any?>)

    private val af = MediaAfDouble()
    private val sessions = HashMap<Int, ClientSessionData>()
    private val outgoing: OutgoingMessageHandler = mockk(relaxed = true)
    private val recorder = BundleRecorder()
    private lateinit var handler: IncomingMessageHandler
    private val replyTo = Messenger(null as Handler?)
    private val incoming by lazy { handler.IncomingHandler() }
    private val clientId = ClientKey.of(edgeMessage(SessionHandlerMessageTypes.STATUS_MESSAGE, replyTo))
    private val entry get() = ServiceListEntry("ps1", "service", arrayListOf(EntryPoint(af.apiRoot + "/content/clip.mpd", ContentTypes.DASH, null)))
    private val root = "/3gpp-maf-session-handling/v1/provisioning-sessions/ps1/"
    private val sent = CopyOnWriteArrayList<Sent>()
    private val consumptionRequests = CopyOnWriteArrayList<ConsumptionRequest?>()
    private var random = 99.99f
    private var sessionIdOfTheReport: Any? = null

    @Before
    fun start() {
        recorder.start()
        mockkConstructor(JSONObject::class)
        every { anyConstructed<JSONObject>().put(any<String>(), any<Any>()) } answers {
            if (firstArg<String>() == "sessionId") sessionIdOfTheReport = secondArg<Any>()
            self as JSONObject
        }
        every { anyConstructed<JSONObject>().toString() } answers { """{"reportingClientId":"c","sessionId":"$sessionIdOfTheReport","consumptionReportingUnits":[]}""" }
        mockkConstructor(Utils::class)
        every { anyConstructed<Utils>().generateRandomFloat() } answers { random }
        // the draw is made by the Utils of the controllers, which are constructed with the handler: after the stub
        handler = IncomingMessageHandler(sessions, outgoing)
        every { outgoing.sendMessage(SessionHandlerMessageTypes.GET_CONSUMPTION_REPORT, any(), any()) } answers {
            consumptionRequests.add(recorder.values["consumptionRequest"] as ConsumptionRequest?)
        }
        every { outgoing.sendNotification(any(), any(), any()) } answers {
            sent.add(Sent(null, firstArg(), LinkedHashMap(recorder.values)))
        }
        handler.initialize(Properties().apply { setProperty("defaultServiceAccessInformationTimerInterval", "3600") })
        sessions[clientId] = ClientSessionData(replyTo)
        val data = sessions[clientId]!!.serviceAccessInformationSessionData
        data.api = Retrofit.Builder().addConverterFactory(GsonConverterFactory.create()).client(OkHttpClient()).baseUrl(af.baseUrl).build().create(IServiceAccessInformationApi::class.java)
        data.m5BaseUrl = af.baseUrl
    }

    @After
    fun stop() {
        status(PlayerStates.ENDED)
        handler.reset()
        unmockkConstructor(Utils::class)
        unmockkConstructor(JSONObject::class)
        recorder.stop()
        af.close()
    }

    // ---- the session and the messages of the Media Stream Handler ----

    /** The Client Consumption Reporting Configuration of the Service Access Information, with the properties that the test names and no other */
    private fun consumption(interval: Int? = null, percentage: Int? = 100, access: Boolean? = null) = """{"serverAddresses":["${af.baseUrl}"]${
        percentage?.let { ""","samplePercentage":$it""" } ?: ""}${access?.let { ""","accessReporting":$it""" } ?: ""}${interval?.let { ""","reportingInterval":$it""" } ?: ""}}"""

    private fun metrics(id: String, percentage: Int? = null, urlFilters: List<String>? = null) =
        """{"metricsReportingConfigurationId":"$id","serverAddresses":["${af.baseUrl}"],"scheme":"urn:3GPP:ns:PSS:DASH:QM10","samplingPeriod":1000,
        "metrics":["urn:3GPP:ns:PSS:DASH:QM10#BufferLevel"]${percentage?.let { ""","samplePercentage":$it""" } ?: ""}${
            urlFilters?.let { ""","urlFilters":[${it.joinToString(",") { f -> "\"" + f.replace("\\", "\\\\") + "\"" }}]""" } ?: ""}}"""

    private fun sai(consumption: String? = null, vararg metrics: String) = """{"provisioningSessionId":"ps1"${
        consumption?.let { ""","clientConsumptionReportingConfiguration":$it""" } ?: ""}${
        if (metrics.isNotEmpty()) ""","clientMetricsReportingConfigurations":[${metrics.joinToString(",")}]""" else ""}}"""

    private fun begin(serviceAccessInformation: String): PlaybackRequest {
        af.answer("GET", "service-access-information/ps1", MediaAfDouble.Response(200, serviceAccessInformation))
        af.answer("POST", "provisioning-sessions/ps1/consumption-reporting/", MediaAfDouble.Response(204))
        assertTrue(runBlocking { handler.startMediaDeliverySession(entry, clientId, replyTo) })
        sessions[clientId]!!.accessToken = "t"
        return recorder.values["playbackRequest"] as PlaybackRequest
    }

    private fun status(state: String) {
        val msg = edgeMessage(SessionHandlerMessageTypes.STATUS_MESSAGE, replyTo)
        every { msg.data.getString("playbackState", "") } returns state
        incoming.handleMessage(msg)
    }

    private fun consumptionReport() =
        incoming.handleMessage(edgeMessage(SessionHandlerMessageTypes.CONSUMPTION_REPORT, replyTo, Keys.CONSUMPTION_REPORT to """{"consumptionReportingUnits":[]}"""))

    private fun waitFor(what: () -> Boolean) {
        val end = System.currentTimeMillis() + 5000
        while (!what() && System.currentTimeMillis() < end) Thread.sleep(20)
        Thread.sleep(100)
    }

    private fun posts() = af.requests.filter { it.method == "POST" && it.path == root + "consumption-reporting/" }

    // ---- consumption reporting: no reportingInterval, the final report ----

    // Table 9.2.3.1-1: "When this property is omitted, a single final report shall be sent immediately after the media streaming session has ended."
    // (the property of the Client Consumption Reporting Configuration, as in table 8.12.3.1-1: no timer, the report of the start of consumption, and then the report
    // that the Media Stream Handler sends when the session has ended is the one that is posted)
    @Test
    fun case_23f8a5b5cd9c_151f348aa0d8_bf56ef14b121_174d78a09fa1_5e141ba2986c_628bc2127431_8d8afb58bfcf_noTimerWithoutAReportingIntervalAndTheFinalReportIsPosted() {
        begin(sai(consumption()))
        status(PlayerStates.READY)
        waitFor { consumptionRequests.size >= 1 }
        assertNull(sessions[clientId]!!.consumptionReportingSessionData.reportingTimer)
        Thread.sleep(1300)
        assertEquals(1, consumptionRequests.size)
        assertTrue(posts().isEmpty())
        status(PlayerStates.ENDED)
        consumptionReport()
        waitFor { posts().isNotEmpty() }
        assertEquals(1, posts().size)
        assertTrue(posts().single().body, posts().single().body.contains("\"sessionId\":\"" + sessions[clientId]!!.mediaDeliverySessionId + "\""))
        assertEquals(1, consumptionRequests.size)
    }

    // Table 8.12.3.1-1: "The value shall be greater than zero": a value that is not starts no timer, and the report of the end of the session is the one that is posted
    @Test
    fun case_a82d15e6ab87_aReportingIntervalOfZeroStartsNoTimerAndTheFinalReportIsPosted() {
        begin(sai(consumption(interval = 0)))
        status(PlayerStates.READY)
        waitFor { consumptionRequests.size >= 1 }
        assertNull(sessions[clientId]!!.consumptionReportingSessionData.reportingTimer)
        Thread.sleep(1300)
        assertEquals(1, consumptionRequests.size)
        status(PlayerStates.ENDED)
        consumptionReport()
        waitFor { posts().isNotEmpty() }
        assertEquals(1, posts().size)
    }

    // ---- the defaults of the Client Consumption Reporting Configuration ----

    // Table 9.2.3.1-1: accessReporting "Shall be set false if the accessReporting parameter is omitted from the ConsumptionReportingConfiguration"
    @Test
    fun case_7fd45d98b4c5_2a81662dde94_aConfigurationWithoutAccessReportingDoesNotAskForAccessReporting() {
        val playback = begin(sai(consumption()))
        assertEquals(ConsumptionRequest(false, false), playback.consumptionRequest)
        status(PlayerStates.READY)
        waitFor { consumptionRequests.size >= 1 }
        assertEquals(ConsumptionRequest(false, false), consumptionRequests.first())
    }

    // the same property set to true by the configuration is true
    @Test
    fun case_7fd45d98b4c5_aConfigurationWithAccessReportingTrueAsksForIt() {
        assertEquals(ConsumptionRequest(true, false), begin(sai(consumption(access = true))).consumptionRequest)
        status(PlayerStates.READY)
        waitFor { consumptionRequests.size >= 1 }
        assertEquals(ConsumptionRequest(true, false), consumptionRequests.first())
    }

    // Table 9.2.3.1-1: samplePercentage "Shall be set to 100.0 if the samplePercentage parameter is omitted" (the Media AF puts the 100.0 into the Service
    // Access Information, where the property is 1..1): the client that gets 100.0 is selected whatever the random number
    @Test
    fun case_93595732b82d_483c4ace3489_aConfigurationWithSamplePercentage100SelectsTheClientWhateverTheRandomNumber() {
        random = 99.99f
        begin(sai(consumption()))
        status(PlayerStates.READY)
        waitFor { consumptionRequests.size >= 1 }
        assertTrue(sessions[clientId]!!.consumptionReportingSessionData.selected)
        consumptionReport()
        waitFor { posts().isNotEmpty() }
        assertEquals(1, posts().size)
    }

    // Clause 5.3.6.1: a client that the draw does not select sends no consumption report, however many the Media Stream Handler produces
    @Test
    fun case_483c4ace3489_aClientThatTheDrawDoesNotSelectPostsNoConsumptionReport() {
        random = 99.99f
        begin(sai(consumption(percentage = 50)))
        status(PlayerStates.READY)
        assertFalse(sessions[clientId]!!.consumptionReportingSessionData.selected)
        consumptionReport()
        status(PlayerStates.ENDED)
        consumptionReport()
        Thread.sleep(300)
        assertTrue(af.requests.none { it.method == "POST" })
        assertEquals(0, consumptionRequests.size)
        // the same configuration selects the client when the random number is lower
        random = 10.0f
        begin(sai(consumption(percentage = 50)))
        status(PlayerStates.READY)
        assertTrue(sessions[clientId]!!.consumptionReportingSessionData.selected)
    }

    // ---- the events of consumption reporting ----

    // Table 11.5.2-2: CONSUMPTION_REPORTING_ACTIVATED and CONSUMPTION_REPORTING_STOPPED carry the media delivery session identifier
    @Test
    fun case_90eac806e29a_theActivationAndTheStopOfConsumptionReportingAreNotifiedWithTheMediaDeliverySessionIdentifier() {
        begin(sai(consumption()))
        status(PlayerStates.READY)
        waitFor { sent.any { it.event == SessionHandlerEvents.ConsumptionReporting.CONSUMPTION_REPORTING_ACTIVATED } }
        val identifier = sessions[clientId]!!.mediaDeliverySessionId
        assertEquals(identifier, sent.single { it.event == SessionHandlerEvents.ConsumptionReporting.CONSUMPTION_REPORTING_ACTIVATED }.values[Keys.MEDIA_DELIVERY_SESSION_IDENTIFIER])
        assertTrue(sent.none { it.event == SessionHandlerEvents.ConsumptionReporting.CONSUMPTION_REPORTING_STOPPED })
        status(PlayerStates.ENDED)
        assertEquals(identifier, sent.single { it.event == SessionHandlerEvents.ConsumptionReporting.CONSUMPTION_REPORTING_STOPPED }.values[Keys.MEDIA_DELIVERY_SESSION_IDENTIFIER])
    }

    // Table 11.5.2-3: ERROR_CONSUMPTION_REPORTING carries the media delivery session identifier, the Provisioning Session identifier, the server address, the HTTP
    // response code and the error message
    @Test
    fun case_2a606e8d4aa5_aFailureOfTheMediaAfIsErrorConsumptionReportingWithItsParameters() {
        begin(sai(consumption()))
        af.answer("POST", "provisioning-sessions/ps1/consumption-reporting/", MediaAfDouble.Response(500))
        status(PlayerStates.READY)
        consumptionReport()
        waitFor { sent.any { it.event == SessionHandlerEvents.Error.ERROR_CONSUMPTION_REPORTING } }
        val error = sent.single { it.event == SessionHandlerEvents.Error.ERROR_CONSUMPTION_REPORTING }.values
        assertEquals(sessions[clientId]!!.mediaDeliverySessionId, error[Keys.MEDIA_DELIVERY_SESSION_IDENTIFIER])
        assertEquals("ps1", error[Keys.PROVISIONING_SESSION_ID])
        assertEquals(af.baseUrl, error[Keys.SERVER_ADDRESS])
        assertEquals(500, error[Keys.HTTP_RESPONSE_CODE])
        assertNotNull(error[Keys.ERROR_MESSAGE])
    }

    // ---- the defaults and the filters of the Client Metrics Reporting Configurations ----

    // Table 8.11.3-1: samplePercentage "If not specified, reports shall be sent for all media delivery sessions": the configuration is handed to the player
    // whatever the random number, and a percentage that the random number does not reach is not
    @Test
    fun case_3fba77353b1f_760e4ebfb5c0_1606faad5071_aMetricsConfigurationWithoutSamplePercentageIsReportedForEverySession() {
        random = 99.99f
        assertEquals(listOf("m1"), begin(sai(null, metrics("m1"))).qoeMetricsRequests.map { it.metricsReportingConfigurationId })
    }

    @Test
    fun case_3fba77353b1f_03a4e38d545f_aPercentageThatTheRandomNumberDoesNotReachLeavesTheMetricsConfigurationOut() {
        random = 99.99f
        assertEquals(emptyList<String>(), begin(sai(null, metrics("m1", percentage = 50))).qoeMetricsRequests.map { it.metricsReportingConfigurationId })
    }

    // Tables 8.11.3-1 and 9.2.3.1-1: urlFilters is a list of Media Entry Point URL patterns (regular expressions) for which QoE metrics are reported; the
    // Media Entry Point of the session is /content/clip.mpd
    @Test
    fun case_1b67a239196a_61cc929a97af_97ae12dc1a2a_0f61cd0eb7bc_aConfigurationWithUrlFiltersIsReportedOnlyWhenTheMediaEntryPointMatchesOneOfThem() {
        val playback = begin(
            sai(
                null,
                metrics("matches", urlFilters = listOf("nothing-like-this", "/content/clip\\.mpd$")),
                metrics("other", urlFilters = listOf("/content/other\\.mpd$")),
                metrics("broken", urlFilters = listOf("(")),
                metrics("none", urlFilters = listOf("^http://example\\.net/"))
            )
        )
        assertEquals(listOf("matches"), playback.qoeMetricsRequests.map { it.metricsReportingConfigurationId })
    }

    // Tables 8.11.3-1 and 9.2.3.1-1: "If not specified, reporting shall be done for all media delivery sessions": a configuration without urlFilters is reported
    // for the Media Entry Point of any session, and so is one that has an empty list of filters
    @Test
    fun case_1b67a239196a_35f61727901c_c784d5f1eacc_aConfigurationWithoutUrlFiltersIsReportedForEveryMediaEntryPoint() {
        val playback = begin(sai(null, metrics("all"), metrics("empty", urlFilters = emptyList())))
        assertEquals(listOf("all", "empty"), playback.qoeMetricsRequests.map { it.metricsReportingConfigurationId })
    }
}
