package com.fivegmag.a5gmsmediasessionhandler

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.Messenger
import com.fivegmag.a5gmscommonlibrary.helpers.ContentTypes
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerBundleKeys as Keys
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerEvents
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerMessageTypes
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlingStates
import com.fivegmag.a5gmscommonlibrary.models.EntryPoint
import com.fivegmag.a5gmscommonlibrary.models.ServiceAccessInformation
import com.fivegmag.a5gmscommonlibrary.models.StreamingAccess
import com.fivegmag.a5gmscommonlibrary.session.PlaybackRequest
import com.fivegmag.a5gmsmediasessionhandler.service.MediaSessionHandlerMessengerService
import com.google.gson.Gson
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The Media Session Handler runs as a service of the platform that the clients bind to (clause 12.2.1 of the 5GMS protocols specification: "considered to run as a service
 * in the background"). The platform classes run under Robolectric, so what is shown here is what the real service does when it is bound and used: the platform resolves the
 * action of the Media Session Handler to the service, onBind() returns a binder without any activity of the application being created, and a Messenger made of that binder
 * delivers the messages of the application to the real message handler: the application registers, names the Media AF of M5 and invokes the Media Session Handler for a
 * media session with an MPD URL, and the media session starts as the API says. What no test on a JVM shows is that the platform keeps the process of the service alive while no
 * activity of the application is in the foreground: that is the scheduling of the platform and needs a device.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class MediaSessionHandlerServiceBindUnitTest {
    private val action = "com.fivegmag.a5gmsmediasessionhandler.Service"
    private val af = MediaAfDouble()
    private val mpd = EntryPoint("${af.apiRoot}/sai/manifest.mpd", ContentTypes.DASH, arrayListOf("urn:mpeg:dash:profile:isoff-live:2011"))
    private val received = CopyOnWriteArrayList<Message>()
    private val client = Messenger(Handler(Looper.getMainLooper()) { message -> received.add(Message.obtain(message)); true })

    @After
    fun stop() {
        af.close()
    }

    /** The main looper of the platform runs what the service and the client posted, until the condition holds */
    private fun pump(what: String, condition: () -> Boolean) {
        val end = System.currentTimeMillis() + 30000
        while (!condition() && System.currentTimeMillis() < end) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(20)
        }
        assertTrue(what, condition())
    }

    private fun send(service: Messenger, what: Int, values: Bundle = Bundle()) {
        val message = Message.obtain(null, what)
        message.replyTo = client
        message.data = values
        service.send(message)
    }

    private fun bundleOf(vararg entries: Pair<String, String>) = Bundle().also { bundle -> entries.forEach { bundle.putString(it.first, it.second) } }

    // Clause 12.2.1: the Media Session Handler "is considered to run as a service in the background, and is invoked for a media session once a media player in the 5GMSd
    // streaming client is activated with an MPD URL of media MIME type" application/dash+xml. The platform finds the service by the action of the Media Session Handler,
    // onBind() of the service gives a binder with no activity created, and through that binder the application invokes the Media Session Handler with an MPD URL: the media
    // session starts (the state is ACTIVE and SESSION_HANDLING_ACTIVATED is sent) and the Media Player is given the playback request with the URL as a Media Entry Point of the
    // media type application/dash+xml. That the platform keeps the service running without an activity in the foreground is not shown here, it needs a device
    @Test
    fun case_f14b304d239d_theServiceOfTheLibraryIsBoundByItsActionAndAnMpdUrlInvokesItForAMediaSessionWithTheMediaTypeOfDash() {
        af.answer("GET", "service-access-information/svc-1", MediaAfDouble.Response(200, Gson().toJson(ServiceAccessInformation("ps1", null, StreamingAccess(arrayListOf(mpd)), null, null))))
        val resolved = RuntimeEnvironment.getApplication().packageManager.resolveService(Intent(action), 0)
        assertNotNull("the platform resolves the action of the Media Session Handler to no service", resolved)
        assertEquals(MediaSessionHandlerMessengerService::class.java.name, resolved!!.serviceInfo.name)

        val controller = Robolectric.buildService(MediaSessionHandlerMessengerService::class.java).create()
        val binder = controller.get().onBind(Intent(action))
        assertNotNull("onBind() returned no binder", binder)
        val service = Messenger(binder)

        send(service, SessionHandlerMessageTypes.REGISTER_CLIENT)
        send(service, SessionHandlerMessageTypes.SET_M5_ENDPOINT, bundleOf("m5BaseUrl" to af.baseUrl))
        send(
            service, SessionHandlerMessageTypes.CREATE_MEDIA_DELIVERY_SESSION,
            bundleOf(Keys.SERVICE_ID to "svc-1", Keys.CONTENT_ID to "movie-7", Keys.ENTRY_POINT to mpd.locator)
        )
        pump("no reply of the service to CREATE_MEDIA_DELIVERY_SESSION") { received.any { it.what == SessionHandlerMessageTypes.CREATE_MEDIA_DELIVERY_SESSION_REPLY } }
        pump("no playback request for the Media Player") { received.any { it.what == SessionHandlerMessageTypes.TRIGGER_PLAYBACK } }

        val reply = received.first { it.what == SessionHandlerMessageTypes.CREATE_MEDIA_DELIVERY_SESSION_REPLY }.data
        assertTrue(reply.getBoolean("succeeded"))
        assertEquals(SessionHandlingStates.ACTIVE, reply.getString(Keys.SESSION_HANDLING_STATE))
        val identifier = reply.getString(Keys.MEDIA_DELIVERY_SESSION_IDENTIFIER)
        assertNotNull(identifier)
        val trigger = received.first { it.what == SessionHandlerMessageTypes.TRIGGER_PLAYBACK }.data
        trigger.classLoader = PlaybackRequest::class.java.classLoader
        @Suppress("DEPRECATION")
        val request = trigger.getParcelable<PlaybackRequest>("playbackRequest")!!
        assertEquals(identifier, request.mediaDeliverySessionIdentifier)
        assertEquals(listOf(mpd.locator), request.entryPoints.map { it.locator })
        assertEquals("application/dash+xml", request.entryPoints.single().contentType)
        val activated = received.map { it.data }.filter { it.getString(Keys.EVENT) == SessionHandlerEvents.Notification.SESSION_HANDLING_ACTIVATED }
        assertEquals(listOf(mpd.locator), activated.map { it.getString(Keys.MEDIA_ENTRY_POINT_URL) })
        controller.destroy()
    }

    // Clause 4.2.1 of the architecture specification (the row d80e2332ddcd of the board): the 5GMSd Client is a "receiver of 5GMS downlink media streaming service that may be
    // accessed through well-defined interfaces/APIs", and "alternatively, the UE may be implemented in a self-contained manner such that interfaces M6d and M7d are not exposed
    // at all", so exposing them is allowed and not required. The Media Session Handler of the 5GMSd Client exposes M6d through the bound service: the application reaches the
    // session handling API (create, status, destroy) through the Messenger that the service gives it, and the replies and the notifications come back to it. M7d is the interface
    // between the application and the Media Player, which is another component (the Media Stream Handler), so it is not tried here
    @Test
    fun case_d80e2332ddcd_theBoundServiceGivesTheApplicationTheSessionHandlingApiOfM6dAndSendsItTheRepliesAndTheNotifications() {
        af.answer("GET", "service-access-information/svc-1", MediaAfDouble.Response(200, Gson().toJson(ServiceAccessInformation("ps1", null, StreamingAccess(arrayListOf(mpd)), null, null))))
        val controller = Robolectric.buildService(MediaSessionHandlerMessengerService::class.java).create()
        val service = Messenger(controller.get().onBind(Intent(action)))
        send(service, SessionHandlerMessageTypes.REGISTER_CLIENT)
        send(service, SessionHandlerMessageTypes.SET_M5_ENDPOINT, bundleOf("m5BaseUrl" to af.baseUrl))
        send(service, SessionHandlerMessageTypes.CREATE_MEDIA_DELIVERY_SESSION, bundleOf(Keys.SERVICE_ID to "svc-1", Keys.CONTENT_ID to "movie-7", Keys.ENTRY_POINT to mpd.locator))
        pump("no reply of the service to CREATE_MEDIA_DELIVERY_SESSION") { received.any { it.what == SessionHandlerMessageTypes.CREATE_MEDIA_DELIVERY_SESSION_REPLY } }
        val identifier = received.first { it.what == SessionHandlerMessageTypes.CREATE_MEDIA_DELIVERY_SESSION_REPLY }.data.getString(Keys.MEDIA_DELIVERY_SESSION_IDENTIFIER)
        assertNotNull(identifier)

        // the status of the session is asked for over M6d and answered
        send(service, SessionHandlerMessageTypes.GET_SESSION_STATUS, bundleOf(Keys.MEDIA_DELIVERY_SESSION_IDENTIFIER to identifier!!))
        pump("no reply of the service to GET_SESSION_STATUS") { received.any { it.what == SessionHandlerMessageTypes.GET_SESSION_STATUS_REPLY } }
        val status = received.first { it.what == SessionHandlerMessageTypes.GET_SESSION_STATUS_REPLY }.data
        assertEquals(identifier, status.getString(Keys.MEDIA_DELIVERY_SESSION_IDENTIFIER))
        assertEquals(SessionHandlingStates.ACTIVE, status.getString(Keys.SESSION_HANDLING_STATE))

        // the session is destroyed over M6d and the application is notified
        send(service, SessionHandlerMessageTypes.DESTROY_MEDIA_DELIVERY_SESSION, bundleOf(Keys.MEDIA_DELIVERY_SESSION_IDENTIFIER to identifier))
        pump("no SESSION_HANDLING_TERMINATED notification") {
            received.map { it.data }.any { it.getString(Keys.EVENT) == SessionHandlerEvents.Notification.SESSION_HANDLING_TERMINATED }
        }
        controller.destroy()
    }
}
