package com.fivegmag.a5gmsmediasessionhandler

import android.os.Bundle
import android.os.Handler
import android.os.Messenger
import com.fivegmag.a5gmscommonlibrary.helpers.DeliveryNetworkPreferences
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerBundleKeys
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerMessageTypes
import com.fivegmag.a5gmscommonlibrary.models.EntryPoint
import com.fivegmag.a5gmscommonlibrary.models.ServiceListEntry
import com.fivegmag.a5gmscommonlibrary.models.StreamingAccess
import com.fivegmag.a5gmsmediasessionhandler.controller.ClientKey
import com.fivegmag.a5gmsmediasessionhandler.controller.DeliveryNetworkPolicy
import com.fivegmag.a5gmsmediasessionhandler.controller.MbmsClients
import com.fivegmag.a5gmsmediasessionhandler.controller.MbsClient
import com.fivegmag.a5gmsmediasessionhandler.controller.MbsClients
import com.fivegmag.a5gmsmediasessionhandler.controller.MbsController
import com.fivegmag.a5gmsmediasessionhandler.controller.NoMbmsClient
import com.fivegmag.a5gmsmediasessionhandler.controller.NoMbsClient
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.util.Properties

/**
 * The delivery network of a hybrid unicast and MBS service: the Media Player, "in collaboration with the Media Session Handler and the MBS Client,
 * dynamically selects the delivery network from which to acquire media content according to reception conditions, user preferences or other policies"
 * (clause 5.12.4.1 of TS 26.501 V19.4.0; clause 5.10.5.1 for eMBMS), and "the detailed execution of dynamically handling this decision is left to
 * implementation" (clause 4.14 of TS 26.512 V19.3.0). Implementation choice (the specification is silent): the reception condition is the availability
 * of the MBS User Service (as before), the user preference is the message SET_DELIVERY_NETWORK_PREFERENCE with the values AUTOMATIC (the default) and
 * UNICAST, and the Media Stream Handler is told where the manifest is requested now when the answer changes. Cases a4ea9cd507fb of ProjectTrackers
 * issue 338, 91a238480dd9 of issue 391, 9c394af6fbd1 of issue 96 and b67acb96235a of issue 338.
 */
class DeliveryNetworkPreferenceUnitTest {
    private class FakeMbsClient : MbsClient {
        val calls = ArrayList<String>()
        var hosted: String? = null
        override fun activateUserService(externalServiceId: String): Boolean { calls.add("activate($externalServiceId)"); return true }
        override fun deactivateUserService(externalServiceId: String) { calls.add("deactivate($externalServiceId)") }
        override fun manifestLocator(mediaEntryPointUrl: String): String? = hosted
    }

    private val af = MediaAfDouble()
    private val sessions = HashMap<Int, ClientSessionData>()
    private val outgoing = mockk<OutgoingMessageHandler>(relaxed = true)
    private val handler = IncomingMessageHandler(sessions, outgoing)
    private val replyTo = Messenger(null as Handler?)
    private val mbs = FakeMbsClient()
    private val manifest = "https://media.example/live/clip.mp4"
    private val hostedManifest = "http://127.0.0.1:8080/content/live/clip.mp4"
    private val strings = ArrayList<Pair<String, String?>>()
    private val request = edgeMessage(SessionHandlerMessageTypes.SET_DELIVERY_NETWORK_PREFERENCE, replyTo)
    private val clientId = ClientKey.of(request)

    @Before
    fun start() {
        mockkConstructor(Bundle::class)
        every { anyConstructed<Bundle>().putString(any(), any()) } answers { strings.add(Pair(firstArg(), secondArg())) }
        MbsClients.current = mbs
        initialize()
    }

    private fun initialize(vararg properties: Pair<String, String>) {
        handler.initialize(Properties().apply {
            setProperty("defaultServiceAccessInformationTimerInterval", "3600")
            properties.forEach { setProperty(it.first, it.second) }
        })
        sessions[clientId] = ClientSessionData(replyTo)
        val data = sessions[clientId]!!.serviceAccessInformationSessionData
        data.api = Retrofit.Builder().addConverterFactory(GsonConverterFactory.create()).client(OkHttpClient()).baseUrl(af.baseUrl).build()
            .create(IServiceAccessInformationApi::class.java)
        data.m5BaseUrl = af.baseUrl
    }

    @After
    fun stop() {
        MbsClients.current = NoMbsClient
        MbmsClients.current = NoMbmsClient
        unmockkConstructor(Bundle::class)
        handler.reset()
        af.close()
    }

    private fun answerWithMbsService() = af.answer(
        "GET", "service-access-information/ps1",
        MediaAfDouble.Response(
            200,
            """{"provisioningSessionId": "ps1", "provisioningSessionType": "MS_DOWNLINK", "streamingAccess": {"entryPoints": [
                {"locator": "$manifest", "contentType": "video/mp4"}], "mbsExternalServiceIdentifier": "com.example.service"}}"""
        )
    )

    private fun begin() = assertTrue(runBlocking { handler.startMediaDeliverySession(ServiceListEntry("ps1", "service", null), clientId, replyTo, null, emptyList(), null) })

    private fun access(identifier: String? = "com.example.service") = StreamingAccess(arrayListOf(EntryPoint(manifest, "video/mp4", null)), mbsExternalServiceIdentifier = identifier)

    // ---- the policy

    @Test
    fun case_a4ea9cd507fb_theDefaultPreferenceTakesTheMbsUserServiceWhenThereIsOne() {
        val policy = DeliveryNetworkPolicy()
        assertEquals(DeliveryNetworkPreferences.AUTOMATIC, policy.preferenceOf(7))
        assertTrue(policy.broadcastAllowed(7))
    }

    @Test
    fun case_a4ea9cd507fb_aUnicastPreferenceKeepsTheClientOffMbsUntilItIsChangedBack() {
        val policy = DeliveryNetworkPolicy()
        assertTrue(policy.set(7, DeliveryNetworkPreferences.UNICAST))
        assertFalse(policy.broadcastAllowed(7))
        assertTrue(policy.broadcastAllowed(8))
        assertTrue(policy.set(7, DeliveryNetworkPreferences.AUTOMATIC))
        assertTrue(policy.broadcastAllowed(7))
    }

    @Test
    fun case_a4ea9cd507fb_aPreferenceThatIsNotOneOfTheValuesIsRefusedAndChangesNothing() {
        val policy = DeliveryNetworkPolicy()
        policy.set(7, DeliveryNetworkPreferences.UNICAST)
        assertFalse(policy.set(7, "MBS_ONLY"))
        assertFalse(policy.set(7, null))
        assertEquals(DeliveryNetworkPreferences.UNICAST, policy.preferenceOf(7))
    }

    @Test
    fun case_a4ea9cd507fb_theDefaultOfTheClientsIsConfigurable() {
        val policy = DeliveryNetworkPolicy()
        assertTrue(policy.setDefault(DeliveryNetworkPreferences.UNICAST))
        assertFalse(policy.broadcastAllowed(7))
        assertFalse(policy.setDefault("nonsense"))
        assertEquals(DeliveryNetworkPreferences.UNICAST, policy.preferenceOf(7))
        // a preference that the client set stays whatever the default is
        policy.set(7, DeliveryNetworkPreferences.AUTOMATIC)
        assertTrue(policy.broadcastAllowed(7))
    }

    @Test
    fun case_a4ea9cd507fb_theEndOfTheClientForgetsItsPreference() {
        val policy = DeliveryNetworkPolicy()
        policy.set(7, DeliveryNetworkPreferences.UNICAST)
        policy.clientGone(7)
        assertEquals(DeliveryNetworkPreferences.AUTOMATIC, policy.preferenceOf(7))
    }

    // ---- the MBS Client follows the policy

    private fun controller(policy: DeliveryNetworkPolicy) = MbsController(policy).also { it.client = { mbs } }

    @Test
    fun case_91a238480dd9_aClientThatPrefersUnicastDoesNotActivateTheMbsUserService() {
        val policy = DeliveryNetworkPolicy().also { it.set(1, DeliveryNetworkPreferences.UNICAST) }
        controller(policy).update(1, access())
        assertEquals(emptyList<String>(), mbs.calls)
    }

    @Test
    fun case_91a238480dd9_aManifestThatTheMbsClientHostsIsNotUsedWhileTheClientPrefersUnicast() {
        val policy = DeliveryNetworkPolicy()
        val controller = controller(policy)
        mbs.hosted = hostedManifest
        controller.update(1, access())
        assertEquals(hostedManifest, controller.manifestOf(1, manifest))
        policy.set(1, DeliveryNetworkPreferences.UNICAST)
        controller.preferenceChanged(1)
        assertNull(controller.manifestOf(1, manifest))
    }

    @Test
    fun case_91a238480dd9_aPreferenceForUnicastDeactivatesTheServiceAndTheOneForAutomaticActivatesItAgain() {
        val policy = DeliveryNetworkPolicy()
        val controller = controller(policy)
        controller.update(1, access())
        policy.set(1, DeliveryNetworkPreferences.UNICAST)
        controller.preferenceChanged(1)
        policy.set(1, DeliveryNetworkPreferences.AUTOMATIC)
        controller.preferenceChanged(1)
        assertEquals(listOf("activate(com.example.service)", "deactivate(com.example.service)", "activate(com.example.service)"), mbs.calls)
    }

    @Test
    fun case_91a238480dd9_aServiceAccessInformationUpdateWhileTheClientPrefersUnicastDoesNotActivateTheService() {
        val policy = DeliveryNetworkPolicy().also { it.set(1, DeliveryNetworkPreferences.UNICAST) }
        val controller = controller(policy)
        controller.update(1, access())
        controller.update(1, access("com.example.other"))
        assertEquals(emptyList<String>(), mbs.calls)
    }

    // ---- the Media Session Handler tells the Media Stream Handler where the manifest is requested now

    @Test
    fun case_a4ea9cd507fb_aPreferenceForUnicastDuringPlaybackMovesTheManifestRequestBackToTheMediaAs() {
        answerWithMbsService()
        mbs.hosted = hostedManifest
        begin()
        strings.clear()
        assertTrue(handler.applyDeliveryNetworkPreference(clientId, DeliveryNetworkPreferences.UNICAST))
        verify(exactly = 1) { outgoing.sendMessage(SessionHandlerMessageTypes.UPDATE_MANIFEST_LOCATION, any(), replyTo) }
        assertTrue(strings.contains(Pair(SessionHandlerBundleKeys.MANIFEST_URL, manifest)))
        assertFalse(strings.any { it.first == SessionHandlerBundleKeys.HOSTED_MANIFEST_URL })
        assertTrue(mbs.calls.contains("deactivate(com.example.service)"))
    }

    @Test
    fun case_a4ea9cd507fb_aPreferenceForAutomaticDuringPlaybackMovesTheManifestRequestToTheMbsUserServiceAgain() {
        answerWithMbsService()
        mbs.hosted = hostedManifest
        begin()
        assertTrue(handler.applyDeliveryNetworkPreference(clientId, DeliveryNetworkPreferences.UNICAST))
        strings.clear()
        assertTrue(handler.applyDeliveryNetworkPreference(clientId, DeliveryNetworkPreferences.AUTOMATIC))
        verify(exactly = 2) { outgoing.sendMessage(SessionHandlerMessageTypes.UPDATE_MANIFEST_LOCATION, any(), replyTo) }
        assertTrue(strings.contains(Pair(SessionHandlerBundleKeys.HOSTED_MANIFEST_URL, hostedManifest)))
    }

    @Test
    fun case_a4ea9cd507fb_aPreferenceThatChangesNothingSendsNoUpdate() {
        answerWithMbsService()
        begin()
        assertTrue(handler.applyDeliveryNetworkPreference(clientId, DeliveryNetworkPreferences.UNICAST))
        assertTrue(handler.applyDeliveryNetworkPreference(clientId, DeliveryNetworkPreferences.UNICAST))
        verify(exactly = 0) { outgoing.sendMessage(SessionHandlerMessageTypes.UPDATE_MANIFEST_LOCATION, any(), any()) }
    }

    @Test
    fun case_a4ea9cd507fb_aPreferenceThatIsNotOneOfTheValuesIsRefused() {
        answerWithMbsService()
        mbs.hosted = hostedManifest
        begin()
        assertFalse(handler.applyDeliveryNetworkPreference(clientId, "MBS_ONLY"))
        verify(exactly = 0) { outgoing.sendMessage(SessionHandlerMessageTypes.UPDATE_MANIFEST_LOCATION, any(), any()) }
        assertFalse(mbs.calls.contains("deactivate(com.example.service)"))
    }

    // a session that starts after the preference was given takes it: the service is not activated and the manifest stays at the Media AS
    @Test
    fun case_91a238480dd9_aSessionThatStartsAfterTheUnicastPreferenceStaysOnM4d() {
        answerWithMbsService()
        mbs.hosted = hostedManifest
        assertTrue(handler.applyDeliveryNetworkPreference(clientId, DeliveryNetworkPreferences.UNICAST))
        begin()
        assertEquals(emptyList<String>(), mbs.calls)
        assertFalse(strings.any { it.second == hostedManifest })
    }

    @Test
    fun case_91a238480dd9_theDefaultThatTheConfigurationNamesAppliesToAClientThatSentNoPreference() {
        handler.reset()
        initialize("deliveryNetworkPreference" to DeliveryNetworkPreferences.UNICAST)
        answerWithMbsService()
        mbs.hosted = hostedManifest
        begin()
        assertEquals(emptyList<String>(), mbs.calls)
    }

    // the message of the Media Player or the application
    @Test
    fun case_a4ea9cd507fb_theMessageSetsThePreferenceOfTheSender() {
        answerWithMbsService()
        mbs.hosted = hostedManifest
        begin()
        handler.IncomingHandler().handleMessage(
            edgeMessage(SessionHandlerMessageTypes.SET_DELIVERY_NETWORK_PREFERENCE, replyTo, SessionHandlerBundleKeys.DELIVERY_NETWORK_PREFERENCE to DeliveryNetworkPreferences.UNICAST)
        )
        verify(timeout = 10000, exactly = 1) { outgoing.sendMessage(SessionHandlerMessageTypes.UPDATE_MANIFEST_LOCATION, any(), replyTo) }
    }

    // clause 5.10.5.1 of TS 26.501 (eMBMS): the user preferences take part in the selection of the delivery network there too
    @Test
    fun case_9c394af6fbd1_aClientThatPrefersUnicastDoesNotInvokeTheMbmsClient() {
        val mbms = FakeMbmsClient()
        MbmsClients.current = mbms
        af.answer(
            "GET", "service-access-information/ps1",
            MediaAfDouble.Response(200, """{"provisioningSessionId": "ps1", "streamingAccess": {"eMBMSServiceAnnouncementLocator": "https://bmsc.example/usd.xml"}}""")
        )
        val entry = ServiceListEntry("ps1", "service", arrayListOf(EntryPoint("https://media.example/live/manifest.m3u8", "application/x-mpegURL", null)))
        assertTrue(handler.applyDeliveryNetworkPreference(clientId, DeliveryNetworkPreferences.UNICAST))
        assertTrue(runBlocking { handler.startMediaDeliverySession(entry, clientId, replyTo) })
        assertEquals(emptyList<String>(), mbms.calls)
        assertTrue(handler.applyDeliveryNetworkPreference(clientId, DeliveryNetworkPreferences.AUTOMATIC))
        assertTrue(runBlocking { handler.startMediaDeliverySession(entry, clientId, replyTo) })
        assertEquals(listOf("registerStreamingApp", "addSA", "getStreamingServices", "startStreamingService"), mbms.names())
    }

    // steps 13 to 20 are repeated for the Media Player Entry that follows: the preference of the client holds for every media delivery session that it starts
    @Test
    fun case_b67acb96235a_thePreferenceHoldsForEveryMediaDeliverySessionOfTheClient() {
        answerWithMbsService()
        mbs.hosted = hostedManifest
        assertTrue(handler.applyDeliveryNetworkPreference(clientId, DeliveryNetworkPreferences.UNICAST))
        begin()
        begin()
        assertEquals(emptyList<String>(), mbs.calls)
        assertTrue(handler.applyDeliveryNetworkPreference(clientId, DeliveryNetworkPreferences.AUTOMATIC))
        begin()
        assertTrue(mbs.calls.contains("activate(com.example.service)"))
    }
}
