package com.fivegmag.a5gmsmediasessionhandler

import android.os.Messenger
import com.fivegmag.a5gmscommonlibrary.models.ServiceListEntry
import com.fivegmag.a5gmsmediasessionhandler.controller.ServiceAccessInformationController
import com.fivegmag.a5gmsmediasessionhandler.models.ClientSessionData
import com.fivegmag.a5gmsmediasessionhandler.network.CapifApiInvoker
import com.fivegmag.a5gmsmediasessionhandler.network.CapifAuthorizationInterceptor
import com.fivegmag.a5gmsmediasessionhandler.network.CapifConfiguration
import com.fivegmag.a5gmsmediasessionhandler.network.IServiceAccessInformationApi
import com.fivegmag.a5gmsmediasessionhandler.network.OAuthClientCredentials
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.io.IOException
import java.util.Properties

/**
 * When CAPIF is supported at reference point M5 the Media Session Handler presents the access token that the CAPIF core function issued to
 * it on every M5 request, and does not invoke M5 without one (TS 26.501 clause 4.11.2.3, TS 26.510 clause 7.4.3). The CAPIF core function and
 * the Media AF are test doubles (CapifCoreDouble, MediaAfDouble); the Media Session Handler was tested against doubles only.
 * Case 0f865de52702: present a valid access token that has previously been issued to it by the CAPIF core function at CAPIF-1e.
 * Case bf85dc4a740a: authenticated and authorised by the CAPIF core function before it is permitted to invoke media session handling operations.
 */
class CapifM5UnitTest {
    private val ccf = CapifCoreDouble()
    private val af = MediaAfDouble()
    private var now = 1_000_000L
    private val interceptor = CapifAuthorizationInterceptor()
    private val m5Client = OkHttpClient.Builder().addInterceptor(interceptor).build()
    private val retrofitBuilder = Retrofit.Builder().addConverterFactory(GsonConverterFactory.create()).client(m5Client)
    private val sessions = HashMap<Int, ClientSessionData>()
    private val controller = ServiceAccessInformationController(sessions, retrofitBuilder)
    private val entry = ServiceListEntry("ps1", "service", null)
    private val saiPath = "service-access-information/ps1"
    private val tokenPath = "/capif-security/v1/securities/invoker-1/token"
    private val afPort get() = af.apiRoot.substringAfterLast(':').toInt()

    @After
    fun stop() {
        controller.stopUpdateTimer(1)
        ccf.close()
        af.close()
    }

    private fun capifInvoker() = CapifApiInvoker(
        CapifConfiguration(ccf.apiRoot, "onboarding-credential", CapifPki.text("ca.pem"), "https://msh.invalid/capif-notifications"),
        keyPairSource = { CapifPki.invokerKeyPair() },
        clock = { now }
    )

    private fun token(value: String, expiresIn: Int = 3600) =
        CapifCoreDouble.Response(200, """{"access_token":"$value","token_type":"Bearer","expires_in":$expiresIn}""")

    /** The CAPIF core function and the Media AF (its AEF_Security_API and its Maf_SessionHandling API) as a correct deployment would answer */
    private fun prepare(firstToken: String = "ccf-token-1") {
        ccf.answer(
            "POST", CapifCoreDouble.ONBOARDING_PATH,
            CapifCoreDouble.Response(
                201,
                """{"apiInvokerId":"invoker-1","onboardingInformation":{"apiInvokerPublicKey":"x","apiInvokerCertificate":${com.google.gson.Gson().toJson(CapifPki.text("invoker.pem"))},"onboardingSecret":"onboarding-secret"},"notificationDestination":"x"}""",
                location = "${ccf.apiRoot}${CapifCoreDouble.ONBOARDING_PATH}/onboarding-1"
            )
        )
        ccf.answer(
            "GET", "/service-apis/v1/allServiceAPIs",
            CapifCoreDouble.Response(
                200,
                """{"serviceAPIDescriptions":[{"apiName":"3gpp-maf-session-handling","apiId":"api-1","aefProfiles":[{"aefId":"aef-1","versions":[{"apiVersion":"v1"}],"interfaceDescriptions":[{"ipv4Addr":"127.0.0.1","port":$afPort}]}]}]}"""
            )
        )
        ccf.answer(
            "PUT", "/capif-security/v1/trustedInvokers/invoker-1",
            CapifCoreDouble.Response(201, """{"securityInfo":[{"aefId":"aef-1","prefSecurityMethods":["OAUTH"],"selSecurityMethod":"OAUTH"}],"notificationDestination":"x"}""")
        )
        af.answerPath("POST", "/aef-security/v1/check-authentication", MediaAfDouble.Response(200, """{"supportedFeatures":"0"}"""))
        ccf.answer("POST", tokenPath, token(firstToken))
        af.answer("GET", saiPath, MediaAfDouble.Response(200, """{"provisioningSessionId":"ps1"}"""))
    }

    private fun start(appToken: String?) {
        // a long refresh period: the periodic check does not run during a test
        controller.initialize(Properties().apply { setProperty("defaultServiceAccessInformationTimerInterval", "3600") })
        controller.useCapif(capifInvoker())
        interceptor.invoker = controller.capifInvoker
        sessions[1] = ClientSessionData(Messenger(null as android.os.Handler?)).also { it.accessToken = appToken }
        sessions[1]!!.serviceAccessInformationSessionData.api = retrofitBuilder.baseUrl(af.baseUrl).build().create(IServiceAccessInformationApi::class.java)
    }

    private fun m5Requests() = af.requests.filter { it.path.startsWith("/3gpp-maf-session-handling/") }

    // TS 26.501 clause 4.11.2.3: the Media Session Handler is required to present a valid access token that has previously been issued to it by
    // the CAPIF core function; the token that the application gave (the Application Provider is then not the authorization server) is not it
    @Test
    fun case_0f865de52702_98c94f542300_anM5RequestPresentsTheTokenOfTheCapifCoreFunctionAndNotTheOneOfTheApplication() {
        prepare()
        start(appToken = "app-token")
        assertNotNull(runBlocking { controller.updateServiceAccessInformation(entry, 1) })
        assertEquals(listOf("Bearer ccf-token-1"), m5Requests().map { it.authorization })
    }

    // TS 33.122 Annex C.5: the access token is communicated to the AEF in the HTTP Authorization header, per RFC 6750
    @Test
    fun case_0f865de52702_8082ab7d9cd8_everyM5RequestOfTheClientCarriesTheToken() {
        prepare()
        start(appToken = null)
        val request = Request.Builder().url(af.baseUrl + "provisioning-sessions/ps1/dynamic-policies").header("Authorization", "Bearer something-else").get().build()
        m5Client.newCall(request).execute().close()
        assertEquals(listOf("Bearer ccf-token-1"), m5Requests().map { it.authorization })
    }

    // TS 26.501 clause 4.11.2.3: authenticated and authorised by the CAPIF core function before it is permitted to invoke: without a token that
    // the CAPIF core function issued, no M5 request is sent
    @Test
    fun case_bf85dc4a740a_withoutATokenOfTheCapifCoreFunctionNoM5RequestIsSent() {
        prepare()
        ccf.answer("POST", CapifCoreDouble.ONBOARDING_PATH, CapifCoreDouble.Response(403, "{\"cause\":\"API_INVOKER_NOT_ALLOWED\"}", contentType = "application/problem+json"))
        start(appToken = "app-token")
        try {
            runBlocking { controller.updateServiceAccessInformation(entry, 1) }
            fail("the request cannot be made without a token")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("403"))
        }
        assertTrue("nothing reached the Media AF", af.requests.isEmpty())
    }

    @Test
    fun case_bf85dc4a740a_aRequestToAnAddressThatIsNotAMafSessionHandlingEndpointIsNotSent() {
        prepare()
        start(appToken = "app-token")
        try {
            m5Client.newCall(Request.Builder().url(af.apiRoot + "/other-api/v1/x").get().build()).execute().close()
            fail("no authorization can be requested for it")
        } catch (e: IOException) {
            // expected
        }
        assertTrue(af.requests.isEmpty())
    }

    // TS 33.122 Annex C.6: no northbound API requests shall be made using the expired access token; the procedure of C.3 gives a new one
    @Test
    fun case_0f865de52702_anExpiredTokenIsNotSentANewOneIsRequestedFirst() {
        prepare()
        ccf.answer("POST", tokenPath, token("ccf-token-1", expiresIn = 60))
        start(appToken = null)
        assertNotNull(runBlocking { controller.updateServiceAccessInformation(entry, 1) })
        now += 60_000
        ccf.answer("POST", tokenPath, token("ccf-token-2"))
        m5Client.newCall(Request.Builder().url(af.baseUrl + saiPath).get().build()).execute().close()
        assertEquals(listOf("Bearer ccf-token-1", "Bearer ccf-token-2"), m5Requests().map { it.authorization })
    }

    // TS 33.122 Annex C.4.1: an indication from the AEF that a fresh access token is needed: back to the CAPIF core function, then the request
    // again (RFC 6750 clause 3.1: 401 with error="invalid_token" in WWW-Authenticate)
    @Test
    fun case_0f865de52702_aTokenThatTheAefRefusesAsInvalidIsReplacedAndTheRequestRepeatedOnce() {
        prepare()
        start(appToken = null)
        af.answerOnce("GET", saiPath, MediaAfDouble.Response(401, "{}", wwwAuthenticate = "Bearer realm=\"5GMS Media AF\", error=\"invalid_token\""))
        ccf.answerOnce("POST", tokenPath, token("ccf-token-1"))
        ccf.answerOnce("POST", tokenPath, token("ccf-token-2"))
        assertNotNull(runBlocking { controller.updateServiceAccessInformation(entry, 1) })
        assertEquals(listOf("Bearer ccf-token-1", "Bearer ccf-token-2"), m5Requests().map { it.authorization })
        assertEquals(2, ccf.requests.count { it.path == tokenPath })
    }

    @Test
    fun case_bf85dc4a740a_aSecondRefusalIsNotRetriedAgain() {
        prepare()
        start(appToken = null)
        af.answer("GET", saiPath, MediaAfDouble.Response(401, "{}", wwwAuthenticate = "Bearer error=\"invalid_token\""))
        ccf.answerOnce("POST", tokenPath, token("ccf-token-1"))
        ccf.answerOnce("POST", tokenPath, token("ccf-token-2"))
        assertNull(runBlocking { controller.updateServiceAccessInformation(entry, 1) })
        assertEquals(2, m5Requests().size)
    }

    // the properties of the device (implementation choice, the specification is silent: no clause says how CAPIF support at M5 is signalled)
    @Test
    fun case_0f865de52702_theCapifCoreFunctionOfThePropertiesIsOnboardedWithTheCredentialAndTheRootCaOfTheProperties() {
        ccf.answer("POST", CapifCoreDouble.ONBOARDING_PATH, CapifCoreDouble.Response(403, "{}"))
        val properties = Properties().apply {
            setProperty("defaultServiceAccessInformationTimerInterval", "3600")
            setProperty("capifApiRoot", ccf.apiRoot)
            setProperty("capifOnboardingCredential", "credential-of-the-properties")
            setProperty("capifRootCaCertificate", CapifPki.text("ca.pem"))
            setProperty("capifNotificationDestination", "https://msh.invalid/capif-notifications")
            setProperty("oauthTokenUrl", af.baseUrl + "token")
            setProperty("oauthClientId", "client")
        }
        controller.initialize(properties)
        val invoker = controller.capifInvoker!!
        assertNull("the token of the CAPIF core function replaces the one of the OAuth 2.0 client credentials of the properties", controller.oAuthClient)
        try {
            invoker.onboard()
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("403"))
        }
        assertEquals("Bearer credential-of-the-properties", ccf.requests.single().authorization)
    }

    @Test
    fun withoutACapifApiRootNothingChanges() {
        val properties = Properties().apply {
            setProperty("defaultServiceAccessInformationTimerInterval", "3600")
            setProperty("capifApiRoot", "")
            setProperty("oauthTokenUrl", af.baseUrl + "token")
            setProperty("oauthClientId", "client")
        }
        controller.initialize(properties)
        assertNull(controller.capifInvoker)
        assertNotNull(controller.oAuthClient)
        assertNull(CapifApiInvoker.fromProperties(Properties()))
    }

    @Test
    fun withoutACapifInvokerTheRequestsOfTheClientAreSentAsTheyAre() {
        af.answer("GET", saiPath, MediaAfDouble.Response(200, """{"provisioningSessionId":"ps1"}"""))
        assertNull(interceptor.invoker)
        m5Client.newCall(Request.Builder().url(af.baseUrl + saiPath).header("Authorization", "Bearer app-token").get().build()).execute().close()
        assertEquals(listOf("Bearer app-token"), af.requests.map { it.authorization })
    }

    // TS 33.122 clause 4.3: the transport of messages over CAPIF-1e shall be integrity protected and confidentiality protected: TLS
    @Test
    fun case_bf85dc4a740a_aCapifCoreFunctionAtAnAddressWithoutTlsIsNotUsed() {
        val properties = Properties().apply {
            setProperty("capifApiRoot", "http://127.0.0.1:${ccf.apiRoot.substringAfterLast(':')}")
            setProperty("capifNotificationDestination", "https://msh.invalid/capif-notifications")
        }
        val invoker = CapifApiInvoker.fromProperties(properties)!!
        try {
            invoker.onboard()
            fail("CAPIF-1e is protected by TLS")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("TLS"))
        }
        assertTrue(ccf.requests.isEmpty())
    }
}
