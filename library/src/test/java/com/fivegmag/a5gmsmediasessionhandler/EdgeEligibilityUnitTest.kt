package com.fivegmag.a5gmsmediasessionhandler

import com.fivegmag.a5gmscommonlibrary.models.ApplicationFlowDescription
import com.fivegmag.a5gmscommonlibrary.models.EdgeProcessingEligibilityCriteria
import com.fivegmag.a5gmscommonlibrary.models.IpAddr
import com.fivegmag.a5gmscommonlibrary.models.IpPacketFilterSet
import com.fivegmag.a5gmscommonlibrary.models.LocationArea5G
import com.fivegmag.a5gmscommonlibrary.models.NetworkAreaInfo
import com.fivegmag.a5gmscommonlibrary.models.PlmnId
import com.fivegmag.a5gmscommonlibrary.models.Tai
import com.fivegmag.a5gmscommonlibrary.models.TimeWindow
import com.fivegmag.a5gmsmediasessionhandler.controller.EdgeEligibility
import com.fivegmag.a5gmsmediasessionhandler.controller.FlowEndpoints
import com.fivegmag.a5gmsmediasessionhandler.controller.UeCell
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.OffsetDateTime

/**
 * Whether a media streaming session is eligible for requesting edge resources, from the eligibility criteria of the Client Edge Resources
 * Configuration (table 7.3.3.10-1 of TS 26.510; clause 4.5.2 of TS 26.501, the Media Session Handler determines it from the Service Access
 * Information; case f2178a6ba04f of ProjectTrackers issue 249).
 */
class EdgeEligibilityUnitTest {
    private val url = "https://media.example:8443/live/manifest.mpd"
    private val now = OffsetDateTime.parse("2026-12-24T12:00:00Z")
    private val cell = UeCell("262", "01", 0x1234, 0xABCDEF012, null)
    private val flows = object : FlowEndpoints {
        override fun ueIpv4Address(): String? = "10.0.0.2"
        override fun resolve(domainName: String): List<String> = if (domainName == "media.example") listOf("192.0.2.10", "192.0.2.11") else emptyList()
    }

    private fun criteria(
        flowsOf: List<ApplicationFlowDescription> = emptyList(),
        locations: List<LocationArea5G> = emptyList(),
        windows: List<TimeWindow> = emptyList(),
        appRequest: Boolean = false
    ) = EdgeProcessingEligibilityCriteria(ArrayList(flowsOf), ArrayList(locations), ArrayList(windows), appRequest)

    private fun eligible(
        c: EdgeProcessingEligibilityCriteria?,
        cellOfUe: UeCell? = cell,
        applicationRequested: Boolean = false,
        at: OffsetDateTime = now
    ) = EdgeEligibility.isEligible(c, url, flows, at, cellOfUe, null, null, applicationRequested)

    private fun domain(name: String) = ApplicationFlowDescription("DOMAIN_NAME", domainName = name)
    private fun destination(address: String, port: Int? = null) =
        ApplicationFlowDescription("5_TUPLE", IpPacketFilterSet("DOWNLINK", destinationAddress = IpAddr(address), destinationPort = port))

    @Test
    fun withoutCriteriaTheSessionIsEligible() {
        assertTrue(eligible(null))
    }

    @Test
    fun emptySetsMeanAnyFlowAnyLocationAndAnyTime() {
        assertTrue(eligible(criteria(), cellOfUe = null))
    }

    @Test
    fun aDomainNameMatchesTheHostOfTheMediaEntryPoint() {
        assertTrue(eligible(criteria(flowsOf = listOf(domain("media.example")))))
        assertTrue(eligible(criteria(flowsOf = listOf(domain("MEDIA.Example")))))
        assertFalse(eligible(criteria(flowsOf = listOf(domain("other.example")))))
    }

    @Test
    fun oneMatchingFlowDescriptionOfSeveralIsEnough() {
        assertTrue(eligible(criteria(flowsOf = listOf(domain("other.example"), domain("media.example")))))
    }

    @Test
    fun aDestinationAddressMatchesAnAddressThatTheHostResolvesTo() {
        assertTrue(eligible(criteria(flowsOf = listOf(destination("192.0.2.11")))))
        assertFalse(eligible(criteria(flowsOf = listOf(destination("198.51.100.1")))))
    }

    @Test
    fun aDestinationPortMatchesThePortOfTheUrlExplicitOrByTheScheme() {
        assertTrue(eligible(criteria(flowsOf = listOf(destination("192.0.2.10", 8443)))))
        assertFalse(eligible(criteria(flowsOf = listOf(destination("192.0.2.10", 443)))))
        val onDefaultPort = EdgeEligibility.isEligible(
            criteria(flowsOf = listOf(destination("192.0.2.10", 443))), "https://media.example/manifest.mpd", flows, now, cell, null, null, false
        )
        assertTrue(onDefaultPort)
    }

    @Test
    fun aDescriptionThatThisClientCannotEvaluateMatchesNothing() {
        // the DSCP and the flow label are header fields that an application does not see; the use of them is for further study in the clause
        val dscpOnly = ApplicationFlowDescription("5_TUPLE", IpPacketFilterSet("DOWNLINK", differentiatedServicesCodePoint = 46))
        assertFalse(eligible(criteria(flowsOf = listOf(dscpOnly))))
    }

    @Test
    fun theUeHasToBeInOneOfTheLocations() {
        val here = LocationArea5G(NetworkAreaInfo(tais = arrayListOf(Tai(PlmnId("262", "01"), "001234"))))
        val elsewhere = LocationArea5G(NetworkAreaInfo(tais = arrayListOf(Tai(PlmnId("262", "01"), "009999"))))
        assertTrue(eligible(criteria(locations = listOf(elsewhere, here))))
        assertFalse(eligible(criteria(locations = listOf(elsewhere))))
    }

    @Test
    fun withLocationsAndNoKnownLocationTheSessionIsNotEligible() {
        val here = LocationArea5G(NetworkAreaInfo(tais = arrayListOf(Tai(PlmnId("262", "01"), "001234"))))
        assertFalse(eligible(criteria(locations = listOf(here)), cellOfUe = null))
    }

    @Test
    fun theSessionHasToTakePlaceInOneOfTheTimeWindows() {
        val morning = TimeWindow("2026-12-24T06:00:00Z", "2026-12-24T09:00:00Z")
        val noon = TimeWindow("2026-12-24T11:00:00+00:00", "2026-12-24T13:00:00Z")
        assertTrue(eligible(criteria(windows = listOf(morning, noon))))
        assertFalse(eligible(criteria(windows = listOf(morning))))
        assertTrue(eligible(criteria(windows = listOf(morning)), at = OffsetDateTime.parse("2026-12-24T07:00:00Z")))
    }

    @Test
    fun aTimeWindowThatCannotBeReadMatchesNothing() {
        assertFalse(eligible(criteria(windows = listOf(TimeWindow("tomorrow", "later")))))
    }

    @Test
    fun everyCriterionThatIsGivenHasToHold() {
        val here = LocationArea5G(NetworkAreaInfo(tais = arrayListOf(Tai(PlmnId("262", "01"), "001234"))))
        val noon = TimeWindow("2026-12-24T11:00:00Z", "2026-12-24T13:00:00Z")
        assertTrue(eligible(criteria(listOf(domain("media.example")), listOf(here), listOf(noon))))
        assertFalse(eligible(criteria(listOf(domain("other.example")), listOf(here), listOf(noon))))
        assertFalse(eligible(criteria(listOf(domain("media.example")), listOf(here), listOf(TimeWindow("2026-12-25T11:00:00Z", "2026-12-25T13:00:00Z")))))
    }

    @Test
    fun withAppRequestOnlyTheRequestOfTheApplicationTriggersTheEdgeResources() {
        assertFalse(eligible(criteria(appRequest = true)))
        assertTrue(eligible(criteria(appRequest = true), applicationRequested = true))
        // the other criteria are not looked at: the trigger is the request alone
        assertTrue(eligible(criteria(listOf(domain("other.example")), appRequest = true), applicationRequested = true))
    }

    @Test
    fun anApplicationRequestDoesNotMakeASessionEligibleWithoutAppRequest() {
        assertFalse(eligible(criteria(flowsOf = listOf(domain("other.example"))), applicationRequested = true))
    }
}
