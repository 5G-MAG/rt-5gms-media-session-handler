package com.fivegmag.a5gmsmediasessionhandler

import android.os.Handler
import android.os.Messenger
import com.fivegmag.a5gmscommonlibrary.helpers.ContentTypes
import com.fivegmag.a5gmscommonlibrary.helpers.DeliveryProtocols
import com.fivegmag.a5gmscommonlibrary.helpers.MultipathModes
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerBundleKeys as Keys
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerEvents
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerMessageTypes
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlingStates
import com.fivegmag.a5gmscommonlibrary.models.BdtWindow
import com.fivegmag.a5gmscommonlibrary.models.DynamicPolicyInvocationConfiguration
import com.fivegmag.a5gmscommonlibrary.models.EntryPoint
import com.fivegmag.a5gmscommonlibrary.models.PolicyTemplateBinding
import com.fivegmag.a5gmscommonlibrary.models.ServiceAccessInformation
import com.fivegmag.a5gmscommonlibrary.models.StreamingAccess
import com.fivegmag.a5gmscommonlibrary.models.TimeWindow
import com.fivegmag.a5gmscommonlibrary.session.PlaybackRequest
import com.fivegmag.a5gmsmediasessionhandler.controller.ClientKey
import com.fivegmag.a5gmsmediasessionhandler.models.ClientSessionData
import com.fivegmag.a5gmsmediasessionhandler.service.IncomingMessageHandler
import com.fivegmag.a5gmsmediasessionhandler.service.OutgoingMessageHandler
import com.google.gson.Gson
import com.google.gson.JsonParser
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainCoroutineDispatcher
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.URLEncoder
import java.time.OffsetDateTime
import java.util.Properties
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext

/**
 * The launch of a 5G Media Streaming session by a 3GPP Service URL (clause 4.8.3 of TS 26.512, clause 12.4 table 12.4-1) through the real message
 * handler: the LAUNCH_SERVICE_URL message of M6 is handled, the Media AF double at M5 sees the requests that the Media Session Handler sends, and the
 * Media Player gets what the Media Session Handler hands over. The coroutine that the launch starts runs on the main thread of the application; here the main
 * dispatcher runs its block in the calling thread, which is the only difference to the device.
 */
class ServiceUrlLaunchRowsUnitTest {
    object TestMain : MainCoroutineDispatcher() {
        override val immediate: MainCoroutineDispatcher get() = this
        override fun isDispatchNeeded(context: CoroutineContext) = false
        override fun dispatch(context: CoroutineContext, block: Runnable) = block.run()
    }

    /** What the Media Session Handler sent to the application: the message type or the event, and the values of the bundle at that time */
    data class Sent(val type: Int?, val event: String?, val values: Map<String, Any?>)

    private val af = MediaAfDouble()
    private val other = MediaAfDouble()
    private val sessions = HashMap<Int, ClientSessionData>()
    private val outgoing: OutgoingMessageHandler = mockk(relaxed = true)
    private val recorder = BundleRecorder()
    private val handler = IncomingMessageHandler(sessions, outgoing)
    private val replyTo = Messenger(null as Handler?)
    private val clientId = ClientKey.of(edgeMessage(SessionHandlerMessageTypes.STATUS_MESSAGE, replyTo))
    private val sent = CopyOnWriteArrayList<Sent>()
    private val host get() = af.apiRoot.substringAfter("//")
    private val mpd = EntryPoint("${af.apiRoot}/sai/manifest.mpd", ContentTypes.DASH, arrayListOf("urn:mpeg:dash:profile:isoff-live:2011"))
    private val hls = EntryPoint("${af.apiRoot}/sai/master.m3u8", ContentTypes.HLS, null)
    private val mp4 = EntryPoint("${af.apiRoot}/sai/movie.mp4", "video/mp4", null)

    @Before
    fun start() {
        mockkStatic(Dispatchers::class)
        every { Dispatchers.Main } returns TestMain
        recorder.start()
        every { outgoing.sendMessage(any(), any(), any()) } answers {
            sent.add(Sent(firstArg(), null, LinkedHashMap(recorder.values))); recorder.clear()
        }
        every { outgoing.sendNotification(any(), any(), any()) } answers {
            sent.add(Sent(null, firstArg(), LinkedHashMap(recorder.values))); recorder.clear()
        }
        handler.initialize(Properties().apply { setProperty("defaultServiceAccessInformationTimerInterval", "3600") })
        sessions[clientId] = ClientSessionData(replyTo)
    }

    @After
    fun stop() {
        handler.reset()
        recorder.stop()
        unmockkStatic(Dispatchers::class)
        af.close()
        other.close()
    }

    private fun serve(entryPoints: List<EntryPoint>, bindings: List<PolicyTemplateBinding> = emptyList(), server: MediaAfDouble = af, serviceId: String = "svc-1") {
        val configuration = if (bindings.isEmpty()) null else DynamicPolicyInvocationConfiguration(arrayListOf(af.baseUrl), ArrayList(bindings), arrayListOf("DOMAIN_NAME"))
        val information = ServiceAccessInformation(
            "ps1", null, StreamingAccess(ArrayList(entryPoints)), null, null, dynamicPolicyInvocationConfiguration = configuration
        )
        server.answer("GET", "service-access-information/$serviceId", MediaAfDouble.Response(200, Gson().toJson(information)))
    }

    private fun encoded(value: String) = URLEncoder.encode(value, "UTF-8")

    private fun waitFor(what: String, condition: () -> Boolean) {
        val end = System.currentTimeMillis() + 15000
        while (!condition() && System.currentTimeMillis() < end) Thread.sleep(20)
        assertTrue(what, condition())
    }

    /** The 3GPP Service URL of service type ms for the service, with af-host-address of the Media AF double first (unless the query says otherwise) */
    private fun url(query: String = "", serviceId: String = "svc-1", afHost: String? = host): String {
        val parameters = listOfNotNull(afHost?.let { "af-host-address=$it" }, query.ifEmpty { null }).joinToString("&")
        return "http://launch.3gppservices.org/ms/$serviceId" + if (parameters.isEmpty()) "" else "?$parameters"
    }

    /** The application sends LAUNCH_SERVICE_URL (M6); returns the HTTP status of the reply */
    private fun launch(serviceUrl: String): Int {
        handler.IncomingHandler().handleMessage(edgeMessage(SessionHandlerMessageTypes.LAUNCH_SERVICE_URL, replyTo, Keys.SERVICE_URL to serviceUrl))
        waitFor("no reply to LAUNCH_SERVICE_URL") { sent.any { it.type == SessionHandlerMessageTypes.LAUNCH_SERVICE_URL_REPLY } }
        return sent.first { it.type == SessionHandlerMessageTypes.LAUNCH_SERVICE_URL_REPLY }.values[Keys.HTTP_RESPONSE_CODE] as Int
    }

    private fun playback(): PlaybackRequest? =
        sent.firstOrNull { it.type == SessionHandlerMessageTypes.TRIGGER_PLAYBACK }?.values?.get("playbackRequest") as PlaybackRequest?

    private fun entryPointsOfPlayback() = playback()!!.entryPoints.map { it.locator }

    private fun requestsOf(server: MediaAfDouble, method: String, path: String) = server.requests.filter { it.method == method && it.path == path }

    private val saiPath = "/3gpp-maf-session-handling/v1/service-access-information/svc-1"

    // Clause 4.8.3.3 item 1: the Media Stream Handler is invoked with the URL of the Media Entry Point of the media-entry-point query parameter
    @Test
    fun case_ffb1dea03188_8c53b08398e5_87e40eb8ac0f_14a9bf6f90dd_theMediaEntryPointOfTheUrlIsGivenToTheMediaPlayer() {
        serve(listOf(mpd, hls))
        val entry = "${af.apiRoot}/c/live.mpd?token=a&b=1"
        assertEquals(200, launch(url("media-entry-point=${encoded(entry)}")))
        assertEquals(listOf(entry), entryPointsOfPlayback())
        assertEquals(ContentTypes.DASH, playback()!!.entryPoints.single().contentType)
        // the reply goes after the Media Player has been triggered
        val types = sent.mapNotNull { it.type }
        assertTrue(types.indexOf(SessionHandlerMessageTypes.TRIGGER_PLAYBACK) < types.indexOf(SessionHandlerMessageTypes.LAUNCH_SERVICE_URL_REPLY))
    }

    // Table 12.4-1: media-entry-point is 0..1 and "a fully qualified URL per RFC 3986": a second one or a relative reference is no 3GPP Service URL for 5GMS
    @Test
    fun case_87e40eb8ac0f_aSecondMediaEntryPointOrARelativeOneRefusesTheUrlAndNothingIsStarted() {
        serve(listOf(mpd))
        val two = url("media-entry-point=${encoded("${af.apiRoot}/a.mpd")}&media-entry-point=${encoded("${af.apiRoot}/b.mpd")}")
        assertEquals(400, launch(two))
        assertEquals(0, af.requests.size)
        assertNull(playback())
        sent.clear()
        assertEquals(400, launch(url("media-entry-point=${encoded("/relative/a.mpd")}")))
        assertEquals(0, af.requests.size)
        assertNull(playback())
    }

    // Clause 4.8.3.3 item 2 and table 12.4-1 (content-type, profile): one Media Entry Point of the Service Access Information, chosen by what the application prefers
    @Test
    fun case_d467948d3ee7_1c8c505cae86_theMediaEntryPointIsOneOfTheServiceAccessInformationThatPassesTheContentTypeAndProfileFilters() {
        serve(listOf(hls, mpd, mp4))
        assertEquals(200, launch(url("content-type=${encoded("video/mp4")}")))
        assertEquals(listOf(mp4.locator), entryPointsOfPlayback())
        // the application is told which Media Entry Point was selected
        assertEquals(mp4.locator, sent.single { it.event == SessionHandlerEvents.Notification.SESSION_HANDLING_ACTIVATED }.values[Keys.MEDIA_ENTRY_POINT_URL])
        sent.clear()
        assertEquals(200, launch(url("profile=${encoded("urn:mpeg:dash:profile:isoff-live:2011")}")))
        assertEquals(listOf(mpd.locator), entryPointsOfPlayback())
        sent.clear()
        // two content types: the Media Session Handler selects one entry point, the first of the order that it gives the Media Stream Handler (DASH first)
        assertEquals(200, launch(url("content-type=${encoded(ContentTypes.HLS)}&content-type=${encoded(ContentTypes.DASH)}")))
        assertEquals(listOf(mpd.locator), entryPointsOfPlayback())
    }

    // Clause 4.8.3.3 item 2 says "select one of the Media Entry Points listed in the streamingAccess.entryPoints array": none that the filters allow is no session
    // TS 26.512 clause 4.8.3.4: the status for the application when nothing is found is 404 (the specification asks for an appropriate HTTP status code and names none: implementation choice, the specification is silent)
    @Test
    fun case_d467948d3ee7_40c477d0dfb4_noMediaEntryPointThatPassesTheFiltersIsNotFoundAndNoMediaPlayerIsTriggered() {
        serve(listOf(hls, mpd))
        assertEquals(404, launch(url("content-type=${encoded("video/mp4")}")))
        assertNull(playback())
        assertEquals(1, requestsOf(af, "GET", saiPath).size)
        // the failure is signalled to the application
        assertTrue(sent.any { it.event == SessionHandlerEvents.Error.ERROR_SESSION_HANDLING })
    }

    // Table 12.4-1, content-type: "More than one occurrence of this parameter may be present in the Service URL to indicate that more than one type of Media Entry Point is
    // acceptable. Used by the Media Session Handler to eliminate unacceptable Media Entry Points from those listed in the Service Access Information. It is an error to
    // supply this parameter if an explicit Media Entry Point is specified using media-entry-point." Each value is an acceptable type, the entry points of any other type
    // are eliminated (the Media Player is given one that is left), none left is not found, and the parameter together with media-entry-point is refused
    @Test
    fun case_e3186015d67b_everyContentTypeValueIsAnAcceptableTypeTheOthersAreEliminatedAndTheParameterIsAnErrorWithMediaEntryPoint() {
        serve(listOf(hls, mpd, mp4))
        assertEquals(200, launch(url("content-type=${encoded("video/mp4")}")))
        assertEquals(listOf(mp4.locator), entryPointsOfPlayback())
        sent.clear()
        // a second occurrence makes a second type acceptable, whichever of the two comes first: the type that no entry point has does not eliminate the one that has it
        assertEquals(200, launch(url("content-type=${encoded("audio/mp4")}&content-type=${encoded("video/mp4")}")))
        assertEquals(listOf(mp4.locator), entryPointsOfPlayback())
        sent.clear()
        assertEquals(200, launch(url("content-type=${encoded("video/mp4")}&content-type=${encoded("audio/mp4")}")))
        assertEquals(listOf(mp4.locator), entryPointsOfPlayback())
        sent.clear()
        // none of the types is that of an entry point of the Service Access Information: every one is eliminated and nothing is started
        assertEquals(404, launch(url("content-type=${encoded("audio/mp4")}&content-type=${encoded("audio/aac")}")))
        assertNull(playback())
        sent.clear()
        // with an explicit Media Entry Point it is an error: the URL is refused and nothing is asked of the Media AF
        af.requests.clear()
        assertEquals(400, launch(url("media-entry-point=${encoded("${af.apiRoot}/c/live.mpd")}&content-type=${encoded(ContentTypes.DASH)}")))
        assertEquals(0, af.requests.size)
        assertNull(playback())
    }

    // Clause 12.4: "The remaining query parameters are used for client-side filtering of Media Entry Point information provided in the Service Access Information and
    // selection of one Media Entry Point by the Media Session Handler. (They are mutually exclusive with the media-entry-point parameter.) In this case, media playback by the
    // Media Stream Handler (Media Player or Media Streamer) is launched by the Media Session Handler with its chosen Media Entry Point." The filtering parameters content-type and
    // profile, each of them and both, are refused with media-entry-point (nothing is asked of the Media AF and nothing is launched); without it the Media Session Handler
    // launches the Media Player with the Media Entry Point that it chose, before it answers the application, and tells the application which one it is
    @Test
    fun case_fc22f9ad0234_theFilteringParametersAreRefusedWithMediaEntryPointAndWithoutItTheMediaSessionHandlerLaunchesThePlaybackWithItsChosenMediaEntryPoint() {
        serve(listOf(hls, mpd, mp4))
        val explicit = "media-entry-point=${encoded("${af.apiRoot}/c/live.mpd")}"
        val dashType = "content-type=${encoded(ContentTypes.DASH)}"
        val dashProfile = "profile=${encoded("urn:mpeg:dash:profile:isoff-live:2011")}"
        for (filter in listOf(dashType, dashProfile, "$dashType&$dashProfile")) {
            sent.clear()
            af.requests.clear()
            assertEquals(filter, 400, launch(url("$explicit&$filter")))
            assertEquals(filter, 0, af.requests.size)
            assertNull(filter, playback())
        }
        sent.clear()
        assertEquals(200, launch(url(dashProfile)))
        assertEquals(listOf(mpd.locator), entryPointsOfPlayback())
        val types = sent.mapNotNull { it.type }
        assertTrue(types.contains(SessionHandlerMessageTypes.TRIGGER_PLAYBACK))
        assertTrue(types.indexOf(SessionHandlerMessageTypes.TRIGGER_PLAYBACK) < types.indexOf(SessionHandlerMessageTypes.LAUNCH_SERVICE_URL_REPLY))
        assertEquals(mpd.locator, sent.single { it.event == SessionHandlerEvents.Notification.SESSION_HANDLING_ACTIVATED }.values[Keys.MEDIA_ENTRY_POINT_URL])
    }

    // Clause 12.4, last paragraph: without the media-entry-point and the filtering parameters only media session handling is initiated
    @Test
    fun case_1f200ce6863d_withoutMediaParametersOnlyMediaSessionHandlingIsInitiatedForTheProvisioningSession() {
        serve(listOf(mpd))
        val status = CompletableFuture<Int>()
        handler.launchServiceUrlByIntent(url("content-id=c-1&delivery-protocol=HTTP_2&multipath-mode=preferred&client-data-reporting-mode=cmcd-headers"), null) { status.complete(it) }
        assertEquals(200, status.get(15, TimeUnit.SECONDS))
        // the Service Access Information was retrieved; no Media Player is triggered and no manifest is requested
        assertEquals(1, requestsOf(af, "GET", saiPath).size)
        assertEquals(1, af.requests.size)
        assertNull(playback())
        val activated = sent.single { it.event == SessionHandlerEvents.Notification.SESSION_HANDLING_ACTIVATED }
        assertNull(activated.values[Keys.MEDIA_ENTRY_POINT_URL])
        assertNotNull(activated.values[Keys.MEDIA_DELIVERY_SESSION_IDENTIFIER])
    }

    // Clause 4.8.3.2 item 1: one of the af-host-address values is the host of the M5 request; the others are not asked
    @Test
    fun case_01acdc808475_63b2bbc707f0_476037ac7526_theFirstAfHostAddressIsTheMediaAfThatIsAskedAndTheOthersAreNot() {
        serve(listOf(mpd))
        serve(listOf(mpd), server = other)
        val otherHost = other.apiRoot.substringAfter("//")
        assertEquals(200, launch(url("af-host-address=$otherHost&media-entry-point=${encoded(mpd.locator)}")))
        assertEquals(1, requestsOf(af, "GET", saiPath).size)
        assertEquals(0, other.requests.size)
    }

    @Test
    fun case_01acdc808475_63b2bbc707f0_476037ac7526_theOrderOfTheAfHostAddressesDecidesWhichMediaAfIsAsked() {
        serve(listOf(mpd))
        serve(listOf(mpd), server = other)
        val otherHost = other.apiRoot.substringAfter("//")
        assertEquals(200, launch(url("af-host-address=$host&media-entry-point=${encoded(mpd.locator)}", afHost = otherHost)))
        assertEquals(1, requestsOf(other, "GET", saiPath).size)
        assertEquals(0, af.requests.count { it.path == saiPath })
    }

    // Table 12.4-1: the Service Access Information of the Provisioning Session that the external service identifier names (clause 9.2.2 of TS 26.510)
    @Test
    fun case_17cc5ce8f11b_f1939fe9fa61_theServiceAccessInformationIsRetrievedForTheExternalServiceIdentifierOfTheUrl() {
        serve(listOf(mpd), serviceId = "my-service-42")
        assertEquals(200, launch(url("media-entry-point=${encoded(mpd.locator)}", serviceId = "my-service-42")))
        val request = af.requests.first()
        assertEquals("GET", request.method)
        assertEquals("/3gpp-maf-session-handling/v1/service-access-information/my-service-42", request.path)
        assertEquals(0, af.requests.count { it.path.endsWith("/svc-1") })
    }

    // Clause 4.8.3.1 and clause 5.4.2.2 of TS 26.510: the launch initiates a new media delivery session, whose identifier the notifications of M11 cite
    @Test
    fun case_4dc1d07301ab_831dbad53e5d_c8bd6fa3bb78_344a4b858e09_b8079331564b_theLaunchInitiatesAMediaDeliverySessionAndTheMediaPlayerIsToldThatItIsSetUp() {
        serve(listOf(mpd))
        val before = sessions[clientId]!!.mediaDeliverySessionId
        assertEquals(200, launch(url("media-entry-point=${encoded(mpd.locator)}")))
        val session = sessions[clientId]!!
        assertTrue(session.mediaDeliverySessionId != before)
        assertEquals(SessionHandlingStates.ACTIVE, session.generalStatus!!.sessionHandlingState)
        val activated = sent.single { it.event == SessionHandlerEvents.Notification.SESSION_HANDLING_ACTIVATED }
        assertEquals(session.mediaDeliverySessionId, activated.values[Keys.MEDIA_DELIVERY_SESSION_IDENTIFIER])
        assertEquals(mpd.locator, activated.values[Keys.MEDIA_ENTRY_POINT_URL])
        // the Media Player is triggered before it is told that the session is set up
        val order = sent.map { it.type?.toString() ?: it.event }
        assertTrue(order.indexOf(SessionHandlerMessageTypes.TRIGGER_PLAYBACK.toString()) < order.indexOf(SessionHandlerEvents.Notification.SESSION_HANDLING_ACTIVATED))
        assertEquals(session.mediaDeliverySessionId, playback()!!.mediaDeliverySessionIdentifier)
    }

    // Clause 10.1A of TS 26.512 and clause 7.3.2 of TS 26.510: the manifest request goes with the media delivery session identifier in CMCD-Session sid
    @Test
    fun case_cbee2d6a3c48_theManifestRequestCarriesTheMediaDeliverySessionIdentifierInCmcdSession() {
        serve(listOf(mpd))
        val entry = "${af.apiRoot}/c/live.mpd"
        af.answerPath("GET", "/c/live.mpd", MediaAfDouble.Response(200, "<MPD/>"))
        assertEquals(200, launch(url("media-entry-point=${encoded(entry)}")))
        val manifest = af.requests.single { it.path == "/c/live.mpd" }
        assertEquals("sid=\"${sessions[clientId]!!.mediaDeliverySessionId}\"", manifest.cmcdSession)
    }

    // Table 12.4-1 (access-token): "presented by the Media Session Handler to the 5GMS AF at reference point M5"
    @Test
    fun case_f8525fadd466_theAccessTokenOfTheUrlIsPresentedToTheMediaAfAtM5AsABearerToken() {
        serve(listOf(mpd))
        assertEquals(200, launch(url("access-token=tok-123&media-entry-point=${encoded(mpd.locator)}")))
        assertEquals("Bearer tok-123", af.requests.first { it.path == saiPath }.authorization)
        sent.clear()
        af.requests.clear()
        assertEquals(200, launch(url("media-entry-point=${encoded(mpd.locator)}")))
        assertNull(af.requests.first { it.path == saiPath }.authorization)
    }

    // Table 12.4-1 (content-id, delivery-protocol, multipath-mode, client-data-reporting-mode): processed once whole Service Access Information is held
    @Test
    fun case_0fff12dd9602_f17c05e06b7f_3e46f03896ed_1d5a506b1a79_theContentIdentifierAndTheContentDeliveryPreferencesOfTheUrlGoToTheMediaPlayer() {
        serve(listOf(mpd))
        val query = "content-id=movie%207&delivery-protocol=HTTP_2&delivery-protocol=HTTP_1_1&multipath-mode=preferred&client-data-reporting-mode=cmcd-headers&media-entry-point=${encoded(mpd.locator)}"
        assertEquals(200, launch(url(query)))
        val request = playback()!!
        assertEquals("movie 7", request.contentIdentifier)
        assertEquals(listOf(DeliveryProtocols.HTTP_2, DeliveryProtocols.HTTP_1_1), request.deliveryProtocols)
        assertEquals(MultipathModes.PREFERRED, request.multipathMode)
        assertEquals("cmcd-headers", request.clientDataReportingMode)
    }

    // Clause 4.8.3.3: "URL query parameters not specified in clause 12.4 may be ignored": the launch goes on as if they were not there
    @Test
    fun case_dbf08aa6be2f_aQueryParameterThatTable124DoesNotListIsIgnored() {
        serve(listOf(mpd))
        assertEquals(200, launch(url("utm_source=news&media-entry-point=${encoded(mpd.locator)}&x-extra=1")))
        assertEquals(listOf(mpd.locator), entryPointsOfPlayback())
    }

    // Clause 4.8.3.3 item 3: the Dynamic Policy of the Service Operation Point is instantiated before the Media Stream Handler
    private fun policyAnswer() = MediaAfDouble.Response(
        201,
        """{"dynamicPolicyId":"d1","provisioningSessionId":"ps1","sessionId":"s","policyTemplateId":"pt-1","applicationFlowBindings":[{"componentReference":"sop-1",""" +
            """"applicationFlowDescription":{"filterMethod":"DOMAIN_NAME","domainName":"127.0.0.1"}}],"qosEnforcement":true}""",
        "http://af/d1"
    )

    private val policiesPath = "/3gpp-maf-session-handling/v1/provisioning-sessions/ps1/dynamic-policies/"

    @Test
    fun case_c78f122af617_eca7aa87cf2e_bd0345c3a98d_d22b036f9821_theDynamicPolicyOfTheServiceOperationPointIsInstantiatedBeforeTheMediaPlayerIsTriggered() {
        serve(listOf(mpd), listOf(PolicyTemplateBinding("sop-1", "pt-1"), PolicyTemplateBinding("sop-2", "pt-2")))
        af.answer("POST", "provisioning-sessions/ps1/dynamic-policies/", policyAnswer())
        af.answerPath("GET", "/c/live.mpd", MediaAfDouble.Response(200, "<MPD/>"))
        val entry = "${af.apiRoot}/c/live.mpd"
        assertEquals(200, launch(url("service-operation-point=sop-1&media-entry-point=${encoded(entry)}")))
        val posted = af.requests.filter { it.method == "POST" }
        assertEquals(listOf(policiesPath), posted.map { it.path })
        val body = JsonParser().parse(posted.single().body).asJsonObject
        // the Policy Template that the binding of the externalReference names, and no other
        assertEquals("pt-1", body["policyTemplateId"].asString)
        assertEquals(sessions[clientId]!!.mediaDeliverySessionId, body["sessionId"].asString)
        assertEquals("sop-1", body["applicationFlowBindings"].asJsonArray[0].asJsonObject["componentReference"].asString)
        // the request for the policy goes before the request for the manifest and before the Media Player is triggered
        val order = af.requests.map { it.method + " " + it.path }
        assertTrue(order.indexOf("POST $policiesPath") < order.indexOf("GET /c/live.mpd"))
        assertNotNull(playback())
        assertEquals(listOf(entry), entryPointsOfPlayback())
    }

    @Test
    fun case_c78f122af617_aServiceOperationPointWithoutAMatchingPolicyTemplateBindingInstantiatesNoMediaStreamHandler() {
        serve(listOf(mpd), listOf(PolicyTemplateBinding("sop-2", "pt-2")))
        af.answer("POST", "provisioning-sessions/ps1/dynamic-policies/", policyAnswer())
        assertEquals(404, launch(url("service-operation-point=sop-1&media-entry-point=${encoded(mpd.locator)}")))
        assertNull(playback())
        assertEquals(0, af.requests.count { it.method == "POST" })
        assertEquals(0, af.requests.count { it.path.endsWith(".mpd") })
    }

    // Clause 4.8.3.3 item 3 (estimated-volume): the Policy Template binding must advertise an upcoming Background Data Transfer window, and the volume is given
    @Test
    fun case_74f5a7d469db_792ce7a566de_theEstimatedVolumeIsGivenToTheBackgroundDataTransferPolicyOfTheServiceOperationPoint() {
        val window = BdtWindow(TimeWindow(OffsetDateTime.now().plusHours(1).toString(), OffsetDateTime.now().plusHours(2).toString()), "5 Mbps")
        serve(listOf(mpd), listOf(PolicyTemplateBinding("sop-bdt", "pt-bdt", bdtWindows = arrayListOf(window))))
        af.answer("POST", "provisioning-sessions/ps1/dynamic-policies/", policyAnswer())
        assertEquals(200, launch(url("service-operation-point=sop-bdt&estimated-volume=5000000&media-entry-point=${encoded(mpd.locator)}")))
        val body = JsonParser().parse(af.requests.single { it.method == "POST" }.body).asJsonObject
        assertEquals("pt-bdt", body["policyTemplateId"].asString)
        val specification = body["bdtSpecification"].asJsonObject
        assertEquals(window.timeWindow.startTime, specification["windows"].asJsonArray[0].asJsonObject["timeWindow"].asJsonObject["startTime"].asString)
        assertEquals(5000000L, specification["estimatedDataTransferVolume"].asJsonObject["totalVolume"].asLong)
        assertNotNull(playback())
    }

    @Test
    fun case_74f5a7d469db_aBindingWithoutAnUpcomingBackgroundDataTransferWindowInstantiatesNoMediaStreamHandler() {
        val ended = BdtWindow(TimeWindow(OffsetDateTime.now().minusHours(2).toString(), OffsetDateTime.now().minusHours(1).toString()), "5 Mbps")
        serve(listOf(mpd), listOf(PolicyTemplateBinding("sop-bdt", "pt-bdt", bdtWindows = arrayListOf(ended)), PolicyTemplateBinding("sop-none", "pt-none")))
        af.answer("POST", "provisioning-sessions/ps1/dynamic-policies/", policyAnswer())
        assertEquals(404, launch(url("service-operation-point=sop-bdt&estimated-volume=5000000&media-entry-point=${encoded(mpd.locator)}")))
        assertNull(playback())
        assertEquals(0, af.requests.count { it.method == "POST" })
        // a binding that offers no window at all does not either
        sent.clear()
        assertEquals(404, launch(url("service-operation-point=sop-none&estimated-volume=5000000&media-entry-point=${encoded(mpd.locator)}")))
        assertNull(playback())
        assertEquals(0, af.requests.count { it.method == "POST" })
    }

    // Table 12.4-1: "If the 3GPP Service URL includes the optional estimated-volume query parameter, the service-operation-point query parameter shall also be present"
    @Test
    fun case_74f5a7d469db_anEstimatedVolumeWithoutAServiceOperationPointRefusesTheUrlAndNothingIsAsked() {
        serve(listOf(mpd))
        assertEquals(400, launch(url("estimated-volume=5000000&media-entry-point=${encoded(mpd.locator)}")))
        assertEquals(0, af.requests.size)
    }

    // Clause 4.8.3.3 item 3 with item 1: when the policy cannot be instantiated the Media Stream Handler is not invoked and the application gets the failure
    @Test
    fun case_c78f122af617_aPolicyThatTheMediaAfRefusesInstantiatesNoMediaStreamHandler() {
        serve(listOf(mpd), listOf(PolicyTemplateBinding("sop-1", "pt-1")))
        af.answer("POST", "provisioning-sessions/ps1/dynamic-policies/", MediaAfDouble.Response(403, """{"title":"no"}"""))
        assertEquals(502, launch(url("service-operation-point=sop-1&media-entry-point=${encoded(mpd.locator)}")))
        assertNull(playback())
        assertEquals(0, af.requests.count { it.path.endsWith(".mpd") })
    }

    // The Media AF that gives no Service Access Information: the status for the application is the failure of the gateway, and nothing is started
    // TS 26.512 clause 4.8.3.4: the status is 502 when the retrieval of the Service Access Information fails (implementation choice for the code, the specification is silent)
    @Test
    fun case_17cc5ce8f11b_40c477d0dfb4_aMediaAfThatGivesNoServiceAccessInformationFailsTheLaunchAndNothingIsStarted() {
        af.answer("GET", "service-access-information/svc-1", MediaAfDouble.Response(404))
        assertEquals(502, launch(url("media-entry-point=${encoded(mpd.locator)}")))
        assertNull(playback())
        assertFalse(sent.any { it.event == SessionHandlerEvents.Notification.SESSION_HANDLING_ACTIVATED })
    }

    // Clause 5.4.2.2 of TS 26.510 / clause 4.8.3.4: the application that sent LAUNCH_SERVICE_URL gets the HTTP status as the reply to its own Messenger
    // TS 26.512 clause 4.8.3.4: 200 when the Service Access Information was retrieved and the Media Stream Handler was chained, 400 for a URL that cannot be served
    @Test
    fun case_e75354f81dcb_6aff7633efd2_40c477d0dfb4_aLaunchServiceUrlMessageIsHandledAndTheStatusIsTheReplyToTheSender() {
        serve(listOf(mpd))
        assertEquals(200, launch(url("media-entry-point=${encoded(mpd.locator)}")))
        verify(exactly = 1) { outgoing.sendMessage(SessionHandlerMessageTypes.LAUNCH_SERVICE_URL_REPLY, any(), replyTo) }
        sent.clear()
        // a URL that is not a 3GPP Service URL of the service type ms gets its error status in the same way and starts nothing
        assertEquals(400, launch("http://launch.3gppservices.org/generic/svc-1"))
        verify(exactly = 2) { outgoing.sendMessage(SessionHandlerMessageTypes.LAUNCH_SERVICE_URL_REPLY, any(), replyTo) }
        assertNull(playback())
    }

    // Clause 5.4.2.2 / TS 26.501 clause 4.9.1 of the media delivery session identifier: "different for every media streaming session"; the Media Player is given the one that was assigned
    @Test
    fun case_1431a20ae3e4_1c017f4afe24_c8bd6fa3bb78_everyMediaDeliverySessionGetsAnIdentifierOfItsOwnThatTheMediaPlayerIsGiven() {
        serve(listOf(mpd))
        val identifiers = ArrayList<String>()
        for (round in 1..3) {
            sent.clear()
            assertEquals(200, launch(url("media-entry-point=${encoded(mpd.locator)}")))
            val assigned = sessions[clientId]!!.mediaDeliverySessionId
            assertEquals(assigned, playback()!!.mediaDeliverySessionIdentifier)
            assertEquals(assigned, UUID.fromString(assigned).toString())
            identifiers.add(assigned)
        }
        assertEquals(3, identifiers.toSet().size)
    }

    // Clause 11.2.2.1 of TS 26.510: an entryPoint that is a 3GPP Service URL with a service-operation-point makes the Dynamic Policy Instance for it, with one
    // application flow for each of the domain names of the domainNames input parameter
    @Test
    fun case_252e7374b828_b43409ad7844_theDynamicPolicyInstanceHasAFlowForEachDomainNameOfTheCreateMessage() {
        serve(listOf(mpd), listOf(PolicyTemplateBinding("sop-1", "pt-1")))
        af.answer("POST", "provisioning-sessions/ps1/dynamic-policies/", policyAnswer())
        val data = sessions[clientId]!!.serviceAccessInformationSessionData
        data.api = retrofit2.Retrofit.Builder().addConverterFactory(retrofit2.converter.gson.GsonConverterFactory.create()).client(okhttp3.OkHttpClient()).baseUrl(af.baseUrl).build()
            .create(com.fivegmag.a5gmsmediasessionhandler.network.IServiceAccessInformationApi::class.java)
        data.m5BaseUrl = af.baseUrl
        val entryPoint = url("service-operation-point=sop-1&media-entry-point=${encoded(mpd.locator)}")
        handler.IncomingHandler().handleMessage(
            edgeMessage(
                SessionHandlerMessageTypes.CREATE_MEDIA_DELIVERY_SESSION, replyTo,
                Keys.SERVICE_ID to "svc-1", Keys.ENTRY_POINT to entryPoint, Keys.DOMAIN_NAMES to listOf("cdn1.example", "cdn2.example")
            )
        )
        waitFor("no reply to CREATE_MEDIA_DELIVERY_SESSION") { sent.any { it.type == SessionHandlerMessageTypes.CREATE_MEDIA_DELIVERY_SESSION_REPLY } }
        assertEquals(true, sent.first { it.type == SessionHandlerMessageTypes.CREATE_MEDIA_DELIVERY_SESSION_REPLY }.values["succeeded"])
        val body = JsonParser().parse(af.requests.single { it.method == "POST" }.body).asJsonObject
        val flows = body["applicationFlowBindings"].asJsonArray.map { it.asJsonObject }
        assertEquals(listOf("cdn1.example", "cdn2.example"), flows.map { it["applicationFlowDescription"].asJsonObject["domainName"].asString })
        assertEquals(listOf("sop-1", "sop-1"), flows.map { it["componentReference"].asString })
        assertEquals("pt-1", body["policyTemplateId"].asString)
    }
}
