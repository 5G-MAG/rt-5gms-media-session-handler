package com.fivegmag.a5gmsmediasessionhandler.modem

import com.fivegmag.a5gmsmediasessionhandler.controller.SliceId
import org.w3c.dom.Element
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.StringWriter
import java.util.zip.GZIPOutputStream
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.transform.OutputKeys
import javax.xml.transform.TransformerFactory
import javax.xml.transform.dom.DOMSource
import javax.xml.transform.stream.StreamResult

/**
 * The metrics report on its way to the modem (TS 26.247 V19.1.0 clause L.1 and clause 10.6.2): the XML report is completed with the qoeReferenceId of the
 * configuration, a recordingSessionId and the slice that carries the media streaming, and compressed with gzip into the octet string container.
 *
 * Implementation choice (the specification is silent): a report whose container would be larger than the largest size of the access is not sent
 * ("The behaviour if the compressed data is larger than the maximum container size is unspecified in this version of the specification.").
 */
object QmcReport {
    private const val EVEX = "urn:3gpp:metadata:2024:PSS:SupplementalEventExposureReportingFields"

    /** The gzip compressed report; null when it exceeds the largest container of the access (with RRC segmentation: the larger one of NR) */
    fun container(report: String, access: Access, rrcSegmentation: Boolean): ByteArray? {
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { it.write(report.toByteArray(Charsets.UTF_8)) }
        val limit = if (rrcSegmentation) access.maxSegmentedReportOctets else access.maxReportOctets
        return out.toByteArray().takeIf { it.size <= limit }
    }

    /** The recordingSessionId as the two bytes of [random], in hexadecimal digits (type hexBinary of the schema) */
    fun recordingSessionIdOf(random: Int): String = "%04x".format(random and 0xFFFF)

    /**
     * Each QoeReport of the report gets the recordingSessionId, the qoeReferenceId when the configuration has one and, when [slice] is known, a
     * SliceInfo element placed where the schema has it (before DNN and Locations, else before the last delimiter). A text that is not a report is given back as it is.
     */
    fun complete(report: String, qoeReferenceId: String?, recordingSessionId: String, slice: SliceId?): String {
        return try {
            val factory = DocumentBuilderFactory.newInstance()
            factory.isNamespaceAware = true
            val document = factory.newDocumentBuilder().parse(ByteArrayInputStream(report.toByteArray(Charsets.UTF_8)))
            val reports = document.getElementsByTagNameNS("*", "QoeReport")
            if (reports.length == 0) return report
            for (i in 0 until reports.length) {
                val element = reports.item(i) as Element
                element.setAttribute("recordingSessionId", recordingSessionId)
                if (qoeReferenceId != null) element.setAttribute("qoeReferenceId", qoeReferenceId)
                if (slice != null && element.getElementsByTagNameNS(EVEX, "SliceInfo").length == 0) {
                    val info = document.createElementNS(EVEX, "evex:SliceInfo")
                    info.setAttribute("sst", slice.sst.toString())
                    slice.sd?.let { info.setAttribute("sd", "%06x".format(it)) }
                    element.insertBefore(info, placeOfSliceInfo(element))
                }
            }
            val transformer = TransformerFactory.newInstance().newTransformer()
            transformer.setOutputProperty(OutputKeys.ENCODING, "UTF-8")
            val writer = StringWriter()
            transformer.transform(DOMSource(document), StreamResult(writer))
            writer.toString()
        } catch (e: Exception) {
            report
        }
    }

    private fun placeOfSliceInfo(report: Element): org.w3c.dom.Node? {
        var lastDelimiter: org.w3c.dom.Node? = null
        var child = report.firstChild
        while (child != null) {
            if (child is Element) {
                if (child.localName == "DNN" || child.localName == "Locations") return child
                if (child.localName == "delimiter") lastDelimiter = child
            }
            child = child.nextSibling
        }
        return lastDelimiter
    }
}
