package com.fivegmag.a5gmsmediasessionhandler

import com.fivegmag.a5gmsmediasessionhandler.controller.SliceId
import com.fivegmag.a5gmsmediasessionhandler.modem.ModemInterface
import com.fivegmag.a5gmsmediasessionhandler.modem.ModemResponse
import com.fivegmag.a5gmsmediasessionhandler.modem.QmcConfiguration
import com.fivegmag.a5gmsmediasessionhandler.modem.RanMetricsController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * The Media Session Handler's RAN-based metrics reporting (TS 26.510 V19.2.0 clause 5.6.3 and TS 26.501 V19.4.0 clause 5.5.2): the configuration that the
 * RAN delivers is stored and used for all subsequent media delivery sessions (case 37633c7ca9a3); when a session starts the Media Session Handler
 * determines whether its metrics are reported (case 308dcc6117e3) from the communication service type (case 31118079ba80), the slice scope (case
 * 7057e396c1e7), the sample percentage and the streaming source filter; the reports go to the modem (case c0095e55d958).
 */
class RanMetricsControllerUnitTest {
    private val modem = FakeModemTransport()
    private var draw = 0.0
    private val controller = RanMetricsController(ModemInterface { modem }, draw = { draw }).also { it.start() }
    private val ns = "urn:3GPP:ns:PSS:DASH:QMC14"
    private val unicast = setOf(QmcConfiguration.UNICAST)
    private val mbs = setOf(QmcConfiguration.MBS_MULTICAST, QmcConfiguration.MBS_BROADCAST)
    private val url = "https://as.example/live/manifest.mpd"

    private fun gzip(text: String): ByteArray {
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { it.write(text.toByteArray(Charsets.UTF_8)) }
        return out.toByteArray()
    }

    private fun config(attributes: String = "", children: String = "") =
        """<QmcConfiguration xmlns="$ns" metrics="BufferLevel(1000) AvgThroughput" $attributes>$children</QmcConfiguration>"""

    private fun nr(id: Int, xml: String, extra: String = ""): String {
        val container = String(gzip(xml), Charsets.ISO_8859_1)
        return "+CAPPLEVMCNR: $id,0,,${container.length},$container$extra"
    }

    private fun lte(xml: String): String {
        val container = String(gzip(xml), Charsets.ISO_8859_1)
        return "+CAPPLEVMC: 1,0,${container.length},$container"
    }

    private fun decided(types: Set<String> = unicast, entryPoint: String? = url, client: Int = 1) = controller.configurationsFor(client, types, entryPoint)

    private val report = """<ReceptionReport xmlns="urn:3gpp:metadata:2017:HSD:receptionreport" xmlns:sv="urn:3gpp:metadata:2016:PSS:schemaVersion" contentURI="$url">
        <sv:schemaVersion>TSG105-Rel18</sv:schemaVersion><QoeReport periodID="p" reportTime="2026-01-01T00:00:00Z" reportPeriod="30"><QoeMetric/>
        <sv:delimiter>0</sv:delimiter><sv:delimiter>0</sv:delimiter><sv:delimiter>0</sv:delimiter><sv:delimiter>0</sv:delimiter></QoeReport><sv:delimiter>0</sv:delimiter></ReceptionReport>"""

    private fun gunzipOfCommand(command: String): String {
        // AT+CAPPLEVMRNR=<id>,<length>,<octets>
        val parts = command.split(",", limit = 3)
        val octets = parts[2].toByteArray(Charsets.ISO_8859_1)
        assertEquals(parts[1].toInt(), octets.size)
        return GZIPInputStream(ByteArrayInputStream(octets)).readBytes().toString(Charsets.UTF_8)
    }

    @Test
    fun case_37633c7ca9a3_theConfigurationIsStoredAndUsedForEverySubsequentMediaDeliverySession() {
        assertTrue(decided().isEmpty())
        modem.emit(nr(7, config()))
        val first = decided(client = 1)
        assertEquals(listOf("ran-nr-7"), first.map { it.metricsReportingConfigurationId })
        // another session, later: the same configuration
        assertEquals(listOf("ran-nr-7"), decided(client = 2).map { it.metricsReportingConfigurationId })
        assertEquals(listOf("ran-nr-7"), decided(client = 1).map { it.metricsReportingConfigurationId })
    }

    @Test
    fun case_37633c7ca9a3_aConfigurationOfTheLteCommandIsStoredToo() {
        modem.emit(lte(config()))
        assertEquals(listOf("ran-lte"), decided().map { it.metricsReportingConfigurationId })
    }

    @Test
    fun case_37633c7ca9a3_aNewConfigurationWithTheSameIdentityReplacesTheStoredOne() {
        modem.emit(nr(7, config()))
        modem.emit(nr(7, config(children = """<StreamingSourceFilter streamingSource="https://other\.example/.*"/>""")))
        assertTrue(decided().isEmpty())
    }

    @Test
    fun case_e37e7c38ac1b_theReleaseOfAConfigurationEndsItsUseAndIsToldToTheReporting() {
        val released = ArrayList<String>()
        controller.onReleased = { released.add(it) }
        modem.emit(nr(7, config()))
        modem.emit(nr(8, config()))
        modem.emit("+CAPPLEVMCNR: 7,1")
        assertEquals(listOf("ran-nr-8"), decided().map { it.metricsReportingConfigurationId })
        assertEquals(listOf("ran-nr-7"), released)
        // an absent identity releases all of them
        modem.emit("+CAPPLEVMCNR: ,1")
        assertTrue(decided().isEmpty())
        assertEquals(listOf("ran-nr-7", "ran-nr-8"), released)
    }

    @Test
    fun case_e37e7c38ac1b_theLteNoticeToStopReleasesTheConfiguration() {
        modem.emit(lte(config()))
        modem.emit("+CAPPLEVMC: 1,1")
        assertTrue(decided().isEmpty())
    }

    @Test
    fun case_e37e7c38ac1b_aConfigurationForAnotherServiceOrOneThatCannotBeReadIsNotStored() {
        // 2: QoE measurement collection for MTSI services (TS 27.007 V19.6.0 clause 8.84)
        val container = String(gzip(config()), Charsets.ISO_8859_1)
        modem.emit("+CAPPLEVMCNR: 7,0,,${container.length},$container,,,,,2")
        modem.emit("+CAPPLEVMCNR: 8,0,,4,abcd")
        modem.emit(nr(9, "<QmcConfiguration xmlns=\"$ns\"/>"))
        assertTrue(decided().isEmpty())
    }

    @Test
    fun case_31118079ba80_2a6cf2b2ded3_theCommunicationServiceTypeDecidesWhetherTheMetricsAreCollected() {
        modem.emit(nr(1, config("""communicationServiceType="unicast"""")))
        modem.emit(nr(2, config("""communicationServiceType="mbsMulticast"""")))
        modem.emit(nr(3, config("""communicationServiceType="mbsBroadcast"""")))
        modem.emit(nr(4, config()))
        assertEquals(listOf("ran-nr-1", "ran-nr-4"), decided(unicast).map { it.metricsReportingConfigurationId })
        assertEquals(listOf("ran-nr-2", "ran-nr-3", "ran-nr-4"), decided(mbs).map { it.metricsReportingConfigurationId })
        assertEquals(listOf("ran-nr-3", "ran-nr-4"), decided(setOf(QmcConfiguration.MBS_BROADCAST)).map { it.metricsReportingConfigurationId })
    }

    // the metrics configuration set of the RAN has a Communication Service type: it is collected and reported while the session runs over that type
    @Test
    fun case_dcb9a044ad44_aSetWithACommunicationServiceTypeIsCollectedWhileTheSessionRunsOverThatType() {
        modem.emit(nr(1, config("""communicationServiceType="unicast"""")))
        modem.emit(nr(2, config("""communicationServiceType="mbsMulticast"""")))
        // the session is delivered over unicast: only the first set; over MBS multicast: only the second; a set without the type is for every delivery
        assertEquals(listOf("ran-nr-1"), decided(unicast).map { it.metricsReportingConfigurationId })
        assertEquals(listOf("ran-nr-2"), decided(setOf(QmcConfiguration.MBS_MULTICAST)).map { it.metricsReportingConfigurationId })
        assertTrue(decided(setOf(QmcConfiguration.MBS_BROADCAST)).isEmpty())
    }

    @Test
    fun case_7057e396c1e7_aSliceScopeIsCheckedAgainstTheRunningSliceFromTheModem() {
        modem.answers["AT+CGCONTRDP"] = ModemResponse.ok(contextOf("1.010203"))
        modem.emit(nr(1, config("""sliceScope="1"""")))
        modem.emit(nr(2, config("""sliceScope="2"""")))
        assertEquals(listOf("ran-nr-1"), decided().map { it.metricsReportingConfigurationId })
    }

    @Test
    fun case_7057e396c1e7_aConfigurationWithASliceScopeIsNotReportedWhenTheModemCannotTellTheSlice() {
        modem.answers["AT+CGCONTRDP"] = ModemResponse.error()
        modem.emit(nr(1, config("""sliceScope="1"""")))
        assertTrue(decided().isEmpty())
    }

    @Test
    fun case_7057e396c1e7_theModemIsNotAskedForTheSliceWhenNoConfigurationHasAScope() {
        modem.emit(nr(1, config()))
        decided()
        assertFalse(modem.commands.any { it.startsWith("AT+CGCONTRDP") })
    }

    @Test
    fun case_7057e396c1e7_theRunningSliceIsInTheReportOfAConfigurationWithASliceScope() {
        modem.answers["AT+CGCONTRDP"] = ModemResponse.ok(contextOf("1.010203"))
        modem.emit(nr(1, config("""sliceScope="1"""")))
        val id = decided().single().metricsReportingConfigurationId
        assertTrue(controller.forward(1, id, report))
        val xml = gunzipOfCommand(modem.commands.last())
        assertTrue(xml, xml.contains("SliceInfo"))
        assertTrue(xml, xml.contains("sst=\"1\""))
        assertTrue(xml, xml.contains("sd=\"010203\""))
    }

    @Test
    fun case_308dcc6117e3_theSamplePercentageDecidesWithTheDrawOfTheClause() {
        modem.emit(nr(1, config("""samplePercentage="50"""")))
        draw = 60.0
        assertTrue(decided().isEmpty())
        // "only if it draws a number that is smaller than or equal to the value of the attribute shall it report"
        draw = 50.0
        assertEquals(1, decided().size)
        draw = 0.0
        assertEquals(1, decided().size)
    }

    @Test
    fun case_308dcc6117e3_theStreamingSourceFilterDecidesByTheUrlOfTheMediaPresentation() {
        modem.emit(nr(1, config(children = """<StreamingSourceFilter streamingSource="https://other\.example/.*"/><StreamingSourceFilter streamingSource="https://as\.example/live/.*"/>""")))
        assertEquals(1, decided().size)
        assertTrue(decided(entryPoint = "https://elsewhere.example/a.mpd").isEmpty())
        assertTrue(decided(entryPoint = null).isEmpty())
    }

    @Test
    fun case_308dcc6117e3_theDecisionIsMadeOnceSoTheConfigurationOfTheSessionHasNoFilterLeftToApplyAgain() {
        modem.emit(nr(1, config("""samplePercentage="50" sliceScope="1" reportingInterval="30"""", """<StreamingSourceFilter streamingSource=".*"/>""")))
        modem.answers["AT+CGCONTRDP"] = ModemResponse.ok(contextOf("1.010203"))
        val client = decided().single()
        assertNull(client.samplePercentage)
        assertNull(client.sliceScope)
        assertNull(client.urlFilters)
        assertEquals(30L, client.reportingInterval)
        assertTrue(client.serverAddresses.isEmpty())
    }

    @Test
    fun case_ddd125c4ae38_theJobConfigurationOfTheSessionHasTheMetricsAttributeOnly() {
        modem.emit(nr(1, config("""samplePercentage="50"""")))
        draw = 0.0
        val job = controller.jobConfigurationOf("ran-nr-1")!!
        assertEquals("BufferLevel(1000) AvgThroughput", QmcConfiguration.parse(job)!!.metrics)
        assertNull(QmcConfiguration.parse(job)!!.samplePercentage)
        assertNull(controller.jobConfigurationOf("ran-nr-9"))
    }

    @Test
    fun case_c0095e55d958_aReportOfAnNrConfigurationGoesToTheModemWithItsIdentity() {
        modem.emit(nr(7, config("""qoeReferenceId="0a0b"""")))
        val id = decided().single().metricsReportingConfigurationId
        assertTrue(controller.forward(1, id, report))
        val command = modem.commands.last()
        assertTrue(command, command.startsWith("AT+CAPPLEVMRNR=7,"))
        val xml = gunzipOfCommand(command)
        assertTrue(xml, xml.contains("qoeReferenceId=\"0a0b\""))
        assertTrue(xml, Regex("recordingSessionId=\"[0-9a-f]{4}\"").containsMatchIn(xml))
    }

    @Test
    fun case_c0095e55d958_aReportOfAnLteConfigurationGoesToTheModemWithTheServiceType() {
        modem.emit(lte(config()))
        val id = decided().single().metricsReportingConfigurationId
        assertTrue(controller.forward(1, id, report))
        assertTrue(modem.commands.last(), modem.commands.last().startsWith("AT+CAPPLEVMR=1,"))
    }

    @Test
    fun case_c0095e55d958_theRecordingSessionIdStaysTheSameInTheReportsOfASession() {
        val ids = ArrayList<Int>()
        val controller = RanMetricsController(ModemInterface { modem }, draw = { 0.0 }, sessionIdSource = { ids.size.also { ids.add(it) } * 17 + 1 })
        controller.start()
        modem.emit(nr(7, config()))
        val id = controller.configurationsFor(1, unicast, url).single().metricsReportingConfigurationId
        controller.forward(1, id, report)
        controller.forward(1, id, report)
        val first = Regex("recordingSessionId=\"([0-9a-f]{4})\"").find(gunzipOfCommand(modem.commands[modem.commands.size - 2]))!!.groupValues[1]
        val second = Regex("recordingSessionId=\"([0-9a-f]{4})\"").find(gunzipOfCommand(modem.commands.last()))!!.groupValues[1]
        assertEquals(first, second)
        // a new session of the same client has another one
        controller.configurationsFor(1, unicast, url)
        controller.forward(1, id, report)
        val third = Regex("recordingSessionId=\"([0-9a-f]{4})\"").find(gunzipOfCommand(modem.commands.last()))!!.groupValues[1]
        assertNotEquals(first, third)
    }

    @Test
    fun case_c0095e55d958_aReportThatTheModemRefusesOrThatIsTooLargeIsNotCountedAsForwarded() {
        modem.emit(nr(7, config()))
        val id = decided().single().metricsReportingConfigurationId
        modem.answers["AT+CAPPLEVMRNR"] = ModemResponse.error()
        assertFalse(controller.forward(1, id, report))
        modem.answers.clear()
        val random = java.util.Random(3)
        val big = report.replace("</ReceptionReport>", "<!--" + (1..20000).map { ('a' + random.nextInt(26)) }.joinToString("") + "--></ReceptionReport>")
        val before = modem.commands.size
        assertFalse(controller.forward(1, id, big))
        assertEquals(before, modem.commands.size)
        assertFalse(controller.forward(1, "ran-nr-99", report))
    }

    @Test
    fun case_c0095e55d958_theRecordingSessionIndicationIsSentWhenASessionStartsAndEndsWhenTheNetworkAsksForIt() {
        modem.emit(nr(7, config(), ",1,,,,"))
        modem.emit(nr(8, config()))
        controller.sessionStarted(1, "ran-nr-7")
        controller.sessionStarted(1, "ran-nr-8")
        controller.sessionEnded(1, "ran-nr-7")
        controller.sessionEnded(1, "ran-nr-8")
        // 7 asked for the indications of the start and the end of a session (<transmission_of_session_start-end> 1), 8 did not ask for the end
        assertEquals(
            listOf("AT+CAPPLEVMRNR=7,,,,0", "AT+CAPPLEVMRNR=8,,,,0", "AT+CAPPLEVMRNR=7,,,,1"),
            modem.commands.filter { it.startsWith("AT+CAPPLEVMRNR") }
        )
    }

    @Test
    fun case_dad7279cb50e_withoutAModemNothingIsStoredAndNoSessionHasAConfiguration() {
        val none = RanMetricsController(ModemInterface { FakeModemTransport().also { it.reachable = false } })
        assertFalse(none.start())
        assertTrue(none.configurationsFor(1, unicast, url).isEmpty())
    }

    // +CGCONTRDP of TS 27.007 V19.6.0 clause 10.1.23: the S-NSSAI is the 22nd parameter
    private fun contextOf(snssai: String) = "+CGCONTRDP: " + (listOf("1", "5", "\"apn\"") + List(15) { "" } + listOf("1", "1", "1", "\"$snssai\"")).joinToString(",")

    @Suppress("unused")
    private val slice = SliceId(1, null)
}
