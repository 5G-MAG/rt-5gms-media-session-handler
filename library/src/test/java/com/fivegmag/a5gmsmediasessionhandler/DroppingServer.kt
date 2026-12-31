package com.fivegmag.a5gmsmediasessionhandler

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * A server that takes each request, holds it until the test lets it go and then closes the connection without an answer, so that the call fails while the test
 * decides what has changed meanwhile. It exists only in the tests.
 */
class DroppingServer : AutoCloseable {
    val requests = CopyOnWriteArrayList<String>()
    val release = CountDownLatch(1)
    private val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)

    init {
        server.createContext("/") { exchange ->
            requests.add(exchange.requestURI.path)
            exchange.requestBody.readBytes()
            release.await(20, TimeUnit.SECONDS)
            exchange.close()
        }
        // a held request must not block the others
        server.executor = Executors.newCachedThreadPool { r -> Thread(r).also { it.isDaemon = true } }
        server.start()
    }

    val baseUrl: String get() = "http://127.0.0.1:${server.address.port}/"

    fun waitForRequests(count: Int, millis: Long = 10_000) {
        val end = System.currentTimeMillis() + millis
        while (requests.size < count && System.currentTimeMillis() < end) Thread.sleep(20)
    }

    override fun close() = server.stop(0)
}
