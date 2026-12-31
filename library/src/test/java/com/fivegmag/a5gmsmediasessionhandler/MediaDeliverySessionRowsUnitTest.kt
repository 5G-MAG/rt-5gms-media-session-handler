package com.fivegmag.a5gmsmediasessionhandler

import android.os.Handler
import android.os.Messenger
import com.fivegmag.a5gmscommonlibrary.helpers.ContentTypes
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerBundleKeys as Keys
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerEvents
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerMessageTypes
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlingStates
import com.fivegmag.a5gmscommonlibrary.models.EntryPoint
import com.fivegmag.a5gmscommonlibrary.models.ServiceAccessInformation
import com.fivegmag.a5gmscommonlibrary.models.ServiceListEntry
import com.fivegmag.a5gmscommonlibrary.models.StreamingAccess
import com.fivegmag.a5gmscommonlibrary.session.PlaybackRequest
import com.fivegmag.a5gmsmediasessionhandler.controller.ClientKey
import com.fivegmag.a5gmsmediasessionhandler.models.ClientSessionData
import com.fivegmag.a5gmsmediasessionhandler.service.IncomingMessageHandler
import com.fivegmag.a5gmsmediasessionhandler.service.OutgoingMessageHandler
import com.google.gson.Gson
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import org.eclipse.paho.mqttv5.client.IMqttToken
import org.eclipse.paho.mqttv5.client.MqttAsyncClient
import org.eclipse.paho.mqttv5.client.MqttCallback
import org.eclipse.paho.mqttv5.client.MqttConnectionOptions
import io.mockk.mockkConstructor
import io.mockk.unmockkConstructor
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Properties
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The life of a media delivery session at reference point M6 (clause 11.2 of the Media Session Handling specification) through the real message handler: the application
 * sends CREATE_MEDIA_DELIVERY_SESSION, GET_SESSION_STATUS and DESTROY_MEDIA_DELIVERY_SESSION, the Media AF double at M5 sees what the Media Session Handler asks, and the
 * application and the Media Player get what the Media Session Handler sends them. The coroutine that the creation starts runs on the main thread of the application; here
 * the main dispatcher runs its block in the calling thread, which is the only difference to the device.
 */
class MediaDeliverySessionRowsUnitTest {
    /** What the Media Session Handler sent: the message type or the event, and the values of the bundle at that time */
    data class Sent(val type: Int?, val event: String?, val values: Map<String, Any?>)

    private val af = MediaAfDouble()
    private val sessions = HashMap<Int, ClientSessionData>()
    private val outgoing: OutgoingMessageHandler = mockk(relaxed = true)
    private val recorder = BundleRecorder()
    private val handler = IncomingMessageHandler(sessions, outgoing)
    private val replyTo = Messenger(null as Handler?)
    private val clientId = ClientKey.of(edgeMessage(SessionHandlerMessageTypes.STATUS_MESSAGE, replyTo))
    private val sent = CopyOnWriteArrayList<Sent>()
    private val mpd = EntryPoint("${af.apiRoot}/sai/manifest.mpd", ContentTypes.DASH, arrayListOf("urn:mpeg:dash:profile:isoff-live:2011"))
    private val saiPath = "/3gpp-maf-session-handling/v1/service-access-information/svc-1"

    @Before
    fun start() {
        mockkStatic(kotlinx.coroutines.Dispatchers::class)
        every { kotlinx.coroutines.Dispatchers.Main } returns ServiceUrlLaunchRowsUnitTest.TestMain
        recorder.start()
        every { outgoing.sendMessage(any(), any(), any()) } answers {
            sent.add(Sent(firstArg(), null, LinkedHashMap(recorder.values))); recorder.clear()
        }
        every { outgoing.sendNotification(any(), any(), any()) } answers {
            sent.add(Sent(null, firstArg(), LinkedHashMap(recorder.values))); recorder.clear()
        }
        handler.initialize(Properties().apply { setProperty("defaultServiceAccessInformationTimerInterval", "3600") })
        sessions[clientId] = ClientSessionData(replyTo)
        // the application names the Media AF at M5 (the Service Access Information is acquired from it)
        handler.IncomingHandler().handleMessage(edgeMessage(SessionHandlerMessageTypes.SET_M5_ENDPOINT, replyTo, "m5BaseUrl" to af.baseUrl))
    }

    @After
    fun stop() {
        handler.reset()
        recorder.stop()
        unmockkStatic(kotlinx.coroutines.Dispatchers::class)
        af.close()
    }

    private fun information(entryPoints: List<EntryPoint>) = Gson().toJson(ServiceAccessInformation("ps1", null, StreamingAccess(ArrayList(entryPoints)), null, null))

    private fun serve(entryPoints: List<EntryPoint> = listOf(mpd)) {
        af.answer("GET", "service-access-information/svc-1", MediaAfDouble.Response(200, information(entryPoints)))
    }

    private fun waitFor(what: String, condition: () -> Boolean) {
        val end = System.currentTimeMillis() + 15000
        while (!condition() && System.currentTimeMillis() < end) Thread.sleep(20)
        assertTrue(what, condition())
    }

    /** The application sends CREATE_MEDIA_DELIVERY_SESSION (M6); returns the reply */
    private fun create(entryPoint: String? = mpd.locator, serviceId: String = "svc-1", from: Messenger = replyTo): Sent {
        sent.clear()
        val entries = listOfNotNull(Keys.SERVICE_ID to serviceId, Keys.CONTENT_ID to "movie-7", entryPoint?.let { Keys.ENTRY_POINT to it })
        handler.IncomingHandler().handleMessage(edgeMessage(SessionHandlerMessageTypes.CREATE_MEDIA_DELIVERY_SESSION, from, *entries.toTypedArray()))
        waitFor("no reply to CREATE_MEDIA_DELIVERY_SESSION") { sent.any { it.type == SessionHandlerMessageTypes.CREATE_MEDIA_DELIVERY_SESSION_REPLY } }
        return sent.first { it.type == SessionHandlerMessageTypes.CREATE_MEDIA_DELIVERY_SESSION_REPLY }
    }

    private fun statusOf(identifier: String): Sent {
        sent.clear()
        handler.IncomingHandler().handleMessage(edgeMessage(SessionHandlerMessageTypes.GET_SESSION_STATUS, replyTo, Keys.MEDIA_DELIVERY_SESSION_IDENTIFIER to identifier))
        return sent.single { it.type == SessionHandlerMessageTypes.GET_SESSION_STATUS_REPLY }
    }

    private fun destroy(identifier: String) {
        sent.clear()
        handler.IncomingHandler().handleMessage(edgeMessage(SessionHandlerMessageTypes.DESTROY_MEDIA_DELIVERY_SESSION, replyTo, Keys.MEDIA_DELIVERY_SESSION_IDENTIFIER to identifier))
    }

    private fun playback(): PlaybackRequest? =
        sent.firstOrNull { it.type == SessionHandlerMessageTypes.TRIGGER_PLAYBACK }?.values?.get("playbackRequest") as PlaybackRequest?

    private fun identifierOf(reply: Sent) = reply.values[Keys.MEDIA_DELIVERY_SESSION_IDENTIFIER] as String

    // Clause 11.2.2.1: createMediaDeliverySession() with the external service identifier makes the Media Session Handler retrieve the full Service Access Information from
    // the Media AF at M5 (the one request of the operation of clause 5.3.2.3, for that identifier, as there is no fresh copy), assign a new media delivery session identifier,
    // pass the Media Entry Point URL and the identifier to the Media Access Function, set the state ACTIVE and send SESSION_HANDLING_ACTIVATED; the return value is the
    // identifier, which the Media Access Function gets as a parameter and the application for its next interactions
    @Test
    fun case_717b54b6128f_b6f128a820b8_2c4932d3928c_66f4d15f6607_6f49b889e0ba_deadb9726de8_ba9dfca4ec06_12166d1474fe_4526adf851b8_9448e64a4960_6a292239c9b6_e77f442ce0d6_13f73e63e0ce_theExplicitCreationRetrievesTheServiceAccessInformationAndStartsTheMediaAccess() {
        serve()
        val reply = create()
        // (the manifest of the Media Entry Point is requested from the Media AS at M4, which is the same double)
        assertEquals(listOf("GET $saiPath"), af.requests.filter { it.path.startsWith("/3gpp-maf-session-handling/") }.map { it.method + " " + it.path })
        assertEquals(true, reply.values["succeeded"])
        val identifier = identifierOf(reply)
        assertEquals(identifier, sessions[clientId]!!.mediaDeliverySessionId)
        assertEquals(SessionHandlingStates.ACTIVE, reply.values[Keys.SESSION_HANDLING_STATE])
        // the Media Access Function is initialised with the Media Entry Point URL and the identifier
        assertEquals(listOf(mpd.locator), playback()!!.entryPoints.map { it.locator })
        assertEquals(identifier, playback()!!.mediaDeliverySessionIdentifier)
        // the Media AF is told which media delivery session the M5 request is for
        val m5Request = af.requests.single { it.path == saiPath }
        assertTrue(m5Request.cmcdSession!!, m5Request.cmcdSession!!.contains(identifier))
        val activated = sent.single { it.event == SessionHandlerEvents.Notification.SESSION_HANDLING_ACTIVATED }
        assertEquals(identifier, activated.values[Keys.MEDIA_DELIVERY_SESSION_IDENTIFIER])
        assertEquals(mpd.locator, activated.values[Keys.MEDIA_ENTRY_POINT_URL])
    }

    // Tables 11.2.3-1 and 11.2.3-2 and clause 11.2.2.1: the Media Session Handler keeps an entry for the media delivery session indexed by its identifier, with the content
    // identifier and the state ACTIVE; the status of an identifier it does not hold has neither
    @Test
    fun case_13f73e63e0ce_c0d97f953f4a_2c4932d3928c_908d140c2ddc_theStatusEntryOfTheSessionIsIndexedByTheIdentifierAndIsActive() {
        serve()
        val identifier = identifierOf(create())
        val status = statusOf(identifier)
        assertEquals(identifier, status.values[Keys.MEDIA_DELIVERY_SESSION_IDENTIFIER])
        assertEquals("movie-7", status.values[Keys.CONTENT_IDENTIFIER])
        assertEquals(SessionHandlingStates.ACTIVE, status.values[Keys.SESSION_HANDLING_STATE])
        val other = statusOf("not-a-session")
        assertNull(other.values[Keys.CONTENT_IDENTIFIER])
        assertNull(other.values[Keys.SESSION_HANDLING_STATE])
    }

    // Clause 11.2.2.1: if any of the actions fails (here the Media AF has no Service Access Information for the service) the state is ERRORED, and the application is told
    // with ERROR_SESSION_HANDLING (table 11.2.3-3) that cites the media delivery session; SESSION_HANDLING_ACTIVATED is not sent and no media is started
    @Test
    fun case_fdbbdacb09c4_5577d06adc9a_c0d97f953f4a_aCreationThatFailsLeavesTheStateErroredAndSendsTheErrorEvent() {
        // the Media AF double answers 404 to the Service Access Information
        val reply = create()
        assertEquals(false, reply.values["succeeded"])
        val identifier = identifierOf(reply)
        assertEquals(SessionHandlingStates.ERRORED, reply.values[Keys.SESSION_HANDLING_STATE])
        assertEquals(identifier, sent.single { it.event == SessionHandlerEvents.Error.ERROR_SESSION_HANDLING }.values[Keys.MEDIA_DELIVERY_SESSION_IDENTIFIER])
        assertTrue(sent.none { it.event == SessionHandlerEvents.Notification.SESSION_HANDLING_ACTIVATED })
        assertNull(playback())
        assertEquals(SessionHandlingStates.ERRORED, statusOf(identifier).values[Keys.SESSION_HANDLING_STATE])
    }

    // Clause 11.2.2.2: destroyMediaDeliverySession() ends the session and releases the allocated resources, the Media Session Handler removes the entry of the identifier
    // from its status array, no longer maintains the properties of the identifier, and sends SESSION_HANDLING_TERMINATED; an identifier that is not the session's is ignored
    @Test
    fun case_0d19bc94fa48_3956f69b3259_6d0511f73446_c0a062d84710_destroyingTheSessionSendsTerminatedAndReleasesTheEntryAndTheResources() {
        serve()
        val identifier = identifierOf(create())
        val data = sessions[clientId]!!
        assertNotNull(data.serviceAccessInformationSessionData.requestTimer)
        assertNotNull(data.serviceAccessInformationSessionData.serviceAccessInformation)
        destroy("not-the-session")
        assertTrue(sent.none { it.event == SessionHandlerEvents.Notification.SESSION_HANDLING_TERMINATED })
        assertEquals(SessionHandlingStates.ACTIVE, statusOf(identifier).values[Keys.SESSION_HANDLING_STATE])
        destroy(identifier)
        val terminated = sent.single { it.event == SessionHandlerEvents.Notification.SESSION_HANDLING_TERMINATED }
        assertEquals(identifier, terminated.values[Keys.MEDIA_DELIVERY_SESSION_IDENTIFIER])
        assertEquals(mpd.locator, terminated.values[Keys.MEDIA_ENTRY_POINT_URL])
        // the entry of the status array is gone
        assertNull(data.generalStatus)
        val status = statusOf(identifier)
        assertNull(status.values[Keys.SESSION_HANDLING_STATE])
        assertNull(status.values[Keys.CONTENT_IDENTIFIER])
        // the resources are released: no more checks for updated Service Access Information, none held, and the identifier is not the one in use
        assertNull(data.serviceAccessInformationSessionData.requestTimer)
        assertNull(data.serviceAccessInformationSessionData.serviceAccessInformation)
        assertFalse(data.mediaDeliverySessionId == identifier)
        // a second destroy has nothing to end
        destroy(identifier)
        assertTrue(sent.none { it.event == SessionHandlerEvents.Notification.SESSION_HANDLING_TERMINATED })
    }

    // Table 7.3.2-1 (MediaDeliverySessionId): a unique identifier that should not contain any user-identifiable data; the identifier of a 5G Media Streaming session is a
    // UUID. Here a random (version 4) UUID that holds nothing of the service, the content or the client, and the sessions of two clients (and a second one of the first) differ
    @Test
    fun case_02895bc83616_68bdb330cb4e_55b45f09dc14_d8eb91472998_theIdentifierIsARandomUuidThatIsUniqueAndHoldsNothingOfTheServiceOrTheClient() {
        serve()
        val second = Messenger(null as Handler?)
        val secondId = ClientKey.of(edgeMessage(SessionHandlerMessageTypes.STATUS_MESSAGE, second))
        sessions[secondId] = ClientSessionData(second)
        handler.IncomingHandler().handleMessage(edgeMessage(SessionHandlerMessageTypes.SET_M5_ENDPOINT, second, "m5BaseUrl" to af.baseUrl))
        val identifiers = listOf(identifierOf(create()), identifierOf(create(from = second)), identifierOf(create()))
        val version4 = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$")
        for (identifier in identifiers) {
            assertTrue(identifier, version4.matches(identifier))
            // the strings of the service, the content and the Media Entry Point cannot occur in a hex UUID by chance; the short decimal key of a client can (a random UUID holds
            // a given three digit number about once in 190), so a search for it would fail now and then for a correct identifier: the client part is shown by the random form and by the three
            // identifiers that differ, two of them from one client
            for (private in listOf("svc-1", "movie-7", mpd.locator)) assertFalse(identifier + " holds " + private, identifier.contains(private))
        }
        assertEquals(3, identifiers.toSet().size)
    }

    // Table 11.2.3-2: STREAMING_ACCESS_UPDATED is triggered when an update of the streaming access of the Provisioning Session is available; its payload is the media
    // delivery session identifier and the streaming access. Here the periodic check of the Service Access Information finds another Media Entry Point
    @Test
    fun case_14c318c476ac_streamingAccessUpdatedCarriesTheIdentifierAndTheNewStreamingAccessWhenTheCheckFindsAChange() {
        val changed = EntryPoint("${af.apiRoot}/sai/other.mpd", ContentTypes.DASH, null)
        af.answerOnce("GET", "service-access-information/svc-1", MediaAfDouble.Response(200, information(listOf(mpd)), headers = mapOf("Cache-Control" to "max-age=1", "ETag" to "\"v1\"")))
        af.answer("GET", "service-access-information/svc-1", MediaAfDouble.Response(200, information(listOf(changed)), headers = mapOf("Cache-Control" to "max-age=3600", "ETag" to "\"v2\"")))
        val identifier = identifierOf(create())
        assertTrue(sent.none { it.event == SessionHandlerEvents.Notification.STREAMING_ACCESS_UPDATED })
        waitFor("no STREAMING_ACCESS_UPDATED") { sent.any { it.event == SessionHandlerEvents.Notification.STREAMING_ACCESS_UPDATED } }
        val event = sent.first { it.event == SessionHandlerEvents.Notification.STREAMING_ACCESS_UPDATED }
        assertEquals(identifier, event.values[Keys.MEDIA_DELIVERY_SESSION_IDENTIFIER])
        val access = event.values[Keys.STREAMING_ACCESS] as StreamingAccess
        assertEquals(listOf(changed.locator), access.entryPoints!!.map { it.locator })
    }

    // Clause 5.3.2.3 and clause 10.2.2: when the Service Access Information nominates a notificationURL the Media Session Handler connects to the MQTT channel at that
    // endpoint and, when the broker has accepted the connection, subscribes to the root topic {externalServiceId}. The MQTT client is replaced by a recorder here
    @Test
    fun case_78e27c0b2d5b_0dda9c599ffc_aNotificationUrlOfTheServiceAccessInformationIsConnectedToAndItsRootTopicIsSubscribed() {
        val callbacks = ArrayList<MqttCallback>()
        val connected = ArrayList<MqttConnectionOptions>()
        val subscribed = ArrayList<String>()
        mockkConstructor(MqttAsyncClient::class)
        try {
            every { anyConstructed<MqttAsyncClient>().setCallback(any()) } answers { callbacks.add(firstArg()); Unit }
            every { anyConstructed<MqttAsyncClient>().connect(any<MqttConnectionOptions>()) } answers { connected.add(firstArg()); mockk<IMqttToken>(relaxed = true) }
            every { anyConstructed<MqttAsyncClient>().isConnected } returns true
            every { anyConstructed<MqttAsyncClient>().subscribe(any<String>(), any<Int>()) } answers { subscribed.add(firstArg()); mockk<IMqttToken>(relaxed = true) }
            every { anyConstructed<MqttAsyncClient>().disconnectForcibly() } returns Unit
            every { anyConstructed<MqttAsyncClient>().close() } returns Unit
            val information = ServiceAccessInformation("ps1", null, StreamingAccess(arrayListOf(mpd)), null, null, notificationURL = "mqtts://broker.example:8883")
            af.answer("GET", "service-access-information/svc-1", MediaAfDouble.Response(200, Gson().toJson(information)))
            create()
            assertEquals(1, connected.size)
            assertTrue(subscribed.isEmpty())
            callbacks.last().connectComplete(false, "ssl://broker.example:8883")
            assertEquals(listOf("svc-1"), subscribed)
        } finally {
            handler.reset()
            unmockkConstructor(MqttAsyncClient::class)
        }
    }

    // TS 26.510 clause 7.1.2.3: no default endpoint address of the Maf_SessionHandling service at M5 is specified, so the address comes from the application and
    // nothing is requested from any address without it; clause 11.2.2.1: when an action fails the state is ERRORED and the application is told with ERROR_SESSION_HANDLING
    @Test
    fun case_3d89a73b1b9a_withoutTheAddressOfTheMediaAfNoRequestGoesToAnyAddressAndTheCreationEndsErrored() {
        serve()
        // the application did not name the Media AF at M5 (no SET_M5_ENDPOINT)
        sessions[clientId] = ClientSessionData(replyTo)
        val reply = create()
        assertEquals(false, reply.values["succeeded"])
        assertEquals(SessionHandlingStates.ERRORED, reply.values[Keys.SESSION_HANDLING_STATE])
        assertTrue(af.requests.none { it.path.startsWith("/3gpp-maf-session-handling/") })
        assertTrue(sent.any { it.event == SessionHandlerEvents.Error.ERROR_SESSION_HANDLING })
        assertTrue(sent.none { it.event == SessionHandlerEvents.Notification.SESSION_HANDLING_ACTIVATED })
    }

    // TS 26.512 clause 12.2.1: based on the MPD URL the Media Session Handler may initiate communication with the 5GMSd AF at reference point M5; the identifier that the
    // Media Session Handler nominates (clause 13.2.3.2: included when the method is invoked by the Media Session Handler, omitted when an application invokes it) goes to the
    // Media Access Function with the Media Entry Point, and the subset that the application needs at M6 is the identifier and the Media Entry Point URL of the activation
    @Test
    fun case_5eda5beac9aa_e3463361f018_e2dcbb89f6ed_aCreationFromAnMpdUrlAsksTheMediaAfAndGivesTheMediaAccessFunctionTheIdentifierAndTheEntryPoint() {
        serve()
        val reply = create()
        assertEquals(listOf("GET $saiPath"), af.requests.filter { it.path.startsWith("/3gpp-maf-session-handling/") }.map { it.method + " " + it.path })
        val identifier = identifierOf(reply)
        val request = playback()!!
        assertEquals(identifier, request.mediaDeliverySessionIdentifier)
        assertEquals(listOf(mpd.locator), request.entryPoints.map { it.locator })
        val activated = sent.single { it.event == SessionHandlerEvents.Notification.SESSION_HANDLING_ACTIVATED }
        assertEquals(identifier, activated.values[Keys.MEDIA_DELIVERY_SESSION_IDENTIFIER])
        assertEquals(mpd.locator, activated.values[Keys.MEDIA_ENTRY_POINT_URL])
    }

    // Clause 12.2.1: the Media Session Handler "is invoked for a media session once a media player in the 5GMSd streaming client is activated with an MPD URL of media MIME
    // type" application/dash+xml. The application that activates its player with an MPD URL invokes the Media Session Handler with that URL (createMediaDeliverySession()):
    // the media session starts (the state is ACTIVE, SESSION_HANDLING_ACTIVATED is sent) and the Media Entry Point that the Media Access Function is given is that URL with the
    // media type application/dash+xml, which the method does not carry and the Media Session Handler takes from the name of the resource (the extension, whatever its case,
    // before any query); the MPD is read from the Media AS as a DASH manifest. The clause leaves the initiation for other media types for further study, so the URL of an HLS
    // playlist is only the contrast that shows the media type is derived from the name: it is not given the DASH media type and its content is not read as an MPD
    @Test
    fun case_f14b304d239d_anMpdUrlInvokesTheMediaSessionHandlerForAMediaSessionWithTheMediaTypeOfDash() {
        serve()
        for (url in listOf(mpd.locator, "${af.apiRoot}/sai/UPPER.MPD?token=1")) {
            sent.clear()
            val reply = create(url)
            assertEquals(url, true, reply.values["succeeded"])
            assertEquals(url, SessionHandlingStates.ACTIVE, reply.values[Keys.SESSION_HANDLING_STATE])
            val entry = playback()!!.entryPoints.single()
            assertEquals(url, entry.locator)
            assertEquals(url, "application/dash+xml", entry.contentType)
            assertEquals(url, identifierOf(reply), playback()!!.mediaDeliverySessionIdentifier)
            assertEquals(url, sent.single { it.event == SessionHandlerEvents.Notification.SESSION_HANDLING_ACTIVATED }.values[Keys.MEDIA_ENTRY_POINT_URL])
        }
        val manifests = af.requests.filter { it.method == "GET" && it.path.substringAfterLast('/').lowercase() in setOf("manifest.mpd", "upper.mpd") }.map { it.path }
        assertEquals(listOf("/sai/manifest.mpd", "/sai/UPPER.MPD"), manifests)
        af.requests.clear()
        val playlist = "${af.apiRoot}/sai/live.m3u8"
        val hls = create(playlist)
        assertEquals(true, hls.values["succeeded"])
        val hlsEntry = playback()!!.entryPoints.single()
        assertEquals(playlist, hlsEntry.locator)
        assertNotEquals("application/dash+xml", hlsEntry.contentType)
        assertTrue(af.requests.none { it.path == "/sai/live.m3u8" })
    }

    // TS 26.510 clause 5.4.2.1: "If it does not already have a fresh copy cached, the Media Session Handler shall attempt to acquire full Service Access Information for the
    // specified external service identifier from the Media AF using the operation defined in clause 5.3.2.3 and, if successful, shall return the media delivery session
    // identifier to the invoker of the API method". The first session of a service has no copy: the Media AF is asked. The copy that it leaves is fresh (max-age), so the next
    // session of the service asks the Media AF for nothing and still gets an identifier of its own; a service that has no copy is asked for again
    @Test
    fun case_69714c3c8326_aFreshCopyIsUsedWithoutAskingTheMediaAfAndWithoutOneTheMediaAfIsAskedAndTheIdentifierIsReturnedInBothCases() {
        val fresh = mapOf("Cache-Control" to "max-age=3600")
        af.answer("GET", "service-access-information/svc-1", MediaAfDouble.Response(200, information(listOf(mpd)), headers = fresh))
        af.answer("GET", "service-access-information/svc-2", MediaAfDouble.Response(200, information(listOf(mpd)), headers = fresh))
        fun m5Requests() = af.requests.filter { it.path.startsWith("/3gpp-maf-session-handling/") }.map { it.method + " " + it.path }
        val first = create()
        assertEquals(true, first.values["succeeded"])
        assertEquals(listOf("GET $saiPath"), m5Requests())
        destroy(identifierOf(first))
        val second = create()
        assertEquals("the fresh copy of the first session is used", listOf("GET $saiPath"), m5Requests())
        assertEquals(true, second.values["succeeded"])
        assertNotEquals(identifierOf(first), identifierOf(second))
        assertEquals(identifierOf(second), sessions[clientId]!!.mediaDeliverySessionId)
        assertEquals(listOf(mpd.locator), playback()!!.entryPoints.map { it.locator })
        assertEquals(identifierOf(second), playback()!!.mediaDeliverySessionIdentifier)
        val other = create(serviceId = "svc-2")
        assertEquals(true, other.values["succeeded"])
        assertEquals(listOf("GET $saiPath", "GET ${saiPath.replace("svc-1", "svc-2")}"), m5Requests())
    }

    // TS 26.501 clause 5.10.5.1, step 9: "The application initiates the media streaming session through the Media Session Handler". The application that sends the service
    // list entry of the service (START_PLAYBACK_BY_SERVICE_LIST_ENTRY_MESSAGE) makes the Media Session Handler ask the Media AF for the Service Access Information of the
    // entry, assign the media delivery session identifier and give the Media Player the playback request with the Media Entry Point of the Service Access Information
    @Test
    fun case_bc8859b4c0dc_theApplicationThatSendsAServiceListEntryInitiatesTheMediaStreamingSessionThroughTheMediaSessionHandler() {
        serve()
        sent.clear()
        handler.IncomingHandler().handleMessage(
            edgeMessage(SessionHandlerMessageTypes.START_PLAYBACK_BY_SERVICE_LIST_ENTRY_MESSAGE, replyTo, "serviceListEntry" to ServiceListEntry("svc-1", "Movie 7", null))
        )
        waitFor("no TRIGGER_PLAYBACK for the service list entry") { playback() != null }
        assertEquals(listOf("GET $saiPath"), af.requests.filter { it.path.startsWith("/3gpp-maf-session-handling/") }.map { it.method + " " + it.path })
        val identifier = sessions[clientId]!!.mediaDeliverySessionId
        assertEquals(listOf(mpd.locator), playback()!!.entryPoints.map { it.locator })
        assertEquals(identifier, playback()!!.mediaDeliverySessionIdentifier)
        assertEquals(SessionHandlingStates.ACTIVE, statusOf(identifier).values[Keys.SESSION_HANDLING_STATE])
    }
}
