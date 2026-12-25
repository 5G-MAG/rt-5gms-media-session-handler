package com.fivegmag.a5gmsmediasessionhandler.controller

import android.util.Log
import com.fivegmag.a5gmscommonlibrary.models.StreamingAccess
import com.fivegmag.a5gmsmediasessionhandler.modem.QmcConfiguration

/**
 * The Media Session Handler as the MBS-Aware Application of a 5GMS service that is also distributed via MBS (clause 4.9.2.5 of TS 26.501): when the
 * streaming access of the Service Access Information has the external service identifier of an MBS User Service and the UE is MBS-capable it invokes
 * the MBS Client at reference point MBS-6 to activate the MBS User Service Session (clause 5.5.2 of TS 26.502, with the external service identifier as
 * the way to name the service), and it deactivates the session when the media delivery session ends or the identifier is withdrawn or changed
 * (dynamic provisioning of clause 5.12.5 of TS 26.501).
 *
 * The UE is MBS-capable when the MBS Client accepts the activation; otherwise the session goes on over M4d alone. The MBS Client is told once
 * for each service: media delivery sessions that name the same service share its activation, which ends with the last of them.
 *
 * The [policy] decides whether the content of the MBS User Service may be used for a client at all (clause 5.12.4.1 of TS 26.501: the delivery network is
 * selected according to reception conditions, user preferences or other policies): a client that prefers unicast has the service neither activated nor
 * its manifest hosted by the MBS Client, and when its preference changes [preferenceChanged] brings the activation in line with it.
 */
class MbsController(private val policy: DeliveryNetworkPolicy = DeliveryNetworkPolicy()) {
    companion object {
        const val TAG = "5GMS-MbsController"
    }

    /** The MBS Client to invoke; replaced by the tests */
    var client: () -> MbsClient = { MbsClients.current }

    private val lock = Any()
    // the media delivery sessions that have a service activated for them, by client
    private val activated = HashMap<Int, String>()
    // the streaming access that each client was last given, whatever the policy made of it
    private val latest = HashMap<Int, StreamingAccess>()

    /** The preference of the client changed: the activation follows it (the manifest is looked at by [manifestChange]) */
    fun preferenceChanged(clientId: Int) {
        update(clientId, synchronized(lock) { latest[clientId] })
    }

    /** The media delivery session of the client starts, or its streaming access changes (null: it has none); the invocation follows the identifier */
    fun update(clientId: Int, streamingAccess: StreamingAccess?) {
        synchronized(lock) { if (streamingAccess == null) latest.remove(clientId) else latest[clientId] = streamingAccess }
        val identifier = streamingAccess?.mbsExternalServiceIdentifier?.takeIf { it.isNotBlank() && policy.broadcastAllowed(clientId) }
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
        if (synchronized(lock) { activated[clientId] } == null || !policy.broadcastAllowed(clientId)) return null
        return try {
            client().manifestLocator(mediaEntryPointUrl)
        } catch (e: Exception) {
            Log.w(TAG, "The MBS Client cannot tell where it hosts the manifest: " + e.message)
            null
        }
    }

    /** The manifest of a media delivery session as the Media Stream Handler is to request it now: at the 5GMSd AS, or (while the service is an MBS User Service) on the Media Server in the MBSTF Client */
    data class ManifestLocation(val manifestUrl: String, val hostedManifestUrl: String?)

    /**
     * The communication service types (the values of communicationServiceType of TS 26.247 V19.1.0 clause L.2) over which the media delivery session of the
     * client is delivered now: unicast, or, while the manifest comes from the MBS Client, MBS multicast and MBS broadcast. Implementation choice (the
     * specification is silent): the MBS Client interface does not say whether the MBS User Service runs on multicast or on broadcast, so both count.
     */
    fun communicationServiceTypes(clientId: Int): Set<String> =
        if (synchronized(lock) { announced[clientId] } != null) setOf(QmcConfiguration.MBS_MULTICAST, QmcConfiguration.MBS_BROADCAST) else setOf(QmcConfiguration.UNICAST)

    // what the Media Stream Handler was last told about the manifest of the client: the hosted URL, or null for the 5GMSd AS; a client is here once its session started
    private val announced = HashMap<Int, String?>()

    /** The Media Stream Handler of the client was given [hostedManifestUrl] (null: the manifest of the 5GMSd AS) when its media delivery session started */
    fun manifestAnnounced(clientId: Int, hostedManifestUrl: String?) {
        synchronized(lock) { announced[clientId] = hostedManifestUrl }
    }

    /**
     * Clause 4.14 of TS 26.512: the manifest request goes to the Media Server in the MBSTF Client while the service is currently available as an MBS User
     * Service, and to the 5GMSd AS otherwise; the text leaves the dynamic handling of this decision to the implementation. The location of the manifest of
     * [mediaEntryPointUrl] (the Media Entry Point as the 5GMSd AS serves it) after the streaming access of the client changed, or null if the Media Stream
     * Handler already has it. Blocks on the network like [manifestOf].
     */
    fun manifestChange(clientId: Int, mediaEntryPointUrl: String): ManifestLocation? {
        val before = synchronized(lock) { if (!announced.containsKey(clientId)) return null else announced[clientId] }
        val now = manifestOf(clientId, mediaEntryPointUrl)
        if (now == before) return null
        synchronized(lock) { announced[clientId] = now }
        return ManifestLocation(mediaEntryPointUrl, now)
    }

    /** The media delivery session of the client ends */
    fun resetClientSession(clientId: Int) {
        synchronized(lock) { announced.remove(clientId) }
        update(clientId, null)
    }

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
