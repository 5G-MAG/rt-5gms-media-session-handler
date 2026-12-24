package com.fivegmag.a5gmsmediasessionhandler.controller

/**
 * MBS-6, the client API of the MBSF Client as the Media Session Handler, the MBS-Aware Application, uses it (TS 26.502 V19.6.0 clauses 5.4 and 5.5).
 * The specification names no operation and no parameter list: it says that the MBS-Aware Application "invokes a client API exposed by the MBSF
 * Client at reference point MBS-6" to activate and to deactivate the MBS User Service Session, with the external service identifier as the way
 * to say which service. This interface has those two operations and nothing else. The announcement of the MBS User Service, which the
 * activation may carry instead, is not passed: the Service Access Information has only the external service identifier.
 *
 * An Android MBS Client implements this interface and is installed with [MbsClients.current]; until one exists the UE is not MBS-capable for the
 * Media Session Handler ([NoMbsClient] refuses the activation).
 */
interface MbsClient {
    /** Clause 5.5.2 of TS 26.502, step 11: activate the MBS User Service Session of the service; false when the MBS Client does not accept it */
    fun activateUserService(externalServiceId: String): Boolean

    /** Clause 5.5.3 of TS 26.502, step 14: deactivate the MBS User Service Session of the service */
    fun deactivateUserService(externalServiceId: String)
}

/** The MBS Client that the Media Session Handler invokes: set by the integrator of a device that has one */
object MbsClients {
    @Volatile
    var current: MbsClient = NoMbsClient
}

/** Used while the device has no MBS Client: the activation is refused, so the service is delivered over M4d alone */
object NoMbsClient : MbsClient {
    override fun activateUserService(externalServiceId: String): Boolean = false
    override fun deactivateUserService(externalServiceId: String) {}
}
