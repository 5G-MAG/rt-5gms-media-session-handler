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
import com.fivegmag.a5gmsmediasessionhandler.models.ServiceAccessInformationSessionData
import com.fivegmag.a5gmsmediasessionhandler.network.IConsumptionReportingApi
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
    private val timer = Timer(true)

    /** What the Media Session Handler does at M6 other than about the reporting, so that the sweep does not send it */
    private val leftOut = setOf(
        SessionHandlerMessageTypes.REGISTER_CLIENT,
        SessionHandlerMessageTypes.UNREGISTER_CLIENT,
        SessionHandlerMessageTypes.SET_M5_ENDPOINT,
        SessionHandlerMessageTypes.STATUS_MESSAGE,
        SessionHandlerMessageTypes.START_PLAYBACK_BY_SERVICE_LIST_ENTRY_MESSAGE,
        SessionHandlerMessageTypes.CREATE_MEDIA_DELIVERY_SESSION,
        SessionHandlerMessageTypes.DESTROY_MEDIA_DELIVERY_SESSION,
        SessionHandlerMessageTypes.LAUNCH_SERVICE_URL,
        SessionHandlerMessageTypes.CONSUMPTION_REPORT,
        SessionHandlerMessageTypes.GET_CONSUMPTION_REPORTING_STATUS,
        SessionHandlerMessageTypes.SET_CONSUMPTION_REPORTING_PREFERENCES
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

    private val configuration = """{"serverAddresses":["${af.baseUrl}"],"samplePercentage":100.0,"reportingInterval":5,"accessReporting":false}"""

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
                """{"provisioningSessionId":"ps1","clientConsumptionReportingConfiguration":$configuration}""",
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

    private fun sweep(state: String) {
        val before = held()
        val tried = ArrayList<Int>()
        for (what in 0..99) {
            if (what in leftOut) continue
            send(what)
            tried.add(what)
            assertUnchanged("message $what ($state)", before)
            assertTrue("message $what ($state) sent ${events.filter { it in reportingEvents }}", events.none { it in reportingEvents })
            assertTrue("message $what ($state) sent ${sentTypes.filter { it in reportingMessages }}", sentTypes.none { it in reportingMessages })
        }
        // the sweep reached the numbers of the interface of the Media Session Handler, from the first to the last
        assertTrue(tried.containsAll(listOf(SessionHandlerMessageTypes.GET_CONSUMPTION_REPORT, SessionHandlerMessageTypes.UPDATE_PLAYBACK_CONSUMPTION_REPORTING_CONFIGURATION, SessionHandlerMessageTypes.GET_CONSUMPTION_REPORTING_STATUS_REPLY, SessionHandlerMessageTypes.GET_METRICS_REPORTING_STATUS, SessionHandlerMessageTypes.REPORT_QOE_METRICS)))
        assertEquals(100 - leftOut.size, tried.size)
        Thread.sleep(100)
        assertTrue("a report reached the Media AF", af.requests.none { it.path.contains("consumption-reporting") })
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
}
