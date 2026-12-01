package com.ryoo.easyhealth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone

class GlucoseTimeWeightedAverageTest {
    private val hourMillis = 60L * 60L * 1000L
    private val dayMillis = 24L * hourMillis

    private fun timestampAt(dayOffset: Int, hourOfDay: Int, minute: Int = 0): Long {
        val cal = Calendar.getInstance(TimeZone.getDefault()).apply {
            set(2026, Calendar.NOVEMBER, 1, hourOfDay, minute, 0)
            set(Calendar.MILLISECOND, 0)
            add(Calendar.DAY_OF_YEAR, dayOffset)
        }
        return cal.timeInMillis
    }

    @Test
    fun trapezoidalIntegrationUsesTheLinearMeanBetweenReadings() {
        val records = buildList {
            for (day in 0 until 8) {
                add(VitalRecord("f_$day", "본인", "혈당", "100", timestampAt(day, 7), "Meter A"))
                add(VitalRecord("p_$day", "본인", "혈당", "160", timestampAt(day, 13, 30), "Meter A"))
            }
        }
        val estimate = calculateTimeWeightedGlucoseEstimate(records, timestampAt(7, 14))
        assertNotNull(estimate)
        assertEquals(130.0, estimate!!.averageMgDl, 0.1)
        assertEquals((130.0 + 46.7) / 28.7, estimate.estimatedA1cPercent, 0.01)
    }

    @Test
    fun recentThirtyDaysAndPreviousSixtyDaysHaveEqualInfluence() {
        val records = buildList {
            for (day in 0 until 12) {
                add(VitalRecord("old_f_$day", "본인", "혈당", "100", timestampAt(day, 7), "Meter A"))
                add(VitalRecord("old_p_$day", "본인", "혈당", "110", timestampAt(day, 13, 30), "Meter A"))
            }
            for (day in 70 until 82) {
                add(VitalRecord("new_f_$day", "본인", "혈당", "200", timestampAt(day, 7), "Meter A"))
                add(VitalRecord("new_p_$day", "본인", "혈당", "210", timestampAt(day, 13, 30), "Meter A"))
            }
        }
        val estimate = calculateTimeWeightedGlucoseEstimate(records, timestampAt(89, 14))
        assertNotNull(estimate)
        assertEquals(155.0, estimate!!.averageMgDl, 0.2)
    }

    @Test
    fun fastingOnlyReadingsKeepTheContextCorrection() {
        val records = (0 until 15).map { day ->
            VitalRecord("fast_$day", "본인", "혈당", "100", timestampAt(day, 7), "Meter A")
        }
        val estimate = calculateTimeWeightedGlucoseEstimate(
            records, timestampAt(14, 8), maxGapMillis = 25L * hourMillis
        )
        assertNotNull(estimate)
        assertEquals(122.0, estimate!!.averageMgDl, 0.1)
    }

    @Test
    fun intervalsLongerThanMaximumGapAreExcludedFromCoverage() {
        val records = buildList {
            for (day in 0 until 8) {
                add(VitalRecord("a_$day", "본인", "혈당", "110", timestampAt(day, 7), "Meter A"))
                add(VitalRecord("b_$day", "본인", "혈당", "140", timestampAt(day, 9), "Meter A"))
            }
        }
        val estimate = calculateTimeWeightedGlucoseEstimate(
            records, timestampAt(7, 10), maxGapMillis = 6L * hourMillis,
            minimumCoveredMillis = 12L * hourMillis
        )
        assertNotNull(estimate)
        assertEquals(8, estimate!!.intervalCount)
        assertEquals(16.0, estimate.coveredHours, 0.001)
    }

    @Test
    fun simultaneousReadingsFromDifferentMetersShareOneTimePoint() {
        val records = buildList {
            for (day in 0 until 8) {
                add(VitalRecord("a_$day", "본인", "혈당", "90", timestampAt(day, 7), "Meter A"))
                add(VitalRecord("b_$day", "본인", "혈당", "110", timestampAt(day, 7), "Meter B"))
                add(VitalRecord("c_$day", "본인", "혈당", "150", timestampAt(day, 13, 30), "Meter A"))
                add(VitalRecord("d_$day", "본인", "혈당", "170", timestampAt(day, 13, 30), "Meter B"))
            }
        }
        val estimate = calculateTimeWeightedGlucoseEstimate(records, timestampAt(7, 14))
        assertNotNull(estimate)
        assertEquals(16, estimate!!.measurementCount)
        assertEquals(130.0, estimate.averageMgDl, 0.2)
    }

    @Test
    fun duplicateAndOutOfOrderRecordsAreHandled() {
        val records = buildList {
            for (day in 7 downTo 0) {
                add(VitalRecord("a_$day", "본인", "혈당", "100", timestampAt(day, 7), "Meter A"))
                add(VitalRecord("dup_$day", "본인", "혈당", "100", timestampAt(day, 7), "Meter A"))
                add(VitalRecord("b_$day", "본인", "혈당", "160", timestampAt(day, 13, 30), "Meter A"))
            }
        }
        val estimate = calculateTimeWeightedGlucoseEstimate(records, timestampAt(7, 14))
        assertNotNull(estimate)
        assertEquals(16, estimate!!.measurementCount)
        assertEquals(130.0, estimate.averageMgDl, 0.2)
    }

    @Test
    fun insufficientMeasurementsOrSpanReturnsNull() {
        val base = timestampAt(0, 7)
        val tooFew = (0 until 10).map { i ->
            VitalRecord("id_$i", "본인", "혈당", "110", base + i * hourMillis, "Meter A")
        }
        assertNull(calculateTimeWeightedGlucoseEstimate(tooFew, base + 10 * hourMillis))
    }
}
