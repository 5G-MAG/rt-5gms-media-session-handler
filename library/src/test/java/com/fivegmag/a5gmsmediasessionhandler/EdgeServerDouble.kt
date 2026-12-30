package com.fivegmag.a5gmsmediasessionhandler

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A test double for the Edge Configuration Server and the Edge Enabler Server: a local HTTP server that records the requests it receives and
 * answers each with the response that the test has prepared for the method and path. It exists only in the tests.
 */
class EdgeServerDouble : AutoCloseable {
    data class Request(val method: String, val path: String, val contentType: String?, val body: String)
    data class Response(val code: Int, val body: String? = null, val location: String? = null)

    val requests = CopyOnWriteArrayList<Request>()
    private val responses = HashMap<String, Response>()
    private val once = HashMap<String, java.util.ArrayDeque<Response>>()
    /** Called with each request on the thread of the server before it is answered: for a test that makes something happen while a call is in progress */
    @Volatile
    var onRequest: (Request) -> Unit = {}

    private val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)

    init {
        server.createContext("/") { exchange -> handle(exchange) }
        server.start()
    }

    /** The apiRoot of the server */
    val apiRoot: String get() = "http://127.0.0.1:${server.address.port}"

    fun answer(method: String, path: String, response: Response) {
        responses["$method $path"] = response
    }

    /** The response for the first request only; the answer prepared with [answer] (or 404) follows */
    fun answerOnce(method: String, path: String, response: Response) {
        once.getOrPut("$method $path") { java.util.ArrayDeque() }.add(response)
    }

    private fun handle(exchange: HttpExchange) {
        val body = exchange.requestBody.readBytes().toString(Charsets.UTF_8)
        val received = Request(exchange.requestMethod, exchange.requestURI.path, exchange.requestHeaders.getFirst("Content-Type"), body)
        requests.add(received)
        onRequest(received)
        val key = "${exchange.requestMethod} ${exchange.requestURI.path}"
        val response = once[key]?.pollFirst() ?: responses[key] ?: Response(404)
        response.location?.let { exchange.responseHeaders.add("Location", it) }
        val bytes = (response.body ?: "").toByteArray()
        if (response.body != null) exchange.responseHeaders.add("Content-Type", "application/json")
        exchange.sendResponseHeaders(response.code, if (bytes.isEmpty() || response.code == 204) -1 else bytes.size.toLong())
        if (bytes.isNotEmpty() && response.code != 204) exchange.responseBody.use { it.write(bytes) } else exchange.close()
    }

    override fun close() = server.stop(0)
}
