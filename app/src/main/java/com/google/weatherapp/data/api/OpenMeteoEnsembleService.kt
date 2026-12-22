package com.google.weatherapp.data.api

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import retrofit2.http.GET
import retrofit2.http.Query
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

interface OpenMeteoEnsembleService {
    @GET("v1/ensemble")
    suspend fun getEnsembleForecast(
        @Query("latitude") latitude: Double,
        @Query("longitude") longitude: Double,
        @Query("hourly") hourly: String = "temperature_2m,precipitation",
        @Query("models") models: String = "ecmwf_ifs025,gfs_seamless",
        @Query("timezone") timezone: String = "auto",
        @Query("forecast_days") forecastDays: Int = 10
    ): JsonObject
}

data class EnsembleHourStats(
    val p10TempC: Double,
    val p50TempC: Double,
    val p90TempC: Double,
    val precipProbPercent: Int,
    val memberCount: Int
)

data class EnsembleDayStats(
    val dateIso: String,
    val highP10C: Double,
    val highP50C: Double,
    val highP90C: Double,
    val lowP10C: Double,
    val lowP50C: Double,
    val lowP90C: Double,
    val precipProbPercent: Int,
    val confidencePercent: Int,
    val spreadDegrees: Double,
    val memberCount: Int
)

data class ProbabilisticEnsembleData(
    val hourlyByTime: Map<String, EnsembleHourStats>,
    val dailyByDate: Map<String, EnsembleDayStats>,
    val totalMembers: Int
)

/**
 * Parses Open-Meteo's multi-member ensemble JSON (~80+ perturbed members from ECMWF IFS + GFS)
 * into calibrated hourly and daily P10/P50/P90 percentiles and precipitation probabilities.
 */
object OpenMeteoEnsembleParser {

    fun parse(raw: JsonObject?): ProbabilisticEnsembleData? {
        val hourly = raw?.getAsJsonObject("hourly") ?: return null
        val timeArr = hourly.getAsJsonArray("time") ?: return null
        val times = ArrayList<String>(timeArr.size())
        for (elem in timeArr) {
            if (!elem.isJsonNull) times.add(elem.asString)
        }
        if (times.isEmpty()) return null

        val tempMembers = mutableListOf<List<Double?>>()
        val precipMembers = mutableListOf<List<Double?>>()

        for (key in hourly.keySet()) {
            val isTempKey = key == "temperature_2m" || key.startsWith("temperature_2m_")
            val isPrecipKey = key == "precipitation" ||
                (key.startsWith("precipitation_") && !key.startsWith("precipitation_probability"))
            if (!isTempKey && !isPrecipKey) continue
            val arr = hourly.get(key)?.takeIf { it.isJsonArray }?.asJsonArray ?: continue
            val values = parseNullableDoubles(arr)
            if (isTempKey) {
                if (values.any { it != null }) tempMembers.add(values)
            } else {
                if (values.any { it != null }) precipMembers.add(values)
            }
        }

        val totalMembers = maxOf(tempMembers.size, precipMembers.size)
        if (totalMembers == 0) return null

        val hourlyByTime = LinkedHashMap<String, EnsembleHourStats>(times.size)
        val dayHourIndices = LinkedHashMap<String, MutableList<Int>>()

        for (i in times.indices) {
            val tKey = times[i]
            if (hourlyByTime.containsKey(tKey)) continue
            val dateIso = tKey.substringBefore('T')
            if (dateIso.length >= 10) {
                dayHourIndices.getOrPut(dateIso) { mutableListOf() }.add(i)
            }

            val hourTemps = ArrayList<Double>(tempMembers.size)
            for (member in tempMembers) {
                member.getOrNull(i)?.takeIf { it.isFinite() }?.let { hourTemps.add(it) }
            }
            if (hourTemps.isEmpty()) continue
            hourTemps.sort()

            val p10 = percentile(hourTemps, 0.10)
            val p50 = percentile(hourTemps, 0.50)
            val p90 = percentile(hourTemps, 0.90)

            val hourPrecips = ArrayList<Double>(precipMembers.size)
            for (member in precipMembers) {
                member.getOrNull(i)?.takeIf { it.isFinite() }?.let { hourPrecips.add(it) }
            }
            val wetCount = hourPrecips.count { it >= 0.1 }
            val precipProb = if (hourPrecips.isNotEmpty()) {
                ((wetCount * 100.0) / hourPrecips.size).roundToInt().coerceIn(0, 100)
            } else {
                0
            }

            hourlyByTime[tKey] = EnsembleHourStats(
                p10TempC = p10,
                p50TempC = p50,
                p90TempC = p90,
                precipProbPercent = precipProb,
                memberCount = maxOf(hourTemps.size, hourPrecips.size)
            )
        }

        val dailyByDate = LinkedHashMap<String, EnsembleDayStats>(dayHourIndices.size)
        var dayIdx = 0
        for ((dateIso, indices) in dayHourIndices) {
            val memberHighs = ArrayList<Double>(tempMembers.size)
            val memberLows = ArrayList<Double>(tempMembers.size)
            for (member in tempMembers) {
                var hi = Double.NEGATIVE_INFINITY
                var lo = Double.POSITIVE_INFINITY
                var validCount = 0
                for (idx in indices) {
                    val v = member.getOrNull(idx) ?: continue
                    if (!v.isFinite()) continue
                    if (v > hi) hi = v
                    if (v < lo) lo = v
                    validCount++
                }
                if (validCount > 0) {
                    memberHighs.add(hi)
                    memberLows.add(lo)
                }
            }
            if (memberHighs.isEmpty()) {
                dayIdx++
                continue
            }
            memberHighs.sort()
            memberLows.sort()

            val highP10 = percentile(memberHighs, 0.10)
            val highP50 = percentile(memberHighs, 0.50)
            val highP90 = percentile(memberHighs, 0.90)
            val lowP10 = percentile(memberLows, 0.10)
            val lowP50 = percentile(memberLows, 0.50)
            val lowP90 = percentile(memberLows, 0.90)

            var wetMembers = 0
            var totalPrecipMembers = 0
            for (member in precipMembers) {
                var sumMm = 0.0
                var maxMm = 0.0
                var validCount = 0
                for (idx in indices) {
                    val p = member.getOrNull(idx) ?: continue
                    if (!p.isFinite()) continue
                    sumMm += p.coerceAtLeast(0.0)
                    if (p > maxMm) maxMm = p
                    validCount++
                }
                if (validCount > 0) {
                    totalPrecipMembers++
                    if (sumMm >= 0.4 || maxMm >= 0.2) {
                        wetMembers++
                    }
                }
            }
            val dailyPrecipProb = if (totalPrecipMembers > 0) {
                ((wetMembers * 100.0) / totalPrecipMembers).roundToInt().coerceIn(0, 100)
            } else {
                0
            }

            // Half-width spread from P10..P90 across daily extrema, rounded to 1 decimal
            val rawHalfSpread = ((highP90 - highP10) + (lowP90 - lowP10)) * 0.25
            val roundedSpread = (rawHalfSpread * 10.0).roundToInt() / 10.0
            val confidence = (98.0 - rawHalfSpread * 5.2 - dayIdx * 1.1)
                .roundToInt()
                .coerceIn(48, 98)

            dailyByDate[dateIso] = EnsembleDayStats(
                dateIso = dateIso,
                highP10C = highP10,
                highP50C = highP50,
                highP90C = highP90,
                lowP10C = lowP10,
                lowP50C = lowP50,
                lowP90C = lowP90,
                precipProbPercent = dailyPrecipProb,
                confidencePercent = confidence,
                spreadDegrees = roundedSpread,
                memberCount = maxOf(memberHighs.size, totalPrecipMembers)
            )
            dayIdx++
        }

        return ProbabilisticEnsembleData(
            hourlyByTime = hourlyByTime,
            dailyByDate = dailyByDate,
            totalMembers = totalMembers
        )
    }

    private fun parseNullableDoubles(arr: JsonArray): List<Double?> {
        val out = ArrayList<Double?>(arr.size())
        for (elem in arr) {
            if (elem == null || elem.isJsonNull) {
                out.add(null)
            } else {
                out.add(runCatching { elem.asDouble }.getOrNull())
            }
        }
        return out
    }

    internal fun percentile(sorted: List<Double>, q: Double): Double {
        if (sorted.isEmpty()) return 0.0
        if (sorted.size == 1) return sorted[0]
        val clamped = q.coerceIn(0.0, 1.0)
        val pos = clamped * (sorted.size - 1)
        val lo = floor(pos).toInt()
        val hi = ceil(pos).toInt()
        if (lo == hi) return sorted[lo]
        val frac = pos - lo
        return sorted[lo] + (sorted[hi] - sorted[lo]) * frac
    }
}
