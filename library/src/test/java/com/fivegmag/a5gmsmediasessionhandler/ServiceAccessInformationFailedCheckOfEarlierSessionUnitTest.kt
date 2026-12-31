package com.fivegmag.a5gmsmediasessionhandler

import android.os.Handler
import android.os.Messenger
import com.fivegmag.a5gmscommonlibrary.models.ServiceListEntry
import com.fivegmag.a5gmsmediasessionhandler.controller.ServiceAccessInformationController
import com.fivegmag.a5gmsmediasessionhandler.models.ClientSessionData
import com.fivegmag.a5gmsmediasessionhandler.models.ServiceAccessInformationSessionData
import com.fivegmag.a5gmsmediasessionhandler.network.IServiceAccessInformationApi
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.net.InetSocketAddress
import java.util.Properties
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The checks for updated Service Access Information (clause 5.3.2.3 of TS 26.510) belong to the media delivery session that armed them. A check that was sent
 * for a session and gets no answer (the connection breaks) must not go on checking for a session that has ended: the Media Session Handler no longer
 * maintains the properties of that session (clause 11.2.2.2). When the client has already begun another media delivery session by then, the failure of the
 * old check must not arm a second chain of checks for the old external service identifier on the new session. The Media AF double holds the check until
 * the test lets it go and then drops the connection, so that the order is fixed.
 */
class ServiceAccessInformationFailedCheckOfEarlierSessionUnitTest {
    /** A Media AF at M5 that answers the first request of a resource, holds the next one until the test lets it go and then closes the connection without an answer */
    private class DroppingAf : AutoCloseable {
        val requests = CopyOnWriteArrayList<String>()
        val release = CountDownLatch(1)
        val dropped = CountDownLatch(1)
        private val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)

        init {
            server.createContext("/") { exchange -> handle(exchange) }
            // the held request must not block the others
            server.executor = java.util.concurrent.Executors.newCachedThreadPool { r -> Thread(r).also { it.isDaemon = true } }
            server.start()
        }

        val baseUrl: String get() = "http://127.0.0.1:${server.address.port}/"

        private fun handle(exchange: HttpExchange) {
            val path = exchange.requestURI.path
            requests.add(path)
            val first = requests.count { it == path } == 1
            if (!first) {
                release.await(20, TimeUnit.SECONDS)
                exchange.close()
                dropped.countDown()
                return
            }
            val body = "{\"provisioningSessionId\":\"${path.substringAfterLast('/')}\"}".toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.responseHeaders.add("Cache-Control", if (path.endsWith("svc-A")) "max-age=1" else "max-age=3600")
            exchange.responseHeaders.add("ETag", "\"v1\"")
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }

        override fun close() = server.stop(0)
    }

    private val af = DroppingAf()
    private val calls = CallTracker()
    private val retrofitBuilder = Retrofit.Builder().addConverterFactory(GsonConverterFactory.create()).client(calls.client)
    private val sessions = HashMap<Int, ClientSessionData>()
    private val controller = ServiceAccessInformationController(sessions, retrofitBuilder)

    init {
        controller.initialize(Properties().apply { setProperty("defaultServiceAccessInformationTimerInterval", "3600") })
        sessions[1] = ClientSessionData(Messenger(null as Handler?))
        newSessionData()
    }

    private fun newSessionData() {
        sessions[1]!!.serviceAccessInformationSessionData = ServiceAccessInformationSessionData(
            api = retrofitBuilder.baseUrl(af.baseUrl).build().create(IServiceAccessInformationApi::class.java),
            m5BaseUrl = af.baseUrl
        )
    }

    @After
    fun stop() {
        controller.stopUpdateTimer(1)
        af.close()
        calls.close()
    }

    private fun waitFor(millis: Long, condition: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + millis
        while (!condition() && System.currentTimeMillis() < end) Thread.sleep(20)
        return condition()
    }

    // The check of session A is in flight when A ends and the client begins session B (another external service identifier). The check then fails. The failure belongs
    // to session A: it neither arms a second chain of checks on session B nor makes B check the Provisioning Session of A (clause 5.3.2.3, clause 11.2.2.2)
    @Test
    fun theFailureOfACheckOfAnEarlierSessionDoesNotArmASecondChainOfChecksOnTheNewSession() {
        runBlocking { controller.updateServiceAccessInformation(ServiceListEntry("svc-A", "content", null), 1) }
        assertNotNull(sessions[1]!!.serviceAccessInformationSessionData.requestTimer)
        // the check that falls due after the max-age of 1 s is in flight
        assertTrue("no check followed the retrieval", waitFor(8_000) { af.requests.count { it.endsWith("svc-A") } >= 2 })
        // session A ends and the client begins session B, whose own check is a long way off (max-age 3600)
        controller.resetClientSession(1)
        newSessionData()
        runBlocking { controller.updateServiceAccessInformation(ServiceListEntry("svc-B", "content", null), 1) }
        val timerOfB = sessions[1]!!.serviceAccessInformationSessionData.requestTimer
        assertNotNull(timerOfB)
        // now the check of session A fails
        af.release.countDown()
        assertTrue("the check of A was not dropped", af.dropped.await(10, TimeUnit.SECONDS))
        // (the HTTP client may repeat the request once on a connection that the server closed; the failure follows, and the callback has returned when no call is left)
        assertTrue("the failure of the check of A was not processed", calls.awaitIdle())
        assertSame("the failure of the check of the earlier session replaced the timer of the new session", timerOfB, sessions[1]!!.serviceAccessInformationSessionData.requestTimer)
    }
}
