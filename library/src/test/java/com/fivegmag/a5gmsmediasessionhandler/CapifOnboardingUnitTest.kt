package com.fivegmag.a5gmsmediasessionhandler

import com.fivegmag.a5gmsmediasessionhandler.network.CapifApiInvoker
import com.fivegmag.a5gmsmediasessionhandler.network.CapifConfiguration
import com.google.gson.JsonParser
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException

/**
 * The Media Session Handler as API invoker onboards itself at the CAPIF core function over CAPIF-1e (TS 29.222 clause 5.5.2.2.2, TS 33.122
 * clause 6.1). The CAPIF core function is a test double (CapifCoreDouble) that answers what the specification defines for the operation; the
 * Media Session Handler was tested against that double only. Case 0f865de52702 (TS 26.501 clause 4.11.2.3: the access token has previously been
 * issued to the Media Session Handler by the CAPIF core function at CAPIF-1e) needs an onboarded API invoker.
 */
class CapifOnboardingUnitTest {
    private val ccf = CapifCoreDouble()
    private val path = "/api-invoker-management/v1/onboardedInvokers"
    private val invokerCertificate = CapifPki.text("invoker.pem")

    @After
    fun stop() = ccf.close()

    private fun invoker(
        credential: String? = "onboarding-credential",
        rootCa: String = CapifPki.text("ca.pem"),
        notificationDestination: String? = "https://msh.invalid/capif-notifications"
    ) = CapifApiInvoker(
        CapifConfiguration(ccf.apiRoot, credential, rootCa, notificationDestination),
        keyPairSource = { CapifPki.invokerKeyPair() }
    )

    private fun enrolmentDetails(
        id: String? = "invoker-1",
        certificate: String? = invokerCertificate,
        secret: String? = "onboarding-secret",
        allowed: List<String>? = listOf("3gpp-maf-session-handling")
    ): String {
        val onboardingInformation = StringBuilder("\"apiInvokerPublicKey\":\"-----BEGIN PUBLIC KEY-----\\nx\\n-----END PUBLIC KEY-----\\n\"")
        if (certificate != null) onboardingInformation.append(",\"apiInvokerCertificate\":${com.google.gson.Gson().toJson(certificate)}")
        if (secret != null) onboardingInformation.append(",\"onboardingSecret\":\"$secret\"")
        val body = StringBuilder("{")
        if (id != null) body.append("\"apiInvokerId\":\"$id\",")
        body.append("\"onboardingInformation\":{$onboardingInformation},\"notificationDestination\":\"https://msh.invalid/capif-notifications\",\"supportedFeatures\":\"0\"")
        if (allowed != null) body.append(",\"apiList\":{\"serviceAPIDescriptions\":[" + allowed.joinToString(",") { "{\"apiName\":\"$it\"}" } + "]}")
        return body.append("}").toString()
    }

    private fun created(body: String = enrolmentDetails()) =
        CapifCoreDouble.Response(201, body, location = "${ccf.apiRoot}$path/onboarding-1")

    private fun failure(block: () -> Unit): IOException {
        try {
            block()
        } catch (e: IOException) {
            return e
        }
        fail("an IOException was expected")
        throw IllegalStateException()
    }

    // TS 29.222 clause 5.5.2.2.2: HTTP POST to the CCF, body APIInvokerEnrolmentDetails (clause 8.4.2.2.3.1: apiInvokerId absent in the request,
    // onboardingInformation with the public key and the notificationDestination mandatory; apiList lists the APIs that the invoker desires)
    @Test
    fun case_0f865de52702_theApiInvokerPostsItsEnrolmentDetailsToTheOnboardedInvokersResource() {
        ccf.answer("POST", path, created())
        invoker().onboard()
        val request = ccf.requests.single()
        assertEquals("POST", request.method)
        assertEquals(path, request.path)
        assertTrue(request.contentType!!.startsWith("application/json"))
        val body = JsonParser().parse(request.body).asJsonObject
        assertFalse("the apiInvokerId is assigned by the CCF and absent from the request", body.has("apiInvokerId"))
        assertEquals(
            CapifPki.pemOfPublicKey(CapifPki.invokerKeyPair().public),
            body["onboardingInformation"].asJsonObject["apiInvokerPublicKey"].asString
        )
        assertEquals("https://msh.invalid/capif-notifications", body["notificationDestination"].asString)
        assertEquals("0", body["supportedFeatures"].asString)
        val apis = body["apiList"].asJsonObject["serviceAPIDescriptions"].asJsonArray
        assertEquals(1, apis.size())
        assertEquals("3gpp-maf-session-handling", apis[0].asJsonObject["apiName"].asString)
    }

    // TS 29.222 clause 5.5.2.2.2 NOTE 4: the onboarding credentials are included in the Authorization header field of the request
    @Test
    fun case_0f865de52702_theOnboardingCredentialIsInTheAuthorizationHeaderField() {
        ccf.answer("POST", path, created())
        invoker(credential = "onboarding-credential").onboard()
        assertEquals("Bearer onboarding-credential", ccf.requests.single().authorization)
    }

    @Test
    fun case_0f865de52702_withoutAnOnboardingCredentialTheRequestCarriesNoAuthorizationHeaderField() {
        ccf.answer("POST", path, created())
        invoker(credential = null).onboard()
        assertNull(ccf.requests.single().authorization)
    }

    // TS 29.222 clause 10.2: for Onboard_API_Invoker the TLS connection is established using the server certificate (no client certificate yet)
    @Test
    fun case_0f865de52702_onboardingUsesTlsWithTheServerCertificateOnly() {
        ccf.answer("POST", path, created())
        invoker().onboard()
        assertNull(ccf.requests.single().clientCertificateCn)
    }

    // TS 33.122 clause 6.1 step 2: the API invoker uses the enrolment information (the root CA certificate) to establish the TLS session
    @Test
    fun case_0f865de52702_aCapifCoreFunctionThatTheRootCaOfTheEnrolmentInformationDoesNotVouchForIsRefused() {
        ccf.answer("POST", path, created())
        failure { invoker(rootCa = CapifPki.text("other-ca.pem")).onboard() }
        assertTrue("nothing is sent to a CCF that cannot be authenticated", ccf.requests.isEmpty())
    }

    // TS 29.222 clause 5.5.2.2.2 item 1.b.iv and TS 33.122 clause 6.1 step 5: the 201 response carries the API invoker ID, the certificate of
    // the API invoker and the onboarding secret
    @Test
    fun case_0f865de52702_theResponseGivesTheApiInvokerIdTheCertificateAndTheOnboardingSecret() {
        ccf.answer("POST", path, created())
        val onboarding = invoker().onboard()
        assertEquals("invoker-1", onboarding.apiInvokerId)
        assertEquals("onboarding-secret", onboarding.onboardingSecret)
        assertEquals(CapifPki.certificate("invoker.pem"), onboarding.clientCertificate)
        assertEquals(CapifPki.invokerKeyPair().private, onboarding.keyPair.private)
    }

    @Test
    fun case_0f865de52702_aOnboardedApiInvokerIsNotOnboardedAgain() {
        ccf.answer("POST", path, created())
        val invoker = invoker()
        val first = invoker.onboard()
        assertTrue(invoker.onboard() === first)
        assertEquals(1, ccf.requests.size)
    }

    // TS 29.222 table 8.4.2.2.3.1-3: 403 Forbidden with the ProblemDetails of clause 8.4.5 (API_INVOKER_NOT_ALLOWED, ONBOARDING_CRI_NOT_MET)
    @Test
    fun case_bf85dc4a740a_aRefusedOnboardingIsAnErrorAndNothingIsCached() {
        ccf.answerOnce("POST", path, CapifCoreDouble.Response(403, "{\"title\":\"Forbidden\",\"cause\":\"API_INVOKER_NOT_ALLOWED\"}", contentType = "application/problem+json"))
        ccf.answer("POST", path, created())
        val invoker = invoker()
        val error = failure { invoker.onboard() }
        assertTrue(error.message!!.contains("403"))
        assertTrue(error.message!!.contains("API_INVOKER_NOT_ALLOWED"))
        // the next attempt asks again
        assertEquals("invoker-1", invoker.onboard().apiInvokerId)
        assertEquals(2, ccf.requests.size)
    }

    // TS 29.222 clause 5.5.2.2.2 item 2: 202 Accepted, the CCF cannot determine the authorization automatically: the on-boarding is not complete
    // until a notification (clause 5.5.2.4) arrives, which the Media Session Handler has no endpoint to receive: it is not onboarded
    @Test
    fun case_bf85dc4a740a_anAcceptedButIncompleteOnboardingIsNotAnOnboarding() {
        ccf.answer("POST", path, CapifCoreDouble.Response(202))
        val error = failure { invoker().onboard() }
        assertTrue(error.message!!.contains("202"))
    }

    // TS 29.222 table 8.4.4.2.2-1: the apiInvokerId shall be present in the responses
    @Test
    fun case_bf85dc4a740a_aResponseWithoutAnApiInvokerIdIsNotAnOnboarding() {
        ccf.answer("POST", path, created(enrolmentDetails(id = null)))
        failure { invoker().onboard() }
    }

    // TS 29.222 clause 10.2: the rest of the CAPIF APIs need certificate based mutual authentication, so a certificate is needed
    @Test
    fun case_bf85dc4a740a_aResponseWithoutACertificateIsNotAnOnboarding() {
        ccf.answer("POST", path, created(enrolmentDetails(certificate = null)))
        failure { invoker().onboard() }
    }

    // TS 29.222 table 8.4.4.2.2-1: when the CCF lists the APIs that the invoker is allowed to invoke, the Maf_SessionHandling API is on it
    @Test
    fun case_bf85dc4a740a_anApiListWithoutTheMediaSessionHandlingApiMeansTheInvokerIsNotAllowedToInvokeIt() {
        ccf.answer("POST", path, created(enrolmentDetails(allowed = listOf("3gpp-monitoring-event"))))
        val error = failure { invoker().onboard() }
        assertTrue(error.message!!.contains("3gpp-maf-session-handling"))
    }

    // TS 33.122 clause 6.1 step 4: the certificate is generated for the public key that the API invoker provided in the request
    @Test
    fun case_bf85dc4a740a_aCertificateOfAnotherKeyIsNotAnOnboarding() {
        ccf.answer("POST", path, created())
        val otherKey = java.security.KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val invoker = CapifApiInvoker(
            CapifConfiguration(ccf.apiRoot, "c", CapifPki.text("ca.pem"), "https://msh.invalid/capif-notifications"),
            keyPairSource = { otherKey }
        )
        failure { invoker.onboard() }
    }

    @Test
    fun case_0f865de52702_aResponseWithoutAnApiListLeavesTheDecisionToTheCapifCoreFunction() {
        ccf.answer("POST", path, created(enrolmentDetails(allowed = null)))
        assertNotNull(invoker().onboard())
    }

    // TS 29.222 table 8.4.4.2.2-1: notificationDestination is mandatory; the specification gives the Media Session Handler no way to receive
    // notifications, so it is a property of the device (implementation choice, the specification is silent): without it no request is made
    @Test
    fun case_bf85dc4a740a_withoutANotificationDestinationNoRequestIsMade() {
        ccf.answer("POST", path, created())
        failure { invoker(notificationDestination = null).onboard() }
        assertTrue(ccf.requests.isEmpty())
    }
}
