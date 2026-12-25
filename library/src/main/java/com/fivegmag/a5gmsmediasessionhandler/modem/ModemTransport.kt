package com.fivegmag.a5gmsmediasessionhandler.modem

import java.io.IOException

/**
 * What the modem answered to one AT command: the lines of information text and the final result code ("OK", "ERROR" or "+CME ERROR: <err>").
 * A line is text in which every character is one octet (ISO-8859-1), because some parameters of the commands of the Media Session Handler are
 * strings of octets that "shall not be subject to conventional character conversion as per +CSCS" (TS 27.007 V19.6.0 clause 8.78).
 */
data class ModemResponse(val lines: List<String>, val finalResult: String) {
    val ok: Boolean get() = finalResult == "OK"

    /** The number of +CME ERROR: <err>, null for any other final result code */
    val cmeError: Int? get() = if (finalResult.startsWith("+CME ERROR:")) finalResult.substringAfter(':').trim().toIntOrNull() else null

    companion object {
        fun ok(vararg lines: String) = ModemResponse(lines.toList(), "OK")
        fun error() = ModemResponse(emptyList(), "ERROR")
    }
}

/**
 * The place where the Media Session Handler reaches the UE modem. Android gives an application no interface for AT commands, so how a command
 * gets to the modem and how an unsolicited result code gets back is an implementation choice (the specification is silent): the
 * Media Session Handler only talks to this interface.
 *
 * The VENDOR BINDING goes here: the maker of a device, or the integrator of a build that has a privileged path to the modem (the radio
 * interface layer of the platform, a system service of the vendor, a modem diagnostic port), implements [ModemTransport] and installs it with
 * `ModemTransports.current = MyVendorTransport()` before the service of the Media Session Handler is created. Without one, [NoModemTransport]
 * is in place and the RAN-based metrics reporting stays off. A test double is FakeModemTransport of the unit tests.
 */
interface ModemTransport {
    /** False when no modem can be reached; the Media Session Handler then does not use the RAN-based metrics reporting */
    val available: Boolean get() = true

    /** Sends one AT command line (without the terminating carriage return) and returns the answer; throws [IOException] when the modem cannot be reached */
    @Throws(IOException::class)
    fun execute(command: String): ModemResponse

    /** Where the transport hands each unsolicited result code (a line that starts with "+") that the modem sends; null removes the listener */
    fun setUnsolicitedListener(listener: ((String) -> Unit)?)
}

/** The transport of a device without a binding for the modem: nothing can be sent and nothing arrives */
object NoModemTransport : ModemTransport {
    override val available: Boolean = false
    override fun execute(command: String): ModemResponse = throw IOException("no modem transport is installed")
    override fun setUnsolicitedListener(listener: ((String) -> Unit)?) {}
}

/** The installed transport (see [ModemTransport]); replaced by the vendor binding and by the tests */
object ModemTransports {
    @Volatile
    var current: ModemTransport = NoModemTransport
}
