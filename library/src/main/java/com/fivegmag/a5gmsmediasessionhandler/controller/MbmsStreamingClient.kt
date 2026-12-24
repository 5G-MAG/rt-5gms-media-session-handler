package com.fivegmag.a5gmsmediasessionhandler.controller

/**
 * MBMS-API-C, the Streaming Service API of TS 26.347 V19.0.0 clause 6.3, as the Media Session Handler uses it: the Media Session Handler is the
 * MBMS-Aware Application that invokes the MBMS Client (clause 4.13 of TS 26.512: "invoked by the Media Session Handler via reference point
 * MBMS-API-C using the procedures defined in TS 26.347"). The methods are those of the logical API (the IDL of the specification is informative and
 * has no Android binding), with the notifications as a [Callback].
 *
 * An Android MBMS Client implements this interface and is installed with [MbmsClients.current]; until one exists the UE is not MBMS-capable for
 * the Media Session Handler: [NoMbmsClient] answers the registration with the result of an MBMS Client that is not available.
 */
interface MbmsStreamingClient {

    /** One service of getStreamingServices() (clause 6.3.3.4): the identifier and class, and the (media type, manifest URL) of its formats */
    data class StreamingServiceInfo(val serviceId: String, val serviceClass: String, val formats: List<Pair<String, String>>)

    /** The notifications of the MBMS Client that the Media Session Handler acts on (clauses 6.3.3.3, 6.2.3.23, 6.3.3.6, 6.3.3.8 and 6.3.3.12) */
    interface Callback {
        /** registerStreamingResponse(): [success] is the result code REGISTER_SUCCESS; the other codes (for example that no MBMS Client is available) are a failure */
        fun registerStreamingResponse(success: Boolean, message: String)

        /** addSAResponse(): [success] is the result code SUCCESS, the other code says that the SA file is invalid */
        fun addSAResponse(success: Boolean, message: String)

        fun streamingServiceListUpdate()

        fun serviceStarted(serviceId: String)

        fun streamingServiceError(serviceId: String, message: String)
    }

    /** Clause 6.3.3.2 */
    fun registerStreamingApp(appId: String, serviceClassList: List<String>, callback: Callback)

    /** Clause 6.2.3.22: [saFileLocation] is where the MBMS Client finds the service announcement file; null for the media type: the profile of the clause */
    fun addSA(saFileLocation: String, mimeType: String?)

    /** Clause 6.3.3.4 */
    fun getStreamingServices(): List<StreamingServiceInfo>

    /** Clause 6.3.3.7 */
    fun startStreamingService(serviceId: String)

    /** Clause 6.3.3.9 */
    fun stopStreamingService(serviceId: String)

    /** Clause 6.3.3.10 */
    fun deregisterStreamingApp()

    /**
     * Clause 6.3.3.14: [active] turns metrics collection on or off and [parameters] is the list of parameters that the MBMS Client shall collect; the
     * MBMS Client shall be in the ACTIVE state. Returns the endpoint URL that the MBMS Client provides in response and that the Media Session Handler
     * polls for the metrics reports (clause 6.3.3.14.4); null when it provides none. (Clause 6.3.3.14.2 lists the URL among the parameters of the
     * call and clause 6.3.3.14.4 says that the MBMS Client provides it in response: the call returns it.)
     */
    fun metricsCollection(active: Boolean, parameters: List<String>): String?
}

/** The MBMS Client that the Media Session Handler invokes: set by the integrator of a device that has one */
object MbmsClients {
    @Volatile
    var current: MbmsStreamingClient = NoMbmsClient
}

/** Used while the device has no MBMS Client: registration fails as clause 6.3.2.3 of TS 26.347 has it when the functions of the MBMS Client are not accessible */
object NoMbmsClient : MbmsStreamingClient {
    override fun registerStreamingApp(appId: String, serviceClassList: List<String>, callback: MbmsStreamingClient.Callback) {
        callback.registerStreamingResponse(false, "no MBMS Client is available on this device")
    }

    override fun addSA(saFileLocation: String, mimeType: String?) {}
    override fun getStreamingServices(): List<MbmsStreamingClient.StreamingServiceInfo> = emptyList()
    override fun startStreamingService(serviceId: String) {}
    override fun stopStreamingService(serviceId: String) {}
    override fun deregisterStreamingApp() {}
    override fun metricsCollection(active: Boolean, parameters: List<String>): String? = null
}
