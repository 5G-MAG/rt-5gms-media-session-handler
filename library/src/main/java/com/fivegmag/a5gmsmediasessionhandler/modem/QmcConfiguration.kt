package com.fivegmag.a5gmsmediasessionhandler.modem

import com.fivegmag.a5gmscommonlibrary.helpers.MetricReportingSchemes
import com.fivegmag.a5gmscommonlibrary.helpers.VrMetrics
import com.fivegmag.a5gmscommonlibrary.models.ClientMetricsReportingConfiguration
import com.fivegmag.a5gmscommonlibrary.models.Snssai
import com.fivegmag.a5gmsmediasessionhandler.controller.ManifestMetricsConfiguration
import org.w3c.dom.Element
import java.io.ByteArrayInputStream
import java.util.zip.GZIPInputStream
import javax.xml.parsers.DocumentBuilderFactory

/**
 * The QoE configuration that the RAN delivers (QMC, TS 26.247 V19.1.0 annex L): the container of the configuration is a gzip stream
 * that holds an XML document of the schema of clause L.2 (element QmcConfiguration of the namespace urn:3GPP:ns:PSS:DASH:QMC14).
 *
 * Implementation choices (the specification is silent):
 *  - the unit of Range@startTime, an unsigned integer in the schema, is the second, counted from the start of the media delivery session;
 *  - an unsigned integer of sliceScope is an S-NSSAI as the 8 bits of an SST (up to 255) or the 32 bits of the SST (high octet) and the SD (see [sliceScopeSnssais]);
 *  - a document that does not follow the schema in an attribute that the Media Session Handler reads is refused as a whole;
 *  - the content of LocationFilter is not evaluated (the RAN applies the geographic constraint before it sends the configuration: step 4 of
 *    TS 26.501 clause 5.5.2); [hasLocationFilter] only says that one was there;
 *  - the decompressed document may not exceed [MAX_DOCUMENT_CHARS] octets.
 */
data class QmcConfiguration(
    val metrics: String,
    val samplePercentage: Double? = null,
    val reportingInterval: Long? = null,
    val sliceScope: List<Long>? = null,
    val communicationServiceType: String? = null,
    val qoeReferenceId: String? = null,
    val ranges: List<Range> = emptyList(),
    val hasLocationFilter: Boolean = false,
    val streamingSourceFilters: List<String> = emptyList()
) {
    /** A Range element: start in seconds from the start of the session (null: from the start) and duration in seconds (null: to the end) */
    data class Range(val startSeconds: Long?, val durationSeconds: Long?)

    companion object {
        const val NAMESPACE = "urn:3GPP:ns:PSS:DASH:QMC14"
        const val MAX_DOCUMENT_CHARS = 262144
        const val UNICAST = "unicast"
        const val MBS_MULTICAST = "mbsMulticast"
        const val MBS_BROADCAST = "mbsBroadcast"
        private val COMMUNICATION_SERVICE_TYPES = setOf(UNICAST, MBS_MULTICAST, MBS_BROADCAST)
        private const val MAX_UNSIGNED_INT = 4294967295L

        /** The configuration in a container of the access; null when the container is too large for the access, is not gzip, is too large when uncompressed or is not a configuration */
        fun parseContainer(container: ByteArray, access: Access): QmcConfiguration? {
            if (container.isEmpty() || container.size > access.maxConfigurationOctets) return null
            val document = try {
                GZIPInputStream(ByteArrayInputStream(container)).use { input ->
                    val out = java.io.ByteArrayOutputStream()
                    val buffer = ByteArray(4096)
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        out.write(buffer, 0, n)
                        if (out.size() > MAX_DOCUMENT_CHARS) return null
                    }
                    out.toString(Charsets.UTF_8.name())
                }
            } catch (e: java.io.IOException) {
                return null
            }
            return parse(document)
        }

        /** The configuration in a document of clause L.2; null when it is not one */
        fun parse(xml: String): QmcConfiguration? {
            // a configuration is data from the network: no document type, so no external entity
            if (xml.contains("<!DOCTYPE") || xml.contains("<!ENTITY")) return null
            return try {
                val factory = DocumentBuilderFactory.newInstance()
                factory.isNamespaceAware = true
                try {
                    factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
                } catch (_: Exception) {
                    // the parser of Android does not offer the feature and does not resolve external entities
                }
                val root = factory.newDocumentBuilder().parse(ByteArrayInputStream(xml.toByteArray(Charsets.UTF_8))).documentElement
                if (root.localName != "QmcConfiguration" || root.namespaceURI != NAMESPACE) return null
                read(root)
            } catch (e: Exception) {
                null
            }
        }

        private fun read(root: Element): QmcConfiguration? {
            val metrics = root.getAttribute("metrics").trim()
            if (metrics.isEmpty()) return null
            val samplePercentage = if (root.hasAttribute("samplePercentage")) root.getAttribute("samplePercentage").trim().toDoubleOrNull() ?: return null else null
            val reportingInterval = if (root.hasAttribute("reportingInterval")) unsigned(root.getAttribute("reportingInterval")) ?: return null else null
            val sliceScope = if (root.hasAttribute("sliceScope")) {
                root.getAttribute("sliceScope").trim().split(Regex("\\s+")).filter { it.isNotEmpty() }.map { unsigned(it) ?: return null }
            } else null
            val type = if (root.hasAttribute("communicationServiceType")) root.getAttribute("communicationServiceType").trim().takeIf { it in COMMUNICATION_SERVICE_TYPES } ?: return null else null
            val reference = if (root.hasAttribute("qoeReferenceId")) root.getAttribute("qoeReferenceId").trim().takeIf { it.length % 2 == 0 && it.all { c -> c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F' } } ?: return null else null
            val ranges = ArrayList<Range>()
            val filters = ArrayList<String>()
            var location = false
            val children = root.childNodes
            for (i in 0 until children.length) {
                val child = children.item(i) as? Element ?: continue
                when (child.localName) {
                    "Range" -> {
                        val start = if (child.hasAttribute("startTime")) unsigned(child.getAttribute("startTime")) ?: return null else null
                        val duration = ManifestMetricsConfiguration.parseDurationSeconds(child.getAttribute("duration")) ?: return null
                        ranges.add(Range(start, duration))
                    }
                    "LocationFilter" -> location = true
                    "StreamingSourceFilter" -> filters.add(child.getAttribute("streamingSource").takeIf { it.isNotEmpty() } ?: return null)
                }
            }
            return QmcConfiguration(metrics, samplePercentage, reportingInterval, sliceScope, type, reference, ranges, location, filters)
        }

        private fun unsigned(value: String): Long? = value.trim().toLongOrNull()?.takeIf { it in 0..MAX_UNSIGNED_INT }

        /** The metrics of a metrics attribute as the identifiers of the vocabularies (TS 26.512 annex E): a key of TS 26.118 clause 9.3 is of the VR vocabulary, the others are of QM10 */
        fun metricUrisOf(metrics: String): List<String> = metrics.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }.map {
            val key = it.substringBefore('(')
            if (key in VrMetrics.KEYS) "${VrMetrics.NAMESPACE}#$key" else "${MetricReportingSchemes.THREE_GPP_DASH_METRIC_REPORTING}#$key"
        }

        /** The sampling period in whole seconds: the first parameter of a key is its interval in milliseconds (clause 10.2 of TS 26.247), one second without one */
        fun samplingPeriodSeconds(metrics: String): Long {
            val ms = Regex("\\((\\d+)").find(metrics)?.groupValues?.get(1)?.toLongOrNull() ?: 1000L
            return (ms + 999L) / 1000L
        }
    }

    /**
     * The configuration of the metrics collection job: a document of the schema of clause L.2 in which only the attribute metrics is set
     * (TS 26.510 V19.2.0 clause 5.6.3).
     */
    fun jobConfigurationXml(): String =
        "<?xml version=\"1.0\" encoding=\"UTF-8\"?><QmcConfiguration xmlns=\"$NAMESPACE\" metrics=\"${escape(metrics)}\"/>"

    private fun escape(text: String) = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

    /** The slices of sliceScope; null without a slice scope */
    fun sliceScopeSnssais(): List<Snssai>? = sliceScope?.map {
        if (it <= 255) Snssai(it.toInt(), null) else Snssai(((it shr 24) and 0xFF).toInt(), "%06x".format(it and 0xFFFFFF))
    }

    /** The configuration as the metrics reporting configuration of a session that the reporting controllers work with; it has no reporting server, its reports go to the modem */
    fun toClientConfiguration(id: String): ClientMetricsReportingConfiguration {
        var start: Long? = null
        var end: Long? = null
        var openEnd = false
        for (range in ranges) {
            val s = range.startSeconds ?: 0L
            start = if (start == null) s else minOf(start, s)
            if (range.durationSeconds == null) openEnd = true else end = maxOf(end ?: Long.MIN_VALUE, s + range.durationSeconds)
        }
        return ClientMetricsReportingConfiguration(
            metricsReportingConfigurationId = id,
            serverAddresses = ArrayList(),
            scheme = MetricReportingSchemes.THREE_GPP_DASH_METRIC_REPORTING,
            dataNetworkName = null,
            reportingInterval = reportingInterval,
            samplePercentage = samplePercentage?.toFloat(),
            urlFilters = streamingSourceFilters.takeIf { it.isNotEmpty() }?.let { ArrayList(it) },
            samplingPeriod = samplingPeriodSeconds(metrics),
            metrics = ArrayList(metricUrisOf(metrics)),
            sliceScope = sliceScopeSnssais()?.let { ArrayList(it) },
            reportingStartOffset = start,
            reportingDuration = if (start == null || openEnd || end == null) null else end - start
        )
    }
}
