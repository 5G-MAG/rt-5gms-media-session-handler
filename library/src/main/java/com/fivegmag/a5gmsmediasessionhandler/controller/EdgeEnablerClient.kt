package com.fivegmag.a5gmsmediasessionhandler.controller

import android.util.Log
import com.fivegmag.a5gmscommonlibrary.models.EasDiscoveryTemplate
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.net.URI
import java.util.concurrent.TimeUnit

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

/**
 * The events of an EAS discovery subscription at an Edge Enabler Server (EASDiscEventIDs of TS 24.558, clause 6.3.5.3.3), each with the attribute of the
 * EasDiscoverySubscription that holds its filter: the EAS discovery filter for the EAS availability change, the EAS dynamic information filter for the
 * change of the dynamic information
 */
enum class EasDiscoveryEvent(val wire: String, val filterAttribute: String) {
    EAS_AVAILABILITY_CHANGE("EAS_AVAILABILITY_CHANGE", "easDiscoveryFilter"),
    EAS_DYNAMIC_INFO_CHANGE("EAS_DYNAMIC_INFO_CHANGE", "easDynInfoFilter")
}

/** An EAS discovery subscription at an Edge Enabler Server: the URL of the resource (the Location of the answer), the WebSocket URI that the notifications arrive on, and the expiration time that the server gave */
data class EasDiscoverySubscriptionResource(val url: String, val websocketUri: String, val expirationTime: String?)

/** The channel that the notifications of a subscription arrive on: a WebSocket that the EEC opened (clause 5.2.5.4 of TS 29.122) */
class NotificationChannel internal constructor(private val socket: WebSocket) {
    fun close() {
        socket.close(1000, null)
    }
}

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
 * - Eees_UEIdentifier_Get (clause 5.4.2.2 of TS 29.558): POST to {apiRoot}/eees-ueidentifier/v1/get with the UserInfo, answered with 200 and the UeIdInfo;
 * - Eees_EASDiscovery_Subscribe, _UpdateSubscription and _Unsubscribe (clauses 5.3.2.3, 5.3.2.5 and 5.3.2.6 of TS 24.558): POST to {apiRoot}/eees-easdiscovery/v1/subscriptions
 *   with the EasDiscoverySubscription, answered with 201 (the resource in the Location header); PATCH of the resource with the merge patch of the
 *   EasDiscoverySubscriptionPatch; DELETE of the resource. The EEC cannot be reached by an HTTP request of the server, so it asks for the delivery of the
 *   notifications (Eees_EASDiscovery_Notify) over a WebSocket (the feature Notification_websocket, clause 6.3.7 of TS 24.558 and clause 5.2.5.4 of
 *   TS 29.122), which [openNotificationChannel] opens.
 * Calls block, so they belong on a background thread. Authorization of the EEC (TS 33.558) and the optional features of the APIs are not used, except the
 * two features of the notification delivery over WebSocket.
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

    /**
     * EDGE-1, Eees_EASDiscovery_Subscribe: the subscription for [event], with [filter] (the JSON of EasDiscoveryFilter for the EAS availability change, the one of
     * EasDynamicInfoFilter for the change of the dynamic information; none for no filter). The request names the features Notification_test_event and
     * Notification_websocket (supported features 1 and 2, "3"), asks for the test notification and for a WebSocket URI, and has no notification destination: a
     * server that gives no WebSocket URI cannot deliver the notifications to the EEC, so the subscription is removed again and the call fails.
     */
    fun subscribeEasDiscovery(eesApiRoot: String, event: EasDiscoveryEvent, filter: JsonObject?): EasDiscoverySubscriptionResource {
        val root = eesApiRoot.trimEnd('/')
        val body = JsonObject().apply {
            addProperty("eecId", eecId)
            addProperty("easEventType", event.wire)
            filter?.let { add(event.filterAttribute, it) }
            addProperty("suppFeat", NOTIFICATION_FEATURES)
            addProperty("requestTestNotification", true)
            add("websockNotifConfig", JsonObject().apply { addProperty("requestWebsocketUri", true) })
        }
        val answer = call(post("$root/eees-easdiscovery/v1/subscriptions", body), "EAS discovery subscription")
            ?: throw EdgeProtocolException(204, null, "The EAS discovery subscription was answered without a subscription")
        val location = answer.location
            ?: throw EdgeProtocolException(answer.status, null, "The EAS discovery subscription was answered without a Location")
        val url = URI("$root/").resolve(location).toString()
        val websocketUri = answer.json.get("websockNotifConfig")?.takeIf { it.isJsonObject }?.asJsonObject?.get("websocketUri")
            ?.takeIf { it.isJsonPrimitive }?.asString?.takeIf { it.isNotBlank() }
        if (websocketUri == null) {
            try {
                unsubscribe(url)
            } catch (e: Exception) {
                Log.w(TAG, "The EAS discovery subscription $url without a WebSocket URI was not removed: " + e.message)
            }
            throw EdgeProtocolException(answer.status, null, "The Edge Enabler Server gave no WebSocket URI for the notifications of the subscription")
        }
        return EasDiscoverySubscriptionResource(url, websocketUri, answer.json.get("expTime")?.takeIf { it.isJsonPrimitive }?.asString)
    }

    /** EDGE-1, Eees_EASDiscovery_UpdateSubscription: the PATCH of the subscription resource with the proposed expiration time (a JSON merge patch) */
    fun renewSubscription(subscriptionUrl: String, expirationTime: String) {
        val patch = JsonObject().apply { addProperty("expTime", expirationTime) }
        call(
            Request.Builder().url(subscriptionUrl).patch(patch.toString().toByteArray(Charsets.UTF_8).toRequestBody("application/merge-patch+json".toMediaType()))
                .header("Accept", "application/json").build(),
            "EAS discovery subscription update"
        )
    }

    /** EDGE-1, Eees_EASDiscovery_Unsubscribe: the DELETE of the subscription resource */
    fun unsubscribe(subscriptionUrl: String) {
        call(Request.Builder().url(subscriptionUrl).delete().build(), "EAS discovery unsubscribe")
    }

    /**
     * The WebSocket that the notifications of a subscription arrive on (clause 5.2.5.4 of TS 29.122). The server sends each notification in a binary frame of
     * the sequence number ("3GPP-WS-Notif-Seq: " and a decimal number, CRLF), the HTTP headers, an empty line and the content; the EEC answers with a binary
     * frame of the same sequence number, the status code and message (204 No Content, or 400 Bad Request for content that is not a JSON object) and an
     * empty line. A frame without a sequence number is dropped. A notification that arrives again with a sequence number within [duplicateWindowMillis]
     * is a duplicate: it is answered and not passed on again. The test notification (the TestNotification, which has the link of the subscription) is
     * answered and not passed on. [pingIntervalMillis] is the interval of the "PING" frames that keep the connection alive. [onNotification] gets the
     * content of each other notification, the JSON object of the EasDiscoveryNotification. Both numbers are configuration of the device, no clause gives them.
     */
    fun openNotificationChannel(
        websocketUri: String,
        duplicateWindowMillis: Long = DEFAULT_DUPLICATE_WINDOW_MILLIS,
        pingIntervalMillis: Long = DEFAULT_PING_INTERVAL_MILLIS,
        onNotification: (JsonObject) -> Unit
    ): NotificationChannel {
        val listener = object : WebSocketListener() {
            private val answered = HashMap<String, Pair<Long, String>>()

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                val frame = NotificationFrame.parse(bytes.toByteArray()) ?: run {
                    Log.w(TAG, "A frame of the notification channel has no sequence number and is dropped")
                    return
                }
                val now = System.nanoTime() / 1_000_000
                answered.entries.removeAll { now - it.value.first > duplicateWindowMillis }
                val earlier = answered[frame.sequence]
                val status = if (earlier != null) earlier.second else process(frame.content).also { answered[frame.sequence] = Pair(now, it) }
                webSocket.send("3GPP-WS-Notif-Seq: ${frame.sequence}\r\n$status\r\n\r\n".toByteArray().toByteString())
            }

            private fun process(content: ByteArray): String {
                val json: JsonObject? = try {
                    JsonParser().parse(String(content, Charsets.UTF_8)).takeIf { it.isJsonObject }?.asJsonObject
                } catch (ignored: Exception) {
                    null
                }
                if (json == null) return "400 Bad Request"
                // the test notification has the link of the subscription and nothing else (clause 5.2.1.2.9 of TS 29.122)
                if (json.has("subscription") && !json.has("subId")) return "204 No Content"
                try {
                    onNotification(json)
                } catch (e: Exception) {
                    Log.w(TAG, "The notification was not handled: " + e.message)
                }
                return "204 No Content"
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                // the Edge Enabler Server ended the channel: the closing handshake of the WebSocket protocol is complete when the EEC answers with its Close frame
                webSocket.close(1000, null)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: okhttp3.Response?) {
                Log.w(TAG, "The notification channel failed: " + t.message)
            }
        }
        val client = http.newBuilder().pingInterval(pingIntervalMillis, TimeUnit.MILLISECONDS).build()
        return NotificationChannel(client.newWebSocket(Request.Builder().url(websocketUri).build(), listener))
    }

    companion object {
        const val TAG = "5GMS-EdgeEnablerClient"

        /** The supported features of the Eees_EASDiscovery API that the EEC names: 1, Notification_test_event, and 2, Notification_websocket (clause 5.2.2 of TS 29.571: the bitmask in hexadecimal) */
        const val NOTIFICATION_FEATURES = "3"
        const val DEFAULT_DUPLICATE_WINDOW_MILLIS = 60_000L
        const val DEFAULT_PING_INTERVAL_MILLIS = 30_000L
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

/** A notification frame of the WebSocket (clause 5.2.5.4 of TS 29.122): the sequence number as it was written, and the content after the headers */
internal class NotificationFrame(val sequence: String, val content: ByteArray) {
    companion object {
        private const val SEQUENCE_PREFIX = "3GPP-WS-Notif-Seq:"
        private val SEPARATOR = "\r\n\r\n".toByteArray()

        /** The frame, or null when it has no sequence number in decimal digits or no empty line after the headers */
        fun parse(bytes: ByteArray): NotificationFrame? {
            val end = indexOf(bytes, SEPARATOR)
            if (end < 0) return null
            val lines = String(bytes, 0, end, Charsets.UTF_8).split("\r\n")
            val first = lines.first()
            if (!first.startsWith(SEQUENCE_PREFIX, ignoreCase = true)) return null
            val sequence = first.substring(SEQUENCE_PREFIX.length).trim()
            if (sequence.isEmpty() || !sequence.all { it in '0'..'9' }) return null
            val declared = lines.drop(1).firstOrNull { it.startsWith("Content-Length:", ignoreCase = true) }
                ?.substringAfter(':')?.trim()?.toIntOrNull()
            val start = end + SEPARATOR.size
            val stop = if (declared != null && declared >= 0 && start + declared <= bytes.size) start + declared else bytes.size
            return NotificationFrame(sequence, bytes.copyOfRange(start, stop))
        }

        private fun indexOf(bytes: ByteArray, pattern: ByteArray): Int {
            for (i in 0..bytes.size - pattern.size) {
                if (pattern.indices.all { bytes[i + it] == pattern[it] }) return i
            }
            return -1
        }
    }
}
