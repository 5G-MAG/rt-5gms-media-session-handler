package com.fivegmag.a5gmsmediasessionhandler.controller

import android.util.Log
import com.fivegmag.a5gmscommonlibrary.models.StreamingAccess
import java.util.UUID

/**
 * The Media Session Handler as the MBMS-Aware Application of a 5GMS service that is also distributed via eMBMS (clause 4.6.2.5 of TS 26.501): when
 * the streaming access of the Service Access Information has an eMBMS Service Announcement Locator and the UE is MBMS-capable it invokes the MBMS
 * Client through MBMS-API-C (TS 26.347 clause 6.3): registerStreamingApp, addSA with the locator as the service announcement file, getStreamingServices
 * and startStreamingService; and it stops the service and deregisters when the media delivery session ends or the locator is withdrawn (dynamic
 * provisioning: a refreshed Service Access Information that gains, changes or loses the locator).
 *
 * The UE is MBMS-capable when the MBMS Client accepts the registration: clause 6.3.2.3 of TS 26.347 has it answer that no MBMS Client is
 * available otherwise, and then the session goes on over M4d alone.
 *
 * Choices that no clause makes: the API has one registration for the Media Session Handler and no way to tell which media delivery session an
 * addSAResponse or a list of services belongs to, so one media delivery session at a time uses the MBMS Client (a second one that has a locator is
 * delivered over M4d); of the services that the announcement adds the first is started, the 5GMS content being the one User Service of the announcement.
 */
class MbmsController {
    companion object {
        const val TAG = "5GMS-MbmsController"
    }

    /** The MBMS Client to invoke; replaced by the tests */
    var client: () -> MbmsStreamingClient = { MbmsClients.current }

    private inner class Binding(val clientId: Int, val locator: String) : MbmsStreamingClient.Callback {
        val appId = "msh-" + UUID.randomUUID()
        @Volatile var registered = false
        @Volatile var serviceId: String? = null
        @Volatile var ended = false

        override fun registerStreamingResponse(success: Boolean, message: String) {
            if (ended) return
            if (!success) {
                Log.i(TAG, "The MBMS Client did not accept the registration, the service is delivered over M4d only: $message")
                drop(this)
                return
            }
            registered = true
            client().addSA(locator, null)
        }

        override fun addSAResponse(success: Boolean, message: String) {
            if (ended) return
            if (!success) {
                Log.w(TAG, "The MBMS Client did not accept the service announcement $locator: $message")
                drop(this)
                return
            }
            val services = client().getStreamingServices()
            val service = services.firstOrNull()
            if (service == null) {
                Log.w(TAG, "The service announcement $locator announces no MBMS User Service")
                drop(this)
                return
            }
            serviceId = service.serviceId
            client().startStreamingService(service.serviceId)
        }

        override fun streamingServiceListUpdate() {}

        override fun serviceStarted(serviceId: String) {
            Log.d(TAG, "The MBMS Client started the MBMS User Service $serviceId")
        }

        override fun streamingServiceError(serviceId: String, message: String) {
            Log.w(TAG, "The MBMS Client failed on the MBMS User Service $serviceId: $message")
        }
    }

    private val lock = Any()
    private var binding: Binding? = null

    /** The media delivery session of the client starts, or its streaming access changes (null: it has none); the invocation follows the locator */
    fun update(clientId: Int, streamingAccess: StreamingAccess?) {
        val locator = streamingAccess?.eMBMSServiceAnnouncementLocator?.takeIf { it.isNotBlank() }
        var superseded: Binding? = null
        var created: Binding? = null
        synchronized(lock) {
            val current = binding
            if (current != null && current.clientId == clientId && current.locator == locator) return
            if (current != null && current.clientId == clientId) superseded = current
            if (locator != null && (current == null || superseded != null)) created = Binding(clientId, locator)
        }
        superseded?.let { release(it) }
        val next = created ?: return
        synchronized(lock) {
            if (binding != null) return
            binding = next
        }
        try {
            client().registerStreamingApp(next.appId, emptyList(), next)
        } catch (e: Exception) {
            Log.w(TAG, "The MBMS Client cannot be invoked: " + e.message)
            drop(next)
        }
    }

    /** The media delivery session of the client ends */
    fun resetClientSession(clientId: Int) {
        val current = synchronized(lock) { binding?.takeIf { it.clientId == clientId } } ?: return
        release(current)
    }

    fun reset() {
        val current = synchronized(lock) { binding } ?: return
        release(current)
    }

    /** The binding ends before it has a service: only the registration, if there is one, is given up */
    private fun drop(current: Binding) = release(current)

    private fun release(current: Binding) {
        synchronized(lock) {
            if (binding !== current) return
            binding = null
        }
        current.ended = true
        try {
            current.serviceId?.let { client().stopStreamingService(it) }
            if (current.registered) client().deregisterStreamingApp()
        } catch (e: Exception) {
            Log.w(TAG, "The MBMS Client was not released: " + e.message)
        }
    }
}
