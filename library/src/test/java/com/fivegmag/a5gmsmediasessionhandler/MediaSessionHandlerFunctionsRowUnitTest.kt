package com.fivegmag.a5gmsmediasessionhandler

import android.os.Handler
import android.os.Messenger
import com.fivegmag.a5gmscommonlibrary.helpers.ContentTypes
import com.fivegmag.a5gmscommonlibrary.helpers.MediaPlayerCapabilities
import com.fivegmag.a5gmscommonlibrary.helpers.MediaPlayerMessageTypes
import com.fivegmag.a5gmscommonlibrary.helpers.PlayerStates
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerBundleKeys as Keys
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerEvents
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerMessageTypes
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlingStates
import com.fivegmag.a5gmscommonlibrary.helpers.StatusInformation
import com.fivegmag.a5gmscommonlibrary.models.EntryPoint
import com.fivegmag.a5gmscommonlibrary.models.StreamingAccess
import com.fivegmag.a5gmscommonlibrary.session.PlaybackRequest
import com.fivegmag.a5gmsmediasessionhandler.controller.ClientKey
import com.fivegmag.a5gmsmediasessionhandler.controller.PlayerStatusResult
import com.fivegmag.a5gmsmediasessionhandler.models.ClientSessionData
import com.fivegmag.a5gmsmediasessionhandler.service.IncomingMessageHandler
import com.fivegmag.a5gmsmediasessionhandler.service.OutgoingMessageHandler
import com.google.gson.Gson
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Properties
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Figure 12.2.1-1 of the Media Session Handling specification: the basic set of functions that the Media Session Handler for downlink media streaming adheres to. The
 * figure is a picture of function blocks (application management, media player management and playback, Service Access Information, Consumption Reporting, Metrics
 * Reporting, Dynamic Policies, Network Assistance, and towards the Media Player at M11d the capabilities, the subscriptions and notifications, the settings and
 * configuration, the playback and the status, and towards the application at M6d the status and the notifications and errors), so the row of the board, 70d683b2cdf9, is
 * a reading of it: for each block a message of the Media Session Handler interface is sent to the real message handler, and the block is taken to be there when the
 * handler routes the message to a handler that answers it or acts on it. What is not tried is whether each block does everything that its own clauses require, which the
 * rows of those clauses are about. The Media AF is the double of the tests (MediaAfDouble), the Media Stream Handler of the client is played by the test: it answers the
 * interrogation of the capabilities and the query of the status.
 */
class MediaSessionHandlerFunctionsRowUnitTest {
    /** What the Media Session Handler sent: the message type or the event, and the values of the bundle at that time */
    data class Sent(val type: Int?, val event: String?, val values: Map<String, Any?>)

    private val af = MediaAfDouble()
    private val sessions = HashMap<Int, ClientSessionData>()
    private val outgoing: OutgoingMessageHandler = mockk(relaxed = true)
    private val recorder = BundleRecorder()
    private val handler = IncomingMessageHandler(sessions, outgoing)
    private val incoming by lazy { handler.IncomingHandler() }
    private val replyTo = Messenger(null as Handler?)
    private val clientId = ClientKey.of(edgeMessage(SessionHandlerMessageTypes.STATUS_MESSAGE, replyTo))
    private val sent = CopyOnWriteArrayList<Sent>()
    private val mpd = EntryPoint("${af.apiRoot}/sai/manifest.mpd", ContentTypes.DASH, arrayListOf("urn:mpeg:dash:profile:isoff-live:2011"))
    private val saiPath = "/3gpp-maf-session-handling/v1/service-access-information/svc-1"
    private val policies = "/3gpp-maf-session-handling/v1/provisioning-sessions/ps1/dynamic-policies/"

    @Before
    fun start() {
        mockkStatic(kotlinx.coroutines.Dispatchers::class)
        every { kotlinx.coroutines.Dispatchers.Main } returns ServiceUrlLaunchRowsUnitTest.TestMain
        recorder.start()
        every { outgoing.sendMessage(any(), any(), any()) } answers {
            val type = firstArg<Int>()
            sent.add(Sent(type, null, LinkedHashMap(recorder.values))); recorder.clear()
            // the Media Stream Handler of the client answers what the Media Session Handler asks of the Media Player at M11d
            val identifier = sessions[clientId]?.mediaDeliverySessionId
            when (type) {
                SessionHandlerMessageTypes.GET_PLAYER_CAPABILITIES -> incoming.handleMessage(
                    edgeMessage(
                        SessionHandlerMessageTypes.GET_PLAYER_CAPABILITIES_REPLY, replyTo,
                        Keys.MEDIA_DELIVERY_SESSION_IDENTIFIER to identifier, Keys.CAPABILITIES to listOf(MediaPlayerCapabilities.CAPABILITY_L4S)
                    )
                )
                SessionHandlerMessageTypes.GET_PLAYER_STATUS -> {
                    val items = requestBundle(StatusInformation.STATE to "PLAYING")
                    val reply = requestBundle(Keys.MEDIA_DELIVERY_SESSION_IDENTIFIER to identifier, Keys.SUCCEEDED to true)
                    every { reply.getBundle(Keys.PLAYER_STATUS) } returns items
                    val message = edgeMessage(SessionHandlerMessageTypes.GET_PLAYER_STATUS_REPLY, replyTo)
                    every { message.data } returns reply
                    every { message.peekData() } returns reply
                    incoming.handleMessage(message)
                }
            }
        }
        every { outgoing.sendNotification(any(), any(), any()) } answers {
            sent.add(Sent(null, firstArg(), LinkedHashMap(recorder.values))); recorder.clear()
        }
        handler.initialize(Properties().apply { setProperty("defaultServiceAccessInformationTimerInterval", "3600") })
        sessions[clientId] = ClientSessionData(replyTo)
        incoming.handleMessage(edgeMessage(SessionHandlerMessageTypes.SET_M5_ENDPOINT, replyTo, "m5BaseUrl" to af.baseUrl))
        // a Service Access Information with all five of the functions that the Media AF offers, every one of them at the double
        val streaming = Gson().toJson(StreamingAccess(arrayListOf(mpd)))
        af.answer(
            "GET", "service-access-information/svc-1", MediaAfDouble.Response(
                200,
                """{"provisioningSessionId":"ps1","streamingAccess":$streaming,
                    "clientConsumptionReportingConfiguration":{"serverAddresses":["${af.baseUrl}"],"samplePercentage":100.0,"reportingInterval":5,"accessReporting":false},
                    "clientMetricsReportingConfigurations":[{"metricsReportingConfigurationId":"m1","serverAddresses":["${af.baseUrl}"],"scheme":"urn:3GPP:ns:PSS:DASH:QM10","samplingPeriod":1000,"metrics":["BufferLevel"],"reportingInterval":5,"samplePercentage":100.0}],
                    "dynamicPolicyInvocationConfiguration":{"serverAddresses":["${af.baseUrl}"],"policyTemplateBindings":[{"externalReference":"sop-1","policyTemplateId":"pt-1","l4SEnablementPreference":true}],"sdfMethods":["DOMAIN_NAME"]},
                    "networkAssistanceConfiguration":{"serverAddresses":["${af.baseUrl}"]}}"""
            )
        )
        val policy = """{"dynamicPolicyId":"d1","provisioningSessionId":"ps1","sessionId":"s","policyTemplateId":"pt-1","applicationFlowBindings":[],"qosEnforcement":true,"l4SEnabled":false,"qoSMonitoringEnabled":false}"""
        af.answerPath("POST", policies, MediaAfDouble.Response(201, policy, headers = mapOf("ETag" to "\"v1\"")))
        af.answerPath("PUT", policies + "d1", MediaAfDouble.Response(200, policy, headers = mapOf("ETag" to "\"v2\"")))
        af.answerPath("DELETE", policies + "d1", MediaAfDouble.Response(204))
    }

    @After
    fun stop() {
        handler.reset()
        recorder.stop()
        unmockkStatic(kotlinx.coroutines.Dispatchers::class)
        af.close()
    }

    private fun waitFor(what: String, condition: () -> Boolean) {
        val end = System.currentTimeMillis() + 15000
        while (!condition() && System.currentTimeMillis() < end) Thread.sleep(20)
        assertTrue(what, condition())
    }

    /** The application, or the Media Stream Handler, sends the message; the bundle has the entries that the test names */
    private fun send(what: Int, vararg entries: Pair<String, Any?>) = incoming.handleMessage(edgeMessage(what, replyTo, *entries))

    /** Sends the message and waits for the reply of the Media Session Handler: the message of that type that it sends to the client */
    private fun answered(what: Int, reply: Int, vararg entries: Pair<String, Any?>): Sent {
        sent.clear()
        send(what, *entries)
        waitFor("no message of type $reply after the message $what") { sent.any { it.type == reply } }
        return sent.first { it.type == reply }
    }

    private fun events() = sent.mapNotNull { it.event }

    /** The application creates the media delivery session for the service; returns its identifier */
    private fun create(): String {
        sent.clear()
        send(SessionHandlerMessageTypes.CREATE_MEDIA_DELIVERY_SESSION, Keys.SERVICE_ID to "svc-1", Keys.CONTENT_ID to "movie-7", Keys.ENTRY_POINT to mpd.locator)
        waitFor("no reply to CREATE_MEDIA_DELIVERY_SESSION") { sent.any { it.type == SessionHandlerMessageTypes.CREATE_MEDIA_DELIVERY_SESSION_REPLY } }
        val reply = sent.first { it.type == SessionHandlerMessageTypes.CREATE_MEDIA_DELIVERY_SESSION_REPLY }
        assertEquals(true, reply.values["succeeded"])
        return reply.values[Keys.MEDIA_DELIVERY_SESSION_IDENTIFIER] as String
    }

    // Application management and, towards the application at M6d, the status and the notifications and errors: register and unregister the application, create and
    // destroy a media delivery session, the status of a session, SESSION_HANDLING_ACTIVATED and SESSION_HANDLING_TERMINATED as the notifications, and
    // ERROR_SESSION_HANDLING as the error of a creation that fails
    @Test
    fun case_70d683b2cdf9_theMessageHandlerRoutesTheApplicationManagementAndTheStatusNotificationsAndErrorsOfTheApplicationToHandlersThatAnswerOrAct() {
        val other = Messenger(null as Handler?)
        val registration = edgeMessage(SessionHandlerMessageTypes.REGISTER_CLIENT, other).also { it.sendingUid = 10099 }
        incoming.handleMessage(registration)
        assertSame(other, sessions[ClientKey.of(registration)]?.messenger)

        val identifier = create()
        assertEquals(listOf("GET $saiPath"), af.requests.filter { it.path.startsWith("/3gpp-maf-session-handling/") }.map { it.method + " " + it.path })
        assertTrue(events().contains(SessionHandlerEvents.Notification.SESSION_HANDLING_ACTIVATED))

        val status = answered(SessionHandlerMessageTypes.GET_SESSION_STATUS, SessionHandlerMessageTypes.GET_SESSION_STATUS_REPLY, Keys.MEDIA_DELIVERY_SESSION_IDENTIFIER to identifier)
        assertEquals(SessionHandlingStates.ACTIVE, status.values[Keys.SESSION_HANDLING_STATE])

        sent.clear()
        send(SessionHandlerMessageTypes.DESTROY_MEDIA_DELIVERY_SESSION, Keys.MEDIA_DELIVERY_SESSION_IDENTIFIER to identifier)
        assertTrue(events().contains(SessionHandlerEvents.Notification.SESSION_HANDLING_TERMINATED))

        // a creation for a service that the Media AF does not know fails, and the application is told with the error event
        sent.clear()
        send(SessionHandlerMessageTypes.CREATE_MEDIA_DELIVERY_SESSION, Keys.SERVICE_ID to "svc-unknown", Keys.CONTENT_ID to "movie-7", Keys.ENTRY_POINT to mpd.locator)
        waitFor("no ERROR_SESSION_HANDLING") { events().contains(SessionHandlerEvents.Error.ERROR_SESSION_HANDLING) }

        incoming.handleMessage(edgeMessage(SessionHandlerMessageTypes.UNREGISTER_CLIENT, other).also { it.sendingUid = 10099 })
        assertNull(sessions[ClientKey.of(registration)])
    }

    // The five functions of the Media Session Handling APIs: the Service Access Information is retrieved when the session is created; the playback state READY starts
    // Consumption Reporting and Metrics Reporting, whose status the application asks for; the Service Operation Points are listed and a policy is activated, asked
    // about and deactivated (Dynamic Policies); a bit rate recommendation and a delivery boost are requested (Network Assistance)
    @Test
    fun case_70d683b2cdf9_theMessageHandlerRoutesAMessageOfEachSessionHandlingFunctionToAHandlerThatAnswersOrActs() {
        val identifier = create()
        assertTrue(af.requests.any { it.method == "GET" && it.path == saiPath })

        sent.clear()
        val ready = edgeMessage(SessionHandlerMessageTypes.STATUS_MESSAGE, replyTo)
        every { ready.data.getString("playbackState", "") } returns PlayerStates.READY
        incoming.handleMessage(ready)
        assertEquals(PlayerStates.READY, sessions[clientId]!!.playbackState)
        waitFor("no CONSUMPTION_REPORTING_ACTIVATED") { events().contains(SessionHandlerEvents.ConsumptionReporting.CONSUMPTION_REPORTING_ACTIVATED) }
        waitFor("no METRICS_REPORTING_ACTIVATED") { events().contains(SessionHandlerEvents.MetricsReporting.METRICS_REPORTING_ACTIVATED) }

        val about = Keys.MEDIA_DELIVERY_SESSION_IDENTIFIER to identifier
        answered(SessionHandlerMessageTypes.GET_CONSUMPTION_REPORTING_STATUS, SessionHandlerMessageTypes.GET_CONSUMPTION_REPORTING_STATUS_REPLY, about)
        answered(SessionHandlerMessageTypes.GET_METRICS_REPORTING_STATUS, SessionHandlerMessageTypes.GET_METRICS_REPORTING_STATUS_REPLY, about)

        val points = answered(SessionHandlerMessageTypes.GET_SERVICE_OPERATION_POINTS, SessionHandlerMessageTypes.GET_SERVICE_OPERATION_POINTS_REPLY, about)
        assertEquals(true, points.values[Keys.SUCCEEDED])
        val activation = answered(
            SessionHandlerMessageTypes.ACTIVATE_POLICY, SessionHandlerMessageTypes.ACTIVATE_POLICY_REPLY, about, Keys.SERVICE_OPERATION_POINT_REFERENCE to "sop-1"
        )
        assertEquals(true, activation.values[Keys.SUCCEEDED])
        assertEquals(listOf("POST " + policies), af.requests.filter { it.path.startsWith(policies) }.map { it.method + " " + it.path })
        answered(SessionHandlerMessageTypes.GET_DYNAMIC_POLICY_STATUS, SessionHandlerMessageTypes.GET_DYNAMIC_POLICY_STATUS_REPLY, about)
        answered(SessionHandlerMessageTypes.DEACTIVATE_POLICY, SessionHandlerMessageTypes.DEACTIVATE_POLICY_REPLY, about)
        assertTrue(af.requests.any { it.method == "DELETE" && it.path == policies + "d1" })

        answered(SessionHandlerMessageTypes.REQUEST_BIT_RATE_RECOMMENDATION, SessionHandlerMessageTypes.REQUEST_BIT_RATE_RECOMMENDATION_REPLY, about)
        answered(SessionHandlerMessageTypes.REQUEST_DELIVERY_BOOST, SessionHandlerMessageTypes.REQUEST_DELIVERY_BOOST_REPLY, about)
    }

    // Towards the Media Player at M11d: the Media Player is triggered to play, with the settings and configuration of the reporting; the capabilities of the Media Player
    // are interrogated and its reply is taken (the policy that is activated then asks for L4S, which the Media Player declares); a notification of the Media Player is
    // kept; the notification that the Service Operation Point changed instantiates a policy for it; and the status of the Media Player is queried
    @Test
    fun case_70d683b2cdf9_theMessageHandlerRoutesTheMessagesTowardsTheMediaPlayerAtM11dToHandlersThatAnswerOrAct() {
        val identifier = create()
        val playback = sent.first { it.type == SessionHandlerMessageTypes.TRIGGER_PLAYBACK }.values["playbackRequest"] as PlaybackRequest
        assertEquals(listOf(mpd.locator), playback.entryPoints.map { it.locator })
        assertNotNull(playback.consumptionRequest)
        assertEquals(1, playback.qoeMetricsRequests.size)

        val about = Keys.MEDIA_DELIVERY_SESSION_IDENTIFIER to identifier
        sent.clear()
        send(SessionHandlerMessageTypes.ACTIVATE_POLICY, about, Keys.SERVICE_OPERATION_POINT_REFERENCE to "sop-1", Keys.TARGET_DOWNLINK_BIT_RATE to "6 Mbps", Keys.TARGET_UPLINK_BIT_RATE to "1 Mbps")
        waitFor("no POST of the Dynamic Policy") { af.requests.any { it.method == "POST" && it.path == policies } }
        assertTrue(sent.any { it.type == SessionHandlerMessageTypes.GET_PLAYER_CAPABILITIES })
        assertTrue(af.requests.single { it.method == "POST" && it.path == policies }.body.contains("\"l4SRequired\":true"))

        send(MediaPlayerMessageTypes.MEDIA_PLAYER_NOTIFICATION, Keys.EVENT to "CAN_PLAY", about)
        assertNotNull(sessions[clientId]!!.mediaPlayerNotifications["CAN_PLAY"])

        send(SessionHandlerMessageTypes.OPERATION_POINT_CHANGED, about, Keys.SERVICE_OPERATION_POINT_REFERENCE to "sop-1", Keys.TARGET_DOWNLINK_BIT_RATE to "5 Mbps")
        waitFor("no replacement of the Dynamic Policy") { af.requests.any { it.method == "PUT" && it.path == policies + "d1" } }

        val result = runBlocking { handler.queryPlayerStatus(clientId, identifier, listOf(StatusInformation.STATE)) }
        assertEquals("PLAYING", (result as PlayerStatusResult.Status).status.state)
    }
}
