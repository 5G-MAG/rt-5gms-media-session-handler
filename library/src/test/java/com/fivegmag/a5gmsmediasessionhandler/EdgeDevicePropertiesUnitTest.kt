package com.fivegmag.a5gmsmediasessionhandler

import com.fivegmag.a5gmsmediasessionhandler.controller.EdgeEnablerClient
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File
import java.util.Properties

/**
 * The properties of the device that the edge enabling of the Media Session Handler reads (case 81b5b6e028a0 of ProjectTrackers issue 249): a number that no
 * clause gives is a configuration option with a documented default that the operator of the device can override, so it is declared in the properties file
 * that the library ships, with the value that the code uses without it.
 */
class EdgeDevicePropertiesUnitTest {
    private fun shipped(): Properties = Properties().apply {
        File("src/main/assets/a5gmsmediasessionhandler.properties.xml").inputStream().use { loadFromXML(it) }
    }

    // the window of the duplicates and the interval of the PING frames of the channel of the notifications of the Edge Enabler Server (clause 5.2.5.4 of
    // TS 29.122 says a configurable time interval and periodic), in seconds
    @Test
    fun case_81b5b6e028a0_theNumbersOfTheNotificationChannelAreDeclaredInTheShippedPropertiesWithTheirDefaults() {
        val properties = shipped()
        assertEquals((EdgeEnablerClient.DEFAULT_DUPLICATE_WINDOW_MILLIS / 1000).toString(), properties.getProperty("edgeNotificationDuplicateInterval"))
        assertEquals((EdgeEnablerClient.DEFAULT_PING_INTERVAL_MILLIS / 1000).toString(), properties.getProperty("edgeNotificationPingInterval"))
    }
}
