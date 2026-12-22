package com.google.weatherapp.data.repository

import com.google.weatherapp.BuildConfig
import com.google.weatherapp.data.api.*
import com.google.weatherapp.data.local.AdaptiveModelAdjustments
import com.google.weatherapp.data.local.ForecastVerificationDb
import com.google.weatherapp.data.local.WeatherLocalDataSource
import com.google.weatherapp.data.model.*
import com.google.weatherapp.ui.LocationSearchState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale

class WeatherRepository(
    private val apiService: GoogleWeatherApiService = ApiClient.weatherService,
    private val openMeteoService: OpenMeteoForecastService = ApiClient.openMeteoForecastService,
    private val airQualityService: OpenMeteoAirQualityService = ApiClient.openMeteoAirQualityService,
    private val geocodingService: OpenMeteoGeocodingService = ApiClient.openMeteoGeocodingService,
    private val photonGeocodingService: PhotonGeocodingService = ApiClient.photonGeocodingService,
    private val sawsAlertClient: SawsAlertClient = ApiClient.sawsAlertClient,
    private val globalOfficialAlertClient: GlobalOfficialAlertClient = ApiClient.globalOfficialAlertClient,
    private val eumetsatLiveStormClient: EumetsatLiveStormClient = ApiClient.eumetsatLiveStormClient,
    private val ensembleService: OpenMeteoEnsembleService? = ApiClient.openMeteoEnsembleService,
    private val radarNowcastClient: RadarNowcastClient? = ApiClient.radarNowcastClient,
    private val verificationDb: ForecastVerificationDb? = null,
    private val apiKey: String = BuildConfig.GOOGLE_WEATHER_API_KEY,
    private val localDataSource: WeatherLocalDataSource? = null
) {

    private val searchCache = object : LinkedHashMap<String, Pair<Long, LocationSearchState>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<Long, LocationSearchState>>?): Boolean =
            size > 16
    }

    private suspend fun <T> safeCall(label: String, block: suspend () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        android.util.Log.w(TAG, "$label failed: ${e.message}")
        null
    }

    fun getCachedWeatherData(latitude: Double? = null, longitude: Double? = null): WeatherDashboardData? =
        localDataSource?.getCachedWeather(latitude = latitude, longitude = longitude)

    fun getCachedWeatherForLocation(
        location: SavedLocation?,
        gpsLatitude: Double? = null,
        gpsLongitude: Double? = null
    ): WeatherDashboardData? = localDataSource?.getCachedWeatherForLocation(
        location = location,
        gpsLatitude = gpsLatitude,
        gpsLongitude = gpsLongitude
    )

    fun getAllCachedWeatherEntries(): Map<String, WeatherDashboardData> =
        localDataSource?.getAllCachedWeatherEntries() ?: emptyMap()

    fun getAllOfflineWeatherEntries(nowEpochMs: Long = System.currentTimeMillis()): Map<String, WeatherDashboardData> =
        localDataSource?.getAllOfflineWeatherEntries(nowEpochMs = nowEpochMs) ?: emptyMap()

    fun getOfflineWeatherForLocation(
        location: SavedLocation?,
        gpsLatitude: Double? = null,
        gpsLongitude: Double? = null,
        nowEpochMs: Long = System.currentTimeMillis()
    ): WeatherDashboardData? = localDataSource?.getOfflineWeatherForLocation(
        location = location,
        gpsLatitude = gpsLatitude,
        gpsLongitude = gpsLongitude,
        nowEpochMs = nowEpochMs
    )

    fun getCachedTimestampsByKey(): Map<String, Long> =
        localDataSource?.getCachedTimestampsByKey() ?: emptyMap()

    fun getDashboardSectionOrder(): List<String>? =
        localDataSource?.getDashboardSectionOrder()

    fun saveDashboardSectionOrder(order: List<String>) {
        localDataSource?.saveDashboardSectionOrder(order)
    }

    fun locationCacheKeyFor(
        location: SavedLocation?,
        gpsLatitude: Double? = null,
        gpsLongitude: Double? = null
    ): String? = localDataSource?.locationKeyFor(
        location = location,
        gpsLatitude = gpsLatitude,
        gpsLongitude = gpsLongitude
    )

    fun syncActiveWidgetCache(
        data: WeatherDashboardData,
        targetLocation: SavedLocation?,
        shouldUpdate: () -> Boolean = { true }
    ) {
        localDataSource?.updateActiveCacheSlot(
            data = data,
            targetLocation = targetLocation,
            shouldUpdate = shouldUpdate
        )
    }

    fun getSavedLocations(): List<SavedLocation> = localDataSource?.getSavedLocations() ?: emptyList()

    fun saveLocations(locations: List<SavedLocation>) {
        localDataSource?.saveLocations(locations)
    }

    fun getSelectedCustomLocation(): SavedLocation? = localDataSource?.getSelectedCustomLocation()

    fun setSelectedCustomLocation(location: SavedLocation?) {
        localDataSource?.setSelectedCustomLocation(location)
    }

    suspend fun searchCities(query: String): List<SavedLocation> {
        return when (val state = searchPlaces(query)) {
            is LocationSearchState.Results -> state.locations
            else -> emptyList()
        }
    }

    /**
     * Global hybrid place search combining Open-Meteo Geocoding + OpenStreetMap Photon
     * plus direct latitude/longitude coordinate lookup. Never fabricates results and
     * distinguishes empty matches from network errors.
     */
    suspend fun searchPlaces(
        query: String,
        biasLat: Double? = null,
        biasLon: Double? = null
    ): LocationSearchState = withContext(Dispatchers.IO) {
        val trimmed = query.trim()
        if (trimmed.length < 2) return@withContext LocationSearchState.Idle

        val biasLatKey = biasLat?.let { String.format(Locale.US, "%.1f", it) } ?: "none"
        val biasLonKey = biasLon?.let { String.format(Locale.US, "%.1f", it) } ?: "none"
        val cacheKey = "${trimmed.lowercase(Locale.ROOT)}|$biasLatKey|$biasLonKey"
        val nowMs = System.currentTimeMillis()
        synchronized(searchCache) {
            val cached = searchCache[cacheKey]
            if (cached != null && (nowMs - cached.first) in 0..SEARCH_CACHE_TTL_MS) {
                return@withContext cached.second
            }
        }

        // 1. Direct coordinate search (e.g. "-33.9249, 18.4241" or "35.68° N, 139.65° E")
        LocationSearchEngine.parseCoordinateQuery(trimmed)?.let { (lat, lon) ->
            val reverseProps = safeCall("Photon coordinate reverse") {
                photonGeocodingService.reverseGeocode(latitude = lat, longitude = lon)
                    .features?.firstOrNull()?.properties
            }
            val resolvedName = LocationSearchEngine.formatReverseGeocodeName(reverseProps)
                ?: LocationSearchEngine.formatCoordinates(lat, lon)
            val admin = listOfNotNull(
                reverseProps?.state?.trim()?.takeIf { it.isNotBlank() && !it.equals(resolvedName, ignoreCase = true) }
            ).firstOrNull().orEmpty()
            val country = reverseProps?.country?.trim().orEmpty()
            return@withContext LocationSearchState.Results(
                listOf(
                    SavedLocation(
                        name = resolvedName,
                        adminArea = admin,
                        country = country,
                        latitude = lat,
                        longitude = lon,
                        isCurrentGps = false,
                        countryCode = reverseProps?.countryCode?.trim()?.uppercase()
                    )
                )
            )
        }

        // 2. Parallel Open-Meteo + OpenStreetMap Photon global search with per-provider timeout
        coroutineScope {
            val omDeferred = async {
                try {
                    withTimeoutOrNull(2500L) {
                        val res = geocodingService.searchLocations(query = trimmed, count = 10)
                        true to res.results.orEmpty()
                    } ?: (false to emptyList())
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    android.util.Log.w(TAG, "Open-Meteo geocoding failed: ${e.message}")
                    false to emptyList()
                }
            }
            val photonDeferred = async {
                try {
                    withTimeoutOrNull(2500L) {
                        val res = photonGeocodingService.searchLocations(
                            query = trimmed,
                            limit = 10,
                            latitude = biasLat,
                            longitude = biasLon
                        )
                        true to res.features.orEmpty()
                    } ?: (false to emptyList())
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    android.util.Log.w(TAG, "Photon geocoding failed: ${e.message}")
                    false to emptyList()
                }
            }

            val (omSucceeded, omResults) = omDeferred.await()
            val (photonSucceeded, photonFeatures) = photonDeferred.await()

            if (!omSucceeded && !photonSucceeded) {
                return@coroutineScope LocationSearchState.Error("Check your internet connection and try again.")
            }

            val merged = LocationSearchEngine.mergeAndRankSearchResults(
                query = trimmed,
                omResults = omResults,
                photonFeatures = photonFeatures
            )
            val resultState = if (merged.isEmpty()) {
                LocationSearchState.Empty(trimmed)
            } else {
                LocationSearchState.Results(merged)
            }
            synchronized(searchCache) {
                searchCache[cacheKey] = System.currentTimeMillis() to resultState
            }
            resultState
        }
    }

    internal fun resolveBestRegionalModels(latitude: Double, longitude: Double): String {
        return when {
            latitude in 50.5..53.8 && longitude in 3.0..7.5 -> WeatherConsensus.MODEL_KNMI
            latitude in 41.0..51.5 && longitude in -5.5..9.5 -> WeatherConsensus.MODEL_METEOFRANCE
            latitude in 36.0..47.2 && longitude in 6.5..18.8 -> WeatherConsensus.MODEL_ITALIA_METEO
            latitude in 55.0..71.5 && longitude in 4.0..31.5 -> WeatherConsensus.MODEL_METNO
            latitude in 49.5..61.0 && longitude in -11.0..2.0 -> WeatherConsensus.MODEL_UKMO
            latitude in 45.5..55.5 && longitude in 5.5..16.5 -> WeatherConsensus.MODEL_ICON
            latitude in 42.0..72.0 && longitude in -141.0..-52.0 -> WeatherConsensus.MODEL_GEM
            latitude in 24.0..50.0 && longitude in -125.0..-66.5 -> WeatherConsensus.MODEL_GFS
            latitude in 24.0..46.0 && longitude in 122.0..146.0 -> WeatherConsensus.MODEL_JMA
            latitude in -44.0..-10.0 && longitude in 112.0..154.0 -> WeatherConsensus.MODEL_BOM
            else -> WeatherConsensus.MODEL_BEST_MATCH
        }
    }

    internal fun resolveConsensusModels(latitude: Double, longitude: Double): String {
        val core = listOf(
            WeatherConsensus.MODEL_ECMWF_IFS,
            WeatherConsensus.MODEL_ECMWF_AIFS,
            WeatherConsensus.MODEL_UKMO,
            WeatherConsensus.MODEL_ICON,
            WeatherConsensus.MODEL_GFS
        )
        val regional = resolveBestRegionalModels(latitude, longitude)
        val combined = if (regional in core) core else listOf(regional) + core
        return combined.joinToString(",")
    }

    suspend fun getWeatherData(
        latitude: Double,
        longitude: Double,
        resolvedLocationName: String? = null,
        altitude: Double? = null,
        fallbackTimezone: String? = null,
        targetLocation: SavedLocation? = localDataSource?.getSelectedCustomLocation(),
        updateActiveCacheSlot: Boolean = true,
        shouldUpdateActiveCacheSlot: () -> Boolean = { updateActiveCacheSlot },
        includeSecondaryFeeds: Boolean = true
    ): WeatherDashboardData = withContext(Dispatchers.IO) {
        try {
            coroutineScope {
                val hasGoogleKey = apiKey.isNotBlank()
                val googleCurrentDeferred = async {
                    if (!hasGoogleKey) return@async null
                    safeCall("Google currentConditions") {
                        apiService.getCurrentConditions(apiKey = apiKey, latitude = latitude, longitude = longitude)
                    }
                }
                val googleHourlyDeferred = async {
                    if (!hasGoogleKey) return@async null
                    safeCall("Google hourly") {
                        apiService.getHourlyForecast(
                            apiKey = apiKey,
                            latitude = latitude,
                            longitude = longitude,
                            hours = 48,
                            pageSize = 48
                        )
                    }
                }
                val googleDailyDeferred = async {
                    if (!hasGoogleKey) return@async null
                    safeCall("Google daily") {
                        apiService.getDailyForecast(
                            apiKey = apiKey,
                            latitude = latitude,
                            longitude = longitude,
                            days = 10,
                            pageSize = 10
                        )
                    }
                }
                val googleAlertsDeferred = async {
                    if (!hasGoogleKey) return@async null
                    safeCall("Google publicAlerts") {
                        apiService.getPublicAlerts(
                            apiKey = apiKey,
                            latitude = latitude,
                            longitude = longitude
                        )
                    }
                }
                val sawsAlertsDeferred = async {
                    if (!includeSecondaryFeeds) return@async emptyList()
                    withTimeoutOrNull(7000L) {
                        safeCall("SAWS CAP alerts") {
                            sawsAlertClient.fetchAlertsForLocation(
                                latitude = latitude,
                                longitude = longitude
                            )
                        }
                    } ?: emptyList()
                }
                val useNativeMinutely = WeatherConsensus.hasNative15MinNowcast(latitude, longitude)
                val openMeteoDeferred = async {
                    // Never pass raw phone GPS altitude (WGS84 / noisy / often 0.0 on network fixes):
                    // let Open-Meteo use its built-in 90m Copernicus terrain DEM to match Google Weather.
                    safeCall("Open-Meteo primary") {
                        openMeteoService.getForecast(
                            latitude = latitude,
                            longitude = longitude,
                            minutely15 = if (useNativeMinutely) "precipitation,precipitation_probability,weather_code" else null,
                            forecastMinutely15 = if (useNativeMinutely) 16 else null,
                            elevation = null,
                            models = WeatherConsensus.MODEL_BEST_MATCH
                        )
                    } ?: safeCall("Open-Meteo default") {
                        openMeteoService.getForecast(
                            latitude = latitude,
                            longitude = longitude,
                            minutely15 = if (useNativeMinutely) "precipitation,precipitation_probability,weather_code" else null,
                            forecastMinutely15 = if (useNativeMinutely) 16 else null,
                            elevation = null
                        )
                    }
                }
                val consensusModels = resolveConsensusModels(latitude, longitude)
                val consensusDeferred = async {
                    safeCall("Open-Meteo multi-model consensus") {
                        WeatherConsensus.parseMultiModelConsensus(
                            openMeteoService.getMultiModelConsensus(
                                latitude = latitude,
                                longitude = longitude,
                                models = consensusModels
                            )
                        )
                    }
                }
                val airQualityDeferred = async {
                    safeCall("Open-Meteo air quality") {
                        airQualityService.getAirQuality(latitude = latitude, longitude = longitude)
                    }
                }
                val preliminaryZone = WeatherMapper.parseZoneIdOrNull(fallbackTimezone)
                val globalOfficialAlertsDeferred = async {
                    if (!includeSecondaryFeeds) return@async emptyList()
                    withTimeoutOrNull(4500L) {
                        safeCall("Global official alerts") {
                            globalOfficialAlertClient.fetchAlertsForLocation(
                                latitude = latitude,
                                longitude = longitude,
                                zoneId = preliminaryZone
                            )
                        }
                    } ?: emptyList()
                }
                val liveSatelliteDeferred = async {
                    if (!includeSecondaryFeeds) return@async null
                    withTimeoutOrNull(2200L) {
                        safeCall("EUMETSAT live satellite storm check") {
                            eumetsatLiveStormClient.fetchLiveObservation(
                                latitude = latitude,
                                longitude = longitude
                            )
                        }
                    }
                }
                val ensembleDeferred = async {
                    if (!includeSecondaryFeeds || ensembleService == null) return@async null
                    withTimeoutOrNull(3500L) {
                        safeCall("Open-Meteo probabilistic ensemble") {
                            OpenMeteoEnsembleParser.parse(
                                ensembleService.getEnsembleForecast(
                                    latitude = latitude,
                                    longitude = longitude
                                )
                            )
                        }
                    }
                }
                val radarNowcastDeferred = async {
                    if (!includeSecondaryFeeds || radarNowcastClient == null) return@async null
                    withTimeoutOrNull(2500L) {
                        safeCall("Radar upwind nowcast") {
                            radarNowcastClient.fetchRadarNowcast(
                                latitude = latitude,
                                longitude = longitude
                            )
                        }
                    }
                }

                val gCurrent = googleCurrentDeferred.await()
                val gHourly = googleHourlyDeferred.await()
                val gDaily = googleDailyDeferred.await()
                val gAlerts = googleAlertsDeferred.await()
                val sawsAlerts = sawsAlertsDeferred.await()
                val globalOfficialAlerts = globalOfficialAlertsDeferred.await()
                val omForecast = openMeteoDeferred.await()
                val omConsensus = consensusDeferred.await()
                val omAqi = airQualityDeferred.await()
                val liveSatellite = liveSatelliteDeferred.await()
                val probabilisticEnsemble = ensembleDeferred.await()
                val radarNowcast = radarNowcastDeferred.await()

                val adaptiveAdjustments: AdaptiveModelAdjustments? = if (verificationDb != null) {
                    val nowEpochMs = System.currentTimeMillis()
                    val obsTemp = gCurrent?.temperature?.degrees ?: omForecast?.current?.temperature2m
                    val obsRaining = (gCurrent?.precipitation?.qpf?.quantity ?: 0.0) >= 0.1 ||
                        (omForecast?.current?.precipitation ?: 0.0) >= 0.1
                    if (obsTemp != null) {
                        verificationDb.gradeWithObservation(
                            latitude = latitude,
                            longitude = longitude,
                            observedTempC = obsTemp,
                            observedRaining = obsRaining,
                            nowEpochMs = nowEpochMs
                        )
                    }
                    verificationDb.logConsensusSnapshots(
                        latitude = latitude,
                        longitude = longitude,
                        consensus = omConsensus,
                        nowEpochMs = nowEpochMs
                    )
                    verificationDb.getAdaptiveAdjustments(
                        latitude = latitude,
                        longitude = longitude,
                        leadHours = 24
                    )
                } else {
                    null
                }

                val hasUsableGoogle = gCurrent?.temperature?.degrees != null &&
                    !gDaily?.forecastDays.isNullOrEmpty()
                val hasUsableOpenMeteo = omForecast != null &&
                    (omForecast.current?.temperature2m != null || omForecast.hourly?.temperature2m?.any { it != null } == true)

                val result = when {
                    hasUsableGoogle -> WeatherMapper.mapEnsembleDashboardData(
                        current = gCurrent!!,
                        hourly = gHourly ?: HourlyForecastResponse(emptyList()),
                        daily = gDaily!!,
                        omForecast = omForecast,
                        omAqi = omAqi,
                        resolvedLocationName = resolvedLocationName,
                        latitude = latitude,
                        longitude = longitude,
                        omConsensus = omConsensus,
                        googleAlerts = gAlerts,
                        sawsAlerts = sawsAlerts,
                        globalOfficialAlerts = globalOfficialAlerts,
                        fallbackTimezone = fallbackTimezone,
                        liveSatellite = liveSatellite,
                        userMslAltitudeMeters = altitude,
                        probabilisticEnsemble = probabilisticEnsemble,
                        radarNowcast = radarNowcast,
                        adaptiveAdjustments = adaptiveAdjustments
                    )
                    hasUsableOpenMeteo -> WeatherMapper.mapOpenMeteoFallbackDashboardData(
                        omForecast = omForecast!!,
                        omAqi = omAqi,
                        resolvedLocationName = resolvedLocationName,
                        latitude = latitude,
                        longitude = longitude,
                        omConsensus = omConsensus,
                        googleAlerts = gAlerts,
                        sawsAlerts = sawsAlerts,
                        globalOfficialAlerts = globalOfficialAlerts,
                        fallbackTimezone = fallbackTimezone,
                        liveSatellite = liveSatellite,
                        userMslAltitudeMeters = altitude,
                        probabilisticEnsemble = probabilisticEnsemble,
                        radarNowcast = radarNowcast,
                        adaptiveAdjustments = adaptiveAdjustments
                    )
                    else -> throw IllegalStateException("Weather sources unavailable for this location")
                }

                localDataSource?.saveWeather(
                    data = result,
                    targetLocation = targetLocation,
                    shouldUpdateActiveSlot = shouldUpdateActiveCacheSlot
                )
                result
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            android.util.Log.e(TAG, "Failed to fetch weather telemetry", e)
            localDataSource?.getCachedWeatherForLocation(
                location = targetLocation,
                gpsLatitude = latitude,
                gpsLongitude = longitude
            ) ?: localDataSource?.getOfflineWeatherForLocation(
                location = targetLocation,
                gpsLatitude = latitude,
                gpsLongitude = longitude
            ) ?: throw e
        }
    }

}

private const val TAG = "WeatherRepository"
private const val SEARCH_CACHE_TTL_MS = 5L * 60L * 1000L
