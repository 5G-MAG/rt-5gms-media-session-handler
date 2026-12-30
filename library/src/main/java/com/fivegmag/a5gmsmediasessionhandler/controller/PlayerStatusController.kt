package com.fivegmag.a5gmsmediasessionhandler.controller

import android.os.Bundle
import android.os.Message
import android.util.Log
import com.fivegmag.a5gmscommonlibrary.helpers.PlayerStatusItems
import com.fivegmag.a5gmscommonlibrary.helpers.PlayerStatusRequest
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerBundleKeys as Keys
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerMessageTypes
import com.fivegmag.a5gmscommonlibrary.helpers.StatusInformation
import com.fivegmag.a5gmsmediasessionhandler.models.ClientSessionData
import com.fivegmag.a5gmsmediasessionhandler.service.OutgoingMessageHandler
import com.fivegmag.a5gmsmediasessionhandler.service.toBundle
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap

/**
 * The status of the Media Player as its Media Stream Handler delivered it: the items by the names of table 13.2.6-1 of TS 26.512, the state of table 13.2.2-1 as text,
 * the numbers as Long (whole) or Double (decimal), the arrays of objects as the text of the JSON format that they travel as (see PlayerStatusItems); and the names that
 * were asked for and for which the Media Player has no value.
 */
data class PlayerStatus(val items: Map<String, Any>, val unavailableItems: List<String>) {
    val state: String? get() = items[StatusInformation.STATE] as String?
}

enum class PlayerStatusFailure {
    /** The query names an item that is no item of table 13.2.6-1; nothing was sent */
    UNKNOWN_ITEM,

    /** This Media Session Handler holds no media delivery session of that identifier for the client; nothing was sent */
    NO_MEDIA_DELIVERY_SESSION,

    /** The Media Stream Handler did not answer within the timeout */
    NO_ANSWER,

    /** The Media Stream Handler refused the query, or answered it without a status */
    REFUSED
}

sealed class PlayerStatusResult {
    data class Status(val status: PlayerStatus) : PlayerStatusResult()

    /** [detail]: the names of the unknown items, or the reason that the Media Stream Handler gave */
    data class Failure(val reason: PlayerStatusFailure, val detail: String? = null) : PlayerStatusResult()
}

/**
 * The query of the status of the Media Player at reference point M11d (TS 26.512 clause 12.2.1, item 1: "The ability to query the status of the Media Player at
 * reference point M11d."). The request goes to the Media Stream Handler of the client (GET_PLAYER_STATUS) and the reply (GET_PLAYER_STATUS_REPLY) is delivered to
 * the caller of [query], which suspends until then or until the timeout; the message handler gives the replies to [handleGetPlayerStatusReply]. Queries for the same
 * media delivery session of a client are made one after the other, so that a reply cannot be taken for the answer to another query. A reply that nobody waits for
 * (the query timed out) is ignored. The timeout is an implementation choice, the specification names none: the default is [DEFAULT_TIMEOUT_MS] and the caller may give
 * its own.
 */
class PlayerStatusController(
    private val clientsSessionData: HashMap<Int, ClientSessionData>,
    private val outgoingMessageHandler: OutgoingMessageHandler,
    private val timeoutMs: Long = DEFAULT_TIMEOUT_MS
) : IController {
    companion object {
        const val TAG = "5GMS-PlayerStatusController"

        /** How long a query waits for the answer of the Media Stream Handler unless the caller gives another time */
        const val DEFAULT_TIMEOUT_MS = 1500L
    }

    private val pending = ConcurrentHashMap<String, CompletableDeferred<PlayerStatusResult>>()
    private val turns = ConcurrentHashMap<String, Mutex>()

    private fun key(clientId: Int, mediaDeliverySessionId: String) = "$clientId/$mediaDeliverySessionId"

    /**
     * The status of the Media Player of the media delivery session of the client: the [items] that are asked for (none: all of them) and, for the items that take one
     * (bufferLength, mediaSetting, availableMediaOptions), the [mediaType]
     */
    suspend fun query(
        clientId: Int,
        mediaDeliverySessionId: String,
        items: List<String> = emptyList(),
        mediaType: String? = null,
        timeoutMs: Long = this.timeoutMs
    ): PlayerStatusResult {
        val unknown = PlayerStatusItems.unknown(items)
        if (unknown.isNotEmpty()) return PlayerStatusResult.Failure(PlayerStatusFailure.UNKNOWN_ITEM, unknown.joinToString(", "))
        val session = clientsSessionData[clientId]
        if (session == null || session.mediaDeliverySessionId != mediaDeliverySessionId) {
            return PlayerStatusResult.Failure(PlayerStatusFailure.NO_MEDIA_DELIVERY_SESSION, "no media delivery session [$mediaDeliverySessionId]")
        }
        val key = key(clientId, mediaDeliverySessionId)
        return turns.getOrPut(key) { Mutex() }.withLock {
            val reply = CompletableDeferred<PlayerStatusResult>()
            pending[key] = reply
            try {
                outgoingMessageHandler.sendMessage(
                    SessionHandlerMessageTypes.GET_PLAYER_STATUS,
                    PlayerStatusRequest(mediaDeliverySessionId, items, mediaType).toPayload().toBundle(),
                    session.messenger
                )
                withTimeoutOrNull(timeoutMs) { reply.await() }
                    ?: PlayerStatusResult.Failure(PlayerStatusFailure.NO_ANSWER, "no answer of the Media Stream Handler within $timeoutMs ms")
            } finally {
                pending.remove(key, reply)
            }
        }
    }

    /** The reply of the Media Stream Handler of the client that sent it, for the media delivery session that it names */
    fun handleGetPlayerStatusReply(msg: Message) {
        val data: Bundle = msg.data
        val sessionId = data.getString(Keys.MEDIA_DELIVERY_SESSION_IDENTIFIER)
        if (sessionId == null) {
            Log.w(TAG, "a reply that names no media delivery session is ignored")
            return
        }
        pending[key(ClientKey.of(msg), sessionId)]?.complete(resultOf(data))
    }

    private fun resultOf(data: Bundle): PlayerStatusResult {
        if (!data.getBoolean(Keys.SUCCEEDED)) {
            return PlayerStatusResult.Failure(PlayerStatusFailure.REFUSED, data.getString(Keys.ERROR_REASON))
        }
        val status = data.getBundle(Keys.PLAYER_STATUS)
            ?: return PlayerStatusResult.Failure(PlayerStatusFailure.REFUSED, "the reply carries no status")
        val items = LinkedHashMap<String, Any>()
        for ((name, type) in PlayerStatusItems.WIRE_TYPES) {
            if (!status.containsKey(name)) continue
            items[name] = when (type) {
                PlayerStatusItems.WireType.TEXT, PlayerStatusItems.WireType.JSON -> status.getString(name) ?: continue
                PlayerStatusItems.WireType.WHOLE_NUMBER -> status.getLong(name)
                PlayerStatusItems.WireType.DECIMAL_NUMBER -> status.getDouble(name)
            }
        }
        return PlayerStatusResult.Status(PlayerStatus(items, data.getStringArrayList(Keys.PLAYER_STATUS_UNAVAILABLE_ITEMS).orEmpty()))
    }

    /** The media delivery session of the client ended: the queries that wait for it fail, and its turns are forgotten */
    override fun resetClientSession(clientId: Int) {
        val prefix = "$clientId/"
        for (key in pending.keys.filter { it.startsWith(prefix) }) {
            pending.remove(key)?.complete(PlayerStatusResult.Failure(PlayerStatusFailure.NO_MEDIA_DELIVERY_SESSION, "the media delivery session ended"))
        }
        turns.keys.removeAll { it.startsWith(prefix) }
    }

    override fun reset() {
        for (key in pending.keys.toList()) {
            pending.remove(key)?.complete(PlayerStatusResult.Failure(PlayerStatusFailure.NO_MEDIA_DELIVERY_SESSION, "the media delivery session ended"))
        }
        turns.clear()
    }
}
