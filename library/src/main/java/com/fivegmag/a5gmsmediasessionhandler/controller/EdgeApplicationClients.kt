package com.fivegmag.a5gmsmediasessionhandler.controller

import com.fivegmag.a5gmscommonlibrary.helpers.EecServices
import com.fivegmag.a5gmscommonlibrary.models.EcsConfigurationInformation
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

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

/** The successful AC registration update response (table 8.14.3.5-1) */
data class AcRegistrationUpdateResponse(val allowedServices: List<String>, val expirationTime: String? = null)

/** What the EEC holds for an AC registration: the information of the request, parsed */
data class AcRegistration(
    val id: String,
    val owner: Int,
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
 * - the cause of a failure response is a text, because the clause gives no values for it.
 */
class EdgeApplicationClients {
    companion object {
        /** The EEC services that this EEC handles: EAS discovery. The EAS dynamic information and the ACR need the EDGE-1 operations that this EEC does not have */
        val SUPPORTED_SERVICES = listOf(EecServices.EAS_DISCOVERY)
        private val KNOWN_SERVICES = setOf(EecServices.EAS_DISCOVERY, EecServices.EAS_DYNAMIC_INFORMATION, EecServices.ACR)
        private const val AC_PROFILE_INVALID = "The AC profile is missing, is not a JSON object or has no acId"
        private const val EAS_CHARACTERISTICS_INVALID = "The EAS characteristics are not a JSON array of objects with at least one element"
    }

    private val registrations = ConcurrentHashMap<String, AcRegistration>()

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
            UUID.randomUUID().toString(), owner, profile!!, characteristics, request.requestedServices.orEmpty(), request.ecsInformation.orEmpty()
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

    /** A client that unregisters from the Media Session Handler leaves no AC registration behind */
    fun unregisterClient(owner: Int) {
        registrations.values.removeAll { it.owner == owner }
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

    fun reset() = registrations.clear()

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
