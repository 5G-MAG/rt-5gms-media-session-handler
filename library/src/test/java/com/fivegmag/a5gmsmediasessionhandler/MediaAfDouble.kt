package com.fivegmag.a5gmsmediasessionhandler

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A test double for the Media AF at reference point M5: a local HTTP server that records the requests it receives and answers each with the
 * response that the test has prepared for the method and path. It exists only in the tests.
 */
class MediaAfDouble : AutoCloseable {
    data class Request(val method: String, val path: String, val authorization: String?, val contentType: String?, val body: String, val ifMatch: String? = null, val cmcdSession: String? = null, val ifNoneMatch: String? = null, val ifModifiedSince: String? = null)
    data class Response(val code: Int, val body: String? = null, val location: String? = null, val wwwAuthenticate: String? = null, val retryAfter: String? = null, val headers: Map<String, String> = emptyMap(), val gate: java.util.concurrent.CountDownLatch? = null)

    val requests = CopyOnWriteArrayList<Request>()
    private val responses = HashMap<String, Response>()
    private val queued = HashMap<String, ArrayDeque<Response>>()
    private val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)

    init {
        server.createContext("/") { exchange -> handle(exchange) }
        server.start()
    }

    /** The base URL of the Service Access Information's serverAddresses form */
    val baseUrl: String get() = "http://127.0.0.1:${server.address.port}/3gpp-maf-session-handling/v1/"

    /** The apiRoot of the Media AF, which is also the apiRoot of its AEF_Security_API */
    val apiRoot: String get() = "http://127.0.0.1:${server.address.port}"

    /** Answers the requests of the method and of the whole path (an API of the same AF other than Maf_SessionHandling) */
    fun answerPath(method: String, path: String, response: Response) {
        responses["$method $path"] = response
    }

    fun answer(method: String, pathSuffix: String, response: Response) {
        responses["$method /3gpp-maf-session-handling/v1/$pathSuffix"] = response
    }

    /** Answers the next request of the method and path with this response, before the one that answer() set */
    fun answerOnce(method: String, pathSuffix: String, response: Response) {
        queued.getOrPut("$method /3gpp-maf-session-handling/v1/$pathSuffix") { ArrayDeque() }.addLast(response)
    }

    private fun handle(exchange: HttpExchange) {
        val body = exchange.requestBody.readBytes().toString(Charsets.UTF_8)
        val path = exchange.requestURI.path
        requests.add(
            Request(exchange.requestMethod, path, exchange.requestHeaders.getFirst("Authorization"), exchange.requestHeaders.getFirst("Content-Type"), body, exchange.requestHeaders.getFirst("If-Match"), exchange.requestHeaders.getFirst("CMCD-Session"),
                exchange.requestHeaders.getFirst("If-None-Match"), exchange.requestHeaders.getFirst("If-Modified-Since"))
        )
        val key = "${exchange.requestMethod} $path"
        val response = synchronized(queued) { queued[key]?.removeFirstOrNull() } ?: responses[key] ?: Response(404)
        // a response with a gate is held until the test opens it: the request is in flight meanwhile
        response.gate?.await(20, java.util.concurrent.TimeUnit.SECONDS)
        response.location?.let { exchange.responseHeaders.add("Location", it) }
        response.wwwAuthenticate?.let { exchange.responseHeaders.add("WWW-Authenticate", it) }
        response.retryAfter?.let { exchange.responseHeaders.add("Retry-After", it) }
        response.headers.forEach { (name, value) -> exchange.responseHeaders.add(name, value) }
        val bytes = (response.body ?: "").toByteArray()
        if (response.body != null) exchange.responseHeaders.add("Content-Type", "application/json")
        exchange.sendResponseHeaders(response.code, if (bytes.isEmpty() || response.code == 204) -1 else bytes.size.toLong())
        if (bytes.isNotEmpty() && response.code != 204) exchange.responseBody.use { it.write(bytes) } else exchange.close()
    }

    override fun close() = server.stop(0)
}
