package com.google.weatherapp.ui.components

import android.content.Context
import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.reflect.TypeToken
import com.google.weatherapp.BuildConfig
import com.google.weatherapp.data.api.ApiClient
import com.google.weatherapp.data.api.await
import com.google.weatherapp.data.model.BentoTelemetry
import com.google.weatherapp.data.model.HeroWeather
import com.google.weatherapp.data.model.PrecipitationNowcast
import com.google.weatherapp.data.model.SevereAlertInfo
import com.google.weatherapp.data.model.SeverityRiskLevel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File

class AiWeatherStoryService(
    private val context: Context? = null,
    private val httpClient: OkHttpClient = ApiClient.okHttpClient
) {
    private val gson = Gson()
    private val storyCache = object : LinkedHashMap<String, String>(40, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean {
            return size > MAX_CACHED_STORIES
        }
    }
    @Volatile
    private var diskLoaded = false

    private fun ensureDiskCacheLoaded() {
        if (diskLoaded) return
        val dir = context?.cacheDir ?: run {
            diskLoaded = true
            return
        }
        try {
            val file = File(dir, DISK_CACHE_FILENAME)
            if (file.exists() && file.length() in 1L..262_144L) {
                val type = object : TypeToken<LinkedHashMap<String, String>>() {}.type
                val parsed: LinkedHashMap<String, String>? = gson.fromJson(file.readText(), type)
                if (!parsed.isNullOrEmpty()) {
                    synchronized(storyCache) {
                        if (storyCache.isEmpty()) {
                            parsed.entries.take(MAX_CACHED_STORIES).forEach { (k, v) ->
                                if (k.isNotBlank() && v.isNotBlank()) storyCache[k] = v
                            }
                        }
                    }
                }
            }
        } catch (_: Exception) {
            // Corrupted cache ignored
        } finally {
            diskLoaded = true
        }
    }

    private fun persistDiskCache() {
        val dir = context?.cacheDir ?: return
        try {
            val snapshot = synchronized(storyCache) { LinkedHashMap(storyCache) }
            val file = File(dir, DISK_CACHE_FILENAME)
            file.writeText(gson.toJson(snapshot))
        } catch (_: Exception) {
            // Non-critical cache failure
        }
    }

    internal fun buildStoryCacheKey(
        hero: HeroWeather,
        telemetry: BentoTelemetry?,
        alert: SevereAlertInfo?,
        nowcast: PrecipitationNowcast?,
        isOffline: Boolean
    ): String {
        val tempBucket = kotlin.math.round(hero.tempDegrees / 2.0).toInt() * 2
        val windBucket = (telemetry?.windSpeedKmH ?: 0) / 15
        val highUv = (telemetry?.maxUvIndex ?: 0) >= 8
        val alertKey = alert?.takeIf { it.riskLevel != SeverityRiskLevel.LOW }?.title.orEmpty()
        val satKey = alert?.liveSatellite?.formatCompactSummary().orEmpty()
        val precipKey = nowcast?.takeIf { it.isPrecipitationImminent }?.summaryText.orEmpty()
        return "${hero.locationName}_${tempBucket}_${hero.conditionText}_${hero.isDaytime}_${windBucket}_${highUv}_${alertKey}_${satKey}_${precipKey}_$isOffline"
    }

    suspend fun generateStory(
        hero: HeroWeather,
        persona: String = "witty but helpful",
        telemetry: BentoTelemetry? = null,
        alert: SevereAlertInfo? = null,
        nowcast: PrecipitationNowcast? = null,
        isOffline: Boolean = false
    ): String? {
        val cacheKey = buildStoryCacheKey(hero, telemetry, alert, nowcast, isOffline)

        if (isOffline) {
            synchronized(storyCache) {
                storyCache[cacheKey]?.let { return it }
            }
            val offlineStory = buildOfflineStory(hero, telemetry, alert)
            synchronized(storyCache) {
                storyCache[cacheKey] = offlineStory
            }
            return offlineStory
        }

        return withContext(Dispatchers.IO) {
            ensureDiskCacheLoaded()
            synchronized(storyCache) {
                storyCache[cacheKey]?.let { return@withContext it }
            }

            if (BuildConfig.GEMINI_API_KEY.isBlank() || BuildConfig.GEMINI_API_KEY == "AIzaSyDummyKeyForGeminiApi") {
                return@withContext buildOfflineStory(hero, telemetry, alert)
            }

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

            val story = requestGeminiSummary(prompt)
            if (!story.isNullOrBlank()) {
                synchronized(storyCache) {
                    storyCache[cacheKey] = story
                }
                persistDiskCache()
                story
            } else {
                // Transient failure while online: return instant offline summary without poisoning cache
                buildOfflineStory(hero, telemetry, alert)
            }
        }
    }

    private suspend fun requestGeminiSummary(prompt: String): String? {
        return try {
            withTimeoutOrNull(REQUEST_TIMEOUT_MS) {
                val partObj = JsonObject().apply { addProperty("text", prompt) }
                val partsArray = JsonArray().apply { add(partObj) }
                val contentObj = JsonObject().apply { add("parts", partsArray) }
                val contentsArray = JsonArray().apply { add(contentObj) }
                val genConfig = JsonObject().apply {
                    addProperty("maxOutputTokens", 120)
                    addProperty("temperature", 0.6)
                }
                val payload = JsonObject().apply {
                    add("contents", contentsArray)
                    add("generationConfig", genConfig)
                }

                val request = Request.Builder()
                    .url(GEMINI_ENDPOINT)
                    .header("x-goog-api-key", BuildConfig.GEMINI_API_KEY)
                    .post(gson.toJson(payload).toRequestBody(JSON_MEDIA_TYPE))
                    .build()

                httpClient.newCall(request).await().use { response ->
                    if (!response.isSuccessful) return@withTimeoutOrNull null
                    val body = response.body?.string() ?: return@withTimeoutOrNull null
                    parseGeminiResponseText(body)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    internal fun parseGeminiResponseText(rawJson: String): String? {
        return try {
            val root = JsonParser.parseString(rawJson).asJsonObject
            val candidates = root.getAsJsonArray("candidates") ?: return null
            val firstCandidate = candidates.firstOrNull()?.takeIf { it.isJsonObject }?.asJsonObject ?: return null
            val content = firstCandidate.getAsJsonObject("content") ?: return null
            val parts = content.getAsJsonArray("parts") ?: return null
            val text = parts.firstOrNull()?.takeIf { it.isJsonObject }?.asJsonObject?.get("text")?.asString
            text?.trim()?.replace("\"", "")?.takeIf { it.isNotBlank() }
        } catch (_: Exception) {
            null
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

    companion object {
        private const val MAX_CACHED_STORIES = 32
        private const val DISK_CACHE_FILENAME = "weather_story_cache.json"
        private const val REQUEST_TIMEOUT_MS = 8_000L
        private const val GEMINI_ENDPOINT =
            "https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash-lite:generateContent"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}
