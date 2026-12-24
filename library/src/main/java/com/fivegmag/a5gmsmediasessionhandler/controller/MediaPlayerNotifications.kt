package com.fivegmag.a5gmsmediasessionhandler.controller

import android.os.Bundle
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerBundleKeys
import com.fivegmag.a5gmsmediasessionhandler.models.ClientSessionData

/** The status of a transport connection of reference point M4d (TS 26.512 V19.3.0 table 13.2.6-3) as the Media Stream Handler notified it */
data class TransportConnectionInformation(val componentIds: List<String>, val transportProtocol: String?, val numberOfActivePaths: Int?)

/** A notification of the Media Player (table 13.2.5-1) at reference point M11d: the event, the media delivery session it is for and its payload */
data class MediaPlayerNotificationRecord(
    val event: String,
    val mediaDeliverySessionId: String?,
    val errorReason: String?,
    val transportConnection: TransportConnectionInformation?,
    /** OPERATION_POINT_CHANGED: the external reference identifier of the Service Operation Point that is selected now (null: none) */
    val serviceOperationPointReference: String? = null,
    /** AVAILABLE_MEDIA_CHANGED, BUFFER_EMPTY and BUFFER_LOADED: the media type ("video", "audio", "subtitle" or "all") */
    val mediaType: String? = null,
    /** AST_IN_FUTURE: the time before playback will start, in milliseconds */
    val timeBeforePlaybackMs: Long? = null,
    /** SERVICE_DESCRIPTION_VIOLATED: the parameters of the service description that are not met */
    val unmetParameters: List<String>? = null,
    /** METRIC_CHANGED and METRIC_UPDATED: the metric identifier, the unqualified term identifier of the metric (BufferLevel, AvgThroughput) */
    val metricIdentifier: String? = null
)

/**
 * The notifications of the Media Player at reference point M11d (TS 26.512 V19.3.0 clause 13.2.5: "Table 13.2.5-1 provides a list of notification
 * events that are provided by the Media Player to 5GMSd-Aware Applications at reference point M7d and to the Media Session Handler at reference point
 * M11d"). The Media Session Handler keeps the latest notification of each event for the media delivery session (clause 13.2.7: it "may use the
 * notifications, errors and status information provided by the Media Player").
 */
object MediaPlayerNotifications {
    /** The notification in the message of the Media Stream Handler; null when it names no event */
    fun parse(bundle: Bundle): MediaPlayerNotificationRecord? {
        val event = bundle.getString(SessionHandlerBundleKeys.EVENT) ?: return null
        val transport = if (bundle.containsKey(SessionHandlerBundleKeys.TRANSPORT_PROTOCOL) || bundle.containsKey(SessionHandlerBundleKeys.COMPONENT_IDS)) {
            TransportConnectionInformation(
                bundle.getStringArrayList(SessionHandlerBundleKeys.COMPONENT_IDS)?.toList().orEmpty(),
                bundle.getString(SessionHandlerBundleKeys.TRANSPORT_PROTOCOL),
                if (bundle.containsKey(SessionHandlerBundleKeys.NUMBER_OF_ACTIVE_PATHS)) bundle.getInt(SessionHandlerBundleKeys.NUMBER_OF_ACTIVE_PATHS) else null
            )
        } else null
        return MediaPlayerNotificationRecord(
            event, bundle.getString(SessionHandlerBundleKeys.MEDIA_DELIVERY_SESSION_IDENTIFIER), bundle.getString(SessionHandlerBundleKeys.ERROR_REASON), transport,
            bundle.getString(SessionHandlerBundleKeys.SERVICE_OPERATION_POINT_REFERENCE),
            bundle.getString(SessionHandlerBundleKeys.MEDIA_TYPE),
            if (bundle.containsKey(SessionHandlerBundleKeys.TIME_BEFORE_PLAYBACK_MS)) bundle.getLong(SessionHandlerBundleKeys.TIME_BEFORE_PLAYBACK_MS) else null,
            bundle.getStringArrayList(SessionHandlerBundleKeys.UNMET_PARAMETERS)?.toList(),
            bundle.getString(SessionHandlerBundleKeys.METRIC_IDENTIFIER)
        )
    }

    /** Keeps the notification for the session; a notification that is for another media delivery session than the one of the client is not kept (false) */
    fun record(session: ClientSessionData?, notification: MediaPlayerNotificationRecord): Boolean {
        if (session == null || notification.mediaDeliverySessionId != session.mediaDeliverySessionId) return false
        session.mediaPlayerNotifications[notification.event] = notification
        return true
    }
}
