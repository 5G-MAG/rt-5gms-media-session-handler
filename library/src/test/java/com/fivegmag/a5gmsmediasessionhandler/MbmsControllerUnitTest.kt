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

    // ---- the metrics collection of the MBMS Client (clause 5.10.4 of TS 26.501 steps 8, 13 and 16; clause 6.3.3.14 of TS 26.347)

    @Test
    fun case_47f71e928883_theMbmsClientIsConfiguredForMetricsWhenTheServiceIsActive() {
        controller.update(1, access())
        controller.metrics(1, listOf("BufferLevel", "HttpList"), null)
        assertEquals(listOf("startStreamingService(svc-1)", "metricsCollection(true, [BufferLevel, HttpList])"), mbms.calls.takeLast(2))
    }

    @Test
    fun case_47f71e928883_metricsGivenBeforeTheServiceIsActiveAreSentWhenItStarts() {
        mbms.startsAtOnce = false
        controller.update(1, access())
        controller.metrics(1, listOf("BufferLevel"), null)
        assertEquals(emptyList<String>(), mbms.names().filter { it == "metricsCollection" })
        mbms.completeStart()
        assertEquals("metricsCollection(true, [BufferLevel])", mbms.calls.last())
    }

    @Test
    fun case_47f71e928883_metricsGivenBeforeTheMbmsClientIsInvokedAreSentWhenItStarts() {
        controller.metrics(1, listOf("BufferLevel"), null)
        assertEquals(emptyList<String>(), mbms.calls)
        controller.update(1, access())
        assertEquals("metricsCollection(true, [BufferLevel])", mbms.calls.last())
    }

    @Test
    fun case_47f71e928883_withoutMetricsTheMbmsClientIsNotConfigured() {
        controller.update(1, access())
        controller.metrics(1, emptyList(), null)
        assertEquals(listOf("registerStreamingApp", "addSA", "getStreamingServices", "startStreamingService"), mbms.names())
    }

    @Test
    fun case_47f71e928883_aChangedConfigurationIsGivenToTheMbmsClientAgain() {
        controller.update(1, access())
        controller.metrics(1, listOf("BufferLevel"), null)
        val count = mbms.calls.size
        controller.metrics(1, listOf("BufferLevel"), null)
        assertEquals(count, mbms.calls.size)
        controller.metrics(1, listOf("BufferLevel", "HttpList"), null)
        assertEquals("metricsCollection(true, [BufferLevel, HttpList])", mbms.calls.last())
        controller.metrics(1, emptyList(), null)
        assertEquals("metricsCollection(false, [])", mbms.calls.last())
    }

    @Test
    fun case_47f71e928883_theEndOfTheSessionStopsMetricsCollectionBeforeTheService() {
        controller.update(1, access())
        controller.metrics(1, listOf("BufferLevel"), null)
        controller.resetClientSession(1)
        assertEquals(
            listOf("metricsCollection(true, [BufferLevel])", "metricsCollection(false, [])", "stopStreamingService(svc-1)", "deregisterStreamingApp"),
            mbms.calls.takeLast(4)
        )
    }

    @Test
    fun case_47f71e928883_aSessionOfAnotherClientDoesNotConfigureTheMbmsClient() {
        controller.update(1, access())
        val count = mbms.calls.size
        controller.metrics(2, listOf("BufferLevel"), null)
        assertEquals(count, mbms.calls.size)
    }

    // ---- the MBMS Client provides its metrics reports through the endpoint that it answers with (clause 6.3.3.14.4)

    private val received = ArrayList<Pair<Int, String>>()

    private fun withReports(vararg bodies: String?): ArrayList<String> {
        val fetched = ArrayList<String>()
        val queue = ArrayDeque(bodies.toList())
        controller.reportFetcher = { url -> fetched.add(url); queue.removeFirstOrNull() }
        controller.onReport = { clientId, report -> received.add(clientId to report) }
        return fetched
    }

    @Test
    fun case_ce4d48d47fe0_theMediaSessionHandlerRetrievesTheReportFromTheEndpointOfTheMbmsClient() {
        val fetched = withReports("<report>1</report>", "<report>2</report>")
        controller.update(1, access())
        controller.metrics(1, listOf("BufferLevel"), null)
        controller.retrieveReport(1)
        controller.retrieveReport(1)
        assertEquals(listOf("http://127.0.0.1:1/mbms-metrics", "http://127.0.0.1:1/mbms-metrics"), fetched)
        assertEquals(listOf(1 to "<report>1</report>", 1 to "<report>2</report>"), received)
    }

    @Test
    fun case_ce4d48d47fe0_anEmptyReportMeansThatNoMetricsWereCollected() {
        withReports("", "  \n", null)
        controller.update(1, access())
        controller.metrics(1, listOf("BufferLevel"), null)
        repeat(3) { controller.retrieveReport(1) }
        assertEquals(emptyList<Pair<Int, String>>(), received)
    }

    @Test
    fun case_ce4d48d47fe0_withoutAnEndpointNothingIsRetrieved() {
        mbms.metricsEndpoint = null
        val fetched = withReports("<report/>")
        controller.update(1, access())
        controller.metrics(1, listOf("BufferLevel"), null)
        controller.retrieveReport(1)
        assertEquals(emptyList<String>(), fetched)
    }

    @Test
    fun case_ce4d48d47fe0_afterMetricsCollectionStoppedNothingIsRetrievedAnymore() {
        val fetched = withReports("<report/>", "<report/>")
        controller.update(1, access())
        controller.retrieveReport(1)
        assertEquals(emptyList<String>(), fetched)
        controller.metrics(1, listOf("BufferLevel"), null)
        controller.metrics(1, emptyList(), null)
        val afterStop = fetched.size
        controller.retrieveReport(1)
        assertEquals(afterStop, fetched.size)
    }

    @Test
    fun case_ce4d48d47fe0_theLastReportIsRetrievedBeforeMetricsCollectionStops() {
        val order = ArrayList<String>()
        controller.reportFetcher = { order.add("fetch"); "<last/>" }
        controller.onReport = { _, report -> order.add("report $report") }
        controller.update(1, access())
        controller.metrics(1, listOf("BufferLevel"), null)
        val before = mbms.calls.size
        controller.resetClientSession(1)
        assertEquals(listOf("fetch", "report <last/>"), order)
        assertEquals("metricsCollection(false, [])", mbms.calls[before])
    }

    @Test
    fun case_ce4d48d47fe0_theReportsAreRetrievedAtTheReportingIntervalOfTheConfiguration() {
        val twice = java.util.concurrent.CountDownLatch(2)
        controller.reportFetcher = { twice.countDown(); "" }
        controller.update(1, access())
        controller.metrics(1, listOf("BufferLevel"), 1L)
        assertEquals(true, twice.await(5, java.util.concurrent.TimeUnit.SECONDS))
        controller.resetClientSession(1)
    }
}
