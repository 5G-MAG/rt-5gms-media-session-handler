package com.fivegmag.a5gmsmediasessionhandler.service

import android.os.Bundle
import com.fivegmag.a5gmsmediasessionhandler.network.SessionIdentifierHeader
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.util.Log
import com.fivegmag.a5gmscommonlibrary.helpers.ContentTypes
import com.fivegmag.a5gmscommonlibrary.helpers.EdgeApplicationClientMessageTypes
import com.fivegmag.a5gmscommonlibrary.helpers.MediaPlayerMessageTypes
import com.fivegmag.a5gmscommonlibrary.helpers.PlayerStates
import com.fivegmag.a5gmscommonlibrary.helpers.ProvisioningSessionTypes
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerBundleKeys
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerEvents
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerMessageTypes
import com.fivegmag.a5gmscommonlibrary.helpers.Utils
import com.fivegmag.a5gmscommonlibrary.models.EntryPoint
import com.fivegmag.a5gmscommonlibrary.models.RtcClientConfiguration
import com.fivegmag.a5gmscommonlibrary.models.ServiceListEntry
import com.fivegmag.a5gmscommonlibrary.models.StreamingAccess
import com.fivegmag.a5gmscommonlibrary.session.PlaybackRequest
import com.fivegmag.a5gmscommonlibrary.session.StreamingRequest
import com.fivegmag.a5gmsmediasessionhandler.controller.ClientKey
import com.fivegmag.a5gmsmediasessionhandler.controller.CivicLookup
import com.fivegmag.a5gmsmediasessionhandler.controller.LocationFilter
import com.fivegmag.a5gmsmediasessionhandler.controller.ClientDataReportingParser
import com.fivegmag.a5gmsmediasessionhandler.controller.ManifestMetricsConfiguration
import com.fivegmag.a5gmsmediasessionhandler.controller.MediaPlayerNotifications
import com.fivegmag.a5gmsmediasessionhandler.controller.AndroidFlowEndpoints
import com.fivegmag.a5gmsmediasessionhandler.controller.ConsumptionReportingController
import com.fivegmag.a5gmsmediasessionhandler.controller.EdgeApplicationClientController
import com.fivegmag.a5gmsmediasessionhandler.controller.EdgeApplicationClients
import com.fivegmag.a5gmsmediasessionhandler.controller.EdgeController
import com.fivegmag.a5gmsmediasessionhandler.controller.DeliveryNetworkPolicy
import com.fivegmag.a5gmsmediasessionhandler.modem.RanMetricsController
import com.fivegmag.a5gmsmediasessionhandler.controller.DynamicPolicyController
import com.fivegmag.a5gmsmediasessionhandler.controller.ImplicitLaunch
import com.fivegmag.a5gmsmediasessionhandler.controller.MbmsController
import com.fivegmag.a5gmsmediasessionhandler.controller.LocalApiMbsClient
import com.fivegmag.a5gmsmediasessionhandler.controller.MbsClients
import com.fivegmag.a5gmsmediasessionhandler.controller.MbsController
import com.fivegmag.a5gmsmediasessionhandler.controller.InactivityWatch
import com.fivegmag.a5gmsmediasessionhandler.controller.PlayerStatusController
import com.fivegmag.a5gmsmediasessionhandler.controller.PlayerStatusResult
import com.fivegmag.a5gmsmediasessionhandler.controller.QoeMetricsReportingController
import com.fivegmag.a5gmsmediasessionhandler.controller.NetworkAssistanceController
import com.fivegmag.a5gmsmediasessionhandler.controller.NotificationChannelController
import com.fivegmag.a5gmsmediasessionhandler.controller.ServiceAccessInformationController
import com.fivegmag.a5gmsmediasessionhandler.controller.SessionController
import com.fivegmag.a5gmsmediasessionhandler.models.ClientSessionData
import com.fivegmag.a5gmsmediasessionhandler.models.ManifestParameters
import com.fivegmag.a5gmsmediasessionhandler.models.GeneralSessionStatus
import com.fivegmag.a5gmsmediasessionhandler.network.CapifAuthorizationInterceptor
import com.fivegmag.a5gmsmediasessionhandler.network.HeaderInterceptor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.time.OffsetDateTime
import java.util.Objects
import java.util.Properties
import java.util.UUID

class IncomingMessageHandler(
    private val clientsSessionData: HashMap<Int, ClientSessionData>,
    private val outgoingMessageHandler: OutgoingMessageHandler
) {

    companion object {
        const val TAG = "5GMS-IncomingMessageHandler"

        /**
         * The Service Access Information that the application supplies with createMediaDeliverySession (clause 5.1 of TS 26.512: "this may be supplied
         * directly to the Media Session Handler at reference point M6u as additional parameters"); null when it supplies none. Implementation choice (the
         * specification is silent): the key SERVICE_ACCESS_INFORMATION and the Parcelable.
         */
        internal fun suppliedServiceAccessInformationOf(bundle: Bundle): com.fivegmag.a5gmscommonlibrary.models.ServiceAccessInformation? {
            bundle.classLoader = com.fivegmag.a5gmscommonlibrary.models.ServiceAccessInformation::class.java.classLoader
            @Suppress("DEPRECATION")
            return bundle.getParcelable(SessionHandlerBundleKeys.SERVICE_ACCESS_INFORMATION)
        }
    }


    private val headerInterceptor = HeaderInterceptor()
    private val utils = Utils()
    private val okHttpClient = OkHttpClient()
        .newBuilder()
        .addInterceptor(headerInterceptor)
        .build()
    // the token of the CAPIF core function goes on the requests of M5 only (not on the manifest that the Media AS serves at M4)
    private val capifAuthorization = CapifAuthorizationInterceptor()
    private val m5HttpClient = okHttpClient.newBuilder().addInterceptor(capifAuthorization).build()
    private val retrofitBuilder = Retrofit.Builder()
        .addConverterFactory(GsonConverterFactory.create())
        .client(m5HttpClient)
    private lateinit var consumptionReportingController:
            ConsumptionReportingController
    private lateinit var qoeMetricsReportingController:
            QoeMetricsReportingController
    private lateinit var serviceAccessInformationController: ServiceAccessInformationController
    private lateinit var dynamicPolicyController: DynamicPolicyController
    private lateinit var networkAssistanceController: NetworkAssistanceController
    private lateinit var sessionController: SessionController
    private lateinit var notificationChannelController: NotificationChannelController
    private lateinit var edgeController: EdgeController
    private lateinit var edgeApplicationClientController: EdgeApplicationClientController
    private val mbmsController = MbmsController()
    // clause 5.12.4.1 of TS 26.501: the delivery network of a hybrid service is selected according to reception conditions, user preferences or other policies
    private val deliveryNetworkPolicy = DeliveryNetworkPolicy()
    private val mbsController = MbsController(deliveryNetworkPolicy)
    // the query of the status of the Media Player at reference point M11d (clause 12.2.1 of TS 26.512, item 1)
    private val playerStatusController = PlayerStatusController(clientsSessionData, outgoingMessageHandler)
    // the RAN-based metrics reporting (clause 5.6.3 of TS 26.510): the configuration comes from the UE modem, see ModemTransport for the binding to a modem
    private val ranMetricsController = RanMetricsController()
    // the clients whose media delivery session was launched implicitly; the session ends when the client is inactive (clause 5.4.2.2)
    private val inactivityWatch = InactivityWatch(ImplicitLaunch.INACTIVITY_PERIOD_MS) { clientId ->
        CoroutineScope(Dispatchers.Main).launch { handleInactiveClient(clientId) }
    }
    private val incomingMessenger = Messenger(IncomingHandler())

    inner class IncomingHandler(
    ) : Handler() {

        override fun handleMessage(msg: Message) {
            try {
                inactivityWatch.touch(ClientKey.of(msg))
                when (msg.what) {
                    SessionHandlerMessageTypes.REGISTER_CLIENT -> handleRegisterClient(msg)

                    SessionHandlerMessageTypes.UNREGISTER_CLIENT -> handleUnregisterClient(msg)

                    SessionHandlerMessageTypes.STATUS_MESSAGE -> handleStatusMessage(msg)

                    SessionHandlerMessageTypes.MANIFEST_NOTIFICATION -> handleManifestNotification(msg)

                    MediaPlayerMessageTypes.MEDIA_PLAYER_NOTIFICATION -> handleMediaPlayerNotification(msg)

                    SessionHandlerMessageTypes.METRIC_THRESHOLD_CROSSED -> qoeMetricsReportingController.handleMetricThresholdCrossed(msg)

                    SessionHandlerMessageTypes.START_PLAYBACK_BY_SERVICE_LIST_ENTRY_MESSAGE -> handleStartPlaybackByServiceListEntryMessage(
                        msg
                    )

                    SessionHandlerMessageTypes.SET_M5_ENDPOINT -> handleSetM5Endpoint(msg)

                    SessionHandlerMessageTypes.SET_DELIVERY_NETWORK_PREFERENCE -> handleSetDeliveryNetworkPreference(msg)

                    SessionHandlerMessageTypes.SET_CONSUMPTION_REPORTING_PREFERENCES -> consumptionReportingController.handleSetPreferences(msg)

                    SessionHandlerMessageTypes.CREATE_MEDIA_DELIVERY_SESSION -> handleCreateMediaDeliverySession(
                        msg
                    )

                    SessionHandlerMessageTypes.DESTROY_MEDIA_DELIVERY_SESSION -> handleDestroyMediaDeliverySession(
                        msg
                    )

                    SessionHandlerMessageTypes.GET_SESSION_STATUS -> handleGetSessionStatus(msg)

                    SessionHandlerMessageTypes.LAUNCH_SERVICE_URL -> handleLaunchServiceUrl(msg)

                    SessionHandlerMessageTypes.GET_SERVICE_OPERATION_POINTS -> dynamicPolicyController.handleGetServiceOperationPoints(msg)

                    SessionHandlerMessageTypes.GET_BDT_INFO -> dynamicPolicyController.handleGetBdtInfo(msg)

                    SessionHandlerMessageTypes.GET_PLAYER_CAPABILITIES_REPLY -> dynamicPolicyController.handleGetPlayerCapabilitiesReply(msg)

                    SessionHandlerMessageTypes.GET_PLAYER_STATUS_REPLY -> playerStatusController.handleGetPlayerStatusReply(msg)

                    SessionHandlerMessageTypes.OPERATION_POINT_CHANGED -> dynamicPolicyController.handleOperationPointChanged(msg)

                    SessionHandlerMessageTypes.ACTIVATE_POLICY -> dynamicPolicyController.handleActivatePolicy(msg)

                    SessionHandlerMessageTypes.DEACTIVATE_POLICY -> dynamicPolicyController.handleDeactivatePolicy(msg)

                    SessionHandlerMessageTypes.GET_DYNAMIC_POLICY_STATUS -> dynamicPolicyController.handleGetDynamicPolicyStatus(msg)

                    SessionHandlerMessageTypes.REQUEST_BIT_RATE_RECOMMENDATION -> networkAssistanceController.handleRequestBitRateRecommendation(msg)

                    SessionHandlerMessageTypes.REQUEST_DELIVERY_BOOST -> networkAssistanceController.handleRequestDeliveryBoost(msg)

                    SessionHandlerMessageTypes.GET_CONSUMPTION_REPORTING_STATUS -> consumptionReportingController.handleGetConsumptionReportingStatus(
                        msg
                    )

                    SessionHandlerMessageTypes.GET_METRICS_REPORTING_STATUS -> qoeMetricsReportingController.handleGetMetricsReportingStatus(
                        msg
                    )

                    SessionHandlerMessageTypes.CONSUMPTION_REPORT -> handleConsumptionReportMessage(
                        msg
                    )

                    EdgeApplicationClientMessageTypes.AC_REGISTRATION_REQUEST -> edgeApplicationClientController.handleAcRegistrationRequest(msg)

                    EdgeApplicationClientMessageTypes.AC_REGISTRATION_UPDATE -> edgeApplicationClientController.handleAcRegistrationUpdate(msg)

                    EdgeApplicationClientMessageTypes.AC_REGISTRATION_DEREGISTER -> edgeApplicationClientController.handleAcRegistrationDeregister(msg)

                    EdgeApplicationClientMessageTypes.EAS_DISCOVERY_REQUEST -> edgeApplicationClientController.handleEasDiscoveryRequest(msg)

                    EdgeApplicationClientMessageTypes.ACR_TRIGGER_REQUEST -> edgeApplicationClientController.handleAcrTriggerRequest(msg)

                    EdgeApplicationClientMessageTypes.UE_ID_REQUEST -> edgeApplicationClientController.handleUeIdRequest(msg)

                    EdgeApplicationClientMessageTypes.SERVICES_SUBSCRIBE -> edgeApplicationClientController.handleServicesSubscribe(msg)

                    EdgeApplicationClientMessageTypes.SERVICES_UPDATE_SUBSCRIPTION -> edgeApplicationClientController.handleServicesUpdateSubscription(msg)

                    EdgeApplicationClientMessageTypes.SERVICES_UNSUBSCRIBE -> edgeApplicationClientController.handleServicesUnsubscribe(msg)

                    SessionHandlerMessageTypes.REPORT_QOE_METRICS -> handleReportQoeMetricsMessage(
                        msg
                    )

                    else -> super.handleMessage(msg)
                }
            } catch (e: Exception) {
                Log.e(MediaSessionHandlerMessengerService.TAG, e.message.toString())
            }
        }
    }

    /**
     * The status of the Media Player of the media delivery session of the client, which its Media Stream Handler delivers at reference point M11d (clause 12.2.1 of
     * TS 26.512, item 1; the items are those of table 13.2.6-1). Suspends until the answer or the timeout; see PlayerStatusController.query.
     */
    suspend fun queryPlayerStatus(clientId: Int, mediaDeliverySessionId: String, items: List<String> = emptyList(), mediaType: String? = null): PlayerStatusResult =
        playerStatusController.query(clientId, mediaDeliverySessionId, items, mediaType)

    private fun handleRegisterClient(msg: Message) {
        sessionController.registerClient(msg)
    }

    private fun handleUnregisterClient(msg: Message) {
        val clientId = ClientKey.of(msg)
        resetClientSession(clientId)
        edgeApplicationClientController.unregisterClient(clientId)
        sessionController.unregisterClient(clientId)
        deliveryNetworkPolicy.clientGone(clientId)
        consumptionReportingController.clientGone(clientId)
    }

    private fun resetClientSession(clientId: Int) {
        networkAssistanceController.resetClientSession(clientId)
        dynamicPolicyController.resetClientSession(clientId)
        sessionController.resetClientSession(clientId)
        serviceAccessInformationController.resetClientSession(clientId)
        consumptionReportingController.resetClientSession(clientId)
        qoeMetricsReportingController.resetClientSession(clientId)
        notificationChannelController.disconnect(clientId)
        edgeController.resetClientSession(clientId)
        mbmsController.resetClientSession(clientId)
        mbsController.resetClientSession(clientId)
        playerStatusController.resetClientSession(clientId)
        inactivityWatch.resetClientSession(clientId)
    }

    fun reset() {
        anonymousClients.clear()
        inactivityWatch.reset()
        notificationChannelController.reset()
        edgeController.reset()
        edgeApplicationClientController.reset()
        mbmsController.reset()
        mbsController.reset()
        playerStatusController.reset()
        ranMetricsController.stop()
        ranMetricsController.reset()
        deliveryNetworkPolicy.reset()
        networkAssistanceController.reset()
        dynamicPolicyController.reset()
        sessionController.reset()
        serviceAccessInformationController.reset()
        consumptionReportingController.reset()
        qoeMetricsReportingController.reset()
    }

    /**
     * The interactions at reference point M11 cite the relevant media delivery session identifier (clause 5.4.2.1 of TS 26.510). A message that cites
     * another session than the one that is current for the client (the playback of the session before was still sending when the client began the new
     * one) says nothing about the current session; one that cites no session is taken for the current one.
     */
    private fun citesAnotherSession(clientId: Int, bundle: Bundle): Boolean {
        val cited = bundle.getString(SessionHandlerBundleKeys.MEDIA_DELIVERY_SESSION_IDENTIFIER)
        val current = clientsSessionData[clientId]?.mediaDeliverySessionId
        return !cited.isNullOrEmpty() && current != null && cited != current
    }

    private fun handleStatusMessage(msg: Message) {
        val clientId = ClientKey.of(msg)
        val bundle: Bundle = msg.data as Bundle
        if (citesAnotherSession(clientId, bundle)) {
            Log.i(TAG, "Status message of client $clientId cites another media delivery session than the current one: ignored")
            return
        }
        // the state tells whether the Media Stream Handler is consuming media, which an implicitly launched session needs to know (clause 5.4.2.2)
        clientsSessionData[clientId]?.playbackState = bundle.getString("playbackState", "")

        when (bundle.getString("playbackState", "")) {
            PlayerStates.ENDED -> {
                handlePlaybackStateEnded(clientId)
            }

            PlayerStates.READY -> {
                handlePlaybackStateReady(clientId)
            }
        }
    }

    // Step 10 of TS 26.501 V19.4.0 clause 5.2.3
    private fun handleManifestNotification(msg: Message) {
        val clientId = ClientKey.of(msg)
        val bundle: Bundle = msg.data as Bundle
        if (citesAnotherSession(clientId, bundle)) {
            Log.i(TAG, "Manifest notification of client $clientId cites another media delivery session than the current one: ignored")
            return
        }
        val parameters = ManifestParameters(
            bundle.getBoolean(SessionHandlerBundleKeys.MPD_DYNAMIC),
            if (bundle.containsKey(SessionHandlerBundleKeys.MPD_DURATION_MS)) bundle.getLong(SessionHandlerBundleKeys.MPD_DURATION_MS) else null,
            if (bundle.containsKey(SessionHandlerBundleKeys.MPD_MIN_BUFFER_TIME_MS)) bundle.getLong(SessionHandlerBundleKeys.MPD_MIN_BUFFER_TIME_MS) else null,
            bundle.getInt(SessionHandlerBundleKeys.MPD_PERIOD_COUNT)
        )
        clientsSessionData[clientId]?.manifestParameters = parameters
        Log.i(TAG, "Manifest notification of client $clientId: $parameters")
    }

    // TS 26.512 V19.3.0 clause 13.2.5: a notification of the Media Player at reference point M11d
    private fun handleMediaPlayerNotification(msg: Message) {
        val clientId = ClientKey.of(msg)
        val notification = MediaPlayerNotifications.parse(msg.data as Bundle) ?: return
        if (MediaPlayerNotifications.record(clientsSessionData[clientId], notification)) {
            Log.i(TAG, "Media Player notification of client $clientId: $notification")
        } else {
            Log.w(TAG, "Media Player notification of client $clientId is for no media delivery session of it: $notification")
        }
    }

    private fun handlePlaybackStateEnded(clientId: Int) {
        consumptionReportingController.stopReportingTimer(
            clientId
        )
        qoeMetricsReportingController.stopReportingTimer(clientId)
        serviceAccessInformationController.stopUpdateTimer(clientId)
    }

    private fun handlePlaybackStateReady(clientId: Int) {
        if (clientsSessionData[clientId] != null && clientsSessionData[clientId]?.initializedSession == false) {
            consumptionReportingController.initializeReportingTimer(
                clientId,
                0
            )
            qoeMetricsReportingController.initializeReportingTimer(
                clientId,
                0
            )
            clientsSessionData[clientId]?.initializedSession = true
        }
    }

    private fun handleStartPlaybackByServiceListEntryMessage(msg: Message) {
        val bundle: Bundle = msg.data
        val clientId = ClientKey.of(msg)
        bundle.classLoader = ServiceListEntry::class.java.classLoader
        val serviceListEntry: ServiceListEntry = bundle.getParcelable("serviceListEntry")
            ?: throw java.lang.Exception("No valid ServiceListEntry found")
        val responseMessenger = msg.replyTo

        CoroutineScope(Dispatchers.Main).launch {
            startMediaDeliverySession(serviceListEntry, clientId, responseMessenger)
        }
    }

    /**
     * A second media delivery session on a Media Stream Handler instance that still has one replaces the first (the Media Session Handler keeps one
     * status record for each instance). Implementation choice, text silent, see CR-023 (open item O-26): clause 11.2.2.1 says nothing about a
     * second create on an instance that has a session; the first session ends as by destroyMediaDeliverySession() (the reporting stops, its status
     * is released and SESSION_HANDLING_TERMINATED is sent for its identifier, table 11.2.3-2), so that the application is not left with a session
     * that no longer exists.
     */
    internal fun endReplacedSession(clientId: Int, responseMessenger: Messenger?) {
        val session = clientsSessionData[clientId] ?: return
        if (session.generalStatus == null) return
        terminateMediaDeliverySession(clientId, session, session.mediaDeliverySessionId, responseMessenger ?: session.messenger)
    }

    /**
     * Fetch the Service Access Information of the Provisioning Session and, if there is a Media Entry Point, hand the playback request to the
     * Media Access Function (TS 26.510 V19.2.0 clause 11.2.2.1). The general status becomes ACTIVE and SESSION_HANDLING_ACTIVATED is sent if all
     * of it succeeds; otherwise the status becomes ERRORED and ERROR_SESSION_HANDLING is sent. Returns whether it succeeded.
     */
    internal suspend fun startMediaDeliverySession(
        serviceListEntry: ServiceListEntry,
        clientId: Int,
        responseMessenger: Messenger?,
        accessToken: String? = null,
        domainNames: List<String> = emptyList(),
        launch: ImplicitLaunch? = null,
        suppliedServiceAccessInformation: com.fivegmag.a5gmscommonlibrary.models.ServiceAccessInformation? = null
    ): Boolean {
        endReplacedSession(clientId, responseMessenger)
        resetClientSession(clientId)
        clientsSessionData[clientId]?.accessToken = accessToken
        clientsSessionData[clientId]?.domainNames = domainNames
        val mediaDeliverySessionId = clientsSessionData[clientId]?.mediaDeliverySessionId
        var serviceAccessInformation: com.fivegmag.a5gmscommonlibrary.models.ServiceAccessInformation? = null
        var succeeded = false
        var mediaEntryPointUrl: String? = null
        // the manifest of the MBMS Client when the Media Player is to take it from there (clause 5.10.2 of TS 26.501, step 12)
        var notifiedEntryPointUrl: String? = null

        try {
            serviceAccessInformation = withContext(Dispatchers.IO) {
                serviceAccessInformationController.updateServiceAccessInformation(
                    serviceListEntry,
                    clientId,
                    suppliedServiceAccessInformation
                )
            }
            // clause 4.8.3.3 items 1 and 2: the Media Entry Point of an implicit launch is the one that media-entry-point names or one that passes the filters
            val finalEntryPoints = sessionController.getFinalEntryPoints(serviceListEntry, clientId)?.let { launch?.select(it) ?: it }

            if (serviceAccessInformation != null && launch?.refuses(serviceAccessInformation, finalEntryPoints.orEmpty(), OffsetDateTime.now()) == true) {
                // clause 4.8.3.3 items 2 and 3: no Media Stream Handler is instantiated; the status for the application is in the launch
                Log.w(TAG, "The implicit launch finds nothing to start in the Service Access Information")
            } else if (serviceAccessInformation != null && (finalEntryPoints == null || finalEntryPoints.isEmpty())) {
                // clause 11.2.2.1: the session is ACTIVE when the Service Access Information was acquired and the Media Access Function was
                // initialised if there is a Media Entry Point; without one there is nothing to hand over
                serviceAccessInformation.notificationURL?.let {
                    notificationChannelController.connect(clientId, it, serviceListEntry.externalServiceId)
                }
                succeeded = true
            } else if (serviceAccessInformation != null && finalEntryPoints != null &&
                serviceAccessInformation.provisioningSessionType == ProvisioningSessionTypes.MS_UPLINK &&
                (launch == null || instantiateLaunchPolicy(clientId, launch, serviceListEntry, finalEntryPoints[0]))
            ) {
                // uplink media streaming: the Media Streamer is triggered, not the Media Player; there is no manifest to read, no MBMS or MBS service
                // to invoke and no playback of which the Media Session Handler collects metrics
                mediaEntryPointUrl = finalEntryPoints[0].locator
                triggerMediaStreamer(clientId, serviceListEntry, serviceAccessInformation, finalEntryPoints, mediaDeliverySessionId, launch, responseMessenger)
                serviceAccessInformation.notificationURL?.let {
                    notificationChannelController.connect(clientId, it, serviceListEntry.externalServiceId)
                }
                succeeded = true
            } else if (serviceAccessInformation != null && finalEntryPoints != null &&
                serviceAccessInformation.provisioningSessionType != ProvisioningSessionTypes.MS_UPLINK &&
                // clause 4.8.3.3 item 3: the Dynamic Policy of an implicit launch is instantiated before the Media Stream Handler
                (launch == null || instantiateLaunchPolicy(clientId, launch, serviceListEntry, finalEntryPoints[0]))
            ) {
                mediaEntryPointUrl = finalEntryPoints[0].locator
                // clause 4.9.2 of TS 26.512: a client metrics configuration in the manifest is used for the session
                val manifest = withContext(Dispatchers.IO) { fetchManifest(finalEntryPoints[0], mediaDeliverySessionId) }
                val manifestConfigurations = manifest?.let { ManifestMetricsConfiguration.parse(it.first) } ?: emptyList()
                // clause 10.5.1: the client data reporting for CMCD that the Media Player Entry declares goes to the Media Stream Handler
                val reportingOfManifest = manifest?.let { ClientDataReportingParser.parseAll(it.first, it.second) }
                val clientDataReporting = reportingOfManifest?.entries.orEmpty()
                if (manifestConfigurations.isNotEmpty()) {
                    val converted = ArrayList(manifestConfigurations.mapIndexed { index, c -> c.toClientConfiguration(index) })
                    serviceAccessInformation.clientMetricsReportingConfigurations = converted
                    clientsSessionData[clientId]?.manifestMetricsConfigurations = converted
                    manifestConfigurations.forEachIndexed { index, c ->
                        clientsSessionData[clientId]?.manifestGzip?.put(ManifestMetricsConfiguration.ID_PREFIX + index, c.gzip)
                    }
                }
                // sliceScope and dataNetworkName of the metrics configurations need what the platform tells about slices and data networks
                prepareSlicesAndDataNetworks(clientId, serviceAccessInformation)
                // steps 11 to 15, 22 and 23 of clause 8.1 of TS 26.501: edge resources are discovered before the media transfer; a failure leaves the session as it is
                withContext(Dispatchers.IO) { edgeController.discover(clientId, serviceAccessInformation, mediaEntryPointUrl) }
                // clause 4.6.2.5 of TS 26.501: a service that is also distributed via eMBMS makes the Media Session Handler invoke the MBMS Client
                // (a client that prefers unicast does not use it: clause 5.10.5.1 of TS 26.501, the user preferences)
                mbmsController.update(clientId, serviceAccessInformation.streamingAccess?.takeIf { deliveryNetworkPolicy.broadcastAllowed(clientId) })
                // clause 4.13 of TS 26.512: the manifest request goes to the MBMS Client when the service is an MBMS User Service, otherwise to the 5GMSd AS over M4d
                val mbmsManifest = withContext(Dispatchers.IO) { mbmsController.manifestOf(clientId, finalEntryPoints[0].contentType) }
                // clause 4.9.2.5 of TS 26.501: a service that is also distributed via MBS makes the Media Session Handler invoke the MBS Client
                mbsController.update(clientId, serviceAccessInformation.streamingAccess)
                // clause 4.14 of TS 26.512: likewise the manifest request goes to the Media Server in the MBSTF Client when the service is an MBS User Service
                // (the MBMS Client first, when both hold it)
                val hostedManifest = mbmsManifest ?: withContext(Dispatchers.IO) { mbsController.manifestOf(clientId, finalEntryPoints[0].locator) }
                val playbackEntryPoints = if (hostedManifest == null) finalEntryPoints else
                    ArrayList(finalEntryPoints).also { it[0] = it[0].copy(locator = hostedManifest) }
                notifiedEntryPointUrl = hostedManifest
                // clause 4.14 of TS 26.512: what the Media Stream Handler is told here is what it is told again when the service gains or loses its MBS User Service
                mbsController.manifestAnnounced(clientId, hostedManifest)
                val consumptionRequest =
                    consumptionReportingController.getConsumptionRequest(
                        serviceAccessInformation
                    )
                // clause 5.5.2 of TS 26.501, step 8a: the configuration that the RAN delivered applies to this session when its determination says so
                qoeMetricsReportingController.addRanConfigurations(
                    clientId, serviceAccessInformation, mbsController.communicationServiceTypes(clientId), mediaEntryPointUrl
                )
                val qoeMetricsRequests =
                    qoeMetricsReportingController.getQoeMetricsRequests(clientId, serviceAccessInformation, mediaEntryPointUrl)
                // clause 5.10.4 of TS 26.501, step 8: the MBMS Client collects the metrics of the configurations (when the service runs on it)
                applyMbmsMetrics(clientId, serviceAccessInformation, mediaEntryPointUrl)
                val mediaStreamingSessionIdentifier = utils.generateUuidToHexBinary()
                val playbackRequest =
                    PlaybackRequest(
                        playbackEntryPoints,
                        consumptionRequest,
                        qoeMetricsRequests,
                        mediaStreamingSessionIdentifier,
                        mediaDeliverySessionId,
                        serviceListEntry.name.ifEmpty { null },
                        launch?.deliveryProtocols,
                        launch?.multipathMode,
                        launch?.clientDataReportingMode,
                        clientDataReporting.takeIf { it.isNotEmpty() }?.let { ArrayList(it) },
                        reportingOfManifest?.context,
                        // step 24 of clause 8.1 of TS 26.501: the host name of the Media Entry Point resolves to the EAS instance that was selected
                        edgeController.hostRecordsOf(clientId, mediaEntryPointUrl)
                    )
                val responseBundle = Bundle()
                responseBundle.putParcelable("playbackRequest", playbackRequest)
                outgoingMessageHandler.sendMessage(
                    SessionHandlerMessageTypes.TRIGGER_PLAYBACK,
                    responseBundle,
                    responseMessenger
                )
                qoeMetricsReportingController.initializeReporting(
                    clientId,
                    serviceAccessInformation,
                    mediaEntryPointUrl
                )
                qoeMetricsReportingController.startCmcdLocationUpdates(clientId, serviceAccessInformation, mediaEntryPointUrl)
                // clause 5.3.2.3: connect to the notification channel the Media AF nominates
                serviceAccessInformation.notificationURL?.let {
                    notificationChannelController.connect(clientId, it, serviceListEntry.externalServiceId)
                }
                succeeded = true
            }
        } catch (e: Exception) {
            Log.e(TAG, "The media delivery session cannot be started: " + e.message)
        }

        val status = GeneralSessionStatus.after(
            serviceListEntry.name.ifEmpty { serviceListEntry.externalServiceId },
            mediaEntryPointUrl,
            succeeded
        )
        clientsSessionData[clientId]?.generalStatus = status
        val notification = Bundle()
        notification.putString(
            SessionHandlerBundleKeys.MEDIA_DELIVERY_SESSION_IDENTIFIER,
            mediaDeliverySessionId
        )
        if (succeeded) {
            notification.putString(SessionHandlerBundleKeys.MEDIA_ENTRY_POINT_URL, notifiedEntryPointUrl ?: mediaEntryPointUrl)
            outgoingMessageHandler.sendNotification(
                SessionHandlerEvents.Notification.SESSION_HANDLING_ACTIVATED,
                notification,
                responseMessenger
            )
        } else {
            outgoingMessageHandler.sendNotification(
                SessionHandlerEvents.Error.ERROR_SESSION_HANDLING,
                notification,
                responseMessenger
            )
        }
        return succeeded
    }

    /**
     * Upon successful session establishment the Media Session Handler triggers the Media Streamer to begin uplink media streaming (TS 26.512
     * V19.3.0 clause 5.1), as it triggers the Media Player with the PlaybackRequest: the StreamingRequest has the Media Streamer Entries that the
     * Service Access Information offers (or the one that the application named), the identifier of the media delivery session, the content
     * identifier, the client metrics reporting configurations, the dynamic policy invocation configuration and the network assistance configuration of
     * the Service Access Information (the uplink metrics reporting, QoS policy and AF-based network assistance information that clause 5.1 says is
     * passed on to the Media Streamer) and the content delivery preferences of the 3GPP Service URL. The Media Streamer chooses the entry it can use. Implementation choice, text silent (the M7u API is for further study): the
     * Media Session Handler collects no metrics of its own for the session, so nothing is initialised for the reporting of metrics.
     */
    private fun triggerMediaStreamer(
        clientId: Int,
        serviceListEntry: ServiceListEntry,
        serviceAccessInformation: com.fivegmag.a5gmscommonlibrary.models.ServiceAccessInformation,
        entryPoints: ArrayList<EntryPoint>,
        mediaDeliverySessionId: String?,
        launch: ImplicitLaunch?,
        responseMessenger: Messenger?
    ) {
        val streamingRequest = StreamingRequest(
            entryPoints,
            checkNotNull(mediaDeliverySessionId) { "no media delivery session for client $clientId" },
            serviceListEntry.name.ifEmpty { null },
            qoeMetricsReportingController.getQoeMetricsRequests(clientId, serviceAccessInformation, entryPoints[0].locator),
            launch?.deliveryProtocols,
            launch?.multipathMode,
            serviceAccessInformation.dynamicPolicyInvocationConfiguration,
            serviceAccessInformation.networkAssistanceConfiguration
        )
        val bundle = Bundle()
        bundle.putParcelable(SessionHandlerBundleKeys.STREAMING_REQUEST, streamingRequest)
        outgoingMessageHandler.sendMessage(SessionHandlerMessageTypes.TRIGGER_STREAMING, bundle, responseMessenger)
    }

    /** The metrics that the MBMS Client collects follow the client metrics reporting configurations in force (clause 5.10.4 of TS 26.501, steps 8 and 10) */
    private fun applyMbmsMetrics(clientId: Int, serviceAccessInformation: com.fivegmag.a5gmscommonlibrary.models.ServiceAccessInformation?, mediaEntryPointUrl: String?) {
        val (metrics, intervalSeconds) = qoeMetricsReportingController.metricsForMbmsClient(clientId, serviceAccessInformation, mediaEntryPointUrl)
        mbmsController.metrics(clientId, metrics, intervalSeconds)
    }

    var context: android.content.Context? = null
    private var dataNetworkRequestTimeout = 5000

    private suspend fun prepareSlicesAndDataNetworks(clientId: Int, sai: com.fivegmag.a5gmscommonlibrary.models.ServiceAccessInformation) {
        val ctx = context ?: return
        val configurations = sai.clientMetricsReportingConfigurations ?: return
        val session = clientsSessionData[clientId] ?: return
        if (configurations.any { !it.sliceScope.isNullOrEmpty() }) {
            session.availableSlices = com.fivegmag.a5gmsmediasessionhandler.controller.PlatformNetworks.slices(ctx)
        }
        for (name in configurations.mapNotNull { it.dataNetworkName }.map { it.lowercase() }.distinct()) {
            val selection = com.fivegmag.a5gmsmediasessionhandler.controller.DataNetwork.select(name)
            if (selection is com.fivegmag.a5gmsmediasessionhandler.controller.DataNetwork.Selection.Capability) {
                session.dataNetworks[name] = com.fivegmag.a5gmsmediasessionhandler.controller.PlatformNetworks.network(ctx, selection.capability, dataNetworkRequestTimeout)
            }
        }
    }

    /** The manifest of a DASH Media Entry Point and its URL after any redirects (for its metrics configurations and client data reporting); null for another kind of entry point */
    private fun fetchManifest(entryPoint: EntryPoint, mediaDeliverySessionId: String?): Pair<String, String>? {
        val locator = entryPoint.locator
        val isDash = entryPoint.contentType == ContentTypes.DASH || locator.substringBefore('?').lowercase().endsWith(".mpd")
        if (!isDash || !(locator.startsWith("http://") || locator.startsWith("https://"))) return null
        return try {
            val builder = okhttp3.Request.Builder().url(locator)
            // the request goes to the Media AS at reference point M4: it cites the media delivery session like the requests of the Media Stream Handler (clause 10.1A of TS 26.512)
            mediaDeliverySessionId?.let { builder.header(SessionIdentifierHeader.NAME, SessionIdentifierHeader.value(it)) }
            val request = builder.build()
            okHttpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) null else Pair(response.body?.string() ?: "", response.request.url.toString())
            }
        } catch (e: Exception) {
            Log.w(TAG, "The manifest cannot be read for its metrics configuration: " + e.message)
            null
        }
    }

    /** createMediaDeliverySession() (TS 26.510 V19.2.0 table 11.2.2.1-1); the reply carries the media delivery session identifier */
    private fun handleCreateMediaDeliverySession(msg: Message) {
        val bundle: Bundle = msg.data
        val clientId = ClientKey.of(msg)
        val responseMessenger = msg.replyTo
        val serviceId = bundle.getString(SessionHandlerBundleKeys.SERVICE_ID)
        // clause 5.4.2.1: an external service identifier shall be provided; without one no media delivery session is created and the Media AF
        // is not asked. The text defines no error code for it: the reply says that the creation did not succeed, with no media delivery session identifier
        if (serviceId.isNullOrBlank()) {
            Log.w(TAG, "createMediaDeliverySession: serviceId is mandatory")
            val refusal = Bundle()
            refusal.putBoolean("succeeded", false)
            outgoingMessageHandler.sendMessage(
                SessionHandlerMessageTypes.CREATE_MEDIA_DELIVERY_SESSION_REPLY,
                refusal,
                responseMessenger
            )
            return
        }
        val contentId = bundle.getString(SessionHandlerBundleKeys.CONTENT_ID)
        val entryPoint = bundle.getString(SessionHandlerBundleKeys.ENTRY_POINT)
        // the method gives only the URL of the Media Entry Point: its media type is taken from the name of the resource
        // clause 11.2.2.1: an entryPoint that indicates a Service Operation Point makes the Media Session Handler instantiate its Dynamic Policy (a
        // 3GPP Service URL that carries service-operation-point: implementation choice, text silent, see CR-023, open item O-6)
        val operationPointLaunch = ImplicitLaunch.indicatingServiceOperationPoint(entryPoint)
        val mediaEntryPoint = if (operationPointLaunch != null) operationPointLaunch.mediaEntryPoint else entryPoint
        val entryPoints = if (mediaEntryPoint != null) arrayListOf(EntryPoint(mediaEntryPoint, contentTypeOfUrl(mediaEntryPoint), null)) else null
        val serviceListEntry = ServiceListEntry(serviceId, contentId ?: "", entryPoints)
        val accessToken = bundle.getString(SessionHandlerBundleKeys.ACCESS_TOKEN)
        val domainNames = bundle.getStringArrayList(SessionHandlerBundleKeys.DOMAIN_NAMES) ?: emptyList<String>()
        val supplied = suppliedServiceAccessInformationOf(bundle)

        CoroutineScope(Dispatchers.Main).launch {
            val succeeded = startMediaDeliverySession(serviceListEntry, clientId, responseMessenger, accessToken, domainNames, operationPointLaunch, supplied)
            val reply = Bundle()
            reply.putString(
                SessionHandlerBundleKeys.MEDIA_DELIVERY_SESSION_IDENTIFIER,
                clientsSessionData[clientId]?.mediaDeliverySessionId
            )
            reply.putString(
                SessionHandlerBundleKeys.SESSION_HANDLING_STATE,
                clientsSessionData[clientId]?.generalStatus?.sessionHandlingState
            )
            reply.putBoolean("succeeded", succeeded)
            outgoingMessageHandler.sendMessage(
                SessionHandlerMessageTypes.CREATE_MEDIA_DELIVERY_SESSION_REPLY,
                reply,
                responseMessenger
            )
        }
    }

    private fun contentTypeOfUrl(url: String): String? {
        val path = url.substringBefore('?').lowercase()
        return when {
            path.endsWith(".mpd") -> ContentTypes.DASH
            path.endsWith(".m3u8") -> ContentTypes.HLS
            else -> null
        }
    }

    /**
     * Implicit service launch (TS 26.510 V19.2.0 clause 5.4.2.2, clause 6; TS 26.512 V19.3.0 clause 4.8.3) with the 3GPP Service URL of the message.
     * The media delivery session is the one of the sending client, as with createMediaDeliverySession(); the sender is also the Media Stream
     * Handler that the Media Session Handler invokes with the Media Entry Point. The reply carries only the HTTP status (clause 4.8.3.4); the
     * media delivery session identifier is not returned (clause 5.4.2.2). The entry by an intent filter (clause 4.8.3.1) is
     * launchServiceUrlByIntent().
     */
    private fun handleLaunchServiceUrl(msg: Message) {
        val clientId = ClientKey.of(msg)
        val responseMessenger = msg.replyTo
        val prepared = ImplicitLaunch.prepare(msg.data.getString(SessionHandlerBundleKeys.SERVICE_URL) ?: "")
        val launch = prepared.launch
        if (launch == null || clientsSessionData[clientId] == null) {
            if (launch != null) Log.w(TAG, "launchServiceUrl: the client has not registered")
            replyToLaunch(if (launch == null) prepared.status else ImplicitLaunch.STATUS_BAD_REQUEST, responseMessenger)
            return
        }
        runLaunch(clientId, launch, responseMessenger) { replyToLaunch(it, responseMessenger) }
    }

    // the invokers of the intent entry that have no Messenger of their own: their media delivery session has no client that sends messages
    private val anonymousClients = HashSet<Int>()

    /** Called when the last media delivery session of an anonymous invoker has ended, so that the service that keeps them alive can stop */
    var onAnonymousSessionsEnded: (() -> Unit)? = null

    /** Whether media delivery sessions of anonymous invokers are running: the service must not reset them */
    fun hasAnonymousSessions(): Boolean = anonymousClients.isNotEmpty()

    /**
     * The entry of a 3GPP Service URL by an intent filter (TS 26.512 V19.3.0 clause 4.8.3.1; the Media Session Handler is launched when an application
     * requests the URL). The intent names the invoker by the Messenger that the invoker registered (an unforgeable handle on its client context): the
     * launch then runs as for LAUNCH_SERVICE_URL of that client, with the same Media Stream Handler. An invoker with no registered Messenger is
     * anonymous: a URL that asks for a Media Stream Handler is run with the one client that has registered (a design choice, the text does not say
     * how to find one); with none or several registered it is refused with 501 and nothing is started. Otherwise only media session handling is initiated (clause 12.4, last paragraph), and the session ends after the period of
     * inactivity (clause 5.4.2.2). The HTTP status goes to onStatus (clause 4.8.3.4 names no code).
     */
    fun launchServiceUrlByIntent(serviceUrl: String, invoker: Messenger?, onStatus: (Int) -> Unit) {
        val prepared = ImplicitLaunch.prepare(serviceUrl)
        val launch = prepared.launch
        if (launch == null) {
            onStatus(prepared.status)
            return
        }
        if (invoker != null) {
            val clientId = clientsSessionData.entries.firstOrNull { it.value.messenger == invoker }?.key
            if (clientId == null) {
                Log.w(TAG, "The service URL intent names a Messenger that is not a registered client")
                onStatus(ImplicitLaunch.STATUS_BAD_REQUEST)
                return
            }
            runLaunch(clientId, launch, invoker, onStatus)
            return
        }
        if (launch.launchesMedia) {
            // clause 4.8.3.3 items 1 and 2: the Media Session Handler invokes the Media Stream Handler. The text does not say how an invoker without one
            // finds it; the choice is the narrowest: the one client that has registered. With none or several there is no handler that can be told apart
            // (a client declares no content type or profile), so the URL is refused and nothing is started.
            val handlers = clientsSessionData.keys.filter { it !in anonymousClients }
            val handler = handlers.singleOrNull()?.let { clientsSessionData[it] }
            if (handler == null) {
                onStatus(ImplicitLaunch.STATUS_NOT_IMPLEMENTED)
                return
            }
            runLaunch(handlers.single(), launch, handler.messenger, onStatus)
            return
        }
        // the events of the session have no recipient: this Messenger drops them
        val anonymousMessenger = Messenger(Handler(Looper.getMainLooper()))
        val clientId = Objects.hash("service-url-intent", UUID.randomUUID().toString())
        clientsSessionData[clientId] = ClientSessionData(anonymousMessenger)
        anonymousClients.add(clientId)
        runLaunch(clientId, launch, anonymousMessenger) { status ->
            if (status >= 400) releaseAnonymousClient(clientId)
            onStatus(status)
        }
    }

    private fun releaseAnonymousClient(clientId: Int) {
        if (!anonymousClients.remove(clientId)) return
        clientsSessionData.remove(clientId)
        if (anonymousClients.isEmpty()) onAnonymousSessionsEnded?.invoke()
    }

    /** The launch of the 3GPP Service URL for the client; onStatus gets the HTTP status for the invoker (clause 4.8.3.4) when it is known */
    private fun runLaunch(clientId: Int, launch: ImplicitLaunch, responseMessenger: Messenger?, onStatus: (Int) -> Unit) {
        // clause 4.8.3.2: the Media AF is the one that af-host-address (or the default host name) names
        serviceAccessInformationController.setM5Endpoint(clientId, launch.m5BaseUrl)
        val entryPoints = launch.mediaEntryPoint?.let { arrayListOf(EntryPoint(it, contentTypeOfUrl(it), null)) }
        val serviceListEntry = ServiceListEntry(launch.externalServiceId, launch.contentId ?: "", entryPoints)

        CoroutineScope(Dispatchers.Main).launch {
            val succeeded = startMediaDeliverySession(serviceListEntry, clientId, responseMessenger, launch.accessToken, emptyList(), launch)
            val session = clientsSessionData[clientId]
            // a launch that fails leaves nothing running; the status is the answer (clause 4.8.3.4)
            if (!succeeded && session != null) terminateMediaDeliverySession(clientId, session, session.mediaDeliverySessionId, null)
            if (succeeded) inactivityWatch.watch(clientId)
            onStatus(if (succeeded) ImplicitLaunch.STATUS_OK else launch.failureStatus)
        }
    }

    private fun replyToLaunch(status: Int, messenger: Messenger?) {
        outgoingMessageHandler.sendMessage(
            SessionHandlerMessageTypes.LAUNCH_SERVICE_URL_REPLY,
            mapOf<String, Any?>(SessionHandlerBundleKeys.HTTP_RESPONSE_CODE to status).toBundle(),
            messenger
        )
    }

    /**
     * Clause 4.8.3.3 item 3: the Dynamic Policy of the service-operation-point (with the estimated-volume, a Background Data Transfer policy) by the
     * procedures of clause 4.7.3, which DynamicPolicyService carries out. It follows the Media Entry Point, whose Media AS the policy applies to.
     * Returns whether the Media Stream Handler may be instantiated; no service-operation-point is nothing to do.
     */
    private suspend fun instantiateLaunchPolicy(clientId: Int, launch: ImplicitLaunch, serviceListEntry: ServiceListEntry, entryPoint: EntryPoint): Boolean {
        val reference = launch.serviceOperationPoint ?: return true
        val session = clientsSessionData[clientId] ?: return false
        // the service of the media delivery session is found by the general status, which holds the Media Entry Point until the session has started
        session.generalStatus = GeneralSessionStatus.after(serviceListEntry.name.ifEmpty { serviceListEntry.externalServiceId }, entryPoint.locator, true)
        val service = dynamicPolicyController.serviceOf(clientId, session.mediaDeliverySessionId) ?: return false
        val activated = withContext(Dispatchers.IO) { service.activate(reference, launch.estimatedVolume) } != null
        if (!activated) Log.w(TAG, "The Dynamic Policy of the implicit launch was not instantiated: ${service.lastFailure}")
        return activated
    }

    /** The client of an implicitly launched media delivery session was inactive for the period (clause 5.4.2.2): the session ends unless media is being consumed */
    private fun handleInactiveClient(clientId: Int) {
        val session = clientsSessionData[clientId] ?: return
        if (session.generalStatus == null) return
        if (ImplicitLaunch.isConsuming(session.playbackState)) {
            inactivityWatch.watch(clientId)
            return
        }
        Log.i(TAG, "Client $clientId was inactive: the implicitly launched media delivery session ends")
        terminateMediaDeliverySession(clientId, session, session.mediaDeliverySessionId, session.messenger)
        releaseAnonymousClient(clientId)
    }

    /** destroyMediaDeliverySession() (table 11.2.2.2-1): release the session and send SESSION_HANDLING_TERMINATED */
    private fun handleDestroyMediaDeliverySession(msg: Message) {
        val clientId = ClientKey.of(msg)
        val identifier = msg.data.getString(SessionHandlerBundleKeys.MEDIA_DELIVERY_SESSION_IDENTIFIER)
        val session = clientsSessionData[clientId]
        if (session == null || session.generalStatus == null || session.mediaDeliverySessionId != identifier) {
            Log.w(TAG, "destroyMediaDeliverySession: no media delivery session [$identifier]")
            return
        }
        terminateMediaDeliverySession(clientId, session, identifier, msg.replyTo ?: session.messenger)
    }

    /** Release the media delivery session of the client; SESSION_HANDLING_TERMINATED goes to the messenger if there is one */
    private fun terminateMediaDeliverySession(clientId: Int, session: ClientSessionData, identifier: String?, notifyTo: Messenger?) {
        val mediaEntryPointUrl = session.generalStatus?.mediaEntryPointUrl
        handlePlaybackStateEnded(clientId)
        resetClientSession(clientId)
        session.generalStatus = null
        if (notifyTo == null) return
        val notification = Bundle()
        notification.putString(SessionHandlerBundleKeys.MEDIA_DELIVERY_SESSION_IDENTIFIER, identifier)
        notification.putString(SessionHandlerBundleKeys.MEDIA_ENTRY_POINT_URL, mediaEntryPointUrl)
        outgoingMessageHandler.sendNotification(
            SessionHandlerEvents.Notification.SESSION_HANDLING_TERMINATED,
            notification,
            notifyTo
        )
    }

    /** The general status of table 11.2.3-1 for one media delivery session */
    private fun handleGetSessionStatus(msg: Message) {
        val clientId = ClientKey.of(msg)
        val identifier = msg.data.getString(SessionHandlerBundleKeys.MEDIA_DELIVERY_SESSION_IDENTIFIER)
        val session = clientsSessionData[clientId]
        val reply = Bundle()
        reply.putString(SessionHandlerBundleKeys.MEDIA_DELIVERY_SESSION_IDENTIFIER, identifier)
        val status = session?.generalStatus
        if (session != null && status != null && session.mediaDeliverySessionId == identifier) {
            reply.putString(SessionHandlerBundleKeys.CONTENT_IDENTIFIER, status.contentIdentifier)
            reply.putString(SessionHandlerBundleKeys.SESSION_HANDLING_STATE, status.sessionHandlingState)
        }
        outgoingMessageHandler.sendMessage(
            SessionHandlerMessageTypes.GET_SESSION_STATUS_REPLY,
            reply,
            msg.replyTo ?: session?.messenger
        )
    }

    /** UPDATE_MANIFEST_LOCATION: the Media Stream Handler is to request the manifest of the media delivery session from the location that the message says */
    private fun sendManifestLocation(session: ClientSessionData, location: MbsController.ManifestLocation) {
        val message = Bundle()
        message.putString(SessionHandlerBundleKeys.MEDIA_DELIVERY_SESSION_IDENTIFIER, session.mediaDeliverySessionId)
        message.putString(SessionHandlerBundleKeys.MANIFEST_URL, location.manifestUrl)
        location.hostedManifestUrl?.let { message.putString(SessionHandlerBundleKeys.HOSTED_MANIFEST_URL, it) }
        outgoingMessageHandler.sendMessage(SessionHandlerMessageTypes.UPDATE_MANIFEST_LOCATION, message, session.messenger)
    }

    /** STREAMING_ACCESS_UPDATED (table 11.2.3-2): the update of the Service Access Information changed the streaming access */
    /** ERROR_SESSION_HANDLING (table 11.2.3-3) for a media delivery session whose access the Media AF refuses */
    /**
     * The redirect of the Media AF for the authorisation, forwarded to the application (clause 6.3.3.3 of TS 26.501 V19.4.0, step 3): ERROR_SESSION_HANDLING
     * with the URL in AUTHORISATION_REDIRECT_URL (implementation choice, the specification is silent about the event and the payload)
     */
    internal fun forwardAuthorisationRedirect(clientId: Int, url: String) = notifySessionHandlingError(clientId, url)

    private fun notifySessionHandlingError(clientId: Int, redirectUrl: String? = null) {
        val session = clientsSessionData[clientId] ?: return
        val notification = Bundle()
        notification.putString(
            SessionHandlerBundleKeys.MEDIA_DELIVERY_SESSION_IDENTIFIER,
            session.mediaDeliverySessionId
        )
        redirectUrl?.let { notification.putString(SessionHandlerBundleKeys.AUTHORISATION_REDIRECT_URL, it) }
        outgoingMessageHandler.sendNotification(
            SessionHandlerEvents.Error.ERROR_SESSION_HANDLING,
            notification,
            session.messenger
        )
    }

    internal fun notifyStreamingAccessUpdated(clientId: Int, streamingAccess: StreamingAccess) {
        val session = clientsSessionData[clientId] ?: return
        if (session.generalStatus == null) return
        mbmsController.update(clientId, streamingAccess.takeIf { deliveryNetworkPolicy.broadcastAllowed(clientId) })
        mbsController.update(clientId, streamingAccess)
        // step 19 of clause 5.12.5.1 of TS 26.501 (the Media Session Handler initiates MBS content reception) is the call above; step 20 (once the service is
        // ready the content delivered on MBS is used by the Media Player) and the other way round when the service leaves MBS: the manifest request follows
        session.generalStatus?.mediaEntryPointUrl?.let { entryPointUrl ->
            mbsController.manifestChange(clientId, entryPointUrl)?.let { sendManifestLocation(session, it) }
        }
        val notification = Bundle()
        notification.putString(
            SessionHandlerBundleKeys.MEDIA_DELIVERY_SESSION_IDENTIFIER,
            session.mediaDeliverySessionId
        )
        notification.putParcelable(SessionHandlerBundleKeys.STREAMING_ACCESS, streamingAccess)
        outgoingMessageHandler.sendNotification(
            SessionHandlerEvents.Notification.STREAMING_ACCESS_UPDATED,
            notification,
            session.messenger
        )
    }

    /** RTC_CLIENT_CONFIGURATION_UPDATED (table 11.2.3-2): the update of the Service Access Information changed the RTC Client configuration */
    internal fun notifyRtcClientConfigurationUpdated(clientId: Int, rtcClientConfiguration: RtcClientConfiguration) {
        val session = clientsSessionData[clientId] ?: return
        if (session.generalStatus == null) return
        val notification = Bundle()
        notification.putString(
            SessionHandlerBundleKeys.MEDIA_DELIVERY_SESSION_IDENTIFIER,
            session.mediaDeliverySessionId
        )
        notification.putParcelable(SessionHandlerBundleKeys.RTC_CLIENT_CONFIGURATION, rtcClientConfiguration)
        outgoingMessageHandler.sendNotification(
            SessionHandlerEvents.Notification.RTC_CLIENT_CONFIGURATION_UPDATED,
            notification,
            session.messenger
        )
    }

    /**
     * SET_DELIVERY_NETWORK_PREFERENCE: the user preference of the sender for the delivery network (see [DeliveryNetworkPolicy]). The service is activated or
     * deactivated at the MBS Client accordingly and the Media Stream Handler is told where the manifest is requested now when that changed; the answers of the
     * MBS Client come over the network, so this is done off the thread of the message.
     */
    private fun handleSetDeliveryNetworkPreference(msg: Message) {
        val clientId = ClientKey.of(msg)
        val preference = msg.data.getString(SessionHandlerBundleKeys.DELIVERY_NETWORK_PREFERENCE)
        CoroutineScope(Dispatchers.IO).launch {
            try {
                applyDeliveryNetworkPreference(clientId, preference)
            } catch (e: Exception) {
                Log.w(TAG, "The delivery network preference could not be applied: " + e.message)
            }
        }
    }

    /** Takes the preference of the client and brings the MBS Client and the manifest request in line with it; false when [preference] is not one of the values. Blocks on the network. */
    internal fun applyDeliveryNetworkPreference(clientId: Int, preference: String?): Boolean {
        if (!deliveryNetworkPolicy.set(clientId, preference)) {
            Log.w(TAG, "The delivery network preference $preference is not one of the values, it is ignored")
            return false
        }
        mbsController.preferenceChanged(clientId)
        val session = clientsSessionData[clientId] ?: return true
        session.generalStatus?.mediaEntryPointUrl?.let { entryPointUrl ->
            mbsController.manifestChange(clientId, entryPointUrl)?.let { sendManifestLocation(session, it) }
        }
        return true
    }

    private fun handleSetM5Endpoint(msg: Message) {
        serviceAccessInformationController.setM5Endpoint(msg)
    }

    private fun handleConsumptionReportMessage(msg: Message) {
        consumptionReportingController.handleConsumptionReportMessage(msg)
    }

    private fun handleReportQoeMetricsMessage(msg: Message) {
        qoeMetricsReportingController.handleQoeMetricsReportMessage(msg)
    }

    fun getIncomingMessenger(): Messenger {
        return incomingMessenger
    }

    fun initialize(configurationProperties: Properties) {
        consumptionReportingController =
            ConsumptionReportingController(
                clientsSessionData,
                retrofitBuilder,
                outgoingMessageHandler
            )
        consumptionReportingController.initialize()
        // the MBS Client of the device, reached through its local API (see LocalApiMbsClient); without the property the MBS Client is the one that the integrator installs
        configurationProperties.getProperty("mbsClientLocalApi")?.trim()?.takeIf { it.isNotEmpty() }?.let { MbsClients.current = LocalApiMbsClient(it) }
        // the delivery network of a client that gave no preference: AUTOMATIC (the MBS User Service whenever the service is available as one) or UNICAST
        configurationProperties.getProperty("deliveryNetworkPreference")?.trim()?.let {
            if (!deliveryNetworkPolicy.setDefault(it)) Log.w(TAG, "deliveryNetworkPreference $it is not one of the values, AUTOMATIC stays")
        }
        configurationProperties.getProperty("mbmsStartTimeout")?.toLongOrNull()?.takeIf { it >= 0 }?.let { mbmsController.startTimeoutMillis = it }
        configurationProperties.getProperty("maxStoredReports")?.toIntOrNull()?.let { consumptionReportingController.maxStoredReports = it }
        configurationProperties.getProperty("reportRetrySeconds")?.toLongOrNull()?.let { consumptionReportingController.retryDefaultSeconds = it }
        qoeMetricsReportingController =
            QoeMetricsReportingController(
                clientsSessionData,
                retrofitBuilder,
                outgoingMessageHandler
            )
        qoeMetricsReportingController.initialize()
        // the RAN-based metrics reporting: the notices of the configuration are switched on at the modem when a transport for it is installed; a RAN
        // configuration that is released ends the reporting that uses it
        qoeMetricsReportingController.ranMetrics = ranMetricsController
        ranMetricsController.onReleased = { qoeMetricsReportingController.ranConfigurationReleased(it) }
        configurationProperties.getProperty("ranReportRrcSegmentation")?.trim()?.let { ranMetricsController.rrcSegmentation = it.equals("true", ignoreCase = true) }
        if (ranMetricsController.start()) Log.i(TAG, "RAN-based metrics reporting: the modem delivers the metrics configuration")
        configurationProperties.getProperty("maxStoredReports")?.toIntOrNull()?.let { qoeMetricsReportingController.maxStoredReports = it }
        configurationProperties.getProperty("reportRetrySeconds")?.toLongOrNull()?.let { qoeMetricsReportingController.retryDefaultSeconds = it }
        sessionController =
            SessionController(
                clientsSessionData
            )
        sessionController.supportedProfiles = (configurationProperties.getProperty("supportedProfiles") ?: "")
            .split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        serviceAccessInformationController =
            ServiceAccessInformationController(clientsSessionData, retrofitBuilder)
        serviceAccessInformationController.initialize(configurationProperties)
        capifAuthorization.invoker = serviceAccessInformationController.capifInvoker
        // a report that the Media AF refuses with 401 invalid_token is sent again once with a new access token (RFC 6750 clause 3.1)
        consumptionReportingController.renewAccessToken = { serviceAccessInformationController.renewAccessToken(it) }
        qoeMetricsReportingController.renewAccessToken = { serviceAccessInformationController.renewAccessToken(it) }
        consumptionReportingController.hasClientCredentials = { serviceAccessInformationController.hasClientCredentials() }
        qoeMetricsReportingController.hasClientCredentials = { serviceAccessInformationController.hasClientCredentials() }
        configurationProperties.getProperty("cmcdLocationCheckSeconds")?.toLongOrNull()?.let { if (it > 0) qoeMetricsReportingController.cmcdLocationCheckMs = it * 1000L }
        configurationProperties.getProperty("dataNetworkRequestTimeout")?.toIntOrNull()?.let { dataNetworkRequestTimeout = it }
        qoeMetricsReportingController.currentCell = { context?.let { LocationFilter.currentCell(it) } }
        val locationMaxAgeMs = (configurationProperties.getProperty("locationMaxAgeSeconds")?.toLongOrNull() ?: 300L) * 1000L
        qoeMetricsReportingController.currentPosition = { context?.let { LocationFilter.currentPosition(it, locationMaxAgeMs) } }
        val civicResolver = context?.let { CivicLookup.Resolver(it) }
        qoeMetricsReportingController.civicAddressOf = { position -> civicResolver?.addressOf(position) }
        qoeMetricsReportingController.retrofitBuilderForNetwork = { network ->
            Retrofit.Builder()
                .addConverterFactory(GsonConverterFactory.create())
                .client(m5HttpClient.newBuilder().socketFactory(network.socketFactory).build())
        }
        dynamicPolicyController = DynamicPolicyController(clientsSessionData, retrofitBuilder, outgoingMessageHandler)
        dynamicPolicyController.initialize()
        dynamicPolicyController.endpoints = { context?.let { AndroidFlowEndpoints(it) } }
        networkAssistanceController = NetworkAssistanceController(clientsSessionData, retrofitBuilder, outgoingMessageHandler, dynamicPolicyController)
        // an M5 call that the Media AF refuses with 401 invalid_token is made again once with a new access token (RFC 6750 clause 3.1)
        dynamicPolicyController.renewAccessToken = { serviceAccessInformationController.renewAccessToken(it) }
        networkAssistanceController.renewAccessToken = { serviceAccessInformationController.renewAccessToken(it) }
        dynamicPolicyController.hasClientCredentials = { serviceAccessInformationController.hasClientCredentials() }
        networkAssistanceController.hasClientCredentials = { serviceAccessInformationController.hasClientCredentials() }
        networkAssistanceController.endpoints = dynamicPolicyController.endpoints
        dynamicPolicyController.ueLocation = { context?.let { LocationFilter.typedLocationOf(LocationFilter.currentCell(it)) } }
        networkAssistanceController.ueLocation = dynamicPolicyController.ueLocation
        serviceAccessInformationController.onStreamingAccessUpdated = ::notifyStreamingAccessUpdated
        qoeMetricsReportingController.onMetricsConfigurationsChanged = { clientId, sai ->
            applyMbmsMetrics(clientId, sai, clientsSessionData[clientId]?.generalStatus?.mediaEntryPointUrl)
        }
        serviceAccessInformationController.onRtcClientConfigurationUpdated = ::notifyRtcClientConfigurationUpdated
        serviceAccessInformationController.onNotificationUrlChanged = { clientId, url ->
            clientsSessionData[clientId]?.serviceAccessInformationSessionData?.cacheKey?.externalServiceId?.let {
                notificationChannelController.connect(clientId, url, it, keepSubTopics = true)
            }
        }
        serviceAccessInformationController.onAccessDenied = { clientId -> notifySessionHandlingError(clientId) }
        serviceAccessInformationController.onAuthorisationRedirect = ::forwardAuthorisationRedirect
        serviceAccessInformationController.onProvisioningSessionEnded = { clientId ->
            clientsSessionData[clientId]?.let { session ->
                if (session.generalStatus != null) terminateMediaDeliverySession(clientId, session, session.mediaDeliverySessionId, session.messenger)
            }
        }
        notificationChannelController = NotificationChannelController(
            serviceAccessInformationController::handleNotifiedServiceAccessInformation,
            dynamicPolicyController::handleNotification,
            { clientId, session, _, entityTag -> networkAssistanceController.handleNotification(clientId, session, entityTag) }
        )
        notificationChannelController.initialize(configurationProperties)
        edgeController = EdgeController()
        edgeController.initialize(configurationProperties) { context }
        edgeApplicationClientController = EdgeApplicationClientController(clientsSessionData, outgoingMessageHandler, EdgeApplicationClients(edgeController))
        dynamicPolicyController.subscribeTopic = notificationChannelController::subscribe
        dynamicPolicyController.unsubscribeTopic = notificationChannelController::unsubscribe
        networkAssistanceController.subscribeTopic = notificationChannelController::subscribe
        networkAssistanceController.unsubscribeTopic = notificationChannelController::unsubscribe
    }
}
