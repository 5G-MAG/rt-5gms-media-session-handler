package com.fivegmag.a5gmsmediasessionhandler

import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * An HTTP client whose asynchronous calls are counted when they start and when they finish, callback included. A test that asserts that an answer or a failure
 * changed nothing waits with [idle] until every call has finished, so that the assertion is not made before the callback has run.
 */
class CallTracker : AutoCloseable {
    private val started = AtomicInteger()
    private val finished = AtomicInteger()
    private val executor = object : ThreadPoolExecutor(
        0, Int.MAX_VALUE, 60L, TimeUnit.SECONDS, SynchronousQueue<Runnable>(),
        { r -> Thread(r).also { it.isDaemon = true } }
    ) {
        override fun execute(command: Runnable) {
            started.incrementAndGet()
            super.execute(command)
        }

        override fun afterExecute(r: Runnable?, t: Throwable?) {
            finished.incrementAndGet()
        }
    }

    val client: OkHttpClient = OkHttpClient.Builder().dispatcher(Dispatcher(executor)).build()

    /** No asynchronous call is on its way: every call that was made has been answered or has failed, and its callback has returned */
    fun idle(): Boolean = started.get() == finished.get()

    /** Waits until [idle] or the time is over; true when idle */
    fun awaitIdle(millis: Long = 10_000): Boolean {
        val end = System.currentTimeMillis() + millis
        while (!idle() && System.currentTimeMillis() < end) Thread.sleep(10)
        return idle()
    }

    override fun close() {
        executor.shutdownNow()
    }
}
