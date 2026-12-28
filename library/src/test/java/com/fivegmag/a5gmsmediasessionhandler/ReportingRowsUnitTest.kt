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
import com.fivegmag.a5gmscommonlibrary.qoeMetricsReporting.QoeMetricsRequest
import com.fivegmag.a5gmscommonlibrary.qoeMetricsReporting.QoeMetricsResponse
import com.fivegmag.a5gmscommonlibrary.session.PlaybackRequest
import com.fivegmag.a5gmsmediasessionhandler.controller.ClientKey
import com.fivegmag.a5gmsmediasessionhandler.controller.ConsumptionReportingController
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

/**
 * Consumption reporting (clause 5.3.6, 9.6 and 11.5) and QoE metrics reporting (clauses 5.3.5, 9.5 and 11.6) of TS 26.510, and the procedures of clause
 * 4.9.2 of TS 26.512, as the Media Session Handler runs them. A media delivery session is started by the real IncomingMessageHandler with the Service
 * Access Information and the manifest of the Media AF double; the messages of the Media Stream Handler come in through its message handler; what goes to
 * the Media AF is read from the double, what goes to the client from the messages and events that the handler sends. The JSON of the Android platform
 * does nothing in a unit test: the consumption report is the text that the stubbed JSONObject returns, with the session identifier that the Media Session
 * Handler puts into it. Rows of the board that the read audit judged implemented and no test named (ProjectTrackers issues 61 to 82).
 */
class ReportingRowsUnitTest {
    private val af = MediaAfDouble()
    private val sessions = HashMap<Int, ClientSessionData>()
    private val outgoing: OutgoingMessageHandler = mockk(relaxed = true)
    private val recorder = BundleRecorder()
    private val handler = IncomingMessageHandler(sessions, outgoing)
    private val replyTo = Messenger(null as Handler?)
    private val incoming by lazy { handler.IncomingHandler() }
    private val clientId = ClientKey.of(edgeMessage(SessionHandlerMessageTypes.STATUS_MESSAGE, replyTo))
    private val entry get() = ServiceListEntry("ps1", "service", arrayListOf(EntryPoint(af.apiRoot + "/content/clip.mpd", ContentTypes.DASH, null)))
    private val root = "/3gpp-maf-session-handling/v1/provisioning-sessions/ps1/"
    private var sessionIdOfTheReport: Any? = null
    private val requestTimes = ArrayList<Long>()

    @Before
    fun start() {
        recorder.start()
        mockkConstructor(JSONObject::class)
        every { anyConstructed<JSONObject>().put(any<String>(), any<Any>()) } answers {
            if (firstArg<String>() == "sessionId") sessionIdOfTheReport = secondArg<Any>()
            self as JSONObject
        }
        every { anyConstructed<JSONObject>().toString() } answers { """{"reportingClientId":"c","sessionId":"$sessionIdOfTheReport","consumptionReportingUnits":[]}""" }
        handler.initialize(Properties().apply { setProperty("defaultServiceAccessInformationTimerInterval", "3600") })
        sessions[clientId] = ClientSessionData(replyTo)
        val data = sessions[clientId]!!.serviceAccessInformationSessionData
        data.api = Retrofit.Builder().addConverterFactory(GsonConverterFactory.create()).client(OkHttpClient()).baseUrl(af.baseUrl).build().create(IServiceAccessInformationApi::class.java)
        data.m5BaseUrl = af.baseUrl
        every { outgoing.sendMessage(SessionHandlerMessageTypes.GET_CONSUMPTION_REPORT, any(), any()) } answers { requestTimes.add(System.nanoTime() / 1_000_000L) }
    }

    @After
    fun stop() {
        status(PlayerStates.ENDED)
        handler.reset()
        unmockkConstructor(JSONObject::class)
        recorder.stop()
        af.close()
    }

    // ---- the session and the messages of the Media Stream Handler ----

    private fun consumption(interval: Int? = null, percentage: Int = 100, access: Boolean = true) =
        """{"serverAddresses":["${af.baseUrl}"],"samplePercentage":$percentage,"accessReporting":$access${interval?.let { ""","reportingInterval":$it""" } ?: ""}}"""

    private fun metrics(id: String, percentage: Int = 100, interval: Int? = 10, offset: Int? = null, duration: Int? = null) =
        """{"metricsReportingConfigurationId":"$id","serverAddresses":["${af.baseUrl}"],"scheme":"urn:3GPP:ns:PSS:DASH:QM10","samplingPeriod":1000,
        "metrics":["urn:3GPP:ns:PSS:DASH:QM10#BufferLevel","urn:3GPP:ns:PSS:DASH:QM10#AvgThroughput"],"samplePercentage":$percentage${interval?.let { ""","reportingInterval":$it""" } ?: ""}${
            offset?.let { ""","reportingStartOffset":$it""" } ?: ""}${duration?.let { ""","reportingDuration":$it""" } ?: ""}}"""

    private fun sai(consumption: String? = null, vararg metrics: String, location: Boolean = false) = """{"provisioningSessionId":"ps1","locationReporting":$location${
        consumption?.let { ""","clientConsumptionReportingConfiguration":$it""" } ?: ""}${
        if (metrics.isNotEmpty()) ""","clientMetricsReportingConfigurations":[${metrics.joinToString(",")}]""" else ""}}"""

    private fun begin(serviceAccessInformation: String, manifest: String? = null): PlaybackRequest {
        af.answer("GET", "service-access-information/ps1", MediaAfDouble.Response(200, serviceAccessInformation))
        manifest?.let { af.answerPath("GET", "/content/clip.mpd", MediaAfDouble.Response(200, it)) }
        assertTrue(runBlocking { handler.startMediaDeliverySession(entry, clientId, replyTo) })
        // the token that the application obtained for the session (the start does not give the session one in the tests)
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

    private fun metricsReport(id: String, report: String = "<ReceptionReport/>") = incoming.handleMessage(
        edgeMessage(SessionHandlerMessageTypes.REPORT_QOE_METRICS, replyTo, "qoeMetricsResponse" to QoeMetricsResponse(report, id))
    )

    private fun waitFor(what: () -> Boolean) {
        val end = System.currentTimeMillis() + 5000
        while (!what() && System.currentTimeMillis() < end) Thread.sleep(20)
        Thread.sleep(100)
    }

    private fun consumptionRequests() = requestTimes.size

    // ---- consumption reporting: the start, the interval, the end ----

    // Clause 5.3.6.1: "At the start of consumption of a media item in a media delivery session."; the check of the configuration is made before the session is
    // started ("Before a media delivery session is started, the consumption reporting entity shall check if the Service Access Information includes a Client
    // Consumption Reporting Configuration. If such a configuration is present, [...] initiate consumption reporting"): the configuration is read at the start of
    // the session and the report of the start of consumption is asked for at once when the Media Stream Handler is ready, once
    @Test
    fun case_3f178df927b5_cf4a3480eb25_09fdddfede39_f50a7a3402e2_cc792660d1c1_bad5e53fd91c_theConfigurationOfTheSessionStartsConsumptionReportingWithAReportAtTheFirstReadyAndNotAgain() {
        val playback = begin(sai(consumption(access = true), location = false))
        assertEquals(ConsumptionRequest(true, false), playback.consumptionRequest)
        // before the session is ready, nothing is asked for
        assertEquals(0, consumptionRequests())
        status(PlayerStates.READY)
        waitFor { consumptionRequests() >= 1 }
        assertEquals(1, consumptionRequests())
        assertEquals(ConsumptionRequest(true, false), recorder.values["consumptionRequest"])
        assertTrue(sessions[clientId]!!.consumptionReportingSessionData.active)
        // a second READY (after a pause, for example) is not another start of the session
        status(PlayerStates.READY)
        Thread.sleep(300)
        assertEquals(1, consumptionRequests())
    }

    // Clause 5.3.6.1: "On determining the need to report ongoing content consumption for a media delivery session at periodic intervals determined by the
    // reportingInterval property"; the Media Session Handler "shall periodically determine the consumption reporting parameters [...] by invoking an appropriate
    // API method on the Media Access Function at reference point M11" (GET_CONSUMPTION_REPORT carries the access and location parameters of the configuration)
    @Test
    fun case_a22f09ec1bba_82d447f07bec_1a3162b114e9_62bee5682d95_644c4c051489_ba951f4fcc1c_aReportIsAskedForAtTheStartAndAtEveryReportingIntervalWithTheParametersOfTheConfiguration() {
        val playback = begin(sai(consumption(interval = 1, access = false), location = true))
        assertEquals(ConsumptionRequest(false, true), playback.consumptionRequest)
        status(PlayerStates.READY)
        verify(timeout = 6000, atLeast = 3) { outgoing.sendMessage(SessionHandlerMessageTypes.GET_CONSUMPTION_REPORT, any(), replyTo) }
        waitFor { requestTimes.size >= 3 }
        assertEquals(ConsumptionRequest(false, true), recorder.values["consumptionRequest"])
        // the third request is two reporting intervals after the first (the timer runs at a fixed rate and cannot be early)
        val span = requestTimes[2] - requestTimes[0]
        assertTrue("the third request came $span ms after the first", span in 1800..3500)
    }

    // Clause 5.3.6.1: "When the media delivery session comes to an end, the consumption reporting entity shall disable its consumption reporting interval timer."
    @Test
    fun case_ba6469f9d492_89862d97479e_bad5e53fd91c_whenTheMediaDeliverySessionEndsTheIntervalTimerIsDisabled() {
        begin(sai(consumption(interval = 1)))
        status(PlayerStates.READY)
        waitFor { consumptionRequests() >= 1 }
        assertNotNull(sessions[clientId]!!.consumptionReportingSessionData.reportingTimer)
        status(PlayerStates.ENDED)
        assertNull(sessions[clientId]!!.consumptionReportingSessionData.reportingTimer)
        val asked = consumptionRequests()
        Thread.sleep(2300)
        assertEquals(asked, consumptionRequests())
        verify { outgoing.sendNotification(SessionHandlerEvents.ConsumptionReporting.CONSUMPTION_REPORTING_STOPPED, any(), replyTo) }
    }

    // Clause 5.3.6.1: "Whenever a consumption report is produced, the consumption reporting entity shall reset its consumption reporting interval timer to the
    // value of the reportingInterval property [...] and it shall begin countdown of the timer again."
    @Test
    fun case_af3281990e60_aReportThatArrivesRestartsTheCountdownOfTheIntervalTimer() {
        af.answer("POST", "provisioning-sessions/ps1/consumption-reporting/", MediaAfDouble.Response(204))
        begin(sai(consumption(interval = 2)))
        status(PlayerStates.READY)
        waitFor { consumptionRequests() >= 1 }
        val first = sessions[clientId]!!.consumptionReportingSessionData.reportingTimer
        assertNotNull(first)
        // one second into the interval of two: the report that was asked for arrives
        Thread.sleep(1000)
        val delivered = System.nanoTime() / 1_000_000L
        consumptionReport()
        val second = sessions[clientId]!!.consumptionReportingSessionData.reportingTimer
        assertNotNull(second)
        assertTrue("the timer was not replaced", first !== second)
        verify(timeout = 6000, atLeast = 2) { outgoing.sendMessage(SessionHandlerMessageTypes.GET_CONSUMPTION_REPORT, any(), replyTo) }
        waitFor { requestTimes.size >= 2 }
        // the next request is a whole interval after the report; without the reset it would be one second after it
        val gap = requestTimes[1] - delivered
        assertTrue("the next request came $gap ms after the report", gap >= 1600)
    }

    // ---- consumption reporting: the report at M5 ----

    // Table 9.6.3.1-1: sessionId (1..1) is "Unique identifier of the reported media delivery session", which the player side does not know; clause 9.6.2: the
    // report is posted to {base URL of the serverAddresses}/provisioning-sessions/{provisioning session identifier of the same Service Access Information}/
    // consumption-reporting/ with POST (JSON body), and the Media Session Handler gives the application the report as status and as event
    @Test
    fun case_c160925c7832_43f5d7dc1331_8d6598e40d9b_cb9a085d49eb_b9b4614259de_288109a08a43_0d6dbfc44754_c24a9833c05b_e9908d1be182_25351de3c4b4_aConsumptionReportIsPostedWithTheSessionIdentifierAndIsTheStatusUntilTheNextOne() {
        af.answer("POST", "provisioning-sessions/ps1/consumption-reporting/", MediaAfDouble.Response(204))
        begin(sai(consumption()))
        assertNull(sessions[clientId]!!.consumptionReportingSessionData.lastReport)
        status(PlayerStates.READY)
        consumptionReport()
        waitFor { af.requests.isNotEmpty() && sessions[clientId]!!.consumptionReportingSessionData.lastReport != null }
        val post = af.requests.single { it.method == "POST" }
        assertEquals(root + "consumption-reporting/", post.path)
        assertEquals("Bearer t", post.authorization)
        assertTrue(post.contentType!!, post.contentType!!.startsWith("application/json"))
        assertEquals(sessions[clientId]!!.mediaDeliverySessionId, sessionIdOfTheReport)
        assertTrue(post.body, post.body.contains("\"sessionId\":\"" + sessions[clientId]!!.mediaDeliverySessionId + "\""))
        verify { outgoing.sendNotification(SessionHandlerEvents.ConsumptionReporting.NEW_CONSUMPTION_REPORT, any(), replyTo) }

        // table 11.5.2-1: the status is the report that was sent last
        recorder.clear()
        incoming.handleMessage(edgeMessage(SessionHandlerMessageTypes.GET_CONSUMPTION_REPORTING_STATUS, replyTo))
        verify { outgoing.sendMessage(SessionHandlerMessageTypes.GET_CONSUMPTION_REPORTING_STATUS_REPLY, any(), replyTo) }
        assertEquals(post.body, recorder.values[Keys.CONSUMPTION_REPORT])
        assertEquals(sessions[clientId]!!.mediaDeliverySessionId, recorder.values[Keys.MEDIA_DELIVERY_SESSION_IDENTIFIER])
    }

    // Clause 5.3.6.1: "When the samplePercentage property [...] has a value of 100 percent, the consumption reporting entity shall activate the consumption
    // reporting procedure." and "If the samplePercentage value [...] is less than 100 percent, the consumption reporting entity shall generate a random number
    // which is uniformly distributed in the range of 0 to 100, and [...] shall activate the consumption reporting procedure when the generated random number is
    // of a lower value than the samplePercentage value."
    @Test
    fun case_a5e7ab90bc46_c935e3d96085_483c4ace3489_27d3f369e2fe_74f8f05b3032_theProcedureIsActivatedAt100PercentAndOtherwiseWhenTheRandomNumberIsLowerThanThePercentage() {
        mockkConstructor(Utils::class)
        try {
            // the stub is given to the instances that are constructed after it
            var random = 99.99f
            every { anyConstructed<Utils>().generateRandomFloat() } answers { random }
            val controller = ConsumptionReportingController(sessions, Retrofit.Builder(), outgoing)
            fun draws(value: Float) { random = value }
            // 100 percent (or none): always, whatever the random number is
            draws(99.99f)
            assertTrue(controller.shouldReportAccordingToSamplePercentage(100f))
            assertTrue(controller.shouldReportAccordingToSamplePercentage(null))
            // less than 100 percent: when the random number is lower, and not when it is equal or higher
            draws(49.9f)
            assertTrue(controller.shouldReportAccordingToSamplePercentage(50f))
            draws(50.0f)
            assertFalse(controller.shouldReportAccordingToSamplePercentage(50f))
            draws(99.99f)
            assertFalse(controller.shouldReportAccordingToSamplePercentage(99.9f))
            draws(0.0f)
            assertTrue(controller.shouldReportAccordingToSamplePercentage(0.5f))
            // a client that the draw does not select reports nothing
            begin(sai(consumption(percentage = 0)))
            status(PlayerStates.READY)
            assertFalse(sessions[clientId]!!.consumptionReportingSessionData.selected)
            assertEquals(0, consumptionRequests())
        } finally {
            unmockkConstructor(Utils::class)
        }
    }

    // ---- QoE metrics reporting: the job ----

    // Clause 4.9.2 of TS 26.512 and clause 5.3.5.1 of TS 26.510: the Media Session Handler uses the configurations of the Service Access Information for the session
    // and has the job configured with the set of metrics of the configuration, sampled and reported as the configuration says
    @Test
    fun case_b581246c8cb9_86be629665c2_1d11d6c97e71_4228cc69facc_9ac12228a88f_c7a4e3ebcc13_theConfigurationsOfTheServiceAccessInformationAreHandedToThePlayerWithTheirMetrics() {
        val playback = begin(sai(null, metrics("m1", interval = 10, offset = 5, duration = 60), metrics("m2", interval = null)))
        assertEquals(listOf("m1", "m2"), playback.qoeMetricsRequests.map { it.metricsReportingConfigurationId })
        val request: QoeMetricsRequest = playback.qoeMetricsRequests[0]
        assertEquals("urn:3GPP:ns:PSS:DASH:QM10", request.scheme)
        assertEquals(arrayListOf("urn:3GPP:ns:PSS:DASH:QM10#BufferLevel", "urn:3GPP:ns:PSS:DASH:QM10#AvgThroughput"), request.metrics)
        assertEquals(1000L, request.samplingPeriod)
        assertEquals(10L, request.reportingInterval)
        assertEquals(5L, request.reportingStartOffset)
        assertEquals(60L, request.reportingDuration)
        assertNull(playback.qoeMetricsRequests[1].reportingInterval)
        // every configuration has its own entry in the session
        assertEquals(setOf("m1", "m2"), sessions[clientId]!!.qoeMetricsReportingSessionData.keys)
    }

    private val manifest = """<?xml version="1.0"?>
<MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static" mediaPresentationDuration="PT30S" minBufferTime="PT2S">
  <Metrics metrics="BufferLevel(1500) AvgThroughput(2000)">
    <Reporting schemeIdUri="urn:3GPP:ns:PSS:DASH:QM10">
      <qm:ThreeGPQualityReporting xmlns:qm="urn:3GPP:ns:PSS:AdaptiveHTTPStreaming:2009:qm" reportingServer="http://127.0.0.1:1/qoe" samplePercentage="100" reportingInterval="10"/>
    </Reporting>
  </Metrics>
  <Period/>
</MPD>"""

    // Clause 4.9.2 of TS 26.512: "When a streaming session is started, the Media Session Handler shall check if the manifest contains any client metrics
    // configuration [...]. If such a configuration is found, the Media Session Handler shall use it for the current streaming session", and have the job
    // configured with the metrics of that configuration
    @Test
    fun case_7053fc1580a4_4291dfcd95c8_a388292fb804_97c2522f118f_b8ab1741422f_aConfigurationOfTheManifestIsUsedForTheSessionInsteadOfTheOnesOfTheServiceAccessInformation() {
        val playback = begin(sai(null, metrics("m1")), manifest)
        // the request to the Media AS for the manifest was made
        assertEquals(listOf("GET /content/clip.mpd"), af.requests.filter { it.path == "/content/clip.mpd" }.map { it.method + " " + it.path })
        val request = playback.qoeMetricsRequests.single()
        assertEquals("manifest-0", request.metricsReportingConfigurationId)
        assertEquals("urn:3GPP:ns:PSS:DASH:QM10", request.scheme)
        assertEquals(arrayListOf("urn:3GPP:ns:PSS:DASH:QM10#BufferLevel", "urn:3GPP:ns:PSS:DASH:QM10#AvgThroughput"), request.metrics)
        assertEquals(10L, request.reportingInterval)
        assertEquals(listOf("manifest-0"), sessions[clientId]!!.serviceAccessInformationSessionData.serviceAccessInformation!!.clientMetricsReportingConfigurations!!.map { it.metricsReportingConfigurationId })
    }

    // ---- QoE metrics reporting: the requests for metrics and the reports ----

    // Clause 4.9.2 of TS 26.512: "The Media Session Handler shall regularly request the collected metrics from the Media Player according to the reportingInterval
    // specified in the metrics configuration." (clause 5.3.5.1 of TS 26.510: "periodically sample the metrics [...] by invoking an appropriate API method at
    // reference point M11")
    @Test
    fun case_4232bc04f4ef_b38b1a228ff5_275354d64e2b_theCollectedMetricsAreRequestedAtTheReportingIntervalOfTheConfiguration() {
        val times = ArrayList<Long>()
        every { outgoing.sendMessage(SessionHandlerMessageTypes.GET_QOE_METRICS_REPORT, any(), any()) } answers { times.add(System.nanoTime() / 1_000_000L) }
        begin(sai(null, metrics("m1", interval = 1)))
        status(PlayerStates.READY)
        verify(timeout = 6000, atLeast = 3) { outgoing.sendMessage(SessionHandlerMessageTypes.GET_QOE_METRICS_REPORT, any(), replyTo) }
        waitFor { times.size >= 3 }
        assertEquals("m1", (recorder.values["qoeMetricsRequest"] as QoeMetricsRequest).metricsReportingConfigurationId)
        val span = times[2] - times[0]
        assertTrue("the third request came $span ms after the first", span in 1800..3500)
        status(PlayerStates.ENDED)
    }

    private fun metricsRequestTimes(): ArrayList<Long> {
        val times = ArrayList<Long>()
        every { outgoing.sendMessage(SessionHandlerMessageTypes.GET_QOE_METRICS_REPORT, any(), any()) } answers { times.add(System.nanoTime() / 1_000_000L) }
        return times
    }

    private fun readyAndWaitForARequest(times: List<Long>): Long {
        val start = System.nanoTime() / 1_000_000L
        status(PlayerStates.READY)
        verify(timeout = 6000, atLeast = 1) { outgoing.sendMessage(SessionHandlerMessageTypes.GET_QOE_METRICS_REPORT, any(), replyTo) }
        waitFor { times.isNotEmpty() }
        return start
    }

    // Table 8.11.3-1 of TS 26.510: reportingStartOffset is "the time offset (expressed in seconds) from the start of a media delivery session when the Media
    // Client is required to begin submitting metrics reports. [...] If omitted, the value of this parameter is assumed to be zero": with an offset of two
    // seconds the first request for the collected metrics comes two seconds after the start of the session, with none it comes at the first interval
    @Test
    fun case_14784eab4e7c_theCollectedMetricsAreRequestedOnlyFromTheReportingStartOffsetOfTheSession() {
        val times = metricsRequestTimes()
        begin(sai(null, metrics("m1", interval = 1, offset = 2)))
        val start = readyAndWaitForARequest(times)
        assertTrue("the first request came ${times[0] - start} ms after the start", times[0] - start >= 2000)
    }

    @Test
    fun case_14784eab4e7c_withoutAReportingStartOffsetTheRequestsStartWithTheSession() {
        val times = metricsRequestTimes()
        begin(sai(null, metrics("m1", interval = 1)))
        val start = readyAndWaitForARequest(times)
        assertTrue("the first request came ${times[0] - start} ms after the start", times[0] - start < 1700)
    }

    // Table 8.11.3-1 of TS 26.510: reportingDuration is "the period of time (expressed in seconds) measured relative to the reporting start point, after which the
    // Media Client is required to stop reporting metrics. [...] If set to zero, a single report shall be sent at reportingStartOffset."
    @Test
    fun case_26f0950f7dc0_aReportingDurationOfZeroIsASingleRequestAtTheStartOffset() {
        val times = metricsRequestTimes()
        begin(sai(null, metrics("m1", interval = 1, offset = 1, duration = 0)))
        val start = readyAndWaitForARequest(times)
        Thread.sleep(2500)
        assertEquals("a single request, at the start offset", 1, times.size)
        assertTrue(times[0] - start >= 1000)
    }

    @Test
    fun case_26f0950f7dc0_theRequestsStopWhenTheReportingDurationHasEnded() {
        val times = metricsRequestTimes()
        begin(sai(null, metrics("m1", interval = 1, duration = 2)))
        val start = readyAndWaitForARequest(times)
        Thread.sleep(3500)
        assertTrue("requests: ${times.map { it - start }}", times.isNotEmpty() && times.all { it - start <= 2500 })
    }

    // Table 8.11.3-1 of TS 26.510: reportingInterval "shall be greater than zero. If not specified, a single final report shall be sent after the media delivery
    // session has ended": no timer without it (or with zero), and the report of the end of the session is posted
    // TS 26.501 clause 5.10.4, step 18: the Media Session Handler may send the final metrics report to the 5GMSd AF; here it does, to the address of the configuration
    @Test
    fun case_2052c825a19e_99294a77af69_a82d15e6ab87_3b9d7c732265_846c65136974_9a1388b70d1c_withoutAReportingIntervalThereIsNoTimerAndOnlyTheFinalReportIsPosted() {
        af.answer("POST", "provisioning-sessions/ps1/metrics-reporting/none", MediaAfDouble.Response(204))
        af.answer("POST", "provisioning-sessions/ps1/metrics-reporting/zero", MediaAfDouble.Response(204))
        begin(sai(null, metrics("none", interval = null), metrics("zero", interval = 0)))
        status(PlayerStates.READY)
        Thread.sleep(1300)
        verify(exactly = 0) { outgoing.sendMessage(SessionHandlerMessageTypes.GET_QOE_METRICS_REPORT, any(), any()) }
        assertNull(sessions[clientId]!!.qoeMetricsReportingSessionData["none"]!!.reportingTimer)
        assertNull(sessions[clientId]!!.qoeMetricsReportingSessionData["zero"]!!.reportingTimer)
        // the final report, which the player sends when the session has ended, goes to the Media AF
        metricsReport("none")
        waitFor { af.requests.any { it.path.endsWith("/none") } }
        assertEquals(1, af.requests.count { it.path.endsWith("/none") })
    }

    // Clause 9.5.2: reports go to {base URL of serverAddresses}/provisioning-sessions/{provisioning session}/metrics-reporting/{metricsReportingConfigurationId}
    // with POST, bearer token and the Content-Type of the format of the scheme (application/3gpdash-qoe-report+xml for the scheme QM10 of TS 26.247); several
    // configurations are active at the same time, each under its identifier; the status of table 11.6.2-1 and the events of table 11.6.2-2 tell the application
    @Test
    fun case_33db9472d8da_5d8e02ce9f42_dccde50a5284_df2eb06496b2_080560fa0cee_48525913b52a_494c04f95939_6d6027766ecc_33c08d14a87f_be3c41d71628_aReportIsPostedPerConfigurationWithTheContentTypeOfTheScheme() {
        af.answer("POST", "provisioning-sessions/ps1/metrics-reporting/m1", MediaAfDouble.Response(204))
        af.answer("POST", "provisioning-sessions/ps1/metrics-reporting/m2", MediaAfDouble.Response(204))
        begin(sai(null, metrics("m1", interval = null), metrics("m2", interval = null)))
        status(PlayerStates.READY)
        verify { outgoing.sendNotification(SessionHandlerEvents.MetricsReporting.METRICS_REPORTING_ACTIVATED, any(), replyTo) }
        metricsReport("m1", "<ReceptionReport id=\"1\"/>")
        metricsReport("m2", "<ReceptionReport id=\"2\"/>")
        waitFor { af.requests.count { it.method == "POST" } >= 2 }
        val posts = af.requests.filter { it.method == "POST" }
        assertEquals(listOf(root + "metrics-reporting/m1", root + "metrics-reporting/m2"), posts.sortedBy { it.path }.map { it.path })
        for (post in posts) {
            assertEquals("Bearer t", post.authorization)
            assertEquals("application/3gpdash-qoe-report+xml", post.contentType)
        }
        assertEquals("<ReceptionReport id=\"1\"/>", posts.single { it.path.endsWith("/m1") }.body)
        assertEquals("<ReceptionReport id=\"2\"/>", posts.single { it.path.endsWith("/m2") }.body)
        waitFor { sessions[clientId]!!.qoeMetricsReportingSessionData.values.count { it.lastReport != null } == 2 }
        verify(exactly = 2) { outgoing.sendNotification(SessionHandlerEvents.MetricsReporting.NEW_METRICS_REPORT, any(), replyTo) }

        // table 11.6.2-1: the status is the last report with its provisioning session, configuration and scheme
        recorder.clear()
        incoming.handleMessage(edgeMessage(SessionHandlerMessageTypes.GET_METRICS_REPORTING_STATUS, replyTo))
        verify { outgoing.sendMessage(SessionHandlerMessageTypes.GET_METRICS_REPORTING_STATUS_REPLY, any(), replyTo) }
        assertEquals(sessions[clientId]!!.mediaDeliverySessionId, recorder.values[Keys.MEDIA_DELIVERY_SESSION_IDENTIFIER])
        assertEquals("ps1", recorder.values[Keys.PROVISIONING_SESSION_ID])
        assertEquals(sessions[clientId]!!.lastMetricsConfigurationId, recorder.values[Keys.METRICS_REPORTING_CONFIGURATION_ID])
        assertEquals("urn:3GPP:ns:PSS:DASH:QM10", recorder.values[Keys.SCHEME])
        assertEquals(posts.single { it.path.endsWith("/" + sessions[clientId]!!.lastMetricsConfigurationId) }.body, recorder.values[Keys.METRICS_REPORT])

        // the end of the session stops the reporting
        status(PlayerStates.ENDED)
        verify { outgoing.sendNotification(SessionHandlerEvents.MetricsReporting.METRICS_REPORTING_STOPPED, any(), replyTo) }
    }

    // Table 11.6.2-3: ERROR_METRICS_REPORTING carries the media delivery session, the Provisioning Session, the server address, the configuration, the HTTP
    // response code and the message
    @Test
    fun case_d8842f6dd596_aFailureOfTheMediaAfIsErrorMetricsReportingWithItsParameters() {
        af.answer("POST", "provisioning-sessions/ps1/metrics-reporting/m1", MediaAfDouble.Response(500))
        begin(sai(null, metrics("m1", interval = null)))
        status(PlayerStates.READY)
        recorder.clear()
        metricsReport("m1")
        verify(timeout = 5000) { outgoing.sendNotification(SessionHandlerEvents.Error.ERROR_METRICS_REPORTING, any(), replyTo) }
        assertEquals(sessions[clientId]!!.mediaDeliverySessionId, recorder.values[Keys.MEDIA_DELIVERY_SESSION_IDENTIFIER])
        assertEquals("ps1", recorder.values[Keys.PROVISIONING_SESSION_ID])
        assertEquals(af.baseUrl, recorder.values[Keys.SERVER_ADDRESS])
        assertEquals("m1", recorder.values[Keys.METRICS_REPORTING_CONFIGURATION_ID])
        assertEquals(500, recorder.values[Keys.HTTP_RESPONSE_CODE])
        assertNotNull(recorder.values[Keys.ERROR_MESSAGE])
    }
}
