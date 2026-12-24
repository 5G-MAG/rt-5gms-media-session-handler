package com.fivegmag.a5gmsmediasessionhandler

import android.os.Handler
import android.os.Messenger
import com.fivegmag.a5gmscommonlibrary.helpers.AcrActions
import com.fivegmag.a5gmscommonlibrary.helpers.EdgeApplicationClientBundleKeys as Keys
import com.fivegmag.a5gmscommonlibrary.helpers.EdgeApplicationClientMessageTypes
import com.fivegmag.a5gmscommonlibrary.helpers.EecServices
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerBundleKeys
import com.fivegmag.a5gmsmediasessionhandler.controller.AcrTriggerRequest
import com.fivegmag.a5gmsmediasessionhandler.controller.EdgeAcOutcome
import com.fivegmag.a5gmsmediasessionhandler.controller.EdgeApplicationClients
import com.fivegmag.a5gmsmediasessionhandler.controller.EdgeController
import com.fivegmag.a5gmsmediasessionhandler.controller.ServicesSubscriptionRequest
import com.fivegmag.a5gmsmediasessionhandler.models.ClientSessionData
import com.fivegmag.a5gmsmediasessionhandler.service.IncomingMessageHandler
import com.fivegmag.a5gmsmediasessionhandler.service.OutgoingMessageHandler
import io.mockk.mockk
import io.mockk.verify
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Properties

/**
 * The ACR trigger request of the EDGE-5 API of the EEC in the Media Session Handler (Eeec_ACRTrigger_Request, clauses 8.14.4.4.1, 8.14.2.4, 8.14.3.10
 * and 8.14.3.11 of TS 23.558; case 81b5b6e028a0 of ProjectTrackers issue 249): the EEC checks the security credentials of the AC, validates the request
 * and answers. The pre-condition of the procedure is that the AC has subscribed for ACR notifications; the EEC does not handle the ACR service, so it
 * confirms no such subscription and answers every valid request with the failure response.
 */
class EdgeAcAcrTriggerUnitTest {
    private val ecs = EdgeServerDouble()
    private val edge = EdgeController(OkHttpClient()).also {
        it.ecsApiRoot = ecs.apiRoot
        it.eecId = "eec-1"
        it.background = { task -> task.run() }
    }
    private val clients = EdgeApplicationClients(edge)
    private val profile = """{"acId": "com.example.player", "acType": "media"}"""

    @After
    fun stopDouble() = ecs.close()

    private fun trigger(
        acProfile: String? = profile,
        credentials: String? = "credentials",
        action: String? = AcrActions.ACR_DETECTION,
        sEas: String? = "5gms-as"
    ) = clients.triggerAcr(1, AcrTriggerRequest(acProfile, credentials, action, sEas))

    private fun cause(outcome: EdgeAcOutcome<*>) = (outcome as EdgeAcOutcome.Failure).cause

    // pre-condition of clause 8.14.2.4: the AC has subscribed for ACR notifications, which this EEC cannot confirm, so the response is a failure that says so
    @Test
    fun case_81b5b6e028a0_aValidRequestGetsTheFailureResponseBecauseTheAcHasNotSubscribedForAcr() {
        assertTrue(cause(trigger(action = AcrActions.ACR_DETECTION)).contains("subscribed for ACR notifications"))
        assertTrue(cause(trigger(action = AcrActions.ACR_INITIATION)).contains("subscribed for ACR notifications"))
    }

    @Test
    fun case_81b5b6e028a0_aSubscriptionThatRequiresAcrDoesNotConfirmItSoTheRequestStillFails() {
        val outcome = clients.subscribe(
            1, mockk<Messenger>(),
            ServicesSubscriptionRequest(profile, "credentials", null, listOf(EecServices.ACR, EecServices.EAS_DISCOVERY))
        ) as EdgeAcOutcome.Success
        assertEquals(listOf(EecServices.EAS_DISCOVERY), outcome.value.confirmedServices)
        assertTrue(cause(trigger()).contains("subscribed for ACR notifications"))
    }

    @Test
    fun case_81b5b6e028a0_theRequestAsksNoServer() {
        trigger()
        assertEquals(0, ecs.requests.size)
    }

    // step 2: the EEC checks the security credentials and validates the request (table 8.14.3.10-1: the action and the S-EAS information are mandatory)
    @Test
    fun case_81b5b6e028a0_aRequestThatIsNotValidFailsWithTheCauseOfThat() {
        assertTrue(cause(trigger(credentials = null)).contains("security credentials"))
        assertTrue(cause(trigger(credentials = " ")).contains("security credentials"))
        assertTrue(cause(trigger(acProfile = null)).contains("AC profile"))
        assertTrue(cause(trigger(acProfile = """{"acType": "x"}""")).contains("AC profile"))
        assertTrue(cause(trigger(action = null)).contains("requested ACR action"))
        assertTrue(cause(trigger(action = "ACR_CANCEL")).contains("requested ACR action"))
        assertTrue(cause(trigger(sEas = null)).contains("S-EAS information"))
        assertTrue(cause(trigger(sEas = " ")).contains("S-EAS information"))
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

    private fun send(vararg entries: Pair<String, Any?>) {
        recorder.clear()
        handler.IncomingHandler().handleMessage(edgeMessage(EdgeApplicationClientMessageTypes.ACR_TRIGGER_REQUEST, replyTo, *entries))
        verify(timeout = 10000, exactly = 1) { outgoing.sendMessage(EdgeApplicationClientMessageTypes.ACR_TRIGGER_REQUEST_REPLY, any(), replyTo) }
    }

    @Test
    fun case_81b5b6e028a0_theAcrTriggerMessageIsAnsweredWithTheFailureResponseAndItsCause() {
        send(
            Keys.AC_PROFILE to profile, Keys.SECURITY_CREDENTIALS to "credentials", Keys.REQUESTED_ACR_ACTION to AcrActions.ACR_INITIATION,
            Keys.S_EAS_INFORMATION to "5gms-as"
        )
        assertEquals(false, recorder.values[SessionHandlerBundleKeys.SUCCEEDED])
        assertTrue((recorder.values[Keys.CAUSE] as String).contains("subscribed for ACR notifications"))
    }

    @Test
    fun case_81b5b6e028a0_theAcrTriggerMessageThatIsNotValidIsAnsweredWithTheCauseOfThat() {
        send(Keys.AC_PROFILE to profile, Keys.REQUESTED_ACR_ACTION to AcrActions.ACR_DETECTION, Keys.S_EAS_INFORMATION to "5gms-as")
        assertEquals(false, recorder.values[SessionHandlerBundleKeys.SUCCEEDED])
        assertTrue((recorder.values[Keys.CAUSE] as String).contains("security credentials"))
        assertNull(recorder.values[Keys.SUBSCRIPTION_ID])
    }
}
