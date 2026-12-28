package com.fivegmag.a5gmsmediasessionhandler

import com.fivegmag.a5gmsmediasessionhandler.network.HeaderInterceptor
import com.sun.net.httpserver.HttpServer
import okhttp3.OkHttp
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetSocketAddress

/** TS 26.512 clause 6.2.3.2.2: the first element of the User-Agent at M5 is 5GMSMediaSessionHandler with the version of the specification */
class HeaderInterceptorUnitTest {
    /** The values of the User-Agent headers that a request with the given own User-Agent headers arrives with at a server */
    private fun userAgentsSeenFor(vararg ownUserAgents: String): List<String> {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        var seen: List<String> = emptyList()
        server.createContext("/") { exchange ->
            seen = exchange.requestHeaders["User-Agent"].orEmpty()
            exchange.sendResponseHeaders(204, -1)
            exchange.close()
        }
        server.start()
        try {
            val client = OkHttpClient.Builder().addInterceptor(HeaderInterceptor()).build()
            val request = Request.Builder().url("http://127.0.0.1:${server.address.port}/")
            ownUserAgents.forEach { request.addHeader("User-Agent", it) }
            client.newCall(request.build()).execute().close()
        } finally {
            server.stop(0)
        }
        return seen
    }

    @Test
    fun case_ad889ffe77c2_theUserAgentStartsWithTheMediaSessionHandlerTokenOfTheSpecificationVersion() {
        val seen = userAgentsSeenFor()
        assertEquals(1, seen.size)
        assertTrue(seen[0].startsWith("5GMSMediaSessionHandler/19.3.0 "))
        assertEquals(1, seen[0].split(" ").count { it.startsWith("5GMSMediaSessionHandler/") })
    }

    // the HTTP library follows the token, by its public version constant (not an internal class of OkHttp)
    @Test
    fun theTokenOfTheHttpLibraryFollowsTheMediaSessionHandlerToken() {
        val seen = userAgentsSeenFor()
        assertEquals("5GMSMediaSessionHandler/19.3.0 okhttp/${OkHttp.VERSION}", seen[0])
    }

    // an own User-Agent of the request is replaced, not added to
    @Test
    fun aUserAgentOfTheRequestIsReplacedByOneHeader() {
        val seen = userAgentsSeenFor("other/1.0", "another/2.0")
        assertEquals(1, seen.size)
        assertTrue(seen[0].startsWith("5GMSMediaSessionHandler/19.3.0 "))
        assertTrue(!seen[0].contains("other/1.0") && !seen[0].contains("another/2.0"))
    }
}
