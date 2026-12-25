package com.fivegmag.a5gmsmediasessionhandler

import android.os.Handler
import android.os.Messenger
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerBundleKeys
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerMessageTypes
import com.fivegmag.a5gmscommonlibrary.models.ServiceAccessInformation
import com.fivegmag.a5gmsmediasessionhandler.controller.ClientKey
import com.fivegmag.a5gmsmediasessionhandler.controller.ConsumptionReportingController
import com.fivegmag.a5gmsmediasessionhandler.models.ClientSessionData
import com.fivegmag.a5gmsmediasessionhandler.models.ServiceAccessInformationSessionData
import com.fivegmag.a5gmsmediasessionhandler.network.IConsumptionReportingApi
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
import org.junit.Before
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory

/**
 * The consumption reporting user preferences: "The Media Player transmits consumption reporting user preferences to the Media Session Handler"
 * (steps 8 and 2 of the consumption reporting procedures of clauses 5.6.1 and 5.12.3 of TS 26.501 V19.4.0). No clause defines the preferences. Implementation
 * choice (the specification is silent): the preference is whether the user allows consumption reports to be sent, true while none was sent; it holds
 * for every media delivery session of the sender, and while it is false the Media Session Handler neither asks the Media Player for reports nor sends
 * one. Case 86f3a98240fb of ProjectTrackers issue 338.
 */
class ConsumptionReportingPreferencesUnitTest {
    private val af = MediaAfDouble()
    private val retrofit = Retrofit.Builder().baseUrl(af.baseUrl).addConverterFactory(GsonConverterFactory.create()).client(OkHttpClient()).build()
    private val sessions = HashMap<Int, ClientSessionData>()
    private val outgoing: OutgoingMessageHandler = mockk(relaxed = true)
    private val consumption = ConsumptionReportingController(sessions, Retrofit.Builder(), outgoing)
    private val replyTo = Messenger(null as Handler?)
    private val clientId = ClientKey.of(preferences(true))

    private fun preferences(enabled: Boolean) =
        edgeMessage(SessionHandlerMessageTypes.SET_CONSUMPTION_REPORTING_PREFERENCES, replyTo, SessionHandlerBundleKeys.CONSUMPTION_REPORTING_ENABLED to enabled)

    private fun report(body: String = """{"consumptionReportingUnits":[]}""") =
        edgeMessage(SessionHandlerMessageTypes.CONSUMPTION_REPORT, replyTo, SessionHandlerBundleKeys.CONSUMPTION_REPORT to body)

    init {
        sessions[clientId] = ClientSessionData(replyTo)
        sessions[clientId]!!.serviceAccessInformationSessionData = ServiceAccessInformationSessionData(
            serviceAccessInformation = Gson().fromJson(
                """{"provisioningSessionId":"ps1","clientConsumptionReportingConfiguration":{"serverAddresses":[],"samplePercentage":100.0,"accessReporting":false}}""",
                ServiceAccessInformation::class.java
            )
        )
        sessions[clientId]!!.accessToken = "t"
        sessions[clientId]!!.consumptionReportingSessionData.api = retrofit.create(IConsumptionReportingApi::class.java)
        sessions[clientId]!!.consumptionReportingSessionData.selected = true
        af.answer("POST", "provisioning-sessions/ps1/consumption-reporting/", MediaAfDouble.Response(204))
    }

    // the JSON of the Android platform does nothing in a unit test: the report that the Media Session Handler completes with the session identifier is the same text here
    @Before
    fun start() {
        mockkConstructor(JSONObject::class)
        every { anyConstructed<JSONObject>().put(any<String>(), any<Any>()) } answers { self as JSONObject }
        every { anyConstructed<JSONObject>().toString() } returns """{"sessionId":"s"}"""
    }

    @After
    fun stop() {
        unmockkConstructor(JSONObject::class)
        consumption.resetClientSession(clientId)
        af.close()
    }

    private fun waitFor(count: Int) {
        val end = System.currentTimeMillis() + 3000
        while (af.requests.size < count && System.currentTimeMillis() < end) Thread.sleep(20)
        Thread.sleep(100)
    }

    @Test
    fun case_86f3a98240fb_withoutAPreferenceTheReportsAreSent() {
        assertTrue(consumption.reportingAllowedByUser(clientId))
        consumption.handleConsumptionReportMessage(report())
        waitFor(1)
        assertEquals(1, af.requests.size)
    }

    @Test
    fun case_86f3a98240fb_aReportIsNotSentWhileTheUserDoesNotAllowIt() {
        consumption.handleSetPreferences(preferences(false))
        consumption.handleConsumptionReportMessage(report())
        waitFor(1)
        assertEquals(0, af.requests.size)
        assertEquals(null, sessions[clientId]!!.consumptionReportingSessionData.lastReport)
    }

    @Test
    fun case_86f3a98240fb_theMediaPlayerIsNotAskedForReportsWhileTheUserDoesNotAllowThem() {
        consumption.handleSetPreferences(preferences(false))
        consumption.requestConsumptionReportFromClient(clientId)
        verify(exactly = 0) { outgoing.sendMessage(SessionHandlerMessageTypes.GET_CONSUMPTION_REPORT, any(), any()) }
        consumption.handleSetPreferences(preferences(true))
        consumption.requestConsumptionReportFromClient(clientId)
        verify(exactly = 1) { outgoing.sendMessage(SessionHandlerMessageTypes.GET_CONSUMPTION_REPORT, any(), replyTo) }
    }

    @Test
    fun case_86f3a98240fb_reportsAreSentAgainWhenTheUserAllowsThemAgain() {
        consumption.handleSetPreferences(preferences(false))
        consumption.handleSetPreferences(preferences(true))
        consumption.handleConsumptionReportMessage(report())
        waitFor(1)
        assertEquals(1, af.requests.size)
    }

    // the preference holds for the next media delivery session of the client, and ends with the client
    @Test
    fun case_86f3a98240fb_thePreferenceHoldsForTheNextMediaDeliverySessionAndEndsWithTheClient() {
        consumption.handleSetPreferences(preferences(false))
        consumption.resetClientSession(clientId)
        assertEquals(false, consumption.reportingAllowedByUser(clientId))
        consumption.clientGone(clientId)
        assertEquals(true, consumption.reportingAllowedByUser(clientId))
    }

    @Test
    fun case_86f3a98240fb_aMessageWithoutTheKeyChangesNothing() {
        consumption.handleSetPreferences(preferences(false))
        consumption.handleSetPreferences(edgeMessage(SessionHandlerMessageTypes.SET_CONSUMPTION_REPORTING_PREFERENCES, replyTo))
        assertEquals(false, consumption.reportingAllowedByUser(clientId))
    }
}
