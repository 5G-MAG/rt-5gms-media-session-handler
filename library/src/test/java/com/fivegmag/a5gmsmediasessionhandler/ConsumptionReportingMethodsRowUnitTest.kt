package com.fivegmag.a5gmsmediasessionhandler

import android.os.Bundle
import android.os.Handler
import android.os.Message
import android.os.Messenger
import android.os.Parcelable
import com.fivegmag.a5gmscommonlibrary.helpers.ContentTypes
import com.fivegmag.a5gmscommonlibrary.helpers.PlayerStates
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerBundleKeys as Keys
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerEvents
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerMessageTypes
import com.fivegmag.a5gmscommonlibrary.models.ClientConsumptionReportingConfiguration
import com.fivegmag.a5gmscommonlibrary.models.ServiceAccessInformation
import com.fivegmag.a5gmscommonlibrary.qoeMetricsReporting.QoeMetricsResponse
import com.fivegmag.a5gmsmediasessionhandler.controller.ClientKey
import com.fivegmag.a5gmsmediasessionhandler.models.ClientSessionData
import com.fivegmag.a5gmsmediasessionhandler.models.ConsumptionReportingSessionData
import com.fivegmag.a5gmsmediasessionhandler.models.GeneralSessionStatus
import com.fivegmag.a5gmsmediasessionhandler.models.QoeMetricsReportingSessionDataEntry
import com.fivegmag.a5gmsmediasessionhandler.models.ServiceAccessInformationSessionData
import com.fivegmag.a5gmsmediasessionhandler.network.IConsumptionReportingApi
import com.fivegmag.a5gmsmediasessionhandler.network.IMetricsReportingApi
import com.fivegmag.a5gmsmediasessionhandler.service.IncomingMessageHandler
import com.fivegmag.a5gmsmediasessionhandler.service.OutgoingMessageHandler
import com.google.gson.Gson
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.unmockkConstructor
import io.mockk.verify
import okhttp3.OkHttpClient
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.lang.reflect.Modifier
import java.util.Properties
import java.util.Timer
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Clause 11.5.1 of the Media Session Handling specification: no methods are exposed by the Media Session Handler in this release to control Consumption
 * Reporting by the Media Session Handler. What is absent is shown by sending the real message handler every message number of its interface (0 to 99, which holds
 * the numbers of SessionHandlerMessageTypes and the one of the notification of the Media Player) with a bundle that has a value under every key, and by looking at
 * what the Media Session Handler does about consumption reporting afterwards: the state of the reporting of the media delivery session (the endpoint, the draw of
 * the sample percentage, the activity, the timer), the configuration that the Service Access Information gave, the notifications CONSUMPTION_REPORTING_ACTIVATED and
 * CONSUMPTION_REPORTING_STOPPED, the requests to the Media Player (GET_CONSUMPTION_REPORT and UPDATE_PLAYBACK_CONSUMPTION_REPORTING_CONFIGURATION), the status reply
 * and the reports that reach the Media AF at M5. The sweep is made once with the reporting not started and once with it running.
 * Left out of the sweep are the messages that the Media Session Handler needs for something other than a command of the reporting. The methods of the media delivery
 * session of clause 11.2 (REGISTER_CLIENT and UNREGISTER_CLIENT for the client, SET_M5_ENDPOINT for the Media AF of M5, CREATE_MEDIA_DELIVERY_SESSION,
 * DESTROY_MEDIA_DELIVERY_SESSION, START_PLAYBACK_BY_SERVICE_LIST_ENTRY_MESSAGE and LAUNCH_SERVICE_URL for the session itself, through which the reporting follows the session) are
 * not looked at here. The four messages that concern the reporting each have tests of their own that show what the message may do and what it may not: STATUS_MESSAGE (the
 * state READY activates the reporting that the Service Access Information configures, once; the state ENDED stops it; no other state does anything), CONSUMPTION_REPORT (the
 * report that the Media Player hands over: submitted where the reporting runs, reaching nobody where it does not), GET_CONSUMPTION_REPORTING_STATUS (the status request of table
 * 11.5.2-1) and SET_CONSUMPTION_REPORTING_PREFERENCES (the clause does not mention it: it is the consent of the user, step 8 of the consumption reporting procedure of the
 * architecture specification, and it holds reports back without starting, stopping or configuring the reporting). A last test checks that every message number that the sweep
 * leaves out is one of the session methods or has such a test.
 *
 * Clause 11.6.1 says the same of Metrics Reporting: no methods are exposed by the Media Session Handler in this release to control Metrics Reporting by the Media
 * Session Handler. The same sweep is made for it, with what the Media Session Handler holds of the metrics reporting of the session (the record of each metrics
 * reporting configuration: the endpoint, the draw, the activity, the timers, the scheme, the last report; the configurations of the Service Access Information),
 * the notifications METRICS_REPORTING_ACTIVATED, METRICS_REPORTING_STOPPED and NEW_METRICS_REPORT, the requests to the Media Player (GET_QOE_METRICS_REPORT,
 * DESTROY_METRICS_COLLECTION_JOB, CMCD_CONFIGURATION_UPDATE and CMCD_LOCATION_UPDATE), the status reply and the reports that reach the Media AF. The messages left out are
 * those of the media delivery session (as above) and the four that concern the metrics reporting, each of which has tests of its own that show what the message may do and what
 * it may not: STATUS_MESSAGE (the state READY activates the reporting that the Service Access Information configures, once; the state ENDED stops it; no other state does
 * anything), METRIC_THRESHOLD_CROSSED (the notice of the Media Stream Handler that a metric crossed a threshold: it may ask for the report of a configuration that is at work and
 * starts and stops nothing), REPORT_QOE_METRICS (the report that the Media Stream Handler hands over: submitted where the reporting of the configuration runs, reaching nobody
 * where it does not) and GET_METRICS_REPORTING_STATUS (the status request of table 11.6.2-1). A last test checks that every message number that the sweep leaves out is one of the
 * session methods or has such a test.
 */
class ConsumptionReportingMethodsRowUnitTest {
    private val af = MediaAfDouble()
    private val sessions = HashMap<Int, ClientSessionData>()
    private val outgoing: OutgoingMessageHandler = mockk(relaxed = true)
    private val handler = IncomingMessageHandler(sessions, outgoing)
    private val replyTo = Messenger(null as Handler?)
    private val clientId = ClientKey.of(edgeMessage(SessionHandlerMessageTypes.STATUS_MESSAGE, replyTo))
    private val sentTypes = CopyOnWriteArrayList<Int>()
    private val events = CopyOnWriteArrayList<String>()
    private val retrofit = Retrofit.Builder().baseUrl(af.baseUrl).addConverterFactory(GsonConverterFactory.create()).client(OkHttpClient()).build()
    private val api = retrofit.create(IConsumptionReportingApi::class.java)
    private val metricsApi = retrofit.create(IMetricsReportingApi::class.java)
    private val metricsId = "cfg-1"
    private val timer = Timer(true)

    /** What the Media Session Handler does at M6 for the client and for the media delivery session, so that no sweep sends it */
    private val sessionMessages = setOf(
        SessionHandlerMessageTypes.REGISTER_CLIENT,
        SessionHandlerMessageTypes.UNREGISTER_CLIENT,
        SessionHandlerMessageTypes.SET_M5_ENDPOINT,
        SessionHandlerMessageTypes.STATUS_MESSAGE,
        SessionHandlerMessageTypes.START_PLAYBACK_BY_SERVICE_LIST_ENTRY_MESSAGE,
        SessionHandlerMessageTypes.CREATE_MEDIA_DELIVERY_SESSION,
        SessionHandlerMessageTypes.DESTROY_MEDIA_DELIVERY_SESSION,
        SessionHandlerMessageTypes.LAUNCH_SERVICE_URL
    )

    /** The messages that the sweep of the consumption reporting leaves out besides those of the session: the report, the status request and the preference */
    private val leftOut = sessionMessages + setOf(
        SessionHandlerMessageTypes.CONSUMPTION_REPORT,
        SessionHandlerMessageTypes.GET_CONSUMPTION_REPORTING_STATUS,
        SessionHandlerMessageTypes.SET_CONSUMPTION_REPORTING_PREFERENCES
    )

    /** The messages that the sweep of the metrics reporting leaves out besides those of the session: the report, the threshold and the status request */
    private val metricsLeftOut = sessionMessages + setOf(
        SessionHandlerMessageTypes.REPORT_QOE_METRICS,
        SessionHandlerMessageTypes.METRIC_THRESHOLD_CROSSED,
        SessionHandlerMessageTypes.GET_METRICS_REPORTING_STATUS
    )

    private val reportingEvents = setOf(
        SessionHandlerEvents.ConsumptionReporting.CONSUMPTION_REPORTING_ACTIVATED,
        SessionHandlerEvents.ConsumptionReporting.CONSUMPTION_REPORTING_STOPPED
    )

    private val reportingMessages = setOf(
        SessionHandlerMessageTypes.GET_CONSUMPTION_REPORT,
        SessionHandlerMessageTypes.UPDATE_PLAYBACK_CONSUMPTION_REPORTING_CONFIGURATION,
        SessionHandlerMessageTypes.GET_CONSUMPTION_REPORTING_STATUS_REPLY
    )

    private val metricsEvents = setOf(
        SessionHandlerEvents.MetricsReporting.METRICS_REPORTING_ACTIVATED,
        SessionHandlerEvents.MetricsReporting.METRICS_REPORTING_STOPPED,
        SessionHandlerEvents.MetricsReporting.NEW_METRICS_REPORT
    )

    private val metricsMessages = setOf(
        SessionHandlerMessageTypes.GET_QOE_METRICS_REPORT,
        SessionHandlerMessageTypes.DESTROY_METRICS_COLLECTION_JOB,
        SessionHandlerMessageTypes.CMCD_CONFIGURATION_UPDATE,
        SessionHandlerMessageTypes.CMCD_LOCATION_UPDATE,
        SessionHandlerMessageTypes.GET_METRICS_REPORTING_STATUS_REPLY
    )

    private val configuration = """{"serverAddresses":["${af.baseUrl}"],"samplePercentage":100.0,"reportingInterval":5,"accessReporting":false}"""
    private val metricsConfiguration = """[{"metricsReportingConfigurationId":"$metricsId","serverAddresses":["${af.baseUrl}"],"scheme":"urn:3GPP:ns:PSS:DASH:QM10","samplingPeriod":1000,"metrics":["BufferLevel"],"reportingInterval":5,"samplePercentage":100.0}]"""

    @Before
    fun start() {
        every { outgoing.sendMessage(any(), any(), any()) } answers { sentTypes.add(firstArg()) }
        every { outgoing.sendNotification(any(), any(), any()) } answers { events.add(firstArg()) }
        handler.initialize(Properties().apply { setProperty("defaultServiceAccessInformationTimerInterval", "3600") })
        val data = ClientSessionData(replyTo)
        data.mediaDeliverySessionId = "mds-1"
        // a session that was created: the notifications of the reporting are sent to its client only then
        data.generalStatus = GeneralSessionStatus("movie-7", "http://127.0.0.1/sai/manifest.mpd")
        data.accessToken = "t"
        data.serviceAccessInformationSessionData = ServiceAccessInformationSessionData(
            serviceAccessInformation = Gson().fromJson(
                """{"provisioningSessionId":"ps1","clientConsumptionReportingConfiguration":$configuration,"clientMetricsReportingConfigurations":$metricsConfiguration}""",
                ServiceAccessInformation::class.java
            )
        )
        sessions[clientId] = data
    }

    @After
    fun stop() {
        timer.cancel()
        handler.reset()
        af.close()
    }

    /** A bundle that answers every key: the strings with the media delivery session identifier (the instance of the client with none), the booleans with true */
    private fun full(): Bundle {
        val bundle = mockk<Bundle>(relaxed = true)
        every { bundle.containsKey(any()) } returns true
        every { bundle.getString(any()) } returns "mds-1"
        every { bundle.getString(Keys.CLIENT_INSTANCE_ID) } returns null
        every { bundle.getBoolean(any()) } returns true
        return bundle
    }

    private fun probe(what: Int, bundle: Bundle = full()): Message {
        val msg = mockk<Message>(relaxed = true)
        every { msg.data } returns bundle
        every { msg.peekData() } returns bundle
        msg.replyTo = replyTo
        msg.what = what
        return msg
    }

    private fun reporting(): ConsumptionReportingSessionData = sessions[clientId]!!.consumptionReportingSessionData

    private fun configured() = sessions[clientId]?.serviceAccessInformationSessionData?.serviceAccessInformation?.clientConsumptionReportingConfiguration

    /** What the Media Session Handler holds of the reporting at one time: the object and a copy of its fields */
    private class Held(val instance: ConsumptionReportingSessionData, val configuration: ClientConsumptionReportingConfiguration?) {
        val fields: ConsumptionReportingSessionData = instance.copy()
    }

    private fun held() = Held(reporting(), configured())

    /** The reporting is what it was, field by field (the proxy of the Retrofit API has no equality of its own, so the fields are compared by identity or by value) */
    private fun assertUnchanged(label: String, before: Held) {
        val now = reporting()
        assertSame("$label: the record of the reporting was replaced", before.instance, now)
        assertSame("$label: the endpoint changed", before.fields.api, now.api)
        assertSame("$label: the timer changed", before.fields.reportingTimer, now.reportingTimer)
        assertEquals("$label: the server address changed", before.fields.reportingSelectedServerAddress, now.reportingSelectedServerAddress)
        assertEquals("$label: the last report changed", before.fields.lastReport, now.lastReport)
        assertEquals("$label: the draw changed", before.fields.selected, now.selected)
        assertEquals("$label: the activity changed", before.fields.active, now.active)
        assertSame("$label: the configuration of the Service Access Information changed", before.configuration, configured())
    }

    /** The reporting of the media delivery session is running: the endpoint chosen, the client drawn by the sample percentage, active, with its timer */
    private fun running() {
        val data = reporting()
        data.api = api
        data.reportingSelectedServerAddress = af.baseUrl
        data.selected = true
        data.active = true
        data.reportingTimer = timer
    }

    private fun send(what: Int, bundle: Bundle = full()) {
        sentTypes.clear()
        events.clear()
        handler.IncomingHandler().handleMessage(probe(what, bundle))
    }

    /** The status message of the Media Player with a playback state: the state is what the Media Session Handler reads of it */
    private fun statusBundle(state: String): Bundle {
        val bundle = full()
        every { bundle.getString("playbackState", "") } returns state
        every { bundle.getString("playbackState") } returns state
        return bundle
    }

    private fun status(state: String) = send(SessionHandlerMessageTypes.STATUS_MESSAGE, statusBundle(state))

    /** The preference message with a value of the consumption reporting preference */
    private fun preferencesBundle(enabled: Boolean): Bundle {
        val bundle = full()
        every { bundle.getBoolean(Keys.CONSUMPTION_REPORTING_ENABLED) } returns enabled
        return bundle
    }

    /** The message of the Media Player that hands over a consumption report */
    private fun reportBundle(): Bundle {
        val bundle = full()
        every { bundle.getString("consumptionReport") } returns """{"consumptionReportingUnits":[]}"""
        return bundle
    }

    /** A timer of the Media Session Handler runs on a thread of its own: wait until it has sent the message */
    private fun waitForSent(type: Int) {
        val end = System.currentTimeMillis() + 10000
        while (type !in sentTypes && System.currentTimeMillis() < end) Thread.sleep(20)
        assertTrue("message $type was not sent: $sentTypes", type in sentTypes)
    }

    private fun waitForRequests(count: Int) {
        val end = System.currentTimeMillis() + 10000
        while (af.requests.size < count && System.currentTimeMillis() < end) Thread.sleep(20)
        Thread.sleep(100)
    }

    /** What a timer or a request needs to show itself, on a machine that is loaded */
    private fun settle() = Thread.sleep(300)

    /** The JSON of the Android platform does nothing in a unit test: the report that the Media Session Handler completes with the session identifier is the same text here */
    private fun withJson(block: () -> Unit) {
        mockkConstructor(JSONObject::class)
        every { anyConstructed<JSONObject>().put(any<String>(), any<Any>()) } answers { self as JSONObject }
        every { anyConstructed<JSONObject>().toString() } returns """{"sessionId":"s"}"""
        try {
            block()
        } finally {
            unmockkConstructor(JSONObject::class)
        }
    }

    /** The Service Access Information of the session with the given Client Consumption Reporting Configuration (null: none) and the metrics configuration of the session */
    private fun useConsumptionConfiguration(configurationJson: String?) {
        val part = if (configurationJson == null) "" else ""","clientConsumptionReportingConfiguration":$configurationJson"""
        sessions[clientId]!!.serviceAccessInformationSessionData = ServiceAccessInformationSessionData(
            serviceAccessInformation = Gson().fromJson(
                """{"provisioningSessionId":"ps1"$part,"clientMetricsReportingConfigurations":$metricsConfiguration}""",
                ServiceAccessInformation::class.java
            )
        )
    }

    /** The playback states of the Media Player that are neither READY nor ENDED, and some that are no state at all */
    private fun otherPlaybackStates(): List<String> {
        val states = PlayerStates::class.java.declaredFields
            .filter { Modifier.isStatic(it.modifiers) && it.type == String::class.java }
            .map { it.get(null) as String }
        assertTrue("PlayerStates has no READY or no ENDED: $states", PlayerStates.READY in states && PlayerStates.ENDED in states)
        return states.filter { it != PlayerStates.READY && it != PlayerStates.ENDED } + listOf("", "ready", "UNSEEN")
    }

    /** No consumption reporting was started for the session: no endpoint, nobody drawn, not active, no timer, no notification or request to the Media Player, nothing at the Media AF */
    private fun assertNoReportingStarted(label: String) {
        assertFalse("$label: drawn", reporting().selected)
        assertFalse("$label: active", reporting().active)
        assertNull("$label: timer", reporting().reportingTimer)
        assertTrue("$label: events ${events.toList()}", events.none { it in reportingEvents })
        assertTrue("$label: messages ${sentTypes.toList()}", sentTypes.none { it in reportingMessages })
        assertTrue("$label: the Media AF was reached", af.requests.isEmpty())
    }

    /** The message of the Media Stream Handler that a metric of the configuration crossed a threshold (null: the message names no configuration) */
    private fun thresholdBundle(configurationId: String?): Bundle {
        val bundle = full()
        every { bundle.getString(Keys.METRICS_REPORTING_CONFIGURATION_ID) } returns configurationId
        return bundle
    }

    /** The message of the Media Stream Handler that hands over a QoE metrics report of a configuration */
    private fun qoeReportBundle(configurationId: String, report: String = "<QoeReport/>"): Bundle {
        val bundle = full()
        every { bundle.getParcelable<Parcelable>("qoeMetricsResponse") } returns QoeMetricsResponse(report, configurationId)
        return bundle
    }

    /** The Service Access Information of the session without a Client Metrics Reporting Configuration, or with the given ones (a JSON array), and the consumption reporting configuration */
    private fun useMetricsConfigurations(configurationsJson: String?) {
        val part = if (configurationsJson == null) "" else ""","clientMetricsReportingConfigurations":$configurationsJson"""
        sessions[clientId]!!.serviceAccessInformationSessionData = ServiceAccessInformationSessionData(
            serviceAccessInformation = Gson().fromJson(
                """{"provisioningSessionId":"ps1","clientConsumptionReportingConfiguration":$configuration$part}""",
                ServiceAccessInformation::class.java
            )
        )
    }

    /** No metrics reporting was started for the session: no record is drawn, active or has an endpoint or a timer, no notification or request to the Media Player, nothing at the Media AF */
    private fun assertNoMetricsReportingStarted(label: String, entry: QoeMetricsReportingSessionDataEntry) {
        assertFalse("$label: selected", entry.selected)
        assertFalse("$label: active", entry.active)
        assertNull("$label: timer", entry.reportingTimer)
        assertNull("$label: single report timer", entry.singleReportTimer)
        assertTrue("$label: events ${events.toList()}", events.none { it in metricsEvents })
        assertTrue("$label: messages ${sentTypes.toList()}", sentTypes.none { it in metricsMessages })
        assertTrue("$label: the Media AF was reached", af.requests.none { it.path.contains("metrics-reporting") })
    }

    private fun waitForEvent(event: String) {
        val end = System.currentTimeMillis() + 10000
        while (event !in events && System.currentTimeMillis() < end) Thread.sleep(20)
        assertTrue("event $event was not sent: $events", event in events)
    }

    /** What a sweep looks at for one kind of reporting: the messages it leaves out, the notifications and the messages to the Media Player that no message may cause, and what is held */
    private class Subject(
        val leftOut: Set<Int>,
        val events: Set<String>,
        val messages: Set<Int>,
        val path: String,
        val reached: List<Int>,
        val hold: () -> (String) -> Unit
    )

    private val consumptionSubject = Subject(
        leftOut, reportingEvents, reportingMessages, "consumption-reporting",
        listOf(
            SessionHandlerMessageTypes.GET_CONSUMPTION_REPORT, SessionHandlerMessageTypes.UPDATE_PLAYBACK_CONSUMPTION_REPORTING_CONFIGURATION,
            SessionHandlerMessageTypes.GET_CONSUMPTION_REPORTING_STATUS_REPLY, SessionHandlerMessageTypes.GET_METRICS_REPORTING_STATUS, SessionHandlerMessageTypes.REPORT_QOE_METRICS
        )
    ) { holdConsumption() }

    private val metricsSubject = Subject(
        metricsLeftOut, metricsEvents, metricsMessages, "metrics-reporting",
        listOf(
            SessionHandlerMessageTypes.GET_QOE_METRICS_REPORT, SessionHandlerMessageTypes.DESTROY_METRICS_COLLECTION_JOB,
            SessionHandlerMessageTypes.GET_METRICS_REPORTING_STATUS_REPLY, SessionHandlerMessageTypes.GET_CONSUMPTION_REPORTING_STATUS, SessionHandlerMessageTypes.CONSUMPTION_REPORT
        )
    ) { holdMetrics() }

    private fun holdConsumption(): (String) -> Unit {
        val before = held()
        return { label -> assertUnchanged(label, before) }
    }

    private fun metricsConfigurationJson(samplePercentage: Double) =
        """[{"metricsReportingConfigurationId":"$metricsId","serverAddresses":["${af.baseUrl}"],"scheme":"urn:3GPP:ns:PSS:DASH:QM10","samplingPeriod":1000,"metrics":["BufferLevel"],"reportingInterval":5,"samplePercentage":$samplePercentage}]"""

    private fun metricsEntries() = sessions[clientId]!!.qoeMetricsReportingSessionData

    private fun metricsConfigured() = sessions[clientId]?.serviceAccessInformationSessionData?.serviceAccessInformation?.clientMetricsReportingConfigurations

    /** The metrics reporting of the media delivery session is running for the configuration: the endpoint chosen, the client drawn, active, with its timer */
    private fun metricsRunning(): QoeMetricsReportingSessionDataEntry {
        val entry = QoeMetricsReportingSessionDataEntry(
            api = metricsApi, reportingTimer = timer, reportingSelectedServerAddress = af.baseUrl, scheme = "urn:3GPP:ns:PSS:DASH:QM10",
            selected = true, drawn = true, active = true, sessionStartMs = System.nanoTime() / 1_000_000L
        )
        metricsEntries()[metricsId] = entry
        return entry
    }

    /** What the Media Session Handler holds of the metrics reporting now, and a check that it is still so (by the fields: the proxy of the API has no equality of its own) */
    private fun holdMetrics(): (String) -> Unit {
        val instances = HashMap(metricsEntries())
        val fields = instances.mapValues { it.value.copy() }
        val lastConfiguration = sessions[clientId]!!.lastMetricsConfigurationId
        val configurations = metricsConfigured()
        return { label ->
            val now = metricsEntries()
            assertEquals("$label: the configurations that have a record of the metrics reporting changed", instances.keys, now.keys)
            for ((key, entry) in instances) {
                val before = fields.getValue(key)
                val current = now.getValue(key)
                assertSame("$label: the record of $key was replaced", entry, current)
                assertSame("$label: the endpoint of $key changed", before.api, current.api)
                assertSame("$label: the timer of $key changed", before.reportingTimer, current.reportingTimer)
                assertSame("$label: the timer of the single report of $key changed", before.singleReportTimer, current.singleReportTimer)
                assertEquals("$label: the server address of $key changed", before.reportingSelectedServerAddress, current.reportingSelectedServerAddress)
                assertEquals("$label: the scheme of $key changed", before.scheme, current.scheme)
                assertEquals("$label: the last report of $key changed", before.lastReport, current.lastReport)
                assertEquals("$label: the draw of $key changed", before.selected, current.selected)
                assertEquals("$label: the draw of $key was redone", before.drawn, current.drawn)
                assertSame("$label: the configuration of the draw of $key changed", before.drawnFor, current.drawnFor)
                assertEquals("$label: the activity of $key changed", before.active, current.active)
                assertEquals("$label: the start of the session of $key changed", before.sessionStartMs, current.sessionStartMs)
                assertEquals("$label: the request of a report of $key changed", before.reportRequested, current.reportRequested)
            }
            assertEquals("$label: the last configuration reported changed", lastConfiguration, sessions[clientId]!!.lastMetricsConfigurationId)
            assertSame("$label: the metrics reporting configurations of the Service Access Information changed", configurations, metricsConfigured())
        }
    }

    private fun sweep(state: String, subject: Subject = consumptionSubject) {
        val check = subject.hold()
        val tried = ArrayList<Int>()
        for (what in 0..99) {
            if (what in subject.leftOut) continue
            send(what)
            tried.add(what)
            check("message $what ($state)")
            assertTrue("message $what ($state) sent ${events.filter { it in subject.events }}", events.none { it in subject.events })
            assertTrue("message $what ($state) sent ${sentTypes.filter { it in subject.messages }}", sentTypes.none { it in subject.messages })
        }
        // the sweep reached the numbers of the interface of the Media Session Handler, those of the reporting and the others
        assertTrue(tried.containsAll(subject.reached))
        assertEquals(100 - subject.leftOut.size, tried.size)
        Thread.sleep(100)
        assertTrue("a report reached the Media AF", af.requests.none { it.path.contains(subject.path) })
    }

    // Clause 11.5.1: with the reporting of the media delivery session not started, no message of the interface starts it: no endpoint is chosen, nobody is drawn,
    // it does not become active, no timer is set, no notification and no request of a report to the Media Player is sent, and nothing reaches the Media AF
    @Test
    fun case_f5a5bbe2e4e9_noMessageOfTheInterfaceStartsTheConsumptionReportingOfASessionThatDoesNotReport() {
        assertNull(reporting().api)
        assertFalse(reporting().active)
        assertNull(reporting().reportingTimer)
        sweep("not reporting")
        assertNull(reporting().api)
        assertFalse(reporting().selected)
        assertFalse(reporting().active)
        assertNull(reporting().reportingTimer)
    }

    // Clause 11.5.1: with the reporting running, no message of the interface stops it or changes how it is done: the endpoint, the draw, the activity and the
    // timer stay as they are, the configuration of the Service Access Information is the same, and no STOPPED or request of the Media Player is sent
    @Test
    fun case_f5a5bbe2e4e9_noMessageOfTheInterfaceStopsOrReconfiguresTheConsumptionReportingOfASessionThatReports() {
        running()
        sweep("reporting")
        assertSame(api, reporting().api)
        assertEquals(af.baseUrl, reporting().reportingSelectedServerAddress)
        assertTrue(reporting().selected)
        assertTrue(reporting().active)
        assertSame(timer, reporting().reportingTimer)
        assertEquals(af.baseUrl, configured()!!.serverAddresses.single())
        assertEquals(5, configured()!!.reportingInterval)
    }

    // The one message that asks anything of the reporting is the request for its status (table 11.5.2-1): it is answered with GET_CONSUMPTION_REPORTING_STATUS_REPLY
    // to the sender and changes nothing of the reporting
    @Test
    fun case_f5a5bbe2e4e9_onlyTheStatusRequestIsAnsweredAndItChangesNothing() {
        running()
        reporting().lastReport = """{"sessionId":"mds-1"}"""
        val before = held()
        send(SessionHandlerMessageTypes.GET_CONSUMPTION_REPORTING_STATUS)
        assertEquals(listOf(SessionHandlerMessageTypes.GET_CONSUMPTION_REPORTING_STATUS_REPLY), sentTypes.toList())
        assertUnchanged("status request", before)
        assertTrue(events.none { it in reportingEvents })
        verify(exactly = 1) { outgoing.sendMessage(SessionHandlerMessageTypes.GET_CONSUMPTION_REPORTING_STATUS_REPLY, any(), replyTo) }
    }

    // The preference of the user is not a method of the clause (it is what the Media Player says of the consent of the user, an implementation choice) and it is the
    // only message that keeps reports back: with either value it does not start, stop or configure the reporting
    @Test
    fun case_f5a5bbe2e4e9_theUsersPreferenceDoesNotStartStopOrConfigureTheReporting() {
        for (isRunning in listOf(false, true)) {
            if (isRunning) running()
            val before = held()
            for (enabled in listOf(false, true)) {
                val bundle = full()
                every { bundle.getBoolean(Keys.CONSUMPTION_REPORTING_ENABLED) } returns enabled
                send(SessionHandlerMessageTypes.SET_CONSUMPTION_REPORTING_PREFERENCES, bundle)
                assertUnchanged("running $isRunning, enabled $enabled", before)
                assertTrue(events.none { it in reportingEvents })
                assertTrue(sentTypes.none { it in reportingMessages })
            }
        }
    }

    // Clause 11.6.1: with the metrics reporting of the media delivery session not started (the configuration has the record that the playback request leaves, with no
    // endpoint, no draw and no timer), no message of the interface starts it: no endpoint is chosen, nobody is drawn, it does not become active, no timer is set, no
    // notification and no request of a report, of a collection job or of a CMCD update is sent to the Media Player or the application, and nothing reaches the Media AF
    @Test
    fun case_e65d42442019_noMessageOfTheInterfaceStartsTheMetricsReportingOfASessionThatDoesNotReport() {
        val entry = QoeMetricsReportingSessionDataEntry()
        metricsEntries()[metricsId] = entry
        assertEquals(1, metricsConfigured()!!.size)
        sweep("not reporting", metricsSubject)
        assertSame(entry, metricsEntries()[metricsId])
        assertEquals(1, metricsEntries().size)
        assertNull(entry.api)
        assertNull(entry.reportingTimer)
        assertNull(entry.singleReportTimer)
        assertFalse(entry.drawn)
        assertFalse(entry.selected)
        assertFalse(entry.active)
        assertNull(sessions[clientId]!!.lastMetricsConfigurationId)
    }

    // Clause 11.6.1: with the metrics reporting running for a configuration, no message of the interface stops it or changes how it is done: the record of the
    // configuration, its endpoint, its draw, its activity and its timer stay as they are, the configurations of the Service Access Information are the same, and no STOPPED,
    // request of a report or deletion of the collection job is sent
    @Test
    fun case_e65d42442019_noMessageOfTheInterfaceStopsOrReconfiguresTheMetricsReportingOfASessionThatReports() {
        val entry = metricsRunning()
        sweep("reporting", metricsSubject)
        assertSame(entry, metricsEntries()[metricsId])
        assertSame(metricsApi, entry.api)
        assertSame(timer, entry.reportingTimer)
        assertEquals(af.baseUrl, entry.reportingSelectedServerAddress)
        assertTrue(entry.selected)
        assertTrue(entry.active)
        assertEquals(metricsId, metricsConfigured()!!.single().metricsReportingConfigurationId)
        assertEquals(5L, metricsConfigured()!!.single().reportingInterval)
    }

    // The one message that asks anything of the metrics reporting is the request for its status (table 11.6.2-1): it is answered with GET_METRICS_REPORTING_STATUS_REPLY
    // to the sender and changes nothing of the reporting
    @Test
    fun case_e65d42442019_onlyTheStatusRequestIsAnsweredAndItChangesNothing() {
        val entry = metricsRunning()
        entry.lastReport = "<QoeReport/>"
        sessions[clientId]!!.lastMetricsConfigurationId = metricsId
        val check = holdMetrics()
        send(SessionHandlerMessageTypes.GET_METRICS_REPORTING_STATUS)
        assertEquals(listOf(SessionHandlerMessageTypes.GET_METRICS_REPORTING_STATUS_REPLY), sentTypes.toList())
        check("status request")
        assertTrue(events.none { it in metricsEvents })
        verify(exactly = 1) { outgoing.sendMessage(SessionHandlerMessageTypes.GET_METRICS_REPORTING_STATUS_REPLY, any(), replyTo) }
    }

    // Clause 11.5.1 lists no method that controls the consumption reporting. The Media Player's status message with the state READY is not one: it tells the Media Session
    // Handler that the playback is ready, and what the Media Session Handler does about reporting then is what the Service Access Information configures (activation of the
    // reporting procedure for the media delivery session, and the report of the start of consumption). The message carries no parameter of the reporting. The test shows what
    // it may do (activate the configured reporting of a session that has not started it, once) and, in the cases that follow, what it may not
    @Test
    fun case_f5a5bbe2e4e9_statusMessageReadyActivatesTheReportingThatTheServiceAccessInformationConfiguresAndNothingElse() {
        val configuration = configured()!!
        assertNull(reporting().api)
        assertFalse(reporting().active)
        status(PlayerStates.READY)
        waitForSent(SessionHandlerMessageTypes.GET_CONSUMPTION_REPORT)
        // activated for the media delivery session, with an endpoint that is one of the serverAddresses of the configuration, drawn by its samplePercentage, with its timer
        assertNotNull(reporting().api)
        assertEquals(af.baseUrl, reporting().reportingSelectedServerAddress)
        assertTrue(reporting().selected)
        assertTrue(reporting().active)
        assertNotNull(reporting().reportingTimer)
        assertEquals(listOf(SessionHandlerEvents.ConsumptionReporting.CONSUMPTION_REPORTING_ACTIVATED), events.filter { it in reportingEvents })
        // the configuration is what the Service Access Information gave, and the message reached nobody else
        assertSame(configuration, configured())
        assertEquals(5, configuration.reportingInterval)
        assertEquals(listOf(af.baseUrl), configuration.serverAddresses)
        assertEquals(100.0f, configuration.samplePercentage)
        assertTrue(af.requests.isEmpty())
    }

    // The same message starts nothing where the Service Access Information does not call for reporting: with no Client Consumption Reporting Configuration nothing is chosen,
    // drawn or started; with a samplePercentage of 0 the client is not drawn, so it is not activated, has no timer and is not asked for a report
    @Test
    fun case_f5a5bbe2e4e9_statusMessageReadyStartsNoReportingWhereTheServiceAccessInformationDoesNotCallForIt() {
        useConsumptionConfiguration(null)
        status(PlayerStates.READY)
        settle()
        assertNull(reporting().api)
        assertNull(reporting().reportingSelectedServerAddress)
        assertNoReportingStarted("without a configuration")
        sessions[clientId]!!.initializedSession = false
        useConsumptionConfiguration("""{"serverAddresses":["${af.baseUrl}"],"samplePercentage":0.0,"reportingInterval":5,"accessReporting":false}""")
        status(PlayerStates.READY)
        settle()
        assertNoReportingStarted("with a samplePercentage of 0")
        assertEquals(0.0f, configured()!!.samplePercentage)
    }

    // Neither a second READY nor any other state of the playback starts, stops or reconfigures the reporting: with the reporting not started they start nothing, and with it
    // running the record is what it was (the endpoint and its server address, the draw, the activity and the timer), no notification and no request to the Media Player is sent
    @Test
    fun case_f5a5bbe2e4e9_aSecondReadyAndEveryOtherPlaybackStateChangeNothingOfTheConsumptionReporting() {
        val others = otherPlaybackStates()
        for (state in others) {
            status(state)
            assertNoReportingStarted("state '$state', not started")
        }
        status(PlayerStates.READY)
        waitForSent(SessionHandlerMessageTypes.GET_CONSUMPTION_REPORT)
        val before = held()
        for (state in listOf(PlayerStates.READY) + others) {
            status(state)
            Thread.sleep(30)
            assertUnchanged("state '$state', running", before)
            assertTrue("state '$state' sent ${events.toList()}", events.none { it in reportingEvents })
            assertTrue("state '$state' sent ${sentTypes.toList()}", sentTypes.none { it in reportingMessages })
        }
        assertTrue(af.requests.isEmpty())
    }

    // The status message with the state ENDED stops the reporting of the session whose reporting runs (the interval timer is disabled when the media delivery session comes to an
    // end) and does no more than that: the notification CONSUMPTION_REPORTING_STOPPED is sent once, and the endpoint, the draw, the last report and the configuration stay. With
    // a session that does not report there is nothing to stop and no notification
    @Test
    fun case_295f2eb0941f_f5a5bbe2e4e9_statusMessageEndedStopsTheReportingOfTheSessionAndChangesNothingElseOfIt() {
        running()
        reporting().lastReport = """{"sessionId":"mds-1"}"""
        val before = held()
        status(PlayerStates.ENDED)
        assertNull(reporting().reportingTimer)
        assertFalse(reporting().active)
        assertEquals(listOf(SessionHandlerEvents.ConsumptionReporting.CONSUMPTION_REPORTING_STOPPED), events.filter { it in reportingEvents })
        assertSame(before.instance, reporting())
        assertSame(api, reporting().api)
        assertEquals(af.baseUrl, reporting().reportingSelectedServerAddress)
        assertTrue(reporting().selected)
        assertEquals("""{"sessionId":"mds-1"}""", reporting().lastReport)
        assertSame(before.configuration, configured())
        assertTrue(sentTypes.none { it in reportingMessages })
        assertTrue(af.requests.isEmpty())
        status(PlayerStates.ENDED)
        assertTrue("a second ENDED sent ${events.toList()}", events.none { it in reportingEvents })
        reporting().api = null
        reporting().selected = false
        status(PlayerStates.ENDED)
        assertTrue("ENDED of a session that does not report sent ${events.toList()}", events.none { it in reportingEvents })
    }

    // CONSUMPTION_REPORT is the report that the Media Player hands over, not a command. Where the reporting runs, the Media Session Handler submits it to the Media AF of the
    // configuration at M5 and resets the interval timer, and tells the client that a new report has been sent; it starts, stops and changes nothing else of the reporting.
    // Where the reporting does not run (no endpoint, the client was not drawn, no configuration) the message reaches nobody and starts nothing
    @Test
    fun case_f5a5bbe2e4e9_consumptionReportIsSubmittedWhereTheReportingRunsAndStartsNothingWhereItDoesNot() {
        withJson {
            af.answer("POST", "provisioning-sessions/ps1/consumption-reporting/", MediaAfDouble.Response(204))
            // not started: nothing is chosen, drawn or started, and nothing is submitted
            send(SessionHandlerMessageTypes.CONSUMPTION_REPORT, reportBundle())
            settle()
            assertNull(reporting().api)
            assertNull(reporting().reportingSelectedServerAddress)
            assertNoReportingStarted("not started")
            // an endpoint but not drawn: nothing is submitted
            running()
            reporting().selected = false
            reporting().active = false
            val notDrawn = held()
            send(SessionHandlerMessageTypes.CONSUMPTION_REPORT, reportBundle())
            settle()
            assertUnchanged("not drawn", notDrawn)
            assertTrue(af.requests.isEmpty())
            // no configuration: nothing is submitted
            useConsumptionConfiguration(null)
            send(SessionHandlerMessageTypes.CONSUMPTION_REPORT, reportBundle())
            settle()
            assertTrue(af.requests.isEmpty())
            // running: the report goes to the Media AF of the configuration, with the token of the session, once
            useConsumptionConfiguration(configuration)
            running()
            val used = configured()!!
            send(SessionHandlerMessageTypes.CONSUMPTION_REPORT, reportBundle())
            waitForRequests(1)
            assertEquals(listOf("POST /3gpp-maf-session-handling/v1/provisioning-sessions/ps1/consumption-reporting/"), af.requests.map { it.method + " " + it.path })
            assertEquals("Bearer t", af.requests.single().authorization)
            // the interval timer is reset (a new timer replaces the one that ran), and the client is told of the new report
            assertNotSame(timer, reporting().reportingTimer)
            assertNotNull(reporting().reportingTimer)
            val end = System.currentTimeMillis() + 10000
            while (SessionHandlerEvents.ConsumptionReporting.NEW_CONSUMPTION_REPORT !in events && System.currentTimeMillis() < end) Thread.sleep(20)
            assertTrue(SessionHandlerEvents.ConsumptionReporting.NEW_CONSUMPTION_REPORT in events)
            assertEquals("""{"sessionId":"s"}""", reporting().lastReport)
            // nothing else of the reporting changed: the endpoint, the draw, the activity and the configuration
            assertSame(api, reporting().api)
            assertEquals(af.baseUrl, reporting().reportingSelectedServerAddress)
            assertTrue(reporting().selected)
            assertTrue(reporting().active)
            assertSame(used, configured())
            assertTrue(events.none { it in reportingEvents })
            assertTrue(sentTypes.none { it in reportingMessages })
        }
    }

    // SET_CONSUMPTION_REPORTING_PREFERENCES is not mentioned by clause 11.5.1 or anywhere in the Consumption Reporting API of the Media Session Handling specification. It is the
    // message of the consent of the user, step 8 of the consumption reporting procedure of the architecture specification ("The Media Player transmits consumption reporting user
    // preferences to the Media Session Handler"), and that is outside the clause. What it does is shown here and not claimed to be nothing: with the preference false the Media
    // Session Handler keeps the reports back (the Media Player is not asked for one, a report handed over is not submitted) and with it true they go again. What it does not do, with
    // either value: it starts, stops and configures nothing (the reporting is activated by the status message and by nothing in the preference)
    @Test
    fun case_f5a5bbe2e4e9_setConsumptionReportingPreferencesIsNotInTheClauseItIsTheConsentOfTheUserAndItOnlyHoldsReportsBack() {
        withJson {
            af.answer("POST", "provisioning-sessions/ps1/consumption-reporting/", MediaAfDouble.Response(204))
            // with the reporting not started the message starts nothing, whatever the value, and a report handed over then still reaches nobody
            for (enabled in listOf(false, true)) {
                val before = held()
                send(SessionHandlerMessageTypes.SET_CONSUMPTION_REPORTING_PREFERENCES, preferencesBundle(enabled))
                assertUnchanged("not started, enabled $enabled", before)
                assertNoReportingStarted("not started, enabled $enabled")
            }
            send(SessionHandlerMessageTypes.CONSUMPTION_REPORT, reportBundle())
            settle()
            assertNoReportingStarted("a report with the preference true")
            // with the preference false the reporting is still activated as configured, but the Media Player is not asked for a report and a report that it hands over is not submitted
            send(SessionHandlerMessageTypes.SET_CONSUMPTION_REPORTING_PREFERENCES, preferencesBundle(false))
            status(PlayerStates.READY)
            settle()
            assertTrue(reporting().active)
            assertNotNull(reporting().reportingTimer)
            assertTrue("the Media Player was asked ${sentTypes.toList()}", SessionHandlerMessageTypes.GET_CONSUMPTION_REPORT !in sentTypes)
            send(SessionHandlerMessageTypes.CONSUMPTION_REPORT, reportBundle())
            settle()
            assertTrue("a report was submitted", af.requests.isEmpty())
            // the preference true again: the message itself changes nothing of the reporting, and the reports go
            val before = held()
            send(SessionHandlerMessageTypes.SET_CONSUMPTION_REPORTING_PREFERENCES, preferencesBundle(true))
            assertUnchanged("running, enabled true", before)
            assertTrue(events.none { it in reportingEvents })
            assertTrue(sentTypes.none { it in reportingMessages })
            send(SessionHandlerMessageTypes.CONSUMPTION_REPORT, reportBundle())
            waitForRequests(1)
            assertEquals(1, af.requests.size)
        }
    }

    // The messages of the interface are the numbers of SessionHandlerMessageTypes: every one of them is inside the range that the sweeps send, and each one that a sweep leaves out
    // is either one of the methods of the media delivery session (clause 11.2: the client, the Media AF at M5, the creation, the destruction and the launch of a session, through
    // which the reporting follows the session) or has a test above that looks at what it may and may not do about the consumption reporting, which exists in this class
    @Test
    fun case_f5a5bbe2e4e9_everyMessageOfTheInterfaceIsSweptOrLookedAtByATestThatExists() {
        val numbers = SessionHandlerMessageTypes::class.java.declaredFields
            .filter { Modifier.isStatic(it.modifiers) && it.type == Int::class.javaPrimitiveType }
            .map { it.get(null) as Int }
        assertTrue("a message number is outside the range of the sweeps: $numbers", numbers.all { it in 0..99 })
        val lookedAt = mapOf(
            SessionHandlerMessageTypes.STATUS_MESSAGE to listOf(
                "case_f5a5bbe2e4e9_statusMessageReadyActivatesTheReportingThatTheServiceAccessInformationConfiguresAndNothingElse",
                "case_f5a5bbe2e4e9_statusMessageReadyStartsNoReportingWhereTheServiceAccessInformationDoesNotCallForIt",
                "case_f5a5bbe2e4e9_aSecondReadyAndEveryOtherPlaybackStateChangeNothingOfTheConsumptionReporting",
                "case_295f2eb0941f_f5a5bbe2e4e9_statusMessageEndedStopsTheReportingOfTheSessionAndChangesNothingElseOfIt"
            ),
            SessionHandlerMessageTypes.CONSUMPTION_REPORT to listOf("case_f5a5bbe2e4e9_consumptionReportIsSubmittedWhereTheReportingRunsAndStartsNothingWhereItDoesNot"),
            SessionHandlerMessageTypes.GET_CONSUMPTION_REPORTING_STATUS to listOf("case_f5a5bbe2e4e9_onlyTheStatusRequestIsAnsweredAndItChangesNothing"),
            SessionHandlerMessageTypes.SET_CONSUMPTION_REPORTING_PREFERENCES to listOf("case_f5a5bbe2e4e9_setConsumptionReportingPreferencesIsNotInTheClauseItIsTheConsentOfTheUserAndItOnlyHoldsReportsBack")
        )
        for ((number, names) in lookedAt) for (name in names) {
            assertTrue("message $number: no test $name", javaClass.methods.any { it.name == name && it.getAnnotation(Test::class.java) != null })
        }
        val sessionMethods = sessionMessages - SessionHandlerMessageTypes.STATUS_MESSAGE
        assertEquals(leftOut, sessionMethods + lookedAt.keys)
        assertTrue(sessionMethods.all { it in numbers })
        assertTrue(lookedAt.keys.all { it in numbers })
    }

    // Clause 11.6.1 lists no method that controls the metrics reporting. The Media Player's status message with the state READY is not one: what the Media Session Handler does
    // about the metrics reporting then is what the Service Access Information configures (the draw of the samplePercentage of each configuration, its endpoint, the activation and
    // the timer of the reporting interval). The message carries no parameter of the reporting. It may activate the configured reporting of a session that has not started it, once
    @Test
    fun case_e65d42442019_statusMessageReadyActivatesTheMetricsReportingThatTheServiceAccessInformationConfiguresAndNothingElse() {
        val entry = QoeMetricsReportingSessionDataEntry()
        metricsEntries()[metricsId] = entry
        val configurations = metricsConfigured()
        assertNoMetricsReportingStarted("before", entry)
        status(PlayerStates.READY)
        waitForSent(SessionHandlerMessageTypes.GET_QOE_METRICS_REPORT)
        // drawn by the samplePercentage of the configuration, active, with an endpoint that is one of its serverAddresses and the timer of its reporting interval
        assertTrue(entry.drawn)
        assertTrue(entry.selected)
        assertTrue(entry.active)
        assertNotNull(entry.api)
        assertEquals(af.baseUrl, entry.reportingSelectedServerAddress)
        assertNotNull(entry.reportingTimer)
        assertEquals(listOf(SessionHandlerEvents.MetricsReporting.METRICS_REPORTING_ACTIVATED), events.filter { it in metricsEvents })
        // the configurations are what the Service Access Information gave, no record was added, and the message reached nobody else
        assertSame(configurations, metricsConfigured())
        assertEquals(setOf(metricsId), metricsEntries().keys)
        assertSame(entry, metricsEntries()[metricsId])
        assertEquals(5L, metricsConfigured()!!.single().reportingInterval)
        assertEquals(listOf(af.baseUrl), metricsConfigured()!!.single().serverAddresses)
        assertTrue(af.requests.isEmpty())
    }

    // The same message starts nothing where the Service Access Information does not call for metrics reporting: with no configuration no record is made and nothing is started; for a
    // configuration with a samplePercentage of 0 the client is drawn out, so it is not active, has no timer and is not asked for a report; for a configuration that has no record
    // of the session (the playback request makes the records) the message makes none
    @Test
    fun case_e65d42442019_statusMessageReadyStartsNoMetricsReportingWhereTheServiceAccessInformationDoesNotCallForIt() {
        useMetricsConfigurations(null)
        status(PlayerStates.READY)
        settle()
        assertTrue(metricsEntries().isEmpty())
        assertTrue(events.none { it in metricsEvents })
        assertTrue(sentTypes.none { it in metricsMessages })
        // a configuration that has no record
        sessions[clientId]!!.initializedSession = false
        useMetricsConfigurations(metricsConfigurationJson(100.0))
        status(PlayerStates.READY)
        settle()
        assertTrue(metricsEntries().isEmpty())
        assertTrue(events.none { it in metricsEvents })
        assertTrue(sentTypes.none { it in metricsMessages })
        // a samplePercentage of 0
        sessions[clientId]!!.initializedSession = false
        val entry = QoeMetricsReportingSessionDataEntry()
        metricsEntries()[metricsId] = entry
        useMetricsConfigurations(metricsConfigurationJson(0.0))
        status(PlayerStates.READY)
        settle()
        assertTrue(entry.drawn)
        assertNoMetricsReportingStarted("with a samplePercentage of 0", entry)
        assertEquals(0.0f, metricsConfigured()!!.single().samplePercentage)
    }

    // Neither a second READY nor any other state of the playback starts, stops or reconfigures the metrics reporting: with it not started they start nothing, and with it running the
    // records are what they were (the endpoint and its server address, the draw, the activity and the timers), no notification and no request to the Media Player is sent
    @Test
    fun case_e65d42442019_aSecondReadyAndEveryOtherPlaybackStateChangeNothingOfTheMetricsReporting() {
        val others = otherPlaybackStates()
        val entry = QoeMetricsReportingSessionDataEntry()
        metricsEntries()[metricsId] = entry
        for (state in others) {
            status(state)
            assertNoMetricsReportingStarted("state '$state', not started", entry)
        }
        status(PlayerStates.READY)
        waitForSent(SessionHandlerMessageTypes.GET_QOE_METRICS_REPORT)
        val check = holdMetrics()
        for (state in listOf(PlayerStates.READY) + others) {
            status(state)
            Thread.sleep(30)
            check("state '$state', running")
            assertTrue("state '$state' sent ${events.toList()}", events.none { it in metricsEvents })
            assertTrue("state '$state' sent ${sentTypes.toList()}", sentTypes.none { it in metricsMessages })
        }
        assertTrue(af.requests.isEmpty())
    }

    // The status message with the state ENDED stops the metrics reporting of the session whose reporting runs (the timers are disabled at the end of the media delivery session) and
    // does no more than that: METRICS_REPORTING_STOPPED is sent once, and the endpoint, the draw, the last report and the configurations stay, and the collection job is not
    // destroyed by it. With a session that does not report there is nothing to stop and no notification
    @Test
    fun case_295f2eb0941f_e65d42442019_statusMessageEndedStopsTheMetricsReportingOfTheSessionAndChangesNothingElseOfIt() {
        val entry = metricsRunning()
        entry.lastReport = "<QoeReport/>"
        val configurations = metricsConfigured()
        status(PlayerStates.ENDED)
        assertNull(entry.reportingTimer)
        assertNull(entry.singleReportTimer)
        assertFalse(entry.active)
        assertEquals(listOf(SessionHandlerEvents.MetricsReporting.METRICS_REPORTING_STOPPED), events.filter { it in metricsEvents })
        assertSame(entry, metricsEntries()[metricsId])
        assertSame(metricsApi, entry.api)
        assertEquals(af.baseUrl, entry.reportingSelectedServerAddress)
        assertTrue(entry.selected)
        assertTrue(entry.drawn)
        assertEquals("<QoeReport/>", entry.lastReport)
        assertSame(configurations, metricsConfigured())
        assertTrue(sentTypes.none { it in metricsMessages })
        assertTrue(af.requests.isEmpty())
        status(PlayerStates.ENDED)
        assertTrue("a second ENDED sent ${events.toList()}", events.none { it in metricsEvents })
        val idle = QoeMetricsReportingSessionDataEntry()
        metricsEntries()[metricsId] = idle
        status(PlayerStates.ENDED)
        assertTrue("ENDED of a session that does not report sent ${events.toList()}", events.none { it in metricsEvents })
    }

    // METRIC_THRESHOLD_CROSSED is the notice of the Media Stream Handler that a metric crossed a threshold of a configuration, not a command. It may make the Media Session Handler
    // ask the Media Player for the report of that configuration, and only where the configuration is already at work (the client drawn for it and an endpoint chosen): it changes
    // nothing of the record but the request of the report (reportRequested), sends no notification of the reporting and starts, stops and reconfigures nothing
    @Test
    fun case_e65d42442019_metricThresholdCrossedRequestsTheReportOfAConfigurationThatIsAtWorkAndChangesNothingElse() {
        val entry = metricsRunning()
        val check = holdMetrics()
        send(SessionHandlerMessageTypes.METRIC_THRESHOLD_CROSSED, thresholdBundle(metricsId))
        assertEquals(listOf(SessionHandlerMessageTypes.GET_QOE_METRICS_REPORT), sentTypes.toList())
        assertTrue("the report was not requested", entry.reportRequested)
        entry.reportRequested = false
        check("threshold crossed")
        assertTrue(events.none { it in metricsEvents })
        assertTrue(af.requests.isEmpty())
        assertTrue(entry.active)
    }

    // It may not start the reporting of a configuration that does not report: a record that is not drawn or has no endpoint, a configuration that has no record, a configuration that
    // the Service Access Information does not hold and a message that names no configuration make the Media Session Handler ask for no report and start nothing
    @Test
    fun case_e65d42442019_metricThresholdCrossedRequestsNoReportWhereTheConfigurationIsNotAtWorkAndStartsNothing() {
        val entry = QoeMetricsReportingSessionDataEntry()
        metricsEntries()[metricsId] = entry
        val check = holdMetrics()
        // a record that the playback request left: nobody drawn, no endpoint
        send(SessionHandlerMessageTypes.METRIC_THRESHOLD_CROSSED, thresholdBundle(metricsId))
        assertNoMetricsReportingStarted("a record that is not at work", entry)
        check("a record that is not at work")
        // drawn but without an endpoint, and an endpoint but not drawn
        entry.selected = true
        send(SessionHandlerMessageTypes.METRIC_THRESHOLD_CROSSED, thresholdBundle(metricsId))
        assertTrue(sentTypes.none { it in metricsMessages })
        entry.selected = false
        entry.api = metricsApi
        send(SessionHandlerMessageTypes.METRIC_THRESHOLD_CROSSED, thresholdBundle(metricsId))
        assertTrue(sentTypes.none { it in metricsMessages })
        assertFalse(entry.reportRequested)
        assertFalse(entry.active)
        entry.api = null
        // a configuration without a record, one that the Service Access Information does not hold, and no configuration in the message
        entry.selected = true
        entry.api = metricsApi
        metricsEntries().clear()
        send(SessionHandlerMessageTypes.METRIC_THRESHOLD_CROSSED, thresholdBundle(metricsId))
        assertTrue(sentTypes.none { it in metricsMessages })
        metricsEntries()["other"] = entry
        send(SessionHandlerMessageTypes.METRIC_THRESHOLD_CROSSED, thresholdBundle("other"))
        assertTrue(sentTypes.none { it in metricsMessages })
        send(SessionHandlerMessageTypes.METRIC_THRESHOLD_CROSSED, thresholdBundle(null))
        assertTrue(sentTypes.none { it in metricsMessages })
        assertTrue(events.none { it in metricsEvents })
        assertFalse(entry.active)
        assertFalse(entry.reportRequested)
    }

    // REPORT_QOE_METRICS is the report that the Media Stream Handler hands over, not a command. Where the reporting of the configuration runs, the Media Session Handler submits the
    // report to the Media AF of the configuration at M5 with the token of the session, resets the timer of the reporting interval, and tells the client that a new report has been
    // sent; it starts, stops and changes nothing else. Where the reporting of the configuration does not run (no record, the client not drawn, a configuration that the Service
    // Access Information does not hold) the message reaches nobody and starts nothing
    @Test
    fun case_e65d42442019_reportQoeMetricsIsSubmittedWhereTheReportingRunsAndStartsNothingWhereItDoesNot() {
        af.answer("POST", "provisioning-sessions/ps1/metrics-reporting/$metricsId", MediaAfDouble.Response(204))
        // no record, a record of a client that was not drawn, a configuration that is not held: nothing is submitted
        send(SessionHandlerMessageTypes.REPORT_QOE_METRICS, qoeReportBundle(metricsId))
        settle()
        assertTrue(metricsEntries().isEmpty())
        val idle = QoeMetricsReportingSessionDataEntry(api = metricsApi, reportingSelectedServerAddress = af.baseUrl)
        metricsEntries()[metricsId] = idle
        val check = holdMetrics()
        send(SessionHandlerMessageTypes.REPORT_QOE_METRICS, qoeReportBundle(metricsId))
        send(SessionHandlerMessageTypes.REPORT_QOE_METRICS, qoeReportBundle("other"))
        settle()
        check("not drawn")
        assertTrue(af.requests.isEmpty())
        assertFalse(idle.active)
        assertTrue(events.none { it in metricsEvents })
        // running: the report goes to the Media AF of the configuration, with the token of the session, once
        metricsEntries().clear()
        val entry = metricsRunning()
        val configurations = metricsConfigured()
        send(SessionHandlerMessageTypes.REPORT_QOE_METRICS, qoeReportBundle(metricsId, "<QoeReport id='1'/>"))
        waitForRequests(1)
        val request = af.requests.single()
        assertEquals("POST /3gpp-maf-session-handling/v1/provisioning-sessions/ps1/metrics-reporting/$metricsId", request.method + " " + request.path)
        assertEquals("Bearer t", request.authorization)
        assertTrue(request.contentType!!.startsWith(ContentTypes.QOE_REPORT_XML))
        assertEquals("<QoeReport id='1'/>", request.body)
        // the timer of the reporting interval is reset (a new timer replaces the one that ran) and the client is told of the new report
        assertNotSame(timer, entry.reportingTimer)
        assertNotNull(entry.reportingTimer)
        waitForEvent(SessionHandlerEvents.MetricsReporting.NEW_METRICS_REPORT)
        assertEquals("<QoeReport id='1'/>", entry.lastReport)
        assertEquals(metricsId, sessions[clientId]!!.lastMetricsConfigurationId)
        // nothing else of the reporting changed: the record, the endpoint, the draw, the activity and the configurations
        assertSame(entry, metricsEntries()[metricsId])
        assertSame(metricsApi, entry.api)
        assertEquals(af.baseUrl, entry.reportingSelectedServerAddress)
        assertTrue(entry.selected)
        assertTrue(entry.active)
        assertSame(configurations, metricsConfigured())
        assertTrue(events.none { it in setOf(SessionHandlerEvents.MetricsReporting.METRICS_REPORTING_ACTIVATED, SessionHandlerEvents.MetricsReporting.METRICS_REPORTING_STOPPED) })
        assertTrue(sentTypes.none { it in metricsMessages })
    }

    // The messages of the interface are the numbers of SessionHandlerMessageTypes: each one that the sweep of the metrics reporting leaves out is either one of the methods of the
    // media delivery session (clause 11.2) or has a test above that looks at what it may and may not do about the metrics reporting, which exists in this class
    @Test
    fun case_e65d42442019_everyMessageOfTheInterfaceIsSweptOrLookedAtByATestThatExists() {
        val lookedAt = mapOf(
            SessionHandlerMessageTypes.STATUS_MESSAGE to listOf(
                "case_e65d42442019_statusMessageReadyActivatesTheMetricsReportingThatTheServiceAccessInformationConfiguresAndNothingElse",
                "case_e65d42442019_statusMessageReadyStartsNoMetricsReportingWhereTheServiceAccessInformationDoesNotCallForIt",
                "case_e65d42442019_aSecondReadyAndEveryOtherPlaybackStateChangeNothingOfTheMetricsReporting",
                "case_295f2eb0941f_e65d42442019_statusMessageEndedStopsTheMetricsReportingOfTheSessionAndChangesNothingElseOfIt"
            ),
            SessionHandlerMessageTypes.METRIC_THRESHOLD_CROSSED to listOf(
                "case_e65d42442019_metricThresholdCrossedRequestsTheReportOfAConfigurationThatIsAtWorkAndChangesNothingElse",
                "case_e65d42442019_metricThresholdCrossedRequestsNoReportWhereTheConfigurationIsNotAtWorkAndStartsNothing"
            ),
            SessionHandlerMessageTypes.REPORT_QOE_METRICS to listOf("case_e65d42442019_reportQoeMetricsIsSubmittedWhereTheReportingRunsAndStartsNothingWhereItDoesNot"),
            SessionHandlerMessageTypes.GET_METRICS_REPORTING_STATUS to listOf("case_e65d42442019_onlyTheStatusRequestIsAnsweredAndItChangesNothing")
        )
        for ((number, names) in lookedAt) for (name in names) {
            assertTrue("message $number: no test $name", javaClass.methods.any { it.name == name && it.getAnnotation(Test::class.java) != null })
        }
        val sessionMethods = sessionMessages - SessionHandlerMessageTypes.STATUS_MESSAGE
        assertEquals(metricsLeftOut, sessionMethods + lookedAt.keys)
    }
}
