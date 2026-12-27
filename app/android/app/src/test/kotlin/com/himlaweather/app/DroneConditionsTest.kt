package com.himlaweather.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone

class DroneConditionsTest {
    private val zone = TimeZone.getTimeZone("Europe/Stockholm")

    private fun ms(year: Int, month: Int, day: Int, hour: Int, minute: Int = 0): Long =
        Calendar.getInstance(zone).apply {
            set(year, month - 1, day, hour, minute, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis

    private fun hour(
        t: Long,
        temp: Double = 5.0,
        wind: Double = 3.0,
        gust: Double = 5.0,
        mm: Double = 0.0,
        chance: Double = 0.0,
        cloud: Double = 20.0,
        rh: Double? = 75.0,
        dp: Double? = 1.0,
        fog: Double = 0.0,
        icon: String = "00000",
    ) = HomeWidgets.Hour(t, temp, icon, "Clear", mm, chance, wind, gust, 180.0, 0.0, cloud, rh, dp, fog)

    private fun day(year: Int, month: Int, day: Int, riseHour: Int = 7, setHour: Int = 17) =
        HomeWidgets.Day(
            date = ms(year, month, day, 0),
            icon = "00000",
            text = "Clear",
            lo = 0.0,
            hi = 6.0,
            mm = 0.0,
            rise = ms(year, month, day, riseHour),
            set = ms(year, month, day, setHour),
            polar = false,
        )

    @Test
    fun flightSuitabilityThresholds() {
        val d = day(2026, 10, 18, riseHour = 7, setHour = 17)
        val t = ms(2026, 10, 18, 12)

        // Calm dry sunny -> GO + CLEAR
        val go = DroneConditions.evaluateHour(hour(t, wind = 3.0, gust = 5.0, cloud = 15.0), d)
        assertEquals(DroneConditions.Status.GO, go.status)
        assertEquals(DroneConditions.LightQuality.CLEAR, go.light)

        // Screenshot scenario: 7 (15) m/s -> NOGO due to gusts
        val gusty = DroneConditions.evaluateHour(hour(t, wind = 7.0, gust = 15.0, cloud = 100.0), d)
        assertEquals(DroneConditions.Status.NOGO, gusty.status)
        assertEquals(DroneConditions.Reason.GUSTS, gusty.reason)

        // Moderate gusts -> CAUTION
        val caution = DroneConditions.evaluateHour(hour(t, wind = 5.5, gust = 10.5), d)
        assertEquals(DroneConditions.Status.CAUTION, caution.status)
        assertEquals(DroneConditions.Reason.GUSTS, caution.reason)

        // Radar wet overrides dry hourly forecast -> NOGO
        val wet = DroneConditions.evaluateHour(hour(t, wind = 2.0, gust = 3.0), d, radarWet = true)
        assertEquals(DroneConditions.Status.NOGO, wet.status)
        assertEquals(DroneConditions.Reason.PRECIP, wet.reason)

        // Cold battery (-7C) -> CAUTION
        val cold = DroneConditions.evaluateHour(hour(t, temp = -7.0, wind = 2.0, gust = 3.0), d)
        assertEquals(DroneConditions.Status.CAUTION, cold.status)
        assertEquals(DroneConditions.Reason.COLD, cold.reason)
    }

    @Test
    fun twilightGoldenHourWindow() {
        val d = day(2026, 10, 18, riseHour = 7, setHour = 17)
        // 30 min before sunrise is active photo light
        assertEquals(
            DroneConditions.LightQuality.CLEAR,
            DroneConditions.lightQuality(ms(2026, 10, 18, 6, 30), 10.0, d),
        )
        // 31 min before sunrise is dark
        assertEquals(
            DroneConditions.LightQuality.DARK,
            DroneConditions.lightQuality(ms(2026, 10, 18, 6, 29), 10.0, d),
        )
        // 30 min after sunset is still active photo light
        assertEquals(
            DroneConditions.LightQuality.PARTLY,
            DroneConditions.lightQuality(ms(2026, 10, 18, 17, 30), 50.0, d),
        )
        // 31 min after sunset is dark
        assertEquals(
            DroneConditions.LightQuality.DARK,
            DroneConditions.lightQuality(ms(2026, 10, 18, 17, 31), 50.0, d),
        )
    }

    @Test
    fun riverFogGoldenReferenceFromDronePy() {
        // 18 Oct 2025 reference day: 0.9C, 3.1 m/s, 0% night cloud, dp diff 0.8C, 0 mm -> 100%
        val score = DroneConditions.riverFogProbability(
            tempDawn = 0.9,
            windDawn = 3.1,
            nightCloudAvg = 0.0,
            dpDiff = 0.8,
            precipDawnSum = 0.0,
        )
        assertEquals(100, score)

        // Knockout at >= 7.0C -> 0%
        assertEquals(
            0,
            DroneConditions.riverFogProbability(7.0, 2.0, 0.0, 0.2, 0.0),
        )
    }

    @Test
    fun riverFogSeasonAndLocationGuard() {
        val days = listOf(day(2026, 10, 18, riseHour = 7, setHour = 17))
        val hours = (0..12).map { h ->
            hour(
                t = ms(2026, 10, 18, h),
                temp = 0.9,
                wind = 2.5,
                gust = 4.0,
                cloud = 5.0,
                rh = 95.0,
                dp = 0.2,
            )
        }
        val now = ms(2026, 10, 18, 6)

        // Norrköping (58.59, 16.18) -> triggers with high confidence
        val norrkoping = DroneConditions.evaluateRiverFog(hours, days, now, 58.59, 16.18, zone)
        assertNotNull(norrkoping)
        assertEquals(DroneConditions.PhenomenonKind.SEA_SMOKE, norrkoping!!.kind)
        assertTrue(norrkoping.score >= 80)

        // Stockholm (59.33, 18.07) -> outside 35 km radius, null
        val stockholm = DroneConditions.evaluateRiverFog(hours, days, now, 59.33, 18.07, zone)
        assertNull(stockholm)

        // Off-season (June) in Norrköping -> null
        val juneDays = listOf(day(2026, 6, 18, riseHour = 4, setHour = 22))
        val juneHours = (0..10).map { h ->
            hour(ms(2026, 6, 18, h), temp = 1.0, wind = 2.0, gust = 3.0, cloud = 0.0, rh = 98.0, dp = 0.5)
        }
        assertNull(DroneConditions.evaluateRiverFog(juneHours, juneDays, ms(2026, 6, 18, 3), 58.59, 16.18, zone))
    }

    @Test
    fun rimeFrostDetectionAndWindRejection() {
        val now = ms(2026, 12, 10, 18)
        val days = listOf(
            day(2026, 12, 10, riseHour = 8, setHour = 15),
            day(2026, 12, 11, riseHour = 8, setHour = 15),
        )
        // Overnight humid sub-zero + light wind + clearing morning -> triggers anywhere (e.g. Kiruna)
        val goodHours = buildList {
            for (h in 22..23) add(hour(ms(2026, 12, 10, h), temp = -5.0, wind = 2.0, gust = 3.0, rh = 98.0, dp = -5.3, fog = 0.5))
            for (h in 0..8) add(hour(ms(2026, 12, 11, h), temp = -5.5, wind = 1.8, gust = 3.0, rh = 97.0, dp = -5.9, cloud = 20.0))
            for (h in 9..11) add(hour(ms(2026, 12, 11, h), temp = -4.0, wind = 2.0, gust = 3.5, rh = 85.0, dp = -6.0, cloud = 15.0))
        }
        val rime = DroneConditions.evaluateRimeFrost(goodHours, days, now, zone)
        assertNotNull(rime)
        assertEquals(DroneConditions.PhenomenonKind.RIME_FROST, rime!!.kind)
        assertTrue(rime.isTomorrow)
        assertTrue(rime.highConfidence)

        // Too windy overnight (7 m/s) -> does not trigger
        val windyHours = goodHours.map {
            hour(it.time, temp = it.temp, wind = 7.0, gust = 10.0, rh = it.rh, dp = it.dp, cloud = it.cloud)
        }
        assertNull(DroneConditions.evaluateRimeFrost(windyHours, days, now, zone))
    }

    @Test
    fun upcomingDaySuitability() {
        val calm = HomeWidgets.Day(0, "00000", "Clear", 1.0, 5.0, 0.0, null, null, false, chance = 0.0, wind = 3.0, gust = 5.0)
        assertEquals(DroneConditions.Status.GO, DroneConditions.evaluateDay(calm))

        val lightRain = HomeWidgets.Day(0, "21000", "Drizzle", 1.0, 5.0, 0.6, null, null, false, chance = 0.4, wind = 3.0, gust = 5.0)
        assertEquals(DroneConditions.Status.CAUTION, DroneConditions.evaluateDay(lightRain))

        val rainy = HomeWidgets.Day(0, "32000", "Rain", 1.0, 5.0, 2.5, null, null, false, chance = 0.8, wind = 4.0, gust = 7.0)
        assertEquals(DroneConditions.Status.NOGO, DroneConditions.evaluateDay(rainy))

        val gusty = HomeWidgets.Day(0, "10000", "Partly", 2.0, 6.0, 0.0, null, null, false, chance = 0.0, wind = 7.0, gust = 13.0)
        assertEquals(DroneConditions.Status.NOGO, DroneConditions.evaluateDay(gusty))
    }
}
