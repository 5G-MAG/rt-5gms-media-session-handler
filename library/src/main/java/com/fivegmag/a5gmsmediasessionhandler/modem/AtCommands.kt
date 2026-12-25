package com.fivegmag.a5gmsmediasessionhandler.modem

import com.fivegmag.a5gmsmediasessionhandler.controller.SliceId

/**
 * The radio access that an application level measurement command belongs to (TS 27.007 V19.6.0 clauses 8.78, 8.79, 8.84 and 8.85): the commands
 * +CAPPLEVMC and +CAPPLEVMR are for UMTS and LTE, +CAPPLEVMCNR and +CAPPLEVMRNR for NR. The largest container of the configuration and of the
 * report are those of TS 26.247 V19.1.0 clause L.1 (the larger limit of a report of NR is for RRC segmentation).
 */
enum class Access(
    val configurationCommand: String,
    val reportCommand: String,
    val maxConfigurationOctets: Int,
    val maxReportOctets: Int,
    val maxSegmentedReportOctets: Int
) {
    UMTS_LTE("+CAPPLEVMC", "+CAPPLEVMR", 1000, 8000, 8000),
    NR("+CAPPLEVMCNR", "+CAPPLEVMRNR", 8000, 8000, 144000)
}

/**
 * One unsolicited result code of +CAPPLEVMC or +CAPPLEVMCNR: the configuration of an application level measurement, or its release.
 * [container] is the application level measurement configuration file (octets, a gzip stream as TS 26.247 clause L.1 says); [measConfigId] is
 * the identity of the configuration (NR only; null with NR means every configuration).
 */
data class ConfigurationNotice(
    val access: Access,
    val serviceType: Int?,
    val measConfigId: Int?,
    val stop: Boolean,
    val ranVisibleReleaseOnly: Boolean = false,
    val container: ByteArray? = null,
    val transmissionOfSessionStartEnd: Boolean? = null,
    val ranVisiblePeriodicity: Int? = null,
    val numberOfBufferLevelEntries: Int? = null,
    val reportPlayoutDelayForMediaStartup: Boolean? = null
) {
    override fun equals(other: Any?): Boolean = other is ConfigurationNotice && access == other.access && serviceType == other.serviceType &&
            measConfigId == other.measConfigId && stop == other.stop && ranVisibleReleaseOnly == other.ranVisibleReleaseOnly &&
            (container ?: ByteArray(0)).contentEquals(other.container ?: ByteArray(0)) &&
            transmissionOfSessionStartEnd == other.transmissionOfSessionStartEnd && ranVisiblePeriodicity == other.ranVisiblePeriodicity &&
            numberOfBufferLevelEntries == other.numberOfBufferLevelEntries && reportPlayoutDelayForMediaStartup == other.reportPlayoutDelayForMediaStartup

    override fun hashCode(): Int = listOf(access, serviceType, measConfigId, stop, container?.contentHashCode()).hashCode()
}

/**
 * The AT command strings and the parsing of the answers of TS 27.007 V19.6.0 that the RAN-based metrics reporting needs (TS 26.510 V19.2.0
 * clause 5.6.3, TS 26.247 V19.1.0 annex L.1). Octets travel as characters of ISO-8859-1 (see [ModemResponse]).
 *
 * Implementation choices (the specification is silent):
 *  - the syntax of the unsolicited result code of +CAPPLEVMCNR is a list of optional parameters; an absent optional parameter is an empty field, so every
 *    parameter has a fixed position (id, start-stop, release only, length, file, session start and end, periodicity, buffer level entries, playout
 *    delay, service type); the entries of the list are separated by carriage return and line feed;
 *  - the file of the configuration and the report are strings of octets: they are written and read as they are, by the length parameter, without quoting;
 *  - in +CAPPLEVMRNR an absent optional parameter group (the report, the PDU session list, the buffer level list) is one empty field and trailing empty
 *    fields are left out, so that the Recording Session Indication reads <id>,,,,<status>.
 */
object AtCommands {
    const val SERVICE_TYPE_STREAMING = 1

    fun enableConfigurationNotice(access: Access, enable: Boolean): String = "AT${access.configurationCommand}=${if (enable) 1 else 0}"

    private fun octets(container: ByteArray) = String(container, Charsets.ISO_8859_1)

    /** +CAPPLEVMR=<app-meas_service_type>,<app-meas_report_length>,<app-meas_report> (clause 8.79) */
    fun lteReport(serviceType: Int, container: ByteArray): String = "AT+CAPPLEVMR=$serviceType,${container.size},${octets(container)}"

    /** +CAPPLEVMRNR with the identity of the configuration and the report (clause 8.85): <meas_config_app_layer_id>,<app-meas_report_length>,<app-meas_report> */
    fun nrReport(measConfigId: Int, container: ByteArray): String = "AT+CAPPLEVMRNR=$measConfigId,${container.size},${octets(container)}"

    /** +CAPPLEVMRNR without a report, with <qoe_measurement_status> 0 (started) or 1 (ended): the Recording Session Indication of TS 26.247 clause L.1 */
    fun nrSessionIndication(measConfigId: Int, started: Boolean): String = "AT+CAPPLEVMRNR=$measConfigId,,,,${if (started) 0 else 1}"

    /** +CGCONTRDP without <cid>: the dynamic parameters of every active context, among them the S-NSSAI of its PDU session (TS 27.007 clause 10.1.23) */
    const val ACTIVE_CONTEXTS = "AT+CGCONTRDP"

    /** The notices in one unsolicited result code line; a line that is not one of +CAPPLEVMC or +CAPPLEVMCNR, or an entry that cannot be read, gives none */
    fun parseConfigurationNotices(line: String): List<ConfigurationNotice> {
        val trimmed = line.trimStart()
        return when {
            trimmed.startsWith("+CAPPLEVMCNR:") -> parseEntries(trimmed.substringAfter(':').removePrefix(" "), Access.NR)
            trimmed.startsWith("+CAPPLEVMC:") -> parseEntries(trimmed.substringAfter(':').removePrefix(" "), Access.UMTS_LTE)
            else -> emptyList()
        }
    }

    private class Reader(val text: String) {
        var i = 0
        fun atEnd() = i >= text.length

        /** The fields up to the next comma, carriage return or line feed (consumed when it is the comma) */
        fun field(): String? {
            if (i >= text.length) return null
            val start = i
            while (i < text.length && text[i] != ',' && text[i] != '\r' && text[i] != '\n') i++
            val value = text.substring(start, i)
            if (i < text.length && text[i] == ',') i++
            return value
        }

        /** Exactly [count] characters (an octet string by its length) and the comma that follows; null when the text is shorter */
        fun octets(count: Int): String? {
            if (count < 0 || i + count > text.length) return null
            val value = text.substring(i, i + count)
            i += count
            if (i < text.length && text[i] == ',') i++
            return value
        }

        fun endOfEntry() {
            while (i < text.length && (text[i] == '\r' || text[i] == '\n')) i++
            if (i < text.length && text[i] == ',') i++
        }
    }

    private fun parseEntries(payload: String, access: Access): List<ConfigurationNotice> {
        val reader = Reader(payload)
        val notices = ArrayList<ConfigurationNotice>()
        while (!reader.atEnd()) {
            val notice = parseEntry(reader, access) ?: return notices
            notices.add(notice)
            reader.endOfEntry()
        }
        return notices
    }

    private fun flag(value: String?): Boolean? = value?.trim()?.toIntOrNull()?.let { it == 1 }

    private fun parseEntry(reader: Reader, access: Access): ConfigurationNotice? {
        if (access == Access.UMTS_LTE) {
            // +CAPPLEVMC: <app-meas_service_type>,<start-stop_reporting>[,<app-meas_config_file_length>,<app-meas_config-file>]
            val type = reader.field()?.trim()?.toIntOrNull() ?: return null
            val stop = reader.field()?.trim()?.toIntOrNull() ?: return null
            val length = reader.field()?.trim()?.toIntOrNull()
            val file = if (length != null) reader.octets(length) ?: return null else null
            return ConfigurationNotice(access, type, null, stop == 1, container = file?.toByteArray(Charsets.ISO_8859_1))
        }
        // +CAPPLEVMCNR: <meas_config_app_layer_id>,<start-stop_measurement>,<ran_visible_release_only>,<length>,<file>,<session start-end>,<periodicity>,<entries>,<delay>,<type>
        val idField = reader.field()?.trim() ?: return null
        val id = if (idField.isEmpty()) null else idField.toIntOrNull() ?: return null
        val stop = flag(reader.field())
        val releaseOnly = reader.field()?.trim()?.toIntOrNull() == 0
        val length = reader.field()?.trim()?.toIntOrNull()
        val file = if (length != null) reader.octets(length) ?: return null else {
            // an empty length field has no file
            null
        }
        val transmission = flag(reader.field())
        val periodicity = reader.field()?.trim()?.toIntOrNull()
        val entries = reader.field()?.trim()?.toIntOrNull()
        val delay = flag(reader.field())
        val type = reader.field()?.trim()?.toIntOrNull()
        return ConfigurationNotice(
            access, type, id, stop == true, releaseOnly, file?.toByteArray(Charsets.ISO_8859_1), transmission, periodicity, entries, delay
        )
    }

    /** The S-NSSAI of each line of the answer to [ACTIVE_CONTEXTS] that has one, without the mapped values (TS 27.007 clause 10.1.1: SST, SD in hexadecimal separated by a dot) */
    fun parseActiveSlices(lines: List<String>): List<SliceId> {
        val slices = LinkedHashSet<SliceId>()
        for (line in lines) {
            if (!line.startsWith("+CGCONTRDP:")) continue
            val fields = splitFields(line.substringAfter(':'))
            // <cid>,<bearer_id>,<apn>,<local_addr and subnet_mask>,<gw_addr>,<DNS_prim_addr>,<DNS_sec_addr>,<P-CSCF_prim_addr>,<P-CSCF_sec_addr>,
            // <IM_CN_Signalling_Flag>,<LIPA_indication>,<IPv4_MTU>,<WLAN_Offload>,<Local_Addr_Ind>,<Non-IP_MTU>,<Serving_PLMN_rate_control_value>,
            // <Reliable_Data_Service>,<PS_Data_Off_Support>,<PDU_session_id>,<QFI>,<SSC_mode>,<S-NSSAI>: the 22nd parameter
            val value = fields.getOrNull(21)?.trim()?.trim('"') ?: continue
            if (value.isEmpty()) continue
            val slice = value.substringBefore(';').split('.')
            val sst = slice[0].toIntOrNull(16) ?: continue
            val sd = slice.getOrNull(1)?.toIntOrNull(16)
            slices.add(SliceId(sst, sd))
        }
        return slices.toList()
    }

    /** The fields of a line of parameters, in which a comma inside quotes does not separate */
    internal fun splitFields(text: String): List<String> {
        val fields = ArrayList<String>()
        val current = StringBuilder()
        var quoted = false
        for (c in text) {
            when {
                c == '"' -> { quoted = !quoted; current.append(c) }
                c == ',' && !quoted -> { fields.add(current.toString()); current.setLength(0) }
                else -> current.append(c)
            }
        }
        fields.add(current.toString())
        return fields
    }
}
