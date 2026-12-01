package com.ryoo.easyhealth

import java.util.Calendar
import kotlin.math.abs
import kotlin.math.exp

internal data class TimeWeightedGlucoseEstimate(
    val averageMgDl: Double,
    val estimatedA1cPercent: Double,
    val measurementCount: Int,
    val intervalCount: Int,
    val coveredMillis: Long,
    val firstTimestamp: Long,
    val lastTimestamp: Long
) {
    val coveredHours: Double
        get() = coveredMillis / 3_600_000.0
}

private enum class GlucoseSlot {
    FASTING_OR_PREMEAL, // 공복 및 식전
    POSTMEAL,           // 식후 (아침/점심/저녁 식후)
    BEDTIME_OR_OTHER    // 취침전 및 기타
}

private fun classifyGlucoseSlot(timestamp: Long, profile: PersonProfile?): GlucoseSlot {
    val cal = Calendar.getInstance().apply { timeInMillis = timestamp }
    val minute = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)

    fun parse(v: String?): Int? {
        if (v.isNullOrBlank()) return null
        val p = v.split(":")
        val h = p.getOrNull(0)?.toIntOrNull() ?: return null
        val m = p.getOrNull(1)?.toIntOrNull() ?: return null
        return if (h in 0..23 && m in 0..59) h * 60 + m else null
    }

    // 프로필에 식사 시간이 설정된 경우 정밀 분류
    val breakfast = parse(profile?.breakfastTime)
    val lunch = parse(profile?.lunchTime)
    val dinner = parse(profile?.dinnerTime)
    val meals = listOfNotNull(breakfast, lunch, dinner)

    if (meals.isNotEmpty()) {
        // 식사 기준시간 직후 0분 ~ 210분(3.5시간) 사이는 '식후'로 분류
        val isPostMeal = meals.any { mealMin ->
            val diffAfter = (minute - mealMin + 1440) % 1440
            diffAfter in 0..210
        }
        if (isPostMeal) return GlucoseSlot.POSTMEAL

        // 식사 기준시간 직전 120분 이내 또는 기상~아침 사이는 '공복/식전'
        val isPreMeal = meals.any { mealMin ->
            val diffBefore = (mealMin - minute + 1440) % 1440
            diffBefore in 1..120
        }
        if (isPreMeal) return GlucoseSlot.FASTING_OR_PREMEAL

        val wake = parse(profile?.wakeTime)
        if (wake != null && breakfast != null) {
            val isFasting = if (wake <= breakfast) minute in wake until breakfast
            else minute >= wake || minute < breakfast
            if (isFasting) return GlucoseSlot.FASTING_OR_PREMEAL
        }
        return GlucoseSlot.BEDTIME_OR_OTHER
    }

    // 프로필 시간이 비어있는 경우 일반 한국인 식사 패턴(08:00, 12:30, 19:00) 기준 추정
    return when (minute) {
        in 300..479 -> GlucoseSlot.FASTING_OR_PREMEAL     // 05:00 ~ 07:59 (아침 공복)
        in 480..659 -> GlucoseSlot.POSTMEAL               // 08:00 ~ 10:59 (아침 식후)
        in 660..749 -> GlucoseSlot.FASTING_OR_PREMEAL     // 11:00 ~ 12:29 (점심 식전)
        in 750..929 -> GlucoseSlot.POSTMEAL               // 12:30 ~ 15:29 (점심 식후)
        in 930..1139 -> GlucoseSlot.FASTING_OR_PREMEAL    // 15:30 ~ 18:59 (저녁 식전)
        in 1140..1319 -> GlucoseSlot.POSTMEAL             // 19:00 ~ 21:59 (저녁 식후)
        else -> GlucoseSlot.BEDTIME_OR_OTHER              // 22:00 ~ 04:59 (취침전/야간)
    }
}

internal fun calculateTimeWeightedGlucoseEstimate(
    records: List<VitalRecord>,
    nowMillis: Long,
    profile: PersonProfile? = null,
    lookbackDays: Int = 90,
    maxGapMillis: Long = 10L * 60L * 60L * 1000L, // 야간 수면 및 식후→다음날 아침(10시간) 구간 보존
    minimumMeasurements: Int = 14,
    minimumSpanMillis: Long = 7L * 24L * 60L * 60L * 1000L,
    minimumCoveredMillis: Long = 24L * 60L * 60L * 1000L
): TimeWeightedGlucoseEstimate? {
    val millisPerDay = 24L * 60L * 60L * 1000L
    val windowStart = nowMillis - lookbackDays.toLong() * millisPerDay

    val uniqueReadings = records.asSequence()
        .filter { it.type == "혈당" && it.timestamp in windowStart..nowMillis }
        .mapNotNull { record ->
            val value = record.value.trim().toDoubleOrNull()
            if (value == null || !value.isFinite() || value <= 0.0) null
            else Triple(record.source.ifBlank { "기기 미지정" }, record.timestamp, value)
        }
        .distinct()
        .toList()

    val samples = uniqueReadings
        .groupBy { it.second }
        .toSortedMap()
        .map { (timestamp, readings) -> timestamp to readings.map { it.third }.average() }

    if (samples.size < minimumMeasurements) return null
    val firstTimestamp = samples.first().first
    val lastTimestamp = samples.last().first
    if (lastTimestamp - firstTimestamp < minimumSpanMillis) return null

    // 1. 최근 데이터 가중치(지수 감쇠, 최근 30일 비중 상향)를 적용한 시간대별 평균 산출
    val decayLambda = 0.0231 // ln(2) / 30일
    var preMealWeightedSum = 0.0
    var preMealWeight = 0.0
    var postMealWeightedSum = 0.0
    var postMealWeight = 0.0
    var otherWeightedSum = 0.0
    var otherWeight = 0.0

    samples.forEach { (ts, glucose) ->
        val daysAgo = ((nowMillis - ts).coerceAtLeast(0L)).toDouble() / millisPerDay.toDouble()
        val w = exp(-decayLambda * daysAgo)
        when (classifyGlucoseSlot(ts, profile)) {
            GlucoseSlot.FASTING_OR_PREMEAL -> {
                preMealWeightedSum += glucose * w
                preMealWeight += w
            }
            GlucoseSlot.POSTMEAL -> {
                postMealWeightedSum += glucose * w
                postMealWeight += w
            }
            GlucoseSlot.BEDTIME_OR_OTHER -> {
                otherWeightedSum += glucose * w
                otherWeight += w
            }
        }
    }

    // 2. 유효 커버 시간 계산 (기존 UI 표시용 통계 유지)
    var coveredMillis = 0L
    var intervalCount = 0
    for (i in 0 until samples.lastIndex) {
        val interval = samples[i + 1].first - samples[i].first
        if (interval in 1..maxGapMillis) {
            coveredMillis += interval
            intervalCount++
        }
    }
    if (intervalCount == 0 || coveredMillis < minimumCoveredMillis) return null

    val preAvg = if (preMealWeight > 0) preMealWeightedSum / preMealWeight else null
    val postAvg = if (postMealWeight > 0) postMealWeightedSum / postMealWeight else null
    val otherAvg = if (otherWeight > 0) otherWeightedSum / otherWeight else null

    // 3. 하루 24시간 생리학적 혈당 분포 비율 반영 (과소추정 방지 핵심 로직)
    // 하루 중 공복/식전 기저 구간 약 55%, 식후 상승 구간 약 30%, 취침/야간 구간 약 15% 비중 적용
    val effectiveMeanGlucose = when {
        preAvg != null && postAvg != null && otherAvg != null ->
            (preAvg * 0.55) + (postAvg * 0.30) + (otherAvg * 0.15)
        preAvg != null && postAvg != null ->
            (preAvg * 0.65) + (postAvg * 0.35)
        preAvg != null && postAvg == null -> {
            // 식후 혈당을 전혀 재지 않고 공복/식전만 잰 경우:
            // 공복 혈당만으로는 식후 상승분이 누락되므로 임상적 식후 상승 오프셋(+22 mg/dL) 보정
            val base = if (otherAvg != null) (preAvg * 0.75 + otherAvg * 0.25) else preAvg
            base + 22.0
        }
        postAvg != null && preAvg == null -> {
            // 식후만 잰 경우: 식후 혈당에서 기저 하락분(-18 mg/dL) 보정
            val base = if (otherAvg != null) (postAvg * 0.75 + otherAvg * 0.25) else postAvg
            (base - 18.0).coerceAtLeast(70.0)
        }
        else -> otherAvg ?: samples.map { it.second }.average()
    }

    // ADAG 공식 기반 당화혈색소 환산
    val estimatedA1c = (effectiveMeanGlucose + 46.7) / 28.7

    return TimeWeightedGlucoseEstimate(
        averageMgDl = effectiveMeanGlucose,
        estimatedA1cPercent = estimatedA1c,
        measurementCount = samples.size,
        intervalCount = intervalCount,
        coveredMillis = coveredMillis,
        firstTimestamp = firstTimestamp,
        lastTimestamp = lastTimestamp
    )
}
