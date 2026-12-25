package com.fivegmag.a5gmsmediasessionhandler

import com.fivegmag.a5gmscommonlibrary.helpers.Metrics
import com.fivegmag.a5gmscommonlibrary.helpers.VrMetrics
import com.fivegmag.a5gmscommonlibrary.models.Snssai
import com.fivegmag.a5gmsmediasessionhandler.modem.Access
import com.fivegmag.a5gmsmediasessionhandler.modem.QmcConfiguration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream

/**
 * The QoE configuration that the RAN delivers (TS 26.247 V19.1.0 annex L): a gzip container that holds an XML document of the schema of clause L.2,
 * and the configuration of the metrics collection job, which "shall be according to clause L.2 of [8], but only the metrics attribute in the
 * configuration shall be used for this purpose" (TS 26.510 V19.2.0 clause 5.6.3; cases ddd125c4ae38 and 3d62c869471e).
 */
class QmcConfigurationUnitTest {
    private val ns = "urn:3GPP:ns:PSS:DASH:QMC14"

    private fun gzip(text: String): ByteArray {
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { it.write(text.toByteArray(Charsets.UTF_8)) }
        return out.toByteArray()
    }

    private val full = """<?xml version="1.0" encoding="UTF-8"?>
        <QmcConfiguration xmlns="$ns" metrics="BufferLevel(2000) AvgThroughput VrDeviceInformation" samplePercentage="50.5"
            reportingInterval="30" sliceScope="1 16909060" communicationServiceType="mbsMulticast" qoeReferenceId="0a0b">
          <Range startTime="10" duration="PT1M30S"/>
          <LocationFilter><cellID>12345</cellID></LocationFilter>
          <StreamingSourceFilter streamingSource="https://a\.example/.*"/>
          <StreamingSourceFilter streamingSource="https://b\.example/.*"/>
        </QmcConfiguration>"""

    @Test
    fun case_3d62c869471e_theDocumentOfClauseL2IsReadWithEveryAttributeAndElement() {
        val configuration = QmcConfiguration.parse(full)!!
        assertEquals("BufferLevel(2000) AvgThroughput VrDeviceInformation", configuration.metrics)
        assertEquals(50.5, configuration.samplePercentage!!, 0.0)
        assertEquals(30L, configuration.reportingInterval)
        assertEquals(listOf(1L, 16909060L), configuration.sliceScope)
        assertEquals("mbsMulticast", configuration.communicationServiceType)
        assertEquals("0a0b", configuration.qoeReferenceId)
        assertEquals(listOf(QmcConfiguration.Range(10L, 90L)), configuration.ranges)
        assertTrue(configuration.hasLocationFilter)
        assertEquals(listOf("https://a\\.example/.*", "https://b\\.example/.*"), configuration.streamingSourceFilters)
    }

    @Test
    fun case_3d62c869471e_onlyTheMetricsAttributeIsRequired() {
        val configuration = QmcConfiguration.parse("""<QmcConfiguration xmlns="$ns" metrics="BufferLevel"/>""")!!
        assertNull(configuration.samplePercentage)
        assertNull(configuration.reportingInterval)
        assertNull(configuration.sliceScope)
        assertNull(configuration.communicationServiceType)
        assertTrue(configuration.ranges.isEmpty())
        assertTrue(configuration.streamingSourceFilters.isEmpty())
        assertNull(QmcConfiguration.parse("""<QmcConfiguration xmlns="$ns"/>"""))
    }

    @Test
    fun case_3d62c869471e_aDocumentThatIsNotAConfigurationOfTheSchemaIsRefused() {
        assertNull(QmcConfiguration.parse("""<Other xmlns="$ns" metrics="BufferLevel"/>"""))
        assertNull(QmcConfiguration.parse("""<QmcConfiguration xmlns="urn:other" metrics="BufferLevel"/>"""))
        assertNull(QmcConfiguration.parse("not xml"))
        // a value outside the enumeration of the communication service type
        assertNull(QmcConfiguration.parse("""<QmcConfiguration xmlns="$ns" metrics="BufferLevel" communicationServiceType="satellite"/>"""))
        // an attribute that is not an unsigned integer
        assertNull(QmcConfiguration.parse("""<QmcConfiguration xmlns="$ns" metrics="BufferLevel" sliceScope="1 -2"/>"""))
        assertNull(QmcConfiguration.parse("""<QmcConfiguration xmlns="$ns" metrics="BufferLevel" reportingInterval="soon"/>"""))
    }

    @Test
    fun case_3d62c869471e_aDocumentThatNamesAnExternalEntityIsRefused() {
        val xml = """<?xml version="1.0"?><!DOCTYPE c [<!ENTITY x SYSTEM "file:///etc/hostname">]><QmcConfiguration xmlns="$ns" metrics="&x;"/>"""
        assertNull(QmcConfiguration.parse(xml))
    }

    @Test
    fun case_dad7279cb50e_theContainerIsUncompressedAndReadAsTheDocument() {
        val configuration = QmcConfiguration.parseContainer(gzip(full), Access.NR)
        assertNotNull(configuration)
        assertEquals("mbsMulticast", configuration!!.communicationServiceType)
    }

    @Test
    fun case_dad7279cb50e_aContainerBeyondTheLargestSizeOfItsAccessIsRefused() {
        // TS 26.247 V19.1.0 clause L.1: 1000 bytes for UMTS and LTE, 8000 bytes for NR
        val padded = """<QmcConfiguration xmlns="$ns" metrics="BufferLevel">""" + "<!--" + java.util.Random(1).let { r -> (1..2000).map { ('a' + r.nextInt(26)) }.joinToString("") } + "-->" + "</QmcConfiguration>"
        val container = gzip(padded)
        assertTrue(container.size in 1001..8000)
        assertNull(QmcConfiguration.parseContainer(container, Access.UMTS_LTE))
        assertNotNull(QmcConfiguration.parseContainer(container, Access.NR))
    }

    @Test
    fun case_dad7279cb50e_aContainerThatIsNotGzipIsRefused() {
        assertNull(QmcConfiguration.parseContainer("<QmcConfiguration/>".toByteArray(), Access.NR))
        assertNull(QmcConfiguration.parseContainer(ByteArray(0), Access.NR))
    }

    @Test
    fun case_dad7279cb50e_aContainerThatExpandsBeyondTheBoundIsRefused() {
        val bomb = gzip("<QmcConfiguration xmlns=\"$ns\" metrics=\"x\"><!--" + "a".repeat(QmcConfiguration.MAX_DOCUMENT_CHARS + 1) + "--></QmcConfiguration>")
        assertTrue(bomb.size < 8000)
        assertNull(QmcConfiguration.parseContainer(bomb, Access.NR))
    }

    @Test
    fun case_ddd125c4ae38_theConfigurationOfTheCollectionJobIsADocumentOfClauseL2WithTheMetricsAttributeOnly() {
        val configuration = QmcConfiguration.parse(full)!!
        val job = configuration.jobConfigurationXml()
        assertTrue(job, job.contains("""metrics="BufferLevel(2000) AvgThroughput VrDeviceInformation""""))
        val again = QmcConfiguration.parse(job)!!
        assertEquals(configuration.metrics, again.metrics)
        assertNull(again.samplePercentage)
        assertNull(again.reportingInterval)
        assertNull(again.sliceScope)
        assertNull(again.communicationServiceType)
        assertNull(again.qoeReferenceId)
        assertTrue(again.ranges.isEmpty())
        assertTrue(again.streamingSourceFilters.isEmpty())
        assertTrue(!again.hasLocationFilter)
    }

    @Test
    fun case_ddd125c4ae38_theMetricsOfTheAttributeAreReadFromTheJobConfiguration() {
        val job = QmcConfiguration.parse(full)!!.jobConfigurationXml()
        assertEquals(
            listOf(Metrics.BUFFER_LEVEL, Metrics.AVG_THROUGHPUT, VrMetrics.VR_DEVICE_INFORMATION),
            QmcConfiguration.metricUrisOf(QmcConfiguration.parse(job)!!.metrics)
        )
    }

    @Test
    fun case_308dcc6117e3_aSliceScopeIsAListOfSnssaisInTheTwoFormsOfTheStandardisedEncoding() {
        // implementation choice (the specification is silent): an unsigned integer up to 255 is an SST; a larger one is the 32 bits of the SST and the SD
        val configuration = QmcConfiguration.parse(full)!!
        assertEquals(listOf(Snssai(1, null), Snssai(1, "020304")), configuration.sliceScopeSnssais())
    }

    @Test
    fun case_37633c7ca9a3_theConfigurationBecomesAMetricsReportingConfigurationOfTheSessionWithoutAReportingServer() {
        val client = QmcConfiguration.parse(full)!!.toClientConfiguration("ran-7")
        assertEquals("ran-7", client.metricsReportingConfigurationId)
        assertTrue(client.serverAddresses.isEmpty())
        assertEquals("urn:3GPP:ns:PSS:DASH:QM10", client.scheme)
        assertEquals(listOf(Metrics.BUFFER_LEVEL, Metrics.AVG_THROUGHPUT, VrMetrics.VR_DEVICE_INFORMATION), client.metrics)
        // the first parameter of a key is its interval in milliseconds, the configuration counts seconds
        assertEquals(2L, client.samplingPeriod)
        assertEquals(30L, client.reportingInterval)
        assertEquals(50.5f, client.samplePercentage!!, 0f)
        assertEquals(listOf("https://a\\.example/.*", "https://b\\.example/.*"), client.urlFilters)
        assertEquals(listOf(Snssai(1, null), Snssai(1, "020304")), client.sliceScope)
        assertEquals(10L, client.reportingStartOffset)
        assertEquals(90L, client.reportingDuration)
    }
}
