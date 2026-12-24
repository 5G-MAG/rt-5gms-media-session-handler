package com.fivegmag.a5gmsmediasessionhandler.controller

import android.util.Log
import com.fivegmag.a5gmscommonlibrary.models.StreamingAccess

/**
 * The Media Session Handler as the MBS-Aware Application of a 5GMS service that is also distributed via MBS (clause 4.9.2.5 of TS 26.501): when the
 * streaming access of the Service Access Information has the external service identifier of an MBS User Service and the UE is MBS-capable it invokes
 * the MBS Client at reference point MBS-6 to activate the MBS User Service Session (clause 5.5.2 of TS 26.502, with the external service identifier as
 * the way to name the service), and it deactivates the session when the media delivery session ends or the identifier is withdrawn or changed
 * (dynamic provisioning of clause 5.12.5 of TS 26.501).
 *
 * The UE is MBS-capable when the MBS Client accepts the activation; otherwise the session goes on over M4d alone. The MBS Client is told once
 * for each service: media delivery sessions that name the same service share its activation, which ends with the last of them.
 */
class MbsController {
    companion object {
        const val TAG = "5GMS-MbsController"
    }

    /** The MBS Client to invoke; replaced by the tests */
    var client: () -> MbsClient = { MbsClients.current }

    private val lock = Any()
    // the media delivery sessions that have a service activated for them, by client
    private val activated = HashMap<Int, String>()

    /** The media delivery session of the client starts, or its streaming access changes (null: it has none); the invocation follows the identifier */
    fun update(clientId: Int, streamingAccess: StreamingAccess?) {
        val identifier = streamingAccess?.mbsExternalServiceIdentifier?.takeIf { it.isNotBlank() }
        var stale: String? = null
        var shared = false
        synchronized(lock) {
            val current = activated[clientId]
            if (current == identifier) return
            if (current != null) {
                activated.remove(clientId)
                if (!activated.containsValue(current)) stale = current
            }
            shared = identifier != null && activated.containsValue(identifier)
            if (shared) activated[clientId] = identifier!!
        }
        stale?.let { deactivate(it) }
        if (identifier == null || shared) return
        val accepted = try {
            client().activateUserService(identifier)
        } catch (e: Exception) {
            Log.w(TAG, "The MBS Client cannot be invoked: " + e.message)
            false
        }
        if (!accepted) {
            Log.i(TAG, "The MBS Client did not accept the MBS User Service $identifier, the service is delivered over M4d only")
            return
        }
        synchronized(lock) { activated[clientId] = identifier }
    }

    /**
     * The URL of the manifest that the MBS Client hosts for the Media Entry Point [mediaEntryPointUrl] of the client (clause 4.14 of TS 26.512): the
     * manifest request goes to the Media Server in the MBSTF Client when the service of the client is active at the MBS Client and the MBS Client hosts
     * the manifest, otherwise to the 5GMSd AS over M4d (null). Blocks on the network, so it belongs on a background thread.
     */
    fun manifestOf(clientId: Int, mediaEntryPointUrl: String): String? {
        if (synchronized(lock) { activated[clientId] } == null) return null
        return try {
            client().manifestLocator(mediaEntryPointUrl)
        } catch (e: Exception) {
            Log.w(TAG, "The MBS Client cannot tell where it hosts the manifest: " + e.message)
            null
        }
    }

    /** The media delivery session of the client ends */
    fun resetClientSession(clientId: Int) = update(clientId, null)

    fun reset() {
        for (clientId in synchronized(lock) { activated.keys.toList() }) resetClientSession(clientId)
    }

    private fun deactivate(identifier: String) {
        try {
            client().deactivateUserService(identifier)
        } catch (e: Exception) {
            Log.w(TAG, "The MBS Client did not deactivate the MBS User Service $identifier: " + e.message)
        }
    }
}
