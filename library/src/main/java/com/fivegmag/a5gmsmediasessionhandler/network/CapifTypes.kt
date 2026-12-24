package com.fivegmag.a5gmsmediasessionhandler.network

/**
 * The data types of the CAPIF APIs that the Media Session Handler uses as API invoker (TS 29.222 V19.8.0), reduced to the attributes that it
 * sends or reads. Attribute names are those of the clauses 8.1, 8.2, 8.4, 8.5 and 9.1.
 */

/** Clause 8.2.4.2.2, the attributes that the API invoker uses: the API name of the "{apiName}" placeholder of the API URI */
data class CapifServiceApiDescription(
    val apiName: String,
    val apiId: String? = null,
    val aefProfiles: List<CapifAefProfile>? = null
)

/** Clause 8.4.4.2.4 */
data class CapifApiList(val serviceAPIDescriptions: List<CapifServiceApiDescription>? = null)

/** Clause 8.4.4.2.5 */
data class CapifOnboardingInformation(
    val apiInvokerPublicKey: String? = null,
    val apiInvokerCertificate: String? = null,
    val onboardingSecret: String? = null
)

/** Clause 8.4.4.2.2: the request has no apiInvokerId, the response has it */
data class CapifApiInvokerEnrolmentDetails(
    val apiInvokerId: String? = null,
    val onboardingInformation: CapifOnboardingInformation? = null,
    val notificationDestination: String? = null,
    val apiList: CapifApiList? = null,
    val supportedFeatures: String? = null
)

/** Clause 8.2.4.2.3 */
data class CapifInterfaceDescription(
    val ipv4Addr: String? = null,
    val ipv6Addr: String? = null,
    val fqdn: String? = null,
    val port: Int? = null,
    val apiPrefix: String? = null,
    val securityMethods: List<String>? = null
)

/** Clause 8.2.4.2.4 */
data class CapifAefProfile(
    val aefId: String? = null,
    val securityMethods: List<String>? = null,
    val domainName: String? = null,
    val interfaceDescriptions: List<CapifInterfaceDescription>? = null
)

/** Clause 8.1.4.2.2 */
data class CapifDiscoveredApis(val serviceAPIDescriptions: List<CapifServiceApiDescription>? = null)

/** Clause 8.5.4.2.3 */
data class CapifSecurityInformation(
    val aefId: String? = null,
    val prefSecurityMethods: List<String>? = null,
    val selSecurityMethod: String? = null,
    val authenticationInfo: String? = null,
    val authorizationInfo: String? = null
)

/** Clause 8.5.4.2.2 */
data class CapifServiceSecurity(
    val securityInfo: List<CapifSecurityInformation>? = null,
    val notificationDestination: String? = null,
    val supportedFeatures: String? = null
)

/** Clause 9.1.4.2.2 */
data class CapifCheckAuthenticationReq(val apiInvokerId: String, val supportedFeatures: String)
