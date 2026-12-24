package com.fivegmag.a5gmsmediasessionhandler.controller

import android.util.Log
import com.fivegmag.a5gmscommonlibrary.models.ServiceAccessInformation
import okhttp3.OkHttpClient
import java.time.OffsetDateTime
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/** The "5GMS AS" EAS instance that the Media Session Handler selected for a media delivery session, from the list that the Edge Enabler Server returned */
data class EdgeSelection(val eas: DiscoveredEas, val candidates: List<DiscoveredEas>, val eesApiRoot: String, val registration: EecRegistration?)

/**
 * The client-driven management of edge processing in the Media Session Handler (clause 8.1 of TS 26.501): for a media delivery session whose
 * Service Access Information carries a Client Edge Resources Configuration it determines the eligibility (step 11), asks the Edge Configuration
 * Server for the Edge Enabler Servers (step 13), registers with the Edge Enabler Server (step 14), asks it for the EAS instances that match the
 * discovery template of the configuration (steps 15 and 22) and selects one (step 23).
 *
 * Choices that no clause makes, and that the operator of the device can change where it matters:
 * - the address of the Edge Configuration Server is configured ([ecsApiRoot]); a UE that has none does not discover edge resources;
 * - the EAS instance is the first of the list that has an address: the clause leaves the criteria of the selection to the Application Client, which
 *   has no interface to the Media Session Handler for it, so every EAS of the list is kept in [EdgeSelection.candidates];
 * - the registration is removed with the media delivery session; the first Edge Enabler Server that lists an instance is used.
 *
 * A failure of any step, or of a server, leaves the media delivery session as it is: the media is then delivered without edge resources. What
 * is selected is kept and offered by [selectionOf]; inserting a record for it into the DNS resolver of the UE (step 23) is not possible for an application.
 */
class EdgeController(private var httpClient: OkHttpClient = OkHttpClient()) {
    companion object {
        const val TAG = "5GMS-EdgeController"
    }


    /**
     * The configuration of the device (the operator of the device may change them): edgeConfigurationServer is the apiRoot of the Edge
     * Configuration Server, edgeEecId the identifier of the EEC (a random one without it), edgeRequestTimeout the longest time in milliseconds
     * that a call to a server may take (no clause gives one); the network of the UE comes from the platform through [context].
     */
    fun initialize(properties: java.util.Properties, context: () -> android.content.Context?) {
        val timeoutMs = properties.getProperty("edgeRequestTimeout")?.toLongOrNull()?.takeIf { it > 0 } ?: 5000L
        httpClient = httpClient.newBuilder().callTimeout(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS).build()
        ecsApiRoot = properties.getProperty("edgeConfigurationServer")?.trim()
        properties.getProperty("edgeEecId")?.trim()?.takeIf { it.isNotEmpty() }?.let { eecId = it }
        flows = { context()?.let { AndroidFlowEndpoints(it) } }
        currentCell = { context()?.let { LocationFilter.currentCell(it) } }
        val maxAgeMs = (properties.getProperty("locationMaxAgeSeconds")?.toLongOrNull() ?: 300L) * 1000L
        currentPosition = { context()?.let { LocationFilter.currentPosition(it, maxAgeMs) } }
        civicAddressOf = { position -> context()?.let { CivicLookup.Resolver(it).addressOf(position) } }
    }

    /** The apiRoot of the Edge Configuration Server; null or empty means that there is none */
    var ecsApiRoot: String? = null

    /** The identifier of the EEC (the Media Session Handler); the one that the servers know it by */
    var eecId: String = UUID.randomUUID().toString()

    /** What the platform tells about the network of the UE, for the application flows of the eligibility criteria; null when it tells nothing */
    var flows: () -> FlowEndpoints? = { null }
    var currentCell: (() -> UeCell?)? = null
    var currentPosition: (() -> UePosition?)? = null
    var civicAddressOf: ((UePosition?) -> UeCivic?)? = null
    var now: () -> OffsetDateTime = { OffsetDateTime.now() }

    /** Whether the application of the client asked for edge resources; the criteria of a configuration with appRequest ask for it */
    var applicationRequested: (Int) -> Boolean = { false }

    /** Where the calls run that must not block the caller (the removal of a registration at the end of a media delivery session) */
    var background: (Runnable) -> Unit = { task -> worker.execute(task) }

    private val worker = Executors.newSingleThreadExecutor { task -> Thread(task, "EdgeController").also { it.isDaemon = true } }
    private val selections = ConcurrentHashMap<Int, EdgeSelection>()

    fun selectionOf(clientId: Int): EdgeSelection? = selections[clientId]

    /** The registration of the client and its selection end when its media delivery session ends or is replaced */
    fun resetClientSession(clientId: Int) {
        val earlier = selections.remove(clientId) ?: return
        release(earlier.eesApiRoot, earlier.registration)
    }

    fun reset() {
        for (clientId in selections.keys.toList()) resetClientSession(clientId)
    }

    /**
     * Steps 11 to 15, 22 and 23 for the media delivery session of the client; null when the session is not eligible, when there is nothing to
     * ask or when no EAS instance was found. Blocks on the network, so it belongs on a background thread.
     */
    fun discover(clientId: Int, serviceAccessInformation: ServiceAccessInformation, mediaEntryPointUrl: String): EdgeSelection? {
        resetClientSession(clientId)
        val configuration = serviceAccessInformation.clientEdgeResourcesConfiguration ?: return null
        val criteria = configuration.eligibilityCriteria
        val position = currentPosition?.invoke()
        val civic = if (criteria?.ueLocations.orEmpty().any { !it.civicAddresses.isNullOrEmpty() }) civicAddressOf?.invoke(position) else null
        val endpoints = flows() ?: NoFlowEndpoints
        if (!EdgeEligibility.isEligible(criteria, mediaEntryPointUrl, endpoints, now(), currentCell?.invoke(), position, civic, applicationRequested(clientId))) {
            Log.d(TAG, "The media delivery session is not eligible for requesting edge resources")
            return null
        }
        val ecs = ecsApiRoot?.takeIf { it.isNotBlank() }
        if (ecs == null) {
            Log.w(TAG, "The session is eligible for edge resources but no Edge Configuration Server is configured")
            return null
        }
        val eec = EdgeEnablerClient(httpClient, eecId)
        try {
            for (ees in eec.requestServiceProvisioning(ecs)) {
                val root = ees.endPt?.apiRoot() ?: continue
                val selection = discoverAt(eec, root, ees.eecRegConf, configuration.easDiscoveryTemplate) ?: continue
                selections[clientId] = selection
                return selection
            }
        } catch (e: Exception) {
            Log.w(TAG, "The Edge Configuration Server gave no Edge Enabler Server: " + e.message)
        }
        return null
    }

    private fun discoverAt(eec: EdgeEnablerClient, eesApiRoot: String, registrationConfigured: Boolean, template: com.fivegmag.a5gmscommonlibrary.models.EasDiscoveryTemplate): EdgeSelection? {
        var registration: EecRegistration? = null
        try {
            if (registrationConfigured) registration = eec.register(eesApiRoot)
            val found = try {
                eec.discover(eesApiRoot, template)
            } catch (e: EdgeProtocolException) {
                // the Edge Enabler Server wants the EEC registered before it answers (the cause REGISTRATION_REQUIRED of TS 24.558)
                if (e.status != 403 || e.problemCause != "REGISTRATION_REQUIRED" || registration != null) throw e
                registration = eec.register(eesApiRoot)
                eec.discover(eesApiRoot, template)
            }
            val chosen = found.firstOrNull { it.endPt?.apiRoot() != null }
            if (chosen == null) {
                release(eesApiRoot, registration, eec)
                return null
            }
            return EdgeSelection(chosen, found, eesApiRoot, registration)
        } catch (e: Exception) {
            Log.w(TAG, "The Edge Enabler Server $eesApiRoot gave no EAS instance: " + e.message)
            release(eesApiRoot, registration, eec)
            return null
        }
    }

    private fun release(eesApiRoot: String, registration: EecRegistration?, eec: EdgeEnablerClient = EdgeEnablerClient(httpClient, eecId)) {
        if (registration == null) return
        background(Runnable {
            try {
                eec.deregister(registration.url)
            } catch (e: Exception) {
                Log.w(TAG, "The registration of the EEC at $eesApiRoot was not removed: " + e.message)
            }
        })
    }

    private object NoFlowEndpoints : FlowEndpoints {
        override fun ueIpv4Address(): String? = null
        override fun resolve(domainName: String): List<String> = emptyList()
    }
}
