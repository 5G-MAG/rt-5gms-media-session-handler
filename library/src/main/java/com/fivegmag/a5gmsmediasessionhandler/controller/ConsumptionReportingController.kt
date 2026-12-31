package com.fivegmag.a5gmsmediasessionhandler.controller

import com.fivegmag.a5gmsmediasessionhandler.network.citingSession
import android.os.Bundle
import android.os.Message
import android.util.Log
import com.fivegmag.a5gmscommonlibrary.consumptionReporting.ConsumptionRequest
import com.fivegmag.a5gmscommonlibrary.helpers.ContentTypes
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerBundleKeys
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerEvents
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerMessageTypes
import com.fivegmag.a5gmscommonlibrary.models.ClientConsumptionReportingConfiguration
import com.fivegmag.a5gmscommonlibrary.models.ServiceAccessInformation
import com.fivegmag.a5gmsmediasessionhandler.eventbus.ServiceAccessInformationUpdatedEvent
import com.fivegmag.a5gmsmediasessionhandler.models.ClientSessionData
import com.fivegmag.a5gmsmediasessionhandler.models.bearer
import com.fivegmag.a5gmsmediasessionhandler.models.ConsumptionReportingSessionData
import com.fivegmag.a5gmsmediasessionhandler.network.IConsumptionReportingApi
import com.fivegmag.a5gmsmediasessionhandler.service.OutgoingMessageHandler
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import org.json.JSONObject
import okhttp3.RequestBody
import org.greenrobot.eventbus.Subscribe
import org.greenrobot.eventbus.ThreadMode
import retrofit2.Call
import retrofit2.Response
import retrofit2.Retrofit
import java.util.Timer
import java.util.TimerTask

class ConsumptionReportingController(
    clientsSessionData: HashMap<Int, ClientSessionData>,
    private val retrofitBuilder: Retrofit.Builder,
    override val outgoingMessageHandler: OutgoingMessageHandler
) :
    ReportingController(
        clientsSessionData
    ) {

    companion object {
        const val TAG = "5GMS-ConsumptionReportingController"
    }

    // the consumption reporting user preferences (clauses 5.6.1 and 5.12.3 of TS 26.501): whether the user allows consumption reports to be sent, by client
    private val reportingAllowed = HashMap<Int, Boolean>()

    /** Whether the user of the client allows consumption reports to be sent: true until the Media Player says otherwise */
    fun reportingAllowedByUser(clientId: Int): Boolean = synchronized(reportingAllowed) { reportingAllowed[clientId] ?: true }

    /**
     * SET_CONSUMPTION_REPORTING_PREFERENCES: "The Media Player transmits consumption reporting user preferences to the Media Session Handler" (step 8 of
     * clause 5.6.1 and step 2 of clause 5.12.3 of TS 26.501). Implementation choice (the specification is silent): the preference is whether consumption
     * reports may be sent (the boolean CONSUMPTION_REPORTING_ENABLED); it holds for every media delivery session of the sender until it unregisters.
     */
    fun handleSetPreferences(msg: Message) {
        val bundle: Bundle = msg.data
        if (!bundle.containsKey(SessionHandlerBundleKeys.CONSUMPTION_REPORTING_ENABLED)) {
            Log.w(TAG, "The consumption reporting preferences name no preference, nothing changes")
            return
        }
        val enabled = bundle.getBoolean(SessionHandlerBundleKeys.CONSUMPTION_REPORTING_ENABLED)
        synchronized(reportingAllowed) { reportingAllowed[ClientKey.of(msg)] = enabled }
    }

    /** The client unregistered: its preferences end with it */
    fun clientGone(clientId: Int) {
        synchronized(reportingAllowed) { reportingAllowed.remove(clientId) }
    }

    fun handleConsumptionReportMessage(
        msg: Message
    ) {
        val bundle: Bundle = msg.data
        val consumptionReport: String? =
            bundle.getString("consumptionReport")
        val clientId = ClientKey.of(msg)

        if (clientsSessionData[clientId]?.serviceAccessInformationSessionData?.serviceAccessInformation?.clientConsumptionReportingConfiguration == null
            || clientsSessionData[clientId]?.consumptionReportingSessionData?.api == null
        ) {
            return
        }

        // a client that was not selected by samplePercentage sends no report (TS 26.510 V19.2.0 clause 5.3.6.2)
        if (clientsSessionData[clientId]?.consumptionReportingSessionData?.selected != true) {
            return
        }
        // nor does one whose user does not allow it
        if (!reportingAllowedByUser(clientId)) {
            return
        }

        // Reset the timer once we received a report; this is not an end and a new start of consumption reporting. Without a
        // reportingInterval there is no timer: the report of the end of consumption is the only one. After the end of the media
        // delivery session the timer stays disabled (startReportingTimer): the last report is submitted without it.
        val interval =
            clientsSessionData[clientId]?.serviceAccessInformationSessionData?.serviceAccessInformation?.clientConsumptionReportingConfiguration?.reportingInterval
        if (interval != null && interval > 0) {
            cancelReportingTimer(clientId)
            startReportingTimer(clientId, null)
        }

        val clientSessionData = clientsSessionData[clientId]
        // The ConsumptionReport requires the media delivery session identifier (TS 26.510 V19.2.0 table 9.6.3.1-1); the player side does not know it
        val reportWithSessionId: String? = consumptionReport?.let {
            JSONObject(it).put("sessionId", clientSessionData?.mediaDeliverySessionId).toString()
        }
        if (reportWithSessionId != null) postConsumptionReport(clientId, reportWithSessionId)
    }

    internal fun postConsumptionReport(clientId: Int, reportWithSessionId: String, afterTokenRenewal: Boolean = false) {
        val clientSessionData = clientsSessionData[clientId]
        val provisioningSessionId =
            clientSessionData?.serviceAccessInformationSessionData?.serviceAccessInformation?.provisioningSessionId
        val mediaType = ContentTypes.JSON.toMediaTypeOrNull()
        val requestBody: RequestBody = RequestBody.create(mediaType, reportWithSessionId)

        // clause 5.3.6.2: with several Media AF addresses, one is chosen at random for each submission
        val addresses = clientSessionData?.serviceAccessInformationSessionData?.serviceAccessInformation?.clientConsumptionReportingConfiguration?.serverAddresses
        if (addresses != null && addresses.size > 1) setReportingEndpoint(clientId)

        if (clientSessionData?.consumptionReportingSessionData?.api != null) {
            val call: Call<Void>? =
                clientSessionData.consumptionReportingSessionData.api!!.sendConsumptionReport(
                    provisioningSessionId,
                    bearer(clientSessionData.accessToken),
                    requestBody
                )

            // The answer belongs to the media delivery session that sent the report. When that session has ended and another one has begun, the
            // Media Session Handler no longer maintains the properties of the first one (clause 11.2.2.2 of TS 26.510): its answer is not credited to
            // the new session (last report, new report event, error event) and does not send the report again under the identifier of the new one
            val sessionAtPost = clientSessionData.mediaDeliverySessionId
            fun ofAnotherSession() = clientsSessionData[clientId]?.mediaDeliverySessionId != sessionAtPost

            call?.enqueue(object : retrofit2.Callback<Void?> {
                override fun onResponse(call: Call<Void?>, response: Response<Void?>) {
                    handleResponseCode(response, TAG)
                    if (ofAnotherSession()) return
                    if (response.isSuccessful) {
                        clientSessionData.consumptionReportingSessionData.lastReport = reportWithSessionId
                        notifyClient(clientId, SessionHandlerEvents.ConsumptionReporting.NEW_CONSUMPTION_REPORT)
                    } else if (!afterTokenRenewal && renewAndRetry(
                            clientId, response,
                            { postConsumptionReport(clientId, reportWithSessionId, true) },
                            { notifyError(clientId, provisioningSessionId, response.code(), response.message()) }
                        )
                    ) {
                        // handled: sent again with a new token, or the error is notified when none could be obtained
                    } else {
                        if (response.code() == 503) keepForLater(clientId, reportWithSessionId, response.headers()["Retry-After"])
                        notifyError(clientId, provisioningSessionId, response.code(), response.message())
                    }
                }

                override fun onFailure(call: Call<Void?>, t: Throwable) {
                    Log.d(TAG, "Error sending consumption report")
                    if (ofAnotherSession()) return
                    notifyError(clientId, provisioningSessionId, 0, t.message)
                }
            })
        }
    }

    /** The Media AF is not available (503): the report is stored and sent again later (TS 26.510 V19.2.0 clause 5.3.6.2) */
    private fun keepForLater(clientId: Int, report: String, retryAfter: String?) {
        val pending = clientsSessionData[clientId]?.consumptionReportingSessionData?.pending ?: return
        pending.limit = maxStoredReports
        pending.store(report)
        if (pending.retryTimer != null) return
        val timer = Timer()
        pending.retryTimer = timer
        timer.schedule(object : TimerTask() {
            override fun run() {
                pending.retryTimer = null
                pending.takeAll().forEach { postConsumptionReport(clientId, it) }
            }
        }, PendingReports.retryDelaySeconds(retryAfter, retryDefaultSeconds) * 1000)
    }

    /** ERROR_CONSUMPTION_REPORTING (table 11.5.2-3); the HTTP response code is 0 when there was no response */
    private fun notifyError(clientId: Int, provisioningSessionId: String?, httpResponseCode: Int, message: String?) {
        notifyClient(clientId, SessionHandlerEvents.Error.ERROR_CONSUMPTION_REPORTING) {
            putString(SessionHandlerBundleKeys.PROVISIONING_SESSION_ID, provisioningSessionId)
            putString(
                SessionHandlerBundleKeys.SERVER_ADDRESS,
                clientsSessionData[clientId]?.consumptionReportingSessionData?.reportingSelectedServerAddress
            )
            putInt(SessionHandlerBundleKeys.HTTP_RESPONSE_CODE, httpResponseCode)
            putString(SessionHandlerBundleKeys.ERROR_MESSAGE, message)
        }
    }

    /** The status of table 11.5.2-1: the most recently sent consumption report */
    fun handleGetConsumptionReportingStatus(msg: Message) {
        val clientId = ClientKey.of(msg)
        val reply = Bundle()
        reply.putString(
            SessionHandlerBundleKeys.MEDIA_DELIVERY_SESSION_IDENTIFIER,
            clientsSessionData[clientId]?.mediaDeliverySessionId
        )
        reply.putString(
            SessionHandlerBundleKeys.CONSUMPTION_REPORT,
            clientsSessionData[clientId]?.consumptionReportingSessionData?.lastReport
        )
        outgoingMessageHandler.sendMessage(
            SessionHandlerMessageTypes.GET_CONSUMPTION_REPORTING_STATUS_REPLY,
            reply,
            msg.replyTo ?: clientsSessionData[clientId]?.messenger
        )
    }

    fun getConsumptionRequest(serviceAccessInformation: ServiceAccessInformation?): ConsumptionRequest {
        val consumptionRequest = ConsumptionRequest()

        if (serviceAccessInformation?.clientConsumptionReportingConfiguration != null) {
            consumptionRequest.accessReporting =
                serviceAccessInformation.clientConsumptionReportingConfiguration!!.accessReporting
            // the property of the Service Access Information governs (table 9.2.3.1-1 of TS 26.510 V19.2.0); the configuration has none
            consumptionRequest.locationReporting = serviceAccessInformation.locationReporting
        }

        return consumptionRequest
    }

    private fun setReportingEndpoint(clientId: Int) {
        clientsSessionData[clientId]?.consumptionReportingSessionData?.reportingSelectedServerAddress =
            null
        val clientConsumptionReportingConfiguration: ClientConsumptionReportingConfiguration? =
            clientsSessionData[clientId]?.serviceAccessInformationSessionData?.serviceAccessInformation?.clientConsumptionReportingConfiguration

        val serverAddress = clientConsumptionReportingConfiguration?.let {
            selectReportingEndpoint(
                it.serverAddresses
            )
        }

        val retrofit = serverAddress?.let { retrofitBuilder.baseUrl(it).build().citingSession { clientsSessionData[clientId]?.mediaDeliverySessionId } }
        if (retrofit != null) {
            clientsSessionData[clientId]?.consumptionReportingSessionData?.api =
                retrofit.create(IConsumptionReportingApi::class.java)
            clientsSessionData[clientId]?.consumptionReportingSessionData?.reportingSelectedServerAddress =
                serverAddress
        }
    }

    override fun initializeReportingTimer(
        clientId: Int,
        delay: Long?
    ) {
        setReportingEndpoint(clientId)

        // Do not start the consumption reporting timer if we dont have an endpoint
        if (clientsSessionData[clientId]?.consumptionReportingSessionData?.api == null) {
            return
        }

        val clientConsumptionReportingConfiguration: ClientConsumptionReportingConfiguration? =
            clientsSessionData[clientId]?.serviceAccessInformationSessionData?.serviceAccessInformation?.clientConsumptionReportingConfiguration

        // the draw of samplePercentage is made once: it decides on every report of this media delivery session
        val selected = shouldReportAccordingToSamplePercentage(clientConsumptionReportingConfiguration?.samplePercentage)
        clientsSessionData[clientId]?.consumptionReportingSessionData?.selected = selected
        if (selected) activate(clientId)

        if (selected && clientConsumptionReportingConfiguration?.reportingInterval != null &&
            clientConsumptionReportingConfiguration.reportingInterval!! > 0
        ) {
            startReportingTimer(clientId, delay)
        } else if (selected && delay != null) {
            // without a reportingInterval the report of the start of consumption is still sent (TS 26.510 V19.2.0 clause 5.3.6.1)
            requestConsumptionReportFromClient(clientId)
        }
    }

    private fun startReportingTimer(
        clientId: Int,
        delay: Long? = null
    ) {

        // Endpoint not set
        if (clientsSessionData[clientId]?.consumptionReportingSessionData?.api == null) {
            setReportingEndpoint(clientId)
        }

        // When the media delivery session has come to an end the consumption reporting interval timer is disabled (clause 5.3.6.1 of TS 26.510), and
        // it stays so whatever asks for it: a report that arrives late, a change of the configuration that the Media AF notifies later
        if (sessionHasEnded(clientId)) {
            return
        }

        // Do nothing if the timer is already running
        if (clientsSessionData[clientId]?.consumptionReportingSessionData?.reportingTimer != null) {
            return
        }

        val clientConsumptionReportingConfiguration: ClientConsumptionReportingConfiguration =
            clientsSessionData[clientId]?.serviceAccessInformationSessionData?.serviceAccessInformation?.clientConsumptionReportingConfiguration
                ?: return
        // The interval is in seconds (clause 9.2.3.1 of TS 26.510): the milliseconds are computed in Long, an Int product wraps round for 2147484 s and more
        val reportingInterval =
            (clientConsumptionReportingConfiguration.reportingInterval ?: return).toLong() * 1000L
        if (reportingInterval <= 0) return
        val timer = Timer()
        var finalDelay = delay
        if (finalDelay == null) {
            finalDelay = reportingInterval
        }
        timer.scheduleAtFixedRate(
            object : TimerTask() {
                override fun run() {
                    requestConsumptionReportFromClient(
                        clientId
                    )
                }
            },
            finalDelay,
            reportingInterval
        )
        clientsSessionData[clientId]?.consumptionReportingSessionData?.reportingTimer = timer
    }

    /** Consumption reporting is active from the draw that selects the client, with or without a timer */
    private fun activate(clientId: Int) {
        val data = clientsSessionData[clientId]?.consumptionReportingSessionData ?: return
        if (!data.active) {
            data.active = true
            notifyClient(clientId, SessionHandlerEvents.ConsumptionReporting.CONSUMPTION_REPORTING_ACTIVATED)
        }
    }

    fun requestConsumptionReportFromClient(
        clientId: Int
    ) {
        if (!reportingAllowedByUser(clientId)) return
        val bundle = Bundle()
        val locationReporting =
            clientsSessionData[clientId]?.serviceAccessInformationSessionData?.serviceAccessInformation?.locationReporting == true
        val accessReporting =
            clientsSessionData[clientId]?.serviceAccessInformationSessionData?.serviceAccessInformation?.clientConsumptionReportingConfiguration?.accessReporting == true
        val consumptionRequest =
            ConsumptionRequest(accessReporting, locationReporting)
        bundle.putParcelable(
            "consumptionRequest",
            consumptionRequest
        )
        val messenger = clientsSessionData[clientId]?.messenger
        if (messenger != null) {
            outgoingMessageHandler.sendMessage(
                SessionHandlerMessageTypes.GET_CONSUMPTION_REPORT,
                bundle,
                messenger
            )
        }
    }

    @Subscribe(threadMode = ThreadMode.MAIN)
    override fun handleServiceAccessInformationChanges(
        serviceAccessInformationUpdatedEvent: ServiceAccessInformationUpdatedEvent
    ) {
        val previousClientConsumptionReportingConfiguration =
            serviceAccessInformationUpdatedEvent.previousServiceAccessInformation?.clientConsumptionReportingConfiguration
        val updatedClientConsumptionReportingConfiguration =
            serviceAccessInformationUpdatedEvent.updatedServiceAccessInformation?.clientConsumptionReportingConfiguration

        // the first Service Access Information of the session is handled when the session starts
        if (serviceAccessInformationUpdatedEvent.previousServiceAccessInformation == null) {
            return
        }
        if (previousClientConsumptionReportingConfiguration == null && updatedClientConsumptionReportingConfiguration == null) {
            return
        }

        val clientId = serviceAccessInformationUpdatedEvent.clientId

        // the configuration has been removed: deactivate the consumption reporting procedure (TS 26.510 V19.2.0 clause 5.3.6.1)
        if (updatedClientConsumptionReportingConfiguration == null) {
            stopReportingTimer(clientId)
            clientsSessionData[clientId]?.consumptionReportingSessionData?.let {
                it.reportingSelectedServerAddress = null
                it.api = null
                it.selected = false
            }
            return
        }

        // the configuration has been added: activate the procedure, for a session that is already running; one that has not started
        // reporting yet activates it with the rest
        if (previousClientConsumptionReportingConfiguration == null) {
            if (clientsSessionData[clientId]?.initializedSession == true) {
                updatePlaybackConsumptionReportingConfiguration(clientId, updatedClientConsumptionReportingConfiguration, serviceAccessInformationUpdatedEvent.updatedServiceAccessInformation?.locationReporting == true)
                initializeReportingTimer(clientId, null)
            }
            return
        }

        // location or access reporting has changed update the representation in the Media Stream Handler
        if (previousClientConsumptionReportingConfiguration.accessReporting != updatedClientConsumptionReportingConfiguration.accessReporting || serviceAccessInformationUpdatedEvent.previousServiceAccessInformation.locationReporting != serviceAccessInformationUpdatedEvent.updatedServiceAccessInformation?.locationReporting) {
            updatePlaybackConsumptionReportingConfiguration(
                clientId,
                updatedClientConsumptionReportingConfiguration,
                serviceAccessInformationUpdatedEvent.updatedServiceAccessInformation?.locationReporting == true
            )
        }

        // if the list of endpoints is empty we stop reporting. No need to check anything else
        if (updatedClientConsumptionReportingConfiguration.serverAddresses.isEmpty()) {
            stopReportingTimer(clientId)
            clientsSessionData[clientId]?.consumptionReportingSessionData?.reportingSelectedServerAddress =
                null
            clientsSessionData[clientId]?.consumptionReportingSessionData?.api = null
            return
        }

        // the currently used reporting endpoint has been removed from the list. Pick a new one
        if (!updatedClientConsumptionReportingConfiguration.serverAddresses.contains(
                clientsSessionData[clientId]?.consumptionReportingSessionData?.reportingSelectedServerAddress
            )
        ) {
            setReportingEndpoint(clientId)
        }

        // clause 5.3.6.1: whenever the Client Consumption Reporting Configuration changes the decision is made again, with a new draw of
        // samplePercentage: the client is selected or not for the rest of the session
        if (previousClientConsumptionReportingConfiguration != updatedClientConsumptionReportingConfiguration) {
            val selected = shouldReportAccordingToSamplePercentage(updatedClientConsumptionReportingConfiguration.samplePercentage)
            clientsSessionData[clientId]?.consumptionReportingSessionData?.selected = selected
            if (selected) {
                // the procedure is activated for the client that the new draw selects, as it is deactivated for the one that it does not (a session that
                // has ended stays stopped, and one that has not started reporting activates it with the rest: the report of the start of consumption is
                // requested then, and no timer is armed before it)
                if (clientsSessionData[clientId]?.initializedSession == true) {
                    if (!sessionHasEnded(clientId)) activate(clientId)
                    startReportingTimer(clientId)
                }
            } else {
                stopReportingTimer(clientId)
            }
        }

        // updates of the reporting interval are handled automatically when stopping / starting the timer
    }

    private fun updatePlaybackConsumptionReportingConfiguration(
        clientId: Int,
        updatedClientConsumptionReportingConfiguration: ClientConsumptionReportingConfiguration,
        locationReporting: Boolean
    ) {
        val bundle = Bundle()
        val accessReporting =
            updatedClientConsumptionReportingConfiguration.accessReporting
        val consumptionRequest =
            ConsumptionRequest(accessReporting, locationReporting)
        bundle.putParcelable(
            "consumptionRequest",
            consumptionRequest
        )
        val messenger = clientsSessionData[clientId]?.messenger
        if (messenger != null) {
            outgoingMessageHandler.sendMessage(
                SessionHandlerMessageTypes.UPDATE_PLAYBACK_CONSUMPTION_REPORTING_CONFIGURATION,
                bundle,
                messenger
            )
        }
    }

    override fun resetClientSession(clientId: Int) {
        stopReportingTimer(clientId)
        clientsSessionData[clientId]?.consumptionReportingSessionData?.pending?.cancel()
        clientsSessionData[clientId]?.consumptionReportingSessionData =
            ConsumptionReportingSessionData()
    }

    override fun reset() {
        for (clientId in clientsSessionData.keys) {
            resetClientSession(clientId)
        }
        synchronized(reportingAllowed) { reportingAllowed.clear() }
    }

    override fun stopReportingTimer(
        clientId: Int
    ) {
        cancelReportingTimer(clientId)
        val data = clientsSessionData[clientId]?.consumptionReportingSessionData ?: return
        if (data.active) {
            data.active = false
            notifyClient(clientId, SessionHandlerEvents.ConsumptionReporting.CONSUMPTION_REPORTING_STOPPED)
        }
    }

    /** Cancel the timer without telling the client; returns whether one was running */
    private fun cancelReportingTimer(clientId: Int): Boolean {
        val data = clientsSessionData[clientId]?.consumptionReportingSessionData ?: return false
        val timer = data.reportingTimer ?: return false
        timer.cancel()
        data.reportingTimer = null
        return true
    }
}