package com.fivegmag.a5gmsmediasessionhandler

import android.os.Bundle
import android.os.Handler
import android.os.Messenger
import android.os.Parcelable
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerBundleKeys
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerMessageTypes
import com.fivegmag.a5gmscommonlibrary.models.ServiceAccessInformation
import com.fivegmag.a5gmscommonlibrary.models.ServiceListEntry
import com.fivegmag.a5gmscommonlibrary.session.StreamingRequest
import com.fivegmag.a5gmsmediasessionhandler.models.ClientSessionData
import com.fivegmag.a5gmsmediasessionhandler.network.IServiceAccessInformationApi
import com.fivegmag.a5gmsmediasessionhandler.service.IncomingMessageHandler
import com.fivegmag.a5gmsmediasessionhandler.service.OutgoingMessageHandler
import com.google.gson.Gson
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
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.util.Properties

/**
 * The Service Access Information that the 5GMSu-Aware Application has acquired from the 5GMSu Application Provider (the application metadata, via private
 * means at reference point M8) "may be supplied directly to the Media Session Handler at reference point M6u as additional parameters" (clause 5.1 of
 * TS 26.512 V19.3.0; clause 6.1 of TS 26.501 V19.4.0: it "acts as an entry point for the 5GMSu Client to start the uplink streaming session"). Implementation
 * choice (the specification is silent): the additional parameter is the optional key SERVICE_ACCESS_INFORMATION of CREATE_MEDIA_DELIVERY_SESSION, and
 * the supplied information is used as it is: the Media Session Handler does not acquire it at M5 and does not refresh it. Cases e8c4e2ff9a2a of
 * ProjectTrackers issue 443 and cf9a911a6a4d of issue 186.
 */
class SuppliedServiceAccessInformationUnitTest {
    private val af = MediaAfDouble()
    private val sessions = HashMap<Int, ClientSessionData>()
    private val outgoing = mockk<OutgoingMessageHandler>(relaxed = true)
    private val handler = IncomingMessageHandler(sessions, outgoing)
    private val replyTo = Messenger(null as Handler?)
    private val streamingUrl = "http://127.0.0.1:9/ingest/live/"
    private val supplied: ServiceAccessInformation = Gson().fromJson(
        """{"provisioningSessionId": "ps1", "provisioningSessionType": "MS_UPLINK", "streamingAccess": {"entryPoints": [
            {"locator": "$streamingUrl", "protocol": "http://dashif.org/ingest/v1.2/interface-1"}]}}""",
        ServiceAccessInformation::class.java
    )

    @Before
    fun start() {
        handler.initialize(Properties().apply { setProperty("defaultServiceAccessInformationTimerInterval", "3600") })
        sessions[1] = ClientSessionData(replyTo)
        val data = sessions[1]!!.serviceAccessInformationSessionData
        data.api = Retrofit.Builder().addConverterFactory(GsonConverterFactory.create()).client(OkHttpClient()).baseUrl(af.baseUrl).build()
            .create(IServiceAccessInformationApi::class.java)
        data.m5BaseUrl = af.baseUrl
        af.answer(
            "GET", "service-access-information/ps1",
            MediaAfDouble.Response(
                200,
                """{"provisioningSessionId": "ps1", "provisioningSessionType": "MS_UPLINK", "streamingAccess": {"entryPoints": [{"locator": "http://127.0.0.1:9/from-m5/"}]}}"""
            )
        )
    }

    @After
    fun stop() {
        unmockkConstructor(Bundle::class)
        handler.reset()
        af.close()
    }

    private fun recordStreaming(streaming: ArrayList<StreamingRequest>) {
        mockkConstructor(Bundle::class)
        every { anyConstructed<Bundle>().putParcelable(any(), any<Parcelable>()) } answers {
            val value = secondArg<Parcelable>()
            if (value is StreamingRequest) streaming.add(value)
        }
    }

    private fun begin(information: ServiceAccessInformation?) =
        runBlocking { handler.startMediaDeliverySession(ServiceListEntry("ps1", "service", null), 1, replyTo, null, emptyList(), null, information) }

    @Test
    fun case_e8c4e2ff9a2a_2cefb8c1049d_1c3d860e8226_theSessionStartsFromTheServiceAccessInformationThatTheApplicationSupplies() {
        val streaming = ArrayList<StreamingRequest>()
        recordStreaming(streaming)
        assertTrue(begin(supplied))
        verify(exactly = 1) { outgoing.sendMessage(SessionHandlerMessageTypes.TRIGGER_STREAMING, any(), replyTo) }
        assertEquals(listOf(streamingUrl), streaming.single().entryPoints.map { it.locator })
        assertSame(supplied, sessions[1]!!.serviceAccessInformationSessionData.serviceAccessInformation)
    }

    @Test
    fun case_cf9a911a6a4d_theMediaAfIsNotAskedForInformationThatTheApplicationSupplied() {
        assertTrue(begin(supplied))
        assertEquals(0, af.requests.size)
        // nothing is refreshed from M5 either
        assertNull(sessions[1]!!.serviceAccessInformationSessionData.requestTimer)
    }

    @Test
    fun case_e8c4e2ff9a2a_2cefb8c1049d_cbb2bfe9599e_1c3d860e8226_withoutSuppliedInformationTheMediaAfIsAsked() {
        val streaming = ArrayList<StreamingRequest>()
        recordStreaming(streaming)
        assertTrue(begin(null))
        assertEquals(1, af.requests.count { it.method == "GET" })
        assertEquals(listOf("http://127.0.0.1:9/from-m5/"), streaming.single().entryPoints.map { it.locator })
    }

    // the message: the additional parameter of CREATE_MEDIA_DELIVERY_SESSION
    @Test
    fun case_e8c4e2ff9a2a_theCreateMessageCarriesTheSuppliedInformation() {
        val bundle = requestBundle(SessionHandlerBundleKeys.SERVICE_ID to "ps1", SessionHandlerBundleKeys.SERVICE_ACCESS_INFORMATION to supplied)
        assertSame(supplied, IncomingMessageHandler.suppliedServiceAccessInformationOf(bundle))
        assertNull(IncomingMessageHandler.suppliedServiceAccessInformationOf(requestBundle(SessionHandlerBundleKeys.SERVICE_ID to "ps1")))
    }
}
