package com.fivegmag.a5gmsmediasessionhandler

import android.os.Handler
import android.os.Messenger
import com.fivegmag.a5gmscommonlibrary.helpers.EdgeApplicationClientBundleKeys as Keys
import com.fivegmag.a5gmscommonlibrary.helpers.EdgeApplicationClientMessageTypes
import com.fivegmag.a5gmscommonlibrary.helpers.EecServices
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerBundleKeys
import com.fivegmag.a5gmscommonlibrary.models.EcsConfigurationInformation
import com.fivegmag.a5gmsmediasessionhandler.controller.AcRegistrationRequest
import com.fivegmag.a5gmsmediasessionhandler.controller.AcRegistrationResponse
import com.fivegmag.a5gmsmediasessionhandler.controller.AcRegistrationUpdateRequest
import com.fivegmag.a5gmsmediasessionhandler.controller.AcRegistrationUpdateResponse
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Properties

/**
 * The AC registration update of the EDGE-5 API of the EEC in the Media Session Handler (Eeec_ACRegistration_Update, clauses 8.14.4.2.2, 8.14.2.2.3,
 * 8.14.3.4 and 8.14.3.5 of TS 23.558; case 81b5b6e028a0 of ProjectTrackers issue 249): the AC names its registration by the registration ID,
 * the EEC checks the security credentials and validates the request, and the information that the request carries replaces what the EEC
 * registered; the answer is the list of EEC services that the AC is authorized for, or the cause of the failure.
 */
class EdgeAcRegistrationUpdateUnitTest {
    private val clients = EdgeApplicationClients(EdgeController())
    private val profile = """{"acId": "com.example.player", "acType": "media"}"""
    private val ecs = listOf(EcsConfigurationInformation("https://ecs.example", "ecsp-1"))
    private val registrationId = (clients.register(
        1, AcRegistrationRequest(profile, "credentials", """[{"easId": "5gms-as"}]""", listOf(EecServices.EAS_DISCOVERY), ecs)
    ) as EdgeAcOutcome.Success).value.registrationId

    private fun update(
        id: String? = registrationId,
        credentials: String? = "credentials",
        acProfile: String? = null,
        easCharacteristics: String? = null,
        services: List<String>? = null,
        ecsInformation: List<EcsConfigurationInformation>? = null,
        owner: Int = 1
    ) = clients.update(owner, AcRegistrationUpdateRequest(id, credentials, acProfile, easCharacteristics, services, ecsInformation))

    private fun cause(outcome: EdgeAcOutcome<*>) = (outcome as EdgeAcOutcome.Failure).cause

    @Test
    fun case_81b5b6e028a0_anUpdateIsAnsweredWithTheServicesTheAcIsAuthorizedFor() {
        val answer = (update(acProfile = """{"acId": "com.example.player", "acType": "game"}""") as EdgeAcOutcome.Success<AcRegistrationUpdateResponse>).value
        assertEquals(listOf(EecServices.EAS_DISCOVERY, EecServices.EAS_DYNAMIC_INFORMATION), answer.allowedServices)
        assertNull(answer.expirationTime)
    }

    @Test
    fun case_81b5b6e028a0_theInformationOfTheUpdateReplacesWhatWasRegistered() {
        val newEcs = listOf(EcsConfigurationInformation("ecs2.example"))
        update(
            acProfile = """{"acId": "com.example.player", "acType": "game"}""", easCharacteristics = """[{"easId": "other"}]""",
            services = listOf(EecServices.ACR), ecsInformation = newEcs
        )
        val registration = clients.registrationOf(1, registrationId)!!
        assertEquals("game", registration.acProfile.get("acType").asString)
        assertEquals("other", registration.easCharacteristics!!.get(0).asJsonObject.get("easId").asString)
        assertEquals(listOf(EecServices.ACR), registration.requestedServices)
        assertEquals(newEcs, registration.ecsInformation)
        assertEquals(registrationId, registration.id)
    }

    // the request may include the information elements that change: what it does not carry stays as it was
    @Test
    fun case_81b5b6e028a0_whatTheUpdateDoesNotCarryStaysAsItWas() {
        update(acProfile = """{"acId": "com.example.player", "acType": "game"}""")
        val registration = clients.registrationOf(1, registrationId)!!
        assertEquals("5gms-as", registration.easCharacteristics!!.get(0).asJsonObject.get("easId").asString)
        assertEquals(listOf(EecServices.EAS_DISCOVERY), registration.requestedServices)
        assertEquals(ecs, registration.ecsInformation)
    }

    // table 8.14.3.4-1: the registration ID and the security credentials are mandatory
    @Test
    fun case_81b5b6e028a0_anUpdateWithoutRegistrationIdOrCredentialsFails() {
        assertTrue(cause(update(id = null)).contains("registration ID"))
        assertTrue(cause(update(credentials = null)).contains("security credentials"))
    }

    // the registration that the EEC does not know, or that another client made, cannot be updated
    @Test
    fun case_81b5b6e028a0_aRegistrationThatTheClientDidNotMakeCannotBeUpdated() {
        assertTrue(cause(update(id = "unknown")).contains("unknown"))
        assertTrue(cause(update(owner = 2, acProfile = """{"acId": "intruder"}""")).contains(registrationId))
        assertEquals("com.example.player", clients.registrationOf(1, registrationId)!!.acProfile.get("acId").asString)
    }

    // the update is validated as a whole: a bad element leaves the registration as it was
    @Test
    fun case_81b5b6e028a0_anUpdateThatIsNotValidChangesNothing() {
        assertTrue(cause(update(acProfile = """{"acType": "game"}""", easCharacteristics = """[{"easId": "other"}]""")).contains("AC profile"))
        assertTrue(cause(update(easCharacteristics = "[]")).contains("EAS characteristics"))
        assertTrue(cause(update(services = listOf("TELEPORT"))).contains("TELEPORT"))
        assertTrue(cause(update(ecsInformation = listOf(EcsConfigurationInformation("")))).contains("ECS address"))
        val registration = clients.registrationOf(1, registrationId)!!
        assertEquals("media", registration.acProfile.get("acType").asString)
        assertEquals("5gms-as", registration.easCharacteristics!!.get(0).asJsonObject.get("easId").asString)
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

    @Test
    fun case_81b5b6e028a0_theUpdateMessageIsAnsweredWithTheAllowedServices() {
        // the registration is made through the Messenger as well, so that the identifier is the one that the Media Session Handler gave
        send(EdgeApplicationClientMessageTypes.AC_REGISTRATION_REQUEST, Keys.AC_PROFILE to profile, Keys.SECURITY_CREDENTIALS to "credentials")
        val id = recorder.values[Keys.REGISTRATION_ID] as String
        send(EdgeApplicationClientMessageTypes.AC_REGISTRATION_UPDATE, Keys.REGISTRATION_ID to id, Keys.SECURITY_CREDENTIALS to "credentials", Keys.AC_PROFILE to profile)
        verify(exactly = 1) { outgoing.sendMessage(EdgeApplicationClientMessageTypes.AC_REGISTRATION_UPDATE_REPLY, any(), replyTo) }
        assertEquals(true, recorder.values[SessionHandlerBundleKeys.SUCCEEDED])
        assertEquals(arrayListOf(EecServices.EAS_DISCOVERY, EecServices.EAS_DYNAMIC_INFORMATION), recorder.values[Keys.ALLOWED_EEC_SERVICES])
        assertNull(recorder.values[Keys.CAUSE])
    }

    @Test
    fun case_81b5b6e028a0_theUpdateMessageThatFailsIsAnsweredWithTheCause() {
        send(EdgeApplicationClientMessageTypes.AC_REGISTRATION_UPDATE, Keys.REGISTRATION_ID to "unknown", Keys.SECURITY_CREDENTIALS to "credentials")
        verify(exactly = 1) { outgoing.sendMessage(EdgeApplicationClientMessageTypes.AC_REGISTRATION_UPDATE_REPLY, any(), replyTo) }
        assertEquals(false, recorder.values[SessionHandlerBundleKeys.SUCCEEDED])
        assertTrue((recorder.values[Keys.CAUSE] as String).contains("unknown"))
    }
}
