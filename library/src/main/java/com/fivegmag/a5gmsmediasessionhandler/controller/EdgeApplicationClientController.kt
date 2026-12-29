package com.fivegmag.a5gmsmediasessionhandler.controller

import android.os.Bundle
import android.os.Message
import android.os.Messenger
import android.util.Log
import com.fivegmag.a5gmscommonlibrary.helpers.EdgeApplicationClientBundleKeys as Keys
import com.fivegmag.a5gmscommonlibrary.helpers.EdgeApplicationClientMessageTypes
import com.fivegmag.a5gmscommonlibrary.helpers.EecServices
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerBundleKeys
import com.fivegmag.a5gmscommonlibrary.models.EcsConfigurationInformation
import com.fivegmag.a5gmsmediasessionhandler.models.ClientSessionData
import com.fivegmag.a5gmsmediasessionhandler.service.OutgoingMessageHandler
import com.fivegmag.a5gmsmediasessionhandler.service.toBundle
import java.util.concurrent.Executors

/**
 * The messages of the EDGE-5 API of the EEC (clause 8.14.4 of TS 23.558): an operation arrives as a message of the Messenger of the Media
 * Session Handler, [EdgeApplicationClients] does the work, and the output goes to the Messenger that the message names in replyTo (the Messenger
 * that the client registered with without one) as the message of the same name with _REPLY. The binding is the one of the common library
 * (EdgeApplicationClientMessageTypes). A reply is SUCCEEDED true with the information elements of the successful response, or SUCCEEDED false with the
 * CAUSE of the failure response.
 */
class EdgeApplicationClientController(
    private val clientsSessionData: HashMap<Int, ClientSessionData>,
    private val outgoingMessageHandler: OutgoingMessageHandler,
    private val clients: EdgeApplicationClients
) : IController {
    companion object {
        const val TAG = "5GMS-EdgeApplicationClientController"
    }

    /** Where the operations run that ask servers and so must not block the Messenger of the Media Session Handler */
    var background: (Runnable) -> Unit = { task -> worker.execute(task) }
    private val worker = Executors.newSingleThreadExecutor { task -> Thread(task, "EdgeApplicationClients").also { it.isDaemon = true } }

    /** Eeec_ACRegistration_Request (clause 8.14.4.2.1) */
    fun handleAcRegistrationRequest(msg: Message) {
        val clientId = ClientKey.of(msg)
        val data: Bundle = msg.data
        data.classLoader = EcsConfigurationInformation::class.java.classLoader
        val request = AcRegistrationRequest(
            data.getString(Keys.AC_PROFILE),
            data.getString(Keys.SECURITY_CREDENTIALS),
            data.getString(Keys.EAS_CHARACTERISTICS),
            data.getStringArrayList(Keys.REQUESTED_EEC_SERVICES),
            data.getParcelableArrayList<EcsConfigurationInformation>(Keys.ECS_INFORMATION)
        )
        val answer = when (val outcome = clients.register(clientId, request)) {
            is EdgeAcOutcome.Success -> mapOf(
                SessionHandlerBundleKeys.SUCCEEDED to true,
                Keys.REGISTRATION_ID to outcome.value.registrationId,
                Keys.ALLOWED_EEC_SERVICES to ArrayList(outcome.value.allowedServices),
                Keys.EXPIRATION_TIME to outcome.value.expirationTime
            )
            is EdgeAcOutcome.Failure -> failure(outcome.cause)
        }
        reply(EdgeApplicationClientMessageTypes.AC_REGISTRATION_REQUEST_REPLY, answer, replyTo(msg, clientId))
    }

    /** Eeec_ACRegistration_Update (clause 8.14.4.2.2) */
    fun handleAcRegistrationUpdate(msg: Message) {
        val clientId = ClientKey.of(msg)
        val data: Bundle = msg.data
        data.classLoader = EcsConfigurationInformation::class.java.classLoader
        val request = AcRegistrationUpdateRequest(
            data.getString(Keys.REGISTRATION_ID),
            data.getString(Keys.SECURITY_CREDENTIALS),
            data.getString(Keys.AC_PROFILE),
            data.getString(Keys.EAS_CHARACTERISTICS),
            data.getStringArrayList(Keys.REQUESTED_EEC_SERVICES),
            data.getParcelableArrayList<EcsConfigurationInformation>(Keys.ECS_INFORMATION)
        )
        val answer = when (val outcome = clients.update(clientId, request)) {
            is EdgeAcOutcome.Success -> mapOf(
                SessionHandlerBundleKeys.SUCCEEDED to true,
                Keys.ALLOWED_EEC_SERVICES to ArrayList(outcome.value.allowedServices),
                Keys.EXPIRATION_TIME to outcome.value.expirationTime
            )
            is EdgeAcOutcome.Failure -> failure(outcome.cause)
        }
        reply(EdgeApplicationClientMessageTypes.AC_REGISTRATION_UPDATE_REPLY, answer, replyTo(msg, clientId))
    }

    /** Eeec_ACRegistration_Deregister (clause 8.14.4.2.3) */
    fun handleAcRegistrationDeregister(msg: Message) {
        val clientId = ClientKey.of(msg)
        val data: Bundle = msg.data
        val answer = when (val outcome = clients.deregister(clientId, data.getString(Keys.REGISTRATION_ID), data.getString(Keys.SECURITY_CREDENTIALS))) {
            is EdgeAcOutcome.Success -> mapOf<String, Any?>(SessionHandlerBundleKeys.SUCCEEDED to true)
            is EdgeAcOutcome.Failure -> failure(outcome.cause)
        }
        reply(EdgeApplicationClientMessageTypes.AC_REGISTRATION_DEREGISTER_REPLY, answer, replyTo(msg, clientId))
    }

    /** Eeec_EASDiscovery_Request (clause 8.14.4.3.1) */
    fun handleEasDiscoveryRequest(msg: Message) {
        val clientId = ClientKey.of(msg)
        val data: Bundle = msg.data
        val request = EasDiscoveryRequest(
            data.getString(Keys.AC_PROFILE),
            data.getString(Keys.SECURITY_CREDENTIALS),
            data.getString(Keys.EAS_CHARACTERISTICS)
        )
        val replyTo = replyTo(msg, clientId)
        background(Runnable {
            val answer = try {
                when (val outcome = clients.discoverEas(clientId, request)) {
                    is EdgeAcOutcome.Success -> mapOf<String, Any?>(SessionHandlerBundleKeys.SUCCEEDED to true, Keys.DISCOVERED_EAS to outcome.value)
                    is EdgeAcOutcome.Failure -> failure(outcome.cause)
                }
            } catch (e: Exception) {
                failure("The EAS discovery failed: " + e.message)
            }
            reply(EdgeApplicationClientMessageTypes.EAS_DISCOVERY_REQUEST_REPLY, answer, replyTo)
        })
    }

    /** Eeec_UEId_Request (clause 8.14.4.6.1) */
    fun handleUeIdRequest(msg: Message) {
        val clientId = ClientKey.of(msg)
        val data: Bundle = msg.data
        val request = UeIdRequest(data.getString(Keys.SECURITY_CREDENTIALS), data.getStringArrayList(Keys.EAS_IDS))
        val replyTo = replyTo(msg, clientId)
        background(Runnable {
            val answer = try {
                when (val outcome = clients.requestUeIds(clientId, request)) {
                    is EdgeAcOutcome.Success -> mapOf<String, Any?>(SessionHandlerBundleKeys.SUCCEEDED to true, Keys.UE_IDS to ArrayList(outcome.value))
                    is EdgeAcOutcome.Failure -> failure(outcome.cause)
                }
            } catch (e: Exception) {
                failure("The UE ID request failed: " + e.message)
            }
            reply(EdgeApplicationClientMessageTypes.UE_ID_REQUEST_REPLY, answer, replyTo)
        })
    }

    /** Eeec_ACRTrigger_Request (clause 8.14.4.4.1) */
    fun handleAcrTriggerRequest(msg: Message) {
        val clientId = ClientKey.of(msg)
        val data: Bundle = msg.data
        val request = AcrTriggerRequest(
            data.getString(Keys.AC_PROFILE),
            data.getString(Keys.SECURITY_CREDENTIALS),
            data.getString(Keys.REQUESTED_ACR_ACTION),
            data.getString(Keys.S_EAS_INFORMATION)
        )
        val answer = when (val outcome = clients.triggerAcr(clientId, request)) {
            is EdgeAcOutcome.Success -> mapOf<String, Any?>(SessionHandlerBundleKeys.SUCCEEDED to true)
            is EdgeAcOutcome.Failure -> failure(outcome.cause)
        }
        reply(EdgeApplicationClientMessageTypes.ACR_TRIGGER_REQUEST_REPLY, answer, replyTo(msg, clientId))
    }

    /**
     * Eeec_Services_Subscribe (clause 8.14.4.5.1): the response goes first; then the EEC executes the services on a thread of its own and sends the
     * notification of Eeec_Services_Notify (clause 8.14.4.5.2) to the Messenger of the subscription. The notification details of the request are the
     * Messenger that the message names in replyTo (the Messenger that the client registered with without one).
     */
    fun handleServicesSubscribe(msg: Message) {
        val clientId = ClientKey.of(msg)
        val data: Bundle = msg.data
        val request = ServicesSubscriptionRequest(
            data.getString(Keys.AC_PROFILE),
            data.getString(Keys.SECURITY_CREDENTIALS),
            data.getString(Keys.EAS_CHARACTERISTICS),
            data.getStringArrayList(Keys.REQUESTED_EEC_SERVICES),
            data.getString(Keys.EAS_DYNAMIC_INFORMATION_FILTERS)
        )
        val replyTo = replyTo(msg, clientId)
        val outcome = clients.subscribe(clientId, replyTo, request)
        val answer = when (outcome) {
            is EdgeAcOutcome.Success -> mapOf(
                SessionHandlerBundleKeys.SUCCEEDED to true,
                Keys.SUBSCRIPTION_ID to outcome.value.subscriptionId,
                Keys.CONFIRMED_EEC_SERVICES to ArrayList(outcome.value.confirmedServices),
                Keys.EXPIRATION_TIME to outcome.value.expirationTime
            )
            is EdgeAcOutcome.Failure -> failure(outcome.cause)
        }
        reply(EdgeApplicationClientMessageTypes.SERVICES_SUBSCRIBE_REPLY, answer, replyTo)
        if (outcome is EdgeAcOutcome.Success) executeServices(outcome.value.subscriptionId)
    }

    /**
     * Eeec_Services_UpdateSubscription (clause 8.14.4.5.3): the response goes first, then the EEC executes the services again. The Messenger that the
     * message names in replyTo is also the updated notification details; a message without one leaves the details as they were.
     */
    fun handleServicesUpdateSubscription(msg: Message) {
        val clientId = ClientKey.of(msg)
        val data: Bundle = msg.data
        val request = ServicesSubscriptionUpdateRequest(
            data.getString(Keys.SUBSCRIPTION_ID),
            data.getString(Keys.SECURITY_CREDENTIALS),
            data.getStringArrayList(Keys.REQUESTED_EEC_SERVICES),
            data.getString(Keys.EAS_CHARACTERISTICS),
            data.getStringArrayList(Keys.PREFERRED_ECSP_LIST),
            data.getString(Keys.EAS_DYNAMIC_INFORMATION_FILTERS)
        )
        val outcome = clients.updateSubscription(clientId, msg.replyTo, request)
        val answer = when (outcome) {
            is EdgeAcOutcome.Success -> mapOf(
                SessionHandlerBundleKeys.SUCCEEDED to true,
                Keys.SUBSCRIPTION_ID to request.subscriptionId,
                Keys.CONFIRMED_EEC_SERVICES to ArrayList(outcome.value.confirmedServices),
                Keys.EXPIRATION_TIME to outcome.value.expirationTime
            )
            is EdgeAcOutcome.Failure -> failure(outcome.cause)
        }
        reply(EdgeApplicationClientMessageTypes.SERVICES_UPDATE_SUBSCRIPTION_REPLY, answer, replyTo(msg, clientId))
        if (outcome is EdgeAcOutcome.Success) executeServices(request.subscriptionId!!)
    }

    /** Eeec_Services_Unsubscribe (clause 8.14.4.5.4) */
    fun handleServicesUnsubscribe(msg: Message) {
        val clientId = ClientKey.of(msg)
        val data: Bundle = msg.data
        val answer = when (val outcome = clients.unsubscribe(clientId, data.getString(Keys.SUBSCRIPTION_ID), data.getString(Keys.SECURITY_CREDENTIALS))) {
            is EdgeAcOutcome.Success -> mapOf<String, Any?>(SessionHandlerBundleKeys.SUCCEEDED to true)
            is EdgeAcOutcome.Failure -> failure(outcome.cause)
        }
        reply(EdgeApplicationClientMessageTypes.SERVICES_UNSUBSCRIBE_REPLY, answer, replyTo(msg, clientId))
    }

    /**
     * Step 4 of the subscription procedures: the services run on a thread of their own, and what they find is notified; then the EEC follows the
     * services at the Edge Enabler Server, and each event that it tells is notified as well (the EEC services notification, clause 8.14.4.5.2)
     */
    private fun executeServices(subscriptionId: String) {
        background(Runnable {
            try {
                clients.execute(subscriptionId)?.let { notifyAc(it) }
                clients.follow(subscriptionId) { notifyAc(it) }
            } catch (e: Exception) {
                Log.w(TAG, "The EEC services of the subscription $subscriptionId failed: " + e.message)
            }
        })
    }

    /** The notification names the service that it relates to by the key of its list of EAS profiles (table 8.14.3.14-1) */
    private fun notifyAc(notification: ServicesNotification) = reply(
        EdgeApplicationClientMessageTypes.SERVICES_NOTIFY,
        mapOf(
            Keys.SUBSCRIPTION_ID to notification.subscriptionId,
            (if (notification.service == EecServices.EAS_DYNAMIC_INFORMATION) Keys.EAS_DYNAMIC_INFORMATION_PROFILES else Keys.EAS_PROFILES) to notification.easProfiles
        ),
        notification.notificationDetails
    )

    private fun failure(cause: String) = mapOf<String, Any?>(SessionHandlerBundleKeys.SUCCEEDED to false, Keys.CAUSE to cause)

    private fun replyTo(msg: Message, clientId: Int): Messenger? = msg.replyTo ?: clientsSessionData[clientId]?.messenger

    private fun reply(type: Int, payload: Map<String, Any?>, messenger: Messenger?) {
        if (messenger == null) {
            Log.w(TAG, "The EDGE-5 message $type has no Messenger to answer to")
            return
        }
        outgoingMessageHandler.sendMessage(type, payload.toBundle(), messenger)
    }

    /** A client that unregisters from the Media Session Handler leaves no AC registration behind */
    fun unregisterClient(clientId: Int) = clients.unregisterClient(clientId)

    override fun resetClientSession(clientId: Int) {}

    override fun reset() = clients.reset()
}
