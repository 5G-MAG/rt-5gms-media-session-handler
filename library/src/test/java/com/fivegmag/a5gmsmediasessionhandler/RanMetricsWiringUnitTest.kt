package com.fivegmag.a5gmsmediasessionhandler

import android.os.Handler
import android.os.Messenger
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerEvents
import com.fivegmag.a5gmscommonlibrary.helpers.SessionHandlerMessageTypes
import com.fivegmag.a5gmscommonlibrary.models.ClientMetricsReportingConfiguration
import com.fivegmag.a5gmscommonlibrary.models.EntryPoint
import com.fivegmag.a5gmscommonlibrary.models.ServiceAccessInformation
import com.fivegmag.a5gmscommonlibrary.models.ServiceListEntry
import com.fivegmag.a5gmsmediasessionhandler.controller.MbsController
import com.fivegmag.a5gmsmediasessionhandler.controller.QoeMetricsReportingController
import com.fivegmag.a5gmsmediasessionhandler.controller.ServiceAccessInformationController
import com.fivegmag.a5gmsmediasessionhandler.models.ClientSessionData
import com.fivegmag.a5gmsmediasessionhandler.models.GeneralSessionStatus
import com.fivegmag.a5gmsmediasessionhandler.models.QoeMetricsReportingSessionDataEntry
import com.fivegmag.a5gmsmediasessionhandler.models.ServiceAccessInformationSessionData
import com.fivegmag.a5gmsmediasessionhandler.modem.ModemInterface
import com.fivegmag.a5gmsmediasessionhandler.modem.ModemResponse
import com.fivegmag.a5gmsmediasessionhandler.modem.ModemTransports
import com.fivegmag.a5gmsmediasessionhandler.modem.NoModemTransport
import com.fivegmag.a5gmsmediasessionhandler.modem.QmcConfiguration
import com.fivegmag.a5gmsmediasessionhandler.modem.RanMetricsController
import com.fivegmag.a5gmsmediasessionhandler.network.IServiceAccessInformationApi
import com.fivegmag.a5gmsmediasessionhandler.service.IncomingMessageHandler
import com.fivegmag.a5gmsmediasessionhandler.service.OutgoingMessageHandler
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.io.ByteArrayOutputStream
import java.util.Properties
import java.util.zip.GZIPOutputStream

/**
 * The RAN-based metrics reporting in the service of the Media Session Handler: a stored RAN configuration becomes a metrics reporting configuration of
 * each media delivery session that starts (cases 37633c7ca9a3, 308dcc6117e3 and 31118079ba80), runs on the timers of the existing metrics reporting without a
 * reporting server (case e37e7c38ac1b) and its reports go to the modem (case c0095e55d958). TS 26.510 V19.2.0 clause 5.6.3 and TS 26.501 V19.4.0 clause 5.5.2.
 */
class RanMetricsWiringUnitTest {
    private val ns = "urn:3GPP:ns:PSS:DASH:QMC14"
    private val modem = FakeModemTransport()
    private val sessions = HashMap<Int, ClientSessionData>()
    private val outgoing = mockk<OutgoingMessageHandler>(relaxed = true)
    private val clientMessenger = Messenger(null as Handler?)
    private val ran = RanMetricsController(ModemInterface { modem }, draw = { 0.0 })
    private val qoe = QoeMetricsReportingController(sessions, Retrofit.Builder().baseUrl("http://127.0.0.1:1/").addConverterFactory(GsonConverterFactory.create()).client(OkHttpClient()), outgoing)
        .also { it.ranMetrics = ran }

    init {
        // as the service wires them
        ran.onReleased = { qoe.ranConfigurationReleased(it) }
    }
    private val report = """<ReceptionReport xmlns="urn:3gpp:metadata:2017:HSD:receptionreport" xmlns:sv="urn:3gpp:metadata:2016:PSS:schemaVersion" contentURI="x"><sv:schemaVersion>1</sv:schemaVersion><QoeReport periodID="p" reportTime="2026-01-01T00:00:00Z" reportPeriod="30"><QoeMetric/><sv:delimiter>0</sv:delimiter><sv:delimiter>0</sv:delimiter><sv:delimiter>0</sv:delimiter><sv:delimiter>0</sv:delimiter></QoeReport><sv:delimiter>0</sv:delimiter></ReceptionReport>"""

    private fun sai(json: String = """{"provisioningSessionId":"ps1"}""") = com.google.gson.Gson().fromJson(json, ServiceAccessInformation::class.java)

    @After
    fun stop() {
        qoe.resetClientSession(1)
        ModemTransports.current = NoModemTransport
        sessions.clear()
    }

    private fun nr(id: Int, attributes: String = "", extra: String = ""): String {
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { it.write("""<QmcConfiguration xmlns="$ns" metrics="BufferLevel(1000)" $attributes/>""".toByteArray()) }
        val container = String(out.toByteArray(), Charsets.ISO_8859_1)
        return "+CAPPLEVMCNR: $id,0,,${container.length},$container$extra"
    }

    // a session of client 1 that has started with the RAN configuration [id]
    private fun runningSession(id: Int = 7, attributes: String = "", extra: String = ""): ClientMetricsReportingConfiguration {
        ran.start()
        modem.emit(nr(id, attributes, extra))
        val sai = sai()
        val session = ClientSessionData(clientMessenger)
        session.generalStatus = GeneralSessionStatus.after("service", "http://as.example/manifest.mpd", true)
        session.serviceAccessInformationSessionData = ServiceAccessInformationSessionData(serviceAccessInformation = sai)
        sessions[1] = session
        qoe.addRanConfigurations(1, sai, setOf(QmcConfiguration.UNICAST), "http://as.example/manifest.mpd")
        qoe.initializeReporting(1, sai, "http://as.example/manifest.mpd")
        return sai.clientMetricsReportingConfigurations!!.single()
    }

    @Test
    fun case_308dcc6117e3_aSessionThatStartsGetsTheConfigurationsThatTheDecisionKeeps() {
        val configuration = runningSession()
        assertEquals("ran-nr-7", configuration.metricsReportingConfigurationId)
        assertEquals(listOf("ran-nr-7"), sessions[1]!!.ranMetricsConfigurations!!.map { it.metricsReportingConfigurationId })
        assertTrue(sessions[1]!!.qoeMetricsReportingSessionData.containsKey("ran-nr-7"))
        // the requests for the Media Stream Handler carry it
        val sai = sessions[1]!!.serviceAccessInformationSessionData.serviceAccessInformation
        assertEquals(listOf("ran-nr-7"), qoe.getQoeMetricsRequests(1, sai, "http://as.example/manifest.mpd").map { it.metricsReportingConfigurationId })
    }

    // TS 26.510 V19.2.0 clause 5.6.3: "The format of the configuration shall be according to clause L.2 of [8], but only the metrics attribute in the configuration shall be used for this purpose."
    @Test
    fun case_ddd125c4ae38_theRequestForTheMetricsCollectionJobCarriesTheConfigurationInTheFormatOfClauseL2() {
        val configuration = runningSession(7, """samplePercentage="100"""")
        val sai = sessions[1]!!.serviceAccessInformationSessionData.serviceAccessInformation
        val request = qoe.getQoeMetricsRequests(1, sai, "http://as.example/manifest.mpd").single()
        val document = request.jobConfiguration!!
        assertTrue(document, document.contains("xmlns=\"$ns\""))
        assertTrue(document, document.contains("metrics=\"BufferLevel(1000)\""))
        // only the attribute metrics is used for the job
        assertFalse(document, document.contains("samplePercentage"))
        assertEquals(document, qoe.metricsRequestOf(configuration, sai).jobConfiguration)
    }

    // TS 26.512 V19.3.0 clause 4.9.2: "The format of the configuration shall be according to TS 26.247 [4] clause L.2, but note that only the metrics attribute in the configuration shall be used for this purpose."
    @Test
    fun case_3d62c869471e_theRequestOfAConfigurationThatTheRanDeliveredHasOnlyTheMetricsAttributeOfClauseL2() {
        val configuration = runningSession(9, """samplePercentage="100" reportingInterval="30"""")
        val request = qoe.metricsRequestOf(configuration, sai())
        assertEquals("""<?xml version="1.0" encoding="UTF-8"?><QmcConfiguration xmlns="$ns" metrics="BufferLevel(1000)"/>""", request.jobConfiguration)
    }

    @Test
    fun aConfigurationOfTheServiceAccessInformationHasNoJobConfiguration() {
        val configuration = ClientMetricsReportingConfiguration(metricsReportingConfigurationId = "m5-1", serverAddresses = ArrayList(), scheme = "urn:3GPP:ns:PSS:DASH:QM10", dataNetworkName = null, reportingInterval = 10, urlFilters = null, samplingPeriod = 1, metrics = ArrayList())
        assertNull(qoe.metricsRequestOf(configuration, sai()).jobConfiguration)
    }

    @Test
    fun case_308dcc6117e3_aSessionGetsNoConfigurationWhenTheDecisionExcludesIt() {
        ran.start()
        modem.emit(nr(7, """communicationServiceType="mbsBroadcast""""))
        val sai = sai()
        sessions[1] = ClientSessionData(clientMessenger)
        qoe.addRanConfigurations(1, sai, setOf(QmcConfiguration.UNICAST), "http://as.example/manifest.mpd")
        assertNull(sai.clientMetricsReportingConfigurations)
        assertNull(sessions[1]!!.ranMetricsConfigurations)
    }

    @Test
    fun case_c0095e55d958_aReportOfARanConfigurationGoesToTheModemAndIsRecordedAsTheLastReport() {
        val configuration = runningSession()
        qoe.postMetricsReport(1, configuration, report)
        assertTrue(modem.commands.toString(), modem.commands.any { it.startsWith("AT+CAPPLEVMRNR=7,") && !it.startsWith("AT+CAPPLEVMRNR=7,,") })
        val entry = sessions[1]!!.qoeMetricsReportingSessionData["ran-nr-7"]!!
        assertEquals(report, entry.lastReport)
        assertEquals("ran-nr-7", sessions[1]!!.lastMetricsConfigurationId)
        verify(exactly = 1) { outgoing.sendNotification(SessionHandlerEvents.MetricsReporting.NEW_METRICS_REPORT, any(), clientMessenger) }
    }

    @Test
    fun case_c0095e55d958_aReportThatTheModemRefusesIsNotifiedAsAnErrorOfTheMetricsReporting() {
        val configuration = runningSession()
        modem.answers["AT+CAPPLEVMRNR=7,"] = ModemResponse.error()
        qoe.postMetricsReport(1, configuration, report)
        assertNull(sessions[1]!!.qoeMetricsReportingSessionData["ran-nr-7"]!!.lastReport)
        verify(exactly = 1) { outgoing.sendNotification(SessionHandlerEvents.Error.ERROR_METRICS_REPORTING, any(), clientMessenger) }
    }

    @Test
    fun case_e37e7c38ac1b_aRanConfigurationNeedsNoReportingServerToRunItsReportingInterval() {
        runningSession(attributes = """reportingInterval="1"""")
        qoe.initializeReportingTimer(1, 0)
        // the Media Session Handler asks the Media Stream Handler for the metrics at the interval
        verify(timeout = 4000, atLeast = 1) { outgoing.sendMessage(SessionHandlerMessageTypes.GET_QOE_METRICS_REPORT, any(), clientMessenger) }
    }

    @Test
    fun case_c0095e55d958_theRecordingSessionIndicationOfTheStartIsSentWhenTheReportingIsActivated() {
        runningSession()
        qoe.initializeReportingTimer(1, 0)
        assertTrue(modem.commands.toString(), modem.commands.contains("AT+CAPPLEVMRNR=7,,,,0"))
    }

    @Test
    fun case_c0095e55d958_theIndicationOfTheEndIsSentWhenTheSessionEndsAndTheNetworkAskedForIt() {
        runningSession(extra = ",1,,,,")
        qoe.initializeReportingTimer(1, 0)
        qoe.resetClientSession(1)
        assertEquals(listOf("AT+CAPPLEVMRNR=7,,,,0", "AT+CAPPLEVMRNR=7,,,,1"), modem.commands.filter { it.startsWith("AT+CAPPLEVMRNR") })
        // the job of the configuration is destroyed with the end of the session
        verify(exactly = 1) { outgoing.sendMessage(SessionHandlerMessageTypes.DESTROY_METRICS_COLLECTION_JOB, any(), clientMessenger) }
    }

    @Test
    fun case_e37e7c38ac1b_theReleaseOfAConfigurationEndsItsReportingAndDestroysItsJob() {
        runningSession()
        qoe.initializeReportingTimer(1, 0)
        modem.emit("+CAPPLEVMCNR: 7,1")
        assertFalse(sessions[1]!!.qoeMetricsReportingSessionData.containsKey("ran-nr-7"))
        assertNull(sessions[1]!!.ranMetricsConfigurations?.firstOrNull())
        assertTrue(sessions[1]!!.serviceAccessInformationSessionData.serviceAccessInformation!!.clientMetricsReportingConfigurations.isNullOrEmpty())
        verify(exactly = 1) { outgoing.sendMessage(SessionHandlerMessageTypes.DESTROY_METRICS_COLLECTION_JOB, any(), clientMessenger) }
    }

    @Test
    fun case_37633c7ca9a3_anUpdateOfTheServiceAccessInformationKeepsTheRanConfigurationsOfTheSession() {
        runningSession()
        val controller = ServiceAccessInformationController(sessions, Retrofit.Builder().baseUrl("http://127.0.0.1:1/").addConverterFactory(GsonConverterFactory.create()))
        controller.handleNotifiedServiceAccessInformation(1, sai("""{"provisioningSessionId":"ps1","locationReporting":true}"""))
        val now = sessions[1]!!.serviceAccessInformationSessionData.serviceAccessInformation!!
        assertTrue(now.locationReporting)
        assertEquals(listOf("ran-nr-7"), now.clientMetricsReportingConfigurations!!.map { it.metricsReportingConfigurationId })
    }

    @Test
    fun case_31118079ba80_aSessionIsDeliveredOverUnicastUnlessTheMbsClientHostsItsManifest() {
        val mbs = MbsController()
        assertEquals(setOf(QmcConfiguration.UNICAST), mbs.communicationServiceTypes(1))
        mbs.manifestAnnounced(1, null)
        assertEquals(setOf(QmcConfiguration.UNICAST), mbs.communicationServiceTypes(1))
        mbs.manifestAnnounced(1, "http://hosted.example/manifest.mpd")
        assertEquals(setOf(QmcConfiguration.MBS_MULTICAST, QmcConfiguration.MBS_BROADCAST), mbs.communicationServiceTypes(1))
        mbs.manifestAnnounced(1, null)
        assertEquals(setOf(QmcConfiguration.UNICAST), mbs.communicationServiceTypes(1))
    }

    @Test
    fun case_37633c7ca9a3_theServiceStartsAMediaDeliverySessionWithTheConfigurationTheModemDelivered() {
        val af = MediaAfDouble()
        val handler = IncomingMessageHandler(sessions, outgoing)
        ModemTransports.current = modem
        try {
            handler.initialize(Properties().apply { setProperty("defaultServiceAccessInformationTimerInterval", "3600") })
            // the modem accepted the commands of the Media Session Handler and delivers a configuration before the session starts
            assertTrue(modem.commands.toString(), modem.commands.containsAll(listOf("AT+CAPPLEVMC=1", "AT+CAPPLEVMCNR=1")))
            modem.emit(nr(7))
            val replyTo = Messenger(null as Handler?)
            sessions[1] = ClientSessionData(replyTo)
            val data = sessions[1]!!.serviceAccessInformationSessionData
            data.api = Retrofit.Builder().addConverterFactory(GsonConverterFactory.create()).client(OkHttpClient()).baseUrl(af.baseUrl).build().create(IServiceAccessInformationApi::class.java)
            data.m5BaseUrl = af.baseUrl
            af.answer("GET", "service-access-information/ps1", MediaAfDouble.Response(200, """{"provisioningSessionId": "ps1"}"""))
            val entry = ServiceListEntry("ps1", "service", arrayListOf(EntryPoint("https://media.example/live/manifest.m3u8", "application/x-mpegURL", null)))
            assertTrue(runBlocking { handler.startMediaDeliverySession(entry, 1, replyTo) })
            assertEquals(
                listOf("ran-nr-7"),
                sessions[1]!!.serviceAccessInformationSessionData.serviceAccessInformation!!.clientMetricsReportingConfigurations!!.map { it.metricsReportingConfigurationId }
            )
            verify(exactly = 1) { outgoing.sendMessage(SessionHandlerMessageTypes.TRIGGER_PLAYBACK, any(), replyTo) }
            // the release of the configuration by the RAN ends its use in the session
            modem.emit("+CAPPLEVMCNR: 7,1")
            assertTrue(sessions[1]!!.serviceAccessInformationSessionData.serviceAccessInformation!!.clientMetricsReportingConfigurations.isNullOrEmpty())
        } finally {
            handler.reset()
            af.close()
        }
    }
}
