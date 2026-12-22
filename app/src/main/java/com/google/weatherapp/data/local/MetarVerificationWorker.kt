package com.google.weatherapp.data.local

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.google.gson.JsonParser
import com.google.weatherapp.data.api.ApiClient
import com.google.weatherapp.data.api.await
import kotlinx.coroutines.CancellationException
import okhttp3.Request
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.hypot

object MetarParser {
    fun parseNearestObservation(
        rawJson: String,
        targetLat: Double,
        targetLon: Double
    ): Pair<Double, Boolean>? {
        return try {
            val parsed = JsonParser.parseString(rawJson)
            if (!parsed.isJsonArray) return null
            val arr = parsed.asJsonArray
            var bestDist = Double.MAX_VALUE
            var bestObs: Pair<Double, Boolean>? = null

            for (elem in arr) {
                if (!elem.isJsonObject) continue
                val obj = elem.asJsonObject
                val temp = obj.get("temp")?.takeIf { !it.isJsonNull }?.asDouble ?: continue
                val lat = obj.get("lat")?.takeIf { !it.isJsonNull }?.asDouble ?: targetLat
                val lon = obj.get("lon")?.takeIf { !it.isJsonNull }?.asDouble ?: targetLon
                val dist = hypot(lat - targetLat, lon - targetLon)
                if (dist > 0.6) continue

                val wx = obj.get("wxString")?.takeIf { !it.isJsonNull }?.asString?.uppercase(Locale.US).orEmpty()
                val isRaining = wx.contains("RA") ||
                    wx.contains("DZ") ||
                    wx.contains("TS") ||
                    wx.contains("SH") ||
                    wx.contains("GR") ||
                    wx.contains("SN")
                if (dist < bestDist) {
                    bestDist = dist
                    bestObs = temp to isRaining
                }
            }
            bestObs
        } catch (_: Exception) {
            null
        }
    }
}

/**
 * Low-frequency daily Tier B verification worker: runs only when unmetered Wi-Fi and charging
 * are available, pulling physical METAR surface station truth for coarsened pending tiles.
 */
class MetarVerificationWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val db = ForecastVerificationDb(applicationContext)
        val pendingTiles = db.getPendingTilesForMetar(limit = 3)
        if (pendingTiles.isEmpty()) return Result.success()

        val client = ApiClient.okHttpClient
        val nowMs = System.currentTimeMillis()
        for ((tileLat, tileLon) in pendingTiles) {
            try {
                val minLat = (tileLat - 0.35).coerceIn(-89.5, 89.5)
                val maxLat = (tileLat + 0.35).coerceIn(-89.5, 89.5)
                val minLon = (tileLon - 0.35).coerceIn(-179.5, 179.5)
                val maxLon = (tileLon + 0.35).coerceIn(-179.5, 179.5)
                val url = String.format(
                    Locale.US,
                    "https://aviationweather.gov/api/data/metar?bbox=%.2f,%.2f,%.2f,%.2f&format=json&hours=2",
                    minLat,
                    minLon,
                    maxLat,
                    maxLon
                )
                val req = Request.Builder().url(url).build()
                val body = client.newCall(req).await().use { resp ->
                    if (!resp.isSuccessful) null else resp.body?.string()
                } ?: continue
                val obs = MetarParser.parseNearestObservation(body, tileLat, tileLon) ?: continue
                db.gradeWithObservation(
                    latitude = tileLat,
                    longitude = tileLon,
                    observedTempC = obs.first,
                    observedRaining = obs.second,
                    nowEpochMs = nowMs
                )
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Skip unreachable tile cleanly
            }
        }
        return Result.success()
    }

    companion object {
        private const val UNIQUE_WORK_NAME = "almanac_metar_verification"

        fun schedulePeriodic(context: Context) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.UNMETERED)
                .setRequiresCharging(true)
                .setRequiresBatteryNotLow(true)
                .build()
            val request = PeriodicWorkRequestBuilder<MetarVerificationWorker>(24, TimeUnit.HOURS)
                .setConstraints(constraints)
                .build()
            WorkManager.getInstance(context.applicationContext).enqueueUniquePeriodicWork(
                UNIQUE_WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                request
            )
        }
    }
}
