package com.fivegmag.a5gmsmediasessionhandler

import android.os.Bundle
import android.os.Handler
import android.os.Message
import android.os.Messenger
import android.os.Parcelable
import com.fivegmag.a5gmscommonlibrary.helpers.PlayerStates
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerBundleKeys as Keys
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerMessageTypes
import com.fivegmag.a5gmscommonlibrary.models.ServiceAccessInformation
import com.fivegmag.a5gmscommonlibrary.qoeMetricsReporting.QoeMetricsResponse
import com.fivegmag.a5gmsmediasessionhandler.controller.ClientKey
import com.fivegmag.a5gmsmediasessionhandler.models.ClientSessionData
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
import java.util.Timer
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The interval timers of consumption reporting (clause 5.3.6.1 of TS 26.510) and of metrics reporting (clause 5.3.5.1) after the end of the media delivery
 * session. Both clauses say that a report that is produced resets the interval timer and starts its countdown again, and that the reporting entity disables
 * the timer when the media delivery session comes to an end; both list the end of the session among the occasions for a report, so the last report of a
 * session is produced at its end. The Media Session Handler takes the playback state ENDED of the Media Stream Handler for that end and stops the timers
 * then. The Media Stream Handler hands over the last report at the end of the playback and the Media Session Handler submits it: the report must not
 * start the timer again, or the Media Session Handler goes on asking the Media Player for reports after the session has ended.
 */
class ReportingTimerAfterSessionEndUnitTest {
    private val af = MediaAfDouble()
    private val sessions = HashMap<Int, ClientSessionData>()
    private val outgoing: OutgoingMessageHandler = mockk(relaxed = true)
    private val handler = IncomingMessageHandler(sessions, outgoing)
    private val replyTo = Messenger(null as Handler?)
    private val clientId = ClientKey.of(edgeMessage(SessionHandlerMessageTypes.STATUS_MESSAGE, replyTo))
    private val sentTypes = CopyOnWriteArrayList<Int>()
    private val retrofit = Retrofit.Builder().baseUrl(af.baseUrl).addConverterFactory(GsonConverterFactory.create()).client(OkHttpClient()).build()
    private val consumptionApi = retrofit.create(IConsumptionReportingApi::class.java)
    private val metricsApi = retrofit.create(IMetricsReportingApi::class.java)
    private val metricsId = "cfg-1"
    private val timer = Timer(true)

    private fun useConfigurations(intervalSeconds: Int) {
        sessions[clientId]!!.serviceAccessInformationSessionData = ServiceAccessInformationSessionData(
            serviceAccessInformation = Gson().fromJson(
                """{"provisioningSessionId":"ps1","clientConsumptionReportingConfiguration":{"serverAddresses":["${af.baseUrl}"],"samplePercentage":100.0,"reportingInterval":$intervalSeconds,"accessReporting":false},
                    "clientMetricsReportingConfigurations":[{"metricsReportingConfigurationId":"$metricsId","serverAddresses":["${af.baseUrl}"],"scheme":"urn:3GPP:ns:PSS:DASH:QM10","samplingPeriod":1000,"metrics":["BufferLevel"],"reportingInterval":$intervalSeconds,"samplePercentage":100.0}]}""",
                ServiceAccessInformation::class.java
            )
        )
    }

    @Before
    fun start() {
        every { outgoing.sendMessage(any(), any(), any()) } answers { sentTypes.add(firstArg()) }
        handler.initialize(Properties().apply { setProperty("defaultServiceAccessInformationTimerInterval", "3600") })
        val data = ClientSessionData(replyTo)
        data.mediaDeliverySessionId = "mds-1"
        data.generalStatus = GeneralSessionStatus("movie-7", "http://127.0.0.1/sai/manifest.mpd")
        data.accessToken = "t"
        sessions[clientId] = data
        useConfigurations(5)
    }

    @After
    fun stop() {
        timer.cancel()
        handler.reset()
        af.close()
    }

    /** A bundle that answers every key: the strings with the media delivery session identifier, the booleans with true */
    private fun full(): Bundle {
        val bundle = mockk<Bundle>(relaxed = true)
        every { bundle.containsKey(any()) } returns true
        every { bundle.getString(any()) } returns "mds-1"
        every { bundle.getString(Keys.CLIENT_INSTANCE_ID) } returns null
        every { bundle.getBoolean(any()) } returns true
        return bundle
    }

    private fun send(what: Int, bundle: Bundle) {
        val msg = mockk<Message>(relaxed = true)
        every { msg.data } returns bundle
        every { msg.peekData() } returns bundle
        msg.replyTo = replyTo
        msg.what = what
        handler.IncomingHandler().handleMessage(msg)
    }

    private fun status(state: String) {
        val bundle = full()
        every { bundle.getString("playbackState", "") } returns state
        every { bundle.getString("playbackState") } returns state
        send(SessionHandlerMessageTypes.STATUS_MESSAGE, bundle)
    }

    private fun consumptionReport() {
        val bundle = full()
        every { bundle.getString("consumptionReport") } returns """{"consumptionReportingUnits":[]}"""
        send(SessionHandlerMessageTypes.CONSUMPTION_REPORT, bundle)
    }

    private fun qoeReport() {
        val bundle = full()
        every { bundle.getParcelable<Parcelable>("qoeMetricsResponse") } returns QoeMetricsResponse("<QoeReport/>", metricsId)
        send(SessionHandlerMessageTypes.REPORT_QOE_METRICS, bundle)
    }

    private fun waitForRequests(count: Int) {
        val end = System.currentTimeMillis() + 10000
        while (af.requests.size < count && System.currentTimeMillis() < end) Thread.sleep(20)
        Thread.sleep(100)
    }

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

    private fun consumption() = sessions[clientId]!!.consumptionReportingSessionData

    /** The consumption reporting of the session is running: the endpoint chosen, the client drawn, active, with its interval timer */
    private fun consumptionRunning() {
        val data = consumption()
        data.api = consumptionApi
        data.reportingSelectedServerAddress = af.baseUrl
        data.selected = true
        data.active = true
        data.reportingTimer = timer
    }

    private fun metricsRunning(): QoeMetricsReportingSessionDataEntry {
        val entry = QoeMetricsReportingSessionDataEntry(
            api = metricsApi, reportingTimer = timer, reportingSelectedServerAddress = af.baseUrl, scheme = "urn:3GPP:ns:PSS:DASH:QM10",
            selected = true, drawn = true, active = true, sessionStartMs = System.nanoTime() / 1_000_000L
        )
        sessions[clientId]!!.qoeMetricsReportingSessionData[metricsId] = entry
        return entry
    }

    // The last consumption report of the session reaches the Media Session Handler after the status message of the end (the two messages of the Media Stream Handler have no
    // order of their own): the report is submitted to the Media AF, as it is the report of the end of the session, and the interval timer that the end disabled stays disabled
    @Test
    fun case_ba6469f9d492_consumptionReportAfterTheEndIsSubmittedAndTheIntervalTimerStaysDisabled() {
        consumptionRunning()
        status(PlayerStates.ENDED)
        assertNull(consumption().reportingTimer)
        withJson {
            af.answer("POST", "provisioning-sessions/ps1/consumption-reporting/", MediaAfDouble.Response(204))
            consumptionReport()
            waitForRequests(1)
        }
        assertEquals(1, af.requests.size)
        assertNull("the report that came after the end started the interval timer again", consumption().reportingTimer)
        assertFalse(consumption().active)
    }

    // With an interval of one second the effect shows itself: the Media Player is asked for no further report after the end of the session
    @Test
    fun case_ba6469f9d492_noReportIsRequestedFromTheMediaPlayerAfterTheEndOfTheSession() {
        useConfigurations(1)
        consumptionRunning()
        status(PlayerStates.ENDED)
        withJson {
            af.answer("POST", "provisioning-sessions/ps1/consumption-reporting/", MediaAfDouble.Response(204))
            consumptionReport()
            waitForRequests(1)
        }
        sentTypes.clear()
        Thread.sleep(2500)
        assertTrue("the Media Player was asked for a report after the end: ${sentTypes.toList()}", SessionHandlerMessageTypes.GET_CONSUMPTION_REPORT !in sentTypes)
    }

    // The other order: the last report before the status message of the end is submitted and the end then disables the timer
    @Test
    fun case_ba6469f9d492_af3281990e60_consumptionReportBeforeTheEndIsSubmittedAndTheEndDisablesTheIntervalTimer() {
        consumptionRunning()
        withJson {
            af.answer("POST", "provisioning-sessions/ps1/consumption-reporting/", MediaAfDouble.Response(204))
            consumptionReport()
            waitForRequests(1)
        }
        assertEquals(1, af.requests.size)
        assertNotNull(consumption().reportingTimer)
        status(PlayerStates.ENDED)
        assertNull(consumption().reportingTimer)
    }

    // The same for the metrics reporting (clause 5.3.5.1): the report of the end of the media delivery session is submitted, and it does not start the timers again
    @Test
    fun case_metricsReportAfterTheEndIsSubmittedAndTheIntervalTimerStaysDisabled() {
        val entry = metricsRunning()
        status(PlayerStates.ENDED)
        assertNull(entry.reportingTimer)
        af.answer("POST", "provisioning-sessions/ps1/metrics-reporting/$metricsId", MediaAfDouble.Response(204))
        qoeReport()
        waitForRequests(1)
        assertEquals(1, af.requests.size)
        assertNull("the report that came after the end started the interval timer again", entry.reportingTimer)
        assertNull(entry.singleReportTimer)
        assertFalse(entry.active)
    }
}
