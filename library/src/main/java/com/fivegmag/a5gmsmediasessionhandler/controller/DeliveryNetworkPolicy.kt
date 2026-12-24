package com.fivegmag.a5gmsmediasessionhandler.controller

import com.fivegmag.a5gmscommonlibrary.helpers.DeliveryNetworkPreferences

/**
 * The policy by which the Media Session Handler selects the delivery network of a hybrid unicast and MBS (or eMBMS) service. The specification says that
 * the delivery network is selected "according to reception conditions, user preferences or other policies" and leaves the detailed execution to the
 * implementation (clause 5.12.4.1 of TS 26.501, clause 4.14 of TS 26.512); implementation choice (the specification is silent):
 *  - the reception condition is that the service is available as an MBS User Service and the MBS Client accepts it (as before);
 *  - the user preference is one of [DeliveryNetworkPreferences] per client (the sender of the message SET_DELIVERY_NETWORK_PREFERENCE), AUTOMATIC
 *    unless the client or the configuration (property deliveryNetworkPreference) says otherwise: with AUTOMATIC the MBS User Service is used whenever it
 *    is available, with UNICAST it is never used.
 */
class DeliveryNetworkPolicy {
    private val lock = Any()
    private var default = DeliveryNetworkPreferences.AUTOMATIC
    private val preferences = HashMap<Int, String>()

    /** The preference of the client now: what it said, else the default */
    fun preferenceOf(clientId: Int): String = synchronized(lock) { preferences[clientId] ?: default }

    /** The client gave its preference; false (and nothing changes) when [preference] is not one of [DeliveryNetworkPreferences.ALL] */
    fun set(clientId: Int, preference: String?): Boolean {
        if (preference == null || preference !in DeliveryNetworkPreferences.ALL) return false
        synchronized(lock) { preferences[clientId] = preference }
        return true
    }

    /** The preference of the clients that gave none (the configuration); false (and nothing changes) when it is not one of the values */
    fun setDefault(preference: String?): Boolean {
        if (preference == null || preference !in DeliveryNetworkPreferences.ALL) return false
        synchronized(lock) { default = preference }
        return true
    }

    /** Whether the content of an MBS (or eMBMS) User Service may be used for the client: not when it prefers unicast */
    fun broadcastAllowed(clientId: Int): Boolean = preferenceOf(clientId) != DeliveryNetworkPreferences.UNICAST

    /** The client is gone (it unregistered): its preference ends with it */
    fun clientGone(clientId: Int) {
        synchronized(lock) { preferences.remove(clientId) }
    }

    fun reset() {
        synchronized(lock) {
            preferences.clear()
            default = DeliveryNetworkPreferences.AUTOMATIC
        }
    }
}
