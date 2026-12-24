package com.fivegmag.a5gmsmediasessionhandler

import com.fivegmag.a5gmscommonlibrary.models.StreamingAccess
import com.fivegmag.a5gmsmediasessionhandler.controller.MbmsClients
import com.fivegmag.a5gmsmediasessionhandler.controller.MbmsController
import com.fivegmag.a5gmsmediasessionhandler.controller.MbmsStreamingClient
import com.fivegmag.a5gmsmediasessionhandler.controller.NoMbmsClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Test

/**
 * The Media Session Handler invokes the MBMS Client for a 5GMS service that is also distributed via eMBMS (clause 4.6.2.5 of TS 26.501: when the
 * Service Access Information has the information and the UE is MBMS-capable, the 5GMSd Client invokes the MBMS Client; clause 4.13 of TS 26.512:
 * through MBMS-API-C with the procedures of TS 26.347, clause 6.3; cases 44b7f7e7d09f, 08f88f9ddb0d, 1efa911c61de and bd4fef9cd30e of
 * ProjectTrackers issue 96 and 101).
 */
class MbmsControllerUnitTest {
    private val mbms = FakeMbmsClient()
    private val controller = MbmsController().also { it.client = { mbms } }
    private val locator = "https://bmsc.example/usd.xml"

    private fun access(announcement: String? = locator) =
        StreamingAccess(arrayListOf(), announcement)

    @Test
    fun theMbmsClientIsRegisteredGivenTheAnnouncementAndTheServiceStarted() {
        controller.update(1, access())
        assertEquals(listOf("registerStreamingApp", "addSA", "getStreamingServices", "startStreamingService"), mbms.names())
        assertEquals("addSA($locator, null)", mbms.calls[1])
        assertEquals("startStreamingService(svc-1)", mbms.calls[3])
        assertEquals("registerStreamingApp", mbms.calls[0].substringBefore('(')) // no service classes: the announcement brings the services
        assertEquals(true, mbms.calls[0].endsWith(", [])"))
    }

    @Test
    fun withoutAnAnnouncementTheMbmsClientIsNotInvoked() {
        controller.update(1, access(null))
        controller.update(1, null)
        controller.update(1, access("  "))
        assertEquals(emptyList<String>(), mbms.calls)
    }

    @Test
    fun aUeThatIsNotMbmsCapableIsServedOverM4dAlone() {
        mbms.registerSucceeds = false
        controller.update(1, access())
        assertEquals(listOf("registerStreamingApp"), mbms.names())
        controller.resetClientSession(1)
        assertEquals(listOf("registerStreamingApp"), mbms.names())
    }

    @Test
    fun theDefaultMbmsClientIsNotAvailable() {
        assertSame(NoMbmsClient, MbmsClients.current)
        var accepted: Boolean? = null
        NoMbmsClient.registerStreamingApp("a", emptyList(), object : MbmsStreamingClient.Callback {
            override fun registerStreamingResponse(success: Boolean, message: String) { accepted = success }
            override fun addSAResponse(success: Boolean, message: String) {}
            override fun streamingServiceListUpdate() {}
            override fun serviceStarted(serviceId: String) {}
            override fun streamingServiceError(serviceId: String, message: String) {}
        })
        assertEquals(false, accepted)
    }

    @Test
    fun anAnnouncementThatTheMbmsClientCannotParseLeavesNoRegistration() {
        mbms.saValid = false
        controller.update(1, access())
        assertEquals(listOf("registerStreamingApp", "addSA", "deregisterStreamingApp"), mbms.names())
    }

    @Test
    fun anAnnouncementWithoutAServiceLeavesNoRegistration() {
        mbms.services = emptyList()
        controller.update(1, access())
        assertEquals(listOf("registerStreamingApp", "addSA", "getStreamingServices", "deregisterStreamingApp"), mbms.names())
    }

    @Test
    fun ofSeveralServicesTheFirstIsStarted() {
        mbms.services = listOf(
            MbmsStreamingClient.StreamingServiceInfo("svc-a", "c", emptyList()),
            MbmsStreamingClient.StreamingServiceInfo("svc-b", "c", emptyList())
        )
        controller.update(1, access())
        assertEquals("startStreamingService(svc-a)", mbms.calls.last())
    }

    // ---- the end of the session: the service is stopped and the application deregistered (clauses 6.3.3.9 and 6.3.3.10)

    @Test
    fun theEndOfTheSessionStopsTheServiceAndDeregisters() {
        controller.update(1, access())
        controller.resetClientSession(1)
        assertEquals(listOf("registerStreamingApp", "addSA", "getStreamingServices", "startStreamingService", "stopStreamingService", "deregisterStreamingApp"), mbms.names())
        assertEquals("stopStreamingService(svc-1)", mbms.calls[4])
        val count = mbms.calls.size
        controller.resetClientSession(1)
        assertEquals(count, mbms.calls.size)
    }

    // ---- dynamic provisioning (clause 5.10.6 of TS 26.501): the service is invoked, replaced or destroyed as the announcement comes and goes

    @Test
    fun anAnnouncementThatArrivesLaterStartsTheService() {
        controller.update(1, access(null))
        assertEquals(emptyList<String>(), mbms.calls)
        controller.update(1, access())
        assertEquals("startStreamingService(svc-1)", mbms.calls.last())
    }

    @Test
    fun anAnnouncementThatIsWithdrawnStopsTheService() {
        controller.update(1, access())
        controller.update(1, access(null))
        assertEquals(listOf("stopStreamingService", "deregisterStreamingApp"), mbms.names().takeLast(2))
    }

    @Test
    fun anAnnouncementThatChangesIsGivenToTheMbmsClientAgain() {
        controller.update(1, access())
        controller.update(1, access("https://bmsc.example/usd2.xml"))
        assertEquals(listOf("stopStreamingService", "deregisterStreamingApp", "registerStreamingApp", "addSA", "getStreamingServices", "startStreamingService"), mbms.names().drop(4))
        assertEquals("addSA(https://bmsc.example/usd2.xml, null)", mbms.calls.last { it.startsWith("addSA") })
    }

    @Test
    fun anUnchangedAnnouncementIsNotGivenAgain() {
        controller.update(1, access())
        val count = mbms.calls.size
        controller.update(1, access())
        assertEquals(count, mbms.calls.size)
    }

    @Test
    fun everyRegistrationHasAnIdentifierOfItsOwn() {
        controller.update(1, access())
        controller.resetClientSession(1)
        controller.update(1, access())
        val ids = mbms.calls.filter { it.startsWith("registerStreamingApp") }.map { it.substringAfter('(').substringBefore(',') }
        assertEquals(2, ids.size)
        assertNotEquals(ids[0], ids[1])
    }

    // ---- one media delivery session at a time uses the MBMS Client

    @Test
    fun aSecondSessionWhileOneUsesTheMbmsClientIsServedOverM4d() {
        controller.update(1, access())
        val count = mbms.calls.size
        controller.update(2, access())
        assertEquals(count, mbms.calls.size)
        controller.resetClientSession(2)
        assertEquals(count, mbms.calls.size)
        controller.resetClientSession(1)
        assertEquals("deregisterStreamingApp", mbms.calls.last())
    }
}
