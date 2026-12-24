package com.fivegmag.a5gmsmediasessionhandler

import android.os.Handler
import android.os.Messenger
import com.fivegmag.a5gmscommonlibrary.helpers.EdgeApplicationClientBundleKeys as Keys
import com.fivegmag.a5gmscommonlibrary.helpers.EdgeApplicationClientMessageTypes
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerBundleKeys
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerMessageTypes
import com.fivegmag.a5gmsmediasessionhandler.controller.AcRegistrationRequest
import com.fivegmag.a5gmsmediasessionhandler.controller.AcRegistrationUpdateRequest
import com.fivegmag.a5gmsmediasessionhandler.controller.EdgeAcOutcome
import com.fivegmag.a5gmsmediasessionhandler.controller.EdgeApplicationClients
import com.fivegmag.a5gmsmediasessionhandler.controller.EdgeController
import com.fivegmag.a5gmsmediasessionhandler.models.ClientSessionData
import com.fivegmag.a5gmsmediasessionhandler.service.IncomingMessageHandler
import com.fivegmag.a5gmsmediasessionhandler.service.OutgoingMessageHandler
import io.mockk.mockk
import io.mockk.verify
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Properties

/**
 * The AC deregistration of the EDGE-5 API of the EEC in the Media Session Handler (Eeec_ACRegistration_Deregister, clauses 8.14.4.2.3, 8.14.2.2.4,
 * 8.14.3.6 and 8.14.3.7 of TS 23.558; case 81b5b6e028a0 of ProjectTrackers issue 249): the AC names its registration by the registration ID, the
 * EEC checks the security credentials and validates the request, deregisters the AC and answers; the failure response has the cause. A client
 * that unregisters from the Media Session Handler leaves no registration behind.
 */
class EdgeAcDeregistrationUnitTest {
    private val clients = EdgeApplicationClients(EdgeController())
    private val profile = """{"acId": "com.example.player"}"""
    private fun register(owner: Int = 1) =
        (clients.register(owner, AcRegistrationRequest(profile, "credentials", null, null, null)) as EdgeAcOutcome.Success).value.registrationId
    private val registrationId = register()

    private fun cause(outcome: EdgeAcOutcome<*>) = (outcome as EdgeAcOutcome.Failure).cause

    @Test
    fun case_81b5b6e028a0_aDeregistrationRemovesTheRegistration() {
        assertTrue(clients.deregister(1, registrationId, "credentials") is EdgeAcOutcome.Success)
        assertNull(clients.registrationOf(1, registrationId))
    }

    // the registration is gone, so the identifier is not known any more, whatever is done with it
    @Test
    fun case_81b5b6e028a0_aRegistrationThatWasDeregisteredIsNotKnownAnyMore() {
        clients.deregister(1, registrationId, "credentials")
        assertTrue(cause(clients.deregister(1, registrationId, "credentials")).contains(registrationId))
        assertTrue(cause(clients.update(1, AcRegistrationUpdateRequest(registrationId, "credentials", null, null, null, null))).contains(registrationId))
    }

    // table 8.14.3.6-1: the registration ID and the security credentials are mandatory
    @Test
    fun case_81b5b6e028a0_aDeregistrationWithoutRegistrationIdOrCredentialsFails() {
        assertTrue(cause(clients.deregister(1, null, "credentials")).contains("registration ID"))
        assertTrue(cause(clients.deregister(1, registrationId, null)).contains("security credentials"))
        assertNotNull(clients.registrationOf(1, registrationId))
    }

    @Test
    fun case_81b5b6e028a0_aRegistrationThatTheClientDidNotMakeCannotBeDeregistered() {
        assertTrue(cause(clients.deregister(2, registrationId, "credentials")).contains(registrationId))
        assertNotNull(clients.registrationOf(1, registrationId))
    }

    @Test
    fun case_81b5b6e028a0_aClientThatUnregistersLeavesNoRegistrationBehind() {
        val other = register(2)
        val second = register(1)
        clients.unregisterClient(1)
        assertNull(clients.registrationOf(1, registrationId))
        assertNull(clients.registrationOf(1, second))
        assertNotNull(clients.registrationOf(2, other))
    }

    // ---- the message of the Messenger of the Media Session Handler

    private val recorder = BundleRecorder()
    private val outgoing = mockk<OutgoingMessageHandler>(relaxed = true)
    private val sessions = HashMap<Int, ClientSessionData>()
    private val handler = IncomingMessageHandler(sessions, outgoing)
    private val replyTo = Messenger(null as Handler?)

    @Before
    fun start() {
        recorder.start()
        handler.initialize(Properties().apply { setProperty("defaultServiceAccessInformationTimerInterval", "3600") })
    }

    @After
    fun stop() {
        handler.reset()
        recorder.stop()
    }

    private fun send(what: Int, vararg entries: Pair<String, Any?>) {
        recorder.clear()
        handler.IncomingHandler().handleMessage(edgeMessage(what, replyTo, *entries))
    }

    private fun registerThroughTheMessenger(): String {
        send(EdgeApplicationClientMessageTypes.AC_REGISTRATION_REQUEST, Keys.AC_PROFILE to profile, Keys.SECURITY_CREDENTIALS to "credentials")
        return recorder.values[Keys.REGISTRATION_ID] as String
    }

    @Test
    fun case_81b5b6e028a0_theDeregistrationMessageIsAnsweredWithTheSuccessfulResponse() {
        val id = registerThroughTheMessenger()
        send(EdgeApplicationClientMessageTypes.AC_REGISTRATION_DEREGISTER, Keys.REGISTRATION_ID to id, Keys.SECURITY_CREDENTIALS to "credentials")
        verify(exactly = 1) { outgoing.sendMessage(EdgeApplicationClientMessageTypes.AC_REGISTRATION_DEREGISTER_REPLY, any(), replyTo) }
        assertEquals(true, recorder.values[SessionHandlerBundleKeys.SUCCEEDED])
        assertNull(recorder.values[Keys.CAUSE])
        // the second deregistration finds nothing
        send(EdgeApplicationClientMessageTypes.AC_REGISTRATION_DEREGISTER, Keys.REGISTRATION_ID to id, Keys.SECURITY_CREDENTIALS to "credentials")
        assertEquals(false, recorder.values[SessionHandlerBundleKeys.SUCCEEDED])
        assertTrue((recorder.values[Keys.CAUSE] as String).contains(id))
    }

    // the Media Session Handler ends the registrations of a client when the client unregisters from it
    @Test
    fun case_81b5b6e028a0_theRegistrationsEndWhenTheClientUnregistersFromTheMediaSessionHandler() {
        val id = registerThroughTheMessenger()
        send(SessionHandlerMessageTypes.UNREGISTER_CLIENT)
        send(EdgeApplicationClientMessageTypes.AC_REGISTRATION_UPDATE, Keys.REGISTRATION_ID to id, Keys.SECURITY_CREDENTIALS to "credentials")
        assertEquals(false, recorder.values[SessionHandlerBundleKeys.SUCCEEDED])
        assertTrue((recorder.values[Keys.CAUSE] as String).contains(id))
    }
}
