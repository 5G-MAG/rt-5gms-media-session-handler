package com.fivegmag.a5gmsmediasessionhandler

import android.os.Bundle
import android.os.Handler
import android.os.Message
import android.os.Messenger
import com.fivegmag.a5gmscommonlibrary.helpers.PlayerStates
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerBundleKeys as Keys
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerMessageTypes
import com.fivegmag.a5gmscommonlibrary.models.ServiceAccessInformation
import com.fivegmag.a5gmsmediasessionhandler.controller.ClientKey
import com.fivegmag.a5gmsmediasessionhandler.models.ClientSessionData
import com.fivegmag.a5gmsmediasessionhandler.models.GeneralSessionStatus
import com.fivegmag.a5gmsmediasessionhandler.service.IncomingMessageHandler
import com.fivegmag.a5gmsmediasessionhandler.service.OutgoingMessageHandler
import com.google.gson.Gson
import io.mockk.every
import io.mockk.mockk
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Properties
import java.util.Timer

/**
 * The interactions between the Media Session Handler and the Media Access Function at reference point M11 cite the relevant media delivery session
 * identifier (clause 5.4.2.1 of TS 26.510). The Media Stream Handler cites the identifier of the media delivery session that it plays in every status message.
 * A status message that cites another media delivery session than the one that the Media Session Handler holds for the client (a message of a playback that was
 * sent before the client began the new session and reaches the Media Session Handler after it) is not a status of the current session: it does not end the
 * reporting and the checks of the Service Access Information of the new session, and does not start its reporting before the Media Player has begun it.
 */
class StatusOfAnotherMediaDeliverySessionUnitTest {
    private val sessions = HashMap<Int, ClientSessionData>()
    private val outgoing: OutgoingMessageHandler = mockk(relaxed = true)
    private val handler = IncomingMessageHandler(sessions, outgoing)
    private val replyTo = Messenger(null as Handler?)
    private val clientId = ClientKey.of(edgeMessage(SessionHandlerMessageTypes.STATUS_MESSAGE, replyTo))
    private val timer = Timer(true)
    private val sentTypes = java.util.concurrent.CopyOnWriteArrayList<Int>()

    @Before
    fun start() {
        every { outgoing.sendMessage(any(), any(), any()) } answers { sentTypes.add(firstArg()) }
        handler.initialize(Properties().apply { setProperty("defaultServiceAccessInformationTimerInterval", "3600") })
        val data = ClientSessionData(replyTo)
        data.mediaDeliverySessionId = "mds-2"
        data.generalStatus = GeneralSessionStatus("movie-7", "http://127.0.0.1/sai/manifest.mpd")
        data.accessToken = "t"
        data.serviceAccessInformationSessionData.serviceAccessInformation = Gson().fromJson(
            "{\"provisioningSessionId\":\"ps1\",\"clientConsumptionReportingConfiguration\":{\"serverAddresses\":[\"http://127.0.0.1:1/m5/\"],\"samplePercentage\":100," +
                "\"reportingInterval\":5,\"accessReporting\":false}}",
            ServiceAccessInformation::class.java
        )
        sessions[clientId] = data
    }

    @After
    fun stop() {
        timer.cancel()
        handler.reset()
    }

    /** A status message of the Media Stream Handler: the state, and the media delivery session identifier that it cites (none for null) */
    private fun status(state: String, cited: String?) {
        val bundle = mockk<Bundle>(relaxed = true)
        every { bundle.containsKey(any()) } returns false
        every { bundle.getString(Keys.CLIENT_INSTANCE_ID) } returns null
        every { bundle.getString("playbackState", "") } returns state
        every { bundle.getString("playbackState") } returns state
        every { bundle.getString(Keys.MEDIA_DELIVERY_SESSION_IDENTIFIER) } returns cited
        val msg = mockk<Message>(relaxed = true)
        every { msg.data } returns bundle
        every { msg.peekData() } returns bundle
        msg.replyTo = replyTo
        msg.what = SessionHandlerMessageTypes.STATUS_MESSAGE
        handler.IncomingHandler().handleMessage(msg)
    }

    /** The notification of the properties of the MPD that the Media Stream Handler sends, with the media delivery session identifier that it cites (none for null) */
    private fun manifest(cited: String?) {
        val bundle = mockk<Bundle>(relaxed = true)
        every { bundle.containsKey(any()) } returns false
        every { bundle.getString(Keys.CLIENT_INSTANCE_ID) } returns null
        every { bundle.getString(Keys.MEDIA_DELIVERY_SESSION_IDENTIFIER) } returns cited
        val msg = mockk<Message>(relaxed = true)
        every { msg.data } returns bundle
        every { msg.peekData() } returns bundle
        msg.replyTo = replyTo
        msg.what = SessionHandlerMessageTypes.MANIFEST_NOTIFICATION
        handler.IncomingHandler().handleMessage(msg)
    }

    private fun armTimers() {
        sessions[clientId]!!.consumptionReportingSessionData.reportingTimer = timer
        sessions[clientId]!!.serviceAccessInformationSessionData.requestTimer = timer
    }

    // The end of the playback of the earlier session reaches the Media Session Handler when the client has begun the new session: the checks and the reporting of the
    // new session go on
    @Test
    fun theEndOfAnEarlierSessionDoesNotStopTheReportingAndTheChecksOfTheNewSession() {
        armTimers()
        status(PlayerStates.ENDED, "mds-1")
        assertNotNull("the reporting timer of the new session was stopped", sessions[clientId]!!.consumptionReportingSessionData.reportingTimer)
        assertNotNull("the checks of the Service Access Information of the new session were stopped", sessions[clientId]!!.serviceAccessInformationSessionData.requestTimer)
        assertEquals(PlayerStates.UNKNOWN, sessions[clientId]!!.playbackState)
    }

    // The Media Player of the earlier session is ready again (after a rebuffering) when the new session has not begun playing: the reporting of the new session does not start
    @Test
    fun theReadyStateOfAnEarlierSessionDoesNotStartTheReportingOfTheNewSession() {
        status(PlayerStates.READY, "mds-1")
        assertFalse("the reporting of the new session was started by the state of the earlier one", sessions[clientId]!!.initializedSession)
        assertNull(sessions[clientId]!!.consumptionReportingSessionData.reportingTimer)
        assertTrue("the Media Player was asked for a report of the new session", SessionHandlerMessageTypes.GET_CONSUMPTION_REPORT !in sentTypes)
        // and the state of the new session is then the one of its own Media Player
        status(PlayerStates.READY, "mds-2")
        assertTrue(sessions[clientId]!!.initializedSession)
    }

    // The control: the end that cites the current session stops its reporting and its checks
    @Test
    fun theEndThatCitesTheCurrentSessionStopsTheReportingAndTheChecks() {
        armTimers()
        status(PlayerStates.ENDED, "mds-2")
        assertNull(sessions[clientId]!!.consumptionReportingSessionData.reportingTimer)
        assertNull(sessions[clientId]!!.serviceAccessInformationSessionData.requestTimer)
        assertEquals(PlayerStates.ENDED, sessions[clientId]!!.playbackState)
    }

    // The control: a Media Stream Handler that cites no session (the citation is not mandatory for its message) is taken as before
    @Test
    fun theEndThatCitesNoSessionStopsTheReportingAndTheChecks() {
        armTimers()
        status(PlayerStates.ENDED, null)
        assertNull(sessions[clientId]!!.consumptionReportingSessionData.reportingTimer)
        assertNull(sessions[clientId]!!.serviceAccessInformationSessionData.requestTimer)
    }

    // The properties of the MPD of the earlier session are not those of the new session (they decide the end-of-session handling of the new one)
    @Test
    fun theManifestPropertiesOfAnEarlierSessionAreNotTakenForTheNewSession() {
        manifest("mds-1")
        assertNull(sessions[clientId]!!.manifestParameters)
    }

    // The controls: the properties that cite the current session, or none, are taken
    @Test
    fun theManifestPropertiesThatCiteTheCurrentSessionAreTaken() {
        manifest("mds-2")
        assertNotNull(sessions[clientId]!!.manifestParameters)
    }

    @Test
    fun theManifestPropertiesThatCiteNoSessionAreTaken() {
        manifest(null)
        assertNotNull(sessions[clientId]!!.manifestParameters)
    }
}
