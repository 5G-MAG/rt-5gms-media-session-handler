package com.fivegmag.a5gmsmediasessionhandler

import com.fivegmag.a5gmsmediasessionhandler.controller.ReportingWindow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReportingWindowUnitTest {
    @Test
    fun case_14784eab4e7c_26f0950f7dc0_e44af2ac14f8_66af27c6ccb0_withoutOffsetAndDurationReportingCoversTheWholeSession() {
        val window = ReportingWindow(null, null)
        assertTrue(window.contains(0))
        assertTrue(window.contains(3_600_000))
        assertFalse(window.isSingleReport)
    }

    @Test
    fun case_14784eab4e7c_e959afac9eb1_b59ab7a4713d_reportingStartsAtTheOffset() {
        val window = ReportingWindow(10, null)
        assertFalse(window.contains(9_999))
        assertTrue(window.contains(10_000))
        assertTrue(window.contains(600_000))
    }

    @Test
    fun case_26f0950f7dc0_c6bae07b7b1f_21eba0f31706_reportingStopsTheDurationAfterTheOffset() {
        val window = ReportingWindow(10, 20)
        assertFalse(window.contains(5_000))
        assertTrue(window.contains(10_000))
        assertTrue(window.contains(30_000))
        assertFalse(window.contains(30_001))
        assertTrue(window.hasEnded(30_001))
    }

    @Test
    fun case_26f0950f7dc0_28f1490c8f75_aDurationOfZeroIsASingleReportAtTheOffset() {
        val window = ReportingWindow(7, 0)
        assertTrue(window.isSingleReport)
        assertEquals(7_000, window.startOffsetMs)
        assertTrue(window.contains(7_000))
        assertTrue(window.hasEnded(7_001))
    }

    @Test
    fun case_14784eab4e7c_26f0950f7dc0_2cce061f8ca0_aNegativeValueIsTakenAsZero() {
        val window = ReportingWindow(-5, -1)
        assertEquals(0, window.startOffsetMs)
        assertTrue(window.contains(0))
    }
}
