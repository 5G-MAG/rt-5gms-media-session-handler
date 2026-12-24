package com.fivegmag.a5gmsmediasessionhandler.network

import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response
import java.io.IOException

/**
 * The requests of reference point M5, with CAPIF supported: the Media Session Handler presents the access token that the CAPIF core function
 * issued to it (TS 26.501 clause 4.11.2.3) in the Authorization header (TS 33.122 Annex C.5), and it makes no M5 request without one: when the
 * CAPIF core function does not authenticate and authorise the API invoker, [CapifApiInvoker.accessToken] throws and nothing is sent to the Media AF.
 * The token replaces any Authorization header that the request has. When the Media AF says that the token is not valid (RFC 6750 clause 3.1:
 * 401 with error="invalid_token" in WWW-Authenticate) a fresh token is obtained and the request is repeated once (TS 33.122 Annex C.4.1).
 * Without an [invoker] (CAPIF not supported at M5) every request passes unchanged. Only the client of M5 has this interceptor.
 */
class CapifAuthorizationInterceptor : Interceptor {
    @Volatile
    var invoker: CapifApiInvoker? = null

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val capif = invoker ?: return chain.proceed(request)
        val aefApiRoot = CapifApiInvoker.aefApiRootOf(request.url.toString())
            ?: throw IOException("No access token can be requested for ${request.url.host}: the address does not name the ${CapifApiInvoker.MAF_SESSION_HANDLING_API_NAME} API")
        val response = chain.proceed(withToken(request, capif.accessToken(aefApiRoot)))
        if (!refusesTheToken(response) || request.body?.isOneShot() == true) return response
        response.close()
        return chain.proceed(withToken(request, capif.accessToken(aefApiRoot, renew = true)))
    }

    private fun withToken(request: Request, token: String): Request =
        request.newBuilder().header("Authorization", "Bearer $token").build()

    private fun refusesTheToken(response: Response): Boolean =
        response.code == 401 && response.header("WWW-Authenticate")?.contains("invalid_token") == true
}
