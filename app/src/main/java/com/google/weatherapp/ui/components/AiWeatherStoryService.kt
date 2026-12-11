package com.google.weatherapp.ui.components

import com.google.ai.client.generativeai.GenerativeModel
import com.google.weatherapp.BuildConfig
import com.google.weatherapp.data.model.BentoTelemetry
import com.google.weatherapp.data.model.HeroWeather
import com.google.weatherapp.data.model.PrecipitationNowcast
import com.google.weatherapp.data.model.SevereAlertInfo
import com.google.weatherapp.data.model.SeverityRiskLevel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class AiWeatherStoryService {
    private val generativeModel = GenerativeModel(
        modelName = "gemini-2.5-flash-lite",
        apiKey = BuildConfig.GEMINI_API_KEY
    )

    private val storyCache = mutableMapOf<String, String>()

    suspend fun generateStory(
        hero: HeroWeather,
        persona: String = "witty but helpful",
        telemetry: BentoTelemetry? = null,
        alert: SevereAlertInfo? = null,
        nowcast: PrecipitationNowcast? = null,
        isOffline: Boolean = false
    ): String? {
        val alertKey = alert?.takeIf { it.riskLevel != SeverityRiskLevel.LOW }?.title.orEmpty()
        val satKey = alert?.liveSatellite?.formatCompactSummary().orEmpty()
        val precipKey = nowcast?.takeIf { it.isPrecipitationImminent }?.summaryText.orEmpty()
        val cacheKey = "${hero.locationName}_${hero.tempDegrees}_${hero.conditionText}_${hero.isDaytime}_${alertKey}_${satKey}_${precipKey}_$isOffline"
        synchronized(storyCache) {
            storyCache[cacheKey]?.let { return it }
        }

        if (isOffline) {
            val offlineStory = buildOfflineStory(hero, telemetry, alert)
            synchronized(storyCache) {
                storyCache[cacheKey] = offlineStory
            }
            return offlineStory
        }

        return withContext(Dispatchers.IO) {
            val story = try {
                if (BuildConfig.GEMINI_API_KEY.isBlank() || BuildConfig.GEMINI_API_KEY == "AIzaSyDummyKeyForGeminiApi") {
                    null
                } else {
                    val contextLines = buildString {
                        appendLine("Location: ${hero.locationName}")
                        appendLine("Condition: ${hero.conditionText}")
                        appendLine("Temperature: ${hero.tempDegrees}°C (Feels Like: ${hero.feelsLikeDegrees}°C)")
                        appendLine("High/Low: ${hero.highDegrees}°C / ${hero.lowDegrees}°C")
                        appendLine("Is Daytime: ${hero.isDaytime}")
                        telemetry?.let { t ->
                            val humPart = if (t.humidityPercent >= 0) ", Humidity: ${t.humidityPercent}%" else ""
                            appendLine("Wind: ${t.windSpeedKmH} km/h (gusts ${t.windGustKmH} km/h)$humPart, UV: ${t.uvIndex} (${t.uvCategory})")
                            if (t.precipitationMm > 0.0) appendLine("Expected 24h Precipitation: ${t.precipitationMm} mm")
                            if (t.aqiCategory != "Unavailable") appendLine("Air Quality: ${t.aqiValue} ${t.aqiScaleLabel} (${t.aqiCategory})")
                        }
                        nowcast?.takeIf { it.isPrecipitationImminent }?.let { n ->
                            appendLine("Short-Term Precipitation Forecast: ${n.summaryText}")
                        }
                        alert?.takeIf { it.riskLevel != SeverityRiskLevel.LOW }?.let { a ->
                            appendLine("Active Alert: ${a.title} - ${a.subtitle}")
                        }
                        alert?.liveSatellite?.takeIf { it.hasActiveStormOrLightning || it.hasObservedRain }?.formatCompactSummary()?.let { sat ->
                            appendLine("Live Space Satellite Observation (Meteosat): $sat")
                        }
                    }.trim()

                    val prompt = """
                        You are a $persona weather app assistant. Given the exact verified weather conditions below,
                        generate a concise, accurate, maximum 2-sentence weather note that never contradicts any rain, snow, ice, wind, heat, UV, or storm alert.
                        Always use metric units only (°C, km/h, mm, km, hPa) and never use Fahrenheit or mph.

                        $contextLines
                    """.trimIndent()

                    val response = generativeModel.generateContent(prompt)
                    response.text?.trim()?.replace("\"", "")
                }
            } catch (e: Exception) {
                null
            }

            val finalStory = story?.takeIf { it.isNotBlank() } ?: buildOfflineStory(hero, telemetry, alert)
            synchronized(storyCache) {
                storyCache[cacheKey] = finalStory
            }
            finalStory
        }
    }

    internal fun buildOfflineStory(
        hero: HeroWeather,
        telemetry: BentoTelemetry?,
        alert: SevereAlertInfo?
    ): String {
        val cond = hero.conditionText.lowercase()
        val firstSentence = when {
            alert != null && alert.isVisible && alert.riskLevel != SeverityRiskLevel.LOW -> {
                val rawTitle = alert.title.trim()
                val formattedAlert = if (rawTitle.any { it.isLetter() } && rawTitle == rawTitle.uppercase()) {
                    rawTitle.lowercase().replaceFirstChar { it.uppercase() }
                } else {
                    rawTitle
                }
                if (formattedAlert.endsWith(" nearby", ignoreCase = true)) {
                    "${formattedAlert.dropLast(7)} near ${hero.locationName}, with temperatures between ${hero.lowDegrees}°C and ${hero.highDegrees}°C."
                } else {
                    "$formattedAlert for ${hero.locationName} today, with temperatures between ${hero.lowDegrees}°C and ${hero.highDegrees}°C."
                }
            }
            hero.highDegrees >= 35 ->
                "Very hot conditions ahead in ${hero.locationName}, climbing to ${hero.highDegrees}°C with ${cond} skies."
            hero.lowDegrees <= 2 ->
                "Chilly ${cond} conditions in ${hero.locationName}, dipping to a low of ${hero.lowDegrees}°C."
            cond.contains("rain") || cond.contains("shower") || cond.contains("storm") ->
                "Expect ${cond} in ${hero.locationName} today, with a high of ${hero.highDegrees}°C and low of ${hero.lowDegrees}°C."
            else ->
                "${hero.conditionText} in ${hero.locationName} around ${hero.tempDegrees}°C, heading for a high of ${hero.highDegrees}°C and a low of ${hero.lowDegrees}°C."
        }
        val secondSentence = when {
            (telemetry?.windSpeedKmH ?: 0) >= 35 ->
                "Breezy winds near ${telemetry?.windSpeedKmH} km/h — plan for gusts outdoors."
            (telemetry?.maxUvIndex ?: 0) >= 8 ->
                "Peak UV reaches ${telemetry?.maxUvIndex}, so pack sun protection for midday."
            (telemetry?.precipitationMm ?: 0.0) >= 1.0 ->
                "Around ${telemetry?.precipitationMm} mm of precipitation is expected today."
            hero.highDegrees >= 35 ->
                "Carry extra water and keep to shade during peak afternoon heat."
            (telemetry?.humidityPercent ?: -1) >= 75 ->
                "Humidity sits near ${telemetry?.humidityPercent}%, making the air feel heavier."
            kotlin.math.abs(hero.feelsLikeDegrees - hero.tempDegrees) >= 3 ->
                "It feels closer to ${hero.feelsLikeDegrees}°C outside right now."
            (telemetry?.windSpeedKmH ?: 0) >= 15 ->
                "Light winds around ${telemetry?.windSpeedKmH} km/h keep the air moving."
            hero.isDaytime ->
                "Winds stay light and conditions look steady through the day."
            else ->
                "Calm, settled conditions continue into the night."
        }
        return "$firstSentence $secondSentence"
    }
}
