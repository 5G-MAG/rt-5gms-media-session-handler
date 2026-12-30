package com.fivegmag.a5gmsmediasessionhandler.controller

import android.os.Messenger
import android.util.Log
import com.fivegmag.a5gmscommonlibrary.helpers.AcrActions
import com.fivegmag.a5gmscommonlibrary.helpers.EecServices
import com.fivegmag.a5gmscommonlibrary.helpers.UeIdTypes
import com.fivegmag.a5gmscommonlibrary.models.EcsConfigurationInformation
import com.fivegmag.a5gmscommonlibrary.models.UeIdEntry
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** The output of an operation of the EDGE-5 API: the successful response, or the failure response with its cause (the information flows of clause 8.14.3 of TS 23.558) */
sealed class EdgeAcOutcome<out T> {
    data class Success<T>(val value: T) : EdgeAcOutcome<T>()
    data class Failure(val cause: String) : EdgeAcOutcome<Nothing>()
}

/** The AC registration request (table 8.14.3.2-1): the AC profile, the EAS characteristics and the ECS information as the application gave them */
data class AcRegistrationRequest(
    val acProfile: String?,
    val securityCredentials: String?,
    val easCharacteristics: String?,
    val requestedServices: List<String>?,
    val ecsInformation: List<EcsConfigurationInformation>?
)

/** The successful AC registration response (table 8.14.3.3-1) */
data class AcRegistrationResponse(val registrationId: String, val allowedServices: List<String>, val expirationTime: String? = null)

/** The AC registration update request (table 8.14.3.4-1): what the request does not carry stays as it was registered */
data class AcRegistrationUpdateRequest(
    val registrationId: String?,
    val securityCredentials: String?,
    val acProfile: String?,
    val easCharacteristics: String?,
    val requestedServices: List<String>?,
    val ecsInformation: List<EcsConfigurationInformation>?
)

/** The EAS discovery request (table 8.14.3.8-1): the AC profile and the EAS characteristics as the application gave them */
data class EasDiscoveryRequest(val acProfile: String?, val securityCredentials: String?, val easCharacteristics: String?)

/** The successful AC registration update response (table 8.14.3.5-1) */
data class AcRegistrationUpdateResponse(val allowedServices: List<String>, val expirationTime: String? = null)

/** The EEC services subscription request (table 8.14.3.12-1): the AC profile and the EAS characteristics as the application gave them */
data class ServicesSubscriptionRequest(
    val acProfile: String?,
    val securityCredentials: String?,
    val easCharacteristics: String?,
    val requestedServices: List<String>?,
    val easDynamicInformationFilters: String? = null
)

/** The ACR trigger request (table 8.14.3.10-1): the AC profile as the application gave it, the requested ACR action and the identifier of the S-EAS */
data class AcrTriggerRequest(val acProfile: String?, val securityCredentials: String?, val requestedAction: String?, val sEasInformation: String?)

/** The UE ID request (table 8.14.3.19-1): the EAS ID list as the application gave it */
data class UeIdRequest(val securityCredentials: String?, val easIds: List<String>?)

/** The successful EEC services subscription response (table 8.14.3.13-1) */
data class ServicesSubscriptionResponse(val subscriptionId: String, val confirmedServices: List<String>, val expirationTime: String? = null)

/**
 * The EEC services subscription update request (table 8.14.3.15-1): what the request does not carry stays as it was subscribed. The EAS discovery
 * filters are the EAS characteristics, and the preferred ECSP list is the one that the subscription request has in its AC profile.
 */
data class ServicesSubscriptionUpdateRequest(
    val subscriptionId: String?,
    val securityCredentials: String?,
    val requestedServices: List<String>?,
    val easCharacteristics: String?,
    val preferredEcsps: List<String>?,
    val easDynamicInformationFilters: String? = null
)

/** The successful EEC services subscription update response (table 8.14.3.16-1) */
data class ServicesSubscriptionUpdateResponse(val confirmedServices: List<String>, val expirationTime: String? = null)

/**
 * What the EEC holds for an EEC services subscription: the information of the request, parsed. The notification details, which say how the EEC
 * can notify the AC, are the Messenger of the AC.
 */
data class ServicesSubscription(
    val id: String,
    val owner: Int,
    val acProfile: JsonObject,
    val easCharacteristics: JsonArray?,
    val confirmedServices: List<String>,
    val notificationDetails: Messenger,
    val easDynamicInformationFilters: JsonArray? = null
)

/**
 * The EEC services notification (table 8.14.3.14-1): the subscription ID and the EAS profiles with their lifetimes, as a JSON array, of the service that the
 * notification relates to: EAS discovery or EAS dynamic information
 */
data class ServicesNotification(
    val subscriptionId: String,
    val notificationDetails: Messenger,
    val easProfiles: String,
    val service: String = EecServices.EAS_DISCOVERY
)

/** What the EEC holds for an AC registration: the information of the request, parsed */
data class AcRegistration(
    val id: String,
    val owner: Int,
    val sequence: Long,
    val acProfile: JsonObject,
    val easCharacteristics: JsonArray?,
    val requestedServices: List<String>,
    val ecsInformation: List<EcsConfigurationInformation>
)

/**
 * The EDGE-5 API of the EEC for the Application Client (clause 8.14 of TS 23.558): the operations on the information that the Application Clients
 * of the device give the EEC.
 *
 * Choices that the clause leaves open (the specification is silent):
 * - the check of the security credentials of the AC is that they are present, because clause 8.14.2.2.2 leaves the mechanisms of authentication and
 *   authorization between the AC and the EEC out of scope; a registration is found only by the client that made it (the owner), which is what
 *   the platform lets the EEC tell the Application Clients apart by;
 * - the EEC authorizes every AC for all the EEC services that it supports ([SUPPORTED_SERVICES]), whatever the AC required it to handle;
 * - a registration has no expiration time: the information element is optional, and the registration ends when the AC deregisters or its client
 *   unregisters from the Media Session Handler;
 * - the cause of a failure response is a text, because the clause gives no values for it;
 * - the EEC services subscription is for the services that the EEC handles: a subscription that has none of them fails, and the response confirms the
 *   ones that it handles; the subscription has no expiration time, and it ends when the AC unsubscribes or its client unregisters from the Media
 *   Session Handler; the EEC executes the EAS discovery service when the subscription is created, and notifies the AC when that finds EAS.
 */
class EdgeApplicationClients(private val edge: EdgeController) {
    companion object {
        /** The EEC services that this EEC handles: EAS discovery and EAS dynamic information. The ACR is not handled (it needs the EDGE-3 and EDGE-1 ACR procedures that this EEC does not have) */
        val SUPPORTED_SERVICES = listOf(EecServices.EAS_DISCOVERY, EecServices.EAS_DYNAMIC_INFORMATION)
        private val KNOWN_SERVICES = setOf(EecServices.EAS_DISCOVERY, EecServices.EAS_DYNAMIC_INFORMATION, EecServices.ACR)
        private const val TAG = "5GMS-EdgeApplicationClients"
        private const val AC_PROFILE_INVALID = "The AC profile is missing, is not a JSON object or has no acId"
        private const val DYNAMIC_FILTERS_MISSING = "The list of EAS dynamic information filters of the EAS dynamic information service is missing"
        private const val DYNAMIC_FILTERS_INVALID = "The EAS dynamic information filters are not a JSON array of objects with at least one element, each with the identifier of the EAS (eecId)"
        private const val EAS_CHARACTERISTICS_INVALID = "The EAS characteristics are not a JSON array of objects with at least one element"
    }

    private val registrations = ConcurrentHashMap<String, AcRegistration>()
    private val subscriptions = ConcurrentHashMap<String, ServicesSubscription>()
    private val watches = ConcurrentHashMap<String, List<EesWatch>>()
    private val sequence = AtomicLong()

    /** The registration of the client with this identifier, or null when there is none or when another client made it */
    fun registrationOf(owner: Int, registrationId: String): AcRegistration? = registrations[registrationId]?.takeIf { it.owner == owner }

    /** Eeec_ACRegistration_Request (clause 8.14.2.2.2): the EEC checks the credentials, validates the request, registers what it carries and answers */
    fun register(owner: Int, request: AcRegistrationRequest): EdgeAcOutcome<AcRegistrationResponse> {
        credentialsFailure(request.securityCredentials)?.let { return EdgeAcOutcome.Failure(it) }
        if (request.acProfile == null) return EdgeAcOutcome.Failure(AC_PROFILE_INVALID)
        val information = validate(request.acProfile, request.easCharacteristics, request.requestedServices, request.ecsInformation)
        if (information is EdgeAcOutcome.Failure) return information
        val (profile, characteristics) = (information as EdgeAcOutcome.Success).value
        val registration = AcRegistration(
            UUID.randomUUID().toString(), owner, sequence.incrementAndGet(), profile!!, characteristics, request.requestedServices.orEmpty(), request.ecsInformation.orEmpty()
        )
        registrations[registration.id] = registration
        return EdgeAcOutcome.Success(AcRegistrationResponse(registration.id, SUPPORTED_SERVICES))
    }

    /**
     * Eeec_ACRegistration_Update (clause 8.14.2.2.3): the EEC checks the credentials, validates the request, replaces what the registration holds by
     * the information that the request carries and answers with the services that the AC is authorized for. A request that is not valid changes nothing.
     */
    fun update(owner: Int, request: AcRegistrationUpdateRequest): EdgeAcOutcome<AcRegistrationUpdateResponse> {
        credentialsFailure(request.securityCredentials)?.let { return EdgeAcOutcome.Failure(it) }
        val id = request.registrationId?.takeIf { it.isNotBlank() } ?: return EdgeAcOutcome.Failure("The registration ID of the AC registration is missing")
        val registration = registrationOf(owner, id) ?: return EdgeAcOutcome.Failure("The AC registration $id does not exist")
        val information = validate(request.acProfile, request.easCharacteristics, request.requestedServices, request.ecsInformation)
        if (information is EdgeAcOutcome.Failure) return information
        val (profile, characteristics) = (information as EdgeAcOutcome.Success).value
        registrations[id] = registration.copy(
            acProfile = profile ?: registration.acProfile,
            easCharacteristics = characteristics ?: registration.easCharacteristics,
            requestedServices = request.requestedServices ?: registration.requestedServices,
            ecsInformation = request.ecsInformation ?: registration.ecsInformation
        )
        return EdgeAcOutcome.Success(AcRegistrationUpdateResponse(SUPPORTED_SERVICES))
    }

    /**
     * Eeec_ACRegistration_Deregister (clause 8.14.2.2.4): the EEC checks the credentials, validates the request (the registration has to be one of
     * the client), deregisters the AC and answers
     */
    fun deregister(owner: Int, registrationId: String?, securityCredentials: String?): EdgeAcOutcome<Unit> {
        credentialsFailure(securityCredentials)?.let { return EdgeAcOutcome.Failure(it) }
        val id = registrationId?.takeIf { it.isNotBlank() } ?: return EdgeAcOutcome.Failure("The registration ID of the AC registration is missing")
        registrationOf(owner, id) ?: return EdgeAcOutcome.Failure("The AC registration $id does not exist")
        registrations.remove(id)
        return EdgeAcOutcome.Success(Unit)
    }

    /**
     * Eeec_EASDiscovery_Request (clause 8.14.2.3): the EEC checks the credentials, validates the request, asks the servers for the EAS and answers with
     * the EAS profiles of the EAS that it found, as the JSON array of the DiscoveredEas of TS 24.558 with the eas and the lifeTime (the information
     * elements of table 8.14.3.9-1), or with the cause of the failure. Blocks on the network, so it belongs on a background thread.
     *
     * The EEC may form the EAS discovery request from the AC profile and the EAS characteristics of the request (step 3), and may use what the AC
     * registered when the request has nothing but the identity of the AC; it then also asks the ECS that the AC gave (clause 8.3.2.1), the ECS of
     * the device without one. The preferred ECSP list is not in the AC characteristics of the discovery request (clause 6.3.5.2.6 of TS 24.558).
     * The EEC gives no location of the UE to the servers, which is what the user privacy requirement of step 3 asks of it. Further choices (the
     * specification is silent): the EEC does not select among the EAS that the Edge Enabler Server lists (the response has a list), it asks the
     * Edge Enabler Servers one after the other and takes the first that lists any EAS, and it does not cache the answers.
     */
    fun discoverEas(owner: Int, request: EasDiscoveryRequest): EdgeAcOutcome<String> {
        credentialsFailure(request.securityCredentials)?.let { return EdgeAcOutcome.Failure(it) }
        if (request.acProfile == null) return EdgeAcOutcome.Failure(AC_PROFILE_INVALID)
        val information = validate(request.acProfile, request.easCharacteristics, null, null)
        if (information is EdgeAcOutcome.Failure) return information
        val (profile, characteristics) = (information as EdgeAcOutcome.Success).value
        val acId = profile!!.get("acId").asString
        val registered = registeredFor(owner, acId)
        val onlyTheAcId = profile.entrySet().all { it.key == "acId" } && characteristics == null
        return if (onlyTheAcId && registered != null) discover(registered.acProfile, registered.easCharacteristics, registered)
        else discover(profile, characteristics, registered)
    }

    /** The latest registration of the AC with this identity that the client made, which holds what the AC gave: its ECS information and its profile */
    private fun registeredFor(owner: Int, acId: String): AcRegistration? =
        registrations.values.filter { it.owner == owner && it.acProfile.get("acId").asString == acId }.maxByOrNull { it.sequence }

    /** The EAS discovery filter (EasDiscoveryFilter) of an AC profile and EAS characteristics: the AC characteristics without the preferred ECSP list, which only the ECS gets */
    private fun discoveryFilter(profile: JsonObject, characteristics: JsonArray?) = JsonObject().apply {
        add("acChars", JsonArray().apply {
            add(JsonObject().apply {
                add("acProf", JsonObject().apply { profile.entrySet().filter { it.key != "prefEcsps" }.forEach { add(it.key, it.value) } })
            })
        })
        characteristics?.let { add("easChars", it) }
    }

    /** The EAS profiles with their lifetimes (the information elements of the lists of tables 8.14.3.9-1 and 8.14.3.14-1) of the DiscoveredEas objects of a server, as a JSON array */
    private fun profilesOf(found: List<JsonObject>): String = JsonArray().apply {
        found.forEach { eas ->
            add(JsonObject().apply {
                add("eas", eas.get("eas"))
                eas.get("lifeTime")?.let { add("lifeTime", it) }
            })
        }
    }.toString()

    /** The EAS discovery for an AC profile and EAS characteristics: the ECS of the registration of the AC, if there is one, then the servers; the JSON array of the response */
    private fun discover(profile: JsonObject, characteristics: JsonArray?, registered: AcRegistration?): EdgeAcOutcome<String> {
        val ecsRoots = registered?.ecsInformation.orEmpty().map { apiRootOf(it) }
        return when (val found = edge.discoverEasFor(ecsRoots, profile, discoveryFilter(profile, characteristics))) {
            is EdgeAcOutcome.Failure -> found
            is EdgeAcOutcome.Success -> EdgeAcOutcome.Success(profilesOf(found.value))
        }
    }

    /** The subscription of the client with this identifier, or null when there is none or when another client made it */
    fun subscriptionOf(owner: Int, subscriptionId: String): ServicesSubscription? = subscriptions[subscriptionId]?.takeIf { it.owner == owner }

    fun subscriptionCount() = subscriptions.size

    /**
     * Eeec_Services_Subscribe (clause 8.14.2.5.2): the EEC checks the credentials, validates the request, creates the subscription and answers with
     * its identifier and the services that it will handle. The notification details are where the EEC can notify the AC (null when there are none,
     * which a request cannot do without).
     */
    fun subscribe(owner: Int, notificationDetails: Messenger?, request: ServicesSubscriptionRequest): EdgeAcOutcome<ServicesSubscriptionResponse> {
        credentialsFailure(request.securityCredentials)?.let { return EdgeAcOutcome.Failure(it) }
        if (request.acProfile == null) return EdgeAcOutcome.Failure(AC_PROFILE_INVALID)
        val information = validate(request.acProfile, request.easCharacteristics, request.requestedServices, null)
        if (information is EdgeAcOutcome.Failure) return information
        val (profile, characteristics) = (information as EdgeAcOutcome.Success).value
        val confirmed = when (val handled = handledServices(request.requestedServices)) {
            is EdgeAcOutcome.Failure -> return handled
            is EdgeAcOutcome.Success -> handled.value
        }
        val dynamicFilters = when (val filters = dynamicFiltersOf(confirmed, request.easDynamicInformationFilters)) {
            is EdgeAcOutcome.Failure -> return filters
            is EdgeAcOutcome.Success -> filters.value
        }
        if (notificationDetails == null) return EdgeAcOutcome.Failure("The notification details of the subscription are missing")
        val subscription = ServicesSubscription(UUID.randomUUID().toString(), owner, profile!!, characteristics, confirmed, notificationDetails, dynamicFilters)
        subscriptions[subscription.id] = subscription
        return EdgeAcOutcome.Success(ServicesSubscriptionResponse(subscription.id, confirmed))
    }

    /**
     * Eeec_Services_UpdateSubscription (clause 8.14.2.5.4): the EEC checks the credentials, validates the request (the subscription has to be one of the
     * client), updates the subscription and answers with the services that it will handle. The notification details of the update, when there are some,
     * replace those of the subscription. A request that is not valid changes nothing.
     */
    fun updateSubscription(
        owner: Int,
        notificationDetails: Messenger?,
        request: ServicesSubscriptionUpdateRequest
    ): EdgeAcOutcome<ServicesSubscriptionUpdateResponse> {
        credentialsFailure(request.securityCredentials)?.let { return EdgeAcOutcome.Failure(it) }
        val id = request.subscriptionId?.takeIf { it.isNotBlank() } ?: return EdgeAcOutcome.Failure("The subscription ID of the subscription is missing")
        val subscription = subscriptionOf(owner, id) ?: return EdgeAcOutcome.Failure("The EEC services subscription $id does not exist")
        val information = validate(null, request.easCharacteristics, request.requestedServices, null)
        if (information is EdgeAcOutcome.Failure) return information
        val characteristics = (information as EdgeAcOutcome.Success).value.second
        if (request.preferredEcsps?.any { it.isBlank() } == true) return EdgeAcOutcome.Failure("The preferred ECSP list has an identifier that is empty")
        val confirmed = if (request.requestedServices == null) subscription.confirmedServices else when (val handled = handledServices(request.requestedServices)) {
            is EdgeAcOutcome.Failure -> return handled
            is EdgeAcOutcome.Success -> handled.value
        }
        val dynamicFilters = if (EecServices.EAS_DYNAMIC_INFORMATION !in confirmed) null
        else if (request.easDynamicInformationFilters == null && request.requestedServices == null) subscription.easDynamicInformationFilters
        else when (val filters = dynamicFiltersOf(confirmed, request.easDynamicInformationFilters)) {
            is EdgeAcOutcome.Failure -> return filters
            is EdgeAcOutcome.Success -> filters.value
        }
        val profile = request.preferredEcsps?.let { list ->
            subscription.acProfile.deepCopy().apply { add("prefEcsps", JsonArray().apply { list.forEach { add(it) } }) }
        } ?: subscription.acProfile
        subscriptions[id] = subscription.copy(
            acProfile = profile,
            easCharacteristics = characteristics ?: subscription.easCharacteristics,
            confirmedServices = confirmed,
            notificationDetails = notificationDetails ?: subscription.notificationDetails,
            easDynamicInformationFilters = dynamicFilters
        )
        endWatches(id)
        return EdgeAcOutcome.Success(ServicesSubscriptionUpdateResponse(confirmed))
    }

    /**
     * Eeec_Services_Unsubscribe (clause 8.14.2.5.5): the EEC checks the credentials, validates the request (the subscription has to be one of the
     * client), ends the subscription and answers; the services of the subscription are not executed any more and the AC is not notified.
     */
    fun unsubscribe(owner: Int, subscriptionId: String?, securityCredentials: String?): EdgeAcOutcome<Unit> {
        credentialsFailure(securityCredentials)?.let { return EdgeAcOutcome.Failure(it) }
        val id = subscriptionId?.takeIf { it.isNotBlank() } ?: return EdgeAcOutcome.Failure("The subscription ID of the subscription is missing")
        subscriptionOf(owner, id) ?: return EdgeAcOutcome.Failure("The EEC services subscription $id does not exist")
        subscriptions.remove(id)
        endWatches(id)
        return EdgeAcOutcome.Success(Unit)
    }

    /**
     * Eeec_ACRTrigger_Request (clause 8.14.2.4): the EEC checks the credentials and validates the request, which has the AC profile, the requested
     * ACR action (ACR detection or ACR initiation) and the identifier of the S-EAS. The pre-condition of the procedure is that the AC has subscribed
     * for ACR notifications. The EEC does not handle the ACR service ([SUPPORTED_SERVICES]), so no subscription confirms it and the pre-condition does
     * not hold for any AC: the answer to a valid request is the failure response, with that cause (the specification is silent on the case that the
     * pre-condition does not hold).
     */
    fun triggerAcr(owner: Int, request: AcrTriggerRequest): EdgeAcOutcome<Unit> {
        credentialsFailure(request.securityCredentials)?.let { return EdgeAcOutcome.Failure(it) }
        if (request.acProfile == null) return EdgeAcOutcome.Failure(AC_PROFILE_INVALID)
        val information = validate(request.acProfile, null, null, null)
        if (information is EdgeAcOutcome.Failure) return information
        if (request.requestedAction != AcrActions.ACR_DETECTION && request.requestedAction != AcrActions.ACR_INITIATION)
            return EdgeAcOutcome.Failure("The requested ACR action is missing or is neither ACR detection nor ACR initiation")
        if (request.sEasInformation.isNullOrBlank()) return EdgeAcOutcome.Failure("The S-EAS information of the ACR trigger request is missing")
        return EdgeAcOutcome.Failure("The AC has not subscribed for ACR notifications")
    }

    /**
     * Eeec_UEId_Request (clause 8.14.2.6): the EEC checks the credentials, validates the request (a list of EAS IDs, none of them empty) and asks the
     * Edge Enabler Server for the UE IDs of the EAS with the UE Identifier API; the answer is the UE ID list (table 8.14.3.20-1) of the UE IDs for the
     * EAS that were asked for, each with its type and its EAS ID, or the cause of the failure. The ECS is the one that the AC gave when it registered
     * (clause 8.3.2.1), the ones of all its registrations, the latest first, as the request has no AC profile; the ECS of the device without any.
     * Blocks on the network, so it belongs on a background thread.
     */
    fun requestUeIds(owner: Int, request: UeIdRequest): EdgeAcOutcome<List<UeIdEntry>> {
        credentialsFailure(request.securityCredentials)?.let { return EdgeAcOutcome.Failure(it) }
        val easIds = request.easIds
        if (easIds.isNullOrEmpty() || easIds.any { it.isBlank() }) return EdgeAcOutcome.Failure("The EAS ID list of the UE ID request is missing, empty or has an empty EAS ID")
        val ecsRoots = registrations.values.filter { it.owner == owner }.sortedByDescending { it.sequence }
            .flatMap { it.ecsInformation }.map { apiRootOf(it) }.distinct()
        return when (val found = edge.ueIdsFor(ecsRoots, easIds)) {
            is EdgeAcOutcome.Failure -> found
            is EdgeAcOutcome.Success -> EdgeAcOutcome.Success(found.value.map { ueId ->
                val edgeUeId = ueId.get("edgeUeId")?.takeIf { it.isJsonPrimitive }?.asString
                UeIdEntry(
                    edgeUeId ?: ueId.get("afSpecUeId").asString,
                    if (edgeUeId != null) UeIdTypes.EDGE_UE_ID else UeIdTypes.AF_SPECIFIC_UE_ID,
                    ueId.get("easId").asString
                )
            })
        }
    }

    /** The required EEC services that the EEC handles, in the order of the request, or the failure when the request has none of them or has no list */
    private fun handledServices(required: List<String>?): EdgeAcOutcome<List<String>> {
        if (required.isNullOrEmpty()) return EdgeAcOutcome.Failure("The required EEC services of the subscription are missing")
        val handled = required.filter { it in SUPPORTED_SERVICES }.distinct()
        return if (handled.isEmpty()) EdgeAcOutcome.Failure("The EEC handles none of the required EEC services") else EdgeAcOutcome.Success(handled)
    }

    /**
     * The list of EAS dynamic information filters of a request: it is mandatory under the EAS dynamic information service (tables 8.14.3.12-1 and
     * 8.14.3.15-1), so a request for the service without it fails, and so does one with a list that is not the filters of TS 24.558 (EasDynamicInfoFilterData:
     * the identifier of the EAS is the one required attribute, which the OpenAPI file names eecId). Null when the service is not among the [confirmed] ones.
     */
    private fun dynamicFiltersOf(confirmed: List<String>, text: String?): EdgeAcOutcome<JsonArray?> {
        if (EecServices.EAS_DYNAMIC_INFORMATION !in confirmed) return EdgeAcOutcome.Success(null)
        if (text == null) return EdgeAcOutcome.Failure(DYNAMIC_FILTERS_MISSING)
        val list = parseJson(text)?.takeIf { it.isJsonArray }?.asJsonArray
        val valid = list != null && list.size() > 0 && list.all {
            it.isJsonObject && it.asJsonObject.get("eecId")?.let { id -> id.isJsonPrimitive && id.asString.isNotBlank() } == true
        }
        return if (valid) EdgeAcOutcome.Success(list) else EdgeAcOutcome.Failure(DYNAMIC_FILTERS_INVALID)
    }

    /**
     * Step 4 of clause 8.14.2.5.2: the EEC executes the services of the subscription. The EAS discovery service asks the servers for the EAS of the AC
     * profile and the EAS characteristics of the subscription, and the result is the notification (table 8.14.3.14-1) to send to the notification details
     * of the subscription, or null when there is nothing to tell: the subscription has ended, or no EAS was found. Blocks on the network.
     */
    fun execute(subscriptionId: String): ServicesNotification? {
        val subscription = subscriptions[subscriptionId] ?: return null
        if (EecServices.EAS_DISCOVERY !in subscription.confirmedServices) return null
        val registered = registeredFor(subscription.owner, subscription.acProfile.get("acId").asString)
        val found = discover(subscription.acProfile, subscription.easCharacteristics, registered) as? EdgeAcOutcome.Success ?: return null
        // the AC may have unsubscribed while the servers were asked
        if (subscriptions[subscriptionId] == null) return null
        return ServicesNotification(subscription.id, subscription.notificationDetails, found.value)
    }

    /**
     * The rest of step 4 of clause 8.14.2.5.2: the EEC follows the services of the subscription at the Edge Enabler Server, which tells when an event occurs
     * (clause 8.5.2.3 of TS 23.558). For the EAS discovery service it subscribes at the server for the change of the EAS availability, with the AC profile
     * and the EAS characteristics of the subscription, and for the EAS dynamic information service for the change of the EAS dynamic information, with the
     * filters of the subscription; a notification of the server becomes the EEC services notification (clause 8.14.2.5.3), which [deliver] gets, with the EAS
     * profiles of the notification and the service that it relates to. What an earlier call made for the subscription is ended first, so a subscription that was updated starts
     * from its present state. Blocks on the network. A subscription that does not exist (any more) is not followed.
     */
    fun follow(subscriptionId: String, deliver: (ServicesNotification) -> Unit) {
        val subscription = subscriptions[subscriptionId] ?: return
        endWatches(subscriptionId)
        val registered = registeredFor(subscription.owner, subscription.acProfile.get("acId").asString)
        val ecsRoots = registered?.ecsInformation.orEmpty().map { apiRootOf(it) }
        val started = ArrayList<EesWatch>()
        for (service in subscription.confirmedServices) {
            val (event, filter) = when (service) {
                EecServices.EAS_DISCOVERY ->
                    Pair(EasDiscoveryEvent.EAS_AVAILABILITY_CHANGE, discoveryFilter(subscription.acProfile, subscription.easCharacteristics))
                EecServices.EAS_DYNAMIC_INFORMATION -> {
                    val filters = subscription.easDynamicInformationFilters ?: continue
                    Pair(EasDiscoveryEvent.EAS_DYNAMIC_INFO_CHANGE, JsonObject().apply { add("dynInfoFilter", filters) })
                }
                else -> continue
            }
            val watch = AtomicReference<EesWatch?>()
            val outcome = edge.watchEas(ecsRoots, subscription.acProfile, event, filter) { notice -> onEesNotification(subscriptionId, subscription, service, watch.get(), notice, deliver) }
            if (outcome is EdgeAcOutcome.Success) {
                watch.set(outcome.value)
                started.add(outcome.value)
            } else {
                Log.w(TAG, "The service $service of the subscription $subscriptionId is not followed: " + (outcome as EdgeAcOutcome.Failure).cause)
            }
        }
        synchronized(watches) {
            // the AC may have unsubscribed while the servers were asked
            if (subscriptions[subscriptionId] == null) {
                started.forEach { closeInBackground(it) }
            } else {
                watches[subscriptionId] = started
            }
        }
    }

    /** A notification of the Edge Enabler Server: the EAS discovery notification (EasDiscoveryNotification of TS 24.558) becomes the EEC services notification */
    private fun onEesNotification(
        subscriptionId: String,
        started: ServicesSubscription,
        service: String,
        watch: EesWatch?,
        notice: JsonObject,
        deliver: (ServicesNotification) -> Unit
    ) {
        // a watch notifies for the state of the subscription that it was started for: an update replaces the subscription (the services are then followed again
        // from the state of the update), and the watch of the earlier state, which the server keeps on notifying until it is closed, is not for the AC any more
        val subscription = subscriptions[subscriptionId]?.takeIf { it === started } ?: return
        val named = notice.get("subId")?.takeIf { it.isJsonPrimitive }?.asString
        if (watch != null && named != watch.subscriptionId) return
        // an element without the EAS profile is no EAS profile: the EAS is the one required attribute of DiscoveredEas
        val found = notice.get("discoveredEas")?.takeIf { it.isJsonArray }?.asJsonArray?.filter { it.isJsonObject }?.map { it.asJsonObject }
            ?.filter { it.get("eas")?.isJsonObject == true }.orEmpty()
        if (found.isEmpty()) return
        deliver(ServicesNotification(subscription.id, subscription.notificationDetails, profilesOf(found), service))
    }

    private fun endWatches(subscriptionId: String) {
        synchronized(watches) { watches.remove(subscriptionId) }?.forEach { closeInBackground(it) }
    }

    private fun closeInBackground(watch: EesWatch) = edge.background(Runnable { watch.close() })

    /** The apiRoot of an ECS from its ECS address (a URI, an FQDN or an IP address): a URI as it is, otherwise the address with the https scheme */
    private fun apiRootOf(ecs: EcsConfigurationInformation): String {
        val address = ecs.ecsAddress.trim()
        return when {
            address.contains("://") -> address.trimEnd('/')
            address.count { it == ':' } > 1 -> "https://[$address]"
            else -> "https://$address"
        }
    }

    /** A client that unregisters from the Media Session Handler leaves no AC registration and no subscription behind */
    fun unregisterClient(owner: Int) {
        registrations.values.removeAll { it.owner == owner }
        val ended = subscriptions.values.filter { it.owner == owner }.map { it.id }
        ended.forEach { subscriptions.remove(it) }
        ended.forEach { endWatches(it) }
    }

    /** The information elements of a request, validated: the AC profile and the EAS characteristics parsed (null for one that the request does not carry) */
    private fun validate(
        acProfile: String?,
        easCharacteristics: String?,
        services: List<String>?,
        ecs: List<EcsConfigurationInformation>?
    ): EdgeAcOutcome<Pair<JsonObject?, JsonArray?>> {
        val profile = if (acProfile == null) null else parseAcProfile(acProfile) ?: return EdgeAcOutcome.Failure(AC_PROFILE_INVALID)
        val characteristics = if (easCharacteristics == null) null else
            parseEasCharacteristics(easCharacteristics) ?: return EdgeAcOutcome.Failure(EAS_CHARACTERISTICS_INVALID)
        servicesFailure(services)?.let { return EdgeAcOutcome.Failure(it) }
        ecsInformationFailure(ecs)?.let { return EdgeAcOutcome.Failure(it) }
        return EdgeAcOutcome.Success(Pair(profile, characteristics))
    }

    fun reset() {
        registrations.clear()
        val ended = subscriptions.keys.toList()
        subscriptions.clear()
        ended.forEach { endWatches(it) }
    }

    private fun credentialsFailure(credentials: String?): String? =
        if (credentials.isNullOrBlank()) "The security credentials of the AC are missing" else null

    private fun servicesFailure(services: List<String>?): String? =
        services?.firstOrNull { it !in KNOWN_SERVICES }?.let { "The EEC service $it does not exist" }

    private fun ecsInformationFailure(ecs: List<EcsConfigurationInformation>?): String? =
        if (ecs?.any { it.ecsAddress.isBlank() } == true) "The ECS address of the ECS information is missing" else null

    private fun parseJson(text: String): JsonElement? = try {
        JsonParser().parse(text)
    } catch (_: Exception) {
        null
    }

    /** The AC profile of TS 24.558: a JSON object whose acId, the identity of the AC, is the one attribute that is required */
    private fun parseAcProfile(text: String?): JsonObject? {
        val profile = text?.let { parseJson(it) }?.takeIf { it.isJsonObject }?.asJsonObject ?: return null
        val acId = profile.get("acId")
        return if (acId != null && acId.isJsonPrimitive && acId.asString.isNotBlank()) profile else null
    }

    /** The EAS characteristics of TS 24.558: a JSON array of objects, with at least one element */
    private fun parseEasCharacteristics(text: String): JsonArray? {
        val list = parseJson(text)?.takeIf { it.isJsonArray }?.asJsonArray ?: return null
        return if (list.size() > 0 && list.all { it.isJsonObject }) list else null
    }
}
