package com.fivegmag.a5gmsmediasessionhandler.network

import okhttp3.Call
import okhttp3.Request
import retrofit2.Retrofit

/**
 * Makes the requests of an M5 client cite the media delivery session that they belong to: every request carries the media delivery session
 * identifier in the HTTP header CMCD-Session with the key sid (see SessionIdentifierHeader). The identifier is read when the request is made, so
 * a client that outlives a media delivery session (the identifier is allocated again when a session starts) cites the current one; a request made
 * while there is none is sent as it is.
 */
class SessionCitingCallFactory(
    private val delegate: Call.Factory,
    private val mediaDeliverySessionId: () -> String?
) : Call.Factory {
    override fun newCall(request: Request): Call {
        val id = mediaDeliverySessionId() ?: return delegate.newCall(request)
        return delegate.newCall(request.newBuilder().header(SessionIdentifierHeader.NAME, SessionIdentifierHeader.value(id)).build())
    }
}

/** The same Retrofit instance, with its requests citing the media delivery session (see SessionCitingCallFactory) */
fun Retrofit.citingSession(mediaDeliverySessionId: () -> String?): Retrofit =
    newBuilder().callFactory(SessionCitingCallFactory(callFactory(), mediaDeliverySessionId)).build()
