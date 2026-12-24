package com.fivegmag.a5gmsmediasessionhandler.controller

import com.fivegmag.a5gmscommonlibrary.models.ApplicationFlowDescription
import com.fivegmag.a5gmscommonlibrary.models.EdgeProcessingEligibilityCriteria
import com.fivegmag.a5gmscommonlibrary.models.TimeWindow
import java.net.URI
import java.time.OffsetDateTime

/**
 * Whether a media streaming session meets the eligibility criteria for requesting edge resources, determined from the Service Access Information
 * (clause 4.5.2 of TS 26.501, the Media Session Handler of an edge-enabled client; step 11 of the call flow of clause 8.1). The criteria are the
 * EdgeProcessingEligibilityCriteria of the Client Edge Resources Configuration (table 7.3.3.10-1 of TS 26.510):
 *
 * - appRequest true: the request of the application is the only trigger, so the session is eligible when the application requested edge resources
 *   and not otherwise; the other criteria are not looked at.
 * - otherwise every criterion that is given has to hold. An empty set stands for any flow, any location or any time, as the table says, and
 *   so does a configuration without criteria.
 * - applicationFlowDescriptions: one of them matches the media flow, which is the one to the host of the Media Entry Point. A domainName matches the
 *   host (not case sensitive); a packetFilter matches with its destinationAddress, which is the host or an address that the host resolves to, and
 *   its destinationPort, which is the port of the URL (the port of the scheme when the URL names none). The differentiated services code point
 *   and the flow label of the packetFilter are header fields that an application cannot see, and the clause leaves their use for further study:
 *   they are not evaluated, so a description that has nothing else matches nothing (the session is not eligible, which is the safe answer).
 * - ueLocations: the UE is in one of the areas (LocationFilter); with an area and no known location of the UE it is not.
 * - timeWindows: the session takes place in one of the windows; a window whose times cannot be read matches nothing.
 */
object EdgeEligibility {
    fun isEligible(
        criteria: EdgeProcessingEligibilityCriteria?,
        mediaEntryPointUrl: String,
        flows: FlowEndpoints,
        now: OffsetDateTime,
        cell: UeCell?,
        position: UePosition?,
        civic: UeCivic?,
        applicationRequested: Boolean
    ): Boolean {
        if (criteria == null) return true
        if (criteria.appRequest) return applicationRequested
        return flowMatches(criteria.applicationFlowDescriptions, mediaEntryPointUrl, flows) &&
                LocationFilter.isLocated(criteria.ueLocations, cell, position, civic) &&
                inTimeWindows(criteria.timeWindows, now)
    }

    private fun flowMatches(descriptions: List<ApplicationFlowDescription>, url: String, flows: FlowEndpoints): Boolean {
        if (descriptions.isEmpty()) return true
        val uri = try {
            URI(url)
        } catch (_: Exception) {
            return false
        }
        val host = uri.host ?: return false
        val port = if (uri.port >= 0) uri.port else when (uri.scheme?.lowercase()) {
            "https" -> 443
            "http" -> 80
            else -> -1
        }
        return descriptions.any { matches(it, host, port, flows) }
    }

    private fun matches(description: ApplicationFlowDescription, host: String, port: Int, flows: FlowEndpoints): Boolean {
        description.domainName?.let { return it.equals(host, ignoreCase = true) }
        val filter = description.packetFilter ?: return false
        val destination = filter.destinationAddress
        val destinationPort = filter.destinationPort
        if (destination == null && destinationPort == null) return false
        if (destinationPort != null && destinationPort != port) return false
        if (destination == null) return true
        val addresses = (flows.resolve(host) + host).map { it.lowercase() }
        return listOfNotNull(destination.ipv4Addr, destination.ipv6Addr).any { it.lowercase() in addresses }
    }

    private fun inTimeWindows(windows: List<TimeWindow>, now: OffsetDateTime): Boolean {
        if (windows.isEmpty()) return true
        return windows.any {
            try {
                val start = OffsetDateTime.parse(it.startTime)
                val stop = OffsetDateTime.parse(it.stopTime)
                !now.isBefore(start) && !now.isAfter(stop)
            } catch (_: Exception) {
                false
            }
        }
    }
}
