package com.fivegmag.a5gmsmediasessionhandler.controller

import android.util.Log
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * MBS-6, the client API of the MBSF Client as the Media Session Handler, the MBS-Aware Application, uses it (TS 26.502 V19.6.0 clauses 5.4 and 5.5).
 * The specification names no operation and no parameter list: it says that the MBS-Aware Application "invokes a client API exposed by the MBSF
 * Client at reference point MBS-6" to activate and to deactivate the MBS User Service Session, with the external service identifier as the way
 * to say which service. This interface has those two operations and nothing else. The announcement of the MBS User Service, which the
 * activation may carry instead, is not passed: the Service Access Information has only the external service identifier.
 *
 * An Android MBS Client implements this interface and is installed with [MbsClients.current]; until one exists the UE is not MBS-capable for the
 * Media Session Handler ([NoMbsClient] refuses the activation).
 */
interface MbsClient {
    /** Clause 5.5.2 of TS 26.502, step 11: activate the MBS User Service Session of the service; false when the MBS Client does not accept it */
    fun activateUserService(externalServiceId: String): Boolean

    /** Clause 5.5.3 of TS 26.502, step 14: deactivate the MBS User Service Session of the service */
    fun deactivateUserService(externalServiceId: String)

    /**
     * Clause 4.14 of TS 26.512: the URL at which the Media Server of the MBSTF Client (MBS-7) hosts the manifest that the Media Entry Point
     * [mediaEntryPointUrl] names, when the service is currently available as an MBS User Service; null when it is not, or when this MBS Client has
     * no such server: the manifest request then goes to the 5GMSd AS over M4d. The specification leaves to the implementation how the decision is made.
     */
    fun manifestLocator(mediaEntryPointUrl: String): String? = null
}

/** The MBS Client that the Media Session Handler invokes: set by the integrator of a device that has one */
object MbsClients {
    @Volatile
    var current: MbsClient = NoMbsClient
}

/** Used while the device has no MBS Client: the activation is refused, so the service is delivered over M4d alone */
object NoMbsClient : MbsClient {
    override fun activateUserService(externalServiceId: String): Boolean = false
    override fun deactivateUserService(externalServiceId: String) {}
}

/**
 * The MBS Client of the 5G-MAG reference tools, reached through the local HTTP API that it exposes to an MBS-Aware Application for MBS-6 (the
 * specification names no wire form of MBS-6; these are the requests that this MBS Client accepts): GET {apiRoot}/services/activate and
 * GET {apiRoot}/services/deactivate with the external service identifier in the query parameter external-service-id; the answer is 200 when the
 * MBS Client has the service and 404 when it does not.
 *
 * The calls go through the HTTP client on its own threads, so the caller may be any thread; the activation waits for the answer for at most
 * [timeoutMillis] (no clause gives one; the MBS Client is on the same device) and counts as refused when there is none, the deactivation is not waited
 * for. A device without that MBS Client, or where it is not running, is not MBS-capable for the Media Session Handler.
 */
class LocalApiMbsClient(
    apiRoot: String,
    private val timeoutMillis: Long = 3000L,
    client: OkHttpClient = OkHttpClient()
) : MbsClient {
    private val root: HttpUrl? = apiRoot.trim().toHttpUrlOrNull()
    private val http = client.newBuilder().callTimeout(timeoutMillis, TimeUnit.MILLISECONDS).build()

    override fun activateUserService(externalServiceId: String): Boolean {
        val answer = request("activate", externalServiceId) ?: return false
        return try {
            answer.get(timeoutMillis, TimeUnit.MILLISECONDS)
        } catch (e: Exception) {
            Log.w(TAG, "The MBS Client gave no answer to the activation of $externalServiceId: " + e.message)
            false
        }
    }

    override fun deactivateUserService(externalServiceId: String) {
        request("deactivate", externalServiceId)
    }

    /**
     * The Media Server of the MBSTF Client is the content of the local API, which serves the objects of the active Distribution Sessions at the path
     * of their Content-Location: the manifest is at {apiRoot}/content followed by the path and the query of the Media Entry Point. It is offered when
     * the MBS Client holds it, asked for again until [timeoutMillis] has passed since the objects of a Distribution Session may still be arriving
     * (implementation choice, the specification leaves the decision to the implementation).
     */
    override fun manifestLocator(mediaEntryPointUrl: String): String? {
        val entry = mediaEntryPointUrl.toHttpUrlOrNull() ?: return null
        val url = root?.newBuilder()?.addPathSegment("content")?.addPathSegments(entry.encodedPath.trimStart('/'))?.encodedQuery(entry.encodedQuery)?.build() ?: return null
        val deadline = System.currentTimeMillis() + timeoutMillis
        while (true) {
            val held = try {
                http.newCall(Request.Builder().url(url).get().build()).execute().use { it.isSuccessful }
            } catch (e: IOException) {
                return null
            }
            if (held) return url.toString()
            if (System.currentTimeMillis() + RETRY_MILLIS > deadline) return null
            Thread.sleep(RETRY_MILLIS)
        }
    }

    private fun request(operation: String, externalServiceId: String): CompletableFuture<Boolean>? {
        val url = root?.newBuilder()?.addPathSegments("services/$operation")?.addQueryParameter("external-service-id", externalServiceId)?.build()
        if (url == null) {
            Log.w(TAG, "The address of the MBS Client is not a URL, so the service $externalServiceId cannot be ${operation}d")
            return null
        }
        val answer = CompletableFuture<Boolean>()
        http.newCall(Request.Builder().url(url).get().build()).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                Log.w(TAG, "The MBS Client cannot be reached to $operation $externalServiceId: " + e.message)
                answer.complete(false)
            }

            override fun onResponse(call: Call, response: Response) {
                response.use { answer.complete(it.isSuccessful) }
            }
        })
        return answer
    }

    private companion object {
        const val TAG = "5GMS-LocalApiMbsClient"
        const val RETRY_MILLIS = 250L
    }
}
