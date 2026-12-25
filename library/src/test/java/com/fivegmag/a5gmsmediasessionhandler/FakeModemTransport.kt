package com.fivegmag.a5gmsmediasessionhandler

import com.fivegmag.a5gmsmediasessionhandler.modem.ModemResponse
import com.fivegmag.a5gmsmediasessionhandler.modem.ModemTransport
import java.io.IOException

/**
 * The test double of the modem: it records every command and answers from a script (the first answer whose prefix the command starts with,
 * else OK); [emit] makes the modem send an unsolicited result code. A vendor binding takes the place of this class on a device.
 */
class FakeModemTransport : ModemTransport {
    val commands = ArrayList<String>()
    val answers = LinkedHashMap<String, ModemResponse>()
    var reachable = true
    private var listener: ((String) -> Unit)? = null

    override val available: Boolean get() = reachable

    override fun execute(command: String): ModemResponse {
        if (!reachable) throw IOException("the modem is not reachable")
        commands.add(command)
        return answers.entries.firstOrNull { command.startsWith(it.key) }?.value ?: ModemResponse.ok()
    }

    override fun setUnsolicitedListener(listener: ((String) -> Unit)?) {
        this.listener = listener
    }

    val hasListener: Boolean get() = listener != null

    fun emit(line: String) {
        listener?.invoke(line)
    }
}
