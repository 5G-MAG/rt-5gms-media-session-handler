package com.fivegmag.a5gmsmediasessionhandler.conformance

import android.os.Handler
import android.os.Messenger
import com.fivegmag.a5gmscommonlibrary.helpers.ContentTypes
import com.fivegmag.a5gmscommonlibrary.helpers.PlayerStates
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerBundleKeys as Keys
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerMessageTypes
import com.fivegmag.a5gmscommonlibrary.models.EntryPoint
import com.fivegmag.a5gmscommonlibrary.models.ServiceListEntry
import com.fivegmag.a5gmscommonlibrary.qoeMetricsReporting.QoeMetricsRequest
import com.fivegmag.a5gmscommonlibrary.qoeMetricsReporting.QoeMetricsResponse
import com.fivegmag.a5gmscommonlibrary.session.PlaybackRequest
import com.fivegmag.a5gmscommonlibrary.consumptionReporting.ConsumptionRequest
import com.fivegmag.a5gmsmediasessionhandler.BundleRecorder
import com.fivegmag.a5gmsmediasessionhandler.controller.ClientKey
import com.fivegmag.a5gmsmediasessionhandler.edgeMessage
import com.fivegmag.a5gmsmediasessionhandler.models.ClientSessionData
import com.fivegmag.a5gmsmediasessionhandler.service.IncomingMessageHandler
import com.fivegmag.a5gmsmediasessionhandler.service.OutgoingMessageHandler
import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.unmockkConstructor
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.util.Properties
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * The real Media Session Handler (the incoming message handler and the controllers of the library, with their own OkHttp and Retrofit clients) against a
 * real Media AF at reference point M5, over HTTP, and nothing else: no Media AF double. It is inert unless the environment names the Media AF, so the
 * ordinary test suite is not changed by it:
 *
 *   FIVEGMAG_AF_M5_URL       the base URL of the Maf_SessionHandling API of the Media AF (ends in a slash)
 *   FIVEGMAG_AF_SERVICE_ID   the external service identifier of the Provisioning Session
 *   FIVEGMAG_AF_MPD_URL      the MPD URL that the application activates its player with
 *   FIVEGMAG_E2E_DIR         a directory shared with the program that runs the Media AF: the observations are written to observed.json there, and the
 *                            test waits at the points "update", "remove" and "add" for the files go-update, go-remove and go-add (the Media
 *                            Application Provider changes, destroys and creates the consumption reporting configuration meanwhile)
 *
 * The application and the Media Stream Handler are played by this class (the Media Session Handler has no other peer on the JVM): it registers a client,
 * names the Media AF at M5, creates the media delivery session for the MPD URL as createMediaDeliverySession() does, reports the playback states, and
 * answers each request of the Media Session Handler for a consumption report or for QoE metrics with a report. What the Media Session Handler sends to the
 * Media AF is read by the program that runs the test from the recorder in front of the Media AF, not from here.
 */
class AfM5ConformanceTest {
    /** how long the Media Stream Handler takes to answer a request for a report: long enough to tell a timer that restarts at the report from one that runs on */
    private val PLAYER_ANSWER_MS = 400L
    private val m5Url: String? = System.getenv("FIVEGMAG_AF_M5_URL")
    private val serviceId: String = System.getenv("FIVEGMAG_AF_SERVICE_ID") ?: ""
    private val mpdUrl: String = System.getenv("FIVEGMAG_AF_MPD_URL") ?: ""
    private val syncDir: File? = System.getenv("FIVEGMAG_E2E_DIR")?.let { File(it) }

    private val gson: Gson = GsonBuilder().setPrettyPrinting().serializeNulls().create()
    private val events = CopyOnWriteArrayList<Map<String, Any?>>()
    private val sessions = HashMap<Int, ClientSessionData>()
    private val outgoing: OutgoingMessageHandler = mockk(relaxed = true)
    private val recorder = BundleRecorder()
    private val replyTo = Messenger(null as Handler?)
    private lateinit var handler: IncomingMessageHandler
    private val incoming by lazy { handler.IncomingHandler() }
    private val clientId by lazy { ClientKey.of(edgeMessage(SessionHandlerMessageTypes.REGISTER_CLIENT, replyTo)) }
    private val consumptionAsks = AtomicInteger()
    private val metricsAsks = AtomicInteger()
    private val consumptionReportsDelivered = AtomicInteger()
    private val metricsReportsDelivered = AtomicInteger()
    private var sessionIdOfTheReport: Any? = null
    private var reportOfThePlayer: String = ""

    @Before
    fun setUp() {
        assumeTrue("FIVEGMAG_AF_M5_URL is not set: the test runs only against a Media AF that the environment names", m5Url != null)
        recorder.start()
        // The Android JSON classes do nothing in a unit test. The Media Session Handler adds the media delivery session identifier to the consumption report
        // of the player with JSONObject(report).put("sessionId", identifier).toString(): the same is done here with the JSON of Gson, for the report that the
        // player has just delivered
        mockkConstructor(JSONObject::class)
        every { anyConstructed<JSONObject>().put(any<String>(), any<Any>()) } answers {
            if (firstArg<String>() == "sessionId") sessionIdOfTheReport = secondArg<Any>()
            self as JSONObject
        }
        every { anyConstructed<JSONObject>().toString() } answers {
            val report = JsonParser().parse(reportOfThePlayer).asJsonObject
            report.addProperty("sessionId", sessionIdOfTheReport.toString())
            report.toString()
        }
        every { outgoing.sendMessage(any(), any(), any()) } answers { onMessageToTheMediaStreamHandler(firstArg<Int>()) }
        every { outgoing.sendNotification(any(), any(), any()) } answers {
            record("notification", "event" to firstArg<String>(), "mediaDeliverySessionIdentifier" to recorder.values[Keys.MEDIA_DELIVERY_SESSION_IDENTIFIER],
                "mediaEntryPointUrl" to recorder.values[Keys.MEDIA_ENTRY_POINT_URL])
        }
        handler = IncomingMessageHandler(sessions, outgoing)
        handler.initialize(Properties().apply { setProperty("defaultServiceAccessInformationTimerInterval", "3600") })
    }

    @After
    fun tearDown() {
        if (m5Url == null) return
        runCatching { handler.reset() }
        unmockkConstructor(JSONObject::class)
        recorder.stop()
        flush()
    }

    // ---- what the player and the application do ------------------------------------------------------------------------------------

    private fun record(kind: String, vararg pairs: Pair<String, Any?>) {
        events.add(linkedMapOf<String, Any?>("t" to System.currentTimeMillis(), "kind" to kind).apply { putAll(pairs) })
    }

    private fun flush() {
        val directory = syncDir ?: return
        directory.mkdirs()
        File(directory, "observed.json").writeText(gson.toJson(mapOf("events" to events.toList())))
    }

    private fun status(state: String) {
        val msg = edgeMessage(SessionHandlerMessageTypes.STATUS_MESSAGE, replyTo)
        every { msg.data.getString("playbackState", "") } returns state
        record("player-state", "state" to state)
        incoming.handleMessage(msg)
    }

    /** What the Media Session Handler sends to the Media Stream Handler: the requests for a consumption report and for metrics get an answer */
    private fun onMessageToTheMediaStreamHandler(type: Int) {
        when (type) {
            SessionHandlerMessageTypes.GET_CONSUMPTION_REPORT -> {
                val request = recorder.values["consumptionRequest"] as? ConsumptionRequest
                val number = consumptionAsks.incrementAndGet()
                record("ask-consumption-report", "number" to number, "accessReporting" to request?.accessReporting, "locationReporting" to request?.locationReporting)
                answerLater { deliverConsumptionReport(number) }
            }
            SessionHandlerMessageTypes.GET_QOE_METRICS_REPORT -> {
                val request = recorder.values["qoeMetricsRequest"] as? QoeMetricsRequest
                val number = metricsAsks.incrementAndGet()
                record("ask-metrics-report", "number" to number, "configurationId" to request?.metricsReportingConfigurationId, "scheme" to request?.scheme,
                    "metrics" to request?.metrics, "samplingPeriod" to request?.samplingPeriod, "reportingInterval" to request?.reportingInterval)
                answerLater { deliverMetricsReport(number, request?.metricsReportingConfigurationId ?: "") }
            }
            SessionHandlerMessageTypes.TRIGGER_PLAYBACK -> {
                val playback = recorder.values["playbackRequest"] as? PlaybackRequest
                record("trigger-playback", "mediaDeliverySessionIdentifier" to playback?.mediaDeliverySessionIdentifier,
                    "entryPoints" to playback?.entryPoints?.map { mapOf("locator" to it.locator, "contentType" to it.contentType) },
                    "consumptionRequest" to playback?.consumptionRequest?.let { mapOf("accessReporting" to it.accessReporting, "locationReporting" to it.locationReporting) },
                    "qoeMetricsRequests" to playback?.qoeMetricsRequests?.map {
                        mapOf("configurationId" to it.metricsReportingConfigurationId, "scheme" to it.scheme, "metrics" to it.metrics, "samplingPeriod" to it.samplingPeriod,
                            "reportingInterval" to it.reportingInterval, "reportingStartOffset" to it.reportingStartOffset, "reportingDuration" to it.reportingDuration)
                    })
            }
        }
    }

    /** The player answers a request a moment later, on a thread of its own, as the Media Stream Handler does through its Messenger */
    private fun answerLater(answer: () -> Unit) {
        Thread {
            Thread.sleep(PLAYER_ANSWER_MS)
            runCatching(answer)
        }.apply { isDaemon = true }.start()
    }

    private fun deliverConsumptionReport(number: Int) {
        val report = JsonObject().apply {
            addProperty("reportingClientId", "e2e-client-1")
            addProperty("mediaPlayerEntry", mpdUrl)
            add("consumptionReportingUnits", JsonParser().parse("""[{"mediaConsumed":"video-1","startTime":"${java.time.Instant.now().toString().substringBefore('.')}Z","duration":$number}]"""))
        }
        synchronized(this) {
            reportOfThePlayer = report.toString()
            incoming.handleMessage(edgeMessage(SessionHandlerMessageTypes.CONSUMPTION_REPORT, replyTo, Keys.CONSUMPTION_REPORT to reportOfThePlayer))
        }
        record("deliver-consumption-report", "number" to number, "report" to report.toString())
        consumptionReportsDelivered.incrementAndGet()
    }

    private fun deliverMetricsReport(number: Int, configurationId: String) {
        val xml = """<?xml version="1.0" encoding="UTF-8"?><ReceptionReport><QoeReport reportTime="${java.time.Instant.now().toString().substringBefore('.')}Z" """ +
            """recordingSessionId="e2e-recording-$number" clientID="e2e-client-1"><QoeMetric><AvgThroughput/></QoeMetric></QoeReport></ReceptionReport>"""
        incoming.handleMessage(edgeMessage(SessionHandlerMessageTypes.REPORT_QOE_METRICS, replyTo, "qoeMetricsResponse" to QoeMetricsResponse(xml, configurationId)))
        record("deliver-metrics-report", "number" to number, "configurationId" to configurationId, "report" to xml)
        metricsReportsDelivered.incrementAndGet()
    }

    private fun waitFor(seconds: Long, what: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + seconds * 1000
        while (!what() && System.currentTimeMillis() < end) Thread.sleep(50)
        return what()
    }

    /** The program that runs the Media AF is told that the test is at a point, and the test waits for its go (up to the time) */
    private fun point(name: String, seconds: Long): Boolean {
        val directory = syncDir ?: return false
        directory.mkdirs()
        File(directory, "ready-$name").writeText("ready")
        flush()
        return waitFor(seconds) { File(directory, "go-$name").exists() }
    }

    private fun heldInformation() = sessions[clientId]?.serviceAccessInformationSessionData?.serviceAccessInformation

    // ---- the scenario --------------------------------------------------------------------------------------------------------------

    @Test
    fun theMediaSessionHandlerWorksAgainstTheRealMediaAf() {
        // the application registers and names the Media AF at M5 (the messages of the Messenger API)
        incoming.handleMessage(edgeMessage(SessionHandlerMessageTypes.REGISTER_CLIENT, replyTo))
        assertTrue(sessions.containsKey(clientId))
        incoming.handleMessage(edgeMessage(SessionHandlerMessageTypes.SET_M5_ENDPOINT, replyTo, "m5BaseUrl" to m5Url))
        record("m5-endpoint", "url" to m5Url)

        // a service that the Media AF does not know: the media delivery session cannot be created
        val unknown = ServiceListEntry("no.such.service.example", "content", arrayListOf(EntryPoint(mpdUrl, ContentTypes.DASH, null)))
        val unknownOk = runBlocking { handler.startMediaDeliverySession(unknown, clientId, replyTo) }
        record("session-start", "service" to unknown.externalServiceId, "succeeded" to unknownOk, "state" to sessions[clientId]?.generalStatus?.sessionHandlingState,
            "mediaDeliverySessionIdentifier" to sessions[clientId]?.mediaDeliverySessionId)
        flush()

        // createMediaDeliverySession() for the MPD URL: the entry point is the URL, its media type is taken from the name of the resource
        val entry = ServiceListEntry(serviceId, "content", arrayListOf(EntryPoint(mpdUrl, ContentTypes.DASH, null)))
        val started = runBlocking { handler.startMediaDeliverySession(entry, clientId, replyTo) }
        val session = sessions[clientId]!!
        record("session-start", "service" to serviceId, "succeeded" to started, "state" to session.generalStatus?.sessionHandlingState,
            "mediaDeliverySessionIdentifier" to session.mediaDeliverySessionId)
        record("held-service-access-information", "information" to JsonParser().parse(Gson().toJson(heldInformation())))
        flush()
        assertTrue("the media delivery session was not started", started)

        // the Media Stream Handler is ready: consumption reporting and metrics reporting begin
        record("ready")
        status(PlayerStates.READY)
        waitFor(40) { consumptionReportsDelivered.get() >= 3 && metricsReportsDelivered.get() >= 2 }
        waitFor(6) { false }
        flush()

        // the Media Application Provider changes the reporting interval at M1 while the session runs; the Media Session Handler is to follow
        if (point("update", 60)) {
            val before = consumptionReportsDelivered.get()
            waitFor(40) { consumptionReportsDelivered.get() >= before + 3 }
            record("held-service-access-information-after-update", "information" to JsonParser().parse(Gson().toJson(heldInformation())))
        }
        flush()

        // the Provider destroys the Client Consumption Reporting Configuration at M1: the Media Session Handler is to find the change with its next check
        // of the Service Access Information and to deactivate consumption reporting for the running session
        if (point("remove", 60)) {
            waitFor(20) { heldInformation()?.clientConsumptionReportingConfiguration == null }
            record("held-service-access-information-after-removal", "configurationHeld" to (heldInformation()?.clientConsumptionReportingConfiguration != null))
            waitFor(1) { false }
            val asksAtTheRemoval = consumptionAsks.get()
            waitFor(8) { false }
            record("after-removal", "asksAtTheRemoval" to asksAtTheRemoval, "asksEightSecondsLater" to consumptionAsks.get())
        }
        flush()

        // the Provider activates consumption reporting again with a new configuration: the Media Session Handler is to activate it for the running session
        if (point("add", 60)) {
            val before = consumptionReportsDelivered.get()
            waitFor(40) { consumptionReportsDelivered.get() >= before + 2 }
            record("held-service-access-information-after-addition", "configurationHeld" to (heldInformation()?.clientConsumptionReportingConfiguration != null))
        }
        flush()

        // the end of the playback: the reporting stops; the application destroys the media delivery session
        status(PlayerStates.ENDED)
        val asksAtTheEnd = consumptionAsks.get() + metricsAsks.get()
        Thread.sleep(5000)
        record("after-the-end", "asksAtTheEnd" to asksAtTheEnd, "asksFiveSecondsLater" to consumptionAsks.get() + metricsAsks.get())
        incoming.handleMessage(
            edgeMessage(SessionHandlerMessageTypes.DESTROY_MEDIA_DELIVERY_SESSION, replyTo, Keys.MEDIA_DELIVERY_SESSION_IDENTIFIER to session.mediaDeliverySessionId)
        )
        record("destroyed", "state" to session.generalStatus?.sessionHandlingState)
        flush()
    }
}
