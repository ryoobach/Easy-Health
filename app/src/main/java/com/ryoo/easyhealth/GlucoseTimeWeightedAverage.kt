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
    fun fastingAndPostMealRatiosPreventUnderestimation() {
        // 아침 공복(07:00) 100 mg/dL, 점심 식후(13:30) 160 mg/dL 패턴
        val records = buildList {
            for (day in 0 until 8) {
                add(VitalRecord("id_${day}_1", "홍길동", "혈당", "100", timestampAt(day, 7, 0), "Meter A"))
                add(VitalRecord("id_${day}_2", "홍길동", "혈당", "160", timestampAt(day, 13, 30), "Meter A"))
            }
        }
        val now = timestampAt(7, 14, 0)
        val estimate = calculateTimeWeightedGlucoseEstimate(records, now)

        assertNotNull(estimate)
        // 공복(65%) * 100 + 식후(35%) * 160 = 121.0 mg/dL 부근 (최근 가중치 포함)
        assertEquals(121.0, estimate!!.averageMgDl, 0.5)
        assertEquals((121.0 + 46.7) / 28.7, estimate.estimatedA1cPercent, 0.05)
    }

    @Test
    fun fastingOnlyMeasurementsApplyPostMealOffset() {
        // 공복 혈당(07:00)만 100 mg/dL으로 측정한 경우 과소추정 방지를 위해 +22 보정 적용
        val records = buildList {
            for (day in 0 until 15) {
                add(VitalRecord("id_$day", "홍길동", "혈당", "100", timestampAt(day, 7, 0), "Meter A"))
            }
        }
        val now = timestampAt(14, 8, 0)
        // 하루 1회 24시간 간격이므로 maxGapMillis를 25시간으로 허용하여 검증
        val estimate = calculateTimeWeightedGlucoseEstimate(
            records = records,
            nowMillis = now,
            maxGapMillis = 25L * hourMillis
        )

        assertNotNull(estimate)
        assertEquals(122.0, estimate!!.averageMgDl, 0.1)
    }

    @Test
    fun longMeasurementGapAboveMaxGapIsExcludedFromCoveredMillis() {
        val records = buildList {
            for (day in 0 until 8) {
                add(VitalRecord("id_${day}_1", "홍길동", "혈당", "110", timestampAt(day, 7, 0), "Meter A"))
                add(VitalRecord("id_${day}_2", "홍길동", "혈당", "140", timestampAt(day, 9, 0), "Meter A"))
            }
        }
        val now = timestampAt(7, 10, 0)
        val estimate = calculateTimeWeightedGlucoseEstimate(
            records = records,
            nowMillis = now,
            maxGapMillis = 6L * hourMillis, // 2시간 간격만 포함, 22시간 간격은 제외
            minimumCoveredMillis = 12L * hourMillis // 총 16시간 커버를 허용하도록 기준 조정
        )

        assertNotNull(estimate)
        assertEquals(8, estimate!!.intervalCount)
        assertEquals(16.0, estimate.coveredHours, 0.001)
    }

    @Test
    fun simultaneousReadingsFromDifferentMetersShareOneTimePoint() {
        val records = buildList {
            for (day in 0 until 8) {
                val ts1 = timestampAt(day, 7, 0)
                val ts2 = timestampAt(day, 13, 30)
                add(VitalRecord("id_${day}_1", "홍길동", "혈당", "90", ts1, "Meter A"))
                add(VitalRecord("id_${day}_2", "홍길동", "혈당", "110", ts1, "Meter B")) // 평균 100
                add(VitalRecord("id_${day}_3", "홍길동", "혈당", "150", ts2, "Meter A"))
                add(VitalRecord("id_${day}_4", "홍길동", "혈당", "170", ts2, "Meter B")) // 평균 160
            }
        }
        val now = timestampAt(7, 14, 0)
        val estimate = calculateTimeWeightedGlucoseEstimate(records, now)

        assertNotNull(estimate)
        assertEquals(16, estimate!!.measurementCount)
        assertEquals(121.0, estimate.averageMgDl, 0.5)
    }

    @Test
    fun duplicatesAndOutOfOrderRecordsAreHandled() {
        val records = buildList {
            for (day in 7 downTo 0) {
                val ts1 = timestampAt(day, 7, 0)
                val ts2 = timestampAt(day, 13, 30)
                add(VitalRecord("id_${day}_1", "홍길동", "혈당", "100", ts1, "Meter A"))
                add(VitalRecord("id_${day}_2", "홍길동", "혈당", "100", ts1, "Meter A")) // 동일 기기 중복
                add(VitalRecord("id_${day}_3", "홍길동", "혈당", "160", ts2, "Meter A"))
            }
        }
        val now = timestampAt(7, 14, 0)
        val estimate = calculateTimeWeightedGlucoseEstimate(records, now)

        assertNotNull(estimate)
        assertEquals(16, estimate!!.measurementCount)
        assertEquals(121.0, estimate.averageMgDl, 0.5)
    }

    @Test
    fun insufficientMeasurementsOrSpanReturnsNull() {
        val base = timestampAt(0, 7, 0)
        val tooFew = (0 until 10).map { i ->
            VitalRecord("id_$i", "홍길동", "혈당", "110", base + i * hourMillis, "Meter A")
        }
        assertNull(calculateTimeWeightedGlucoseEstimate(tooFew, base + 10 * hourMillis))
    }
}
