package com.fivegmag.a5gmsmediasessionhandler

import android.os.Handler
import android.os.Messenger
import com.fivegmag.a5gmscommonlibrary.helpers.EdgeApplicationClientBundleKeys as Keys
import com.fivegmag.a5gmscommonlibrary.helpers.EdgeApplicationClientMessageTypes
import com.fivegmag.a5gmscommonlibrary.helpers.EecServices
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerBundleKeys
import com.fivegmag.a5gmscommonlibrary.models.EcsConfigurationInformation
import com.fivegmag.a5gmsmediasessionhandler.controller.AcRegistrationRequest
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
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Properties

/**
 * The AC registration of the EDGE-5 API of the EEC in the Media Session Handler (Eeec_ACRegistration_Request, clauses 8.14.4.2.1, 8.14.2.2.2 and
 * 8.14.3.2 to 8.14.3.3 of TS 23.558; case 81b5b6e028a0 of ProjectTrackers issue 249): the EEC checks the security credentials of the AC and validates
 * the request, registers the information that the request carries and answers with the registration ID and the list of EEC services that the AC is
 * authorized for, or with the cause of the failure.
 */
class EdgeAcRegistrationUnitTest {
    private val clients = EdgeApplicationClients(EdgeController())
    private val profile = """{"acId": "com.example.player", "acType": "media"}"""

    private fun request(
        acProfile: String? = profile,
        credentials: String? = "credentials",
        easCharacteristics: String? = null,
        services: List<String>? = null,
        ecs: List<EcsConfigurationInformation>? = null
    ) = AcRegistrationRequest(acProfile, credentials, easCharacteristics, services, ecs)

    private fun success(outcome: EdgeAcOutcome<*>) = (outcome as EdgeAcOutcome.Success).value
    private fun cause(outcome: EdgeAcOutcome<*>) = (outcome as EdgeAcOutcome.Failure).cause

    @Test
    fun case_81b5b6e028a0_aRegistrationIsAnsweredWithItsIdentifierAndTheServicesTheAcIsAuthorizedFor() {
        val answer = success(clients.register(1, request())) as com.fivegmag.a5gmsmediasessionhandler.controller.AcRegistrationResponse
        assertTrue(answer.registrationId.isNotBlank())
        assertEquals(listOf(EecServices.EAS_DISCOVERY, EecServices.EAS_DYNAMIC_INFORMATION), answer.allowedServices)
        assertNull(answer.expirationTime)
    }

    @Test
    fun case_81b5b6e028a0_theEecRegistersTheInformationThatTheRequestCarries() {
        val ecs = listOf(EcsConfigurationInformation("https://ecs.example", "ecsp-1"))
        val easCharacteristics = """[{"easId": "5gms-as"}]"""
        val answer = success(clients.register(1, request(easCharacteristics = easCharacteristics, services = listOf(EecServices.EAS_DISCOVERY), ecs = ecs)))
        val registration = clients.registrationOf(1, (answer as com.fivegmag.a5gmsmediasessionhandler.controller.AcRegistrationResponse).registrationId)!!
        assertEquals("com.example.player", registration.acProfile.get("acId").asString)
        assertEquals("5gms-as", registration.easCharacteristics!!.get(0).asJsonObject.get("easId").asString)
        assertEquals(listOf(EecServices.EAS_DISCOVERY), registration.requestedServices)
        assertEquals(ecs, registration.ecsInformation)
    }

    @Test
    fun case_81b5b6e028a0_everyRegistrationGetsAnIdentifierOfItsOwn() {
        val first = success(clients.register(1, request())) as com.fivegmag.a5gmsmediasessionhandler.controller.AcRegistrationResponse
        val second = success(clients.register(1, request())) as com.fivegmag.a5gmsmediasessionhandler.controller.AcRegistrationResponse
        assertNotEquals(first.registrationId, second.registrationId)
    }

    // the registration is the one of the client that made it: another client does not find it
    @Test
    fun case_81b5b6e028a0_aRegistrationBelongsToTheClientThatMadeIt() {
        val answer = success(clients.register(1, request())) as com.fivegmag.a5gmsmediasessionhandler.controller.AcRegistrationResponse
        assertNotNull(clients.registrationOf(1, answer.registrationId))
        assertNull(clients.registrationOf(2, answer.registrationId))
    }

    // step 2 of clause 8.14.2.2.2: the EEC checks the security credentials of the AC, which the request has to carry (table 8.14.3.2-1: mandatory)
    @Test
    fun case_81b5b6e028a0_aRequestWithoutSecurityCredentialsFails() {
        assertTrue(cause(clients.register(1, request(credentials = null))).contains("security credentials"))
        assertTrue(cause(clients.register(1, request(credentials = " "))).contains("security credentials"))
        assertNull(clients.registrationOf(1, ""))
    }

    // table 8.14.3.2-1: the AC profile is mandatory and the profile of TS 24.558 has to have the identity of the AC
    @Test
    fun case_81b5b6e028a0_aRequestWithoutAnAcProfileWithAnAcIdFails() {
        assertTrue(cause(clients.register(1, request(acProfile = null))).contains("AC profile"))
        assertTrue(cause(clients.register(1, request(acProfile = "not json"))).contains("AC profile"))
        assertTrue(cause(clients.register(1, request(acProfile = """{"acType": "media"}"""))).contains("AC profile"))
        assertTrue(cause(clients.register(1, request(acProfile = """["acId"]"""))).contains("AC profile"))
    }

    @Test
    fun case_81b5b6e028a0_easCharacteristicsThatAreNotAListOfObjectsFail() {
        assertTrue(cause(clients.register(1, request(easCharacteristics = """{"easId": "x"}"""))).contains("EAS characteristics"))
        assertTrue(cause(clients.register(1, request(easCharacteristics = "[]"))).contains("EAS characteristics"))
        assertTrue(cause(clients.register(1, request(easCharacteristics = "[1]"))).contains("EAS characteristics"))
    }

    @Test
    fun case_81b5b6e028a0_anEecServiceThatDoesNotExistFails() {
        assertTrue(cause(clients.register(1, request(services = listOf("EAS_DISCOVERY", "TELEPORT")))).contains("TELEPORT"))
    }

    // table 8.3.2.1-1: the ECS address of the ECS configuration information is mandatory
    @Test
    fun case_81b5b6e028a0_anEcsAddressThatIsBlankFails() {
        assertTrue(cause(clients.register(1, request(ecs = listOf(EcsConfigurationInformation(" "))))).contains("ECS address"))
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
        handler.IncomingHandler().handleMessage(edgeMessage(EdgeApplicationClientMessageTypes.AC_REGISTRATION_REQUEST, replyTo, *entries))
    }

    private fun replied() = verify(exactly = 1) { outgoing.sendMessage(EdgeApplicationClientMessageTypes.AC_REGISTRATION_REQUEST_REPLY, any(), replyTo) }

    @Test
    fun case_81b5b6e028a0_theRegistrationMessageIsAnsweredWithTheRegistrationIdAndTheAllowedServices() {
        send(Keys.AC_PROFILE to profile, Keys.SECURITY_CREDENTIALS to "credentials", Keys.REQUESTED_EEC_SERVICES to listOf(EecServices.EAS_DISCOVERY))
        replied()
        assertEquals(true, recorder.values[SessionHandlerBundleKeys.SUCCEEDED])
        assertTrue((recorder.values[Keys.REGISTRATION_ID] as String).isNotBlank())
        assertEquals(arrayListOf(EecServices.EAS_DISCOVERY, EecServices.EAS_DYNAMIC_INFORMATION), recorder.values[Keys.ALLOWED_EEC_SERVICES])
        assertNull(recorder.values[Keys.CAUSE])
    }

    @Test
    fun case_81b5b6e028a0_theRegistrationMessageThatFailsIsAnsweredWithTheCause() {
        send(Keys.AC_PROFILE to profile)
        replied()
        assertEquals(false, recorder.values[SessionHandlerBundleKeys.SUCCEEDED])
        assertTrue((recorder.values[Keys.CAUSE] as String).contains("security credentials"))
        assertNull(recorder.values[Keys.REGISTRATION_ID])
    }

    @Test
    fun case_81b5b6e028a0_theEcsInformationOfTheMessageIsRegistered() {
        val ecs = listOf(EcsConfigurationInformation("ecs.example", "ecsp-1"))
        send(Keys.AC_PROFILE to profile, Keys.SECURITY_CREDENTIALS to "credentials", Keys.ECS_INFORMATION to ecs)
        replied()
        assertEquals(true, recorder.values[SessionHandlerBundleKeys.SUCCEEDED])
    }
}
