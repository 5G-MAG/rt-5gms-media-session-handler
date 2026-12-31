package com.fivegmag.a5gmsmediasessionhandler

import android.os.Handler
import android.os.Messenger
import com.fivegmag.a5gmscommonlibrary.helpers.ContentTypes
import com.fivegmag.a5gmscommonlibrary.helpers.PlayerStates
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerBundleKeys as Keys
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerEvents
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerMessageTypes
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlingStates
import com.fivegmag.a5gmscommonlibrary.models.EntryPoint
import com.fivegmag.a5gmscommonlibrary.models.StreamingAccess
import com.fivegmag.a5gmsmediasessionhandler.controller.ClientKey
import com.fivegmag.a5gmsmediasessionhandler.models.ClientSessionData
import com.fivegmag.a5gmsmediasessionhandler.service.IncomingMessageHandler
import com.fivegmag.a5gmsmediasessionhandler.service.OutgoingMessageHandler
import com.google.gson.Gson
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Properties
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The subfunctions of the Media Session Handler that clause 4.2.2 of the 5G Media Streaming architecture specification names (Metrics Collection and Reporting, Consumption
 * Collection and Reporting, Dynamic Policy, Network Assistance): the row 5ed84ad51d58 of the board is the sentence "The UE may include many detailed subfunctions that can be
 * used individually or controlled individually by the 5GMSd-Aware Application", a statement of what is allowed, so it is read as this: each subfunction works on its own, with
 * no other subfunction in use. A Service Access Information that configures exactly one of them gives a session in which that one runs and answers the application, and
 * nothing of the other two starts or reaches its Media AF API. The Media AF at M5 is a double for the Service Access Information and one for each API; the application
 * and the Media Stream Handler are played by the test, which sends the messages of M6d and M11d to the real message handler. Network Assistance is not part of the
 * test: its Network Assistance Session needs the IPv4 address of the UE and the resolution of the domain name of the Media AS, which a test on a JVM does not have.
 */
class MediaSessionHandlerSubfunctionsRowUnitTest {
    /** What the Media Session Handler sent: the message type or the event, and the values of the bundle at that time */
    data class Sent(val type: Int?, val event: String?, val values: Map<String, Any?>)

    private val af = MediaAfDouble()
    private val consumptionAf = MediaAfDouble()
    private val metricsAf = MediaAfDouble()
    private val policyAf = MediaAfDouble()
    private val sessions = HashMap<Int, ClientSessionData>()
    private val outgoing: OutgoingMessageHandler = mockk(relaxed = true)
    private val recorder = BundleRecorder()
    private val handler = IncomingMessageHandler(sessions, outgoing)
    private val incoming by lazy { handler.IncomingHandler() }
    private val replyTo = Messenger(null as Handler?)
    private val clientId = ClientKey.of(edgeMessage(SessionHandlerMessageTypes.STATUS_MESSAGE, replyTo))
    private val sent = CopyOnWriteArrayList<Sent>()
    private val mpd = EntryPoint("${af.apiRoot}/sai/manifest.mpd", ContentTypes.DASH, arrayListOf("urn:mpeg:dash:profile:isoff-live:2011"))
    private val policies = "/3gpp-maf-session-handling/v1/provisioning-sessions/ps1/dynamic-policies/"

    @Before
    fun start() {
        mockkStatic(kotlinx.coroutines.Dispatchers::class)
        every { kotlinx.coroutines.Dispatchers.Main } returns ServiceUrlLaunchRowsUnitTest.TestMain
        recorder.start()
        every { outgoing.sendMessage(any(), any(), any()) } answers { sent.add(Sent(firstArg(), null, LinkedHashMap(recorder.values))); recorder.clear() }
        every { outgoing.sendNotification(any(), any(), any()) } answers { sent.add(Sent(null, firstArg(), LinkedHashMap(recorder.values))); recorder.clear() }
        handler.initialize(Properties().apply { setProperty("defaultServiceAccessInformationTimerInterval", "3600") })
        sessions[clientId] = ClientSessionData(replyTo)
        incoming.handleMessage(edgeMessage(SessionHandlerMessageTypes.SET_M5_ENDPOINT, replyTo, "m5BaseUrl" to af.baseUrl))
        val policy = """{"dynamicPolicyId":"d1","provisioningSessionId":"ps1","sessionId":"s","policyTemplateId":"pt-1","applicationFlowBindings":[],"qosEnforcement":true,"l4SEnabled":false,"qoSMonitoringEnabled":false}"""
        policyAf.answerPath("POST", policies, MediaAfDouble.Response(201, policy, headers = mapOf("ETag" to "\"v1\"")))
    }

    @After
    fun stop() {
        handler.reset()
        recorder.stop()
        unmockkStatic(kotlinx.coroutines.Dispatchers::class)
        listOf(af, consumptionAf, metricsAf, policyAf).forEach { it.close() }
    }

    private fun waitFor(what: String, condition: () -> Boolean) {
        val end = System.currentTimeMillis() + 15000
        while (!condition() && System.currentTimeMillis() < end) Thread.sleep(20)
        assertTrue(what, condition())
    }

    private fun events() = sent.mapNotNull { it.event }

    private fun send(what: Int, vararg entries: Pair<String, Any?>) = incoming.handleMessage(edgeMessage(what, replyTo, *entries))

    /**
     * The Service Access Information of the service with the Media Entry Point and exactly the subfunctions that the test names. The intervals of reporting are an hour, so
     * that no report is due during the test.
     */
    private fun serve(consumption: Boolean, metrics: Boolean, policy: Boolean) {
        val parts = ArrayList<String>()
        parts.add(""""provisioningSessionId":"ps1","streamingAccess":${Gson().toJson(StreamingAccess(arrayListOf(mpd)))}""")
        if (consumption) {
            parts.add(""""clientConsumptionReportingConfiguration":{"serverAddresses":["${consumptionAf.baseUrl}"],"samplePercentage":100.0,"reportingInterval":3600,"accessReporting":false}""")
        }
        if (metrics) {
            parts.add(""""clientMetricsReportingConfigurations":[{"metricsReportingConfigurationId":"m1","serverAddresses":["${metricsAf.baseUrl}"],"scheme":"urn:3GPP:ns:PSS:DASH:QM10","samplingPeriod":1000,"metrics":["BufferLevel"],"reportingInterval":3600,"samplePercentage":100.0}]""")
        }
        if (policy) {
            parts.add(""""dynamicPolicyInvocationConfiguration":{"serverAddresses":["${policyAf.baseUrl}"],"policyTemplateBindings":[{"externalReference":"sop-1","policyTemplateId":"pt-1"}],"sdfMethods":["DOMAIN_NAME"]}""")
        }
        af.answer("GET", "service-access-information/svc-1", MediaAfDouble.Response(200, "{" + parts.joinToString(",") + "}"))
    }

    /** The application creates the media delivery session for the service; returns its identifier */
    private fun create(): String {
        send(SessionHandlerMessageTypes.CREATE_MEDIA_DELIVERY_SESSION, Keys.SERVICE_ID to "svc-1", Keys.CONTENT_ID to "movie-7", Keys.ENTRY_POINT to mpd.locator)
        waitFor("no reply to CREATE_MEDIA_DELIVERY_SESSION") { sent.any { it.type == SessionHandlerMessageTypes.CREATE_MEDIA_DELIVERY_SESSION_REPLY } }
        val reply = sent.first { it.type == SessionHandlerMessageTypes.CREATE_MEDIA_DELIVERY_SESSION_REPLY }
        assertEquals(true, reply.values["succeeded"])
        assertEquals(SessionHandlingStates.ACTIVE, reply.values[Keys.SESSION_HANDLING_STATE])
        return reply.values[Keys.MEDIA_DELIVERY_SESSION_IDENTIFIER] as String
    }

    /** The Media Stream Handler tells that the playback is ready, which starts the reporting that the Service Access Information configures */
    private fun playbackReady() {
        val ready = edgeMessage(SessionHandlerMessageTypes.STATUS_MESSAGE, replyTo)
        every { ready.data.getString("playbackState", "") } returns PlayerStates.READY
        incoming.handleMessage(ready)
    }

    /** The application asks for the activation of the Service Operation Point sop-1; whether the Media Session Handler reports success */
    private fun activatePolicy(identifier: String): Boolean {
        sent.removeAll { it.type == SessionHandlerMessageTypes.ACTIVATE_POLICY_REPLY }
        send(SessionHandlerMessageTypes.ACTIVATE_POLICY, Keys.MEDIA_DELIVERY_SESSION_IDENTIFIER to identifier, Keys.SERVICE_OPERATION_POINT_REFERENCE to "sop-1")
        waitFor("no reply to ACTIVATE_POLICY") { sent.any { it.type == SessionHandlerMessageTypes.ACTIVATE_POLICY_REPLY } }
        return sent.first { it.type == SessionHandlerMessageTypes.ACTIVATE_POLICY_REPLY }.values[Keys.SUCCEEDED] == true
    }

    private fun lines(double: MediaAfDouble) = double.requests.map { it.method + " " + it.path }

    // Consumption Collection and Reporting on its own: the playback state READY activates consumption reporting, metrics reporting is not activated, and the application, which
    // has no Dynamic Policy configured, is told that the activation of a policy does not succeed, without any request to a Media AF API that the Service Access Information
    // does not name
    @Test
    fun case_5ed84ad51d58_consumptionReportingRunsAloneWhenOnlyItIsConfigured() {
        serve(consumption = true, metrics = false, policy = false)
        val identifier = create()
        playbackReady()
        waitFor("no CONSUMPTION_REPORTING_ACTIVATED") { events().contains(SessionHandlerEvents.ConsumptionReporting.CONSUMPTION_REPORTING_ACTIVATED) }
        assertFalse(activatePolicy(identifier))
        Thread.sleep(300)
        assertFalse(events().contains(SessionHandlerEvents.MetricsReporting.METRICS_REPORTING_ACTIVATED))
        assertEquals(emptyList<String>(), lines(metricsAf))
        assertEquals(emptyList<String>(), lines(policyAf))
    }

    // Metrics Collection and Reporting on its own
    @Test
    fun case_5ed84ad51d58_metricsReportingRunsAloneWhenOnlyItIsConfigured() {
        serve(consumption = false, metrics = true, policy = false)
        val identifier = create()
        playbackReady()
        waitFor("no METRICS_REPORTING_ACTIVATED") { events().contains(SessionHandlerEvents.MetricsReporting.METRICS_REPORTING_ACTIVATED) }
        assertFalse(activatePolicy(identifier))
        Thread.sleep(300)
        assertFalse(events().contains(SessionHandlerEvents.ConsumptionReporting.CONSUMPTION_REPORTING_ACTIVATED))
        assertEquals(emptyList<String>(), lines(consumptionAf))
        assertEquals(emptyList<String>(), lines(policyAf))
    }

    // Dynamic Policy on its own: the application controls it by itself, the Media AF API of the policies gets the request, and the playback state READY activates no reporting
    @Test
    fun case_5ed84ad51d58_dynamicPolicyRunsAloneWhenOnlyItIsConfigured() {
        serve(consumption = false, metrics = false, policy = true)
        val identifier = create()
        playbackReady()
        assertTrue(activatePolicy(identifier))
        assertEquals(listOf("POST $policies"), lines(policyAf))
        Thread.sleep(300)
        assertFalse(events().contains(SessionHandlerEvents.ConsumptionReporting.CONSUMPTION_REPORTING_ACTIVATED))
        assertFalse(events().contains(SessionHandlerEvents.MetricsReporting.METRICS_REPORTING_ACTIVATED))
        assertEquals(emptyList<String>(), lines(consumptionAf))
        assertEquals(emptyList<String>(), lines(metricsAf))
    }
}
