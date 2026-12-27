package com.himlaweather.app

import java.util.Calendar
import java.util.TimeZone
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Drone flight suitability (sub-250g class) and local photography phenomena
 * (Rime Frost / Rimfrost and Norrköping Harbor / Norsholm River Fog / Sjörök).
 *
 * Pure Kotlin with no Android Context dependency so all rules can be unit-tested
 * directly with mock weather payloads.
 */
object DroneConditions {

    enum class Status { GO, CAUTION, NOGO }

    enum class Reason { NONE, GUSTS, WIND, PRECIP, THUNDER, COLD, FOG }

    enum class LightQuality { CLEAR, PARTLY, FLAT, DARK }

    enum class PhenomenonKind { RIME_FROST, SEA_SMOKE }

    data class Config(
        val goMaxWind: Double = 6.0,
        val goMaxGust: Double = 9.0,
        val cautionMaxWind: Double = 8.0,
        val cautionMaxGust: Double = 11.5,
        val cautionMinTemp: Double = -5.0,
        val nogoMinTemp: Double = -10.0,
        val twilightMarginMs: Long = 30 * 60_000L,
        val seaSmokeThreshold: Int = 50,
        val harborCenterLat: Double = 58.552,
        val harborCenterLon: Double = 16.103,
        val harborRadiusKm: Double = 35.0,
    )

    data class FlightAssessment(
        val status: Status,
        val reason: Reason,
        val light: LightQuality,
    )

    data class PhenomenonAlert(
        val kind: PhenomenonKind,
        val score: Int,
        val targetTimeMs: Long,
        val isTomorrow: Boolean,
        val highConfidence: Boolean,
    )

    // ------------------------------------------------------ flight suitability

    fun evaluateHour(
        hour: HomeWidgets.Hour,
        today: HomeWidgets.Day?,
        radarWet: Boolean = false,
        config: Config = Config(),
    ): FlightAssessment {
        val thunder = hour.icon.length >= 4 && hour.icon[3] == '1'
        val fog = hour.fog >= 0.4 || (hour.icon.length >= 5 && hour.icon[4] == '1')
        val light = lightQuality(hour.time, hour.cloud, today, config)

        val (status, reason) = when {
            thunder -> Status.NOGO to Reason.THUNDER
            radarWet || hour.wet -> Status.NOGO to Reason.PRECIP
            hour.gust > config.cautionMaxGust -> Status.NOGO to Reason.GUSTS
            hour.wind > config.cautionMaxWind -> Status.NOGO to Reason.WIND
            hour.temp < config.nogoMinTemp -> Status.NOGO to Reason.COLD
            hour.gust > config.goMaxGust -> Status.CAUTION to Reason.GUSTS
            hour.wind > config.goMaxWind -> Status.CAUTION to Reason.WIND
            hour.mm >= 0.05 && hour.chance >= 0.1 -> Status.CAUTION to Reason.PRECIP
            hour.temp < config.cautionMinTemp -> Status.CAUTION to Reason.COLD
            fog -> Status.CAUTION to Reason.FOG
            else -> Status.GO to Reason.NONE
        }
        return FlightAssessment(status, reason, light)
    }

    /**
     * Overall daytime flight suitability for an upcoming day row in the large widget.
     */
    fun evaluateDay(
        day: HomeWidgets.Day,
        config: Config = Config(),
    ): Status {
        val thunder = day.icon.length >= 4 && day.icon[3] == '1'
        return when {
            thunder -> Status.NOGO
            day.mm >= 2.0 || (day.mm >= 1.0 && day.chance >= 0.5) -> Status.NOGO
            day.gust > config.cautionMaxGust || day.wind > config.cautionMaxWind -> Status.NOGO
            day.hi < config.nogoMinTemp -> Status.NOGO
            day.gust > config.goMaxGust || day.wind > config.goMaxWind -> Status.CAUTION
            day.mm >= 0.5 || (day.mm >= 0.3 && day.chance >= 0.3) -> Status.CAUTION
            day.hi < config.cautionMinTemp -> Status.CAUTION
            else -> Status.GO
        }
    }

    /**
     * Active photo light covers [rise - 30 min, set + 30 min] (twilight / golden hour).
     */
    fun lightQuality(
        timeMs: Long,
        cloud: Double,
        day: HomeWidgets.Day?,
        config: Config = Config(),
    ): LightQuality {
        val lit = if (day != null) {
            if (day.polar) {
                false
            } else {
                val rise = day.rise
                val set = day.set
                if (rise == null || set == null) {
                    true // midnight sun
                } else {
                    timeMs in (rise - config.twilightMarginMs)..(set + config.twilightMarginMs)
                }
            }
        } else {
            true
        }
        if (!lit) return LightQuality.DARK
        return when {
            cloud < 35.0 -> LightQuality.CLEAR
            cloud <= 75.0 -> LightQuality.PARTLY
            else -> LightQuality.FLAT
        }
    }

    // --------------------------------------------------- special phenomena

    fun bestPhenomenon(
        data: HomeWidgets.Data,
        nowMs: Long,
        zone: TimeZone,
        config: Config = Config(),
    ): PhenomenonAlert? {
        val rime = evaluateRimeFrost(data.hours, data.days, nowMs, zone)
        val fog = evaluateRiverFog(data.hours, data.days, nowMs, data.lat, data.lon, zone, config)
        return when {
            rime == null -> fog
            fog == null -> rime
            rime.score >= fog.score -> rime
            else -> fog
        }
    }

    /**
     * Heavy Rime Frost / Hoar Frost (Rimfrost / Dimfrost): active Nov–Mar, any location.
     * Looks for sub-zero humid/foggy overnight accretion with light winds, followed by a
     * dry, flyable morning (bonus for clearing skies).
     */
    fun evaluateRimeFrost(
        hours: List<HomeWidgets.Hour>,
        days: List<HomeWidgets.Day>,
        nowMs: Long,
        zone: TimeZone,
    ): PhenomenonAlert? {
        val calNow = Calendar.getInstance(zone).apply { timeInMillis = nowMs }
        val month = calNow.get(Calendar.MONTH) + 1 // 1..12
        if (month !in listOf(11, 12, 1, 2, 3)) return null

        val todayStart = startOfDay(nowMs, zone)
        val tomorrowStart = addDays(todayStart, 1, zone)
        val todayDay = days.firstOrNull { sameDay(it.date, todayStart, zone) }
        val tomorrowDay = days.firstOrNull { sameDay(it.date, tomorrowStart, zone) }

        val todaySunrise = todayDay?.rise ?: hourOfDay(todayStart, 8, zone)
        val useTomorrow = nowMs >= todaySunrise + 2 * 3_600_000L
        val targetDayStart = if (useTomorrow) tomorrowStart else todayStart
        val targetSunrise = (if (useTomorrow) tomorrowDay?.rise else todayDay?.rise)
            ?: hourOfDay(targetDayStart, 8, zone)

        val prevEvening = targetDayStart - 2 * 3_600_000L // 22:00 previous evening
        val buildupHours = hours.filter { it.time in prevEvening..targetSunrise }
        val morningHours = hours.filter { it.time in targetSunrise..(targetSunrise + 2 * 3_600_000L) }
        if (buildupHours.isEmpty() || morningHours.isEmpty()) return null

        val matchingBuildup = buildupHours.count { h ->
            val dpDiff = h.dp?.let { abs(h.temp - it) }
            val moist = (h.rh != null && h.rh >= 94.0) ||
                (dpDiff != null && dpDiff <= 1.2) ||
                h.fog >= 0.3 ||
                (h.icon.length >= 5 && h.icon[4] == '1')
            h.temp in -10.0..-1.5 &&
                moist &&
                h.wind in 0.4..3.5 &&
                h.mm < 0.2
        }

        val minNeeded = if (useTomorrow) 4 else minOf(2, buildupHours.size).coerceAtLeast(1)
        if (matchingBuildup < minNeeded) return null

        val morningDry = morningHours.all { it.mm < 0.2 && !it.wet }
        val morningFlyable = morningHours.all { it.wind <= 6.5 && it.gust <= 10.0 }
        val morningStillSubZero = morningHours.first().temp <= -0.5
        if (!morningDry || !morningFlyable || !morningStillSubZero) return null

        val avgMorningCloud = morningHours.map { it.cloud }.average()
        val clearing = avgMorningCloud <= 50.0
        val freezingFogBonus = buildupHours.any { it.fog >= 0.3 }

        var score = 50 + minOf(25, matchingBuildup * 5)
        if (clearing) score += 15
        if (freezingFogBonus) score += 10
        score = score.coerceIn(0, 100)

        return PhenomenonAlert(
            kind = PhenomenonKind.RIME_FROST,
            score = score,
            targetTimeMs = targetSunrise,
            isTomorrow = useTomorrow,
            highConfidence = clearing && matchingBuildup >= (if (useTomorrow) 5 else 2),
        )
    }

    // --------------------------------- Norrköping Harbor / Norsholm Sea Smoke

    private const val TEMP_OPTIMAL_MAX = 2.0
    private const val TEMP_PENALTY_START = 3.0
    private const val TEMP_KNOCKOUT_THRESHOLD = 7.0
    private const val TEMP_PENALTY_MAX_MULT = 0.8
    private const val TEMP_PENALTY_MIN_MULT = 0.2

    /**
     * Exact port of calculate_temp_multiplier() from personal-dashboard/server/modules/drone.py.
     */
    internal fun tempMultiplier(temp: Double): Double {
        if (temp >= TEMP_KNOCKOUT_THRESHOLD) return 0.0
        if (temp <= TEMP_OPTIMAL_MAX) return 1.0
        if (temp < TEMP_PENALTY_START) {
            val frac = (temp - TEMP_OPTIMAL_MAX) / (TEMP_PENALTY_START - TEMP_OPTIMAL_MAX)
            return ((1.0 - frac * (1.0 - TEMP_PENALTY_MAX_MULT)) * 10_000.0).roundToInt() / 10_000.0
        }
        val frac = (temp - TEMP_PENALTY_START) / (TEMP_KNOCKOUT_THRESHOLD - TEMP_PENALTY_START)
        val mult = TEMP_PENALTY_MAX_MULT - frac * (TEMP_PENALTY_MAX_MULT - TEMP_PENALTY_MIN_MULT)
        return (mult.coerceAtLeast(0.0) * 10_000.0).roundToInt() / 10_000.0
    }

    /**
     * Exact port of calculate_total_probability() from personal-dashboard/server/modules/drone.py.
     */
    internal fun riverFogProbability(
        tempDawn: Double,
        windDawn: Double,
        nightCloudAvg: Double,
        dpDiff: Double,
        precipDawnSum: Double,
    ): Int {
        val tempMult = tempMultiplier(tempDawn)
        val sWind = when {
            windDawn in 1.0..3.2 -> 35
            windDawn >= 0.5 && windDawn < 1.0 -> 28
            windDawn > 3.2 && windDawn <= 4.0 -> 20
            windDawn < 0.5 -> 18
            windDawn > 4.0 && windDawn <= 5.0 -> 8
            else -> 0
        }
        val sCloud = when {
            nightCloudAvg <= 15.0 -> 30
            nightCloudAvg <= 30.0 -> 24
            nightCloudAvg <= 50.0 -> 15
            nightCloudAvg <= 75.0 -> 6
            else -> 0
        }
        val rawDp = when {
            dpDiff <= 0.8 -> 25
            dpDiff <= 1.5 -> 20
            dpDiff <= 2.5 -> 12
            dpDiff <= 4.0 -> 5
            else -> 0
        }
        val sDp = when {
            tempDawn >= TEMP_KNOCKOUT_THRESHOLD -> 0
            tempDawn > TEMP_OPTIMAL_MAX -> (rawDp * tempMult).roundToInt()
            else -> rawDp
        }
        val sPrecip = when {
            precipDawnSum == 0.0 -> 10
            precipDawnSum <= 0.2 -> 4
            else -> 0
        }
        val baseSum = sWind + sCloud + sDp + sPrecip
        return (baseSum * tempMult).roundToInt().coerceIn(0, 100)
    }

    /**
     * Harbor Fog / River Fog / Sea Smoke (Älvdimma / Sjörök) for Norrköping & Norsholm (~35 km radius).
     * - Peak season (Sep 20 – Oct 31): Full drone.py dawn scoring model.
     * - Winter cold-snap season (Nov 1 – Feb 28): Sea smoke over open harbor water when temp <= -6°C.
     * - Off-season (Mar 1 – Sep 19): Dormant.
     */
    fun evaluateRiverFog(
        hours: List<HomeWidgets.Hour>,
        days: List<HomeWidgets.Day>,
        nowMs: Long,
        lat: Double,
        lon: Double,
        zone: TimeZone,
        config: Config = Config(),
    ): PhenomenonAlert? {
        if (distanceKm(lat, lon, config.harborCenterLat, config.harborCenterLon) > config.harborRadiusKm) {
            return null
        }

        val calNow = Calendar.getInstance(zone).apply { timeInMillis = nowMs }
        val month = calNow.get(Calendar.MONTH) + 1
        val dayOfMonth = calNow.get(Calendar.DAY_OF_MONTH)
        val nowHour = calNow.get(Calendar.HOUR_OF_DAY)

        val isPeakAutumn = (month == 9 && dayOfMonth >= 20) || month == 10
        val isWinter = month in listOf(11, 12, 1, 2)
        if (!isPeakAutumn && !isWinter) return null

        val todayStart = startOfDay(nowMs, zone)
        val useTomorrow = nowHour >= 9
        val targetDayStart = if (useTomorrow) addDays(todayStart, 1, zone) else todayStart
        val targetDay = days.firstOrNull { sameDay(it.date, targetDayStart, zone) }
        val sunriseMs = targetDay?.rise ?: hourOfDay(targetDayStart, 7, zone)
        val srHour = Calendar.getInstance(zone).apply { timeInMillis = sunriseMs }.get(Calendar.HOUR_OF_DAY)

        val dayHours = hours.filter { sameDay(it.time, targetDayStart, zone) }
        if (dayHours.isEmpty()) return null

        val dawnHours = dayHours.filter {
            val h = Calendar.getInstance(zone).apply { timeInMillis = it.time }.get(Calendar.HOUR_OF_DAY)
            h in (srHour - 1)..(srHour + 1)
        }
        if (dawnHours.isEmpty()) return null

        val nightHours = dayHours.filter {
            val h = Calendar.getInstance(zone).apply { timeInMillis = it.time }.get(Calendar.HOUR_OF_DAY)
            h in 0 until srHour
        }

        val tempDawn = dawnHours.minOf { it.temp }
        val dpValues = dawnHours.mapNotNull { it.dp }
        val dpDiff = if (dpValues.isNotEmpty()) {
            abs(tempDawn - dpValues.min())
        } else {
            val rhMax = dawnHours.mapNotNull { it.rh }.maxOrNull() ?: return null
            ((100.0 - rhMax) / 5.0).coerceAtLeast(0.0)
        }
        val windDawn = dawnHours.map { it.wind }.average()
        val gustDawn = dawnHours.maxOf { it.gust }
        val nightCloudAvg = if (nightHours.isNotEmpty()) {
            nightHours.map { it.cloud }.average()
        } else {
            dawnHours.map { it.cloud }.average()
        }
        val precipDawnSum = dawnHours.sumOf { it.mm }

        val score = if (isPeakAutumn) {
            riverFogProbability(tempDawn, windDawn, nightCloudAvg, dpDiff, precipDawnSum)
        } else {
            // Winter cold-snap sea smoke over open Bråviken / Motala ström water
            if (tempDawn > -6.0 || windDawn > 3.5 || gustDawn > 6.5 || dpDiff > 2.0 || precipDawnSum > 0.1) {
                0
            } else {
                val base = riverFogProbability(tempDawn, windDawn, nightCloudAvg, dpDiff, precipDawnSum)
                val coldBonus = if (tempDawn <= -10.0) 10 else 0
                (base + coldBonus).coerceIn(0, 100)
            }
        }

        if (score < config.seaSmokeThreshold) return null

        return PhenomenonAlert(
            kind = PhenomenonKind.SEA_SMOKE,
            score = score,
            targetTimeMs = sunriseMs,
            isTomorrow = useTomorrow,
            highConfidence = score >= 80,
        )
    }

    // -------------------------------------------------------------- helpers

    internal fun distanceKm(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val r = 6371.0
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val a = sin(dLat / 2).pow(2) +
            cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) * sin(dLon / 2).pow(2)
        return 2 * r * atan2(sqrt(a), sqrt(1 - a))
    }

    private fun startOfDay(t: Long, zone: TimeZone): Long = Calendar.getInstance(zone).apply {
        timeInMillis = t
        set(Calendar.HOUR_OF_DAY, 0)
        set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
    }.timeInMillis

    private fun addDays(dayStart: Long, delta: Int, zone: TimeZone): Long = Calendar.getInstance(zone).apply {
        timeInMillis = dayStart
        add(Calendar.DAY_OF_MONTH, delta)
    }.timeInMillis

    private fun hourOfDay(dayStart: Long, hour: Int, zone: TimeZone): Long = Calendar.getInstance(zone).apply {
        timeInMillis = dayStart
        set(Calendar.HOUR_OF_DAY, hour)
        set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
    }.timeInMillis

    private fun sameDay(a: Long, b: Long, zone: TimeZone): Boolean {
        val ca = Calendar.getInstance(zone).apply { timeInMillis = a }
        val cb = Calendar.getInstance(zone).apply { timeInMillis = b }
        return ca.get(Calendar.YEAR) == cb.get(Calendar.YEAR) &&
            ca.get(Calendar.DAY_OF_YEAR) == cb.get(Calendar.DAY_OF_YEAR)
    }
}
