package com.fivegmag.a5gmsmediasessionhandler.modem

import android.util.Log
import com.fivegmag.a5gmscommonlibrary.models.ClientMetricsReportingConfiguration
import com.fivegmag.a5gmsmediasessionhandler.controller.SliceId
import com.fivegmag.a5gmsmediasessionhandler.controller.SliceScope
import com.fivegmag.a5gmsmediasessionhandler.controller.matchesUrlFilters
import kotlin.random.Random

/**
 * The RAN-based metrics reporting of the Media Session Handler (TS 26.501 V19.4.0 clause 5.5.2, TS 26.510 V19.2.0 clause 5.6.3): the metrics are
 * configured by the OAM through the RAN, independent of the 5GMS functions. The configuration that the modem delivers is stored and used for all
 * subsequent media delivery sessions; when a session starts, [configurationsFor] determines whether metrics of the session are reported and gives the
 * configurations that apply, and [forward] hands a report to the modem.
 *
 * The determination of a configuration is made once at the start of the session, from (TS 26.501 clause 5.5.2 step 8a, TS 26.247 V19.1.0 clause L.2):
 *  - the communication service type, against the way the session is delivered now (unicast, MBS multicast and/or MBS broadcast);
 *  - the slice scope, against the slice of the active PDU sessions as the modem tells it (a scope that the modem cannot confirm does not apply);
 *  - the sample percentage, with the draw of the clause (a number between 0 and 100 that has to be smaller than or equal to it);
 *  - the streaming source filter, against the URL of the Media Entry Point.
 * The configuration that is handed on has none of the four left to apply again.
 *
 * Implementation choices (the specification is silent): the communication service type is determined at the start of the session only; a session that
 * is delivered over MBS counts as both multicast and broadcast unless the MBS Client says which (see MbsController); a sample percentage of 0 reports for
 * nobody; of the slices of the active PDU sessions the first one within the scope is the running slice that the report names; the identifier of a
 * configuration is "ran-nr-<meas_config_app_layer_id>" (NR) or "ran-lte" (UMTS and LTE, which have one configuration); a notice for a service other
 * than streaming (1) or VR (3) is ignored; a Recording Session Indication of the end of a session is sent only when the network asked for it
 * (<transmission_of_session_start-end>), the one of the start always (NR).
 */
class RanMetricsController(
    private val modem: ModemInterface = ModemInterface(),
    private val draw: () -> Double = { Random.nextDouble(0.0, 100.0) },
    var rrcSegmentation: Boolean = false,
    private val sessionIdSource: () -> Int = { Random.nextInt(0x10000) }
) {
    companion object {
        const val TAG = "5GMS-RanMetricsController"
        const val ID_PREFIX = "ran-"
        private const val SERVICE_TYPE_VR = 3

        fun isRan(configurationId: String?): Boolean = configurationId?.startsWith(ID_PREFIX) == true
    }

    private class Stored(val id: String, val notice: ConfigurationNotice, val configuration: QmcConfiguration)

    // the state of the media delivery session of a client: the recordingSessionId of its reports and the running slice named by each configuration
    private class SessionState(val recordingSessionId: String, val slices: HashMap<String, SliceId?> = HashMap())

    private val lock = Any()
    private val stored = LinkedHashMap<String, Stored>()
    private val sessions = HashMap<Int, SessionState>()

    /** Called with the identifier of a configuration that the RAN released, so that the reporting of the sessions that use it ends and their collected data is discarded */
    var onReleased: ((String) -> Unit)? = null

    /** Switches the notices of the modem on; false when the modem accepted none of them (then there is no RAN-based reporting) */
    fun start(): Boolean {
        modem.onConfiguration = { onNotice(it) }
        val accepted = modem.start().isNotEmpty()
        if (!accepted) modem.onConfiguration = null
        return accepted
    }

    fun stop() {
        modem.stop()
        modem.onConfiguration = null
    }

    fun reset() {
        synchronized(lock) {
            stored.clear()
            sessions.clear()
        }
    }

    private fun idOf(notice: ConfigurationNotice): String? =
        if (notice.access == Access.NR) notice.measConfigId?.let { "${ID_PREFIX}nr-$it" } else "${ID_PREFIX}lte"

    private fun onNotice(notice: ConfigurationNotice) {
        if (notice.ranVisibleReleaseOnly) return
        // 1 is QoE measurement collection for streaming services, 3 the one for VR services, 2 the one for MTSI services (TS 27.007 V19.6.0 clause 8.84)
        if (notice.serviceType != null && notice.serviceType != AtCommands.SERVICE_TYPE_STREAMING && notice.serviceType != SERVICE_TYPE_VR) return
        if (notice.stop) {
            val released = synchronized(lock) {
                val keys = if (notice.access == Access.NR && notice.measConfigId == null) stored.values.filter { it.notice.access == Access.NR }.map { it.id } else listOfNotNull(idOf(notice))
                keys.filter { stored.remove(it) != null }
            }
            released.forEach { onReleased?.invoke(it) }
            return
        }
        val id = idOf(notice) ?: return
        val configuration = notice.container?.let { QmcConfiguration.parseContainer(it, notice.access) }
        if (configuration == null) {
            Log.w(TAG, "The configuration $id cannot be read, it is not stored")
            return
        }
        synchronized(lock) { stored[id] = Stored(id, notice, configuration) }
    }

    /** The configuration of the metrics collection job of a stored configuration: a document of clause L.2 that has the metrics attribute only */
    fun jobConfigurationOf(configurationId: String): String? = synchronized(lock) { stored[configurationId]?.configuration?.jobConfigurationXml() }

    /**
     * The media delivery session of [clientId] starts, delivered over [serviceTypes] (the values of communicationServiceType) for the Media Entry Point
     * [mediaEntryPointUrl]: the stored configurations whose metrics are to be collected and reported for it, in the form of the metrics reporting
     * configurations of a session
     */
    fun configurationsFor(clientId: Int, serviceTypes: Set<String>, mediaEntryPointUrl: String?): List<ClientMetricsReportingConfiguration> {
        val snapshot = synchronized(lock) { stored.values.toList() }
        if (snapshot.isEmpty()) {
            synchronized(lock) { sessions.remove(clientId) }
            return emptyList()
        }
        val state = SessionState(QmcReport.recordingSessionIdOf(sessionIdSource()))
        val running = if (snapshot.any { !it.configuration.sliceScope.isNullOrEmpty() }) modem.activeSlices() else null
        val result = ArrayList<ClientMetricsReportingConfiguration>()
        for (entry in snapshot) {
            val configuration = entry.configuration
            val type = configuration.communicationServiceType
            if (type != null && type !in serviceTypes) continue
            val scope = configuration.sliceScopeSnssais()
            var slice: SliceId? = null
            if (!scope.isNullOrEmpty()) {
                slice = running?.firstOrNull { SliceScope.applies(scope, listOf(it)) } ?: continue
            }
            if (!matchesUrlFilters(configuration.streamingSourceFilters, mediaEntryPointUrl)) continue
            val percentage = configuration.samplePercentage
            if (percentage != null && (percentage <= 0.0 || draw() > percentage)) continue
            state.slices[entry.id] = slice
            result.add(configuration.toClientConfiguration(entry.id).copy(samplePercentage = null, sliceScope = null, urlFilters = null))
        }
        synchronized(lock) { sessions[clientId] = state }
        return result
    }

    /** The media delivery session of the client has ended */
    fun clientGone(clientId: Int) {
        synchronized(lock) { sessions.remove(clientId) }
    }

    /** The Recording Session Indication of the start of a session (NR); it carries no report */
    fun sessionStarted(clientId: Int, configurationId: String) {
        val entry = synchronized(lock) { stored[configurationId] } ?: return
        if (entry.notice.access == Access.NR) entry.notice.measConfigId?.let { modem.sessionIndication(it, true) }
    }

    /** The indication of the end of a session, when the network asked for the start and the end of sessions to be transmitted */
    fun sessionEnded(clientId: Int, configurationId: String) {
        val entry = synchronized(lock) { stored[configurationId] } ?: return
        if (entry.notice.access == Access.NR && entry.notice.transmissionOfSessionStartEnd == true) entry.notice.measConfigId?.let { modem.sessionIndication(it, false) }
    }

    /**
     * Forwards the report of [configurationId] to the modem (TS 26.510 clause 5.6.3: "should forward these to the UE modem"): the report is completed, packed
     * in the container and sent with +CAPPLEVMR or +CAPPLEVMRNR. False when the configuration is gone, the container would be too large or the modem refused.
     */
    fun forward(clientId: Int, configurationId: String, report: String): Boolean {
        val entry = synchronized(lock) { stored[configurationId] } ?: return false
        val state = synchronized(lock) { sessions[clientId] }
        val completed = QmcReport.complete(
            report, entry.configuration.qoeReferenceId, state?.recordingSessionId ?: QmcReport.recordingSessionIdOf(sessionIdSource()), state?.slices?.get(configurationId)
        )
        val container = QmcReport.container(completed, entry.notice.access, rrcSegmentation)
        if (container == null) {
            Log.w(TAG, "The report of $configurationId is larger than the largest container, it is not sent")
            return false
        }
        return modem.sendReport(entry.notice.access, entry.notice.serviceType ?: AtCommands.SERVICE_TYPE_STREAMING, entry.notice.measConfigId, container)
    }
}
