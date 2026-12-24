package com.fivegmag.a5gmsmediasessionhandler.network

import android.util.Log
import com.google.gson.Gson
import com.google.gson.JsonParseException
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayInputStream
import java.io.IOException
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PublicKey
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Base64
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/**
 * What the Media Session Handler knows of the CAPIF core function before it is onboarded: the enrolment information of TS 33.122 clause 6.1
 * step 1 (the address of the CAPIF core function, its root CA certificate and the onboarding credential), which that clause leaves out of
 * scope, and the notification destination that the request of the API invoker has to carry (TS 29.222 table 8.4.4.2.2-1).
 */
data class CapifConfiguration(
    /** The apiRoot of the CAPIF core function (https), as in "{apiRoot}/api-invoker-management/v1" */
    val apiRoot: String,
    /** The onboarding credential of the enrolment information; null: the onboarding request carries none */
    val onboardingCredential: String?,
    /** The root CA certificate of the enrolment information (PEM); null or blank: the platform trust store */
    val rootCaCertificatePem: String?,
    val notificationDestination: String?
)

/** The result of the onboarding of the API invoker at the CAPIF core function */
data class CapifOnboarding(
    val apiInvokerId: String,
    val onboardingSecret: String?,
    /** The certificate that the CAPIF core function generated for the public key of [keyPair] (TS 33.122 clause 6.1 step 4) */
    val clientCertificate: X509Certificate,
    val keyPair: KeyPair
)

/**
 * The Media Session Handler as API invoker of the CAPIF (TS 23.222 clause 6.3.2) at reference point CAPIF-1e towards the CAPIF core function
 * (TS 29.222 clauses 5.5.2.2 and 10.2, TS 33.122 clause 6.1). Every method blocks and throws IOException when the CAPIF core function cannot
 * be reached or does not do what the API invoker needs.
 */
class CapifApiInvoker(
    private val configuration: CapifConfiguration,
    // the key pair of the API invoker: the algorithm and the size are not specified (implementation choice, the specification is silent)
    private val keyPairSource: () -> KeyPair = { KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair() },
    private val clock: () -> Long = { System.currentTimeMillis() }
) {
    companion object {
        const val TAG = "5GMS-CapifApiInvoker"

        /** The apiName of the Maf_SessionHandling API: the "{apiName}" of its API URI (TS 26.512 V19.3.0 clause 6.1.1 and its OpenAPI definition) */
        const val MAF_SESSION_HANDLING_API_NAME = "3gpp-maf-session-handling"

        /** The supported features of the CAPIF APIs that the Media Session Handler sends: none of the optional ones (TS 29.222 clause 7.8) */
        const val NO_FEATURES = "0"
    }

    private val gson = Gson()
    private var onboarding: CapifOnboarding? = null

    /** Onboards the API invoker, once; later calls return the onboarding (TS 23.222 clause 8.1.1: a one-time process) */
    @Synchronized
    fun onboard(): CapifOnboarding {
        onboarding?.let { return it }
        val destination = configuration.notificationDestination?.takeIf { it.isNotBlank() }
            ?: throw IOException("No notification destination is configured: the onboarding request cannot be made without one")
        val keyPair = keyPairSource()
        val details = CapifApiInvokerEnrolmentDetails(
            onboardingInformation = CapifOnboardingInformation(apiInvokerPublicKey = pemOf(keyPair.public)),
            notificationDestination = destination,
            apiList = CapifApiList(listOf(CapifServiceApiDescription(MAF_SESSION_HANDLING_API_NAME))),
            supportedFeatures = NO_FEATURES
        )
        val request = Request.Builder()
            .url("${configuration.apiRoot.trimEnd('/')}/api-invoker-management/v1/onboardedInvokers")
            .apply {
                // TS 29.222 clause 5.5.2.2.2 NOTE 4: the onboarding credentials are in the Authorization header field; the scheme is not
                // specified (implementation choice, the specification is silent): Bearer, as the credential may be an OAuth 2.0 access token
                configuration.onboardingCredential?.takeIf { it.isNotBlank() }?.let { header("Authorization", "Bearer $it") }
            }
            .post(gson.toJson(details).toRequestBody("application/json".toMediaType()))
            .build()
        // TS 29.222 clause 10.2: the TLS connection of the onboarding is established using the server certificate
        val enrolment = tlsClient().newCall(request).execute().use { response ->
            val body = response.body?.string() ?: ""
            when (response.code) {
                201 -> parse(body, CapifApiInvokerEnrolmentDetails::class.java)
                // clause 5.5.2.2.2 item 2: the CAPIF core function cannot determine the authorization automatically, validates the request
                // elsewhere and notifies the API invoker (clause 5.5.2.4); the Media Session Handler has no endpoint for that notification
                202 -> throw IOException("The CAPIF core function accepted the onboarding request (202) but has not completed it; the completion is notified to the notification destination, which this client does not serve")
                else -> throw IOException("The CAPIF core function refused the onboarding of the API invoker: ${response.code} ${body.take(300)}")
            }
        }
        val apiInvokerId = enrolment.apiInvokerId?.takeIf { it.isNotBlank() }
            ?: throw IOException("The onboarding response has no apiInvokerId")
        val allowed = enrolment.apiList?.serviceAPIDescriptions?.map { it.apiName }
        if (allowed != null && MAF_SESSION_HANDLING_API_NAME !in allowed) {
            throw IOException("The CAPIF core function does not allow the API invoker to invoke $MAF_SESSION_HANDLING_API_NAME (allowed: $allowed)")
        }
        val certificatePem = enrolment.onboardingInformation?.apiInvokerCertificate?.takeIf { it.isNotBlank() }
            ?: throw IOException("The onboarding response has no certificate of the API invoker, which the other CAPIF APIs need for mutual authentication")
        val certificate = try {
            CertificateFactory.getInstance("X.509").generateCertificate(ByteArrayInputStream(certificatePem.toByteArray())) as X509Certificate
        } catch (e: CertificateException) {
            throw IOException("The certificate of the API invoker cannot be read: ${e.message}")
        }
        if (certificate.publicKey != keyPair.public) {
            throw IOException("The certificate of the API invoker is not for the public key that the onboarding request carried")
        }
        val result = CapifOnboarding(apiInvokerId, enrolment.onboardingInformation.onboardingSecret, certificate, keyPair)
        onboarding = result
        Log.i(TAG, "Onboarded at the CAPIF core function as API invoker $apiInvokerId")
        return result
    }

    private fun <T> parse(body: String, type: Class<T>): T {
        try {
            return gson.fromJson(body, type) ?: throw IOException("The answer of the CAPIF core function is empty")
        } catch (e: JsonParseException) {
            throw IOException("The answer of the CAPIF core function is not what the API defines: ${e.message}")
        }
    }

    /** The public key as the onboarding request carries it: the PEM of its SubjectPublicKeyInfo (the encoding is not specified: implementation choice) */
    private fun pemOf(key: PublicKey): String =
        "-----BEGIN PUBLIC KEY-----\n" + Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(key.encoded) + "\n-----END PUBLIC KEY-----\n"

    /** An HTTP client that trusts the root CA certificate of the enrolment information (TS 33.122 clause 6.1 step 2), or the platform when there is none */
    private fun tlsClient(): OkHttpClient {
        val trustManager = trustManager()
        val context = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trustManager), null) }
        return OkHttpClient.Builder().sslSocketFactory(context.socketFactory, trustManager).build()
    }

    private fun trustManager(): X509TrustManager {
        val anchors = configuration.rootCaCertificatePem?.takeIf { it.isNotBlank() }?.let { pem ->
            val certificate = try {
                CertificateFactory.getInstance("X.509").generateCertificate(ByteArrayInputStream(pem.toByteArray()))
            } catch (e: CertificateException) {
                throw IOException("The root CA certificate of the enrolment information cannot be read: ${e.message}")
            }
            KeyStore.getInstance("PKCS12").apply {
                load(null, null)
                setCertificateEntry("capif-root-ca", certificate)
            }
        }
        val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(anchors) }
        return factory.trustManagers.filterIsInstance<X509TrustManager>().single()
    }
}
