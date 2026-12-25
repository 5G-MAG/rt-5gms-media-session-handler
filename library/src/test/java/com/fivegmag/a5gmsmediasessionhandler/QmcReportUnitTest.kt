package com.fivegmag.a5gmsmediasessionhandler

import com.fivegmag.a5gmsmediasessionhandler.controller.SliceId
import com.fivegmag.a5gmsmediasessionhandler.modem.Access
import com.fivegmag.a5gmsmediasessionhandler.modem.QmcReport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.util.zip.GZIPInputStream
import javax.xml.parsers.DocumentBuilderFactory

/**
 * The report that goes to the modem (TS 26.247 V19.1.0 clause L.1): the XML report of clause 10.6 compressed with gzip into an octet string container
 * of at most the size of the access; it carries the qoeReferenceId of the configuration and a recordingSessionId (clause 10.6.2) and the slice that
 * carries the media streaming (TS 26.501 V19.4.0 clause 5.5.2).
 */
class QmcReportUnitTest {
    private val sv = "urn:3gpp:metadata:2016:PSS:schemaVersion"
    private val report = """<?xml version="1.0" encoding="UTF-8"?>
        <ReceptionReport xmlns="urn:3gpp:metadata:2017:HSD:receptionreport" xmlns:sv="$sv" contentURI="https://as.example/a.mpd">
          <sv:schemaVersion>TSG105-Rel18</sv:schemaVersion>
          <QoeReport periodID="p1" reportTime="2026-01-01T00:00:00Z" reportPeriod="30" recordingSessionId="6c2e">
            <QoeMetric><AvgThroughput><Entry numBytes="1" activityTime="1" t="2026-01-01T00:00:00Z" duration="1"/></AvgThroughput></QoeMetric>
            <sv:delimiter>0</sv:delimiter><sv:delimiter>0</sv:delimiter><sv:delimiter>0</sv:delimiter><sv:delimiter>0</sv:delimiter>
          </QoeReport>
          <QoeReport periodID="p2" reportTime="2026-01-01T00:00:30Z" reportPeriod="30">
            <QoeMetric/><sv:delimiter>0</sv:delimiter><sv:delimiter>0</sv:delimiter><sv:delimiter>0</sv:delimiter>
            <Locations xmlns="urn:3gpp:metadata:2024:PSS:SupplementalEventExposureReportingFields"/>
            <sv:delimiter>0</sv:delimiter>
          </QoeReport>
          <sv:delimiter>0</sv:delimiter>
        </ReceptionReport>"""

    private fun gunzip(container: ByteArray) = GZIPInputStream(ByteArrayInputStream(container)).readBytes().toString(Charsets.UTF_8)

    private fun reports(xml: String) = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        .newDocumentBuilder().parse(ByteArrayInputStream(xml.toByteArray())).getElementsByTagNameNS("*", "QoeReport")

    @Test
    fun case_c0095e55d958_theReportIsCompressedWithGzipIntoTheContainer() {
        val container = QmcReport.container(report, Access.NR, rrcSegmentation = false)!!
        assertEquals(report, gunzip(container))
    }

    @Test
    fun case_c0095e55d958_aReportBeyondTheLargestContainerIsNotSent() {
        // TS 26.247 V19.1.0 clause L.1: 8000 bytes (NR: 144000 with RRC segmentation); "The behaviour if the compressed data is larger than the maximum container size is unspecified in this version of the specification."
        val random = java.util.Random(7)
        val big = report.replace("</ReceptionReport>", "<!--" + (1..20000).map { ('a' + random.nextInt(26)) }.joinToString("") + "--></ReceptionReport>")
        assertNull(QmcReport.container(big, Access.UMTS_LTE, rrcSegmentation = false))
        assertNull(QmcReport.container(big, Access.NR, rrcSegmentation = false))
        assertNull(QmcReport.container(big, Access.UMTS_LTE, rrcSegmentation = true))
        assertNotNull(QmcReport.container(big, Access.NR, rrcSegmentation = true))
    }

    @Test
    fun case_c0095e55d958_theQoeReferenceIdOfTheConfigurationAndARecordingSessionIdAreInEveryQoeReport() {
        val decorated = QmcReport.complete(report, qoeReferenceId = "0a0b", recordingSessionId = "00ff", slice = null)
        val list = reports(decorated)
        assertEquals(2, list.length)
        for (i in 0 until list.length) {
            val element = list.item(i) as org.w3c.dom.Element
            assertEquals("0a0b", element.getAttribute("qoeReferenceId"))
            // "When metrics are reported via the QMC functionality (see annex L) the recordingSessionId is a two-byte numeric value defined by the client."
            assertEquals("00ff", element.getAttribute("recordingSessionId"))
        }
    }

    @Test
    fun case_c0095e55d958_withoutAQoeReferenceIdTheReportKeepsItsOwnAttributes() {
        val decorated = QmcReport.complete(report, qoeReferenceId = null, recordingSessionId = "00ff", slice = null)
        val list = reports(decorated)
        assertEquals("", (list.item(0) as org.w3c.dom.Element).getAttribute("qoeReferenceId"))
        assertEquals("00ff", (list.item(0) as org.w3c.dom.Element).getAttribute("recordingSessionId"))
    }

    @Test
    fun case_7057e396c1e7_theRunningSliceIsInEveryReportBeforeTheLocationsAndTheLastDelimiter() {
        val decorated = QmcReport.complete(report, null, "00ff", SliceId(1, 0x010203))
        val list = reports(decorated)
        for (i in 0 until list.length) {
            val names = ArrayList<String>()
            var child = list.item(i).firstChild
            while (child != null) {
                if (child is org.w3c.dom.Element) names.add(child.localName)
                child = child.nextSibling
            }
            val slice = names.indexOf("SliceInfo")
            assertTrue(names.toString(), slice > 0)
            assertTrue(names.toString(), names.subList(slice + 1, names.size).none { it == "QoeMetric" })
        }
        val first = list.item(0) as org.w3c.dom.Element
        val info = first.getElementsByTagNameNS("urn:3gpp:metadata:2024:PSS:SupplementalEventExposureReportingFields", "SliceInfo").item(0) as org.w3c.dom.Element
        assertEquals("1", info.getAttribute("sst"))
        assertEquals("010203", info.getAttribute("sd"))
        // in the second report it stands before Locations
        val second = list.item(1) as org.w3c.dom.Element
        val tags = (0 until second.childNodes.length).map { second.childNodes.item(it) }.filterIsInstance<org.w3c.dom.Element>().map { it.localName }
        assertTrue(tags.toString(), tags.indexOf("SliceInfo") < tags.indexOf("Locations"))
    }

    @Test
    fun case_7057e396c1e7_aSliceWithoutADifferentiatorHasNoSdAttribute() {
        val decorated = QmcReport.complete(report, null, "00ff", SliceId(3, null))
        assertTrue(decorated, decorated.contains("sst=\"3\""))
        assertTrue(decorated, !decorated.contains("sd=\""))
    }

    @Test
    fun case_c0095e55d958_aTextThatIsNotAReportIsGivenBackAsItIs() {
        assertEquals("not xml", QmcReport.complete("not xml", "0a0b", "00ff", SliceId(1, null)))
    }

    @Test
    fun case_c0095e55d958_theRecordingSessionIdIsTwoBytesAsHexadecimalDigits() {
        assertEquals("0000", QmcReport.recordingSessionIdOf(0))
        assertEquals("ffff", QmcReport.recordingSessionIdOf(0xFFFF))
        assertEquals("00ab", QmcReport.recordingSessionIdOf(0x1_00AB))
    }
}
