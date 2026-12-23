package com.fivegmag.a5gmsmediasessionhandler

import android.os.Bundle
import android.os.Handler
import android.os.Messenger
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerBundleKeys
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerMessageTypes
import com.fivegmag.a5gmsmediasessionhandler.controller.QoeMetricsReportingController
import com.fivegmag.a5gmsmediasessionhandler.models.ClientSessionData
import com.fivegmag.a5gmsmediasessionhandler.models.GeneralSessionStatus
import com.fivegmag.a5gmsmediasessionhandler.models.QoeMetricsReportingSessionDataEntry
import com.fivegmag.a5gmsmediasessionhandler.service.IncomingMessageHandler
import com.fivegmag.a5gmsmediasessionhandler.service.OutgoingMessageHandler
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.unmockkConstructor
import io.mockk.verify
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory

/**
 * The metrics collection job of a metrics reporting configuration lives in the Media Stream Handler (the Media Player). When the media delivery
 * session is finished the Media Session Handler deletes it: TS 26.510 V19.2.0 clause 5.6.3 "When the media delivery session is finished the
 * Media Session Handler shall destroy the metrics collection job." and TS 26.512 V19.3.0 clause 4.9.2 "When the session is finished the Media
 * Session Handler shall delete the metrics collection job." (cases d58859a2de07 and 707d52791c38). The job is named by the identifier of
 * its metrics reporting configuration, which the Media Session Handler gave when it asked for the job.
 */
class MetricsCollectionJobUnitTest {
    private val sessions = HashMap<Int, ClientSessionData>()
    private val outgoing = mockk<OutgoingMessageHandler>(relaxed = true)
    private val retrofitBuilder = Retrofit.Builder().baseUrl("http://127.0.0.1:1/").addConverterFactory(GsonConverterFactory.create()).client(OkHttpClient())
    private val qoe = QoeMetricsReportingController(sessions, retrofitBuilder, outgoing)
    private val clientMessenger = Messenger(null as Handler?)

    @After
    fun stop() = sessions.clear()

    private fun sessionWithConfigurations(clientId: Int, vararg configurationIds: String): ClientSessionData {
        val session = ClientSessionData(clientMessenger)
        for (configurationId in configurationIds) {
            session.qoeMetricsReportingSessionData[configurationId] = QoeMetricsReportingSessionDataEntry()
        }
        sessions[clientId] = session
        return session
    }

    // the Bundle of the platform keeps nothing on a JVM: the message is checked on a recording one
    private fun withRecordingBundle(body: () -> Unit) {
        mockkConstructor(Bundle::class)
        every { anyConstructed<Bundle>().putString(any(), any()) } returns Unit
        try {
            body()
        } finally {
            unmockkConstructor(Bundle::class)
        }
    }

    private fun destroyMessages(count: Int) = verify(exactly = count) {
        outgoing.sendMessage(SessionHandlerMessageTypes.DESTROY_METRICS_COLLECTION_JOB, any(), clientMessenger)
    }

    @Test
    fun case_d58859a2de07_707d52791c38_theJobOfEveryConfigurationIsDestroyedWhenTheSessionIsFinished() {
        sessionWithConfigurations(1, "c1", "c2")
        withRecordingBundle {
            qoe.resetClientSession(1)
            destroyMessages(2)
            verify(exactly = 1) { anyConstructed<Bundle>().putString(SessionHandlerBundleKeys.METRICS_REPORTING_CONFIGURATION_ID, "c1") }
            verify(exactly = 1) { anyConstructed<Bundle>().putString(SessionHandlerBundleKeys.METRICS_REPORTING_CONFIGURATION_ID, "c2") }
        }
    }

    @Test
    fun case_d58859a2de07_707d52791c38_theJobsAreDestroyedWhenTheApplicationDestroysTheMediaDeliverySession() {
        val handler = IncomingMessageHandler(sessions, outgoing)
        handler.initialize(java.util.Properties().apply { setProperty("defaultServiceAccessInformationTimerInterval", "3600") })
        sessionWithConfigurations(1, "c1").generalStatus = GeneralSessionStatus.after("service", "http://as.example/manifest.mpd", true)
        withRecordingBundle {
            handler.endReplacedSession(1, clientMessenger)
            destroyMessages(1)
        }
        handler.reset()
    }

    @Test
    fun case_d58859a2de07_707d52791c38_aSessionWithoutMetricsReportingConfigurationsDestroysNoJob() {
        sessionWithConfigurations(1)
        withRecordingBundle {
            qoe.resetClientSession(1)
            destroyMessages(0)
        }
    }

    @Test
    fun case_d58859a2de07_707d52791c38_theJobsAreDestroyedOnceAndNotAgainWhenTheSessionIsResetTwice() {
        sessionWithConfigurations(1, "c1")
        withRecordingBundle {
            qoe.resetClientSession(1)
            qoe.resetClientSession(1)
            destroyMessages(1)
        }
    }
}
