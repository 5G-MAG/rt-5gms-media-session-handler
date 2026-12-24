package com.fivegmag.a5gmsmediasessionhandler.controller

import android.util.Log
import com.fivegmag.a5gmscommonlibrary.models.StreamingAccess
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.Timer
import java.util.TimerTask
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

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
 * The manifest (clause 4.13 of TS 26.512: "If the 5GMSd service is currently available as an MBMS User Service, the 5GMSd Client forwards the manifest
 * request to the MBMS Client; otherwise, it forwards the request to the 5GMSd AS via reference point M4d."; step 12 of clause 5.10.2 of TS 26.501: the
 * Media Session Handler provides the MPD URL to the Media Player): [manifestOf] gives the URL that the MBMS Client exposes for the service once it is
 * ACTIVE, or null when the request is to go to the 5GMSd AS. It is asked once, when the session starts; the clause leaves the handling of a change
 * during the session to the implementation (its NOTE), and a session that has started keeps its Media Entry Point.
 *
 * Metrics (clause 5.10.4 of TS 26.501, steps 8, 13 and 16, and clause 6.3.3.14 of TS 26.347): once the MBMS Client has the service ACTIVE the Media
 * Session Handler configures it for metrics collection with metricsCollection(), the parameters being the metrics of the client metrics reporting
 * configurations in force; it retrieves the reports by polling the endpoint that the MBMS Client answers with and stops the collection (after a last
 * retrieval) before it stops the service. What the Media Session Handler does with a report is [onReport]: no clause gives the format of a report of
 * the MBMS Client or says how it is submitted to the 5GMSd AF.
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

    /** Fetches the body of a metrics report from the endpoint of the MBMS Client (an HTTP GET; null when there is none); replaced by the tests */
    var reportFetcher: (String) -> String? = ::fetchOverHttp

    /** Receives a metrics report of the MBMS Client that is not empty (clause 6.3.3.14.4: an empty report means that no metrics were collected) */
    var onReport: (Int, String) -> Unit = { clientId, report -> Log.d(TAG, "A metrics report of ${report.length} characters from the MBMS Client for client $clientId") }

    /** How long a retrieval of a report is waited for, in milliseconds (no clause gives one); the retrieval runs on a thread of its own so that it never blocks the caller on the network */
    var fetchTimeoutMillis = 3000L

    /** How long the start of the service is waited for when the session starts, in milliseconds (no clause gives one); the MBMS Client answers asynchronously */
    var startTimeoutMillis = 5000L

    private val httpClient by lazy { OkHttpClient() }

    private fun fetchOverHttp(url: String): String? =
        httpClient.newCall(Request.Builder().url(url).build()).execute().use { if (it.isSuccessful) it.body?.string() else null }

    /** What the Media Session Handler has the MBMS Client collect for a client: the parameters of clause 6.3.3.14.2 and how often the reports are polled */
    private data class Wanted(val parameters: List<String>, val intervalSeconds: Long?)

    private inner class Binding(val clientId: Int, val locator: String) : MbmsStreamingClient.Callback {
        val appId = "msh-" + UUID.randomUUID()
        @Volatile var registered = false
        @Volatile var serviceId: String? = null
        @Volatile var ended = false
        @Volatile var active = false

        /** The (media type, manifest URL) of the formats of the service that is started */
        @Volatile var manifests: List<Pair<String, String>> = emptyList()

        /** Counts down when it is known whether the service runs on the MBMS Client: it started, failed, was not accepted or the binding ended */
        val settled = CountDownLatch(1)

        /** What the MBMS Client has been configured with by metricsCollection(true); null when it collects nothing */
        @Volatile var collecting: Wanted? = null
        @Volatile var endpoint: String? = null
        var pollTimer: Timer? = null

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
            manifests = service.formats
            client().startStreamingService(service.serviceId)
        }

        override fun streamingServiceListUpdate() {}

        override fun serviceStarted(serviceId: String) {
            Log.d(TAG, "The MBMS Client started the MBMS User Service $serviceId")
            if (ended) return
            active = true
            settled.countDown()
            applyMetrics(this)
        }

        override fun streamingServiceError(serviceId: String, message: String) {
            Log.w(TAG, "The MBMS Client failed on the MBMS User Service $serviceId: $message")
            if (!active) settled.countDown()
        }
    }

    private val lock = Any()
    private var binding: Binding? = null
    private val wanted = HashMap<Int, Wanted>()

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

    /**
     * The metrics that the MBMS Client is to collect for the media delivery session of the client: the [parameters] of the client metrics reporting
     * configurations in force (none: nothing is collected) and, as [intervalSeconds], the shortest reportingInterval of them (null: the reports are
     * retrieved only when collection stops). The MBMS Client is configured when it has the service ACTIVE (clause 6.3.3.14.3) and again when this changes.
     */
    fun metrics(clientId: Int, parameters: List<String>, intervalSeconds: Long?) {
        val current = synchronized(lock) {
            if (parameters.isEmpty()) wanted.remove(clientId) else wanted[clientId] = Wanted(parameters, intervalSeconds)
            binding?.takeIf { it.clientId == clientId }
        } ?: return
        applyMetrics(current)
    }

    /**
     * The URL of the manifest that the MBMS Client hosts for the service of the client, for the media type [contentType] of the Media Entry Point (null:
     * the first format), when the service is an MBMS User Service that the MBMS Client has ACTIVE; null when the manifest request is to go to the 5GMSd AS
     * over M4d: no announcement, no MBMS Client, a service that failed or did not become active within [startTimeoutMillis], or no format of that type.
     */
    fun manifestOf(clientId: Int, contentType: String?): String? {
        val current = synchronized(lock) { binding?.takeIf { it.clientId == clientId } } ?: return null
        if (!current.settled.await(startTimeoutMillis, TimeUnit.MILLISECONDS)) return null
        if (!current.active || current.ended) return null
        val formats = current.manifests.filter { it.second.isNotBlank() }
        val wanted = contentType?.let { mediaTypeOf(it) }
        return (if (wanted == null) formats.firstOrNull() else formats.firstOrNull { mediaTypeOf(it.first) == wanted })?.second
    }

    /** The media type without parameters, with the two names of HLS (RFC 8216 has application/vnd.apple.mpegurl, application/x-mpegURL is in use) as one */
    private fun mediaTypeOf(value: String): String {
        val type = value.substringBefore(';').trim().lowercase()
        return if (type == "application/x-mpegurl") "application/vnd.apple.mpegurl" else type
    }

    /** One poll of the endpoint of the MBMS Client for the client: a report that is not empty goes to [onReport] */
    fun retrieveReport(clientId: Int) {
        val current = synchronized(lock) { binding?.takeIf { it.clientId == clientId } } ?: return
        retrieveReport(current)
    }

    private fun retrieveReport(current: Binding) {
        if (current.collecting == null) return
        val url = current.endpoint ?: return
        val body = fetch(url)?.takeIf { it.isNotBlank() } ?: return
        onReport(current.clientId, body)
    }

    private fun fetch(url: String): String? {
        val result = AtomicReference<String?>()
        val thread = Thread {
            try {
                result.set(reportFetcher(url))
            } catch (e: Exception) {
                Log.w(TAG, "The metrics report of the MBMS Client cannot be retrieved: " + e.message)
            }
        }
        thread.isDaemon = true
        thread.start()
        thread.join(fetchTimeoutMillis)
        return result.get()
    }

    private fun applyMetrics(current: Binding) {
        if (!current.active || current.ended) return
        val want = synchronized(lock) { wanted[current.clientId] }
        if (want == null) {
            stopMetrics(current)
            return
        }
        val before = current.collecting
        if (before == want) return
        if (before?.parameters != want.parameters) {
            try {
                val endpoint = client().metricsCollection(true, want.parameters)
                current.endpoint = endpoint ?: current.endpoint
            } catch (e: Exception) {
                Log.w(TAG, "The MBMS Client cannot be configured for metrics: " + e.message)
                return
            }
        }
        current.collecting = want
        current.pollTimer?.cancel()
        current.pollTimer = null
        val seconds = want.intervalSeconds?.takeIf { it > 0 } ?: return
        val timer = Timer(true)
        timer.schedule(object : TimerTask() {
            override fun run() {
                if (!current.ended) retrieveReport(current)
            }
        }, seconds * 1000, seconds * 1000)
        current.pollTimer = timer
    }

    /** Step 16 of clause 5.10.4 of TS 26.501: the last report is retrieved (the endpoint reports what was collected since the last poll), then collection stops */
    private fun stopMetrics(current: Binding) {
        if (current.collecting == null) return
        current.pollTimer?.cancel()
        current.pollTimer = null
        try {
            retrieveReport(current)
            client().metricsCollection(false, emptyList())
        } catch (e: Exception) {
            Log.w(TAG, "The MBMS Client was not stopped from collecting metrics: " + e.message)
        }
        current.collecting = null
        current.endpoint = null
    }

    /** The media delivery session of the client ends */
    fun resetClientSession(clientId: Int) {
        val current = synchronized(lock) {
            wanted.remove(clientId)
            binding?.takeIf { it.clientId == clientId }
        } ?: return
        release(current)
    }

    fun reset() {
        val current = synchronized(lock) {
            wanted.clear()
            binding
        } ?: return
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
        current.settled.countDown()
        stopMetrics(current)
        try {
            current.serviceId?.let { client().stopStreamingService(it) }
            if (current.registered) client().deregisterStreamingApp()
        } catch (e: Exception) {
            Log.w(TAG, "The MBMS Client was not released: " + e.message)
        }
    }
}
