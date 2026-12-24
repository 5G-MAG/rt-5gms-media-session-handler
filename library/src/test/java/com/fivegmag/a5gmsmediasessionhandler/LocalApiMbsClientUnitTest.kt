package com.fivegmag.a5gmsmediasessionhandler

import android.os.Handler
import android.os.Messenger
import com.fivegmag.a5gmscommonlibrary.models.EntryPoint
import com.fivegmag.a5gmscommonlibrary.models.ServiceListEntry
import com.fivegmag.a5gmsmediasessionhandler.controller.LocalApiMbsClient
import com.fivegmag.a5gmsmediasessionhandler.controller.MbsClients
import com.fivegmag.a5gmsmediasessionhandler.controller.NoMbsClient
import com.fivegmag.a5gmsmediasessionhandler.models.ClientSessionData
import com.fivegmag.a5gmsmediasessionhandler.network.IServiceAccessInformationApi
import com.fivegmag.a5gmsmediasessionhandler.service.IncomingMessageHandler
import com.fivegmag.a5gmsmediasessionhandler.service.OutgoingMessageHandler
import com.sun.net.httpserver.HttpServer
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.unmockkConstructor
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.net.InetSocketAddress
import java.util.Properties
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The Media Session Handler reaches the MBS Client of the device through the local API that the MBS Client of the 5G-MAG reference tools exposes
 * for MBS-6: activation and deactivation of the MBS User Service Session of an external service identifier (clause 5.5 of TS 26.502; cases
 * 28584701be6f and 7b656e509dc8 of ProjectTrackers issue 128 and 6f82fdbb3a8c of issue 389). The specification names no wire form of MBS-6; the
 * requests are those that this MBS Client accepts. The MBS Client is replaced here by a local HTTP server.
 */
class LocalApiMbsClientUnitTest {
    private val requests = CopyOnWriteArrayList<String>()
    @Volatile private var status = 200
    private val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).also { server ->
        server.createContext("/") { exchange ->
            requests.add(exchange.requestMethod + " " + exchange.requestURI.rawPath + (exchange.requestURI.rawQuery?.let { "?$it" } ?: ""))
            val body = """{"activated": ${status == 200}}""".toByteArray()
            exchange.sendResponseHeaders(status, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
    }
    private val root = "http://127.0.0.1:${server.address.port}"

    @After
    fun stop() {
        MbsClients.current = NoMbsClient
        server.stop(0)
    }

    @Test
    fun case_28584701be6f_theActivationIsAskedOfTheServiceControlOfTheMbsClientByTheExternalServiceIdentifier() {
        assertTrue(LocalApiMbsClient(root).activateUserService("com.example.service"))
        assertEquals(listOf("GET /services/activate?external-service-id=com.example.service"), requests)
    }

    @Test
    fun case_28584701be6f_anIdentifierThatNeedsEncodingIsEncoded() {
        assertTrue(LocalApiMbsClient(root).activateUserService("a b&c"))
        assertEquals(listOf("GET /services/activate?external-service-id=a%20b%26c"), requests)
    }

    @Test
    fun case_28584701be6f_aServiceThatTheMbsClientDoesNotKnowIsNotActivated() {
        status = 404
        assertFalse(LocalApiMbsClient(root).activateUserService("com.example.unknown"))
    }

    @Test
    fun case_28584701be6f_anMbsClientThatCannotBeReachedMakesTheUeNotMbsCapable() {
        server.stop(0)
        assertFalse(LocalApiMbsClient(root).activateUserService("com.example.service"))
    }

    @Test
    fun case_6f82fdbb3a8c_theDeactivationIsAskedOfTheMbsClientAndAFailureOfItIsNotRaised() {
        val client = LocalApiMbsClient("$root/")
        client.deactivateUserService("com.example.service")
        // the deactivation is not waited for
        val deadline = System.currentTimeMillis() + 5000
        while (requests.isEmpty() && System.currentTimeMillis() < deadline) Thread.sleep(20)
        assertEquals(listOf("GET /services/deactivate?external-service-id=com.example.service"), requests)
        status = 404
        client.deactivateUserService("com.example.unknown")
        server.stop(0)
        client.deactivateUserService("com.example.service")
    }

    @Test
    fun case_28584701be6f_theApiRootMayCarryAPath() {
        assertTrue(LocalApiMbsClient("$root/mbs/").activateUserService("s"))
        assertEquals(listOf("GET /mbs/services/activate?external-service-id=s"), requests)
    }

    @Test
    fun case_7b656e509dc8_theMediaSessionHandlerInvokesTheMbsClientOfThePropertyWhenTheSessionStarts() {
        val af = MediaAfDouble()
        val sessions = HashMap<Int, ClientSessionData>()
        val handler = IncomingMessageHandler(sessions, mockk<OutgoingMessageHandler>(relaxed = true))
        val replyTo = Messenger(null as Handler?)
        try {
            handler.initialize(Properties().apply {
                setProperty("defaultServiceAccessInformationTimerInterval", "3600")
                setProperty("mbsClientLocalApi", root)
            })
            sessions[1] = ClientSessionData(replyTo)
            val data = sessions[1]!!.serviceAccessInformationSessionData
            data.api = Retrofit.Builder().addConverterFactory(GsonConverterFactory.create()).client(OkHttpClient()).baseUrl(af.baseUrl).build()
                .create(IServiceAccessInformationApi::class.java)
            data.m5BaseUrl = af.baseUrl
            af.answer(
                "GET", "service-access-information/ps1",
                MediaAfDouble.Response(200, """{"provisioningSessionId": "ps1", "streamingAccess": {"mbsExternalServiceIdentifier": "com.example.service"}}""")
            )
            val entry = ServiceListEntry("ps1", "service", arrayListOf(EntryPoint("https://media.example/live/manifest.m3u8", "application/x-mpegURL", null)))
            assertTrue(runBlocking { handler.startMediaDeliverySession(entry, 1, replyTo) })
            assertEquals(listOf("GET /services/activate?external-service-id=com.example.service"), requests.filter { it.contains("/services/") })
        } finally {
            handler.reset()
            af.close()
        }
    }

    @Test
    fun case_7b656e509dc8_withoutThePropertyTheMbsClientOfTheDeviceIsLeftAsItIs() {
        val handler = IncomingMessageHandler(HashMap(), mockk<OutgoingMessageHandler>(relaxed = true))
        handler.initialize(Properties().apply { setProperty("defaultServiceAccessInformationTimerInterval", "3600") })
        assertTrue(MbsClients.current === NoMbsClient)
        handler.reset()
    }

    @Test
    fun case_df4767aa0e95_theManifestIsAtTheContentOfTheMbsClientUnderThePathOfTheMediaEntryPoint() {
        val locator = LocalApiMbsClient(root).manifestLocator("https://media.example/live/manifest.mpd?token=a%20b")
        assertEquals("$root/content/live/manifest.mpd?token=a%20b", locator)
        assertEquals(listOf("GET /content/live/manifest.mpd?token=a%20b"), requests)
    }

    @Test
    fun case_df4767aa0e95_aManifestThatTheMbsClientDoesNotHoldIsNotOffered() {
        status = 404
        assertNull(LocalApiMbsClient(root, timeoutMillis = 300).manifestLocator("https://media.example/live/manifest.mpd"))
    }

    @Test
    fun case_df4767aa0e95_aManifestThatArrivesWhileTheMbsClientIsAskedIsOffered() {
        status = 404
        Thread { Thread.sleep(400); status = 200 }.start()
        assertEquals("$root/content/live/manifest.mpd", LocalApiMbsClient(root, timeoutMillis = 3000).manifestLocator("https://media.example/live/manifest.mpd"))
    }

    @Test
    fun case_df4767aa0e95_anMbsClientThatCannotBeReachedHostsNoManifest() {
        server.stop(0)
        assertNull(LocalApiMbsClient(root, timeoutMillis = 300).manifestLocator("https://media.example/live/manifest.mpd"))
    }

    @Test
    fun case_df4767aa0e95_theSessionStartPutsTheManifestOfTheMbsClientInThePlaybackRequest() {
        val af = MediaAfDouble()
        val sessions = HashMap<Int, ClientSessionData>()
        val handler = IncomingMessageHandler(sessions, mockk<OutgoingMessageHandler>(relaxed = true))
        val replyTo = Messenger(null as Handler?)
        val requestsOfPlayback = ArrayList<com.fivegmag.a5gmscommonlibrary.session.PlaybackRequest>()
        mockkConstructor(android.os.Bundle::class)
        every { anyConstructed<android.os.Bundle>().putParcelable(any(), any<android.os.Parcelable>()) } answers {
            (secondArg<android.os.Parcelable>() as? com.fivegmag.a5gmscommonlibrary.session.PlaybackRequest)?.let { requestsOfPlayback.add(it) }
        }
        try {
            handler.initialize(Properties().apply {
                setProperty("defaultServiceAccessInformationTimerInterval", "3600")
                setProperty("mbsClientLocalApi", root)
            })
            sessions[1] = ClientSessionData(replyTo)
            val data = sessions[1]!!.serviceAccessInformationSessionData
            data.api = Retrofit.Builder().addConverterFactory(GsonConverterFactory.create()).client(OkHttpClient()).baseUrl(af.baseUrl).build()
                .create(IServiceAccessInformationApi::class.java)
            data.m5BaseUrl = af.baseUrl
            af.answer(
                "GET", "service-access-information/ps1",
                MediaAfDouble.Response(200, """{"provisioningSessionId": "ps1", "streamingAccess": {"mbsExternalServiceIdentifier": "com.example.service"}}""")
            )
            val entry = ServiceListEntry("ps1", "service", arrayListOf(EntryPoint("https://media.example/live/manifest.m3u8", "application/x-mpegURL", null)))
            assertTrue(runBlocking { handler.startMediaDeliverySession(entry, 1, replyTo) })
            assertEquals(listOf("$root/content/live/manifest.m3u8"), requestsOfPlayback.single().entryPoints.map { it.locator })
        } finally {
            unmockkConstructor(android.os.Bundle::class)
            handler.reset()
            af.close()
        }
    }
}
