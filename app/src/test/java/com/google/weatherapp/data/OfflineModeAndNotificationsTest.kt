package com.google.weatherapp.data

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import com.google.weatherapp.data.local.NetworkStatusHelper
import com.google.weatherapp.data.local.OfflineForecastProjector
import com.google.weatherapp.data.local.WeatherLocalDataSource
import com.google.weatherapp.data.model.*
import com.google.weatherapp.notification.NotificationPreferences
import com.google.weatherapp.notification.WeatherNotificationHelper
import com.google.weatherapp.notification.WeatherNotificationReceiver
import com.google.weatherapp.notification.WeatherNotificationScheduler
import com.google.weatherapp.ui.components.AiWeatherStoryService
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId
import java.util.TimeZone

class OfflineModeAndNotificationsTest {

    private val originalTimeZone: TimeZone = TimeZone.getDefault()

    @After
    fun tearDown() {
        TimeZone.setDefault(originalTimeZone)
        NetworkStatusHelper.isOnlineOverride = null
        WeatherNotificationHelper.areNotificationsEnabledOverride = null
        WeatherNotificationHelper.notificationDispatcherOverride = null
        WeatherNotificationReceiver.preferencesProvider = null
        WeatherNotificationReceiver.calendarProvider = null
        WeatherNotificationScheduler.alarmSchedulerOverride = null
    }

    private fun buildNamibia10DayForecast(
        startDate: LocalDate,
        syncEpochMs: Long,
        zoneId: ZoneId = ZoneId.of("Africa/Windhoek")
    ): WeatherDashboardData {
        val days = (0 until 10).map { offset ->
            val d = startDate.plusDays(offset.toLong())
            val dateText = "${d.monthValue}/${d.dayOfMonth}"
            val maxTemp = when (offset) {
                2 -> 38 // Day 3: Extreme heat in Sossusvlei
                3 -> 26 // Day 4: Sharp -12°C cold front drop
                4 -> 18
                else -> 29
            }
            val minTemp = when (offset) {
                4 -> -1 // Day 5: Desert frost overnight
                else -> 14
            }
            val stormProb = if (offset == 5) 75 else 0 // Day 6: Forecasted afternoon thunderstorm
            val hours = (0..23).map { h ->
                HourlyItem(
                    hourLabel = String.format("%02d:00", h),
                    tempDegrees = if (h in 12..16) maxTemp else minTemp + 5,
                    rainProbability = if (offset == 5 && h in 14..17) 80 else 0,
                    iconUri = null,
                    isDaytime = h in 6..18,
                    conditionText = if (offset == 5 && h in 14..17) "Thunderstorms" else "Sunny",
                    windSpeedKmH = if (offset == 6 && h in 10..16) 55 else 15,
                    precipitationMm = if (offset == 5 && h in 14..17) 4.0 else 0.0,
                    uvIndex = if (offset == 2 && h in 11..14) 11 else if (h in 11..14) 5 else 1,
                    humidityPercent = 30,
                    thunderstormProbability = if (offset == 5 && h in 14..17) 75 else 0
                )
            }
            DailyItem(
                dayLabel = when (offset) {
                    0 -> "Today"
                    1 -> "Tomorrow"
                    else -> d.dayOfWeek.name.take(3)
                },
                dateText = dateText,
                minTemp = minTemp,
                maxTemp = maxTemp,
                rainProbability = if (offset == 5) 80 else 5,
                iconUri = null,
                conditionText = if (offset == 5) "Thunderstorms" else "Sunny",
                morningWind = "15 km/h E",
                afternoonWind = if (offset == 6) "55 km/h SW" else "20 km/h W",
                feelsLikeMaxTemp = maxTemp + 2,
                feelsLikeMinTemp = minTemp,
                precipitationMm = if (offset == 5) 12.0 else 0.0,
                uvIndex = if (offset == 2) 11 else 7,
                uvCategory = if (offset == 2) "Extreme" else "High",
                humidityPercent = 30,
                thunderstormProbability = stormProb,
                sunriseTime = "06:15",
                sunsetTime = "19:20",
                dayWindSpeedKmH = if (offset == 6) 55 else 20,
                dayWindDirection = "SW",
                hourlyForecast = hours
            )
        }

        return WeatherDashboardData(
            hero = HeroWeather(
                tempDegrees = 24,
                feelsLikeDegrees = 25,
                highDegrees = 29,
                lowDegrees = 14,
                conditionText = "Sunny",
                iconUri = null,
                isDaytime = true,
                locationName = "Windhoek",
                skyTheme = SkyThemeType.CLEAR_DAY,
                lastUpdatedEpochMs = syncEpochMs
            ),
            alert = SevereAlertInfo(
                riskLevel = SeverityRiskLevel.LOW,
                thunderstormProbability = 0,
                title = "No Alerts",
                subtitle = "",
                isVisible = false,
                liveSatellite = LiveSatelliteStormObservation(lightningNearby = true, nearestLightningKm = 10)
            ),
            hourlyList = days.first().hourlyList,
            dailyList = days,
            telemetry = BentoTelemetry(
                windSpeedKmH = 15,
                windDirection = "E",
                windGustKmH = 22,
                precipitationMm = 0.0,
                uvIndex = 6,
                uvCategory = "High",
                humidityPercent = 92, // Stale high humidity + low vis from day 1 must NOT trigger offline fog on day 3
                dewPointDegrees = 10,
                pressureHpa = 1014,
                sunriseTime = "06:15",
                sunsetTime = "19:20",
                aqiValue = 165, // Stale AQI from day 1 must NOT trigger offline AQI alert on day 3
                aqiCategory = "Unhealthy",
                pm25 = 50.0,
                visibilityKm = 0.5
            ),
            nowcast = PrecipitationNowcast(
                summaryText = "Rain starting in 15 min",
                isPrecipitationImminent = true,
                nextPrecipitationOnsetMinutes = 15,
                maxRateMmH = 3.0
            ),
            timezone = zoneId.id,
            latitude = -22.5609,
            longitude = 17.0658
        )
    }

    @Test
    fun testOfflineProjector_AdvancesMultiDayNamibiaForecastToDay3AndClearsStaleLiveSensors() {
        val zone = ZoneId.of("Africa/Windhoek")
        val day1 = LocalDate.of(2026, 12, 1)
        val syncMs = day1.atTime(9, 0).atZone(zone).toInstant().toEpochMilli()
        val saved = buildNamibia10DayForecast(day1, syncMs, zone)

        // Day 3 at 13:00 offline (52 hours later)
        val day3Ms = day1.plusDays(2).atTime(13, 0).atZone(zone).toInstant().toEpochMilli()
        val projected = OfflineForecastProjector.projectForOfflineUse(saved, day3Ms)

        assertNotNull("Day 3 must project cleanly from saved 10-day forecast", projected)
        assertTrue(projected!!.isOfflineData)
        assertEquals("Remaining days should be 8 (days 3..10)", 8, projected.dailyList.size)
        assertEquals("Today", projected.dailyList[0].dayLabel)
        assertEquals("12/3", projected.dailyList[0].dateText)
        assertEquals("Tomorrow", projected.dailyList[1].dayLabel)
        assertEquals("12/4", projected.dailyList[1].dateText)
        assertEquals("Hero high must reflect Day 3's 38°C", 38, projected.hero.highDegrees)
        assertEquals("Hero temp must match Day 3 13:00 hourly forecast", 38, projected.hero.tempDegrees)
        assertEquals("Now", projected.hourlyList.first().hourLabel)
        assertEquals(24, projected.hourlyList.size)

        // Stale live-only readings must be cleared so offline never lies
        assertNull("Expired live nowcast must be cleared offline", projected.nowcast)
        assertNull("Live satellite must be cleared offline", projected.liveSatellite)
        assertEquals("Unavailable", projected.telemetry.aqiCategory)
        assertEquals(-1.0, projected.telemetry.visibilityKm, 0.01)
        assertEquals("2d ago", OfflineForecastProjector.formatOfflineAgeLabel(syncMs, day3Ms))
    }

    @Test
    fun testOfflineEventAlerts_FireForecastedHeatFrostStormAndWindAcrossMultiDayTrip_WhileBlockingStaleLiveSensors() {
        val zone = ZoneId.of("Africa/Windhoek")
        TimeZone.setDefault(TimeZone.getTimeZone(zone))
        val day1 = LocalDate.of(2026, 12, 1)
        val syncMs = day1.atTime(9, 0).atZone(zone).toInstant().toEpochMilli()
        val saved = buildNamibia10DayForecast(day1, syncMs, zone)

        val dispatchedIds = mutableListOf<Int>()
        val dispatchedSubTexts = mutableListOf<String>()
        WeatherNotificationHelper.areNotificationsEnabledOverride = { true }
        WeatherNotificationHelper.notificationDispatcherOverride = { _, _, id, _, _, _, subText, _ ->
            dispatchedIds.add(id)
            dispatchedSubTexts.add(subText)
            true
        }

        // Day 3 (13:00): Extreme Heat (38°C) MUST fire offline, marked Offline!
        val day3Context = FakeContext()
        val day3Ms = day1.plusDays(2).atTime(13, 0).atZone(zone).toInstant().toEpochMilli()
        WeatherNotificationScheduler.checkAndDispatchEventAlerts(day3Context, saved, day3Ms)
        assertEquals(listOf(WeatherNotificationHelper.NOTIFICATION_ID_HEAT), dispatchedIds)
        assertTrue("Subtext should note offline source", dispatchedSubTexts.last().contains("Offline"))

        // Day 5 (08:00): Overnight Freeze (-1°C) MUST fire offline!
        dispatchedIds.clear()
        val day5Context = FakeContext()
        val day5Ms = day1.plusDays(4).atTime(8, 0).atZone(zone).toInstant().toEpochMilli()
        WeatherNotificationScheduler.checkAndDispatchEventAlerts(day5Context, saved, day5Ms)
        assertEquals(listOf(WeatherNotificationHelper.NOTIFICATION_ID_FREEZE), dispatchedIds)

        // Day 6 (12:00): Forecasted 75% Thunderstorm starting at 14:00 (2h away) MUST fire offline!
        dispatchedIds.clear()
        val day6Context = FakeContext()
        val day6Ms = day1.plusDays(5).atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
        WeatherNotificationScheduler.checkAndDispatchEventAlerts(day6Context, saved, day6Ms)
        assertEquals(listOf(WeatherNotificationHelper.NOTIFICATION_ID_SEVERE), dispatchedIds)

        // Day 7 (11:00): Forecasted 55 km/h Gale Wind MUST fire offline!
        dispatchedIds.clear()
        val day7Context = FakeContext()
        val day7Ms = day1.plusDays(6).atTime(11, 0).atZone(zone).toInstant().toEpochMilli()
        WeatherNotificationScheduler.checkAndDispatchEventAlerts(day7Context, saved, day7Ms)
        assertEquals(listOf(WeatherNotificationHelper.NOTIFICATION_ID_WIND), dispatchedIds)

        // Day 2 (14:00, mild 29°C, no forecast hazard): stale live AQI (165), stale fog (0.5km/92%), and stale nowcast MUST NOT fire!
        dispatchedIds.clear()
        val day2Context = FakeContext()
        val day2Ms = day1.plusDays(1).atTime(14, 0).atZone(zone).toInstant().toEpochMilli()
        WeatherNotificationScheduler.checkAndDispatchEventAlerts(day2Context, saved, day2Ms)
        assertTrue("Stale live AQI, fog, and nowcast must never fire offline on mild day 2", dispatchedIds.isEmpty())

        // Respect user toggle: when Offline Forecast Alerts are disabled, Day 3 heat must NOT fire
        val disabledPrefs = FakeSharedPreferences()
        NotificationPreferences(disabledPrefs).isOfflineForecastAlertsEnabled = false
        val disabledContext = FakeContext(disabledPrefs)
        WeatherNotificationScheduler.checkAndDispatchEventAlerts(disabledContext, saved, day3Ms)
        assertTrue("Offline alerts must stop when user disables offline alerts", dispatchedIds.isEmpty())
    }

    @Test
    fun testOfflineMorningAndEveningBriefings_WorkOnDay3WithoutInternet() {
        val zone = ZoneId.of("Africa/Windhoek")
        TimeZone.setDefault(TimeZone.getTimeZone(zone))
        val today = LocalDate.now(zone)
        // Simulate forecast synced 2 days ago (so today is at index 2 of dailyList)
        val syncDay = today.minusDays(2)
        val syncMs = syncDay.atTime(9, 0).atZone(zone).toInstant().toEpochMilli()
        val saved = buildNamibia10DayForecast(syncDay, syncMs, zone)

        val fakePrefs = FakeSharedPreferences()
        val context = FakeContext(fakePrefs)
        WeatherLocalDataSource(context).saveDeviceWeather(saved)
        NetworkStatusHelper.isOnlineOverride = { false }

        val dispatchedSubTexts = mutableListOf<String>()
        val dispatchedBodies = mutableListOf<String>()
        WeatherNotificationHelper.areNotificationsEnabledOverride = { true }
        WeatherNotificationHelper.notificationDispatcherOverride = { _, _, _, _, concise, _, subText, _ ->
            dispatchedSubTexts.add(subText)
            dispatchedBodies.add(concise)
            true
        }
        WeatherNotificationScheduler.alarmSchedulerOverride = { _, _, _ -> }

        val receiver = WeatherNotificationReceiver()
        receiver.handleMorningAlarm(context, NotificationPreferences(fakePrefs))
        receiver.handleEveningAlarm(context, NotificationPreferences(fakePrefs))

        assertEquals("Both morning and evening offline briefings should fire", 2, dispatchedSubTexts.size)
        assertTrue(dispatchedSubTexts[0].contains("Morning Briefing") && dispatchedSubTexts[0].contains("Offline"))
        assertTrue("Morning briefing must show Day 3's 38° high", dispatchedBodies[0].contains("38°"))
        assertTrue(dispatchedSubTexts[1].contains("Evening Outlook") && dispatchedSubTexts[1].contains("Offline"))
        assertTrue("Evening outlook must compare Day 3 (38°) to Day 4 (26° -> 12° cooler)", dispatchedBodies[1].contains("12° cooler"))
    }

    @Test
    fun testOfflineCacheLookup_SurvivesTravelingOfflineAndPersistsSectionOrder() {
        val zone = ZoneId.of("Africa/Windhoek")
        val today = LocalDate.now(zone)
        val syncDay = today.minusDays(2)
        val syncMs = syncDay.atTime(9, 0).atZone(zone).toInstant().toEpochMilli()
        val saved = buildNamibia10DayForecast(syncDay, syncMs, zone)

        val context = FakeContext()
        val local = WeatherLocalDataSource(context)
        local.saveWeather(saved, targetLocation = null, updateActiveSlot = true)

        // User drove 150 km away while offline (different GPS coordinates!)
        val projectedGps = local.getOfflineWeatherForLocation(
            location = null,
            gpsLatitude = -24.73,
            gpsLongitude = 15.30,
            nowEpochMs = today.atTime(13, 0).atZone(zone).toInstant().toEpochMilli()
        )
        assertNotNull("Offline GPS lookup must fall back to saved device forecast even after driving far", projectedGps)
        assertTrue(projectedGps!!.isOfflineData)
        assertEquals("Today", projectedGps.dailyList.first().dayLabel)
        assertEquals(38, projectedGps.hero.highDegrees)

        // Dashboard section order persists cleanly
        val customOrder = listOf("HERO", "DAILY", "HOURLY", "ALERT", "TELEMETRY")
        local.saveDashboardSectionOrder(customOrder)
        assertEquals(customOrder, local.getDashboardSectionOrder())

        // Offline Almanac Note is always available without Gemini network access
        val offlineNote = AiWeatherStoryService().buildOfflineStory(
            hero = projectedGps.hero,
            telemetry = projectedGps.telemetry,
            alert = projectedGps.alert
        )
        assertTrue(offlineNote.contains("Windhoek") && offlineNote.contains("38°C"))
        assertFalse(offlineNote.contains("saved forecast", ignoreCase = true))
        assertFalse(offlineNote.contains("saved offline forecast", ignoreCase = true))

        // Alert-backed Almanac Note reads naturally without "in the saved forecast" or ALL CAPS shouting
        val stormAlert = projectedGps.alert.copy(
            riskLevel = SeverityRiskLevel.MODERATE,
            title = "ISOLATED THUNDERSTORM RISK",
            isVisible = true
        )
        val alertNote = AiWeatherStoryService().buildOfflineStory(
            hero = projectedGps.hero.copy(highDegrees = 26, lowDegrees = 14, tempDegrees = 21, feelsLikeDegrees = 21),
            telemetry = projectedGps.telemetry.copy(windSpeedKmH = 10, maxUvIndex = 4, precipitationMm = 0.0, humidityPercent = 45),
            alert = stormAlert
        )
        assertTrue(alertNote.startsWith("Isolated thunderstorm risk for Windhoek today,"))
        assertFalse(alertNote.contains("saved forecast", ignoreCase = true))
        assertFalse(alertNote.contains("saved offline forecast", ignoreCase = true))
    }

    @Test
    fun testYearAwareDateMatchingDiurnalCurveAndHighLatitudeMidnightSunProgress() {
        val zone = ZoneId.of("UTC")
        val target2026 = LocalDate.of(2026, 11, 20)
        val sync2025Ms = LocalDate.of(2025, 11, 20).atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
        val sync2026Ms = target2026.atTime(12, 0).atZone(zone).toInstant().toEpochMilli()

        // A 1-year-old cached DailyItem with the same "11/20" dateText must NEVER match today!
        val yearOldDashboard = buildNamibia10DayForecast(
            startDate = LocalDate.of(2025, 11, 20),
            syncEpochMs = sync2025Ms,
            zoneId = zone
        )
        assertFalse(OfflineForecastProjector.canProjectForDate(yearOldDashboard, nowEpochMs = sync2026Ms))
        assertNull(OfflineForecastProjector.projectForOfflineUse(yearOldDashboard, nowEpochMs = sync2026Ms))
        assertNull(
            WeatherLocalDataSource(FakeContext()).validateFreshForLocalDate(
                yearOldDashboard,
                referenceNow = target2026.atTime(12, 0).atZone(zone)
            )
        )
        assertFalse(
            WeatherNotificationScheduler.isForToday(
                yearOldDashboard,
                referenceNow = target2026.atTime(12, 0).atZone(zone)
            )
        )

        // Asymmetric sunrise-anchored diurnal curve: trough near 06:30 (hour 6..7), NOT 03:00
        val tempAt03 = OfflineForecastProjector.estimateTemperatureForHour(10, 26, hour = 3, sunriseHour = 6.0)
        val tempAt06 = OfflineForecastProjector.estimateTemperatureForHour(10, 26, hour = 6, sunriseHour = 6.0)
        val tempAt15 = OfflineForecastProjector.estimateTemperatureForHour(10, 26, hour = 15, sunriseHour = 6.0)
        assertTrue("06:00 ($tempAt06°C) must be cooler than 03:00 ($tempAt03°C) when sunrise is 06:00", tempAt06 < tempAt03)
        assertTrue("15:00 ($tempAt15°C) must be near daily max", tempAt15 >= 25)

        // Midnight-wrapping high-latitude summer (sunrise 02:30, sunset 00:45 next day)
        val at0130 = LocalDate.of(2026, 6, 21).atTime(1, 30).atZone(zone) // between sunset 00:45 and sunrise 02:30 -> night
        val at2330 = LocalDate.of(2026, 6, 21).atTime(23, 30).atZone(zone) // past sunrise 02:30, before sunset 00:45 -> day
        assertFalse(OfflineForecastProjector.inferIsDaytime(at0130, "02:30", "00:45"))
        assertTrue(OfflineForecastProjector.inferIsDaytime(at2330, "02:30", "00:45"))

        val dayProgress = OfflineForecastProjector.computeSunProgress(at2330.toLocalTime(), "02:30", "00:45")
        assertTrue("Expected late-evening midnight-sun progress > 0.85, got $dayProgress", dayProgress > 0.85f)
    }

    private class FakeSharedPreferences : SharedPreferences {
        private val values = mutableMapOf<String, Any>()
        override fun getAll(): MutableMap<String, *> = HashMap(values)
        override fun getString(key: String?, defValue: String?): String? = values[key] as? String ?: defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = defValues
        override fun getInt(key: String?, defValue: Int): Int = values[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = values[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = values[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = values[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = values.containsKey(key)
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = mutableMapOf<String, Any?>()
            private var clearFlag = false
            override fun putString(key: String?, value: String?) = apply { pending[key!!] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply { pending[key!!] = values }
            override fun putInt(key: String?, value: Int) = apply { pending[key!!] = value }
            override fun putLong(key: String?, value: Long) = apply { pending[key!!] = value }
            override fun putFloat(key: String?, value: Float) = apply { pending[key!!] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { pending[key!!] = value }
            override fun remove(key: String?) = apply { pending[key!!] = null }
            override fun clear() = apply { clearFlag = true }
            override fun commit(): Boolean { apply(); return true }
            override fun apply() {
                if (clearFlag) values.clear()
                pending.forEach { (k, v) -> if (v == null) values.remove(k) else values[k] = v }
            }
        }
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
    }

    private class FakeContext(
        private val sharedPrefs: SharedPreferences = FakeSharedPreferences()
    ) : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
        override fun getPackageName(): String = "com.google.weatherapp"
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = sharedPrefs
        override fun getSystemService(name: String): Any? = null
    }
}
