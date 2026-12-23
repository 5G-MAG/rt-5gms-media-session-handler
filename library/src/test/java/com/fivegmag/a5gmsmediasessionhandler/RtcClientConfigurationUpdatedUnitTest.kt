package com.fivegmag.a5gmsmediasessionhandler

import android.os.Bundle
import android.os.Handler
import android.os.Messenger
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerBundleKeys
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerEvents
import com.fivegmag.a5gmscommonlibrary.models.ClientServiceEndpointAccessParameters
import com.fivegmag.a5gmscommonlibrary.models.RtcClientConfiguration
import com.fivegmag.a5gmscommonlibrary.models.ServiceListEntry
import com.fivegmag.a5gmsmediasessionhandler.controller.ServiceAccessInformationController
import com.fivegmag.a5gmsmediasessionhandler.models.ClientSessionData
import com.fivegmag.a5gmsmediasessionhandler.models.GeneralSessionStatus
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
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.util.Properties

/**
 * TS 26.510 V19.2.0 table 11.2.3-2, RTC_CLIENT_CONFIGURATION_UPDATED: "Triggered when an update to the RTC Client configuration is available
 * for the Provisioning Session associated with the external service identifier supplied when the media delivery session was created", with
 * the media delivery session identifier and the RTC Client configuration as payload.
 */
class RtcClientConfigurationUpdatedUnitTest {
    private val af = MediaAfDouble()
    private val retrofitBuilder = Retrofit.Builder().addConverterFactory(GsonConverterFactory.create()).client(OkHttpClient())
    private val sessions = HashMap<Int, ClientSessionData>()
    private val controller = ServiceAccessInformationController(sessions, retrofitBuilder)
    private val entry = ServiceListEntry("ps1", "service", null)
    private val path = "service-access-information/ps1"
    private val handed = ArrayList<Pair<Int, RtcClientConfiguration>>()

    private fun rtc(domain: String) = RtcClientConfiguration(
        stunEndpoints = arrayListOf(ClientServiceEndpointAccessParameters(domain, arrayListOf(3478)))
    )

    init {
        // a long refresh period: the periodic check does not run during a test
        controller.initialize(Properties().apply { setProperty("defaultServiceAccessInformationTimerInterval", "3600") })
        controller.onRtcClientConfigurationUpdated = { client, configuration -> handed.add(client to configuration) }
        af.answer(
            "GET", path,
            MediaAfDouble.Response(
                200,
                """{"provisioningSessionId":"ps1","provisioningSessionType":"RTC","rtcClientConfiguration":{"stunEndpoints":[{"domainName":"stun.a.example","portNumbers":[3478]}]}}"""
            )
        )
        sessions[1] = ClientSessionData(Messenger(null as Handler?))
        val data = sessions[1]!!.serviceAccessInformationSessionData
        data.api = retrofitBuilder.baseUrl(af.baseUrl).build().create(IServiceAccessInformationApi::class.java)
        data.m5BaseUrl = af.baseUrl
    }

    @After
    fun stop() {
        sessions.keys.forEach { controller.stopUpdateTimer(it) }
        af.close()
    }

    private fun acquire() = runBlocking { controller.updateServiceAccessInformation(entry, 1) }!!

    @Test
    fun case14c318c476ac_theRtcClientConfigurationThatTheFirstAcquisitionBringsIsNoUpdate() {
        acquire()
        assertEquals(emptyList<Pair<Int, RtcClientConfiguration>>(), handed)
    }

    @Test
    fun case14c318c476ac_aChangedRtcClientConfigurationIsHandedOver() {
        val first = acquire()
        controller.handleNotifiedServiceAccessInformation(1, first.copy(rtcClientConfiguration = rtc("stun.b.example")))
        assertEquals(listOf(1 to rtc("stun.b.example")), handed)
    }

    @Test
    fun case14c318c476ac_anUpdateThatLeavesTheRtcClientConfigurationAloneHandsNothingOver() {
        val first = acquire()
        controller.handleNotifiedServiceAccessInformation(1, first.copy(locationReporting = true))
        assertEquals(emptyList<Pair<Int, RtcClientConfiguration>>(), handed)
    }

    @Test
    fun case14c318c476ac_anUpdateWithoutAnRtcClientConfigurationHandsNothingOver() {
        val first = acquire()
        controller.handleNotifiedServiceAccessInformation(1, first.copy(rtcClientConfiguration = null))
        assertEquals(emptyList<Pair<Int, RtcClientConfiguration>>(), handed)
    }

    // the notification that the handler builds from it: the media delivery session identifier and the configuration, for the client of the session
    @Test
    fun case14c318c476ac_theNotificationNamesTheEventAndCarriesTheConfiguration() {
        val outgoing = mockk<OutgoingMessageHandler>(relaxed = true)
        val handler = IncomingMessageHandler(sessions, outgoing)
        val messenger = Messenger(null as Handler?)
        sessions[2] = ClientSessionData(messenger).also { it.generalStatus = GeneralSessionStatus.after("service", "http://as.example/m.mpd", true) }
        mockkConstructor(Bundle::class)
        every { anyConstructed<Bundle>().putString(any(), any()) } returns Unit
        every { anyConstructed<Bundle>().putParcelable(any(), any()) } returns Unit
        try {
            handler.notifyRtcClientConfigurationUpdated(2, rtc("stun.b.example"))
            verify(exactly = 1) { outgoing.sendNotification(SessionHandlerEvents.Notification.RTC_CLIENT_CONFIGURATION_UPDATED, any(), messenger) }
            verify { anyConstructed<Bundle>().putString(SessionHandlerBundleKeys.MEDIA_DELIVERY_SESSION_IDENTIFIER, any()) }
            verify { anyConstructed<Bundle>().putParcelable(SessionHandlerBundleKeys.RTC_CLIENT_CONFIGURATION, rtc("stun.b.example")) }
        } finally {
            unmockkConstructor(Bundle::class)
        }
    }

    @Test
    fun case14c318c476ac_aSessionThatHasNoMediaDeliverySessionIsToldNothing() {
        val outgoing = mockk<OutgoingMessageHandler>(relaxed = true)
        val handler = IncomingMessageHandler(sessions, outgoing)
        sessions[2] = ClientSessionData(Messenger(null as Handler?))
        handler.notifyRtcClientConfigurationUpdated(2, rtc("stun.b.example"))
        handler.notifyRtcClientConfigurationUpdated(3, rtc("stun.b.example"))
        verify(exactly = 0) { outgoing.sendNotification(any(), any(), any()) }
    }
}
