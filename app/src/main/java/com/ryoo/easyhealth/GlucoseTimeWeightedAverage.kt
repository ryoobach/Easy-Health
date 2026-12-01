package com.ryoo.easyhealth

import java.util.Calendar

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
    FASTING_OR_PREMEAL,
    POSTMEAL,
    BEDTIME_OR_OTHER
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

    val breakfast = parse(profile?.breakfastTime)
    val lunch = parse(profile?.lunchTime)
    val dinner = parse(profile?.dinnerTime)
    val meals = listOfNotNull(breakfast, lunch, dinner)

    if (meals.isNotEmpty()) {
        val isPostMeal = meals.any { mealMin ->
            val diffAfter = (minute - mealMin + 1440) % 1440
            diffAfter in 0..210
        }
        if (isPostMeal) return GlucoseSlot.POSTMEAL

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

    return when (minute) {
        in 300..479 -> GlucoseSlot.FASTING_OR_PREMEAL
        in 480..659 -> GlucoseSlot.POSTMEAL
        in 660..749 -> GlucoseSlot.FASTING_OR_PREMEAL
        in 750..929 -> GlucoseSlot.POSTMEAL
        in 930..1139 -> GlucoseSlot.FASTING_OR_PREMEAL
        in 1140..1319 -> GlucoseSlot.POSTMEAL
        else -> GlucoseSlot.BEDTIME_OR_OTHER
    }
}

private data class GlucoseArea(var area: Double = 0.0, var millis: Long = 0L) {
    fun add(startValue: Double, endValue: Double, duration: Long) {
        if (duration <= 0L) return
        area += ((startValue + endValue) / 2.0) * duration.toDouble()
        millis += duration
    }

    fun mean(): Double? = if (millis > 0L) area / millis.toDouble() else null
}

private data class RecencyBucket(
    val total: GlucoseArea = GlucoseArea(),
    val slots: MutableSet<GlucoseSlot> = mutableSetOf()
)

internal fun calculateTimeWeightedGlucoseEstimate(
    records: List<VitalRecord>,
    nowMillis: Long,
    profile: PersonProfile? = null,
    lookbackDays: Int = 90,
    maxGapMillis: Long = 12L * 60L * 60L * 1000L,
    minimumMeasurements: Int = 14,
    minimumSpanMillis: Long = 7L * 24L * 60L * 60L * 1000L,
    minimumCoveredMillis: Long = 24L * 60L * 60L * 1000L
): TimeWeightedGlucoseEstimate? {
    val millisPerDay = 24L * 60L * 60L * 1000L
    val windowStart = nowMillis - lookbackDays.toLong() * millisPerDay
    val recentStart = nowMillis - 30L * millisPerDay

    val samples = records.asSequence()
        .filter { it.type == "혈당" && it.timestamp in windowStart..nowMillis }
        .mapNotNull { record ->
            val value = record.value.trim().toDoubleOrNull()
            if (value == null || !value.isFinite() || value <= 0.0) null
            else Triple(record.source.ifBlank { "기기 미지정" }, record.timestamp, value)
        }
        .distinct()
        .groupBy { it.second }
        .toSortedMap()
        .map { (timestamp, readings) -> timestamp to readings.map { it.third }.average() }

    if (samples.size < minimumMeasurements) return null
    val firstTimestamp = samples.first().first
    val lastTimestamp = samples.last().first
    if (lastTimestamp - firstTimestamp < minimumSpanMillis) return null

    val recent = RecencyBucket()
    val previous = RecencyBucket()

    samples.forEach { (timestamp, _) ->
        val bucket = if (timestamp >= recentStart) recent else previous
        bucket.slots.add(classifyGlucoseSlot(timestamp, profile))
    }

    var coveredMillis = 0L
    var intervalCount = 0

    // Linear interpolation + trapezoidal integration. Split at the 30-day boundary
    // so the recent 30 days and preceding 60 days can each receive exactly 50% weight.
    for (i in 0 until samples.lastIndex) {
        val (t0, g0) = samples[i]
        val (t1, g1) = samples[i + 1]
        val gap = t1 - t0
        if (gap !in 1..maxGapMillis) continue

        val cuts = mutableListOf(t0, t1)
        if (recentStart in (t0 + 1) until t1) cuts.add(recentStart)
        cuts.sort()

        for (j in 0 until cuts.lastIndex) {
            val a = cuts[j]
            val b = cuts[j + 1]
            val ratioA = (a - t0).toDouble() / gap.toDouble()
            val ratioB = (b - t0).toDouble() / gap.toDouble()
            val valueA = g0 + (g1 - g0) * ratioA
            val valueB = g0 + (g1 - g0) * ratioB
            val midpoint = a + (b - a) / 2L
            val bucket = if (midpoint >= recentStart) recent else previous
            bucket.total.add(valueA, valueB, b - a)
        }

        coveredMillis += gap
        intervalCount++
    }

    if (intervalCount == 0 || coveredMillis < minimumCoveredMillis) return null

    fun contextualMean(bucket: RecencyBucket): Double? {
        val mean = bucket.total.mean() ?: return null
        // When the available measurements represent only fasting/pre-meal or
        // only post-meal checks, retain the existing conservative context correction.
        return when {
            bucket.slots == setOf(GlucoseSlot.FASTING_OR_PREMEAL) -> mean + 22.0
            bucket.slots == setOf(GlucoseSlot.POSTMEAL) -> (mean - 18.0).coerceAtLeast(70.0)
            else -> mean
        }
    }

    val recentMean = contextualMean(recent)
    val previousMean = contextualMean(previous)
    val effectiveMeanGlucose = when {
        recentMean != null && previousMean != null -> recentMean * 0.5 + previousMean * 0.5
        recentMean != null -> recentMean
        previousMean != null -> previousMean
        else -> return null
    }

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
