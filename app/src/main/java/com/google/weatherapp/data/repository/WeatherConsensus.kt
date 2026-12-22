package com.google.weatherapp.data.repository

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.weatherapp.data.api.OpenMeteoAirQualityCurrent
import com.google.weatherapp.data.local.AdaptiveModelAdjustments
import com.google.weatherapp.data.model.EnsembleDispersion
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Pure meteorological consensus, physical validation, and probabilistic dispersion engine.
 * Combines Google Weather with up to 5–6 independent Open-Meteo models using lead-time-aware
 * skill weights, outlier dampening, and calibrated rain averaging (no double-counting).
 */
internal object WeatherConsensus {

    internal const val MODEL_BEST_MATCH = "best_match"
    internal const val MODEL_ECMWF_IFS = "ecmwf_ifs"
    internal const val MODEL_ECMWF_AIFS = "ecmwf_aifs025_single"
    internal const val MODEL_UKMO = "ukmo_seamless"
    internal const val MODEL_ICON = "icon_seamless"
    internal const val MODEL_GFS = "gfs_seamless"
    internal const val MODEL_METEOFRANCE = "meteofrance_seamless"
    internal const val MODEL_GEM = "gem_seamless"
    internal const val MODEL_JMA = "jma_seamless"
    internal const val MODEL_METNO = "metno_seamless"
    internal const val MODEL_BOM = "bom_access_global"
    internal const val MODEL_KNMI = "knmi_seamless"
    internal const val MODEL_ITALIA_METEO = "italia_meteo_arpae_icon_2i"

    internal val ALL_OPEN_METEO_MODELS = listOf(
        MODEL_BEST_MATCH,
        MODEL_ECMWF_IFS,
        MODEL_ECMWF_AIFS,
        MODEL_UKMO,
        MODEL_ICON,
        MODEL_GFS,
        MODEL_METEOFRANCE,
        MODEL_GEM,
        MODEL_JMA,
        MODEL_METNO,
        MODEL_BOM,
        MODEL_KNMI,
        MODEL_ITALIA_METEO
    )

    private val GLOBAL_BASE_MODELS = listOf(
        MODEL_ECMWF_IFS,
        MODEL_UKMO,
        MODEL_ICON,
        MODEL_GFS,
        MODEL_ECMWF_AIFS,
        MODEL_METEOFRANCE,
        MODEL_GEM,
        MODEL_JMA,
        MODEL_METNO,
        MODEL_BOM,
        MODEL_KNMI,
        MODEL_ITALIA_METEO
    )

    private val REGIONAL_SEAMLESS_BASE_MODELS = setOf(
        MODEL_UKMO,
        MODEL_ICON,
        MODEL_GFS,
        MODEL_METEOFRANCE,
        MODEL_GEM,
        MODEL_JMA,
        MODEL_METNO,
        MODEL_BOM,
        MODEL_KNMI,
        MODEL_ITALIA_METEO
    )

    internal data class MultiModelHourSlot(
        val tempsByModel: Map<String, Double>,
        val precipByModel: Map<String, Double>,
        val popByModel: Map<String, Int>,
        val windSpeedByModel: Map<String, Double> = emptyMap(),
        val windGustsByModel: Map<String, Double> = emptyMap(),
        val cloudCoverByModel: Map<String, Int> = emptyMap()
    )

    internal data class MultiModelConsensusData(
        val hourlyByTime: Map<String, MultiModelHourSlot>,
        val activeModels: List<String>,
        val hasDistinctRegionalModel: Boolean,
        val promotedRegionalModelId: String? = null,
        val coastalDampedModels: Set<String> = emptySet()
    )

    internal data class AirQualitySummary(
        val value: Int,
        val category: String,
        val scaleLabel: String,
        val pm25: Double,
        val dominantPollutantLabel: String,
        val isAvailable: Boolean
    )

    internal fun parseMultiModelConsensus(raw: JsonObject?): MultiModelConsensusData? {
        val hourly = raw?.getAsJsonObject("hourly") ?: return null
        val times = hourly.getAsJsonArray("time")?.mapNotNull {
            if (it.isJsonNull) null else it.asString
        } ?: return null
        if (times.isEmpty()) return null

        val tempArrays = HashMap<String, List<Double?>>()
        val precipArrays = HashMap<String, List<Double?>>()
        val popArrays = HashMap<String, List<Int?>>()
        val windArrays = HashMap<String, List<Double?>>()
        val gustArrays = HashMap<String, List<Double?>>()
        val cloudArrays = HashMap<String, List<Int?>>()

        for (model in ALL_OPEN_METEO_MODELS) {
            extractDoubleList(hourly, "temperature_2m_$model")?.let { tempArrays[model] = it }
            extractDoubleList(hourly, "precipitation_$model")?.let { precipArrays[model] = it }
            extractIntList(hourly, "precipitation_probability_$model")?.let { popArrays[model] = it }
            extractDoubleList(hourly, "wind_speed_10m_$model")?.let { windArrays[model] = it }
            extractDoubleList(hourly, "wind_gusts_10m_$model")?.let { gustArrays[model] = it }
            extractIntList(hourly, "cloud_cover_$model")?.let { cloudArrays[model] = it }
        }

        if (tempArrays.isEmpty() && precipArrays.isEmpty()) return null

        // Deduplicate best_match whenever it aliases one of the explicit global/seamless models
        // (e.g., in South Africa best_match == ecmwf_ifs; in US best_match == gfs_seamless (HRRR 3km);
        // in Germany best_match == icon_seamless (ICON-D2 2km); in UK best_match == ukmo_seamless (UKV 2km)).
        // When best_match aliases a regional high-res seamless model, promote that model's weight <=48h so
        // HRRR / ICON-D2 / UKV retain top regional skill weight without double-counting!
        val bestTemps = tempArrays[MODEL_BEST_MATCH]
        val matchedBaseModel = if (bestTemps != null) {
            GLOBAL_BASE_MODELS.firstOrNull { globalModel ->
                val otherTemps = tempArrays[globalModel] ?: return@firstOrNull false
                seriesMatches(bestTemps, otherTemps)
            }
        } else {
            null
        }
        val bestMatchIsDuplicate = matchedBaseModel != null
        val promotedRegionalModelId = matchedBaseModel?.takeIf { it in REGIONAL_SEAMLESS_BASE_MODELS }
        val activeModels = ALL_OPEN_METEO_MODELS.filter { model ->
            if (model == MODEL_BEST_MATCH && bestMatchIsDuplicate) {
                false
            } else {
                tempArrays[model]?.any { it != null } == true ||
                    precipArrays[model]?.any { it != null } == true
            }
        }
        if (activeModels.isEmpty()) return null

        val coastalDampedModels = detectCoastalDampedModels(activeModels, tempArrays, times.size)

        val hourlyByTime = LinkedHashMap<String, MultiModelHourSlot>(times.size)
        for (i in times.indices) {
            val tKey = times[i]
            // Preserve the first occurrence on DST fall-back duplicate clock hours
            if (hourlyByTime.containsKey(tKey)) continue

            val temps = LinkedHashMap<String, Double>(activeModels.size)
            val precips = LinkedHashMap<String, Double>(activeModels.size)
            val pops = LinkedHashMap<String, Int>(activeModels.size)
            val winds = LinkedHashMap<String, Double>(activeModels.size)
            val gusts = LinkedHashMap<String, Double>(activeModels.size)
            val clouds = LinkedHashMap<String, Int>(activeModels.size)

            for (model in activeModels) {
                tempArrays[model]?.getOrNull(i)?.let { temps[model] = it }
                precipArrays[model]?.getOrNull(i)?.let { precips[model] = it }
                popArrays[model]?.getOrNull(i)?.let { pops[model] = it }
                windArrays[model]?.getOrNull(i)?.let { winds[model] = it }
                gustArrays[model]?.getOrNull(i)?.let { gusts[model] = it }
                cloudArrays[model]?.getOrNull(i)?.let { clouds[model] = it }
            }
            hourlyByTime[tKey] = MultiModelHourSlot(
                tempsByModel = temps,
                precipByModel = precips,
                popByModel = pops,
                windSpeedByModel = winds,
                windGustsByModel = gusts,
                cloudCoverByModel = clouds
            )
        }

        return MultiModelConsensusData(
            hourlyByTime = hourlyByTime,
            activeModels = activeModels,
            hasDistinctRegionalModel = activeModels.contains(MODEL_BEST_MATCH),
            promotedRegionalModelId = promotedRegionalModelId,
            coastalDampedModels = coastalDampedModels
        )
    }

    internal fun modelWeight(
        modelId: String,
        leadHours: Int,
        promotedRegionalModelId: String? = null,
        coastalDampedModels: Set<String> = emptySet(),
        adaptiveAdjustments: AdaptiveModelAdjustments? = null
    ): Double {
        val baseWeight = baseModelWeight(modelId, leadHours)
        val effective = if (leadHours <= 48 && promotedRegionalModelId != null && modelId == promotedRegionalModelId) {
            maxOf(baseWeight, baseModelWeight(MODEL_BEST_MATCH, leadHours))
        } else {
            baseWeight
        }
        val coastalAdjusted = if (modelId in coastalDampedModels) effective * 0.5 else effective
        val multiplier = adaptiveAdjustments?.weightMultipliers?.get(modelId) ?: 1.0
        return coastalAdjusted * multiplier
    }

    private fun baseModelWeight(modelId: String, leadHours: Int): Double {
        val isExplicitRegional = modelId == MODEL_METEOFRANCE ||
            modelId == MODEL_GEM ||
            modelId == MODEL_JMA ||
            modelId == MODEL_METNO ||
            modelId == MODEL_BOM ||
            modelId == MODEL_KNMI ||
            modelId == MODEL_ITALIA_METEO
        return when {
            leadHours <= 0 -> when {
                modelId == MODEL_BEST_MATCH -> 0.28
                isExplicitRegional -> 0.26
                modelId == MODEL_ECMWF_IFS -> 0.24
                modelId == MODEL_UKMO -> 0.20
                modelId == MODEL_ECMWF_AIFS -> 0.14
                modelId == MODEL_ICON -> 0.10
                modelId == MODEL_GFS -> 0.04
                else -> 0.15
            }
            leadHours <= 24 -> when {
                modelId == MODEL_BEST_MATCH -> 0.24
                isExplicitRegional -> 0.24
                modelId == MODEL_ECMWF_IFS -> 0.20
                modelId == MODEL_UKMO -> 0.16
                modelId == MODEL_ECMWF_AIFS -> 0.14
                modelId == MODEL_ICON -> 0.11
                modelId == MODEL_GFS -> 0.07
                else -> 0.12
            }
            leadHours <= 48 -> when {
                modelId == MODEL_ECMWF_IFS -> 0.24
                modelId == MODEL_ECMWF_AIFS -> 0.20
                modelId == MODEL_BEST_MATCH -> 0.16
                isExplicitRegional -> 0.16
                modelId == MODEL_UKMO -> 0.15
                modelId == MODEL_ICON -> 0.11
                modelId == MODEL_GFS -> 0.07
                else -> 0.12
            }
            else -> when {
                modelId == MODEL_ECMWF_IFS -> 0.30
                modelId == MODEL_ECMWF_AIFS -> 0.26
                modelId == MODEL_UKMO -> 0.15
                modelId == MODEL_ICON -> 0.11
                modelId == MODEL_BEST_MATCH -> 0.11
                isExplicitRegional -> 0.09
                modelId == MODEL_GFS -> 0.07
                else -> 0.10
            }
        }
    }

    internal fun googleWeight(leadHours: Int): Double = when {
        // Current conditions: Google incorporates live weather stations + rapid nowcasting
        leadHours <= 0 -> 0.78
        leadHours <= 6 -> 0.45
        leadHours <= 24 -> 0.34
        leadHours <= 48 -> 0.25
        else -> 0.22
    }

    /**
     * Symmetric two-stage hierarchical consensus temperature:
     * 1) Normalize active Open-Meteo model weights to sum to 1.0 (with >3.5°C outlier dampening).
     * 2) Blend Google at its exact [googleWeight] vs (1 - googleWeight) NWP consensus across ALL lead times,
     *    dampening Google by 50% if Google itself is a >3.5°C outlier vs >= 3 models.
     */
    internal fun blendConsensusTemperature(
        googleTemp: Double?,
        modelTemps: Map<String, Double>,
        leadHours: Int,
        promotedRegionalModelId: String? = null,
        coastalDampedModels: Set<String> = emptySet(),
        adaptiveAdjustments: AdaptiveModelAdjustments? = null
    ): Double? {
        val biasMap = adaptiveAdjustments?.tempBiasC
        val omConsensus = if (modelTemps.isNotEmpty()) {
            weightedAverageWithOutlierGuard(
                modelTemps.entries.map { (id, v) ->
                    val adjusted = v + (biasMap?.get(id) ?: 0.0)
                    adjusted to modelWeight(
                        modelId = id,
                        leadHours = leadHours,
                        promotedRegionalModelId = promotedRegionalModelId,
                        coastalDampedModels = coastalDampedModels,
                        adaptiveAdjustments = adaptiveAdjustments
                    )
                }
            )
        } else {
            null
        }
        if (googleTemp == null) return omConsensus
        if (omConsensus == null) return googleTemp

        var gW = googleWeight(leadHours)
        if (modelTemps.size >= 3) {
            val allSorted = (modelTemps.values + googleTemp).sorted()
            val median = percentile(allSorted, 0.5)
            if (abs(googleTemp - median) > 3.5) {
                gW *= 0.5
            }
        }
        return googleTemp * gW + omConsensus * (1.0 - gW)
    }

    /**
     * Symmetric two-stage calibrated precipitation probability blending.
     */
    internal fun blendConsensusRainProbability(
        googlePop: Int?,
        modelPops: Map<String, Int>,
        leadHours: Int,
        promotedRegionalModelId: String? = null
    ): Int? {
        val omPop = if (modelPops.isNotEmpty()) {
            val entries = modelPops.entries.map { (id, pop) ->
                pop.coerceIn(0, 100).toDouble() to modelWeight(id, leadHours, promotedRegionalModelId)
            }
            val totalW = entries.sumOf { it.second }
            if (totalW > 0.0) entries.sumOf { it.first * it.second } / totalW else null
        } else {
            null
        }
        val gPop = googlePop?.coerceIn(0, 100)?.toDouble()
        val blended = when {
            gPop != null && omPop != null -> {
                val gW = googleWeight(leadHours)
                gPop * gW + omPop * (1.0 - gW)
            }
            gPop != null -> gPop
            omPop != null -> omPop
            else -> return null
        }
        return blended.roundToInt().coerceIn(0, 100)
    }

    /**
     * Symmetric two-stage rainfall accumulation blending with dry-majority noise floor.
     */
    internal fun blendConsensusPrecipMm(
        googlePrecipMm: Double?,
        modelPrecipsMm: Map<String, Double>,
        leadHours: Int,
        promotedRegionalModelId: String? = null
    ): Double? {
        val omPrecip = if (modelPrecipsMm.isNotEmpty()) {
            val entries = modelPrecipsMm.entries.map { (id, mm) ->
                mm.coerceAtLeast(0.0) to modelWeight(id, leadHours, promotedRegionalModelId)
            }
            val totalW = entries.sumOf { it.second }
            if (totalW > 0.0) entries.sumOf { it.first * it.second } / totalW else null
        } else {
            null
        }
        val gPrecip = googlePrecipMm?.coerceAtLeast(0.0)
        val weightedMean = when {
            gPrecip != null && omPrecip != null -> {
                val gW = googleWeight(leadHours)
                gPrecip * gW + omPrecip * (1.0 - gW)
            }
            gPrecip != null -> gPrecip
            omPrecip != null -> omPrecip
            else -> return null
        }

        // Dry-consensus guard: if >= 3 sources exist, majority are dry (<= 0.05 mm), and weighted mean < 0.1 mm -> 0.0
        val totalSources = modelPrecipsMm.size + (if (gPrecip != null) 1 else 0)
        if (totalSources >= 3) {
            val dryCount = modelPrecipsMm.values.count { it <= 0.05 } + (if (gPrecip != null && gPrecip <= 0.05) 1 else 0)
            if (dryCount * 2 > totalSources && weightedMean < 0.1) {
                return 0.0
            }
        }
        return roundOneDecimal(weightedMean)
    }

    internal fun blendConsensusWindSpeed(
        googleWindKmH: Double?,
        modelWindsKmH: Map<String, Double>,
        leadHours: Int,
        promotedRegionalModelId: String? = null
    ): Double? {
        val omWind = if (modelWindsKmH.isNotEmpty()) {
            val entries = modelWindsKmH.entries.map { (id, v) ->
                v.coerceAtLeast(0.0) to modelWeight(id, leadHours, promotedRegionalModelId)
            }
            val totalW = entries.sumOf { it.second }
            if (totalW > 0.0) entries.sumOf { it.first * it.second } / totalW else null
        } else {
            null
        }
        val gWind = googleWindKmH?.coerceAtLeast(0.0)
        return when {
            gWind != null && omWind != null -> {
                val gW = googleWeight(leadHours)
                gWind * gW + omWind * (1.0 - gW)
            }
            gWind != null -> gWind
            else -> omWind
        }
    }

    internal fun blendConsensusCloudCover(
        googleCloud: Int?,
        modelClouds: Map<String, Int>,
        leadHours: Int,
        promotedRegionalModelId: String? = null
    ): Int? {
        val omCloud = if (modelClouds.isNotEmpty()) {
            val entries = modelClouds.entries.map { (id, v) ->
                v.coerceIn(0, 100).toDouble() to modelWeight(id, leadHours, promotedRegionalModelId)
            }
            val totalW = entries.sumOf { it.second }
            if (totalW > 0.0) entries.sumOf { it.first * it.second } / totalW else null
        } else {
            null
        }
        val gCloud = googleCloud?.coerceIn(0, 100)?.toDouble()
        val blended = when {
            gCloud != null && omCloud != null -> {
                val gW = googleWeight(leadHours)
                gCloud * gW + omCloud * (1.0 - gW)
            }
            gCloud != null -> gCloud
            else -> omCloud
        } ?: return null
        return blended.roundToInt().coerceIn(0, 100)
    }

    /**
     * Converts hourly precipitation probabilities into a correlated 12-hour Period-PoP
     * so 1-hour Open-Meteo probabilities compare apples-to-apples with Google's 12h period PoP.
     */
    internal fun aggregateHourlyPopToPeriodPop(hourlyPops: List<Int>, alpha: Double = 0.40): Int {
        if (hourlyPops.isEmpty()) return 0
        val maxPop = hourlyPops.max().coerceIn(0, 100)
        val dryProb = hourlyPops.fold(1.0) { acc, p ->
            acc * (1.0 - p.coerceIn(0, 100) / 100.0).pow(alpha)
        }
        return ((1.0 - dryProb) * 100.0).roundToInt().coerceIn(maxPop, 100)
    }

    /**
     * Computes instantaneous per-model observation residuals (obs - model, clamped to ±4°C)
     * unless a frontal jump in pressure (>= 3 hPa / 3h) or wind direction (>= 60°) is active.
     */
    internal fun computeModelObservationResiduals(
        observedTempC: Double?,
        modelCurrentTemps: Map<String, Double>,
        pressureJump3hHpa: Double? = null,
        windShiftDeg: Int? = null
    ): Map<String, Double> {
        if (observedTempC == null || modelCurrentTemps.isEmpty()) return emptyMap()
        if (pressureJump3hHpa != null && abs(pressureJump3hHpa) >= 3.0) return emptyMap()
        if (windShiftDeg != null && abs(windShiftDeg) >= 60) return emptyMap()
        return modelCurrentTemps.mapValues { (_, modelTemp) ->
            (observedTempC - modelTemp).coerceIn(-4.0, 4.0)
        }
    }

    /**
     * Applies an exponentially decaying microclimate/UHI bias anchor over forecast hours 1..12.
     */
    internal fun applyDecayingResidualAnchor(
        modelTemps: Map<String, Double>,
        residuals: Map<String, Double>,
        leadHours: Int,
        tauHours: Double = 5.0
    ): Map<String, Double> {
        if (leadHours !in 1..12 || residuals.isEmpty() || modelTemps.isEmpty()) return modelTemps
        val decay = exp(-leadHours.toDouble() / tauHours)
        return modelTemps.mapValues { (modelId, temp) ->
            val bias = residuals[modelId] ?: 0.0
            temp + bias * decay
        }
    }

    /**
     * Stability-aware lapse-rate temperature adjustment when user orthometric MSL altitude
     * differs from the NWP model's DEM elevation by >= 80 meters.
     */
    internal fun computeElevationTempAdjustmentC(
        userMslMeters: Double?,
        modelDemMeters: Double?,
        relativeHumidityPercent: Int? = null,
        precipitationMm: Double = 0.0,
        windSpeedKmH: Double? = null,
        isDaytime: Boolean = true,
        cloudCoverPercent: Int? = null
    ): Double {
        if (userMslMeters == null || modelDemMeters == null) return 0.0
        if (!userMslMeters.isFinite() || !modelDemMeters.isFinite()) return 0.0
        val deltaMeters = userMslMeters - modelDemMeters
        if (abs(deltaMeters) < 80.0) return 0.0
        val lapseRatePerKm = when {
            (relativeHumidityPercent ?: 0) >= 85 || precipitationMm >= 0.2 -> 5.0
            !isDaytime && (windSpeedKmH ?: 0.0) < 10.0 && (cloudCoverPercent ?: 50) < 40 -> 2.0
            else -> 6.5
        }
        return (-(deltaMeters / 1000.0) * lapseRatePerKm).coerceIn(-12.0, 12.0)
    }

    /**
     * True statistical dispersion across all participating models.
     * Reports genuine ±half-spread (never doubled), P10/P90 percentiles, and never fabricates
     * fake multi-model spread when only a single source is available.
     */
    internal fun computeMultiModelDispersion(
        centerTemp: Int,
        tempSamples: List<Double>,
        highTempSamples: List<Double> = emptyList(),
        popSamples: List<Int> = emptyList(),
        dayIndex: Int = 0
    ): EnsembleDispersion {
        val validTemps = tempSamples.sorted()
        val hasMultiModel = validTemps.size >= 2

        if (!hasMultiModel) {
            val singleConf = (75 - dayIndex * 2).coerceIn(55, 76)
            return EnsembleDispersion(
                modelSpreadDegrees = 0.0,
                p10Temp = centerTemp,
                p90Temp = centerTemp,
                confidencePercent = singleConf,
                confidenceTier = "Single Source",
                modelAgreementSummary = "Single source feed (no cross-model verification)"
            )
        }

        val fullSpread = validTemps.last() - validTemps.first()
        val halfSpread = fullSpread / 2.0
        val highHalfSpread = if (highTempSamples.size >= 2) {
            (highTempSamples.max() - highTempSamples.min()) / 2.0
        } else {
            halfSpread
        }
        val effectiveHalfSpread = maxOf(halfSpread, highHalfSpread * 0.6)
        val popSpread = if (popSamples.size >= 2) {
            popSamples.max() - popSamples.min()
        } else {
            0
        }

        val p10 = if (validTemps.size >= 3) {
            percentile(validTemps, 0.10).roundToInt()
        } else {
            floor(centerTemp - halfSpread.coerceAtLeast(0.5)).roundToInt()
        }
        val p90 = if (validTemps.size >= 3) {
            percentile(validTemps, 0.90).roundToInt()
        } else {
            ceil(centerTemp + halfSpread.coerceAtLeast(0.5)).roundToInt()
        }

        // Standard deviation gives a cleaner signal when 5–6 models are active
        val mean = validTemps.average()
        val stdDev = sqrt(validTemps.map { (it - mean) * (it - mean) }.average())
        val spreadMetric = if (validTemps.size >= 4) {
            (stdDev * 1.4 + effectiveHalfSpread * 0.6)
        } else {
            fullSpread
        }

        val leadPenalty = dayIndex * 1.1
        val confidenceVal = (98.0 - (spreadMetric * 6.5) - (popSpread * 0.28) - leadPenalty)
            .roundToInt()
            .coerceIn(52, 98)

        val tier = when {
            confidenceVal >= 88 -> "High Agreement"
            confidenceVal >= 72 -> "Moderate Spread"
            else -> "High Uncertainty"
        }

        val roundedHalf = roundOneDecimal(halfSpread)
        val modelWord = "${validTemps.size}-model"
        val summary = when {
            halfSpread <= 0.6 && popSpread <= 12 -> "High $modelWord consensus (±${roundedHalf}°C)"
            halfSpread <= 1.4 -> "Moderate $modelWord variance (±${roundedHalf}°C)"
            else -> "Model divergence (±${roundedHalf}°C across ${validTemps.size} models)"
        }

        return EnsembleDispersion(
            modelSpreadDegrees = roundedHalf,
            p10Temp = minOf(p10, p90),
            p90Temp = maxOf(p10, p90),
            confidencePercent = confidenceVal,
            confidenceTier = tier,
            modelAgreementSummary = summary
        )
    }

    /**
     * Exact Alduchov-Eskridge (1996) Magnus formula for dew point (°C).
     * Accurate to < 0.4°C across 1%–100% RH (eliminates 5–15°C dry-air errors).
     */
    internal fun computeDewPoint(tempC: Double, relativeHumidityPercent: Int): Int {
        val rh = relativeHumidityPercent.coerceIn(1, 100).toDouble()
        val a = 17.625
        val b = 243.04
        val alpha = ln(rh / 100.0) + (a * tempC) / (b + tempC)
        val dewPoint = (b * alpha) / (a - alpha)
        return dewPoint.coerceAtMost(tempC).roundToInt()
    }

    /**
     * Physical feels-like calculation & upstream sanity guard.
     * Catches anomalies like Google Weather returning Heat Index 24.4°C at 19.9°C air temp.
     */
    internal fun computeSanitizedFeelsLike(
        actualTempC: Double,
        googleFeelsC: Double?,
        omFeelsC: Double?,
        humidityPercent: Int,
        windKmH: Double,
        isDaytime: Boolean
    ): Int {
        val physicalRef = computePhysicalFeelsLike(actualTempC, humidityPercent, windKmH)

        fun isPlausible(candidate: Double?): Boolean {
            if (candidate == null) return false
            val delta = candidate - actualTempC
            // Without extreme heat (>= 26°C), air cannot feel > 2.2°C warmer at night or > 3.0°C in sun
            val maxWarmBonus = when {
                actualTempC >= 26.0 -> 15.0
                actualTempC >= 23.0 && humidityPercent >= 80 -> 3.0
                isDaytime -> 2.2
                else -> 1.5
            }
            // Without cold/high wind, apparent temperature cannot plunge wildly below actual
            val maxCoolDrop = when {
                actualTempC <= 10.0 -> 18.0
                windKmH >= 30.0 -> 5.5
                else -> 3.5
            }
            return delta in -maxCoolDrop..maxWarmBonus
        }

        val validGoogle = googleFeelsC?.takeIf { isPlausible(it) }
        val validOm = omFeelsC?.takeIf { isPlausible(it) }

        val result = when {
            validGoogle != null && validOm != null -> validGoogle * 0.72 + validOm * 0.28
            validGoogle != null -> validGoogle
            validOm != null -> validOm * 0.65 + physicalRef * 0.35
            else -> physicalRef
        }
        return result.roundToInt()
    }

    /** Standard NOAA Heat Index (>= 26.7°C, RH >= 40%) and Environment Canada Wind Chill (<= 10°C, wind >= 4.8 km/h). */
    internal fun computePhysicalFeelsLike(tempC: Double, humidityPercent: Int, windKmH: Double): Double {
        val rh = humidityPercent.coerceIn(0, 100).toDouble()
        if (tempC <= 10.0 && windKmH >= 4.8) {
            val vPow = windKmH.pow(0.16)
            return 13.12 + 0.6215 * tempC - 11.37 * vPow + 0.3965 * tempC * vPow
        }
        if (tempC >= 26.7 && rh >= 40.0) {
            val tF = tempC * 9.0 / 5.0 + 32.0
            val hiF = -42.379 +
                2.04901523 * tF +
                10.14333127 * rh -
                0.22475541 * tF * rh -
                0.00683783 * tF * tF -
                0.05481717 * rh * rh +
                0.00122874 * tF * tF * rh +
                0.00085282 * tF * rh * rh -
                0.00000199 * tF * tF * rh * rh
            return (hiF - 32.0) * 5.0 / 9.0
        }
        return tempC
    }

    /** Converts station surface pressure (hPa) to mean sea-level pressure using hypsometric formula. */
    internal fun convertSurfacePressureToSeaLevel(
        surfacePressureHpa: Double,
        elevationMeters: Double,
        tempC: Double
    ): Int {
        if (abs(elevationMeters) <= 1.0) return surfacePressureHpa.roundToInt()
        val factor = 1.0 - (0.0065 * elevationMeters) / (tempC + 0.0065 * elevationMeters + 273.15)
        if (factor <= 0.1) return surfacePressureHpa.roundToInt()
        return (surfacePressureHpa * factor.pow(-5.257)).roundToInt()
    }

    /**
     * Strictly separates US EPA AQI (0–500, including 2024 breakpoints & Very Unhealthy 201–300)
     * from European AQI (0–100+ 6-step scale) and identifies the true dominant pollutant.
     */
    internal fun resolveAirQuality(current: OpenMeteoAirQualityCurrent?): AirQualitySummary {
        if (current == null || (current.usAqi == null && current.europeanAqi == null)) {
            return AirQualitySummary(
                value = 0,
                category = "Unavailable",
                scaleLabel = "AQI",
                pm25 = 0.0,
                dominantPollutantLabel = "Sensor feed unavailable",
                isAvailable = false
            )
        }

        val useUsScale = current.usAqi != null
        val value = if (useUsScale) current.usAqi!! else current.europeanAqi!!
        val category = if (useUsScale) categorizeUsAqi(value) else categorizeEuropeanAqi(value)
        val scaleLabel = if (useUsScale) "US AQI" else "EU AQI"
        val pm25 = current.pm25?.let { roundOneDecimal(it) } ?: 0.0

        val dominantLabel = resolveDominantPollutantLabel(
            pm25 = current.pm25,
            pm10 = current.pm10,
            ozone = current.ozone,
            no2 = current.nitrogenDioxide
        )

        return AirQualitySummary(
            value = value,
            category = category,
            scaleLabel = scaleLabel,
            pm25 = pm25,
            dominantPollutantLabel = dominantLabel,
            isAvailable = true
        )
    }

    internal fun categorizeUsAqi(usAqi: Int): String = when {
        usAqi <= 50 -> "Good"
        usAqi <= 100 -> "Moderate"
        usAqi <= 150 -> "Sensitive"
        usAqi <= 200 -> "Unhealthy"
        usAqi <= 300 -> "Very Unhealthy"
        else -> "Hazardous"
    }

    internal fun categorizeEuropeanAqi(eaqi: Int): String = when {
        eaqi <= 20 -> "Good"
        eaqi <= 40 -> "Fair"
        eaqi <= 60 -> "Moderate"
        eaqi <= 80 -> "Poor"
        eaqi <= 100 -> "Very Poor"
        else -> "Extremely Poor"
    }

    internal fun isPoorAirQuality(
        aqiValue: Int,
        scaleLabel: String,
        pm25: Double,
        category: String
    ): Boolean {
        val markedUnavailable = category.equals("Unavailable", ignoreCase = true) ||
            category.equals("N/A", ignoreCase = true)
        if (markedUnavailable && aqiValue <= 0 && pm25 <= 0.0) {
            return false
        }
        val poorIndex = if (scaleLabel.contains("EU", ignoreCase = true)) {
            aqiValue > 60
        } else {
            aqiValue > 100
        }
        return poorIndex || pm25 > 35.0
    }

    internal fun resolveDominantPollutantLabel(
        pm25: Double?,
        pm10: Double?,
        ozone: Double?,
        no2: Double?
    ): String {
        // Normalize each pollutant against its 2024 EPA/WHO "Good -> Moderate" threshold
        val candidates = buildList {
            pm25?.takeIf { it > 0.0 }?.let { add(Triple("PM2.5", it, it / 9.0)) }
            ozone?.takeIf { it > 0.0 }?.let { add(Triple("Ozone", it, it / 100.0)) }
            pm10?.takeIf { it > 0.0 }?.let { add(Triple("PM10", it, it / 54.0)) }
            no2?.takeIf { it > 0.0 }?.let { add(Triple("NO₂", it, it / 100.0)) }
        }
        val top = candidates.maxByOrNull { it.third }
        return if (top != null) {
            "${top.first}: ${roundOneDecimal(top.second)} µg/m³"
        } else {
            "Air sensor active"
        }
    }

    /**
     * Native 15-minute high-resolution NWP models on Open-Meteo cover Central Europe (ICON-D2 / AROME)
     * and North America (HRRR). Elsewhere, minutely_15 is temporally interpolated from hourly global grids.
     */
    internal fun hasNative15MinNowcast(latitude: Double, longitude: Double): Boolean {
        if (latitude == 0.0 && longitude == 0.0) return false
        val europe = latitude in 35.0..60.0 && longitude in -11.0..25.0
        val northAmerica = (latitude in 22.0..54.0 && longitude in -135.0..-60.0) ||
            (latitude in 42.0..60.0 && longitude in -140.0..-52.0)
        val japan = latitude in 24.0..46.0 && longitude in 122.0..146.0
        return europe || northAmerica || japan
    }

    private fun detectCoastalDampedModels(
        activeModels: List<String>,
        tempArrays: Map<String, List<Double?>>,
        totalTimes: Int
    ): Set<String> {
        val windowLimit = minOf(24, totalTimes)
        if (windowLimit < 12) return emptySet()
        val dtrByModel = LinkedHashMap<String, Double>()
        for (model in activeModels) {
            val vals = (0 until windowLimit).mapNotNull { idx -> tempArrays[model]?.getOrNull(idx) }
            if (vals.size >= 12) {
                dtrByModel[model] = vals.max() - vals.min()
            }
        }
        if (dtrByModel.size < 3) return emptySet()
        val medianDtr = percentile(dtrByModel.values.sorted(), 0.5)
        if (medianDtr < 4.0) return emptySet()
        return dtrByModel.filterValues { it < 0.45 * medianDtr }.keys
    }

    private fun weightedAverageWithOutlierGuard(entries: List<Pair<Double, Double>>): Double? {
        if (entries.isEmpty()) return null
        if (entries.size == 1) return entries.first().first

        val adjusted = if (entries.size >= 4) {
            val sorted = entries.map { it.first }.sorted()
            val median = percentile(sorted, 0.5)
            entries.map { (v, w) ->
                if (abs(v - median) > 3.5) v to (w * 0.5) else v to w
            }
        } else {
            entries
        }
        val totalWeight = adjusted.sumOf { it.second }.takeIf { it > 0.0 } ?: return null
        return adjusted.sumOf { it.first * it.second } / totalWeight
    }

    private fun percentile(sorted: List<Double>, p: Double): Double {
        if (sorted.isEmpty()) return 0.0
        if (sorted.size == 1) return sorted[0]
        val rank = p.coerceIn(0.0, 1.0) * (sorted.size - 1)
        val lo = floor(rank).toInt()
        val hi = ceil(rank).toInt()
        if (lo == hi) return sorted[lo]
        val frac = rank - lo
        return sorted[lo] + (sorted[hi] - sorted[lo]) * frac
    }

    private fun seriesMatches(a: List<Double?>, b: List<Double?>): Boolean {
        var compared = 0
        val limit = minOf(a.size, b.size, 24)
        for (i in 0 until limit) {
            val va = a[i] ?: continue
            val vb = b[i] ?: continue
            if (abs(va - vb) > 0.05) return false
            compared++
            if (compared >= 12) break
        }
        return compared >= 4
    }

    private fun extractDoubleList(obj: JsonObject, key: String): List<Double?>? {
        val arr: JsonArray = obj.getAsJsonArray(key) ?: return null
        return arr.map { elem ->
            if (elem == null || elem.isJsonNull) null else try { elem.asDouble } catch (_: Exception) { null }
        }
    }

    private fun extractIntList(obj: JsonObject, key: String): List<Int?>? {
        val arr: JsonArray = obj.getAsJsonArray(key) ?: return null
        return arr.map { elem ->
            if (elem == null || elem.isJsonNull) null else try { elem.asDouble.roundToInt() } catch (_: Exception) { null }
        }
    }

    private fun roundOneDecimal(value: Double): Double = (value * 10.0).roundToInt() / 10.0
}
