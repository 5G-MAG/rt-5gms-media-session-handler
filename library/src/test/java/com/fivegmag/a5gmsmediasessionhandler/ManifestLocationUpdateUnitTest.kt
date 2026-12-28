package com.fivegmag.a5gmsmediasessionhandler

import android.os.Bundle
import android.os.Handler
import android.os.Messenger
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerBundleKeys
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerMessageTypes
import com.fivegmag.a5gmscommonlibrary.models.EntryPoint
import com.fivegmag.a5gmscommonlibrary.models.ServiceListEntry
import com.fivegmag.a5gmscommonlibrary.models.StreamingAccess
import com.fivegmag.a5gmsmediasessionhandler.controller.MbsClient
import com.fivegmag.a5gmsmediasessionhandler.controller.MbsClients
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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.util.Properties

/**
 * Downlink media streaming via MBS: the manifest request goes to the Media Server in the MBSTF Client when the service is currently available as an MBS
 * User Service and to the 5GMSd AS otherwise, and the Media Session Handler tells the Media Stream Handler when that changes during the media delivery
 * session (clause 4.14 of TS 26.512 V19.3.0, whose NOTE leaves "the detailed execution of dynamically handling this decision" to the implementation;
 * steps 18 to 20 of clause 5.12.5.1 of TS 26.501 V19.4.0). Cases df4767aa0e95 of ProjectTrackers issue 134 and ec02de0295f3 of issue 128.
 */
class ManifestLocationUpdateUnitTest {
    private class FakeMbsClient : MbsClient {
        var hosted: String? = null
        override fun activateUserService(externalServiceId: String) = true
        override fun deactivateUserService(externalServiceId: String) {}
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

    @Before
    fun start() {
        mockkConstructor(Bundle::class)
        every { anyConstructed<Bundle>().putString(any(), any()) } answers { strings.add(Pair(firstArg(), secondArg())) }
        MbsClients.current = mbs
        handler.initialize(Properties().apply { setProperty("defaultServiceAccessInformationTimerInterval", "3600") })
        sessions[1] = ClientSessionData(replyTo)
        val data = sessions[1]!!.serviceAccessInformationSessionData
        data.api = Retrofit.Builder().addConverterFactory(GsonConverterFactory.create()).client(OkHttpClient()).baseUrl(af.baseUrl).build()
            .create(IServiceAccessInformationApi::class.java)
        data.m5BaseUrl = af.baseUrl
    }

    @After
    fun stop() {
        MbsClients.current = NoMbsClient
        unmockkConstructor(Bundle::class)
        handler.reset()
        af.close()
    }

    private fun answerWith(mbsIdentifier: String?) {
        val identifier = mbsIdentifier?.let { """, "mbsExternalServiceIdentifier": "$it"""" } ?: ""
        af.answer(
            "GET", "service-access-information/ps1",
            MediaAfDouble.Response(
                200,
                """{"provisioningSessionId": "ps1", "provisioningSessionType": "MS_DOWNLINK", "streamingAccess": {"entryPoints": [
                    {"locator": "$manifest", "contentType": "video/mp4"}]$identifier}}"""
            )
        )
    }

    private fun begin() = assertTrue(runBlocking { handler.startMediaDeliverySession(ServiceListEntry("ps1", "service", null), 1, replyTo, null, emptyList(), null) })

    private fun access(identifier: String?) = StreamingAccess(arrayListOf(EntryPoint(manifest, "video/mp4", null)), mbsExternalServiceIdentifier = identifier)

    // step 18 of clause 5.12.5.1 of TS 26.501: the Media AF informs the Media Session Handler with updated Service Access Information; step 19: the Media Session
    // Handler initiates MBS content reception; step 20: once the service is ready, the content delivered on MBS is used by the Media Player
    @Test
    fun case_ec02de0295f3_404849114ae3_aServiceThatGetsAnMbsUserServiceDuringPlaybackTellsTheMediaStreamHandlerWhereTheManifestIsNow() {
        answerWith(null)
        begin()
        strings.clear()
        mbs.hosted = hostedManifest
        handler.notifyStreamingAccessUpdated(1, access("com.example.service"))
        verify(exactly = 1) { outgoing.sendMessage(SessionHandlerMessageTypes.UPDATE_MANIFEST_LOCATION, any(), replyTo) }
        assertTrue(strings.contains(Pair(SessionHandlerBundleKeys.MANIFEST_URL, manifest)))
        assertTrue(strings.contains(Pair(SessionHandlerBundleKeys.HOSTED_MANIFEST_URL, hostedManifest)))
        assertTrue(strings.contains(Pair(SessionHandlerBundleKeys.MEDIA_DELIVERY_SESSION_IDENTIFIER, sessions[1]!!.mediaDeliverySessionId)))
    }

    // otherwise it forwards the request to the 5GMSd AS: nothing changes while the MBS Client hosts no manifest
    @Test
    fun case_df4767aa0e95_aServiceThatStaysOnM4dSendsNoUpdate() {
        answerWith(null)
        begin()
        handler.notifyStreamingAccessUpdated(1, access("com.example.service"))
        handler.notifyStreamingAccessUpdated(1, access(null))
        verify(exactly = 0) { outgoing.sendMessage(SessionHandlerMessageTypes.UPDATE_MANIFEST_LOCATION, any(), any()) }
    }

    // a session that started on MBS and loses the MBS User Service: the manifest request goes to the 5GMSd AS again
    @Test
    fun case_df4767aa0e95_aServiceThatLeavesMbsDuringPlaybackMovesTheManifestRequestBackToTheMediaAs() {
        answerWith("com.example.service")
        mbs.hosted = hostedManifest
        begin()
        strings.clear()
        handler.notifyStreamingAccessUpdated(1, access(null))
        verify(exactly = 1) { outgoing.sendMessage(SessionHandlerMessageTypes.UPDATE_MANIFEST_LOCATION, any(), replyTo) }
        assertTrue(strings.contains(Pair(SessionHandlerBundleKeys.MANIFEST_URL, manifest)))
        assertFalse(strings.any { it.first == SessionHandlerBundleKeys.HOSTED_MANIFEST_URL })
        assertEquals(1, strings.count { it.first == SessionHandlerBundleKeys.MANIFEST_URL })
    }
}
