package com.fivegmag.a5gmsmediasessionhandler.controller

import com.fivegmag.a5gmscommonlibrary.models.EasDiscoveryTemplate
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.URI

/**
 * The endpoint of an Edge Enabler Server or of an Edge Application Server (EndPoint, the data type of TS 29.558): one of uri, fqdn and addresses.
 * The apiRoot of the server is the uri; the fqdn or an address give the apiRoot with the https scheme.
 */
data class EdgeEndpoint(
    val fqdn: String? = null,
    val ipv4Addrs: List<String>? = null,
    val ipv6Addrs: List<String>? = null,
    val uri: String? = null
) {
    fun apiRoot(): String? = when {
        !uri.isNullOrBlank() -> uri.trimEnd('/')
        !fqdn.isNullOrBlank() -> "https://$fqdn"
        !ipv4Addrs.isNullOrEmpty() -> "https://${ipv4Addrs.first()}"
        !ipv6Addrs.isNullOrEmpty() -> "https://[${ipv6Addrs.first()}]"
        else -> null
    }
}

/** An EESInfo of the answer of the Edge Configuration Server (the data type of TS 24.558, clause 8.1.5): eecRegConf says whether the EEC has to register */
data class EesInfo(val eesId: String, val endPt: EdgeEndpoint?, val eecRegConf: Boolean)

/** A DiscoveredEas of the answer of the Edge Enabler Server (clause 6.3.5 of TS 24.558): the application identifier, the endpoint and the provider of the EAS */
data class DiscoveredEas(val easId: String?, val endPt: EdgeEndpoint?, val provId: String?, val eesEndPt: EdgeEndpoint?)

/** The registration of the EEC at an Edge Enabler Server: the URL of the resource (the Location of the answer) and the context identifier that the server assigned */
data class EecRegistration(val url: String, val eecContextId: String?)

/** A refusal or a failure of an Edge Configuration Server or Edge Enabler Server: the status code and the cause of the ProblemDetails, if there is one */
class EdgeProtocolException(val status: Int, val problemCause: String?, message: String) : Exception(message)

/**
 * The EEC of the Media Session Handler (clause 4.5.2 of TS 26.501: an edge-enabled Media Session Handler should support EEC functionality
 * including invoking the EES function using the EDGE-1 API and the ECS function using the EDGE-4 API). It uses the operations of TS 24.558
 * and the data types of its OpenAPI files:
 * - Eecs_ServiceProvisioning_Request (clause 7.2.2.2): POST to {apiRoot}/eecs-serviceprovisioning/v1/request with the ECSServProvReq (the EEC identifier
 *   is the only attribute that is required), answered with 200 and the ECSServProvResp (the EDN configuration information, from which the Edge
 *   Enabler Servers are taken), or with 204 when no configuration matches;
 * - Eees_EECRegistration_Request (clause 5.2.2.2): POST to {apiRoot}/eees-eecregistration/v1/registrations with the EECRegistration (the EEC identifier
 *   and the AC profiles of the Application Clients that the registration is for), answered with 201, the registration in the body and its URL in the
 *   Location header; removed with DELETE on that URL (clause 5.2.2.4);
 * - Eees_EASDiscovery_EasDiscRequest (clause 5.3.2.2): POST to {apiRoot}/eees-easdiscovery/v1/eas-profiles/request-discovery with the EasDiscoveryReq
 *   (the requestor is the EEC, the filter the EAS characteristics of the discovery template), answered with 200 and the EasDiscoveryResp;
 * - Eees_UEIdentifier_Get (clause 5.4.2.2 of TS 29.558): POST to {apiRoot}/eees-ueidentifier/v1/get with the UserInfo, answered with 200 and the UeIdInfo.
 * Calls block, so they belong on a background thread. Authorization of the EEC (TS 33.558) and the optional features of the APIs are not used.
 */
class EdgeEnablerClient(private val http: OkHttpClient, private val eecId: String) {
    private val jsonType = "application/json".toMediaType()

    /**
     * EDGE-4: the Edge Enabler Servers of the EDNs that the Edge Configuration Server provisions; empty when none matches (204). The AC profiles, as
     * the JSON of ACProfile, tell the Edge Configuration Server which services the EEC wants to connect to (acProfs of ECSServProvReq).
     */
    fun requestServiceProvisioning(ecsApiRoot: String, acProfiles: List<JsonObject> = emptyList()): List<EesInfo> {
        val body = JsonObject().apply {
            addProperty("eecId", eecId)
            if (acProfiles.isNotEmpty()) add("acProfs", JsonArray().apply { acProfiles.forEach { add(it) } })
        }
        val answer = call(post("${ecsApiRoot.trimEnd('/')}/eecs-serviceprovisioning/v1/request", body), "service provisioning") ?: return emptyList()
        val servers = ArrayList<EesInfo>()
        for (edn in answer.json.arrayOf("ednCnfgInfo")) {
            for (ees in edn.asJsonObject.arrayOf("eess")) {
                val o = ees.asJsonObject
                val id = o.get("eesId")?.takeIf { it.isJsonPrimitive }?.asString ?: continue
                servers.add(EesInfo(id, o.get("endPt")?.takeIf { it.isJsonObject }?.asJsonObject?.toEndpoint(), o.get("eecRegConf")?.takeIf { it.isJsonPrimitive }?.asBoolean ?: false))
            }
        }
        return servers
    }

    /**
     * EDGE-1: register the EEC; the registration has to be removed again with [deregister]. The AC profiles, as the JSON of ACProfile, are those of the
     * Application Clients that the EEC provides edge enabling services for (acProfs of EECRegistration).
     */
    fun register(eesApiRoot: String, acProfiles: List<JsonObject> = emptyList()): EecRegistration {
        val root = eesApiRoot.trimEnd('/')
        val body = JsonObject().apply {
            addProperty("eecId", eecId)
            if (acProfiles.isNotEmpty()) add("acProfs", JsonArray().apply { acProfiles.forEach { add(it) } })
        }
        val answer = call(post("$root/eees-eecregistration/v1/registrations", body), "EEC registration")
            ?: throw EdgeProtocolException(204, null, "The EEC registration was answered without a registration")
        val location = answer.location ?: throw EdgeProtocolException(answer.status, null, "The EEC registration was answered without a Location")
        return EecRegistration(URI(root + "/").resolve(location).toString(), answer.json.get("eecCntxId")?.takeIf { it.isJsonPrimitive }?.asString)
    }

    /** EDGE-1: remove the registration of the EEC (the URL that [register] returned) */
    fun deregister(registrationUrl: String) {
        call(Request.Builder().url(registrationUrl).delete().build(), "EEC deregistration")
    }

    /**
     * EDGE-1: the EAS instances that match the template, as the Edge Enabler Server lists them. The EasCharacteristics carry easId, easType and the
     * service features of the template; each acceptable provider identifier is one EasCharacteristics of its own (the template says that the
     * providers are alternatives, easProvId of EasCharacteristics is a single identifier).
     */
    fun discover(eesApiRoot: String, template: EasDiscoveryTemplate): List<DiscoveredEas> {
        val characteristics = JsonArray()
        val providers = template.easProviderIds.orEmpty().ifEmpty { listOf<String?>(null) }
        for (provider in providers) {
            characteristics.add(JsonObject().apply {
                template.easId?.let { addProperty("easId", it) }
                template.easType?.let { addProperty("easType", it) }
                provider?.let { addProperty("easProvId", it) }
                template.easFeatures?.takeIf { it.isNotEmpty() }?.let { features -> add("svcFeats", JsonArray().apply { features.forEach { add(it) } }) }
            })
        }
        val body = JsonObject().apply {
            add("requestorId", JsonObject().apply { addProperty("eecId", eecId) })
            add("easDiscoveryFilter", JsonObject().apply { add("easChars", characteristics) })
        }
        val answer = call(post("${eesApiRoot.trimEnd('/')}/eees-easdiscovery/v1/eas-profiles/request-discovery", body), "EAS discovery")
            ?: return emptyList()
        return answer.json.arrayOf("discoveredEas").mapNotNull {
            val eas = it.asJsonObject.get("eas")?.takeIf { e -> e.isJsonObject }?.asJsonObject ?: return@mapNotNull null
            DiscoveredEas(
                eas.get("easId")?.takeIf { e -> e.isJsonPrimitive }?.asString,
                eas.get("endPt")?.takeIf { e -> e.isJsonObject }?.asJsonObject?.toEndpoint(),
                eas.get("provId")?.takeIf { e -> e.isJsonPrimitive }?.asString,
                it.asJsonObject.get("eesEndPt")?.takeIf { e -> e.isJsonObject }?.asJsonObject?.toEndpoint()
            )
        }
    }

    /**
     * EDGE-1: the EAS that match the EAS discovery filter (the JSON of EasDiscoveryFilter), as the DiscoveredEas objects that the Edge Enabler Server
     * answers with, whole; an element without the EAS profile is left out.
     */
    fun discoverWithFilter(eesApiRoot: String, filter: JsonObject): List<JsonObject> {
        val body = JsonObject().apply {
            add("requestorId", JsonObject().apply { addProperty("eecId", eecId) })
            add("easDiscoveryFilter", filter)
        }
        val answer = call(post("${eesApiRoot.trimEnd('/')}/eees-easdiscovery/v1/eas-profiles/request-discovery", body), "EAS discovery")
            ?: return emptyList()
        return answer.json.arrayOf("discoveredEas").map { it.asJsonObject }.filter { it.get("eas")?.isJsonObject == true }
    }

    /**
     * EDGE-1: the UE IDs of the EAS (Eees_UEIdentifier_Get, clause 8.6.5 of TS 23.558 and clause 5.4.2.2 of TS 29.558): POST to {apiRoot}/eees-ueidentifier/v1/get
     * with the UserInfo (the identifier of the EEC as the requestor, the EAS identifiers, and the IPv4 address of the UE), answered with 200 and the
     * UeIdInfo. The result is the UeId objects of the answer, whole; an element that is not an object is left out.
     */
    fun getUeIds(eesApiRoot: String, easIds: List<String>, ueIpv4Address: String): List<JsonObject> {
        val body = JsonObject().apply {
            addProperty("requestorId", eecId)
            add("easIds", JsonArray().apply { easIds.forEach { add(it) } })
            add("ipAddr", JsonObject().apply { addProperty("ipv4Addr", ueIpv4Address) })
        }
        val answer = call(post("${eesApiRoot.trimEnd('/')}/eees-ueidentifier/v1/get", body), "UE ID request") ?: return emptyList()
        return answer.json.arrayOf("ueIds").map { it.asJsonObject }
    }

    private class Answer(val status: Int, val json: JsonObject, val location: String?)

    private fun post(url: String, body: JsonObject): Request =
        Request.Builder().url(url).post(body.toString().toRequestBody(jsonType)).header("Accept", "application/json").build()

    /** The answer of a successful call, or null for 204; any other status is an [EdgeProtocolException] with the cause of the ProblemDetails */
    private fun call(request: Request, what: String): Answer? {
        http.newCall(request).execute().use { response ->
            val text = response.body?.string().orEmpty()
            if (response.code == 204) return null
            if (response.code !in 200..299) {
                val cause = try {
                    JsonParser().parse(text).asJsonObject.get("cause")?.asString
                } catch (_: Exception) {
                    null
                }
                throw EdgeProtocolException(response.code, cause, "The $what was refused with status ${response.code}" + (cause?.let { " ($it)" } ?: ""))
            }
            val json = try {
                if (text.isBlank()) JsonObject() else JsonParser().parse(text).asJsonObject
            } catch (_: Exception) {
                throw EdgeProtocolException(response.code, null, "The answer to the $what is not a JSON object")
            }
            return Answer(response.code, json, response.header("Location"))
        }
    }

    private fun JsonObject.arrayOf(name: String): List<JsonElement> =
        get(name)?.takeIf { it.isJsonArray }?.asJsonArray?.filter { it.isJsonObject }.orEmpty()

    private fun JsonObject.toEndpoint(): EdgeEndpoint = EdgeEndpoint(
        fqdn = get("fqdn")?.takeIf { it.isJsonPrimitive }?.asString,
        ipv4Addrs = get("ipv4Addrs")?.takeIf { it.isJsonArray }?.asJsonArray?.map { it.asString },
        ipv6Addrs = get("ipv6Addrs")?.takeIf { it.isJsonArray }?.asJsonArray?.map { it.asString },
        uri = get("uri")?.takeIf { it.isJsonPrimitive }?.asString
    )
}
