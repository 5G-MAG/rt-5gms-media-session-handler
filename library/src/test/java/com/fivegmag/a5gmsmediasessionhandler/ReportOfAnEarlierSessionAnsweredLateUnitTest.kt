package com.fivegmag.a5gmsmediasessionhandler

import android.os.Handler
import android.os.Messenger
import com.fivegmag.a5gmscommonlibrary.helpers.PlayerStates
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerEvents
import com.fivegmag.a5gmscommonlibrary.models.ServiceAccessInformation
import com.fivegmag.a5gmsmediasessionhandler.controller.ConsumptionReportingController
import com.fivegmag.a5gmsmediasessionhandler.controller.QoeMetricsReportingController
import com.fivegmag.a5gmsmediasessionhandler.models.ClientSessionData
import com.fivegmag.a5gmsmediasessionhandler.models.GeneralSessionStatus
import com.fivegmag.a5gmsmediasessionhandler.models.QoeMetricsReportingSessionDataEntry
import com.fivegmag.a5gmsmediasessionhandler.network.IConsumptionReportingApi
import com.fivegmag.a5gmsmediasessionhandler.network.IMetricsReportingApi
import com.fivegmag.a5gmsmediasessionhandler.service.OutgoingMessageHandler
import com.google.gson.Gson
import io.mockk.mockk
import io.mockk.verify
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.util.concurrent.CountDownLatch

/**
 * A consumption report or a metrics report that is on its way to the Media AF when the media delivery session ends is answered by the Media AF afterwards. The
 * answer belongs to the report of the session that ended: the Media Session Handler no longer maintains the properties of that session (clause 11.2.2.2 of
 * TS 26.510), so the answer does not become the most recently sent consumption report (table 11.5.2-1) of the media delivery session that the client has begun
 * meanwhile, and the notification NEW_CONSUMPTION_REPORT or NEW_METRICS_REPORT of table 11.5.2-2 or 11.6.2-2 (a new report is available and has been
 * sent, with the media delivery session identifier) is not sent for that new session, which has sent no report. The Media AF double holds the answer until
 * the test lets it go, so that the order is fixed.
 */
class ReportOfAnEarlierSessionAnsweredLateUnitTest {
    private val af = MediaAfDouble()
    private val calls = CallTracker()
    private val sessions = HashMap<Int, ClientSessionData>()
    private val outgoing: OutgoingMessageHandler = mockk(relaxed = true)
    private val retrofit = Retrofit.Builder().baseUrl(af.baseUrl).addConverterFactory(GsonConverterFactory.create()).client(calls.client).build()
    private val retrofitBuilder = Retrofit.Builder().baseUrl(af.baseUrl).addConverterFactory(GsonConverterFactory.create()).client(OkHttpClient())
    private val consumption = ConsumptionReportingController(sessions, retrofitBuilder, outgoing)
    private val qoe = QoeMetricsReportingController(sessions, retrofitBuilder, outgoing)
    private val sai: ServiceAccessInformation = Gson().fromJson(
        "{\"provisioningSessionId\":\"ps1\",\"clientConsumptionReportingConfiguration\":{\"serverAddresses\":[\"${af.baseUrl}\"],\"samplePercentage\":100," +
            "\"accessReporting\":false,\"reportingInterval\":5},\"clientMetricsReportingConfigurations\":[{\"metricsReportingConfigurationId\":\"c1\"," +
            "\"serverAddresses\":[\"${af.baseUrl}\"],\"scheme\":\"urn:3GPP:ns:PSS:DASH:QM10\",\"samplingPeriod\":1000,\"metrics\":[],\"samplePercentage\":100,\"reportingInterval\":5}]}",
        ServiceAccessInformation::class.java
    )

    private fun sessionOne() {
        sessions[1] = ClientSessionData(Messenger(null as Handler?)).also {
            it.mediaDeliverySessionId = "mds-1"
            it.initializedSession = true
            it.playbackState = PlayerStates.PLAYING
            it.generalStatus = GeneralSessionStatus.after("service", null, true)
            it.accessToken = "t"
            it.serviceAccessInformationSessionData.serviceAccessInformation = sai
        }
    }

    /** The session has ended and the client has begun another one (the identifier is new, the general status is there again) */
    private fun sessionTwo() {
        consumption.resetClientSession(1)
        qoe.resetClientSession(1)
        sessions[1]!!.mediaDeliverySessionId = "mds-2"
        sessions[1]!!.generalStatus = GeneralSessionStatus.after("service", null, true)
        sessions[1]!!.serviceAccessInformationSessionData.serviceAccessInformation = sai
    }

    private fun waitForRequests(count: Int) {
        val end = System.currentTimeMillis() + 10000
        while (af.requests.size < count && System.currentTimeMillis() < end) Thread.sleep(20)
    }

    @After
    fun stop() {
        consumption.resetClientSession(1)
        qoe.resetClientSession(1)
        af.close()
        calls.close()
    }

    // The consumption report of session 1 is in flight when session 2 begins and is answered then
    @Test
    fun theLateAnswerToAConsumptionReportOfAnEarlierSessionIsNotTheLastReportOfTheNewSession() {
        sessionOne()
        sessions[1]!!.consumptionReportingSessionData.api = retrofit.create(IConsumptionReportingApi::class.java)
        sessions[1]!!.consumptionReportingSessionData.selected = true
        val gate = CountDownLatch(1)
        af.answer("POST", "provisioning-sessions/ps1/consumption-reporting/", MediaAfDouble.Response(204, gate = gate))
        consumption.postConsumptionReport(1, "{\"sessionId\":\"mds-1\"}")
        waitForRequests(1)
        assertEquals(1, af.requests.size)
        sessionTwo()
        gate.countDown()
        assertTrue("the answer was not processed", calls.awaitIdle())
        assertNull("the report of the earlier session became the last report of the new session", sessions[1]!!.consumptionReportingSessionData.lastReport)
        verify(exactly = 0) { outgoing.sendNotification(SessionHandlerEvents.ConsumptionReporting.NEW_CONSUMPTION_REPORT, any(), any()) }
    }

    // The control: the answer to a report of the session that is still the session of the client is its last report, with the notification
    @Test
    fun theAnswerToAConsumptionReportOfTheCurrentSessionIsItsLastReport() {
        sessionOne()
        sessions[1]!!.consumptionReportingSessionData.api = retrofit.create(IConsumptionReportingApi::class.java)
        sessions[1]!!.consumptionReportingSessionData.selected = true
        af.answer("POST", "provisioning-sessions/ps1/consumption-reporting/", MediaAfDouble.Response(204))
        consumption.postConsumptionReport(1, "{\"sessionId\":\"mds-1\"}")
        waitForRequests(1)
        assertTrue("the answer was not processed", calls.awaitIdle())
        assertEquals("{\"sessionId\":\"mds-1\"}", sessions[1]!!.consumptionReportingSessionData.lastReport)
        verify(exactly = 1) { outgoing.sendNotification(SessionHandlerEvents.ConsumptionReporting.NEW_CONSUMPTION_REPORT, any(), any()) }
    }

    // The same for a metrics report
    @Test
    fun theLateAnswerToAMetricsReportOfAnEarlierSessionIsNotANewReportOfTheNewSession() {
        sessionOne()
        sessions[1]!!.qoeMetricsReportingSessionData["c1"] = QoeMetricsReportingSessionDataEntry(
            api = retrofit.create(IMetricsReportingApi::class.java), selected = true, drawn = true, scheme = "urn:3GPP:ns:PSS:DASH:QM10"
        )
        val gate = CountDownLatch(1)
        af.answer("POST", "provisioning-sessions/ps1/metrics-reporting/c1", MediaAfDouble.Response(204, gate = gate))
        qoe.postMetricsReport(1, sai.clientMetricsReportingConfigurations!!.first(), "<QoeReport/>")
        waitForRequests(1)
        assertEquals(1, af.requests.size)
        sessionTwo()
        gate.countDown()
        assertTrue("the answer was not processed", calls.awaitIdle())
        assertNull("the report of the earlier session is the last metrics report of the new session", sessions[1]!!.lastMetricsConfigurationId)
        verify(exactly = 0) { outgoing.sendNotification(SessionHandlerEvents.MetricsReporting.NEW_METRICS_REPORT, any(), any()) }
    }

    // The control: the answer to a metrics report of the current session is a new report of it, with the notification
    @Test
    fun theAnswerToAMetricsReportOfTheCurrentSessionIsANewReport() {
        sessionOne()
        sessions[1]!!.qoeMetricsReportingSessionData["c1"] = QoeMetricsReportingSessionDataEntry(
            api = retrofit.create(IMetricsReportingApi::class.java), selected = true, drawn = true, scheme = "urn:3GPP:ns:PSS:DASH:QM10"
        )
        af.answer("POST", "provisioning-sessions/ps1/metrics-reporting/c1", MediaAfDouble.Response(204))
        qoe.postMetricsReport(1, sai.clientMetricsReportingConfigurations!!.first(), "<QoeReport/>")
        waitForRequests(1)
        assertTrue("the answer was not processed", calls.awaitIdle())
        assertEquals("c1", sessions[1]!!.lastMetricsConfigurationId)
        assertTrue(sessions[1]!!.qoeMetricsReportingSessionData["c1"]!!.lastReport != null)
        verify(exactly = 1) { outgoing.sendNotification(SessionHandlerEvents.MetricsReporting.NEW_METRICS_REPORT, any(), any()) }
    }

    // The call of a report fails (the connection is dropped) when the client has begun a new session: no error is notified for the new session
    @Test
    fun theFailureOfAConsumptionReportOfAnEarlierSessionIsNoErrorOfTheNewSession() {
        DroppingServer().use { dropping ->
            sessionOne()
            sessions[1]!!.consumptionReportingSessionData.api = Retrofit.Builder().baseUrl(dropping.baseUrl).addConverterFactory(GsonConverterFactory.create()).client(calls.client).build()
                .create(IConsumptionReportingApi::class.java)
            consumption.postConsumptionReport(1, "{\"sessionId\":\"mds-1\"}")
            dropping.waitForRequests(1)
            assertEquals(1, dropping.requests.size)
            sessionTwo()
            dropping.release.countDown()
            assertTrue("the failure was not processed", calls.awaitIdle())
            verify(exactly = 0) { outgoing.sendNotification(SessionHandlerEvents.Error.ERROR_CONSUMPTION_REPORTING, any(), any()) }
        }
    }

    // The control: the failure of a report of the session that is still current is notified
    @Test
    fun theFailureOfAConsumptionReportOfTheCurrentSessionIsNotified() {
        DroppingServer().use { dropping ->
            sessionOne()
            sessions[1]!!.consumptionReportingSessionData.api = Retrofit.Builder().baseUrl(dropping.baseUrl).addConverterFactory(GsonConverterFactory.create()).client(calls.client).build()
                .create(IConsumptionReportingApi::class.java)
            consumption.postConsumptionReport(1, "{\"sessionId\":\"mds-1\"}")
            dropping.waitForRequests(1)
            dropping.release.countDown()
            assertTrue("the failure was not processed", calls.awaitIdle())
            verify(exactly = 1) { outgoing.sendNotification(SessionHandlerEvents.Error.ERROR_CONSUMPTION_REPORTING, any(), any()) }
        }
    }

    @Test
    fun theFailureOfAMetricsReportOfAnEarlierSessionIsNoErrorOfTheNewSession() {
        DroppingServer().use { dropping ->
            sessionOne()
            sessions[1]!!.qoeMetricsReportingSessionData["c1"] = QoeMetricsReportingSessionDataEntry(
                api = Retrofit.Builder().baseUrl(dropping.baseUrl).addConverterFactory(GsonConverterFactory.create()).client(calls.client).build().create(IMetricsReportingApi::class.java),
                selected = true, drawn = true, scheme = "urn:3GPP:ns:PSS:DASH:QM10"
            )
            qoe.postMetricsReport(1, sai.clientMetricsReportingConfigurations!!.first(), "<QoeReport/>")
            dropping.waitForRequests(1)
            assertEquals(1, dropping.requests.size)
            sessionTwo()
            dropping.release.countDown()
            assertTrue("the failure was not processed", calls.awaitIdle())
            verify(exactly = 0) { outgoing.sendNotification(SessionHandlerEvents.Error.ERROR_METRICS_REPORTING, any(), any()) }
        }
    }

    @Test
    fun theFailureOfAMetricsReportOfTheCurrentSessionIsNotified() {
        DroppingServer().use { dropping ->
            sessionOne()
            sessions[1]!!.qoeMetricsReportingSessionData["c1"] = QoeMetricsReportingSessionDataEntry(
                api = Retrofit.Builder().baseUrl(dropping.baseUrl).addConverterFactory(GsonConverterFactory.create()).client(calls.client).build().create(IMetricsReportingApi::class.java),
                selected = true, drawn = true, scheme = "urn:3GPP:ns:PSS:DASH:QM10"
            )
            qoe.postMetricsReport(1, sai.clientMetricsReportingConfigurations!!.first(), "<QoeReport/>")
            dropping.waitForRequests(1)
            dropping.release.countDown()
            assertTrue("the failure was not processed", calls.awaitIdle())
            verify(exactly = 1) { outgoing.sendNotification(SessionHandlerEvents.Error.ERROR_METRICS_REPORTING, any(), any()) }
        }
    }
}
