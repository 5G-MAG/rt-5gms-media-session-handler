package com.fivegmag.a5gmsmediasessionhandler

import android.os.Handler
import android.os.Messenger
import com.fivegmag.a5gmscommonlibrary.helpers.EdgeApplicationClientBundleKeys as Keys
import com.fivegmag.a5gmscommonlibrary.helpers.EdgeApplicationClientMessageTypes
import com.fivegmag.a5gmscommonlibrary.helpers.EecServices
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerBundleKeys
import com.fivegmag.a5gmsmediasessionhandler.controller.EdgeAcOutcome
import com.fivegmag.a5gmsmediasessionhandler.controller.EdgeApplicationClients
import com.fivegmag.a5gmsmediasessionhandler.controller.EdgeController
import com.fivegmag.a5gmsmediasessionhandler.controller.ServicesSubscriptionRequest
import com.fivegmag.a5gmsmediasessionhandler.controller.ServicesSubscriptionUpdateRequest
import com.fivegmag.a5gmsmediasessionhandler.models.ClientSessionData
import com.fivegmag.a5gmsmediasessionhandler.service.IncomingMessageHandler
import com.fivegmag.a5gmsmediasessionhandler.service.OutgoingMessageHandler
import io.mockk.mockk
import io.mockk.verify
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Properties

/**
 * The unsubscribe of the EEC services of the EDGE-5 API of the EEC in the Media Session Handler (Eeec_Services_Unsubscribe, clauses 8.14.4.5.4,
 * 8.14.2.5.5, 8.14.3.17 and 8.14.3.18 of TS 23.558; case 81b5b6e028a0 of ProjectTrackers issue 249): the EEC checks the security credentials of the AC
 * and validates the request, ends the subscription and answers; the AC is not notified of it any more. The ECS and the EES are doubles.
 */
class EdgeAcServicesUnsubscribeUnitTest {
    private val ecs = EdgeServerDouble()
    private val ees = EdgeServerDouble()
    private val edge = EdgeController(OkHttpClient()).also {
        it.ecsApiRoot = ecs.apiRoot
        it.eecId = "eec-1"
        it.background = { task -> task.run() }
    }
    private val clients = EdgeApplicationClients(edge)
    private val profile = """{"acId": "com.example.player", "acType": "media"}"""
    private val notificationDetails = mockk<Messenger>()

    @After
    fun stopDoubles() {
        ecs.close()
        ees.close()
    }

    private fun subscribe(owner: Int = 1): String = (clients.subscribe(
        owner, notificationDetails, ServicesSubscriptionRequest(profile, "credentials", null, listOf(EecServices.EAS_DISCOVERY))
    ) as EdgeAcOutcome.Success).value.subscriptionId

    private fun unsubscribe(id: String?, owner: Int = 1, credentials: String? = "credentials") = clients.unsubscribe(owner, id, credentials)
    private fun cause(outcome: EdgeAcOutcome<*>) = (outcome as EdgeAcOutcome.Failure).cause

    // step 3 of clause 8.14.2.5.5: upon successful authorization the EEC ends the subscription and sends the successful response
    @Test
    fun case_81b5b6e028a0_theUnsubscribeEndsTheSubscription() {
        val id = subscribe()
        assertTrue(unsubscribe(id) is EdgeAcOutcome.Success<*>)
        assertNull(clients.subscriptionOf(1, id))
        assertEquals(0, clients.subscriptionCount())
    }

    @Test
    fun case_81b5b6e028a0_theOtherSubscriptionsStay() {
        val id = subscribe()
        val other = subscribe()
        val ofAnotherClient = subscribe(2)
        unsubscribe(id)
        assertNotNull(clients.subscriptionOf(1, other))
        assertNotNull(clients.subscriptionOf(2, ofAnotherClient))
    }

    // the AC is not notified of a subscription that has ended: the services of it are not executed and no server is asked
    @Test
    fun case_81b5b6e028a0_aSubscriptionThatHasEndedIsNotExecuted() {
        val id = subscribe()
        unsubscribe(id)
        assertNull(clients.execute(id))
        assertEquals(0, ecs.requests.size)
        assertEquals(0, ees.requests.size)
    }

    @Test
    fun case_81b5b6e028a0_aSubscriptionThatHasEndedCannotBeUpdatedOrUnsubscribedAgain() {
        val id = subscribe()
        unsubscribe(id)
        assertTrue(cause(unsubscribe(id)).contains("does not exist"))
        val update = clients.updateSubscription(1, null, ServicesSubscriptionUpdateRequest(id, "credentials", null, null, null))
        assertTrue(cause(update).contains("does not exist"))
    }

    // step 2: the EEC checks the security credentials and validates the request; table 8.14.3.18-1 has the cause of the failure response
    @Test
    fun case_81b5b6e028a0_anUnsubscribeThatIsNotValidFailsWithTheCauseAndEndsNothing() {
        val id = subscribe()
        assertTrue(cause(unsubscribe(id, credentials = null)).contains("security credentials"))
        assertTrue(cause(unsubscribe(id, credentials = " ")).contains("security credentials"))
        assertTrue(cause(unsubscribe(null)).contains("subscription ID"))
        assertTrue(cause(unsubscribe(" ")).contains("subscription ID"))
        assertTrue(cause(unsubscribe("none")).contains("does not exist"))
        assertTrue(cause(unsubscribe(id, owner = 2)).contains("does not exist"))
        assertNotNull(clients.subscriptionOf(1, id))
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
        handler.initialize(Properties().apply {
            setProperty("defaultServiceAccessInformationTimerInterval", "3600")
            setProperty("edgeConfigurationServer", ecs.apiRoot)
        })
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

    // no server is configured to answer, so the services of the subscription find nothing and there is no notification to wait for
    private fun subscribeByMessage(): String {
        send(
            EdgeApplicationClientMessageTypes.SERVICES_SUBSCRIBE,
            Keys.AC_PROFILE to profile, Keys.SECURITY_CREDENTIALS to "credentials", Keys.REQUESTED_EEC_SERVICES to listOf(EecServices.EAS_DISCOVERY)
        )
        verify(timeout = 10000, exactly = 1) { outgoing.sendMessage(EdgeApplicationClientMessageTypes.SERVICES_SUBSCRIBE_REPLY, any(), replyTo) }
        return recorder.values[Keys.SUBSCRIPTION_ID] as String
    }

    @Test
    fun case_81b5b6e028a0_theUnsubscribeMessageIsAnsweredAndEndsTheSubscription() {
        val id = subscribeByMessage()
        send(EdgeApplicationClientMessageTypes.SERVICES_UNSUBSCRIBE, Keys.SUBSCRIPTION_ID to id, Keys.SECURITY_CREDENTIALS to "credentials")
        verify(timeout = 10000, exactly = 1) { outgoing.sendMessage(EdgeApplicationClientMessageTypes.SERVICES_UNSUBSCRIBE_REPLY, any(), replyTo) }
        assertEquals(true, recorder.values[SessionHandlerBundleKeys.SUCCEEDED])
        assertNull(recorder.values[Keys.CAUSE])
        // the subscription has ended: the same message again fails
        send(EdgeApplicationClientMessageTypes.SERVICES_UNSUBSCRIBE, Keys.SUBSCRIPTION_ID to id, Keys.SECURITY_CREDENTIALS to "credentials")
        verify(timeout = 10000, exactly = 2) { outgoing.sendMessage(EdgeApplicationClientMessageTypes.SERVICES_UNSUBSCRIBE_REPLY, any(), replyTo) }
        assertEquals(false, recorder.values[SessionHandlerBundleKeys.SUCCEEDED])
        assertTrue((recorder.values[Keys.CAUSE] as String).contains("does not exist"))
    }

    @Test
    fun case_81b5b6e028a0_theUnsubscribeMessageThatFailsIsAnsweredWithTheCause() {
        val id = subscribeByMessage()
        send(EdgeApplicationClientMessageTypes.SERVICES_UNSUBSCRIBE, Keys.SUBSCRIPTION_ID to id)
        verify(timeout = 10000, exactly = 1) { outgoing.sendMessage(EdgeApplicationClientMessageTypes.SERVICES_UNSUBSCRIBE_REPLY, any(), replyTo) }
        assertEquals(false, recorder.values[SessionHandlerBundleKeys.SUCCEEDED])
        assertTrue((recorder.values[Keys.CAUSE] as String).contains("security credentials"))
    }
}
