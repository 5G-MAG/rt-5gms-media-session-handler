package com.fivegmag.a5gmsmediasessionhandler

import android.os.Bundle
import android.os.Handler
import android.os.Message
import android.os.Messenger
import com.fivegmag.a5gmscommonlibrary.helpers.MediaPlayerMessageTypes
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerBundleKeys
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerMessageTypes
import com.fivegmag.a5gmsmediasessionhandler.controller.MediaPlayerNotifications
import com.fivegmag.a5gmsmediasessionhandler.controller.TransportConnectionInformation
import com.fivegmag.a5gmsmediasessionhandler.models.ClientSessionData
import com.fivegmag.a5gmsmediasessionhandler.models.ManifestParameters
import com.fivegmag.a5gmsmediasessionhandler.service.IncomingMessageHandler
import com.fivegmag.a5gmsmediasessionhandler.service.OutgoingMessageHandler
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The notifications of the Media Player at reference point M11d (TS 26.512 clause 13.2.5; clause 4.9.1A: the Media Player informs the Media
 * Session Handler about changes to the status of the reference point M4d transport connections)
 */
class MediaPlayerNotificationUnitTest {
    private fun bundle(
        event: String?, session: String?, reason: String? = null, components: List<String>? = null, protocol: String? = null, paths: Int? = null,
        operationPoint: String? = null, mediaType: String? = null, timeBeforePlaybackMs: Long? = null, unmet: List<String>? = null,
        metric: String? = null
    ): Bundle {
        val bundle = mockk<Bundle>(relaxed = true)
        every { bundle.getString(SessionHandlerBundleKeys.METRIC_IDENTIFIER) } returns metric
        every { bundle.getStringArrayList(SessionHandlerBundleKeys.UNMET_PARAMETERS) } returns unmet?.let { ArrayList(it) }
        every { bundle.getString(SessionHandlerBundleKeys.MEDIA_TYPE) } returns mediaType
        every { bundle.containsKey(SessionHandlerBundleKeys.TIME_BEFORE_PLAYBACK_MS) } returns (timeBeforePlaybackMs != null)
        every { bundle.getLong(SessionHandlerBundleKeys.TIME_BEFORE_PLAYBACK_MS) } returns (timeBeforePlaybackMs ?: 0L)
        every { bundle.getString(SessionHandlerBundleKeys.SERVICE_OPERATION_POINT_REFERENCE) } returns operationPoint
        every { bundle.getString(SessionHandlerBundleKeys.EVENT) } returns event
        every { bundle.getString(SessionHandlerBundleKeys.MEDIA_DELIVERY_SESSION_IDENTIFIER) } returns session
        every { bundle.getString(SessionHandlerBundleKeys.ERROR_REASON) } returns reason
        every { bundle.containsKey(SessionHandlerBundleKeys.COMPONENT_IDS) } returns (components != null)
        every { bundle.getStringArrayList(SessionHandlerBundleKeys.COMPONENT_IDS) } returns components?.let { ArrayList(it) }
        every { bundle.containsKey(SessionHandlerBundleKeys.TRANSPORT_PROTOCOL) } returns (protocol != null)
        every { bundle.getString(SessionHandlerBundleKeys.TRANSPORT_PROTOCOL) } returns protocol
        every { bundle.containsKey(SessionHandlerBundleKeys.NUMBER_OF_ACTIVE_PATHS) } returns (paths != null)
        every { bundle.getInt(SessionHandlerBundleKeys.NUMBER_OF_ACTIVE_PATHS) } returns (paths ?: 0)
        return bundle
    }

    // Table 13.2.6-3: componentIds, transportProtocol and numberOfActivePaths of the status of the transport connection that changed
    @Test
    fun case_90dd7e47ac56_9c685cb63f36_aTransportConnectionNotificationIsRead() {
        val notification = MediaPlayerNotifications.parse(
            bundle("TRANSPORT_CONNECTION_STATUS_CHANGED", "sid-1", components = listOf("v1", "a1"), protocol = "TRANSPORT_PROTOCOL_TCP", paths = 1)
        )!!
        assertEquals("TRANSPORT_CONNECTION_STATUS_CHANGED", notification.event)
        assertEquals("sid-1", notification.mediaDeliverySessionId)
        assertNull(notification.errorReason)
        assertEquals(TransportConnectionInformation(listOf("v1", "a1"), "TRANSPORT_PROTOCOL_TCP", 1), notification.transportConnection)
    }

    @Test
    fun case_90dd7e47ac56_9c685cb63f36_aNotificationWithAnErrorReasonAndNoTransportConnectionIsRead() {
        val notification = MediaPlayerNotifications.parse(bundle("DOWNLOAD_ERROR", "sid-1", reason = "ERROR_DOWNLOAD_DEADLINE_MISSED"))!!
        assertEquals("ERROR_DOWNLOAD_DEADLINE_MISSED", notification.errorReason)
        assertNull(notification.transportConnection)
    }

    // Table 13.2.5-1: OPERATION_POINT_CHANGED has the external reference identifier of the Service Operation Point that is selected now
    @Test
    fun case_eea760fc1335_anOperationPointChangeHasTheReferenceOfTheSelectedPoint() {
        val notification = MediaPlayerNotifications.parse(bundle("OPERATION_POINT_CHANGED", "sid-1", operationPoint = "2"))!!
        assertEquals("2", notification.serviceOperationPointReference)
        val session = ClientSessionData(Messenger(null as Handler?), mediaDeliverySessionId = "sid-1")
        assertTrue(MediaPlayerNotifications.record(session, notification))
        assertEquals("2", session.mediaPlayerNotifications["OPERATION_POINT_CHANGED"]!!.serviceOperationPointReference)
        assertNull(MediaPlayerNotifications.parse(bundle("OPERATION_POINT_CHANGED", "sid-1"))!!.serviceOperationPointReference)
    }

    // Table 13.2.5-1: AVAILABLE_MEDIA_CHANGED, BUFFER_EMPTY and BUFFER_LOADED have a media type, AST_IN_FUTURE the time before playback will start
    @Test
    fun case_fbf33b7a4eb4_theMediaTypeAndTheTimeBeforePlaybackStartsAreRead() {
        val media = MediaPlayerNotifications.parse(bundle("BUFFER_EMPTY", "sid-1", mediaType = "video"))!!
        assertEquals("video", media.mediaType)
        assertNull(media.timeBeforePlaybackMs)
        val ast = MediaPlayerNotifications.parse(bundle("AST_IN_FUTURE", "sid-1", timeBeforePlaybackMs = 4500L))!!
        assertEquals(4500L, ast.timeBeforePlaybackMs)
        assertNull(ast.mediaType)
        val session = ClientSessionData(Messenger(null as Handler?), mediaDeliverySessionId = "sid-1")
        assertTrue(MediaPlayerNotifications.record(session, ast))
        assertEquals(4500L, session.mediaPlayerNotifications["AST_IN_FUTURE"]!!.timeBeforePlaybackMs)
    }

    // Table 13.2.5-1: SERVICE_DESCRIPTION_VIOLATED has the parameters of the service description that are not met
    @Test
    fun case_fbf33b7a4eb4_theUnmetParametersOfAServiceDescriptionAreRead() {
        val violated = MediaPlayerNotifications.parse(bundle("SERVICE_DESCRIPTION_VIOLATED", "sid-1", unmet = listOf("latency.max", "playbackRate.min")))!!
        assertEquals(listOf("latency.max", "playbackRate.min"), violated.unmetParameters)
        assertNull(MediaPlayerNotifications.parse(bundle("BUFFER_EMPTY", "sid-1", mediaType = "video"))!!.unmetParameters)
    }

    // Table 13.2.5-1: METRIC_CHANGED and METRIC_UPDATED have the metric identifier
    @Test
    fun case_fbf33b7a4eb4_theMetricIdentifierOfAMetricNotificationIsRead() {
        assertEquals("BufferLevel", MediaPlayerNotifications.parse(bundle("METRIC_CHANGED", "sid-1", metric = "BufferLevel"))!!.metricIdentifier)
        assertEquals("AvgThroughput", MediaPlayerNotifications.parse(bundle("METRIC_UPDATED", "sid-1", metric = "AvgThroughput"))!!.metricIdentifier)
        assertNull(MediaPlayerNotifications.parse(bundle("METRIC_ADDED", "sid-1"))!!.metricIdentifier)
    }

    @Test
    fun case_90dd7e47ac56_aMessageThatNamesNoEventIsNoNotification() {
        assertNull(MediaPlayerNotifications.parse(bundle(null, "sid-1")))
    }

    // The latest notification of each event is kept for the media delivery session that it is for
    @Test
    fun case_90dd7e47ac56_theLatestNotificationOfAnEventIsKeptForItsSession() {
        val session = ClientSessionData(Messenger(null as Handler?), mediaDeliverySessionId = "sid-1")
        val first = MediaPlayerNotifications.parse(bundle("TRANSPORT_CONNECTION_STATUS_CHANGED", "sid-1", components = listOf("v1"), protocol = "TRANSPORT_PROTOCOL_TCP", paths = 1))!!
        val second = MediaPlayerNotifications.parse(bundle("TRANSPORT_CONNECTION_STATUS_CHANGED", "sid-1", components = listOf("v1", "a1"), protocol = "TRANSPORT_PROTOCOL_TCP", paths = 1))!!
        assertTrue(MediaPlayerNotifications.record(session, first))
        assertTrue(MediaPlayerNotifications.record(session, second))
        assertEquals(second, session.mediaPlayerNotifications["TRANSPORT_CONNECTION_STATUS_CHANGED"])
        assertEquals(1, session.mediaPlayerNotifications.size)
    }

    @Test
    fun case_90dd7e47ac56_aNotificationOfAnotherSessionIsNotKept() {
        val session = ClientSessionData(Messenger(null as Handler?), mediaDeliverySessionId = "sid-1")
        assertFalse(MediaPlayerNotifications.record(session, MediaPlayerNotifications.parse(bundle("CAN_PLAY", "sid-2"))!!))
        assertFalse(MediaPlayerNotifications.record(null, MediaPlayerNotifications.parse(bundle("CAN_PLAY", "sid-1"))!!))
        assertTrue(session.mediaPlayerNotifications.isEmpty())
    }

    // The message of the Media Stream Handler reaches the session of its client
    @Test
    fun case_90dd7e47ac56_9c685cb63f36_bad5e53fd91c_theMessageOfTheMediaStreamHandlerIsKeptForTheSessionOfItsClient() {
        val sessions = HashMap<Int, ClientSessionData>()
        val handler = IncomingMessageHandler(sessions, mockk<OutgoingMessageHandler>(relaxed = true))
        val msg = mockk<Message>(relaxed = true)
        val data = bundle("TRANSPORT_CONNECTION_STATUS_CHANGED", "sid-1", components = listOf("v1"), protocol = "TRANSPORT_PROTOCOL_TCP", paths = 1)
        every { msg.data } returns data
        every { msg.peekData() } returns data
        every { data.getString(SessionHandlerBundleKeys.CLIENT_INSTANCE_ID) } returns "i1"
        msg.what = MediaPlayerMessageTypes.MEDIA_PLAYER_NOTIFICATION
        val key = com.fivegmag.a5gmsmediasessionhandler.controller.ClientKey.of(msg)
        sessions[key] = ClientSessionData(Messenger(null as Handler?), mediaDeliverySessionId = "sid-1")
        handler.IncomingHandler().handleMessage(msg)
        assertEquals(listOf("v1"), sessions[key]!!.mediaPlayerNotifications["TRANSPORT_CONNECTION_STATUS_CHANGED"]!!.transportConnection!!.componentIds)
    }

    // Step 10 of the call flow of the Media Session Handler for DASH streaming (clause 5.2.3 of TS 26.501): the Media Player notifies the Media Session Handler about the MPD,
    // and the notification may contain parameters from the MPD, which the Media Session Handler keeps for the session of the client
    @Test
    fun case_6b1b82a1ea4b_theNotificationAboutTheMpdKeepsItsParametersForTheSessionOfTheClient() {
        val sessions = HashMap<Int, ClientSessionData>()
        val handler = IncomingMessageHandler(sessions, mockk<OutgoingMessageHandler>(relaxed = true))
        val msg = mockk<Message>(relaxed = true)
        val data = mockk<Bundle>(relaxed = true)
        every { msg.data } returns data
        every { msg.peekData() } returns data
        every { data.getString(SessionHandlerBundleKeys.CLIENT_INSTANCE_ID) } returns "i1"
        every { data.getBoolean(SessionHandlerBundleKeys.MPD_DYNAMIC) } returns true
        every { data.containsKey(SessionHandlerBundleKeys.MPD_DURATION_MS) } returns true
        every { data.getLong(SessionHandlerBundleKeys.MPD_DURATION_MS) } returns 600000L
        every { data.containsKey(SessionHandlerBundleKeys.MPD_MIN_BUFFER_TIME_MS) } returns false
        every { data.getInt(SessionHandlerBundleKeys.MPD_PERIOD_COUNT) } returns 2
        msg.what = SessionHandlerMessageTypes.MANIFEST_NOTIFICATION
        val key = com.fivegmag.a5gmsmediasessionhandler.controller.ClientKey.of(msg)
        sessions[key] = ClientSessionData(Messenger(null as Handler?))
        handler.IncomingHandler().handleMessage(msg)
        assertEquals(ManifestParameters(true, 600000L, null, 2), sessions[key]!!.manifestParameters)
    }
}
