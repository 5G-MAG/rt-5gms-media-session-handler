package com.fivegmag.a5gmsmediasessionhandler

import com.fivegmag.a5gmsmediasessionhandler.controller.EdgeEnablerClient
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The end of the channel that the notifications of an EAS discovery subscription arrive on (case 81b5b6e028a0 of ProjectTrackers issue 249): the channel is a
 * WebSocket that the EEC opened (clause 5.2.5.4 of TS 29.122, which names the WebSocket protocol of IETF RFC 6455), and the Edge Enabler Server can end
 * it as well as the EEC can. The WebSocket peer is a double.
 */
class EdgeNotificationChannelCloseUnitTest {
    private val socket = NotificationSocketDouble()
    private val client = EdgeEnablerClient(OkHttpClient(), "eec-1")

    @After
    fun stopServers() {
        socket.close()
    }

    // the closing handshake of the WebSocket protocol: the endpoint that gets the Close frame of the other answers with its own Close frame, or the
    // connection stays half closed (OkHttp does not answer for the listener: the listener has to close the WebSocket in onClosing)
    @Test
    fun case_81b5b6e028a0_aCloseOfTheEdgeEnablerServerIsAnsweredWithACloseOfTheEec() {
        client.openNotificationChannel(socket.uri) { }
        assertTrue(socket.awaitOpen())
        socket.closeFromServer()
        assertTrue(socket.awaitClosed())
    }
}
