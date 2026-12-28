package com.fivegmag.a5gmsmediasessionhandler

import com.fivegmag.a5gmsmediasessionhandler.network.CapifApiInvoker
import com.fivegmag.a5gmsmediasessionhandler.network.CapifConfiguration
import com.google.gson.JsonParser
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException

/**
 * The Media Session Handler as API invoker obtains the access token of the Media AF from the CAPIF core function: discovery of the
 * Maf_SessionHandling API (TS 29.222 clause 5.2.2.2.2), Obtain_Security_Method (clause 5.6.2.2.2), Initiate_Authentication at the AEF (clause
 * 6.2.2.2.2) and Obtain_Authorization (clause 5.6.2.3.2), as clause 10.3 and TS 26.510 clause 7.4.3 require. The CAPIF core function and the AEF
 * (the Media AF) are test doubles that answer what the specification defines; the Media Session Handler was tested against them only.
 * Case 0f865de52702: the access token has previously been issued to the Media Session Handler by the CAPIF core function at CAPIF-1e.
 */
class CapifAuthorizationUnitTest {
    private val ccf = CapifCoreDouble()
    private val af = MediaAfDouble()
    private var now = 1_000_000L
    private val discoveryPath = "/service-apis/v1/allServiceAPIs"
    private val securityPath = "/capif-security/v1/trustedInvokers/invoker-1"
    private val tokenPath = "/capif-security/v1/securities/invoker-1/token"
    private val checkAuthenticationPath = "/aef-security/v1/check-authentication"

    @After
    fun stop() {
        ccf.close()
        af.close()
    }

    private fun invoker() = CapifApiInvoker(
        CapifConfiguration(ccf.apiRoot, "onboarding-credential", CapifPki.text("ca.pem"), "https://msh.invalid/capif-notifications"),
        keyPairSource = { CapifPki.invokerKeyPair() },
        clock = { now }
    )

    private fun onboardingResponse() = CapifCoreDouble.Response(
        201,
        """{"apiInvokerId":"invoker-1","onboardingInformation":{"apiInvokerPublicKey":"x","apiInvokerCertificate":${com.google.gson.Gson().toJson(CapifPki.text("invoker.pem"))},"onboardingSecret":"onboarding-secret"},"notificationDestination":"https://msh.invalid/capif-notifications","supportedFeatures":"0"}""",
        location = "${ccf.apiRoot}${CapifCoreDouble.ONBOARDING_PATH}/onboarding-1"
    )

    private fun interfaceOf(port: Int, host: String = "127.0.0.1") = """{"ipv4Addr":"$host","port":$port}"""

    private fun discoveredApis(vararg aefs: String) =
        CapifCoreDouble.Response(
            200,
            """{"serviceAPIDescriptions":[{"apiName":"3gpp-maf-session-handling","apiId":"api-1","aefProfiles":[${aefs.joinToString(",")}]}]}"""
        )

    private fun aefProfile(id: String, port: Int, host: String = "127.0.0.1") =
        """{"aefId":"$id","versions":[{"apiVersion":"v1"}],"securityMethods":["OAUTH"],"interfaceDescriptions":[${interfaceOf(port, host)}]}"""

    private fun securityResponse(aefId: String = "aef-1", selected: String? = "OAUTH") = CapifCoreDouble.Response(
        201,
        """{"securityInfo":[{"aefId":"$aefId","prefSecurityMethods":["OAUTH"]${if (selected != null) ",\"selSecurityMethod\":\"$selected\"" else ""}}],"notificationDestination":"https://msh.invalid/capif-notifications","supportedFeatures":"0"}""",
        location = "${ccf.apiRoot}$securityPath"
    )

    private fun tokenResponse(token: String = "ccf-token-1", expiresIn: Int? = 3600, type: String = "Bearer") = CapifCoreDouble.Response(
        200,
        """{"access_token":"$token","token_type":"$type"${if (expiresIn != null) ",\"expires_in\":$expiresIn" else ""}}"""
    )

    private fun prepare() {
        ccf.answer("POST", CapifCoreDouble.ONBOARDING_PATH, onboardingResponse())
        ccf.answer("GET", discoveryPath, discoveredApis(aefProfile("aef-1", af.apiRoot.substringAfterLast(':').toInt())))
        ccf.answer("PUT", securityPath, securityResponse())
        af.answerPath("POST", checkAuthenticationPath, MediaAfDouble.Response(200, """{"supportedFeatures":"0"}"""))
        ccf.answer("POST", tokenPath, tokenResponse())
    }

    private val afPort get() = af.apiRoot.substringAfterLast(':').toInt()

    private fun failure(block: () -> Unit): IOException {
        try {
            block()
        } catch (e: IOException) {
            return e
        }
        fail("an IOException was expected")
        throw IllegalStateException()
    }

    private fun ccfCalls() = ccf.requests.filter { it.path != CapifCoreDouble.ONBOARDING_PATH }.map { "${it.method} ${it.path}" }

    // TS 26.510 clause 7.4.3: the API invoker obtains an access token from the CCF by Obtain_Authorization (clause 5.6.2.3.2 of TS 29.222)
    @Test
    fun case_0f865de52702_a930f09a90bb_98c94f542300_theAccessTokenIsTheOneThatTheCapifCoreFunctionIssued() {
        prepare()
        assertEquals("ccf-token-1", invoker().accessToken(af.apiRoot))
    }

    // TS 29.222 clause 5.2.2.2.2: HTTP GET with the API invoker identifier and query parameters (clause 8.1.2.2.3.1: api-invoker-id mandatory,
    // api-name and api-version optional)
    @Test
    fun case_0f865de52702_8082ab7d9cd8_theMafSessionHandlingApiIsDiscoveredAtTheCapifCoreFunction() {
        prepare()
        invoker().accessToken(af.apiRoot)
        val request = ccf.requests.single { it.method == "GET" }
        assertEquals(discoveryPath, request.path)
        val query = request.target.substringAfter('?').split('&').associate { it.substringBefore('=') to it.substringAfter('=') }
        assertEquals(mapOf("api-invoker-id" to "invoker-1", "api-name" to "3gpp-maf-session-handling", "api-version" to "v1"), query)
    }

    // TS 29.222 clause 10.2: the rest of the CAPIF APIs are used over TLS with certificate based mutual authentication
    @Test
    fun case_0f865de52702_everyCapifCallAfterTheOnboardingPresentsTheCertificateOfTheApiInvoker() {
        prepare()
        invoker().accessToken(af.apiRoot)
        val afterOnboarding = ccf.requests.filter { it.path != CapifCoreDouble.ONBOARDING_PATH }
        assertEquals(3, afterOnboarding.size)
        assertTrue(afterOnboarding.all { it.clientCertificateCn == "api-invoker-test-0001" })
    }

    // TS 29.222 clause 5.2.2.2.2 NOTE: the apiRoot of a discovered API is constructed from the domainName or the interfaceDescriptions of the
    // AefProfile; the AEF of the M5 endpoint is the profile whose address is that of the endpoint (implementation choice: the specification
    // does not say how an invoker that holds an address picks the AEF among the discovered ones)
    @Test
    fun case_0f865de52702_theAefOfTheEndpointIsTheOneWhoseInterfaceHasTheAddressOfTheEndpoint() {
        prepare()
        ccf.answer("GET", discoveryPath, discoveredApis(aefProfile("aef-other", 9, "10.1.2.3"), aefProfile("aef-2", afPort)))
        ccf.answer("PUT", securityPath, securityResponse("aef-2"))
        invoker().accessToken(af.apiRoot)
        val security = JsonParser().parse(ccf.requests.single { it.method == "PUT" }.body).asJsonObject["securityInfo"].asJsonArray
        assertEquals(1, security.size())
        assertEquals("aef-2", security[0].asJsonObject["aefId"].asString)
        val scope = formOf(ccf.requests.single { it.path == tokenPath }.body)["scope"]
        assertEquals("3gpp#aef-2:3gpp-maf-session-handling", scope)
    }

    @Test
    fun case_0f865de52702_theAefIsAlsoRecognisedByItsDomainName() {
        prepare()
        val profile = """{"aefId":"aef-3","versions":[{"apiVersion":"v1"}],"domainName":"127.0.0.1:$afPort"}"""
        ccf.answer("GET", discoveryPath, discoveredApis(profile))
        ccf.answer("PUT", securityPath, securityResponse("aef-3"))
        assertEquals("ccf-token-1", invoker().accessToken(af.apiRoot))
    }

    @Test
    fun case_bf85dc4a740a_withoutADiscoveredAefOfTheEndpointNoAuthorizationIsRequested() {
        prepare()
        ccf.answer("GET", discoveryPath, discoveredApis(aefProfile("aef-other", 9, "10.1.2.3")))
        failure { invoker().accessToken(af.apiRoot) }
        assertEquals(listOf("GET $discoveryPath"), ccfCalls())
        assertTrue(af.requests.isEmpty())
    }

    @Test
    fun case_bf85dc4a740a_aDiscoveryThatFindsNoApiIsAnError() {
        prepare()
        ccf.answer("GET", discoveryPath, CapifCoreDouble.Response(200, """{"serviceAPIDescriptions":[]}"""))
        failure { invoker().accessToken(af.apiRoot) }
        ccf.answer("GET", discoveryPath, CapifCoreDouble.Response(404, "{}", contentType = "application/problem+json"))
        failure { invoker().accessToken(af.apiRoot) }
    }

    // TS 29.222 clause 5.6.2.2.2: HTTP PUT with the Security Method Request (the interface details of the service API and a preferred method)
    // and a notification destination (clause 8.5.2.3.3.3); TS 33.122 clause 6.3.1.2 step 2: the list of security methods that the invoker supports
    @Test
    fun case_0f865de52702_bd7a8ba5607f_theSecurityMethodRequestOffersOAuthAndTheNotificationDestination() {
        prepare()
        invoker().accessToken(af.apiRoot)
        val request = ccf.requests.single { it.method == "PUT" }
        assertEquals(securityPath, request.path)
        val body = JsonParser().parse(request.body).asJsonObject
        val info = body["securityInfo"].asJsonArray.single().asJsonObject
        assertEquals("aef-1", info["aefId"].asString)
        assertEquals(listOf("OAUTH"), info["prefSecurityMethods"].asJsonArray.map { it.asString })
        assertFalse("the apiId needs the SecurityInfoPerAPI feature", info.has("apiId"))
        assertEquals("https://msh.invalid/capif-notifications", body["notificationDestination"].asString)
        assertEquals("0", body["supportedFeatures"].asString)
    }

    // TS 29.222 table 8.5.4.2.3-1: no selSecurityMethod means no common supported security method; TS 26.510 clause 7.4.3: PKI and TLS-PSK
    // are for the Media AF to authenticate with the information of the CCF, the Media Session Handler offered OAuth only
    @Test
    fun case_bf85dc4a740a_aSecurityMethodOtherThanOAuthOrNoneIsNotUsed() {
        prepare()
        ccf.answer("PUT", securityPath, securityResponse(selected = "PKI"))
        failure { invoker().accessToken(af.apiRoot) }
        ccf.answer("PUT", securityPath, securityResponse(selected = null))
        failure { invoker().accessToken(af.apiRoot) }
        assertTrue("no token is requested", ccf.requests.none { it.path == tokenPath })
        assertTrue(af.requests.isEmpty())
    }

    // TS 29.222 clause 6.2.2.2.2: HTTP POST to {apiRoot}/aef-security/v1/check-authentication with the API invoker ID (clause 9.1.4.2.2: the
    // supportedFeatures are mandatory); the AEF answers 200 OK
    @Test
    fun case_0f865de52702_bd7a8ba5607f_theAuthenticationIsInitiatedAtTheAefBeforeTheTokenIsRequested() {
        prepare()
        invoker().accessToken(af.apiRoot)
        val request = af.requests.single()
        assertEquals("POST", request.method)
        assertEquals(checkAuthenticationPath, request.path)
        assertTrue(request.contentType!!.startsWith("application/json"))
        val body = JsonParser().parse(request.body).asJsonObject
        assertEquals("invoker-1", body["apiInvokerId"].asString)
        assertEquals("0", body["supportedFeatures"].asString)
        assertEquals(
            listOf("GET $discoveryPath", "PUT $securityPath", "POST $tokenPath"),
            ccfCalls()
        )
    }

    @Test
    fun case_bf85dc4a740a_anAefThatRefusesTheAuthenticationInitiationGetsNoTokenRequest() {
        prepare()
        af.answerPath("POST", checkAuthenticationPath, MediaAfDouble.Response(403, "{}"))
        failure { invoker().accessToken(af.apiRoot) }
        assertTrue(ccf.requests.none { it.path == tokenPath })
    }

    // TS 29.222 clause 5.6.2.3.2: POST to {apiRoot}/capif-security/v1/securities/{securityId}/token, {securityId} is the API invoker identifier;
    // the body (table 8.5.4.2.6-1, NOTE 1: x-www-urlencoded) has grant_type client_credentials, client_id and the onboarding secret as client_secret;
    // the scope has the format 3gpp#aefId:apiName (table 8.5.4.2.6-1, neither CAPIF_Ext1 nor CAPIF_Ext2 supported)
    @Test
    fun case_0f865de52702_a930f09a90bb_theTokenRequestIsAFormWithTheClientCredentialsGrantTheInvokerIdTheSecretAndTheScope() {
        prepare()
        invoker().accessToken(af.apiRoot)
        val request = ccf.requests.single { it.path == tokenPath }
        assertEquals("POST", request.method)
        assertTrue(request.contentType!!.startsWith("application/x-www-form-urlencoded"))
        assertEquals(
            mapOf(
                "grant_type" to "client_credentials",
                "client_id" to "invoker-1",
                "client_secret" to "onboarding-secret",
                "scope" to "3gpp#aef-1:3gpp-maf-session-handling"
            ),
            formOf(request.body)
        )
    }

    // TS 29.222 table 8.5.4.2.7-1: the access token, the token type and expires_in are mandatory
    @Test
    fun case_bf85dc4a740a_aTokenResponseThatLacksWhatTheTypeRequiresIsNotUsed() {
        prepare()
        ccf.answer("POST", tokenPath, tokenResponse(expiresIn = null))
        failure { invoker().accessToken(af.apiRoot) }
        ccf.answer("POST", tokenPath, tokenResponse(type = "mac"))
        failure { invoker().accessToken(af.apiRoot) }
        ccf.answer("POST", tokenPath, CapifCoreDouble.Response(200, "{\"token_type\":\"Bearer\",\"expires_in\":5}"))
        failure { invoker().accessToken(af.apiRoot) }
    }

    // TS 29.222 table 8.5.2.3.4.4.2-3: 400 and 401 with the AccessTokenErr of RFC 6749 clause 5.2
    @Test
    fun case_bf85dc4a740a_aRefusedTokenRequestIsAnErrorWithTheErrorOfTheCapifCoreFunction() {
        prepare()
        ccf.answer("POST", tokenPath, CapifCoreDouble.Response(401, """{"error":"invalid_client","error_description":"unknown client"}"""))
        val error = failure { invoker().accessToken(af.apiRoot) }
        assertTrue(error.message!!.contains("invalid_client"))
    }

    // TS 33.122 Annex C.5: the API invoker uses expires_in to determine whether the access token is valid, so that it does not send an expired one
    @Test
    fun case_0f865de52702_aTokenIsReusedUntilItExpiresAndThenANewOneIsRequested() {
        prepare()
        val invoker = invoker()
        assertEquals("ccf-token-1", invoker.accessToken(af.apiRoot))
        ccf.answer("POST", tokenPath, tokenResponse("ccf-token-2"))
        now += 3_599_000
        assertEquals("ccf-token-1", invoker.accessToken(af.apiRoot))
        assertEquals(1, ccf.requests.count { it.path == tokenPath })
        now += 1_000
        assertEquals("ccf-token-2", invoker.accessToken(af.apiRoot))
        assertEquals(2, ccf.requests.count { it.path == tokenPath })
    }

    // TS 33.122 Annex C.4.1: when the API invoker receives an indication from the AEF that a fresh access token is needed, it returns to the CCF
    // and repeats the procedure of Annex C.3 (obtaining tokens)
    @Test
    fun case_0f865de52702_aFreshTokenIsRequestedWhenTheAefAskedForOne() {
        prepare()
        val invoker = invoker()
        assertEquals("ccf-token-1", invoker.accessToken(af.apiRoot))
        ccf.answer("POST", tokenPath, tokenResponse("ccf-token-2"))
        assertEquals("ccf-token-2", invoker.accessToken(af.apiRoot, renew = true))
        assertEquals("ccf-token-2", invoker.accessToken(af.apiRoot))
    }

    // the onboarding, the discovery, the security method and the authentication initiation are done once, not for every token
    @Test
    fun case_0f865de52702_theOnboardingTheSecurityMethodAndTheAuthenticationAreNotRepeatedForANewToken() {
        prepare()
        val invoker = invoker()
        invoker.accessToken(af.apiRoot)
        invoker.accessToken(af.apiRoot, renew = true)
        assertEquals(1, ccf.requests.count { it.path == CapifCoreDouble.ONBOARDING_PATH })
        assertEquals(1, ccf.requests.count { it.method == "GET" })
        assertEquals(1, ccf.requests.count { it.method == "PUT" })
        assertEquals(1, af.requests.size)
        assertEquals(2, ccf.requests.count { it.path == tokenPath })
    }

    // TS 26.512 V19.3.0 clause 6.1.1 and its OpenAPI definition: the resource URIs are {apiRoot}/3gpp-maf-session-handling/v1/...
    @Test
    fun case_0f865de52702_theApiRootOfTheAefIsTheEndpointWithoutTheApiNameAndTheVersion() {
        assertEquals("https://af.example.com:8443/m5", CapifApiInvoker.aefApiRootOf("https://af.example.com:8443/m5/3gpp-maf-session-handling/v1/"))
        assertEquals("http://127.0.0.1", CapifApiInvoker.aefApiRootOf("http://127.0.0.1/3gpp-maf-session-handling/v1/service-access-information/ps1"))
        assertEquals(null, CapifApiInvoker.aefApiRootOf("https://af.example.com/other/v1/"))
    }

    private fun formOf(body: String): Map<String, String> =
        body.split('&').associate { java.net.URLDecoder.decode(it.substringBefore('='), "UTF-8") to java.net.URLDecoder.decode(it.substringAfter('='), "UTF-8") }
}
