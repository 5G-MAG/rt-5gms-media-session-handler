package com.fivegmag.a5gmsmediasessionhandler

import com.fivegmag.a5gmsmediasessionhandler.controller.MbmsStreamingClient

/**
 * An MBMS Client for the tests: it records the invocations of MBMS-API-C and answers them as the test has set it up, at once (the notifications
 * come from the call). It exists only in the tests.
 */
class FakeMbmsClient : MbmsStreamingClient {
    val calls = ArrayList<String>()
    var registerSucceeds = true
    var saValid = true
    var services = listOf(MbmsStreamingClient.StreamingServiceInfo("svc-1", "class", listOf("application/dash+xml" to "http://127.0.0.1/m.mpd")))
    private var callback: MbmsStreamingClient.Callback? = null

    override fun registerStreamingApp(appId: String, serviceClassList: List<String>, callback: MbmsStreamingClient.Callback) {
        calls.add("registerStreamingApp($appId, $serviceClassList)")
        this.callback = callback
        callback.registerStreamingResponse(registerSucceeds, if (registerSucceeds) "" else "no MBMS Client")
    }

    override fun addSA(saFileLocation: String, mimeType: String?) {
        calls.add("addSA($saFileLocation, $mimeType)")
        callback!!.addSAResponse(saValid, if (saValid) "" else "SA_FILE_INVALID")
    }

    override fun getStreamingServices(): List<MbmsStreamingClient.StreamingServiceInfo> {
        calls.add("getStreamingServices")
        return services
    }

    override fun startStreamingService(serviceId: String) {
        calls.add("startStreamingService($serviceId)")
        callback!!.serviceStarted(serviceId)
    }

    override fun stopStreamingService(serviceId: String) {
        calls.add("stopStreamingService($serviceId)")
    }

    override fun deregisterStreamingApp() {
        calls.add("deregisterStreamingApp")
    }

    fun names() = calls.map { it.substringBefore('(') }
}
