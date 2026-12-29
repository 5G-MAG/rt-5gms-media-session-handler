package com.fivegmag.a5gmsmediasessionhandler

import android.os.Bundle
import android.os.Handler
import android.os.Message
import android.os.Messenger
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerBundleKeys as Keys
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerEvents
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerMessageTypes
import com.fivegmag.a5gmscommonlibrary.models.ClientConsumptionReportingConfiguration
import com.fivegmag.a5gmscommonlibrary.models.ServiceAccessInformation
import com.fivegmag.a5gmsmediasessionhandler.controller.ClientKey
import com.fivegmag.a5gmsmediasessionhandler.models.ClientSessionData
import com.fivegmag.a5gmsmediasessionhandler.models.ConsumptionReportingSessionData
import com.fivegmag.a5gmsmediasessionhandler.models.QoeMetricsReportingSessionDataEntry
import com.fivegmag.a5gmsmediasessionhandler.models.ServiceAccessInformationSessionData
import com.fivegmag.a5gmsmediasessionhandler.network.IConsumptionReportingApi
import com.fivegmag.a5gmsmediasessionhandler.network.IMetricsReportingApi
import com.fivegmag.a5gmsmediasessionhandler.service.IncomingMessageHandler
import com.fivegmag.a5gmsmediasessionhandler.service.OutgoingMessageHandler
import com.google.gson.Gson
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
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
 * Left out of the sweep are the messages that the Media Session Handler needs for something other than a command of the reporting, each for its own reason:
 * REGISTER_CLIENT and UNREGISTER_CLIENT (the client), SET_M5_ENDPOINT (the Media AF that the application names for M5: it discards the Service Access Information that
 * the session holds, and with it the configuration that the reporting follows), CREATE_MEDIA_DELIVERY_SESSION, DESTROY_MEDIA_DELIVERY_SESSION,
 * START_PLAYBACK_BY_SERVICE_LIST_ENTRY_MESSAGE and LAUNCH_SERVICE_URL (the media delivery session that the reporting belongs to), STATUS_MESSAGE (the state of the
 * playback that the Media Player reports: the first READY starts the reporting and ENDED stops it, which is the life of the session and no method),
 * CONSUMPTION_REPORT (the report that the Media Player hands over), GET_CONSUMPTION_REPORTING_STATUS (the status request, looked at by its own test) and
 * SET_CONSUMPTION_REPORTING_PREFERENCES (the preference of the user: an implementation choice of the Media Session Handler that the clause does not define and that only
 * keeps reports back, see ConsumptionReportingPreferencesUnitTest; looked at by its own test).
 *
 * Clause 11.6.1 says the same of Metrics Reporting: no methods are exposed by the Media Session Handler in this release to control Metrics Reporting by the Media
 * Session Handler. The same sweep is made for it, with what the Media Session Handler holds of the metrics reporting of the session (the record of each metrics
 * reporting configuration: the endpoint, the draw, the activity, the timers, the scheme, the last report; the configurations of the Service Access Information),
 * the notifications METRICS_REPORTING_ACTIVATED, METRICS_REPORTING_STOPPED and NEW_METRICS_REPORT, the requests to the Media Player (GET_QOE_METRICS_REPORT,
 * DESTROY_METRICS_COLLECTION_JOB, CMCD_CONFIGURATION_UPDATE and CMCD_LOCATION_UPDATE), the status reply and the reports that reach the Media AF. The messages left out are
 * those of the media delivery session (as above) and, for their own reasons, REPORT_QOE_METRICS (the report that the Media Stream Handler hands over),
 * METRIC_THRESHOLD_CROSSED (the notice of the Media Stream Handler that a metric crossed a threshold of a configuration, after which the report is requested as the
 * configuration says, which is the configuration at work and no command) and GET_METRICS_REPORTING_STATUS (the status request, looked at by its own test).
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
}
