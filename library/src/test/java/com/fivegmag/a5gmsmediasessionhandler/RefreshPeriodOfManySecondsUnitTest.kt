package com.fivegmag.a5gmsmediasessionhandler

import com.fivegmag.a5gmsmediasessionhandler.controller.ServiceAccessInformationController
import okhttp3.Headers.Companion.headersOf
import org.junit.Assert.assertEquals
import org.junit.Test
import retrofit2.Retrofit

/**
 * The periodicity of the checks for updated Service Access Information is guided by the max-age of Cache-Control and by Expires (clause 5.3.2.3 of
 * TS 26.510). The periods are Long values in seconds and -1 stands for a period that the response does not give: a period of 4294967295 seconds (about 136
 * years) is -1 when it is cut to 32 bits, and was taken for no period at all, so that the default refresh period applied instead of the one the Media AF gave.
 */
class RefreshPeriodOfManySecondsUnitTest {
    private val controller = ServiceAccessInformationController(HashMap(), Retrofit.Builder())
    private val manySeconds = 4_294_967_295L

    @Test
    fun aMaxAgeThatIsMinusOneInThirtyTwoBitsIsAMaxAge() = assertEquals(manySeconds, controller.getRefreshTimerValue(manySeconds, -1, 10))

    @Test
    fun anExpiresThatIsMinusOneInThirtyTwoBitsIsAnExpires() = assertEquals(manySeconds, controller.getRefreshTimerValue(-1, manySeconds, 10))

    @Test
    fun theAgeIsTakenFromAMaxAgeThatIsMinusOneInThirtyTwoBits() {
        val headers = headersOf("Cache-Control", "max-age=$manySeconds", "Age", "10")
        assertEquals(manySeconds - 10, controller.getFreshnessSeconds(headers, 1_800_000_000_000L))
    }

    // The control: a period that is not -1 in thirty-two bits was always taken
    @Test
    fun aMaxAgeOfOneDayIsTaken() = assertEquals(86_400L, controller.getRefreshTimerValue(86_400, -1, 10))
}
