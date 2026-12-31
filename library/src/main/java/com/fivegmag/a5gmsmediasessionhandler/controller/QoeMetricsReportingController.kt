package com.fivegmag.a5gmsmediasessionhandler.controller

import com.fivegmag.a5gmsmediasessionhandler.network.citingSession
import android.os.Bundle
import android.os.Message
import android.util.Log
import com.fivegmag.a5gmscommonlibrary.helpers.CmcdSchemes
import com.fivegmag.a5gmscommonlibrary.helpers.ContentTypes
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerBundleKeys
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerEvents
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerMessageTypes
import com.fivegmag.a5gmscommonlibrary.models.ClientMetricsReportingConfiguration
import com.fivegmag.a5gmscommonlibrary.models.ServiceAccessInformation
import com.fivegmag.a5gmscommonlibrary.qoeMetricsReporting.QoeMetricsRequest
import com.fivegmag.a5gmscommonlibrary.qoeMetricsReporting.QoeMetricsResponse
import com.fivegmag.a5gmsmediasessionhandler.eventbus.ServiceAccessInformationUpdatedEvent
import com.fivegmag.a5gmsmediasessionhandler.models.ClientSessionData
import com.fivegmag.a5gmsmediasessionhandler.models.bearer
import com.fivegmag.a5gmsmediasessionhandler.models.QoeMetricsReportingSessionDataEntry
import com.fivegmag.a5gmsmediasessionhandler.modem.RanMetricsController
import com.fivegmag.a5gmsmediasessionhandler.network.IMetricsReportingApi
import com.fivegmag.a5gmsmediasessionhandler.service.OutgoingMessageHandler
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.RequestBody
import org.greenrobot.eventbus.Subscribe
import org.greenrobot.eventbus.ThreadMode
import retrofit2.Call
import retrofit2.Response
import retrofit2.Retrofit
import java.util.Timer
import java.util.TimerTask
import kotlin.collections.ArrayList

class QoeMetricsReportingController(
    clientsSessionData: HashMap<Int, ClientSessionData>,
    private val retrofitBuilder: Retrofit.Builder,
    override val outgoingMessageHandler: OutgoingMessageHandler
) :
    ReportingController(clientsSessionData) {

    companion object {
        const val TAG = "5GMS-QoeMetricsReportingController"
    }

    private fun appliesTo(clientId: Int, configuration: ClientMetricsReportingConfiguration, mediaEntryPointUrl: String?): Boolean =
        matchesUrlFilters(configuration.urlFilters, mediaEntryPointUrl) &&
                SliceScope.applies(configuration.sliceScope, clientsSessionData[clientId]?.availableSlices)

    /**
     * The RAN-based metrics reporting (TS 26.510 V19.2.0 clause 5.6.3), set by the owner. The configurations that it gives a session have no reporting server:
     * their reports are forwarded to the UE modem and the timers, the windows and the jobs are those of any other configuration.
     */
    var ranMetrics: RanMetricsController? = null

    private fun isRan(configuration: ClientMetricsReportingConfiguration): Boolean = RanMetricsController.isRan(configuration.metricsReportingConfigurationId)

    /**
     * The media delivery session of the client starts: the configurations of the RAN that the decision of [RanMetricsController.configurationsFor] keeps
     * for it (its delivery over [serviceTypes], the Media Entry Point) are added to the configurations of the Service Access Information, and stay with the
     * session when the Service Access Information is updated.
     */
    fun addRanConfigurations(clientId: Int, serviceAccessInformation: ServiceAccessInformation, serviceTypes: Set<String>, mediaEntryPointUrl: String?) {
        val ran = ranMetrics ?: return
        val session = clientsSessionData[clientId]
        val configurations = ran.configurationsFor(clientId, serviceTypes, mediaEntryPointUrl)
        if (configurations.isEmpty()) {
            session?.ranMetricsConfigurations = null
            return
        }
        session?.ranMetricsConfigurations = ArrayList(configurations)
        serviceAccessInformation.clientMetricsReportingConfigurations =
            ArrayList((serviceAccessInformation.clientMetricsReportingConfigurations ?: ArrayList()) + configurations)
    }

    /**
     * The RAN released the configuration [configurationId] (TS 26.247 V19.1.0 clause L.1: "Then the DASH client shall stop collecting quality metrics and
     * discard any already collected information"): in every session that uses it the reporting ends, its collection job is destroyed and nothing more is sent.
     */
    fun ranConfigurationReleased(configurationId: String) {
        for ((clientId, session) in clientsSessionData) {
            session.ranMetricsConfigurations?.removeAll { it.metricsReportingConfigurationId == configurationId }
            session.serviceAccessInformationSessionData.serviceAccessInformation?.clientMetricsReportingConfigurations
                ?.removeAll { it.metricsReportingConfigurationId == configurationId }
            val entry = session.qoeMetricsReportingSessionData.remove(configurationId) ?: continue
            cancelSingleReportingTimer(entry)
            resetSingleQoeMetricsReportingSession(entry)
            val bundle = Bundle()
            bundle.putString(SessionHandlerBundleKeys.METRICS_REPORTING_CONFIGURATION_ID, configurationId)
            outgoingMessageHandler.sendMessage(SessionHandlerMessageTypes.DESTROY_METRICS_COLLECTION_JOB, bundle, session.messenger)
        }
    }

    /** Called when an update of the Service Access Information changes the client metrics reporting configurations: the client and the updated Service Access Information */
    var onMetricsConfigurationsChanged: ((Int, ServiceAccessInformation?) -> Unit)? = null

    /**
     * What the MBMS Client collects for the session (clause 5.10.4 of TS 26.501, step 8): the metrics of the configurations in force, without
     * repeats and in the order of the configurations, and the shortest reporting interval of them in seconds (null when none has one). The
     * configurations of the CMCD schemes are left out: they are for the requests of the Media Player.
     */
    fun metricsForMbmsClient(clientId: Int, serviceAccessInformation: ServiceAccessInformation?, mediaEntryPointUrl: String?): Pair<List<String>, Long?> {
        val requests = getQoeMetricsRequests(clientId, serviceAccessInformation, mediaEntryPointUrl).filter { !CmcdSchemes.KEYS.containsKey(it.scheme) }
        return Pair(
            requests.flatMap { it.metrics.orEmpty() }.distinct(),
            requests.mapNotNull { it.reportingInterval }.filter { it > 0 }.minOrNull()
        )
    }

    /** Gives a Retrofit builder whose connections use the network of a Data Network (set by the owner of the HTTP client) */
    var retrofitBuilderForNetwork: ((android.net.Network) -> Retrofit.Builder)? = null

    /** The cell of the UE (set by the owner); the locationFilter of a configuration is checked against it */
    var currentCell: (() -> UeCell?)? = null

    /** The position of the UE (set by the owner) for the geographic areas of a locationFilter */
    var currentPosition: (() -> UePosition?)? = null

    /** The civic address of a position (set by the owner) for the civic addresses of a locationFilter */
    var civicAddressOf: ((UePosition?) -> UeCivic?)? = null

    private fun located(configuration: ClientMetricsReportingConfiguration): Boolean {
        if (configuration.locationFilter.isNullOrEmpty()) return true
        val position = currentPosition?.invoke()
        val civic = if (configuration.locationFilter!!.any { !it.civicAddresses.isNullOrEmpty() }) civicAddressOf?.invoke(position) else null
        return LocationFilter.isLocated(configuration.locationFilter, currentCell?.invoke(), position, civic)
    }

    /**
     * How often, in milliseconds, the Media Session Handler checks whether the UE is inside the locationFilter of a configuration (the name is
     * that of the property in the configuration file of the Media Session Handler; the check holds for every scheme)
     */
    var cmcdLocationCheckMs = 5000L
    private val cmcdLocationTimers = java.util.concurrent.ConcurrentHashMap<Int, Timer>()

    /**
     * The Media Stream Handler collects the metrics (CMCD keys, QM10 and VR metrics), so the locationFilter of a configuration is checked here and the
     * Media Stream Handler is told whenever the answer changes, and once at the start (TS 26.510 V19.2.0 clause 8.11.3.1: "When present a Media
     * Client shall collect the metrics only when it is located in these locations and shall report them according to the other properties of the
     * enclosing resource."). The message keeps the name of the CMCD case, for which it was made.
     */
    fun startCmcdLocationUpdates(clientId: Int, serviceAccessInformation: ServiceAccessInformation?, mediaEntryPointUrl: String?) {
        stopCmcdLocationUpdates(clientId)
        val configurations = serviceAccessInformation?.clientMetricsReportingConfigurations?.filter {
            !it.locationFilter.isNullOrEmpty() && appliesTo(clientId, it, mediaEntryPointUrl)
        }
        if (configurations.isNullOrEmpty()) return
        val last = HashMap<String, Boolean>()
        val timer = Timer(true)
        timer.schedule(object : TimerTask() {
            override fun run() {
                val messenger = clientsSessionData[clientId]?.messenger ?: return
                for (configuration in configurations) {
                    val located = located(configuration)
                    if (last[configuration.metricsReportingConfigurationId] == located) continue
                    last[configuration.metricsReportingConfigurationId] = located
                    Log.d(TAG, "The UE is ${if (located) "inside" else "outside"} the locationFilter of configuration [${configuration.metricsReportingConfigurationId}], cell ${currentCell?.invoke()}")
                    val bundle = Bundle()
                    bundle.putString(SessionHandlerBundleKeys.METRICS_REPORTING_CONFIGURATION_ID, configuration.metricsReportingConfigurationId)
                    bundle.putBoolean(SessionHandlerBundleKeys.LOCATED, located)
                    outgoingMessageHandler.sendMessage(SessionHandlerMessageTypes.CMCD_LOCATION_UPDATE, bundle, messenger)
                }
            }
        }, 0L, cmcdLocationCheckMs)
        cmcdLocationTimers[clientId] = timer
    }

    fun stopCmcdLocationUpdates(clientId: Int) {
        cmcdLocationTimers.remove(clientId)?.cancel()
    }

    private fun nowMs(): Long = System.nanoTime() / 1_000_000L

    /**
     * A CMCD scheme (TS 26.512 V19.3.0 table 7.8.1-1) reports in-band at M4d, not in M5 reports: the Media Session Handler arms no reporting timer,
     * asks the Media Player for no report and uses no reporting endpoint for it. reportingInterval, samplingPeriod, the thresholds and dataNetworkName
     * belong to M5 reports and are not applied.
     */
    private fun isCmcd(configuration: ClientMetricsReportingConfiguration): Boolean = CmcdSchemes.KEYS.containsKey(configuration.scheme)

    private fun windowOf(configuration: ClientMetricsReportingConfiguration) =
        ReportingWindow(configuration.reportingStartOffset, configuration.reportingDuration)

    fun initializeReporting(
        clientId: Int,
        serviceAccessInformation: ServiceAccessInformation,
        mediaEntryPointUrl: String?
    ) {
        if (serviceAccessInformation.clientMetricsReportingConfigurations != null && serviceAccessInformation.clientMetricsReportingConfigurations!!.size > 0) {
            for (clientMetricsReportingConfiguration in serviceAccessInformation.clientMetricsReportingConfigurations!!.filter { appliesTo(clientId, it, mediaEntryPointUrl) })
                clientsSessionData[clientId]?.qoeMetricsReportingSessionData?.getOrPut(
                    clientMetricsReportingConfiguration.metricsReportingConfigurationId
                ) { QoeMetricsReportingSessionDataEntry() }
        }
    }

    fun getQoeMetricsRequests(clientId: Int, serviceAccessInformation: ServiceAccessInformation?, mediaEntryPointUrl: String?): ArrayList<QoeMetricsRequest> {
        if (serviceAccessInformation?.clientMetricsReportingConfigurations != null) {
            return getQoeMetricsRequestsByClientMetricsReportingConfigurations(
                ArrayList(serviceAccessInformation.clientMetricsReportingConfigurations!!.filter {
                    appliesTo(clientId, it, mediaEntryPointUrl) && selectedByTheDraw(clientId, it)
                }),
                serviceAccessInformation.locationReporting
            )
        }

        return ArrayList()
    }

    /**
     * The draw of samplePercentage is made before the playback request is built, because the Media Player is asked to create a metrics collection job
     * only for a configuration that the draw selects (clause 4.9.2 of TS 26.512: "If metrics are reported for the session, the Media Session
     * Handler shall request the Media Player to create a metrics collection job"). The draw is kept in the session data and is not repeated when the
     * session becomes READY.
     */
    private fun selectedByTheDraw(clientId: Int, configuration: ClientMetricsReportingConfiguration): Boolean {
        val session = clientsSessionData[clientId] ?: return true
        val entry = session.qoeMetricsReportingSessionData.getOrPut(configuration.metricsReportingConfigurationId) { QoeMetricsReportingSessionDataEntry() }
        if (!entry.drawn) {
            entry.selected = shouldReportAccordingToSamplePercentage(configuration.samplePercentage)
            entry.drawnFor = configuration
            entry.drawn = true
        }
        return entry.selected
    }

    private fun getQoeMetricsRequestsByClientMetricsReportingConfigurations(
        clientMetricsReportingConfigurations: ArrayList<ClientMetricsReportingConfiguration>,
        locationReporting: Boolean
    ): ArrayList<QoeMetricsRequest> {
        val qoeMetricsRequests: ArrayList<QoeMetricsRequest> = ArrayList()

        for (clientMetricsReportingConfiguration in clientMetricsReportingConfigurations) {
            val qoeMetricsRequest = QoeMetricsRequest(
                clientMetricsReportingConfiguration.scheme,
                clientMetricsReportingConfiguration.samplingPeriod,
                clientMetricsReportingConfiguration.reportingInterval,
                clientMetricsReportingConfiguration.metrics,
                clientMetricsReportingConfiguration.metricsReportingConfigurationId,
                clientMetricsReportingConfiguration.positiveCrossingThresholds,
                clientMetricsReportingConfiguration.negativeCrossingThresholds,
                clientMetricsReportingConfiguration.reportingStartOffset,
                clientMetricsReportingConfiguration.reportingDuration,
                !clientMetricsReportingConfiguration.locationFilter.isNullOrEmpty(),
                locationReporting,
            )
            qoeMetricsRequest.jobConfiguration = jobConfigurationOf(clientMetricsReportingConfiguration)
            qoeMetricsRequests.add(qoeMetricsRequest)
        }

        return qoeMetricsRequests
    }

    fun handleQoeMetricsReportMessage(msg: Message) {
        val bundle: Bundle = msg.data
        bundle.classLoader = QoeMetricsResponse::class.java.classLoader
        val playbackMetricsResponse: QoeMetricsResponse? =
            bundle.getParcelable("qoeMetricsResponse")
        val clientId = ClientKey.of(msg)

        if (clientsSessionData[clientId]?.serviceAccessInformationSessionData?.serviceAccessInformation?.clientMetricsReportingConfigurations == null
        ) {
            return
        }

        val clientSessionData = clientsSessionData[clientId] ?: return
        val metricsReportingConfigurationId =
            playbackMetricsResponse?.metricsReportingConfigurationId
        val clientMetricsReportingConfiguration =
            clientsSessionData[clientId]?.serviceAccessInformationSessionData?.serviceAccessInformation?.clientMetricsReportingConfigurations?.find { it.metricsReportingConfigurationId == metricsReportingConfigurationId }
                ?: return

        val qoeMetricsReportingSessionDataEntry =
            clientSessionData.qoeMetricsReportingSessionData[metricsReportingConfigurationId]
                ?: return

        // a client that was not selected by samplePercentage sends no report (TS 26.510 V19.2.0 clause 5.3.5.2)
        if (!qoeMetricsReportingSessionDataEntry.selected) {
            return
        }

        // metrics are collected and reported only where the locationFilter says (TS 26.510 V19.2.0 table 8.7.3.1-1)
        if (!located(clientMetricsReportingConfiguration)) {
            Log.d(TAG, "The UE is not in the locationFilter of [$metricsReportingConfigurationId], the report is not sent")
            qoeMetricsReportingSessionDataEntry.reportRequested = false
            return
        }

        // a report that was not requested comes from the end of the media delivery session: it is sent while the window of
        // reportingStartOffset and reportingDuration is open (clause 5.3.5.2 and table 8.7.3.1-1). Implementation choice, texts conflicting, see
        // CR-022 (open item O-22): clause 5.3.5.1 lists the end of the session as a trigger, table 8.11.3.1 (the property) says that the client
        // stops reporting after reportingDuration; the property is the more specific, so no report is sent once the window has ended.
        if (qoeMetricsReportingSessionDataEntry.reportRequested) {
            qoeMetricsReportingSessionDataEntry.reportRequested = false
        } else if (!windowOf(clientMetricsReportingConfiguration).contains(nowMs() - qoeMetricsReportingSessionDataEntry.sessionStartMs)) {
            Log.d(TAG, "Metrics report of [$metricsReportingConfigurationId] is outside the reporting window, not sent")
            return
        }

        // a restart after a report is not an end and a new start of metrics reporting; without a reportingInterval the report of the
        // end of the session is the only one and there is no timer. After the end of the media delivery session the timers stay disabled
        // (startSingleReportingTimer): the report of the end is submitted without them.
        val interval = clientMetricsReportingConfiguration.reportingInterval
        if (interval != null && interval > 0) {
            cancelSingleReportingTimer(qoeMetricsReportingSessionDataEntry)
            startSingleReportingTimer(clientId, null, clientMetricsReportingConfiguration)
        }

        postMetricsReport(clientId, clientMetricsReportingConfiguration, playbackMetricsResponse?.metricsString)
    }

    internal fun postMetricsReport(
        clientId: Int,
        clientMetricsReportingConfiguration: ClientMetricsReportingConfiguration,
        metricsString: String?,
        afterTokenRenewal: Boolean = false
    ) {
        val clientSessionData = clientsSessionData[clientId] ?: return
        val metricsReportingConfigurationId: String? = clientMetricsReportingConfiguration.metricsReportingConfigurationId
        val qoeMetricsReportingSessionDataEntry =
            clientSessionData.qoeMetricsReportingSessionData[metricsReportingConfigurationId] ?: return
        if (isRan(clientMetricsReportingConfiguration)) {
            // TS 26.510 V19.2.0 clause 5.6.3: the report is forwarded to the UE modem, which sends it to the RAN
            val provisioningSessionId = clientSessionData.serviceAccessInformationSessionData.serviceAccessInformation?.provisioningSessionId
            if (metricsString != null && ranMetrics?.forward(clientId, clientMetricsReportingConfiguration.metricsReportingConfigurationId, metricsString) == true) {
                qoeMetricsReportingSessionDataEntry.scheme = clientMetricsReportingConfiguration.scheme
                qoeMetricsReportingSessionDataEntry.lastReport = metricsString
                notifyClient(clientId, SessionHandlerEvents.MetricsReporting.NEW_METRICS_REPORT)
                clientSessionData.lastMetricsConfigurationId = metricsReportingConfigurationId
            } else {
                notifyError(clientId, provisioningSessionId, metricsReportingConfigurationId, qoeMetricsReportingSessionDataEntry, 0, "the UE modem did not take the report")
            }
            return
        }
        // clause 5.3.5.2: with several Media AF addresses, one is chosen at random for each submission
        if (clientMetricsReportingConfiguration.serverAddresses.size > 1) setReportingEndpoint(clientId, clientMetricsReportingConfiguration)
        val api = qoeMetricsReportingSessionDataEntry.api ?: return
        val mediaType = ContentTypes.QOE_REPORT_XML.toMediaTypeOrNull()
        val requestBody: RequestBody? = metricsString?.let { RequestBody.create(mediaType, it) }
        val provisioningSessionId =
            clientSessionData.serviceAccessInformationSessionData.serviceAccessInformation?.provisioningSessionId

        val call: Call<Void>? = if (metricsReportingConfigurationId?.startsWith(ManifestMetricsConfiguration.ID_PREFIX) == true) {
            // a manifest configuration: the report goes to the reporting server of the manifest, in the format that it asks for
            val gzip = clientSessionData.manifestGzip[metricsReportingConfigurationId] == true
            val server = qoeMetricsReportingSessionDataEntry.reportingSelectedServerAddress ?: return
            val body = if (gzip && metricsString != null) {
                val out = java.io.ByteArrayOutputStream()
                java.util.zip.GZIPOutputStream(out).use { it.write(metricsString.toByteArray(Charsets.UTF_8)) }
                RequestBody.create(mediaType, out.toByteArray())
            } else requestBody
            api.sendMetricsReportToServer(server, ContentTypes.QOE_REPORT_XML, if (gzip) "gzip" else null, body)
        } else {
            api.sendMetricsReport(
                provisioningSessionId,
                metricsReportingConfigurationId,
                bearer(clientSessionData.accessToken),
                requestBody
            )
        }

        // The answer belongs to the media delivery session that sent the report. When that session has ended and another one has begun, the
        // Media Session Handler no longer maintains the properties of the first one (clause 11.2.2.2 of TS 26.510): its answer is not credited to
        // the new session (last metrics configuration, new report event, error event) and does not send the report again under the identifier of the new one
        val sessionAtPost = clientSessionData.mediaDeliverySessionId
        fun ofAnotherSession() = clientsSessionData[clientId]?.mediaDeliverySessionId != sessionAtPost

        call?.enqueue(object : retrofit2.Callback<Void?> {
            override fun onResponse(call: Call<Void?>, response: Response<Void?>) {
                handleResponseCode(response, TAG)
                if (ofAnotherSession()) return
                if (response.isSuccessful) {
                    qoeMetricsReportingSessionDataEntry.scheme = clientMetricsReportingConfiguration.scheme
                    qoeMetricsReportingSessionDataEntry.lastReport = metricsString
                    notifyClient(clientId, SessionHandlerEvents.MetricsReporting.NEW_METRICS_REPORT)
                    clientSessionData.lastMetricsConfigurationId = metricsReportingConfigurationId
                } else if (!afterTokenRenewal && renewAndRetry(
                        clientId, response,
                        { postMetricsReport(clientId, clientMetricsReportingConfiguration, metricsString, true) },
                        { notifyError(clientId, provisioningSessionId, metricsReportingConfigurationId, qoeMetricsReportingSessionDataEntry, response.code(), response.message()) }
                    )
                ) {
                    // handled: sent again with a new token, or the error is notified when none could be obtained
                } else {
                    if (response.code() == 503 && metricsString != null) {
                        keepForLater(clientId, clientMetricsReportingConfiguration, qoeMetricsReportingSessionDataEntry, metricsString, response.headers()["Retry-After"])
                    }
                    notifyError(clientId, provisioningSessionId, metricsReportingConfigurationId, qoeMetricsReportingSessionDataEntry, response.code(), response.message())
                }
            }

            override fun onFailure(call: Call<Void?>, t: Throwable) {
                Log.d(TAG, "Error sending metrics report")
                if (ofAnotherSession()) return
                notifyError(clientId, provisioningSessionId, metricsReportingConfigurationId, qoeMetricsReportingSessionDataEntry, 0, t.message)
            }
        })
    }

    /** The Media AF is not available (503): the report is stored and sent again later (TS 26.510 V19.2.0 clause 5.3.5.2) */
    private fun keepForLater(
        clientId: Int,
        configuration: ClientMetricsReportingConfiguration,
        entry: QoeMetricsReportingSessionDataEntry,
        report: String,
        retryAfter: String?
    ) {
        val pending = entry.pending
        pending.limit = maxStoredReports
        pending.store(report)
        if (pending.retryTimer != null) return
        val timer = Timer()
        pending.retryTimer = timer
        timer.schedule(object : TimerTask() {
            override fun run() {
                pending.retryTimer = null
                pending.takeAll().forEach { postMetricsReport(clientId, configuration, it) }
            }
        }, PendingReports.retryDelaySeconds(retryAfter, retryDefaultSeconds) * 1000)
    }

    /** ERROR_METRICS_REPORTING (table 11.6.2-3); the HTTP response code is 0 when there was no response */
    private fun notifyError(
        clientId: Int,
        provisioningSessionId: String?,
        metricsReportingConfigurationId: String?,
        entry: QoeMetricsReportingSessionDataEntry,
        httpResponseCode: Int,
        message: String?
    ) {
        notifyClient(clientId, SessionHandlerEvents.Error.ERROR_METRICS_REPORTING) {
            putString(SessionHandlerBundleKeys.PROVISIONING_SESSION_ID, provisioningSessionId)
            putString(SessionHandlerBundleKeys.SERVER_ADDRESS, entry.reportingSelectedServerAddress)
            putString(SessionHandlerBundleKeys.METRICS_REPORTING_CONFIGURATION_ID, metricsReportingConfigurationId)
            putInt(SessionHandlerBundleKeys.HTTP_RESPONSE_CODE, httpResponseCode)
            putString(SessionHandlerBundleKeys.ERROR_MESSAGE, message)
        }
    }

    /** The status of table 11.6.2-1: lastMetricsReport with its identifiers, scheme and the report */
    fun handleGetMetricsReportingStatus(msg: Message) {
        val clientId = ClientKey.of(msg)
        val session = clientsSessionData[clientId]
        val reply = Bundle()
        reply.putString(SessionHandlerBundleKeys.MEDIA_DELIVERY_SESSION_IDENTIFIER, session?.mediaDeliverySessionId)
        val configurationId = session?.lastMetricsConfigurationId
        val entry = configurationId?.let { session.qoeMetricsReportingSessionData[it] }
        if (entry?.lastReport != null) {
            reply.putString(
                SessionHandlerBundleKeys.PROVISIONING_SESSION_ID,
                session.serviceAccessInformationSessionData.serviceAccessInformation?.provisioningSessionId
            )
            reply.putString(SessionHandlerBundleKeys.METRICS_REPORTING_CONFIGURATION_ID, configurationId)
            reply.putString(SessionHandlerBundleKeys.SCHEME, entry.scheme)
            reply.putString(SessionHandlerBundleKeys.METRICS_REPORT, entry.lastReport)
        }
        outgoingMessageHandler.sendMessage(
            SessionHandlerMessageTypes.GET_METRICS_REPORTING_STATUS_REPLY,
            reply,
            msg.replyTo ?: session?.messenger
        )
    }

    /**
     * A metric of a configuration crossed one of its thresholds: the report is requested at once, if the client reports for this
     * configuration, the window of reportingStartOffset and reportingDuration is open and the UE is where the locationFilter says
     * (TS 26.510 V19.2.0 clause 5.2.11.1).
     */
    fun handleMetricThresholdCrossed(msg: Message) {
        val clientId = ClientKey.of(msg)
        val bundle: Bundle = msg.data
        val configurationId = bundle.getString(SessionHandlerBundleKeys.METRICS_REPORTING_CONFIGURATION_ID) ?: return
        val configuration = clientsSessionData[clientId]?.serviceAccessInformationSessionData?.serviceAccessInformation
            ?.clientMetricsReportingConfigurations?.find { it.metricsReportingConfigurationId == configurationId } ?: return
        val entry = getQoeMetricsReportingSessionDataEntry(clientId, configurationId) ?: return
        if (!entry.selected || entry.api == null) return
        if (!windowOf(configuration).contains(nowMs() - entry.sessionStartMs)) return
        if (!located(configuration)) return
        requestMetricsForSchemeFromClient(clientId, configuration)
    }

    override fun initializeReportingTimer(clientId: Int, delay: Long?) {
        startOfSession(clientId)
        val clientMetricsReportingConfigurations: ArrayList<ClientMetricsReportingConfiguration> =
            clientsSessionData[clientId]?.serviceAccessInformationSessionData?.serviceAccessInformation?.clientMetricsReportingConfigurations
                ?: return

        for (clientMetricsReportingConfiguration in clientMetricsReportingConfigurations) {
            activateConfiguration(clientId, delay, clientMetricsReportingConfiguration)
        }
    }

    /**
     * The start of the media delivery session, from which reportingStartOffset and reportingDuration count (clause 9.2.3.1 of TS 26.510): the moment its
     * reporting began. A configuration that the Media AF adds later is measured from that moment too, not from the moment it is added.
     */
    private fun startOfSession(clientId: Int): Long {
        val session = clientsSessionData[clientId] ?: return nowMs()
        return session.startedAtMs ?: nowMs().also { session.startedAtMs = it }
    }

    private fun activateConfiguration(
        clientId: Int,
        delay: Long?,
        clientMetricsReportingConfiguration: ClientMetricsReportingConfiguration
    ) {
        // the draw of samplePercentage is made once per configuration and media delivery session (clause 5.3.5.2)
        val entry = getQoeMetricsReportingSessionDataEntry(
            clientId,
            clientMetricsReportingConfiguration.metricsReportingConfigurationId
        ) ?: return
        entry.sessionStartMs = startOfSession(clientId)
        if (!entry.drawn) {
            entry.selected = shouldReportAccordingToSamplePercentage(clientMetricsReportingConfiguration.samplePercentage)
            entry.drawnFor = clientMetricsReportingConfiguration
            // the Media Player is told this draw when the job is requested, so it is not repeated
            entry.drawn = true
        }
        if (entry.selected) {
            activate(clientId, entry)
            // TS 26.247 V19.1.0 clause L.1: the Recording Session Indication of a new session
            if (isRan(clientMetricsReportingConfiguration)) ranMetrics?.sessionStarted(clientId, clientMetricsReportingConfiguration.metricsReportingConfigurationId)
        }
        initializeReportingTimerForConfiguration(
            clientId,
            delay,
            clientMetricsReportingConfiguration
        )
    }

    private fun initializeReportingTimerForConfiguration(
        clientId: Int,
        delay: Long?,
        clientMetricsReportingConfiguration: ClientMetricsReportingConfiguration
    ) {
        if (isCmcd(clientMetricsReportingConfiguration)) return
        // a configuration of the RAN has no reporting server: its reports go to the modem
        val ran = isRan(clientMetricsReportingConfiguration)
        if (!ran) setReportingEndpoint(clientId, clientMetricsReportingConfiguration)

        val qoeMetricsReportingSessionDataEntry =
            getQoeMetricsReportingSessionDataEntry(
                clientId,
                clientMetricsReportingConfiguration.metricsReportingConfigurationId
            ) ?: return

        if (qoeMetricsReportingSessionDataEntry.api == null && !ran) {
            return
        }

        val window = windowOf(clientMetricsReportingConfiguration)
        if (qoeMetricsReportingSessionDataEntry.selected && window.isSingleReport) {
            // reportingDuration zero: a single report at reportingStartOffset
            startSingleReportTimer(clientId, clientMetricsReportingConfiguration, window)
        } else if (qoeMetricsReportingSessionDataEntry.selected && shouldReport(clientMetricsReportingConfiguration)) {
            // a timer only with a reportingInterval; without one the report of the end of the session is the only one
            startSingleReportingTimer(clientId, delay, clientMetricsReportingConfiguration)
        }
    }

    private fun startSingleReportTimer(
        clientId: Int,
        clientMetricsReportingConfiguration: ClientMetricsReportingConfiguration,
        window: ReportingWindow
    ) {
        val entry = getQoeMetricsReportingSessionDataEntry(
            clientId,
            clientMetricsReportingConfiguration.metricsReportingConfigurationId
        ) ?: return
        if (entry.singleReportTimer != null) return
        // the timers are disabled when the media delivery session has come to an end (clause 5.3.5.1 of TS 26.510)
        if (sessionHasEnded(clientId)) return
        val timer = Timer()
        timer.schedule(object : TimerTask() {
            override fun run() {
                if (located(clientMetricsReportingConfiguration)) requestMetricsForSchemeFromClient(clientId, clientMetricsReportingConfiguration)
            }
        }, window.startOffsetMs)
        entry.singleReportTimer = timer
    }

    private fun startSingleReportingTimer(
        clientId: Int,
        delay: Long? = null,
        clientMetricsReportingConfiguration: ClientMetricsReportingConfiguration
    ) {
        if (isCmcd(clientMetricsReportingConfiguration)) return

        val qoeMetricsReportingSessionDataEntry = getQoeMetricsReportingSessionDataEntry(
            clientId,
            clientMetricsReportingConfiguration.metricsReportingConfigurationId
        ) ?: return


        // Endpoint not set (a configuration of the RAN has none)
        if (qoeMetricsReportingSessionDataEntry.api == null && !isRan(clientMetricsReportingConfiguration)) {
            setReportingEndpoint(clientId, clientMetricsReportingConfiguration)
        }

        // Do nothing if the timer is already running
        if (qoeMetricsReportingSessionDataEntry.reportingTimer != null) {
            return
        }

        // When the media delivery session has come to an end the reporting interval timers are disabled (clause 5.3.5.1 of TS 26.510), and they stay so
        // whatever asks for one: a report that arrives late, a configuration that the Media AF changes or adds later
        if (sessionHasEnded(clientId)) {
            return
        }

        val configuredInterval = clientMetricsReportingConfiguration.reportingInterval ?: return
        if (configuredInterval <= 0) return
        val timer = Timer()
        val reportingInterval =
            configuredInterval.times(1000)
        var finalDelay = delay
        if (finalDelay == null) {
            finalDelay = reportingInterval
        }

        timer.scheduleAtFixedRate(
            object : TimerTask() {
                override fun run() {
                    // a change of the configuration does not restart a running timer: the window and the request are those of the configuration as the
                    // Media AF has it now
                    val configuration = currentConfigurationOf(clientId, clientMetricsReportingConfiguration)
                    // periodic reports only while the window of reportingStartOffset and reportingDuration is open
                    val window = windowOf(configuration)
                    val elapsed = nowMs() - qoeMetricsReportingSessionDataEntry.sessionStartMs
                    if (window.hasEnded(elapsed)) {
                        cancel()
                        return
                    }
                    if (!window.hasStarted(elapsed)) return
                    if (!located(configuration)) return
                    requestMetricsForSchemeFromClient(
                        clientId,
                        configuration
                    )
                }
            },
            finalDelay,
            reportingInterval
        )

        qoeMetricsReportingSessionDataEntry.reportingTimer = timer
    }

    /** The configuration of the Service Access Information with the identifier of the one that a timer was armed with; that one when the Service Access Information has none (a manifest or RAN configuration) */
    private fun currentConfigurationOf(clientId: Int, configuration: ClientMetricsReportingConfiguration): ClientMetricsReportingConfiguration =
        clientsSessionData[clientId]?.serviceAccessInformationSessionData?.serviceAccessInformation?.clientMetricsReportingConfigurations
            ?.find { it.metricsReportingConfigurationId == configuration.metricsReportingConfigurationId } ?: configuration

    /** Metrics reporting is active from the draw that selects the client for a configuration, with or without a timer */
    private fun activate(clientId: Int, entry: QoeMetricsReportingSessionDataEntry) {
        if (entry.active) return
        val anyActive = clientsSessionData[clientId]?.qoeMetricsReportingSessionData?.values?.any { it.active } == true
        entry.active = true
        if (!anyActive) {
            notifyClient(clientId, SessionHandlerEvents.MetricsReporting.METRICS_REPORTING_ACTIVATED)
        }
    }

    /** The draw no longer selects the client for a configuration: it is not active; METRICS_REPORTING_STOPPED when no configuration is left that is */
    private fun deactivate(clientId: Int, entry: QoeMetricsReportingSessionDataEntry) {
        if (!entry.active) return
        entry.active = false
        if (clientsSessionData[clientId]?.qoeMetricsReportingSessionData?.values?.none { it.active } == true) {
            notifyClient(clientId, SessionHandlerEvents.MetricsReporting.METRICS_REPORTING_STOPPED)
        }
    }

    private fun getQoeMetricsReportingSessionDataEntry(
        clientId: Int,
        metricsReportingConfigurationId: String
    ): QoeMetricsReportingSessionDataEntry? {
        return clientsSessionData[clientId]?.qoeMetricsReportingSessionData?.get(
            metricsReportingConfigurationId
        )
    }


    private fun setReportingEndpoint(
        clientId: Int,
        clientMetricsReportingConfiguration: ClientMetricsReportingConfiguration
    ) {
        val metricsReportingConfigurationId =
            clientMetricsReportingConfiguration.metricsReportingConfigurationId
        val qoeMetricsReportingSessionDataEntry =
            clientsSessionData[clientId]?.qoeMetricsReportingSessionData?.get(
                metricsReportingConfigurationId
            )
                ?: return

        qoeMetricsReportingSessionDataEntry.reportingSelectedServerAddress = null

        val serverAddress = selectReportingEndpoint(
            clientMetricsReportingConfiguration.serverAddresses
        )

        // dataNetworkName: the Data Network that the reports are sent over (TS 26.510 V19.2.0 table 8.7.3.1-1)
        val builder: Retrofit.Builder = when (val selection = DataNetwork.select(clientMetricsReportingConfiguration.dataNetworkName)) {
            is DataNetwork.Selection.Default -> retrofitBuilder
            else -> {
                val network = (selection as? DataNetwork.Selection.Capability)?.let {
                    clientsSessionData[clientId]?.dataNetworks?.get(clientMetricsReportingConfiguration.dataNetworkName!!.lowercase())
                }
                val forNetwork = network?.let { retrofitBuilderForNetwork?.invoke(it) }
                if (forNetwork == null) {
                    qoeMetricsReportingSessionDataEntry.api = null
                    notifyError(
                        clientId,
                        clientsSessionData[clientId]?.serviceAccessInformationSessionData?.serviceAccessInformation?.provisioningSessionId,
                        metricsReportingConfigurationId, qoeMetricsReportingSessionDataEntry, 0,
                        "the Data Network [" + clientMetricsReportingConfiguration.dataNetworkName + "] is not available to the application"
                    )
                    return
                }
                forNetwork
            }
        }

        if (serverAddress != null && metricsReportingConfigurationId.startsWith(ManifestMetricsConfiguration.ID_PREFIX)) {
            // the reporting server of the manifest is used as it is: Retrofit takes its origin as the base and the whole URL per call
            val uri = java.net.URI(clientMetricsReportingConfiguration.serverAddresses[0])
            val base = "${uri.scheme}://${uri.authority}/"
            qoeMetricsReportingSessionDataEntry.api =
                builder.baseUrl(base).build().create(IMetricsReportingApi::class.java)
            qoeMetricsReportingSessionDataEntry.reportingSelectedServerAddress =
                clientMetricsReportingConfiguration.serverAddresses[0]
            return
        }

        // the Media AF at M5 gets the media delivery session identifier in each request (clause 4.1.3 of TS 26.501)
        val retrofit = serverAddress?.let { builder.baseUrl(it).build().citingSession { clientsSessionData[clientId]?.mediaDeliverySessionId } }
        if (retrofit != null) {
            qoeMetricsReportingSessionDataEntry.api =
                retrofit.create(IMetricsReportingApi::class.java)
            qoeMetricsReportingSessionDataEntry.reportingSelectedServerAddress =
                serverAddress
        }
    }

    private fun shouldReport(clientMetricsReportingConfiguration: ClientMetricsReportingConfiguration): Boolean {
        return clientMetricsReportingConfiguration.reportingInterval != null &&
                clientMetricsReportingConfiguration.reportingInterval!! > 0
    }

    /**
     * The request to the Media Stream Handler for the report of a configuration. locationReporting of the Service Access Information says that the
     * UE location is populated in the QoE metrics reports (TS 26.510 V19.2.0 table 8.2.3.1-1).
     */
    internal fun metricsRequestOf(
        clientMetricsReportingConfiguration: ClientMetricsReportingConfiguration,
        serviceAccessInformation: ServiceAccessInformation?
    ): QoeMetricsRequest {
        val qoeMetricsRequest =
            QoeMetricsRequest(
                clientMetricsReportingConfiguration.scheme,
                clientMetricsReportingConfiguration.samplingPeriod
            )
        if (clientMetricsReportingConfiguration.reportingInterval != null) {
            qoeMetricsRequest.reportingInterval =
                clientMetricsReportingConfiguration.reportingInterval!!
        }
        qoeMetricsRequest.metrics = clientMetricsReportingConfiguration.metrics
        qoeMetricsRequest.metricsReportingConfigurationId =
            clientMetricsReportingConfiguration.metricsReportingConfigurationId
        qoeMetricsRequest.positiveCrossingThresholds = clientMetricsReportingConfiguration.positiveCrossingThresholds
        qoeMetricsRequest.negativeCrossingThresholds = clientMetricsReportingConfiguration.negativeCrossingThresholds
        qoeMetricsRequest.locationReporting = serviceAccessInformation?.locationReporting == true
        qoeMetricsRequest.jobConfiguration = jobConfigurationOf(clientMetricsReportingConfiguration)
        return qoeMetricsRequest
    }

    /**
     * The configuration of the metrics collection job of a configuration that the RAN delivered, in the format of clause L.2 with only the attribute metrics
     * (TS 26.510 V19.2.0 clause 5.6.3); null for the configurations of the Service Access Information, which carry their metrics as a list
     */
    private fun jobConfigurationOf(configuration: ClientMetricsReportingConfiguration): String? =
        if (isRan(configuration)) ranMetrics?.jobConfigurationOf(configuration.metricsReportingConfigurationId) else null

    private fun requestMetricsForSchemeFromClient(
        clientId: Int,
        clientMetricsReportingConfiguration: ClientMetricsReportingConfiguration
    ) {
        if (isCmcd(clientMetricsReportingConfiguration)) return

        val qoeMetricsRequest = metricsRequestOf(
            clientMetricsReportingConfiguration,
            clientsSessionData[clientId]?.serviceAccessInformationSessionData?.serviceAccessInformation
        )
        getQoeMetricsReportingSessionDataEntry(clientId, clientMetricsReportingConfiguration.metricsReportingConfigurationId)
            ?.reportRequested = true
        val bundle = Bundle()
        bundle.putParcelable("qoeMetricsRequest", qoeMetricsRequest)
        val messenger = clientsSessionData[clientId]?.messenger
        if (messenger != null) {
            outgoingMessageHandler.sendMessage(
                SessionHandlerMessageTypes.GET_QOE_METRICS_REPORT,
                bundle,
                messenger
            )
        }
    }

    // A configuration that is added, removed or changed during the session takes effect during the session. Implementation choice, texts conflicting,
    // see CR-022 (open item O-21): TS 26.247 V19.1.0 clause 10.1 says changes affect only later QoE sessions, TS 26.510 V19.2.0 clause 5.3.5.1
    // requires activation and deactivation whenever a configuration changes; clause 5.3.5.1 is the text of the M5 procedure and is followed.
    @Subscribe(threadMode = ThreadMode.MAIN)
    override fun handleServiceAccessInformationChanges(serviceAccessInformationUpdatedEvent: ServiceAccessInformationUpdatedEvent) {
        val previousClientMetricsReportingConfigurations =
            serviceAccessInformationUpdatedEvent.previousServiceAccessInformation?.clientMetricsReportingConfigurations
        val updatedClientMetricsReportingConfigurations =
            serviceAccessInformationUpdatedEvent.updatedServiceAccessInformation?.clientMetricsReportingConfigurations

        // the first Service Access Information of the session is handled when the session starts
        if (serviceAccessInformationUpdatedEvent.previousServiceAccessInformation == null) {
            return
        }
        if (previousClientMetricsReportingConfigurations == null && updatedClientMetricsReportingConfigurations == null) {
            return
        }

        val clientId = serviceAccessInformationUpdatedEvent.clientId
        // a Service Access Information without configurations has none of them (TS 26.510 V19.2.0 table 9.2.3.1-1)
        val updatedConfigurations = updatedClientMetricsReportingConfigurations ?: ArrayList()

        // No more reporting configurations. Reset the existing ones
        handleNoReportingConfigurations(clientId, updatedConfigurations)

        // Check if any of the active metricsReportingConfigurationIds has been removed. If so cancel reporting and remove from list.
        handleConfigurationRemoval(clientId, updatedConfigurations)

        // A configuration that has been added is activated (clause 5.3.5.1)
        handleConfigurationAddition(
            clientId,
            updatedConfigurations,
            serviceAccessInformationUpdatedEvent.updatedServiceAccessInformation?.streamingAccess?.entryPoints?.firstOrNull()?.locator
        )

        // Handle updates to existing configurations
        handleConfigurationUpdate(
            clientId,
            updatedConfigurations
        )

        if (previousClientMetricsReportingConfigurations != updatedClientMetricsReportingConfigurations) {
            onMetricsConfigurationsChanged?.invoke(clientId, serviceAccessInformationUpdatedEvent.updatedServiceAccessInformation)
        }

        // the player adds the CMCD keys to its requests, so it is told the configurations in force whenever one of them changes
        if (cmcdConfigurationsOf(serviceAccessInformationUpdatedEvent.previousServiceAccessInformation) !=
            cmcdConfigurationsOf(serviceAccessInformationUpdatedEvent.updatedServiceAccessInformation)
        ) {
            updateCmcdConfigurations(clientId, serviceAccessInformationUpdatedEvent.updatedServiceAccessInformation)
        } else if (locationFiltersOf(serviceAccessInformationUpdatedEvent.previousServiceAccessInformation) !=
            locationFiltersOf(serviceAccessInformationUpdatedEvent.updatedServiceAccessInformation)
        ) {
            // a locationFilter of another scheme changed: the check of the position starts again for the configurations in force
            startCmcdLocationUpdates(
                clientId,
                serviceAccessInformationUpdatedEvent.updatedServiceAccessInformation,
                clientsSessionData[clientId]?.generalStatus?.mediaEntryPointUrl
            )
        }
    }

    private fun locationFiltersOf(serviceAccessInformation: ServiceAccessInformation?) =
        serviceAccessInformation?.clientMetricsReportingConfigurations
            ?.filter { !it.locationFilter.isNullOrEmpty() }
            ?.map { Pair(it.metricsReportingConfigurationId, it.locationFilter) }
            .orEmpty()

    private fun cmcdConfigurationsOf(serviceAccessInformation: ServiceAccessInformation?): List<ClientMetricsReportingConfiguration> =
        serviceAccessInformation?.clientMetricsReportingConfigurations?.filter { isCmcd(it) }.orEmpty()

    /**
     * TS 26.510 V19.2.0 clause 5.3.5.1: "...decide whether to activate the metrics reporting procedure for a particular media delivery session at
     * the start of that session and whenever any Client Metrics Reporting Configuration changes in the related Service Access Information."
     * The CMCD configurations that are in force now (after the draw of samplePercentage and the filters of the session) go to the Media Stream
     * Handler, and the check of the locationFilter starts again for them.
     */
    private fun updateCmcdConfigurations(clientId: Int, serviceAccessInformation: ServiceAccessInformation?) {
        val mediaEntryPointUrl = clientsSessionData[clientId]?.generalStatus?.mediaEntryPointUrl
        val requests = getQoeMetricsRequests(clientId, serviceAccessInformation, mediaEntryPointUrl).filter { CmcdSchemes.KEYS.containsKey(it.scheme) }
        val messenger = clientsSessionData[clientId]?.messenger
        if (messenger != null) {
            val bundle = Bundle()
            bundle.putParcelableArrayList(SessionHandlerBundleKeys.CMCD_CONFIGURATIONS, ArrayList(requests))
            outgoingMessageHandler.sendMessage(SessionHandlerMessageTypes.CMCD_CONFIGURATION_UPDATE, bundle, messenger)
        }
        startCmcdLocationUpdates(clientId, serviceAccessInformation, mediaEntryPointUrl)
    }

    private fun handleNoReportingConfigurations(
        clientId: Int,
        clientMetricsReportingConfigurations: ArrayList<ClientMetricsReportingConfiguration>
    ) {
        if (clientMetricsReportingConfigurations.isEmpty()) {
            resetClientSession(clientId)
        }
    }

    /**
     * A configuration without an entry in the session data is new: it gets one, and for a session that is already running it is
     * activated at once (draw, window and timers); a session that has not started reporting activates it with the others.
     */
    private fun handleConfigurationAddition(
        clientId: Int,
        clientMetricsReportingConfigurations: ArrayList<ClientMetricsReportingConfiguration>,
        mediaEntryPointUrl: String?
    ) {
        val session = clientsSessionData[clientId] ?: return
        for (configuration in clientMetricsReportingConfigurations) {
            if (session.qoeMetricsReportingSessionData.containsKey(configuration.metricsReportingConfigurationId) ||
                !appliesTo(clientId, configuration, mediaEntryPointUrl)
            ) {
                continue
            }
            session.qoeMetricsReportingSessionData[configuration.metricsReportingConfigurationId] = QoeMetricsReportingSessionDataEntry()
            if (session.initializedSession) {
                activateConfiguration(clientId, null, configuration)
            }
        }
    }

    private fun handleConfigurationRemoval(
        clientId: Int,
        clientMetricsReportingConfigurations: ArrayList<ClientMetricsReportingConfiguration>
    ) {
        val qoeMetricsReportingSessionData =
            clientsSessionData[clientId]?.qoeMetricsReportingSessionData ?: return
        var removedActive = false
        // the entries are taken out of the map while it is walked: the walk is over a copy of the keys, so that the configurations that follow
        // the removed one are handled as well
        for (key in qoeMetricsReportingSessionData.keys.toList()) {
            val hasKey =
                clientMetricsReportingConfigurations.find { it.metricsReportingConfigurationId == key }
            if (hasKey == null) {
                val qoeMetricsReportingSessionDataEntry = qoeMetricsReportingSessionData[key]
                if (qoeMetricsReportingSessionDataEntry != null) {
                    if (qoeMetricsReportingSessionDataEntry.active) removedActive = true
                    resetSingleQoeMetricsReportingSession(qoeMetricsReportingSessionDataEntry)
                    qoeMetricsReportingSessionData.remove(key)
                }
            }
        }
        // the metrics reporting of the session has stopped when the configuration that was removed was the last one that was active
        if (removedActive && qoeMetricsReportingSessionData.values.none { it.active }) {
            notifyClient(clientId, SessionHandlerEvents.MetricsReporting.METRICS_REPORTING_STOPPED)
        }
    }

    private fun resetSingleQoeMetricsReportingSession(qoeMetricsReportingSessionDataEntry: QoeMetricsReportingSessionDataEntry) {
        qoeMetricsReportingSessionDataEntry.pending.cancel()
        qoeMetricsReportingSessionDataEntry.reportingTimer?.cancel()
        qoeMetricsReportingSessionDataEntry.singleReportTimer?.cancel()
        qoeMetricsReportingSessionDataEntry.singleReportTimer = null
    }

    private fun handleConfigurationUpdate(
        clientId: Int,
        updatedClientMetricsReportingConfigurations: ArrayList<ClientMetricsReportingConfiguration>
    ) {

        for (updatedConfiguration in updatedClientMetricsReportingConfigurations) {
            val qoeMetricsReportingSessionDataEntry =
                clientsSessionData[clientId]?.qoeMetricsReportingSessionData?.get(
                    updatedConfiguration.metricsReportingConfigurationId
                )

            // if the list of endpoints is empty we stop reporting. No need to check anything else; a CMCD configuration has no M5 endpoint
            if (!isCmcd(updatedConfiguration) && !isRan(updatedConfiguration) && updatedConfiguration.serverAddresses.isEmpty()) {
                stopReportingTimer(clientId)
                if (qoeMetricsReportingSessionDataEntry != null) {
                    qoeMetricsReportingSessionDataEntry.reportingSelectedServerAddress =
                        null
                    qoeMetricsReportingSessionDataEntry.api =
                        null
                }
                return
            }

            // clause 5.3.5.1: whenever a Client Metrics Reporting Configuration changes the decision is made again, with a new draw of
            // samplePercentage, which holds for the rest of the session
            if (qoeMetricsReportingSessionDataEntry != null &&
                qoeMetricsReportingSessionDataEntry.drawnFor != updatedConfiguration
            ) {
                qoeMetricsReportingSessionDataEntry.drawnFor = updatedConfiguration
                qoeMetricsReportingSessionDataEntry.selected =
                    shouldReportAccordingToSamplePercentage(updatedConfiguration.samplePercentage)
                if (qoeMetricsReportingSessionDataEntry.selected) {
                    // the procedure is activated for the configuration that the new draw selects, as it is deactivated for one that it does not (a session
                    // that has ended stays stopped, and one that has not started reporting activates it with the rest: the window of reportingStartOffset
                    // and reportingDuration counts from that start, so no timer is armed before it)
                    if (clientsSessionData[clientId]?.initializedSession == true) {
                        if (!sessionHasEnded(clientId)) activate(clientId, qoeMetricsReportingSessionDataEntry)
                        startSingleReportingTimer(clientId, 0, updatedConfiguration)
                    }
                } else {
                    stopSingleReportingTimer(qoeMetricsReportingSessionDataEntry)
                    deactivate(clientId, qoeMetricsReportingSessionDataEntry)
                }
            }

        }

    }

    private fun stopSingleReportingTimer(qoeMetricsReportingSessionDataEntry: QoeMetricsReportingSessionDataEntry) {
        cancelSingleReportingTimer(qoeMetricsReportingSessionDataEntry)
    }

    /** Cancel the timer without telling the client; returns whether one was running */
    private fun cancelSingleReportingTimer(qoeMetricsReportingSessionDataEntry: QoeMetricsReportingSessionDataEntry): Boolean {
        qoeMetricsReportingSessionDataEntry.singleReportTimer?.cancel()
        qoeMetricsReportingSessionDataEntry.singleReportTimer = null
        val timer = qoeMetricsReportingSessionDataEntry.reportingTimer ?: return false
        timer.cancel()
        qoeMetricsReportingSessionDataEntry.reportingTimer = null
        return true
    }

    /**
     * TS 26.510 V19.2.0 clause 5.6.3: "When the media delivery session is finished the Media Session Handler shall destroy the metrics collection
     * job." The job of a metrics reporting configuration is in the Media Stream Handler and is named by the identifier of the configuration.
     */
    private fun destroyMetricsCollectionJobs(clientId: Int) {
        val session = clientsSessionData[clientId] ?: return
        for (metricsReportingConfigurationId in session.qoeMetricsReportingSessionData.keys) {
            val bundle = Bundle()
            bundle.putString(SessionHandlerBundleKeys.METRICS_REPORTING_CONFIGURATION_ID, metricsReportingConfigurationId)
            outgoingMessageHandler.sendMessage(SessionHandlerMessageTypes.DESTROY_METRICS_COLLECTION_JOB, bundle, session.messenger)
        }
    }

    override fun resetClientSession(clientId: Int) {
        clientsSessionData[clientId]?.let { session ->
            session.qoeMetricsReportingSessionData.filter { it.value.active && RanMetricsController.isRan(it.key) }.keys
                .forEach { ranMetrics?.sessionEnded(clientId, it) }
            session.ranMetricsConfigurations = null
        }
        ranMetrics?.clientGone(clientId)
        destroyMetricsCollectionJobs(clientId)
        stopReportingTimer(clientId)
        clientsSessionData[clientId]?.qoeMetricsReportingSessionData?.values?.forEach { it.pending.cancel() }
        clientsSessionData[clientId]?.qoeMetricsReportingSessionData?.clear()
    }

    override fun reset() {
        for (clientId in clientsSessionData.keys) {
            resetClientSession(clientId)
        }
    }

    override fun stopReportingTimer(clientId: Int) {
        stopCmcdLocationUpdates(clientId)
        val qoeMetricsReportingSessionData =
            clientsSessionData[clientId]?.qoeMetricsReportingSessionData ?: return

        var stopped = false
        for (qoeMetricsReportingSessionDataEntry in qoeMetricsReportingSessionData.values) {
            cancelSingleReportingTimer(qoeMetricsReportingSessionDataEntry)
            if (qoeMetricsReportingSessionDataEntry.active) {
                qoeMetricsReportingSessionDataEntry.active = false
                stopped = true
            }
        }
        if (stopped) {
            notifyClient(clientId, SessionHandlerEvents.MetricsReporting.METRICS_REPORTING_STOPPED)
        }
    }

}