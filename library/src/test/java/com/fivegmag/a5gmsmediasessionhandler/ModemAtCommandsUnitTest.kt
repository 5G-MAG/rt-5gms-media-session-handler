package com.fivegmag.a5gmsmediasessionhandler

import com.fivegmag.a5gmsmediasessionhandler.controller.SliceId
import com.fivegmag.a5gmsmediasessionhandler.modem.Access
import com.fivegmag.a5gmsmediasessionhandler.modem.AtCommands
import com.fivegmag.a5gmsmediasessionhandler.modem.ConfigurationNotice
import com.fivegmag.a5gmsmediasessionhandler.modem.ModemInterface
import com.fivegmag.a5gmsmediasessionhandler.modem.ModemResponse
import com.fivegmag.a5gmsmediasessionhandler.modem.ModemTransports
import com.fivegmag.a5gmsmediasessionhandler.modem.NoModemTransport
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The UE modem interface of the Media Session Handler for the RAN-based metrics reporting (TS 26.510 V19.2.0 clause 5.6.3): the configuration is
 * obtained "using the AT Command +CAPPLEVMC or +CAPPLEVMCNR" (case dad7279cb50e) and the metrics reports are forwarded "using the AT command
 * +CAPPLEVMR or +CAPPLEVMRNR" (case c0095e55d958). The syntax of the commands is that of TS 27.007 V19.6.0 clauses 8.78, 8.79, 8.84 and 8.85.
 * The transport is the test double: a device has a vendor binding (see ModemTransport).
 */
class ModemAtCommandsUnitTest {
    private val modem = FakeModemTransport()
    private val octets = { text: String -> text.toByteArray(Charsets.ISO_8859_1) }

    @After
    fun restoreTransport() {
        ModemTransports.current = NoModemTransport
    }

    private fun modemInterface() = ModemInterface { modem }

    @Test
    fun case_dad7279cb50e_theConfigurationNoticeIsSwitchedOnWithTheCommandsOfTheText() {
        val accepted = modemInterface().start()
        assertEquals(listOf("AT+CAPPLEVMC=1", "AT+CAPPLEVMCNR=1"), modem.commands)
        assertEquals(setOf(Access.UMTS_LTE, Access.NR), accepted)
        assertTrue(modem.hasListener)
    }

    @Test
    fun case_dad7279cb50e_aModemThatRefusesOneCommandStillServesTheOther() {
        modem.answers["AT+CAPPLEVMC="] = ModemResponse(emptyList(), "+CME ERROR: 4")
        assertEquals(setOf(Access.NR), modemInterface().start())
        assertEquals(4, ModemResponse(emptyList(), "+CME ERROR: 4").cmeError)
    }

    @Test
    fun case_dad7279cb50e_withoutAModemNothingIsSwitchedOn() {
        ModemTransports.current = NoModemTransport
        val modem = ModemInterface()
        assertTrue(modem.start().isEmpty())
        assertFalse(modem.available)
    }

    @Test
    fun case_dad7279cb50e_aModemThatCannotBeReachedSwitchesNothingOn() {
        this.modem.reachable = false
        assertTrue(modemInterface().start().isEmpty())
    }

    @Test
    fun case_dad7279cb50e_aNoticeOfTheLteCommandGivesTheServiceTypeAndTheFile() {
        val notices = AtCommands.parseConfigurationNotices("+CAPPLEVMC: 1,0,5,ab,cd")
        assertEquals(1, notices.size)
        val notice = notices[0]
        assertEquals(Access.UMTS_LTE, notice.access)
        assertEquals(1, notice.serviceType)
        assertFalse(notice.stop)
        assertNull(notice.measConfigId)
        // the file is read by its length, so it may hold the comma
        assertArrayEquals(octets("ab,cd"), notice.container)
    }

    @Test
    fun case_dad7279cb50e_aNoticeToStopTheReportingHasNoFile() {
        val notice = AtCommands.parseConfigurationNotices("+CAPPLEVMC: 1,1").single()
        assertTrue(notice.stop)
        assertNull(notice.container)
    }

    @Test
    fun case_dad7279cb50e_aNoticeOfTheNrCommandGivesEveryParameterByItsPosition() {
        val notice = AtCommands.parseConfigurationNotices("+CAPPLEVMCNR: 7,0,,4,x\r\ny,1,2,4,1,1").single()
        assertEquals(Access.NR, notice.access)
        assertEquals(7, notice.measConfigId)
        assertFalse(notice.stop)
        assertFalse(notice.ranVisibleReleaseOnly)
        // the CR LF inside the file belongs to it: its length says where it ends
        assertArrayEquals(octets("x\r\ny"), notice.container)
        assertEquals(true, notice.transmissionOfSessionStartEnd)
        assertEquals(2, notice.ranVisiblePeriodicity)
        assertEquals(4, notice.numberOfBufferLevelEntries)
        assertEquals(true, notice.reportPlayoutDelayForMediaStartup)
        assertEquals(1, notice.serviceType)
    }

    @Test
    fun case_dad7279cb50e_aNoticeOfTheNrCommandMayListSeveralConfigurations() {
        val notices = AtCommands.parseConfigurationNotices("+CAPPLEVMCNR: 7,0,,2,ab\r\n,8,1")
        assertEquals(listOf(7, 8), notices.map { it.measConfigId })
        assertTrue(notices[1].stop)
    }

    @Test
    fun case_dad7279cb50e_theReleaseOfTheRanVisibleMeasurementsAloneIsRecognised() {
        val notice = AtCommands.parseConfigurationNotices("+CAPPLEVMCNR: 9,0,0").single()
        assertTrue(notice.ranVisibleReleaseOnly)
    }

    @Test
    fun case_dad7279cb50e_anAbsentIdentityReleasesEveryConfiguration() {
        // "The absence of this parameter indicates that all measurement configurations are released."
        val notice = AtCommands.parseConfigurationNotices("+CAPPLEVMCNR: ,1").single()
        assertNull(notice.measConfigId)
        assertTrue(notice.stop)
    }

    @Test
    fun case_dad7279cb50e_aLineThatIsNotANoticeGivesNothing() {
        assertTrue(AtCommands.parseConfigurationNotices("+CREG: 1,5").isEmpty())
        assertTrue(AtCommands.parseConfigurationNotices("+CAPPLEVMC: x").isEmpty())
        assertTrue(AtCommands.parseConfigurationNotices("+CAPPLEVMC: 1,0,99,short").isEmpty())
    }

    @Test
    fun case_dad7279cb50e_theUnsolicitedNoticeReachesTheListenerOfTheInterface() {
        val received = ArrayList<ConfigurationNotice>()
        val modemInterface = modemInterface()
        modemInterface.onConfiguration = { received.add(it) }
        modemInterface.start()
        modem.emit("+CREG: 1")
        modem.emit("+CAPPLEVMCNR: 3,0,,2,ab")
        assertEquals(listOf(3), received.map { it.measConfigId })
        modemInterface.stop()
        assertFalse(modem.hasListener)
    }

    @Test
    fun case_c0095e55d958_aReportOfTheLteCommandCarriesTheServiceTypeTheLengthAndTheOctets() {
        val ok = modemInterface().sendReport(Access.UMTS_LTE, 1, null, octets("rep"))
        assertTrue(ok)
        assertEquals(listOf("AT+CAPPLEVMR=1,3,rep"), modem.commands)
    }

    @Test
    fun case_c0095e55d958_aReportOfTheNrCommandCarriesTheIdentityOfTheConfiguration() {
        assertTrue(modemInterface().sendReport(Access.NR, 1, 7, octets("rep")))
        assertEquals(listOf("AT+CAPPLEVMRNR=7,3,rep"), modem.commands)
    }

    @Test
    fun case_c0095e55d958_aReportThatTheModemRefusesIsNotCountedAsSent() {
        modem.answers["AT+CAPPLEVMR"] = ModemResponse.error()
        assertFalse(modemInterface().sendReport(Access.UMTS_LTE, 1, null, octets("rep")))
        modem.reachable = false
        assertFalse(modemInterface().sendReport(Access.UMTS_LTE, 1, null, octets("rep")))
    }

    @Test
    fun case_c0095e55d958_theRecordingSessionIndicationHasNoReportAndTheStatus() {
        // TS 26.247 V19.1.0 clause L.1: the indication "does not contain any QoE report, but indicates that QoE recording has started for a session"
        assertTrue(modemInterface().sessionIndication(7, true))
        assertTrue(modemInterface().sessionIndication(7, false))
        assertEquals(listOf("AT+CAPPLEVMRNR=7,,,,0", "AT+CAPPLEVMRNR=7,,,,1"), modem.commands)
    }

    // +CGCONTRDP of TS 27.007 V19.6.0 clause 10.1.23: the S-NSSAI is the 22nd parameter, after <PDU_session_id>, <QFI> and <SSC_mode>
    private fun context(cid: Int, snssai: String?): String =
        "+CGCONTRDP: " + (listOf(cid.toString(), "5", "\"apn\"") + List(15) { "" } + listOf("1", "1", "1") + listOfNotNull(snssai?.let { "\"$it\"" })).joinToString(",")

    @Test
    fun case_7057e396c1e7_theSlicesOfTheActivePduSessionsComeFromTheDynamicParametersOfTheContexts() {
        modem.answers["AT+CGCONTRDP"] = ModemResponse.ok(context(1, "1.010203"), context(2, "3"), context(3, null), "+CGCONTRDP: 4,7,\"old\"")
        assertEquals(listOf(SliceId(1, 0x010203), SliceId(3, null)), modemInterface().activeSlices())
    }

    @Test
    fun case_7057e396c1e7_theSliceOfAContextCanCarryMappedValuesWhichAreNotTheSlice() {
        modem.answers["AT+CGCONTRDP"] = ModemResponse.ok(context(1, "1.010203;2.030405"))
        assertEquals(listOf(SliceId(1, 0x010203)), modemInterface().activeSlices())
    }

    @Test
    fun case_7057e396c1e7_theSlicesAreUnknownWhenTheModemCannotAnswer() {
        modem.reachable = false
        assertNull(modemInterface().activeSlices())
        modem.reachable = true
        modem.answers["AT+CGCONTRDP"] = ModemResponse.error()
        assertNull(modemInterface().activeSlices())
    }
}
