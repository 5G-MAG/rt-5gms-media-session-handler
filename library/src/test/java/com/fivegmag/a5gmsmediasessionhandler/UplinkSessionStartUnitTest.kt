package com.fivegmag.a5gmsmediasessionhandler

import android.os.Bundle
import android.os.Handler
import android.os.Messenger
import android.os.Parcelable
import com.fivegmag.a5gmscommonlibrary.helpers.DeliveryProtocols
import com.fivegmag.a5gmscommonlibrary.helpers.MultipathModes
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerEvents
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerMessageTypes
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlingStates
import com.fivegmag.a5gmscommonlibrary.models.EntryPoint
import com.fivegmag.a5gmscommonlibrary.models.ServiceListEntry
import com.fivegmag.a5gmscommonlibrary.session.PlaybackRequest
import com.fivegmag.a5gmscommonlibrary.session.StreamingRequest
import com.fivegmag.a5gmsmediasessionhandler.controller.ImplicitLaunch
import com.fivegmag.a5gmsmediasessionhandler.models.ClientSessionData
import com.fivegmag.a5gmsmediasessionhandler.network.IServiceAccessInformationApi
import com.fivegmag.a5gmsmediasessionhandler.service.IncomingMessageHandler
import com.fivegmag.a5gmsmediasessionhandler.service.OutgoingMessageHandler
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.unmockkConstructor
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.util.Properties

/**
 * The start of a media delivery session of a Provisioning Session of type MS_UPLINK: the Media Session Handler sets the session up from the Service
 * Access Information and triggers the Media Streamer with the Media Streamer Entries, not the Media Player (TS 26.512 V19.3.0 clause 5.1, TS 26.501
 * V19.4.0 clause 6.3.2), and the end of the session ends it as for downlink streaming (cases of ProjectTrackers issues 186, 340, 443 and 188).
 */
class UplinkSessionStartUnitTest {
    private val af = MediaAfDouble()
    private val ingest = MediaAfDouble()
    private val sessions = HashMap<Int, ClientSessionData>()
    private val outgoing = mockk<OutgoingMessageHandler>(relaxed = true)
    private val handler = IncomingMessageHandler(sessions, outgoing)
    private val replyTo = Messenger(null as Handler?)
    private val interface1 = "http://dashif.org/ingest/v1.2/interface-1"
    private val first = ingest.baseUrl + "live/"
    private val second = ingest.baseUrl + "contribution.mpd"

    @Before
    fun start() {
        handler.initialize(Properties().apply { setProperty("defaultServiceAccessInformationTimerInterval", "3600") })
        sessions[1] = ClientSessionData(replyTo)
        val data = sessions[1]!!.serviceAccessInformationSessionData
        data.api = Retrofit.Builder().addConverterFactory(GsonConverterFactory.create()).client(OkHttpClient()).baseUrl(af.baseUrl).build()
            .create(IServiceAccessInformationApi::class.java)
        data.m5BaseUrl = af.baseUrl
        answerWith("MS_UPLINK")
    }

    private fun answerWith(type: String) {
        af.answer(
            "GET", "service-access-information/ps1",
            MediaAfDouble.Response(
                200,
                """{"provisioningSessionId": "ps1", "provisioningSessionType": "$type", "streamingAccess": {"entryPoints": [
                    {"locator": "$first", "protocol": "$interface1", "profiles": ["urn:example:profile:a"]},
                    {"locator": "$second", "contentType": "application/dash+xml"}]},
                    "clientMetricsReportingConfigurations": [{"metricsReportingConfigurationId": "c1", "serverAddresses": ["http://127.0.0.1:1/m5/"],
                    "scheme": "urn:3GPP:ns:PSS:DASH:QM10", "samplingPeriod": 1000, "metrics": [], "samplePercentage": 100}]}"""
            )
        )
    }

    @After
    fun stop() {
        unmockkConstructor(Bundle::class)
        handler.reset()
        af.close()
        ingest.close()
    }

    /** The StreamingRequest that the Media Session Handler puts in the Bundle of TRIGGER_STREAMING (the Bundle of the unit tests keeps nothing) */
    private fun recordRequests(streaming: ArrayList<StreamingRequest>, playback: ArrayList<PlaybackRequest> = ArrayList()) {
        mockkConstructor(Bundle::class)
        every { anyConstructed<Bundle>().putParcelable(any(), any<Parcelable>()) } answers {
            val value = secondArg<Parcelable>()
            if (value is StreamingRequest) streaming.add(value)
            if (value is PlaybackRequest) playback.add(value)
        }
    }

    private fun begin(entry: ServiceListEntry = ServiceListEntry("ps1", "service", null), launch: ImplicitLaunch? = null) =
        runBlocking { handler.startMediaDeliverySession(entry, 1, replyTo, null, emptyList(), launch) }

    // clause 5.1: upon successful session establishment the Media Session Handler triggers the Media Streamer, with the identifier of the session
    @Test
    fun case_815be317ebdc_theSessionOfAnUplinkProvisioningSessionTriggersTheMediaStreamer() {
        val streaming = ArrayList<StreamingRequest>()
        val playback = ArrayList<PlaybackRequest>()
        recordRequests(streaming, playback)
        assertTrue(begin())
        verify(exactly = 1) { outgoing.sendMessage(SessionHandlerMessageTypes.TRIGGER_STREAMING, any(), replyTo) }
        verify(exactly = 0) { outgoing.sendMessage(SessionHandlerMessageTypes.TRIGGER_PLAYBACK, any(), any()) }
        val request = streaming.single()
        assertEquals(sessions[1]!!.mediaDeliverySessionId, request.mediaDeliverySessionIdentifier)
        assertEquals("service", request.contentIdentifier)
        assertTrue(playback.isEmpty())
    }

    // the Media Streamer Entries are left to the Media Streamer to choose from, in the order of the Service Access Information
    @Test
    fun case_815be317ebdc_theTriggerCarriesTheMediaStreamerEntriesInTheirOrder() {
        val streaming = ArrayList<StreamingRequest>()
        recordRequests(streaming)
        assertTrue(begin())
        val entries = streaming.single().entryPoints
        assertEquals(listOf(first, second), entries.map { it.locator })
        assertEquals(interface1, entries[0].protocol)
        assertEquals(listOf("urn:example:profile:a"), entries[0].profiles)
        assertEquals("application/dash+xml", entries[1].contentType)
    }

    // an entry that declares profiles of which none is supported is not offered to the Media Streamer
    @Test
    fun case_815be317ebdc_anEntryWithoutASupportedProfileIsNotOffered() {
        val streaming = ArrayList<StreamingRequest>()
        recordRequests(streaming)
        handler.initialize(Properties().apply {
            setProperty("defaultServiceAccessInformationTimerInterval", "3600")
            setProperty("supportedProfiles", "urn:example:profile:b")
        })
        assertTrue(begin())
        assertEquals(listOf(second), streaming.single().entryPoints.map { it.locator })
    }

    // the Media Session Handler sets the session up; it does not read an entry of the 5GMSu AS (no manifest of a Media Player) at reference point M4u
    @Test
    fun case_815be317ebdc_theMediaStreamerEntryIsLeftToTheMediaStreamer() {
        assertTrue(begin())
        assertEquals(0, ingest.requests.size)
        assertEquals(listOf("GET"), af.requests.map { it.method })
    }

    // clause 5.1: the configuration accessed at M5u, such as uplink metrics reporting, is passed on to the Media Streamer
    @Test
    fun case_94053c7ead2b_theConfigurationOfTheServiceAccessInformationIsPassedToTheMediaStreamer() {
        val streaming = ArrayList<StreamingRequest>()
        recordRequests(streaming)
        assertTrue(begin())
        assertEquals(listOf("c1"), streaming.single().qoeMetricsRequests.map { it.metricsReportingConfigurationId })
    }

    // clause 5.1: the QoS policy and the support for AF-based network assistance accessed at M5u are further passed to the Media Streamer
    @Test
    fun case_94053c7ead2b_thePolicyAndNetworkAssistanceConfigurationsAreAlsoPassedToTheMediaStreamer() {
        af.answer(
            "GET", "service-access-information/ps1",
            MediaAfDouble.Response(
                200,
                """{"provisioningSessionId": "ps1", "provisioningSessionType": "MS_UPLINK", "streamingAccess": {"entryPoints": [
                    {"locator": "$first", "protocol": "$interface1"}]},
                    "dynamicPolicyInvocationConfiguration": {"serverAddresses": ["http://127.0.0.1:1/dp/"],
                    "policyTemplateBindings": [{"externalReference": "gold", "policyTemplateId": "pt1"}], "sdfMethods": ["SDF_METHOD_5_TUPLE"]},
                    "networkAssistanceConfiguration": {"serverAddresses": ["http://127.0.0.1:1/na/"]}}"""
            )
        )
        val streaming = ArrayList<StreamingRequest>()
        recordRequests(streaming)
        assertTrue(begin())
        val request = streaming.single()
        assertEquals("pt1", request.dynamicPolicyInvocationConfiguration!!.policyTemplateBindings.single().policyTemplateId)
        assertEquals(listOf("http://127.0.0.1:1/dp/"), request.dynamicPolicyInvocationConfiguration!!.serverAddresses)
        assertEquals(listOf("http://127.0.0.1:1/na/"), request.networkAssistanceConfiguration!!.serverAddresses)
    }

    // without the two features in the Provisioning Session the request leaves them out
    @Test
    fun case_94053c7ead2b_aProvisioningSessionWithoutThePolicyAndNetworkAssistanceFeaturesPassesNeither() {
        val streaming = ArrayList<StreamingRequest>()
        recordRequests(streaming)
        assertTrue(begin())
        assertNull(streaming.single().dynamicPolicyInvocationConfiguration)
        assertNull(streaming.single().networkAssistanceConfiguration)
    }

    // clause 12.4: the content delivery preferences of the 3GPP Service URL reach the Media Streamer as they reach the Media Player
    @Test
    fun case_94053c7ead2b_theContentDeliveryPreferencesOfTheUrlArePassedToTheMediaStreamer() {
        val streaming = ArrayList<StreamingRequest>()
        recordRequests(streaming)
        val launch = ImplicitLaunch.prepare("http://launch.3gppservices.org/ms/ps1?delivery-protocol=HTTP_2&multipath-mode=preferred&media-entry-point=" + java.net.URLEncoder.encode(first, "UTF-8")).launch!!
        assertTrue(begin(launch = launch))
        val request = streaming.single()
        assertEquals(arrayListOf(DeliveryProtocols.HTTP_2), request.deliveryProtocols)
        assertEquals(MultipathModes.PREFERRED, request.multipathMode)
    }

    // clause 5.1: based on a request of the application and on the Service Access Information; the entry that the application names is one of the Service Access Information
    @Test
    fun case_c014327fc5c9_anEntryTheApplicationNamesTakesItsTypeAndProfilesFromTheServiceAccessInformation() {
        val streaming = ArrayList<StreamingRequest>()
        recordRequests(streaming)
        assertTrue(begin(ServiceListEntry("ps1", "service", arrayListOf(EntryPoint(first, null, null)))))
        val entry = streaming.single().entryPoints.single()
        assertEquals(first, entry.locator)
        assertEquals(interface1, entry.protocol)
        assertEquals(listOf("urn:example:profile:a"), entry.profiles)
    }

    // the application initiates the uplink media session by giving the entry point to the client through M7u (the message of the application that starts the session)
    @Test
    fun case_536bd9de7c4c_theApplicationInitiatesTheUplinkSessionByGivingTheEntryPoint() {
        val streaming = ArrayList<StreamingRequest>()
        recordRequests(streaming)
        assertTrue(begin(ServiceListEntry("ps1", "service", arrayListOf(EntryPoint(first, null, null)))))
        verify(exactly = 1) { outgoing.sendMessage(SessionHandlerMessageTypes.TRIGGER_STREAMING, any(), replyTo) }
        assertEquals(listOf(first), streaming.single().entryPoints.map { it.locator })
    }

    // an entry that the Service Access Information does not list is passed on as it is: the Media Streamer judges whether it can use it
    @Test
    fun case_c014327fc5c9_anEntryTheServiceAccessInformationDoesNotListIsPassedOnAsItIs() {
        val streaming = ArrayList<StreamingRequest>()
        recordRequests(streaming)
        val unlisted = ingest.baseUrl + "elsewhere/"
        assertTrue(begin(ServiceListEntry("ps1", "service", arrayListOf(EntryPoint(unlisted, null, null)))))
        val entry = streaming.single().entryPoints.single()
        assertEquals(unlisted, entry.locator)
        assertNull(entry.protocol)
    }

    // clause 12.4: the Media Entry Point of the 3GPP Service URL launches the Media Stream Handler (Media Player or Media Streamer) once media session handling is initiated
    @Test
    fun case_15a0670520ff_aServiceUrlThatNamesAMediaStreamerEntryLaunchesTheMediaStreamer() {
        val streaming = ArrayList<StreamingRequest>()
        recordRequests(streaming)
        val launch = ImplicitLaunch.prepare("http://launch.3gppservices.org/ms/ps1?media-entry-point=" + java.net.URLEncoder.encode(first, "UTF-8")).launch!!
        assertTrue(begin(ServiceListEntry("ps1", "", arrayListOf(EntryPoint(first, null, null))), launch))
        verify(exactly = 1) { outgoing.sendMessage(SessionHandlerMessageTypes.TRIGGER_STREAMING, any(), replyTo) }
        assertEquals(interface1, streaming.single().entryPoints.single().protocol)
    }

    // the session is active from the time the application activates streaming until its termination (clause 4.7.2, 6.4 of the uplink procedures)
    @Test
    fun case_6415a0f42422_theSessionIsActiveFromTheTriggerUntilItsTermination() {
        assertTrue(begin())
        assertEquals(SessionHandlingStates.ACTIVE, sessions[1]!!.generalStatus!!.sessionHandlingState)
        assertEquals(first, sessions[1]!!.generalStatus!!.mediaEntryPointUrl)
        verify(exactly = 1) { outgoing.sendNotification(SessionHandlerEvents.Notification.SESSION_HANDLING_ACTIVATED, any(), replyTo) }
        handler.endReplacedSession(1, replyTo)
        assertNull(sessions[1]!!.generalStatus)
        verify(exactly = 1) { outgoing.sendNotification(SessionHandlerEvents.Notification.SESSION_HANDLING_TERMINATED, any(), replyTo) }
    }

    // a Provisioning Session of another type keeps the way it was started: the Media Player is triggered
    @Test
    fun case_815be317ebdc_aDownlinkProvisioningSessionStillTriggersTheMediaPlayer() {
        answerWith("MS_DOWNLINK")
        assertTrue(begin())
        verify(exactly = 1) { outgoing.sendMessage(SessionHandlerMessageTypes.TRIGGER_PLAYBACK, any(), replyTo) }
        verify(exactly = 0) { outgoing.sendMessage(SessionHandlerMessageTypes.TRIGGER_STREAMING, any(), any()) }
    }
}
