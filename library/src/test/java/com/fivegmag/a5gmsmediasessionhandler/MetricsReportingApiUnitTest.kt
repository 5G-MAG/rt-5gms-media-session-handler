package com.fivegmag.a5gmsmediasessionhandler

import com.fivegmag.a5gmscommonlibrary.helpers.ContentTypes
import com.fivegmag.a5gmsmediasessionhandler.network.IMetricsReportingApi
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Assert.assertEquals
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.http.Headers

class MetricsReportingApiUnitTest {
    // TS 26.247 clause 10.6.1: the MIME type of an XML-formatted QoE report
    @Test
    fun case_e59eaa71dfa8_50bc392cb964_797531b72518_3bba5838049e_qoeReportIsSentWithTheQoeReportMediaType() {
        val method = IMetricsReportingApi::class.java.methods.first { it.name == "sendMetricsReport" }
        val headers = method.getAnnotation(Headers::class.java)!!.value
        assertEquals(listOf("Content-Type: " + ContentTypes.QOE_REPORT_XML), headers.toList())
        assertEquals("application/3gpdash-qoe-report+xml", ContentTypes.QOE_REPORT_XML)
    }

    // Clause 9.1 (table 9.1-1) and clause 9.5.2: below the Provisioning Session the Metrics Reporting endpoint collection is metrics-reporting, and what it holds is
    // the Metrics Reporting operation {metricsReportingConfigurationId}, for which only POST is allowed; the report is the body of the request
    @Test
    fun case_99950d75d73c_de4b30505d92_aMetricsReportIsPostedToTheConfigurationIdentifierUnderTheMetricsReportingCollection() {
        MediaAfDouble().use { af ->
            af.answer("POST", "provisioning-sessions/ps1/metrics-reporting/m1", MediaAfDouble.Response(204))
            val api = Retrofit.Builder().client(OkHttpClient()).baseUrl(af.baseUrl).build().create(IMetricsReportingApi::class.java)
            val body = "<ReceptionReport/>".toRequestBody(ContentTypes.QOE_REPORT_XML.toMediaType())
            assertEquals(204, api.sendMetricsReport("ps1", "m1", "Bearer t", body)!!.execute().code())
            val request = af.requests.single()
            assertEquals("POST", request.method)
            assertEquals("/3gpp-maf-session-handling/v1/provisioning-sessions/ps1/metrics-reporting/m1", request.path)
            assertEquals("<ReceptionReport/>", request.body)
            assertEquals("Bearer t", request.authorization)
        }
    }
}
