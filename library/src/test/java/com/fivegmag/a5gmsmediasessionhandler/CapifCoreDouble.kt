package com.fivegmag.a5gmsmediasessionhandler

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsExchange
import com.sun.net.httpserver.HttpsParameters
import com.sun.net.httpserver.HttpsServer
import java.net.InetSocketAddress
import java.security.cert.X509Certificate
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A test double for the CAPIF core function at CAPIF-1e: a local HTTPS server (server certificate of the fixtures; a client certificate is
 * asked for and reported) that records the requests it receives and answers each with the response that the test has prepared for the method
 * and path. It refuses with 401 every request without a client certificate, except the onboarding (TS 29.222 clause 10.2). It answers nothing else. It exists only in the tests, and the API invoker is tested against it only.
 */
class CapifCoreDouble : AutoCloseable {
    data class Request(
        val method: String,
        /** path and query */
        val target: String,
        val authorization: String?,
        val contentType: String?,
        val body: String,
        /** the common name of the client certificate presented in the TLS handshake, null when the client presented none */
        val clientCertificateCn: String?
    ) {
        val path: String get() = target.substringBefore('?')
    }

    data class Response(val code: Int, val body: String? = null, val location: String? = null, val contentType: String = "application/json")

    companion object {
        const val ONBOARDING_PATH = "/api-invoker-management/v1/onboardedInvokers"
    }

    val requests = CopyOnWriteArrayList<Request>()
    private val responses = HashMap<String, Response>()
    private val once = HashMap<String, java.util.ArrayDeque<Response>>()
    private val server: HttpsServer = HttpsServer.create(InetSocketAddress("127.0.0.1", 0), 0)

    init {
        val context = CapifPki.serverContext()
        server.httpsConfigurator = object : HttpsConfigurator(context) {
            override fun configure(params: HttpsParameters) {
                val parameters = context.defaultSSLParameters
                parameters.wantClientAuth = true
                params.setSSLParameters(parameters)
            }
        }
        server.createContext("/") { exchange -> handle(exchange) }
        server.start()
    }

    /** The apiRoot of the CAPIF core function */
    val apiRoot: String get() = "https://127.0.0.1:${server.address.port}"

    fun answer(method: String, path: String, response: Response) {
        synchronized(responses) { responses["$method $path"] = response }
    }

    /** The response for the next request only; the answer prepared with [answer] (or 404) follows */
    fun answerOnce(method: String, path: String, response: Response) {
        synchronized(responses) { once.getOrPut("$method $path") { java.util.ArrayDeque() }.add(response) }
    }

    private fun handle(exchange: HttpExchange) {
        val body = exchange.requestBody.readBytes().toString(Charsets.UTF_8)
        val certificate = try {
            ((exchange as HttpsExchange).sslSession.peerCertificates.firstOrNull() as? X509Certificate)?.subjectX500Principal?.name
        } catch (e: javax.net.ssl.SSLPeerUnverifiedException) {
            null
        }
        val cn = certificate?.split(',')?.map { it.trim() }?.firstOrNull { it.startsWith("CN=") }?.removePrefix("CN=")
        val target = exchange.requestURI.rawPath + (exchange.requestURI.rawQuery?.let { "?$it" } ?: "")
        requests.add(Request(exchange.requestMethod, target, exchange.requestHeaders.getFirst("Authorization"), exchange.requestHeaders.getFirst("Content-Type"), body, cn))
        val key = "${exchange.requestMethod} ${exchange.requestURI.path}"
        // TS 29.222 clause 10.2: for the rest of the CAPIF APIs the TLS connection is established with certificate based mutual authentication
        val response = if (cn == null && exchange.requestURI.path != ONBOARDING_PATH) {
            Response(401, "{\"title\":\"Unauthorized\",\"detail\":\"a client certificate is required\"}", contentType = "application/problem+json")
        } else {
            synchronized(responses) { once[key]?.pollFirst() ?: responses[key] } ?: Response(404)
        }
        response.location?.let { exchange.responseHeaders.add("Location", it) }
        val bytes = (response.body ?: "").toByteArray()
        if (response.body != null) exchange.responseHeaders.add("Content-Type", response.contentType)
        exchange.sendResponseHeaders(response.code, if (bytes.isEmpty() || response.code == 204) -1 else bytes.size.toLong())
        if (bytes.isNotEmpty() && response.code != 204) exchange.responseBody.use { it.write(bytes) } else exchange.close()
    }

    override fun close() = server.stop(0)
}
