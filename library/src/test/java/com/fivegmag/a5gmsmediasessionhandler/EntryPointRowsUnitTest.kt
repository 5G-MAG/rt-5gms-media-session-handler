package com.fivegmag.a5gmsmediasessionhandler

import android.os.Handler
import android.os.Messenger
import com.fivegmag.a5gmscommonlibrary.helpers.ContentTypes
import com.fivegmag.a5gmscommonlibrary.models.EntryPoint
import com.fivegmag.a5gmscommonlibrary.models.ServiceAccessInformation
import com.fivegmag.a5gmscommonlibrary.models.ServiceListEntry
import com.fivegmag.a5gmscommonlibrary.models.StreamingAccess
import com.fivegmag.a5gmsmediasessionhandler.controller.SessionController
import com.fivegmag.a5gmsmediasessionhandler.models.ClientSessionData
import com.fivegmag.a5gmsmediasessionhandler.models.ServiceAccessInformationSessionData
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The Media Entry Points of the Service Access Information (table 8.8.3.1-1 of TS 26.510) that the Media Session Handler offers the Media Stream
 * Handler: the entry points that an application does not name come from the Service Access Information, filtered by the conformance profiles of the
 * device and ordered by the MIME content type. Rows aa83401d7401 and f3a6e3cb71de of the board (ProjectTrackers issue 7).
 */
class EntryPointRowsUnitTest {
    private val sessions = HashMap<Int, ClientSessionData>()
    private val controller = SessionController(sessions)

    private fun entry(locator: String, contentType: String?, vararg profiles: String) =
        EntryPoint(locator, contentType, if (profiles.isEmpty()) null else arrayListOf(*profiles))

    private fun offered(vararg entries: EntryPoint): List<String> {
        sessions[1] = ClientSessionData(Messenger(null as Handler?))
        sessions[1]!!.serviceAccessInformationSessionData = ServiceAccessInformationSessionData(
            serviceAccessInformation = ServiceAccessInformation("ps1", null, StreamingAccess(arrayListOf(*entries)), null, null)
        )
        return controller.getFinalEntryPoints(ServiceListEntry("svc", "name", null), 1)!!.map { it.locator }
    }

    // profiles: "Used by the Media Client to select a Media Entry Point"; absent or empty means that no profile is declared
    @Test
    fun case_aa83401d7401_1c2181dec001_5ecf12d21b48_anEntryPointOfWhichNoDeclaredProfileIsSupportedIsNotOfferedAndOneWithoutProfilesIs() {
        controller.supportedProfiles = setOf("urn:profile:b")
        assertEquals(
            listOf("b", "both", "none"),
            offered(
                entry("a", ContentTypes.DASH, "urn:profile:a"),
                entry("b", ContentTypes.DASH, "urn:profile:b"),
                entry("both", ContentTypes.DASH, "urn:profile:a", "urn:profile:b"),
                entry("none", ContentTypes.DASH)
            )
        )
        // a device that names no supported profile takes every entry point
        controller.supportedProfiles = emptySet()
        assertEquals(listOf("a", "b"), offered(entry("a", ContentTypes.DASH, "urn:profile:a"), entry("b", ContentTypes.DASH, "urn:profile:b")))
    }

    // contentType: "The MIME content type of the Media Entry Point. Used by the Media Client to select a Media Entry Point."
    @Test
    fun case_f3a6e3cb71de_1c2181dec001_17617902237b_5ecf12d21b48_theEntryPointsAreOfferedByContentTypeDashThenHlsThenTheOthers() {
        assertEquals(
            listOf("d1", "d2", "h1", "x"),
            offered(entry("x", "video/mp4"), entry("h1", ContentTypes.HLS), entry("d1", ContentTypes.DASH), entry("d2", ContentTypes.DASH))
        )
    }
}
