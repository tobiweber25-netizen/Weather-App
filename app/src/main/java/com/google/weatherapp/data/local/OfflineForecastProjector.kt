package com.google.weatherapp.data.local

import com.google.weatherapp.data.model.DailyItem
import com.google.weatherapp.data.model.HourlyItem
import com.google.weatherapp.data.model.SevereAlertInfo
import com.google.weatherapp.data.model.SeverityRiskLevel
import com.google.weatherapp.data.model.SkyThemeType
import com.google.weatherapp.data.model.WeatherDashboardData
import com.google.weatherapp.data.repository.WeatherConsensus
import com.google.weatherapp.data.repository.WeatherMapper
import com.google.weatherapp.notification.WeatherSummaryFormatter
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlin.math.roundToInt

/**
 * Advances a saved multi-day forecast forward to the current date and local hour
 * when the device is offline, using the 10-day daily and per-day hourly forecasts
 * already stored on disk. Clears expired live-only readings (radar, satellite,
 * live AQI, fog, expired alerts, elapsed nowcasts) so offline screens, widgets,
 * and notifications stay accurate and honest for up to 10 days without internet.
 */
object OfflineForecastProjector {

    const val FRESH_LIVE_THRESHOLD_MS = 45 * 60 * 1000L

    fun canProjectForDate(
        data: WeatherDashboardData?,
        nowEpochMs: Long = System.currentTimeMillis()
    ): Boolean {
        if (data == null || data.dailyList.isEmpty()) return false
        val zoneId = WeatherMapper.resolveZoneId(data.timezone)
        val today = Instant.ofEpochMilli(nowEpochMs).atZone(zoneId).toLocalDate()
        return data.dailyList.any {
            WeatherMapper.matchesDailyItemDate(it, today, data.hero.lastUpdatedEpochMs, zoneId)
        }
    }

    fun projectForOfflineUse(
        data: WeatherDashboardData,
        nowEpochMs: Long = System.currentTimeMillis()
    ): WeatherDashboardData? {
        if (data.dailyList.isEmpty()) return null
        val zoneId = WeatherMapper.resolveZoneId(data.timezone)
        val nowZoned = Instant.ofEpochMilli(nowEpochMs).atZone(zoneId)
        val todayLocalDate = nowZoned.toLocalDate()

        val todayIdx = data.dailyList.indexOfFirst {
            WeatherMapper.matchesDailyItemDate(it, todayLocalDate, data.hero.lastUpdatedEpochMs, zoneId)
        }
        if (todayIdx < 0) return null

        val lastUpdated = data.hero.lastUpdatedEpochMs
        val ageMs = if (lastUpdated > 0L && nowEpochMs >= lastUpdated) nowEpochMs - lastUpdated else Long.MAX_VALUE
        val isStillFreshLive = todayIdx == 0 && ageMs <= FRESH_LIVE_THRESHOLD_MS

        // Drop past days and relabel today/tomorrow so 10-day outlook & widgets advance naturally
        val remainingDaily = data.dailyList.drop(todayIdx).mapIndexed { index, item ->
            when (index) {
                0 -> item.copy(dayLabel = "Today")
                1 -> item.copy(dayLabel = "Tomorrow")
                else -> item
            }
        }
        val today = remainingDaily.first()
        val tomorrow = remainingDaily.getOrNull(1)

        if (isStillFreshLive) {
            return data.copy(
                dailyList = remainingDaily,
                isOfflineData = true
            )
        }

        val currentHour = nowZoned.hour
        val projectedHourly = buildProjectedHourlyList(
            today = today,
            tomorrow = tomorrow,
            dayAfter = remainingDaily.getOrNull(2),
            originalHourly = if (todayIdx == 0) data.hourlyList else emptyList(),
            lastUpdatedEpochMs = lastUpdated,
            nowEpochMs = nowEpochMs,
            currentHour = currentHour
        )
        val currentHourItem = projectedHourly.firstOrNull()

        val sunriseStr = today.sunriseTime?.takeIf { it.isNotBlank() } ?: data.telemetry.sunriseTime
        val sunsetStr = today.sunsetTime?.takeIf { it.isNotBlank() } ?: data.telemetry.sunsetTime
        val isDaytime = currentHourItem?.isDaytime ?: inferIsDaytime(nowZoned, sunriseStr, sunsetStr)
        val sunriseHour = parseClockTime(sunriseStr)?.let { it.hour + it.minute / 60.0 } ?: 6.0

        val projectedTemp = currentHourItem?.tempDegrees
            ?: estimateTemperatureForHour(today.minTemp, today.maxTemp, currentHour, sunriseHour)
        val projectedCondition = currentHourItem?.conditionText?.takeIf { it.isNotBlank() }
            ?: if (isDaytime) today.dayConditionText.ifBlank { today.conditionText }
            else today.nightConditionText.ifBlank { today.conditionText }
        val projectedWind = currentHourItem?.windSpeedKmH
            ?: if (isDaytime) today.dayWindSpeedKmH else today.nightWindSpeedKmH
        val projectedWindDir = if (isDaytime) {
            today.dayWindDirection.takeIf { it.isNotBlank() && it != "—" } ?: data.telemetry.windDirection
        } else {
            today.nightWindDirection.takeIf { it.isNotBlank() && it != "—" } ?: today.dayWindDirection
        }
        val projectedHumidity = currentHourItem?.humidityPercent?.takeIf { it in 1..100 }
            ?: if (!today.isHumidityUnavailable && today.humidityPercent in 1..100) today.humidityPercent else -1
        val humidityForPhysics = if (projectedHumidity in 1..100) projectedHumidity else 50

        val projectedFeelsLike = WeatherConsensus.computeSanitizedFeelsLike(
            actualTempC = projectedTemp.toDouble(),
            googleFeelsC = null,
            omFeelsC = null,
            humidityPercent = humidityForPhysics,
            windKmH = projectedWind.toDouble(),
            isDaytime = isDaytime
        )
        val projectedStormProb = currentHourItem?.thunderstormProbability ?: 0
        val projectedSkyTheme = resolveOfflineSkyTheme(projectedCondition, projectedStormProb, isDaytime)

        val projectedUv = currentHourItem?.uvIndex
            ?: if (isDaytime && currentHour in 10..15) today.uvIndex else 0
        val projectedUvCat = uvCategoryFor(projectedUv.coerceAtLeast(if (isDaytime) 0 else 0).let {
            if (it > 0) it else today.uvIndex
        })
        val sunProgress = computeSunProgress(nowZoned.toLocalTime(), sunriseStr, sunsetStr)
        val feelsReason = buildOfflineFeelsLikeReason(projectedTemp, projectedFeelsLike, humidityForPhysics, projectedWind)

        val projectedHero = data.hero.copy(
            tempDegrees = projectedTemp,
            feelsLikeDegrees = projectedFeelsLike,
            highDegrees = today.maxTemp,
            lowDegrees = today.minTemp,
            conditionText = projectedCondition,
            iconUri = currentHourItem?.iconUri ?: if (isDaytime) today.dayIconUri else today.nightIconUri,
            isDaytime = isDaytime,
            skyTheme = projectedSkyTheme,
            weatherStory = null,
            modelSourcesLabel = "Offline Forecast",
            feelsLikeReason = feelsReason
        )

        val projectedTelemetry = data.telemetry.copy(
            windSpeedKmH = projectedWind,
            windDirection = projectedWindDir.ifBlank { "—" },
            windGustKmH = projectedWind,
            windDegrees = WeatherMapper.cardinalToDegrees(projectedWindDir),
            precipitationMm = today.precipitationMm,
            uvIndex = projectedUv,
            maxUvIndex = today.uvIndex,
            uvCategory = if (today.uvCategory.isNotBlank()) today.uvCategory else projectedUvCat,
            humidityPercent = projectedHumidity,
            dewPointDegrees = if (projectedHumidity in 1..100) {
                estimateDewPoint(projectedTemp, projectedHumidity)
            } else {
                0
            },
            isDewPointUnavailable = projectedHumidity !in 1..100,
            pressureHpa = 0, // Live barometer sensor unavailable offline
            sunriseTime = sunriseStr,
            sunsetTime = sunsetStr,
            aqiValue = 0,
            aqiCategory = "Unavailable",
            pm25 = 0.0,
            visibilityKm = -1.0, // Live visibility sensor unavailable offline
            sunProgress = sunProgress,
            feelsLikeDegrees = projectedFeelsLike,
            feelsLikeReason = feelsReason,
            dominantPollutantLabel = ""
        )

        val projectedAlert = projectAlertsForOffline(
            originalAlert = data.alert,
            projectedHourly = projectedHourly,
            today = today,
            nowEpochMs = nowEpochMs
        )

        return data.copy(
            hero = projectedHero,
            alert = projectedAlert,
            hourlyList = projectedHourly,
            dailyList = remainingDaily,
            telemetry = projectedTelemetry,
            nowcast = null, // Never carry over elapsed live rain nowcasts offline
            liveSatellite = null, // Satellite imagery is live-only
            isOfflineData = true
        )
    }

    fun formatOfflineAgeLabel(
        lastUpdatedEpochMs: Long,
        nowEpochMs: Long = System.currentTimeMillis()
    ): String {
        if (lastUpdatedEpochMs <= 0L) return "saved forecast"
        val minutesAgo = ((nowEpochMs - lastUpdatedEpochMs) / 60_000L).coerceAtLeast(0L)
        return when {
            minutesAgo < 1L -> "just now"
            minutesAgo < 60L -> "${minutesAgo}m ago"
            minutesAgo < 24L * 60L -> "${minutesAgo / 60L}h ago"
            else -> "${minutesAgo / (24L * 60L)}d ago"
        }
    }

    private fun buildProjectedHourlyList(
        today: DailyItem,
        tomorrow: DailyItem?,
        dayAfter: DailyItem?,
        originalHourly: List<HourlyItem>,
        lastUpdatedEpochMs: Long,
        nowEpochMs: Long,
        currentHour: Int
    ): List<HourlyItem> {
        val todayHours = today.hourlyList
        if (todayHours.isNotEmpty()) {
            val remainingToday = todayHours.filterIndexed { idx, item ->
                val parsed = WeatherSummaryFormatter.parseHourOfDay(item.hourLabel) ?: idx
                parsed >= currentHour
            }
            val combined = buildList {
                addAll(remainingToday)
                if (size < 24 && tomorrow != null) {
                    addAll(tomorrow.hourlyList)
                }
                if (size < 24 && dayAfter != null) {
                    addAll(dayAfter.hourlyList)
                }
            }.take(24)

            if (combined.isNotEmpty()) {
                return combined.mapIndexed { idx, item ->
                    if (idx == 0) item.copy(hourLabel = "Now") else item
                }
            }
        }

        if (originalHourly.isNotEmpty() && lastUpdatedEpochMs > 0L && nowEpochMs >= lastUpdatedEpochMs) {
            val elapsedHours = ((nowEpochMs - lastUpdatedEpochMs) / 3_600_000L).toInt().coerceAtLeast(0)
            if (elapsedHours in 0 until originalHourly.size) {
                return originalHourly.drop(elapsedHours).take(24).mapIndexed { idx, item ->
                    if (idx == 0) item.copy(hourLabel = "Now") else item
                }
            }
        }

        return emptyList()
    }

    private fun projectAlertsForOffline(
        originalAlert: SevereAlertInfo,
        projectedHourly: List<HourlyItem>,
        today: DailyItem,
        nowEpochMs: Long
    ): SevereAlertInfo {
        // Only preserve official warnings with an explicit future expiration timestamp
        val unexpiredOfficial = originalAlert.officialAlerts.filter { alert ->
            val exp = alert.expiresEpochMs
            exp != null && exp > nowEpochMs
        }

        val hourlyStormProbs = projectedHourly.map { it.thunderstormProbability }
        val peakEntry = projectedHourly.withIndex().maxByOrNull { it.value.thunderstormProbability }
        val maxHourlyStorm = peakEntry?.value?.thunderstormProbability ?: 0
        val effectiveStormProb = if (hourlyStormProbs.isNotEmpty()) {
            maxHourlyStorm
        } else {
            today.thunderstormProbability
        }
        val peakHourLabel = if (maxHourlyStorm >= 30) peakEntry?.value?.hourLabel else null

        if (unexpiredOfficial.isNotEmpty()) {
            val top = unexpiredOfficial.first()
            return SevereAlertInfo(
                riskLevel = maxOfSeverity(top.severity, stormRiskLevelFor(effectiveStormProb)),
                thunderstormProbability = effectiveStormProb,
                title = top.title,
                subtitle = top.description.ifBlank { top.areaName.ifBlank { "Active official weather warning" } },
                isVisible = true,
                peakHourLabel = peakHourLabel,
                hourlyStormProbabilities = hourlyStormProbs,
                officialAlerts = unexpiredOfficial,
                sourceLabel = top.source.ifBlank { "Official Alert" },
                liveSatellite = null
            )
        }

        val stormRisk = stormRiskLevelFor(effectiveStormProb)
        if (stormRisk == SeverityRiskLevel.LOW) {
            return SevereAlertInfo(
                riskLevel = SeverityRiskLevel.LOW,
                thunderstormProbability = effectiveStormProb,
                title = "No Alerts",
                subtitle = "No forecasted storm warnings",
                isVisible = false,
                peakHourLabel = null,
                hourlyStormProbabilities = hourlyStormProbs,
                officialAlerts = emptyList(),
                sourceLabel = null,
                liveSatellite = null
            )
        }

        val title = when (stormRisk) {
            SeverityRiskLevel.SEVERE -> "Severe Thunderstorm Forecast"
            SeverityRiskLevel.HIGH -> "Thunderstorm Watch"
            else -> "Storm Risk Forecast"
        }
        val subtitle = if (!peakHourLabel.isNullOrBlank()) {
            "Forecasted thunderstorm risk ($effectiveStormProb%) peaking around $peakHourLabel."
        } else {
            "Forecasted thunderstorm risk ($effectiveStormProb%) in your saved offline forecast."
        }
        return SevereAlertInfo(
            riskLevel = stormRisk,
            thunderstormProbability = effectiveStormProb,
            title = title,
            subtitle = subtitle,
            isVisible = true,
            peakHourLabel = peakHourLabel,
            hourlyStormProbabilities = hourlyStormProbs,
            officialAlerts = emptyList(),
            sourceLabel = "Offline Forecast",
            liveSatellite = null
        )
    }

    private fun stormRiskLevelFor(prob: Int): SeverityRiskLevel = when {
        prob >= 70 -> SeverityRiskLevel.SEVERE
        prob >= 50 -> SeverityRiskLevel.HIGH
        prob >= 30 -> SeverityRiskLevel.MODERATE
        else -> SeverityRiskLevel.LOW
    }

    private fun maxOfSeverity(a: SeverityRiskLevel, b: SeverityRiskLevel): SeverityRiskLevel =
        if (a.ordinal >= b.ordinal) a else b

    internal fun estimateTemperatureForHour(
        minTemp: Int,
        maxTemp: Int,
        hour: Int,
        sunriseHour: Double = 6.0
    ): Int {
        // Asymmetric sunrise-anchored diurnal curve:
        // minimum ~30m after sunrise, afternoon peak ~9h later, slower nocturnal cooling.
        val tMin = (sunriseHour + 0.5).coerceIn(4.0, 9.0)
        val tMax = (tMin + 9.0).coerceIn(13.5, 16.5)
        val h = hour.mod(24).toDouble()
        val fraction = if (h in tMin..tMax) {
            0.5 - 0.5 * kotlin.math.cos(Math.PI * (h - tMin) / (tMax - tMin))
        } else {
            val elapsed = if (h > tMax) h - tMax else (24.0 - tMax) + h
            val coolingSpan = 24.0 - (tMax - tMin)
            0.5 + 0.5 * kotlin.math.cos(Math.PI * (elapsed / coolingSpan))
        }.coerceIn(0.0, 1.0)
        return (minTemp + (maxTemp - minTemp) * fraction).roundToInt()
    }

    internal fun inferIsDaytime(nowZoned: ZonedDateTime, sunrise: String, sunset: String): Boolean {
        val rise = parseClockTime(sunrise)
        val set = parseClockTime(sunset)
        val localTime = nowZoned.toLocalTime()
        if (rise != null && set != null && rise != set) {
            return if (rise.isBefore(set)) {
                !localTime.isBefore(rise) && localTime.isBefore(set)
            } else {
                // Midnight-wrapping high-latitude summer: day spans [rise..24:00) U [00:00..set)
                !localTime.isBefore(rise) || localTime.isBefore(set)
            }
        }
        return nowZoned.hour in 6..18
    }

    internal fun computeSunProgress(now: LocalTime, sunrise: String, sunset: String): Float {
        val rise = parseClockTime(sunrise) ?: return if (now.hour in 6..18) ((now.hour - 6) / 12f).coerceIn(0f, 1f) else 0f
        val set = parseClockTime(sunset) ?: return 0.5f
        val riseMin = rise.hour * 60 + rise.minute
        val setMin = set.hour * 60 + set.minute
        if (riseMin == setMin) return 0.5f
        val nowMin = now.hour * 60 + now.minute
        val dayLength = if (setMin > riseMin) setMin - riseMin else (1440 - riseMin) + setMin
        val isDay = if (setMin > riseMin) nowMin in riseMin until setMin else (nowMin >= riseMin || nowMin < setMin)
        return if (isDay) {
            val elapsed = if (nowMin >= riseMin) nowMin - riseMin else (1440 - riseMin) + nowMin
            (elapsed.toFloat() / dayLength.coerceAtLeast(1).toFloat()).coerceIn(0f, 1f)
        } else {
            val nightLength = (1440 - dayLength).coerceAtLeast(1)
            val elapsed = if (nowMin >= setMin) nowMin - setMin else (1440 - setMin) + nowMin
            (elapsed.toFloat() / nightLength.toFloat()).coerceIn(0f, 1f)
        }
    }

    private fun parseClockTime(raw: String): LocalTime? {
        val parts = raw.trim().split(":")
        if (parts.size < 2) return null
        val h = parts[0].toIntOrNull() ?: return null
        val m = parts[1].take(2).toIntOrNull() ?: return null
        return if (h in 0..23 && m in 0..59) LocalTime.of(h, m) else null
    }

    private fun resolveOfflineSkyTheme(conditionText: String, stormProb: Int, isDaytime: Boolean): SkyThemeType {
        val c = conditionText.lowercase()
        return when {
            c.contains("thunder") || c.contains("storm") || stormProb >= 50 -> SkyThemeType.THUNDERSTORM
            c.contains("snow") || c.contains("sleet") || c.contains("blizzard") -> SkyThemeType.SNOW
            c.contains("rain") || c.contains("drizzle") || c.contains("shower") -> SkyThemeType.RAIN
            c.contains("cloud") || c.contains("overcast") || c.contains("fog") || c.contains("mist") -> SkyThemeType.OVERCAST
            isDaytime -> SkyThemeType.CLEAR_DAY
            else -> SkyThemeType.CLEAR_NIGHT
        }
    }

    private fun uvCategoryFor(uv: Int): String = when {
        uv >= 11 -> "Extreme"
        uv >= 8 -> "Very High"
        uv >= 6 -> "High"
        uv >= 3 -> "Moderate"
        else -> "Low"
    }

    private fun estimateDewPoint(tempC: Int, humidityPercent: Int): Int {
        // Magnus-Tetens approximation
        val rh = humidityPercent.coerceIn(1, 100) / 100.0
        val alpha = (17.27 * tempC) / (237.7 + tempC) + kotlin.math.ln(rh)
        return ((237.7 * alpha) / (17.27 - alpha)).roundToInt()
    }

    private fun buildOfflineFeelsLikeReason(temp: Int, feelsLike: Int, humidity: Int, windKmH: Int): String {
        val diff = feelsLike - temp
        return when {
            diff >= 3 && humidity >= 60 -> "Humidity makes it feel warmer (offline forecast)"
            diff <= -3 && windKmH >= 15 -> "Wind makes it feel cooler (offline forecast)"
            else -> "Based on your saved offline forecast"
        }
    }
}
