package com.fivegmag.a5gmsmediasessionhandler.models

import android.os.Messenger
import com.fivegmag.a5gmscommonlibrary.helpers.PlayerStates
import com.fivegmag.a5gmscommonlibrary.models.ServiceAccessInformation
import com.fivegmag.a5gmsmediasessionhandler.network.IServiceAccessInformationApi
import com.fivegmag.a5gmsmediasessionhandler.network.IConsumptionReportingApi
import com.fivegmag.a5gmsmediasessionhandler.network.IMetricsReportingApi
import okhttp3.Headers
import java.util.HashMap
import java.util.UUID
import java.util.Timer

data class ClientSessionData(
    var messenger: Messenger,
    var playbackState: String = PlayerStates.UNKNOWN,
    var initializedSession: Boolean = false,
    // TS 26.510 V19.2.0 clause 5.4.2.1: "In response, the Media Session Handler shall allocate a globally unique media delivery session identifier"
    var mediaDeliverySessionId: String = UUID.randomUUID().toString(),
    // TS 26.510 V19.2.0 table 11.2.3-1: the general status of the media delivery session; null until a session is created
    var generalStatus: GeneralSessionStatus? = null,
    // the metrics reporting configuration of the report sent last (table 11.6.2-1, lastMetricsReport)
    var lastMetricsConfigurationId: String? = null,
    // the client metrics configurations of the manifest, which replace those of the Service Access Information for the session
    // (TS 26.512 V19.3.0 clause 4.9.2)
    var manifestMetricsConfigurations: ArrayList<com.fivegmag.a5gmscommonlibrary.models.ClientMetricsReportingConfiguration>? = null,
    // the metrics reporting configurations of the RAN-based metrics reporting that apply to the session (TS 26.510 V19.2.0 clause 5.6.3); their reports go to the modem
    var ranMetricsConfigurations: ArrayList<com.fivegmag.a5gmscommonlibrary.models.ClientMetricsReportingConfiguration>? = null,
    // the slices that the UE can use (null: the platform does not tell) and the networks obtained for the Data Network names of the configurations
    var availableSlices: List<com.fivegmag.a5gmsmediasessionhandler.controller.SliceId>? = null,
    var dataNetworks: HashMap<String, android.net.Network?> = HashMap(),
    // the format of the reports of a manifest configuration is gzip
    // step 10 of TS 26.501 V19.4.0 clause 5.2.3: the parameters of the MPD that the Media Player notified (null until it did)
    var manifestParameters: ManifestParameters? = null,
    // the latest notification of each event of the Media Player (TS 26.512 V19.3.0 table 13.2.5-1) that the Media Stream Handler sent at reference point M11d
    var mediaPlayerNotifications: HashMap<String, com.fivegmag.a5gmsmediasessionhandler.controller.MediaPlayerNotificationRecord> = HashMap(),
    // the access token that the application gave to createMediaDeliverySession: presented to the Media AF at M5 (TS 26.510 V19.2.0 table 11.2.2.1-1)
    var accessToken: String? = null,
    // the Media AS domain names of the media delivery session (TS 26.510 V19.2.0 table 11.2.2.1-1), which the scope of a Dynamic Policy follows (clause 11.3.1.2)
    var domainNames: List<String> = emptyList(),
    // the Dynamic Policy client API of this media delivery session (clause 11.3); null until the application uses it
    var dynamicPolicyService: com.fivegmag.a5gmsmediasessionhandler.controller.DynamicPolicyService? = null,
    // the Network Assistance client API of this media delivery session (clause 11.4); null until the application uses it
    var networkAssistanceService: com.fivegmag.a5gmsmediasessionhandler.controller.NetworkAssistanceService? = null,
    var manifestGzip: HashMap<String, Boolean> = HashMap(),
    var qoeMetricsReportingSessionData: HashMap<String, QoeMetricsReportingSessionDataEntry> = HashMap(),
    var consumptionReportingSessionData: ConsumptionReportingSessionData = ConsumptionReportingSessionData(),
    var serviceAccessInformationSessionData: ServiceAccessInformationSessionData = ServiceAccessInformationSessionData(),
    // the start of the media delivery session (System.nanoTime based, in ms), set when its reporting begins: reportingStartOffset and reportingDuration of
    // the metrics reporting configurations count from it, also for a configuration that the Media AF adds later; null until then
    var startedAtMs: Long? = null
)

/** The value of the Authorization header for an access token, or null without one (RFC 6750) */
fun bearer(accessToken: String?): String? = accessToken?.let { "Bearer $it" }

data class ManifestParameters(
    val dynamic: Boolean,
    val durationMs: Long?,
    val minBufferTimeMs: Long?,
    val periodCount: Int
)

data class QoeMetricsReportingSessionDataEntry(
    var api: IMetricsReportingApi? = null,
    var reportingTimer: Timer? = null,
    var reportingSelectedServerAddress: String? = null,
    // TS 26.510 V19.2.0 table 11.6.2-1: the scheme and the most recently sent report of this metrics reporting configuration
    var scheme: String? = null,
    var lastReport: String? = null,
    // clause 5.3.5.2: whether this client was selected by samplePercentage of the configuration; decided once per media delivery session
    var selected: Boolean = false,
    // the configuration that the draw was made for; a change of the configuration is a new draw (TS 26.510 V19.2.0 clause 5.3.5.1)
    var drawnFor: com.fivegmag.a5gmscommonlibrary.models.ClientMetricsReportingConfiguration? = null,
    // the draw was made before the playback request (a CMCD configuration) and is kept
    var drawn: Boolean = false,
    // metrics reporting of this configuration is active (METRICS_REPORTING_ACTIVATED was sent for it and STOPPED was not)
    var active: Boolean = false,
    // the start of the media delivery session for this configuration (System.nanoTime based, in ms): reportingStartOffset and
    // reportingDuration count from it
    var sessionStartMs: Long = 0L,
    // a report was requested from the Media Stream Handler and has not arrived; the window is checked when it was requested
    var reportRequested: Boolean = false,
    var singleReportTimer: Timer? = null,
    // reports that the Media AF answered with 503, for a later attempt (clause 5.3.5.2)
    val pending: com.fivegmag.a5gmsmediasessionhandler.controller.PendingReports = com.fivegmag.a5gmsmediasessionhandler.controller.PendingReports(10),
)

data class ConsumptionReportingSessionData(
    var api: IConsumptionReportingApi? = null,
    var reportingTimer: Timer? = null,
    var reportingSelectedServerAddress: String? = null,
    // TS 26.510 V19.2.0 table 11.5.2-1: the most recently sent consumption report
    var lastReport: String? = null,
    // clause 5.3.6.2: whether this client was selected by samplePercentage; decided once per media delivery session
    var selected: Boolean = false,
    // consumption reporting is active for this media delivery session (CONSUMPTION_REPORTING_ACTIVATED was sent and STOPPED was not)
    var active: Boolean = false,
    // reports that the Media AF answered with 503, for a later attempt (clause 5.3.6.2)
    val pending: com.fivegmag.a5gmsmediasessionhandler.controller.PendingReports = com.fivegmag.a5gmsmediasessionhandler.controller.PendingReports(10),
)

data class ServiceAccessInformationSessionData(
    var serviceAccessInformation: ServiceAccessInformation? = null,
    var api: IServiceAccessInformationApi? = null,
    var responseHeaders: Headers? = null,
    var requestTimer: Timer? = null,
    // the M5 endpoint of the Media AF, and the entry of the cache of Service Access Information that this media delivery session reads and refreshes
    var m5BaseUrl: String? = null,
    var cacheKey: ServiceAccessInformationCacheKey? = null,
)

/**
 * What identifies a copy of the Service Access Information in the cache of the Media Session Handler: the Media AF, the external service identifier
 * (TS 26.510 V19.2.0 table 11.2.1-1) and the access token that the application gave, since the Media AF authorises the answer with it
 */
data class ServiceAccessInformationCacheKey(
    val m5BaseUrl: String?,
    val externalServiceId: String,
    val accessToken: String?
)