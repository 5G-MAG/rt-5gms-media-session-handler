package com.fivegmag.a5gmsmediasessionhandler

import com.fivegmag.a5gmscommonlibrary.models.StreamingAccess
import com.fivegmag.a5gmsmediasessionhandler.controller.MbsClient
import com.fivegmag.a5gmsmediasessionhandler.controller.MbsClients
import com.fivegmag.a5gmsmediasessionhandler.controller.MbsController
import com.fivegmag.a5gmsmediasessionhandler.controller.NoMbsClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

/**
 * The Media Session Handler invokes the MBS Client for a 5GMS service that is also distributed via MBS (clause 4.9.2.5 of TS 26.501: when the
 * Service Access Information has the information and the UE is MBS-capable, the 5GMSd Client invokes the MBS Client; clause 5.5 of TS 26.502:
 * the MBS-Aware Application activates and deactivates the MBS User Service Session at MBS-6 naming the service by its external service identifier;
 * cases c37207744681, 849d31be8779 and 28584701be6f of ProjectTrackers issue 128, 3be70964fdcf of issue 270 and 36808f8c98d7 of issue 391).
 */
class MbsControllerUnitTest {
    private class FakeMbsClient : MbsClient {
        val calls = ArrayList<String>()
        var accepts = true
        var fails = false
        override fun activateUserService(externalServiceId: String): Boolean {
            calls.add("activate($externalServiceId)")
            if (fails) throw IllegalStateException("the MBS Client is gone")
            return accepts
        }

        override fun deactivateUserService(externalServiceId: String) {
            calls.add("deactivate($externalServiceId)")
        }

        var hosted: String? = null
        override fun manifestLocator(mediaEntryPointUrl: String): String? {
            calls.add("manifestLocator($mediaEntryPointUrl)")
            return hosted
        }
    }

    private val mbs = FakeMbsClient()
    private val controller = MbsController().also { it.client = { mbs } }

    private fun access(identifier: String? = "com.example.service") = StreamingAccess(arrayListOf(), mbsExternalServiceIdentifier = identifier)

    @Test
    fun case_6b278c7fd93f_theMbsClientIsAskedToActivateTheServiceOfTheExternalServiceIdentifier() {
        controller.update(1, access())
        assertEquals(listOf("activate(com.example.service)"), mbs.calls)
    }

    @Test
    fun case_6b278c7fd93f_withoutAnIdentifierTheMbsClientIsNotInvoked() {
        controller.update(1, access(null))
        controller.update(1, null)
        controller.update(1, access("  "))
        controller.resetClientSession(1)
        assertEquals(emptyList<String>(), mbs.calls)
    }

    @Test
    fun aUeThatIsNotMbsCapableIsServedOverM4dAlone() {
        mbs.accepts = false
        controller.update(1, access())
        controller.resetClientSession(1)
        assertEquals(listOf("activate(com.example.service)"), mbs.calls)
    }

    @Test
    fun theDefaultMbsClientRefusesTheActivation() {
        assertSame(NoMbsClient, MbsClients.current)
        assertFalse(NoMbsClient.activateUserService("com.example.service"))
    }

    @Test
    fun anMbsClientThatFailsDoesNotStopTheSession() {
        mbs.fails = true
        controller.update(1, access())
        controller.resetClientSession(1)
        assertEquals(listOf("activate(com.example.service)"), mbs.calls)
    }

    @Test
    fun theEndOfTheSessionDeactivatesTheService() {
        controller.update(1, access())
        controller.resetClientSession(1)
        assertEquals(listOf("activate(com.example.service)", "deactivate(com.example.service)"), mbs.calls)
        controller.resetClientSession(1)
        assertEquals(2, mbs.calls.size)
    }

    @Test
    fun anUnchangedIdentifierIsNotGivenAgain() {
        controller.update(1, access())
        controller.update(1, access())
        assertEquals(1, mbs.calls.size)
    }

    // ---- dynamic provisioning (clause 5.12.5 of TS 26.501): the service is activated, replaced or deactivated as the identifier comes and goes

    @Test
    fun anIdentifierThatArrivesLaterActivatesTheService() {
        controller.update(1, access(null))
        controller.update(1, access())
        assertEquals(listOf("activate(com.example.service)"), mbs.calls)
    }

    @Test
    fun anIdentifierThatIsWithdrawnDeactivatesTheService() {
        controller.update(1, access())
        controller.update(1, access(null))
        assertEquals(listOf("activate(com.example.service)", "deactivate(com.example.service)"), mbs.calls)
    }

    @Test
    fun anIdentifierThatChangesDeactivatesTheOldServiceAndActivatesTheNewOne() {
        controller.update(1, access())
        controller.update(1, access("com.example.other"))
        assertEquals(listOf("activate(com.example.service)", "deactivate(com.example.service)", "activate(com.example.other)"), mbs.calls)
    }

    // ---- sessions that name the same service share its activation

    @Test
    fun twoSessionsOfTheSameServiceActivateItOnceAndDeactivateItWithTheLast() {
        controller.update(1, access())
        controller.update(2, access())
        assertEquals(listOf("activate(com.example.service)"), mbs.calls)
        controller.resetClientSession(1)
        assertEquals(1, mbs.calls.size)
        controller.resetClientSession(2)
        assertEquals(listOf("activate(com.example.service)", "deactivate(com.example.service)"), mbs.calls)
    }

    @Test
    fun sessionsOfDifferentServicesActivateEachOfThem() {
        controller.update(1, access())
        controller.update(2, access("com.example.other"))
        controller.reset()
        assertEquals(setOf("activate(com.example.service)", "activate(com.example.other)", "deactivate(com.example.service)", "deactivate(com.example.other)"), mbs.calls.toSet())
    }

    // ---- clause 4.14 of TS 26.512: if the service is currently available as an MBS User Service the manifest request goes to the Media Server in the
    // MBSTF Client, otherwise to the 5GMSd AS over M4d (case df4767aa0e95 of ProjectTrackers issue 134)

    @Test
    fun case_df4767aa0e95_404849114ae3_theManifestRequestGoesToTheMbsClientWhenTheServiceIsActiveAndTheMbsClientHostsTheManifest() {
        mbs.hosted = "http://127.0.0.1:8080/content/live/manifest.mpd"
        controller.update(1, access())
        assertEquals("http://127.0.0.1:8080/content/live/manifest.mpd", controller.manifestOf(1, "https://media.example/live/manifest.mpd"))
        assertEquals(listOf("activate(com.example.service)", "manifestLocator(https://media.example/live/manifest.mpd)"), mbs.calls)
    }

    @Test
    fun case_df4767aa0e95_theManifestRequestGoesToTheMediaAsWhenTheMbsClientDoesNotHostTheManifest() {
        controller.update(1, access())
        assertNull(controller.manifestOf(1, "https://media.example/live/manifest.mpd"))
    }

    @Test
    fun case_df4767aa0e95_theManifestRequestGoesToTheMediaAsWhenTheServiceIsNotActive() {
        mbs.hosted = "http://127.0.0.1:8080/content/live/manifest.mpd"
        assertNull(controller.manifestOf(1, "https://media.example/live/manifest.mpd"))
        mbs.accepts = false
        controller.update(2, access())
        assertNull(controller.manifestOf(2, "https://media.example/live/manifest.mpd"))
        assertEquals(listOf("activate(com.example.service)"), mbs.calls)
    }

    @Test
    fun case_df4767aa0e95_anMbsClientThatFailsOnTheManifestLeavesTheRequestToTheMediaAs() {
        controller.update(1, access())
        controller.client = {
            object : MbsClient {
                override fun activateUserService(externalServiceId: String) = true
                override fun deactivateUserService(externalServiceId: String) {}
                override fun manifestLocator(mediaEntryPointUrl: String): String? = throw IllegalStateException("gone")
            }
        }
        assertNull(controller.manifestOf(1, "https://media.example/live/manifest.mpd"))
    }

    @Test
    fun case_df4767aa0e95_theManifestOfTheMbsClientIsNotAskedForAfterTheSessionEnds() {
        mbs.hosted = "http://127.0.0.1:8080/content/live/manifest.mpd"
        controller.update(1, access())
        controller.resetClientSession(1)
        assertNull(controller.manifestOf(1, "https://media.example/live/manifest.mpd"))
    }
    // ---- the manifest request follows the availability of the service during the session (clause 4.14 of TS 26.512: "currently available";
    // "The detailed execution of dynamically handling this decision is left to implementation"; cases df4767aa0e95 and ec02de0295f3)

    private val manifest = "https://media.example/live/manifest.mpd"
    private val hostedManifest = "http://127.0.0.1:8080/content/live/manifest.mpd"

    @Test
    fun case_df4767aa0e95_356831e73d7e_aServiceThatBecomesAvailableOnMbsDuringPlaybackMovesTheManifestRequestToTheMbsClient() {
        controller.update(1, access(null))
        controller.manifestAnnounced(1, null)
        // the Media AF gives updated Service Access Information with the MBS User Service (step 18 of clause 5.12.5.1 of TS 26.501), the service is activated (step 19)
        mbs.hosted = hostedManifest
        controller.update(1, access())
        val change = controller.manifestChange(1, manifest)
        assertEquals(manifest, change!!.manifestUrl)
        assertEquals(hostedManifest, change.hostedManifestUrl)
    }

    @Test
    fun case_df4767aa0e95_theChangeIsToldOnce() {
        controller.update(1, access(null))
        controller.manifestAnnounced(1, null)
        mbs.hosted = hostedManifest
        controller.update(1, access())
        assertNotNull(controller.manifestChange(1, manifest))
        assertNull(controller.manifestChange(1, manifest))
    }

    @Test
    fun case_df4767aa0e95_aServiceThatIsStillOnM4dChangesNothing() {
        controller.update(1, access(null))
        controller.manifestAnnounced(1, null)
        controller.update(1, access(null))
        assertNull(controller.manifestChange(1, manifest))
        // the service is active but the MBS Client hosts no manifest: the request stays with the 5GMSd AS
        controller.update(1, access())
        assertNull(controller.manifestChange(1, manifest))
    }

    @Test
    fun case_df4767aa0e95_aServiceThatLeavesMbsMovesTheManifestRequestBackToTheMediaAs() {
        mbs.hosted = hostedManifest
        controller.update(1, access())
        controller.manifestAnnounced(1, controller.manifestOf(1, manifest))
        controller.update(1, access(null))
        val change = controller.manifestChange(1, manifest)
        assertEquals(manifest, change!!.manifestUrl)
        assertNull(change.hostedManifestUrl)
    }

    @Test
    fun case_df4767aa0e95_aSessionWhoseManifestWasNeverAnnouncedHasNoChange() {
        mbs.hosted = hostedManifest
        controller.update(1, access())
        assertNull(controller.manifestChange(1, manifest))
        controller.manifestAnnounced(1, null)
        controller.resetClientSession(1)
        assertNull(controller.manifestChange(1, manifest))
    }
}
