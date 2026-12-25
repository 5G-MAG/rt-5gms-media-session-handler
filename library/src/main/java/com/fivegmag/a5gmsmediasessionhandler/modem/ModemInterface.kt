package com.fivegmag.a5gmsmediasessionhandler.modem

import android.util.Log
import com.fivegmag.a5gmsmediasessionhandler.controller.SliceId
import java.io.IOException

/**
 * The Media Session Handler's side of the UE modem for the RAN-based metrics reporting (TS 26.510 V19.2.0 clause 5.6.3): it switches on the
 * notices of the application level measurement configuration (+CAPPLEVMC for UMTS and LTE, +CAPPLEVMCNR for NR), hands each notice to
 * [onConfiguration], forwards the metrics reports and the Recording Session Indication with +CAPPLEVMR and +CAPPLEVMRNR, and asks which slices
 * the active PDU sessions use. All of it goes through the [ModemTransport] that is installed (see there for the vendor binding); [transport] is
 * looked up at each use so that a binding installed late is found.
 */
class ModemInterface(private val transport: () -> ModemTransport = { ModemTransports.current }) {
    companion object {
        const val TAG = "5GMS-ModemInterface"
    }

    /** Called with each notice of a configuration (or of its release) that the modem sends */
    var onConfiguration: ((ConfigurationNotice) -> Unit)? = null

    val available: Boolean get() = transport().available

    /** Switches the notices on and listens for them; the accesses whose command the modem accepted (none without a modem) */
    fun start(): Set<Access> {
        val modem = transport()
        if (!modem.available) return emptySet()
        val accepted = LinkedHashSet<Access>()
        modem.setUnsolicitedListener { line -> AtCommands.parseConfigurationNotices(line).forEach { onConfiguration?.invoke(it) } }
        for (access in Access.values()) {
            try {
                if (modem.execute(AtCommands.enableConfigurationNotice(access, true)).ok) accepted.add(access)
                else Log.i(TAG, "The modem does not accept ${access.configurationCommand}")
            } catch (e: IOException) {
                Log.w(TAG, "The modem cannot be reached: " + e.message)
                modem.setUnsolicitedListener(null)
                return emptySet()
            }
        }
        if (accepted.isEmpty()) modem.setUnsolicitedListener(null)
        return accepted
    }

    fun stop() {
        val modem = transport()
        modem.setUnsolicitedListener(null)
    }

    /**
     * Forwards a metrics report to the modem (TS 26.247 V19.1.0 clause L.1: "The interface towards the RRC signalling is handled by the AT command
     * +CAPPLEVMR for UMTS and LTE, and AT command +CAPPLEVMRNR for NR"); [container] is the gzip compressed report. True when the modem answered OK.
     */
    fun sendReport(access: Access, serviceType: Int, measConfigId: Int?, container: ByteArray): Boolean {
        val command = if (access == Access.NR) AtCommands.nrReport(measConfigId ?: return false, container) else AtCommands.lteReport(serviceType, container)
        return run(command)
    }

    /** The Recording Session Indication of an NR configuration: the session [started] or ended; it carries no report */
    fun sessionIndication(measConfigId: Int, started: Boolean): Boolean = run(AtCommands.nrSessionIndication(measConfigId, started))

    /** The slices of the active PDU sessions as the modem tells them; null when the modem cannot say */
    fun activeSlices(): List<SliceId>? {
        val modem = transport()
        if (!modem.available) return null
        return try {
            val response = modem.execute(AtCommands.ACTIVE_CONTEXTS)
            if (response.ok) AtCommands.parseActiveSlices(response.lines) else null
        } catch (e: IOException) {
            null
        }
    }

    private fun run(command: String): Boolean {
        val modem = transport()
        if (!modem.available) return false
        return try {
            modem.execute(command).ok
        } catch (e: IOException) {
            Log.w(TAG, "The modem cannot be reached: " + e.message)
            false
        }
    }
}
