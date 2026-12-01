package com.fivegmag.a5gmsmediasessionhandler.network

import com.fivegmag.a5gmscommonlibrary.helpers.UserAgentTokens
import okhttp3.Interceptor
import okhttp3.OkHttp
import okhttp3.Response

/** The User-Agent of M5: the token of the Media Session Handler, then the HTTP library (the public OkHttp.VERSION; the former okhttp3.internal.Version.userAgent() is not in OkHttp 4.x) */
class HeaderInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response = chain.run {
        proceed(
            request()
                .newBuilder()
                .removeHeader("User-Agent")
                .addHeader("User-Agent", "${UserAgentTokens.FIVE_G_MS_MEDIA_SESSION_HANDLER} okhttp/${OkHttp.VERSION}")
                .build()
        )
    }
}