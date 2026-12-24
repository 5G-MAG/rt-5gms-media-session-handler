package com.fivegmag.a5gmsmediasessionhandler.network

import android.util.Log
import com.google.gson.Gson
import com.google.gson.JsonParseException
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayInputStream
import java.io.IOException
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.net.InetAddress
import java.net.URI
import java.net.URISyntaxException
import java.security.KeyStore
import java.security.PublicKey
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Base64
import javax.net.ssl.KeyManagerFactory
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

        /** The API invoker that the properties of the device configure; null when CAPIF is not supported at M5 (no capifApiRoot) */
        fun fromProperties(properties: java.util.Properties): CapifApiInvoker? {
            val apiRoot = properties.getProperty("capifApiRoot")?.trim()
            if (apiRoot.isNullOrEmpty()) return null
            return CapifApiInvoker(
                CapifConfiguration(
                    apiRoot = apiRoot,
                    onboardingCredential = properties.getProperty("capifOnboardingCredential")?.trim()?.takeIf { it.isNotEmpty() },
                    rootCaCertificatePem = properties.getProperty("capifRootCaCertificate")?.takeIf { it.isNotBlank() },
                    notificationDestination = properties.getProperty("capifNotificationDestination")?.trim()?.takeIf { it.isNotEmpty() }
                )
            )
        }

        /** The security method that the Media Session Handler offers and accepts: security method 3 of TS 33.122, TLS with OAuth token */
        const val SECURITY_METHOD_OAUTH = "OAUTH"

        /** The apiRoot of the AEF behind a Maf_SessionHandling URL: what precedes "/3gpp-maf-session-handling/"; null when the URL is not one */
        fun aefApiRootOf(url: String): String? {
            val parsed = url.toHttpUrlOrNull() ?: return null
            val path = parsed.encodedPath.trimEnd('/') + "/"
            val index = path.indexOf("/$MAF_SESSION_HANDLING_API_NAME/")
            if (index < 0) return null
            val host = if (parsed.host.contains(':')) "[${parsed.host}]" else parsed.host
            val port = if (parsed.port == HttpUrl.defaultPort(parsed.scheme)) "" else ":${parsed.port}"
            return "${parsed.scheme}://$host$port${path.substring(0, index)}"
        }
    }

    private val gson = Gson()
    private var mutualTlsClientHeld: OkHttpClient? = null

    /** What the API invoker has done towards one AEF: the AEF identifier that the discovery gave, and what the CAPIF core function and the AEF have been asked */
    private class AefState(val aefId: String) {
        var securityMethodObtained = false
        var authenticationInitiated = false
        var accessToken: String? = null
        var accessTokenExpiresAtMs = 0L
    }

    private val aefs = HashMap<String, AefState>()

    /**
     * An access token that the CAPIF core function issued for the Maf_SessionHandling API of the AEF whose apiRoot is given (see [aefApiRootOf]).
     * The first call onboards the API invoker, discovers the AEF, negotiates the security method with the CAPIF core function and initiates the
     * authentication at the AEF (TS 29.222 clause 10.3); a token is requested (Obtain_Authorization) when there is none, when the one held has
     * expired (TS 33.122 Annex C.6: the expires_in of the response says how long it is valid) and when [renew] says that the AEF asked for a fresh one
     * (Annex C.4.1). Blocking; throws IOException when no token can be had.
     */
    @Synchronized
    fun accessToken(aefApiRoot: String, renew: Boolean = false): String {
        val onboarding = onboard()
        val state = aefs[aefApiRoot] ?: AefState(discover(onboarding, aefApiRoot)).also { aefs[aefApiRoot] = it }
        if (!state.securityMethodObtained) {
            obtainSecurityMethod(onboarding, state)
            state.securityMethodObtained = true
        }
        if (!state.authenticationInitiated) {
            initiateAuthentication(onboarding, aefApiRoot)
            state.authenticationInitiated = true
        }
        val held = state.accessToken
        if (!renew && held != null && clock() < state.accessTokenExpiresAtMs) return held
        return obtainAuthorization(onboarding, state)
    }

    private var onboarding: CapifOnboarding? = null

    /** Onboards the API invoker, once; later calls return the onboarding (TS 23.222 clause 8.1.1: a one-time process) */
    @Synchronized
    fun onboard(): CapifOnboarding {
        onboarding?.let { return it }
        // TS 33.122 clause 4.3: the transport over CAPIF-1e is protected by TLS; nothing is sent to a CAPIF core function without it
        if (!configuration.apiRoot.trim().startsWith("https://", ignoreCase = true)) {
            throw IOException("The apiRoot of the CAPIF core function is not an https URL: CAPIF-1e is protected by TLS")
        }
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

    /** Discover_Service_API (TS 29.222 clause 5.2.2.2.2): the identifier of the AEF that serves the Maf_SessionHandling API at the apiRoot */
    private fun discover(onboarding: CapifOnboarding, aefApiRoot: String): String {
        val target = aefApiRoot.toHttpUrlOrNull() ?: throw IOException("Not an apiRoot: $aefApiRoot")
        val url = ccfUrl("service-apis/v1/allServiceAPIs").newBuilder()
            .addQueryParameter("api-invoker-id", onboarding.apiInvokerId)
            .addQueryParameter("api-name", MAF_SESSION_HANDLING_API_NAME)
            .addQueryParameter("api-version", "v1")
            .build()
        val discovered = mutualTlsClient(onboarding).newCall(Request.Builder().url(url).get().build()).execute().use { response ->
            val body = response.body?.string() ?: ""
            if (response.code != 200) throw IOException("The CAPIF core function refused the discovery of the $MAF_SESSION_HANDLING_API_NAME API: ${response.code} ${body.take(300)}")
            parse(body, CapifDiscoveredApis::class.java)
        }
        for (description in discovered.serviceAPIDescriptions.orEmpty().filter { it.apiName == MAF_SESSION_HANDLING_API_NAME }) {
            for (profile in description.aefProfiles.orEmpty()) {
                val aefId = profile.aefId ?: continue
                if (addressesOf(profile).any { (host, port, prefix) -> sameAddress(target, host, port, prefix) }) return aefId
            }
        }
        throw IOException("The CAPIF core function discovered no AEF of the $MAF_SESSION_HANDLING_API_NAME API at $aefApiRoot")
    }

    /**
     * The addresses of an AEF from which its apiRoot is constructed (TS 29.222 clause 5.2.2.2.2 NOTE): the domainName, which holds the host, the
     * port and the path segments, and the interface descriptions (host, port and apiPrefix). An absent port is the default of the scheme.
     */
    private fun addressesOf(profile: CapifAefProfile): List<Triple<String, Int?, String>> {
        val addresses = ArrayList<Triple<String, Int?, String>>()
        profile.domainName?.let { name ->
            try {
                val uri = URI("http://$name")
                if (uri.host != null) addresses.add(Triple(uri.host.removeSurrounding("[", "]"), uri.port.takeIf { it >= 0 }, uri.rawPath.orEmpty().trimEnd('/')))
            } catch (e: URISyntaxException) {
                Log.w(TAG, "The domainName of the AEF is not an address: $name")
            }
        }
        for (description in profile.interfaceDescriptions.orEmpty()) {
            val host = description.fqdn ?: description.ipv4Addr ?: description.ipv6Addr ?: continue
            addresses.add(Triple(host.removeSurrounding("[", "]"), description.port, description.apiPrefix.orEmpty().trimEnd('/')))
        }
        return addresses
    }

    private fun sameAddress(target: HttpUrl, host: String, port: Int?, prefix: String): Boolean {
        val portOfTarget = port ?: HttpUrl.defaultPort(target.scheme)
        return portOfTarget == target.port && sameHost(host, target.host) && prefix == target.encodedPath.trimEnd('/')
    }

    private fun sameHost(a: String, b: String): Boolean {
        if (a.equals(b, ignoreCase = true)) return true
        // two spellings of one IP address (an IP literal does not need a name lookup)
        val literal = Regex("^[0-9.]+$|^[0-9a-fA-F:]+$")
        return literal.matches(a) && literal.matches(b) && InetAddress.getByName(a) == InetAddress.getByName(b)
    }

    /** Obtain_Security_Method (TS 29.222 clause 5.6.2.2.2): the Media Session Handler offers OAuth 2.0 only and requires the CAPIF core function to select it */
    private fun obtainSecurityMethod(onboarding: CapifOnboarding, state: AefState) {
        val request = CapifServiceSecurity(
            securityInfo = listOf(CapifSecurityInformation(aefId = state.aefId, prefSecurityMethods = listOf(SECURITY_METHOD_OAUTH))),
            notificationDestination = configuration.notificationDestination,
            supportedFeatures = NO_FEATURES
        )
        val http = Request.Builder()
            .url(ccfUrl("capif-security/v1/trustedInvokers/${onboarding.apiInvokerId}"))
            .put(gson.toJson(request).toRequestBody("application/json".toMediaType()))
            .build()
        val answer = mutualTlsClient(onboarding).newCall(http).execute().use { response ->
            val body = response.body?.string() ?: ""
            if (response.code != 201) throw IOException("The CAPIF core function refused the security method request: ${response.code} ${body.take(300)}")
            parse(body, CapifServiceSecurity::class.java)
        }
        val info = answer.securityInfo.orEmpty().firstOrNull { it.aefId == state.aefId }
            ?: throw IOException("The security method response says nothing of the AEF ${state.aefId}")
        // clause 8.5.4.2.3: without selSecurityMethod there is no common supported security method (or the local policy does not allow it)
        if (info.selSecurityMethod != SECURITY_METHOD_OAUTH) {
            throw IOException("The CAPIF core function selected ${info.selSecurityMethod ?: "no security method"} for the AEF ${state.aefId}; only $SECURITY_METHOD_OAUTH is supported")
        }
    }

    /** Initiate_Authentication (TS 29.222 clause 6.2.2.2.2): HTTP POST with the API invoker ID to the AEF_Security_API of the AEF; the AEF answers 200 OK */
    private fun initiateAuthentication(onboarding: CapifOnboarding, aefApiRoot: String) {
        val http = Request.Builder()
            .url("${aefApiRoot.trimEnd('/')}/aef-security/v1/check-authentication")
            .post(gson.toJson(CapifCheckAuthenticationReq(onboarding.apiInvokerId, NO_FEATURES)).toRequestBody("application/json".toMediaType()))
            .build()
        OkHttpClient().newCall(http).execute().use { response ->
            if (response.code != 200) throw IOException("The AEF refused the initiation of the authentication: ${response.code} ${(response.body?.string() ?: "").take(300)}")
        }
    }

    /** Obtain_Authorization (TS 29.222 clause 5.6.2.3.2) with the client credentials grant: the token of the CAPIF core function for the API of the AEF */
    private fun obtainAuthorization(onboarding: CapifOnboarding, state: AefState): String {
        val form = FormBody.Builder()
            .add("grant_type", "client_credentials")
            .add("client_id", onboarding.apiInvokerId)
            .apply { onboarding.onboardingSecret?.let { add("client_secret", it) } }
            // table 8.5.4.2.6-1, neither CAPIF_Ext1 nor CAPIF_Ext2 supported: 3gpp#aefId1:apiName1,apiName2
            .add("scope", "3gpp#${state.aefId}:$MAF_SESSION_HANDLING_API_NAME")
            .build()
        val http = Request.Builder().url(ccfUrl("capif-security/v1/securities/${onboarding.apiInvokerId}/token")).post(form).build()
        val answer = mutualTlsClient(onboarding).newCall(http).execute().use { response ->
            val body = response.body?.string() ?: ""
            if (response.code != 200) {
                val error = try { gson.fromJson(body, CapifAccessTokenErr::class.java) } catch (e: JsonParseException) { null }
                throw IOException("The CAPIF core function refused the access token request: ${response.code} ${error?.error ?: ""} ${error?.errorDescription ?: body.take(300)}".trim())
            }
            parse(body, CapifAccessTokenRsp::class.java)
        }
        val token = answer.accessToken?.takeIf { it.isNotEmpty() } ?: throw IOException("The access token response has no access_token")
        if (!"bearer".equals(answer.tokenType, ignoreCase = true)) throw IOException("The access token is of type ${answer.tokenType}, not Bearer")
        val expiresIn = answer.expiresIn ?: throw IOException("The access token response has no expires_in")
        state.accessToken = token
        state.accessTokenExpiresAtMs = clock() + expiresIn * 1000
        return token
    }

    private fun ccfUrl(path: String): HttpUrl =
        "${configuration.apiRoot.trimEnd('/')}/$path".toHttpUrlOrNull() ?: throw IOException("Not a URL of the CAPIF core function: ${configuration.apiRoot}")

    /** The client for the CAPIF APIs other than the onboarding: TLS with mutual authentication, the certificate of the onboarding as the client certificate (TS 29.222 clause 10.2) */
    private fun mutualTlsClient(onboarding: CapifOnboarding): OkHttpClient = mutualTlsClientHeld ?: run {
        val identity = KeyStore.getInstance("PKCS12").apply {
            load(null, null)
            setKeyEntry("api-invoker", onboarding.keyPair.private, CharArray(0), arrayOf(onboarding.clientCertificate))
        }
        val keyManagers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(identity, CharArray(0)) }.keyManagers
        tlsClient(keyManagers).also { mutualTlsClientHeld = it }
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
    private fun tlsClient(keyManagers: Array<javax.net.ssl.KeyManager>? = null): OkHttpClient {
        val trustManager = trustManager()
        val context = SSLContext.getInstance("TLS").apply { init(keyManagers, arrayOf(trustManager), null) }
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
