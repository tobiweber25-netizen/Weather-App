package com.google.weatherapp.ui.map

import android.graphics.Bitmap
import com.google.weatherapp.data.api.EumetsatLiveStormClient
import com.google.weatherapp.data.map.*
import com.google.weatherapp.data.model.LiveSatelliteStormObservation
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlin.math.abs

data class WeatherMapUiState(
    val selectedLayer: WeatherMapLayer = WeatherMapLayer.WIND,
    val windMetricMode: WindMetricMode = WindMetricMode.SUSTAINED,
    val satelliteMode: SatelliteMode = SatelliteMode.GEOCOLOUR,
    val showWindStreamlines: Boolean = true,
    val showLightning: Boolean = true,
    val showStormEnergy: Boolean = false,
    val showTemperatureBadges: Boolean = true,
    val showIsotherms: Boolean = true,
    val hourOffset: Int = 0, // -2..47 on Storms/Satellite, 0..47 on Wind/Temp/Pressure
    val isPlaying: Boolean = false,
    val focusedPlaceName: String = "Current Location",
    val cameraCenterLat: Double = 0.0,
    val cameraCenterLon: Double = 0.0,
    val gridComposite: WeatherGridComposite? = null,
    val gridStatus: WeatherMapGridStatus = WeatherMapGridStatus.Loading,
    val smoothFieldBitmap: Bitmap? = null,
    val smoothFieldBounds: MapViewportBounds? = null,
    val isobars: List<IsobarContourLine> = emptyList(),
    val pressureCenters: List<PressureCenterMarker> = emptyList(),
    val temperatureSpots: List<TemperatureSpotMarker> = emptyList(),
    val isotherms: List<IsothermContourLine> = emptyList(),
    val rainViewerFrames: List<RainViewerRadarFrame> = emptyList(),
    val tilePlan: ResolvedMapTilePlan = WeatherTileSourceResolver.resolve(
        layer = WeatherMapLayer.WIND,
        centerLat = 0.0,
        centerLon = 0.0,
        hourOffset = 0
    ),
    val tappedLat: Double? = null,
    val tappedLon: Double? = null,
    val tappedReading: MapPointReading? = null,
    val timeLabel: String = "Live · Now",
    val activeZoneId: ZoneId = ZoneId.systemDefault(),
    val referenceTimeUtc: Instant? = null,
    val radarLoopEnabled: Boolean = false,
    val radarLoopIndex: Int = 0,
    val radarLoopStepCount: Int = 0,
    val radarLoopTimeLabel: String? = null,
    val liveStormObservation: LiveSatelliteStormObservation? = null,
    val tappedHourlyTemps: List<Pair<String, Double>> = emptyList(),
    val tappedHourlyPrecip: List<Double> = emptyList()
) {
    val grid: WeatherGridField? get() = gridComposite?.baseGrid
    val minHourOffset: Int get() = if (selectedLayer.supportsPastLoop) -2 else 0
    val maxHourOffset: Int get() = 47
    val gridHourIndex: Int get() = grid?.resolveHourIndex(hourOffset, referenceTimeUtc) ?: 0
    val inEumetsatCoverage: Boolean
        get() = WeatherTileSourceResolver.isInEumetsatDisk(cameraCenterLat, cameraCenterLon)
    val inUsCoverage: Boolean
        get() = WeatherTileSourceResolver.isInUsLightningCoverage(cameraCenterLat, cameraCenterLon)
}

/**
 * Lifecycle-scoped controller for WeatherMapScreen.
 * Handles canonical world-locked viewport grid fetching, hierarchical multi-zoom compositing,
 * background Web-Mercator-exact smooth color-field & isobar rendering, live satellite/radar
 * routing, timeline playback, and tap-anywhere inspection.
 */
class WeatherMapStateHolder(
    private val scope: CoroutineScope,
    initialLayer: WeatherMapLayer,
    initialLatitude: Double,
    initialLongitude: Double,
    initialPlaceName: String,
    initialZoneId: ZoneId = ZoneId.systemDefault(),
    initialPriorityPlaces: List<Pair<String, GeoPoint>> = emptyList(),
    private val gridClient: WeatherMapGridClient = WeatherMapGridClient.sharedInstance,
    private val liveStormClient: EumetsatLiveStormClient? = null,
    private val clock: () -> Instant = { Instant.now() },
    private val computeDispatcher: CoroutineDispatcher = Dispatchers.Default
) {
    private val initialNow: Instant = clock()
    private var focusedAnchorLat: Double = initialLatitude
    private var focusedAnchorLon: Double = initialLongitude
    private var priorityPlaces: List<Pair<String, GeoPoint>> = buildPriorityPlacesList(
        focusName = initialPlaceName,
        focusLat = focusedAnchorLat,
        focusLon = focusedAnchorLon,
        places = initialPriorityPlaces
    )
    private val _uiState = MutableStateFlow(
        WeatherMapUiState(
            selectedLayer = initialLayer,
            showWindStreamlines = initialLayer == WeatherMapLayer.WIND,
            focusedPlaceName = initialPlaceName,
            cameraCenterLat = initialLatitude,
            cameraCenterLon = initialLongitude,
            tilePlan = WeatherTileSourceResolver.resolve(
                layer = initialLayer,
                centerLat = initialLatitude,
                centerLon = initialLongitude,
                hourOffset = 0,
                nowUtc = initialNow
            ),
            timeLabel = formatTimeLabel(0, initialZoneId, initialNow),
            activeZoneId = initialZoneId,
            referenceTimeUtc = initialNow
        )
    )
    val uiState: StateFlow<WeatherMapUiState> = _uiState.asStateFlow()

    private var fetchJob: Job? = null
    private var renderJob: Job? = null
    private var playbackJob: Job? = null
    private var rainViewerJob: Job? = null
    private var liveStormJob: Job? = null
    private var rainViewerFetchedAtMs: Long = 0L
    private var liveStormFetchedAtMs: Long = 0L
    private var lastLiveStormLat: Double = Double.NaN
    private var lastLiveStormLon: Double = Double.NaN
    private var lastViewport: MapViewportBounds? = null
    private var inFlightCanonicalBounds: MapViewportBounds? = null

    init {
        // Kick off weather grid loading at millisecond 0 in parallel with MapLibre init
        val initialBounds = WeatherMapGridClient.estimateInitialViewport(initialLatitude, initialLongitude)
        lastViewport = initialBounds
        val cached = gridClient.findCachedComposite(initialBounds, allowFineCityTier = false)
        if (cached != null) {
            applyLoadedComposite(cached)
        } else {
            val canonicalInitial = WeatherMapGridClient.computePaddedFetchBounds(initialBounds)
            inFlightCanonicalBounds = canonicalInitial
            fetchJob = scope.launch {
                performGridFetch(initialBounds, canonicalInitial, forceRefresh = false)
            }
        }
        maybeFetchRainViewerFrames()
        maybeFetchLiveStormObservation()
    }

    fun onViewportIdle(bounds: MapViewportBounds) {
        lastViewport = bounds
        val allowFineCity = bounds.zoom >= WeatherMapGridClient.CITY_FINE_ZOOM_THRESHOLD
        val prevPlan = _uiState.value.tilePlan
        val prevHourIndex = _uiState.value.gridHourIndex
        val now = clock()
        _uiState.update { state ->
            val withTime = state.copy(
                cameraCenterLat = bounds.centerLat,
                cameraCenterLon = bounds.centerLon,
                referenceTimeUtc = now,
                timeLabel = formatTimeLabel(state.hourOffset, state.activeZoneId, now)
            )
            val stepCount = computeLoopStepCount(withTime)
            val safeLoopIdx = withTime.radarLoopIndex.coerceIn(0, (stepCount - 1).coerceAtLeast(0))
            val adjustedLoop = withTime.copy(radarLoopIndex = safeLoopIdx, radarLoopStepCount = stepCount)
            val (updatedPlan, loopLabel) = resolvePlanAndLoopLabel(adjustedLoop, now)
            val (tapped, temps, precips) = refreshTappedDetails(adjustedLoop)
            adjustedLoop.copy(
                tilePlan = updatedPlan,
                radarLoopTimeLabel = loopLabel,
                tappedReading = tapped,
                tappedHourlyTemps = temps,
                tappedHourlyPrecip = precips
            )
        }
        maybeFetchRainViewerFrames()
        maybeFetchLiveStormObservation()
        val latest = _uiState.value
        val newPlan = latest.tilePlan
        val planFieldChanged = prevPlan.useSmoothOpenMeteoField != newPlan.useSmoothOpenMeteoField ||
            prevPlan.stormFieldMode != newPlan.stormFieldMode ||
            prevHourIndex != latest.gridHourIndex

        // Fast cache hit: zooming IN or gentle pans stay 100% inside cached canonical grid
        val cached = gridClient.findCachedComposite(bounds, allowFineCityTier = allowFineCity)
        if (cached != null) {
            if (!compositesEquivalent(_uiState.value.gridComposite, cached)) {
                applyLoadedComposite(cached)
            } else {
                if (_uiState.value.gridStatus !is WeatherMapGridStatus.Ready) {
                    _uiState.update { it.copy(gridStatus = WeatherMapGridStatus.Ready) }
                }
                if (planFieldChanged || latest.selectedLayer == WeatherMapLayer.TEMPERATURE) {
                    rebuildVisualProducts()
                }
            }
            return
        }

        val desiredCanonical = WeatherMapGridClient.computePaddedFetchBounds(
            viewport = bounds,
            allowFineCityTier = allowFineCity
        )
        val desiredStep = (desiredCanonical.north - desiredCanonical.south) /
            (WeatherMapGridClient.GRID_ROWS - 1).coerceAtLeast(1)
        val inFlight = inFlightCanonicalBounds
        // Keep an in-flight fetch ONLY if it already covers the settled viewport at equal-or-finer step
        if (fetchJob?.isActive == true && inFlight != null) {
            val inFlightStep = (inFlight.north - inFlight.south) /
                (WeatherMapGridClient.GRID_ROWS - 1).coerceAtLeast(1)
            val minClampStep = if (allowFineCity) WeatherMapGridClient.MIN_CITY_STEP_DEG else WeatherMapGridClient.MIN_CANONICAL_STEP_DEG
            val clamped = WeatherMapGridClient.clampViewportToCanonicalDomain(bounds, inFlightStep, minStep = minClampStep)
            if (inFlightStep <= desiredStep + 0.05 && inFlight.coversViewport(clamped)) {
                return
            }
        }

        fetchJob?.cancel()
        inFlightCanonicalBounds = desiredCanonical
        fetchJob = scope.launch {
            if (_uiState.value.gridComposite != null) {
                delay(CAMERA_IDLE_DEBOUNCE_MS)
            }
            performGridFetch(bounds, desiredCanonical, forceRefresh = false, allowFineCityTier = allowFineCity)
        }
    }

    fun retryFetch() {
        val bounds = lastViewport ?: return
        val allowFineCity = bounds.zoom >= WeatherMapGridClient.CITY_FINE_ZOOM_THRESHOLD
        val desiredCanonical = WeatherMapGridClient.computePaddedFetchBounds(bounds, allowFineCityTier = allowFineCity)
        fetchJob?.cancel()
        inFlightCanonicalBounds = desiredCanonical
        fetchJob = scope.launch {
            performGridFetch(bounds, desiredCanonical, forceRefresh = true, allowFineCityTier = allowFineCity)
        }
        maybeFetchRainViewerFrames(forceRefresh = true)
        maybeFetchLiveStormObservation(forceRefresh = true)
    }

    fun selectLayer(layer: WeatherMapLayer) {
        val now = clock()
        _uiState.update { current ->
            val clampedHour = if (!layer.supportsPastLoop && current.hourOffset < 0) 0 else current.hourOffset
            val keepLoop = current.radarLoopEnabled && layer.supportsPastLoop && clampedHour <= 0
            // Wind streamlines turn on automatically on Wind; preserve user's toggle when switching between other layers,
            // or start off when arriving on a non-Wind layer from Wind unless toggled explicitly.
            val nextWindFlow = when {
                layer == WeatherMapLayer.WIND -> true
                current.selectedLayer == WeatherMapLayer.WIND -> false
                else -> current.showWindStreamlines
            }
            val next = current.copy(
                selectedLayer = layer,
                hourOffset = clampedHour,
                showWindStreamlines = nextWindFlow,
                radarLoopEnabled = keepLoop,
                timeLabel = formatTimeLabel(clampedHour, current.activeZoneId, now),
                referenceTimeUtc = now
            )
            val stepCount = computeLoopStepCount(next)
            val safeLoopIdx = if (keepLoop) next.radarLoopIndex.coerceIn(0, (stepCount - 1).coerceAtLeast(0)) else (stepCount - 1).coerceAtLeast(0)
            val adjusted = next.copy(radarLoopStepCount = stepCount, radarLoopIndex = safeLoopIdx)
            val (plan, loopLabel) = resolvePlanAndLoopLabel(adjusted, now)
            adjusted.copy(
                tilePlan = plan,
                radarLoopTimeLabel = loopLabel,
                tappedReading = refreshTappedReading(adjusted)
            )
        }
        maybeFetchRainViewerFrames()
        rebuildVisualProducts()
    }

    fun setWindMetricMode(mode: WindMetricMode) {
        if (_uiState.value.windMetricMode == mode) return
        _uiState.update { it.copy(windMetricMode = mode) }
        rebuildVisualProducts()
    }

    fun setSatelliteMode(mode: SatelliteMode) {
        if (_uiState.value.satelliteMode == mode) return
        val prevHourIndex = _uiState.value.gridHourIndex
        val now = clock()
        _uiState.update { current ->
            val next = current.copy(
                satelliteMode = mode,
                referenceTimeUtc = now,
                timeLabel = formatTimeLabel(current.hourOffset, current.activeZoneId, now)
            )
            next.copy(
                tilePlan = resolvePlanFor(next, now),
                tappedReading = refreshTappedReading(next)
            )
        }
        if (prevHourIndex != _uiState.value.gridHourIndex) {
            rebuildVisualProducts()
        }
    }

    fun toggleWindStreamlines() {
        _uiState.update { it.copy(showWindStreamlines = !it.showWindStreamlines) }
    }

    fun toggleLightning() {
        val prevHourIndex = _uiState.value.gridHourIndex
        val now = clock()
        _uiState.update { current ->
            val next = current.copy(
                showLightning = !current.showLightning,
                referenceTimeUtc = now,
                timeLabel = formatTimeLabel(current.hourOffset, current.activeZoneId, now)
            )
            next.copy(
                tilePlan = resolvePlanFor(next, now),
                tappedReading = refreshTappedReading(next)
            )
        }
        if (prevHourIndex != _uiState.value.gridHourIndex) {
            rebuildVisualProducts()
        }
    }

    fun toggleStormEnergy() {
        val now = clock()
        _uiState.update { current ->
            val next = current.copy(
                showStormEnergy = !current.showStormEnergy,
                referenceTimeUtc = now,
                timeLabel = formatTimeLabel(current.hourOffset, current.activeZoneId, now)
            )
            next.copy(
                tilePlan = resolvePlanFor(next, now),
                tappedReading = refreshTappedReading(next)
            )
        }
        rebuildVisualProducts()
    }

    fun toggleTemperatureBadges() {
        _uiState.update { it.copy(showTemperatureBadges = !it.showTemperatureBadges) }
        if (_uiState.value.showTemperatureBadges && _uiState.value.temperatureSpots.isEmpty()) {
            rebuildVisualProducts()
        }
    }

    fun toggleIsotherms() {
        _uiState.update { it.copy(showIsotherms = !it.showIsotherms) }
        if (_uiState.value.showIsotherms && _uiState.value.isotherms.isEmpty()) {
            rebuildVisualProducts()
        }
    }

    fun updatePriorityPlaces(places: List<Pair<String, GeoPoint>>) {
        val state = _uiState.value
        val updated = buildPriorityPlacesList(
            focusName = state.focusedPlaceName,
            focusLat = focusedAnchorLat,
            focusLon = focusedAnchorLon,
            places = places
        )
        if (updated == priorityPlaces) return
        priorityPlaces = updated
        if (state.selectedLayer == WeatherMapLayer.TEMPERATURE && state.gridComposite != null) {
            rebuildVisualProducts()
        }
    }

    fun setHourOffset(offset: Int, fromUserScrub: Boolean = true) {
        if (fromUserScrub && _uiState.value.isPlaying) {
            stopPlayback()
        }
        val state = _uiState.value
        val clamped = offset.coerceIn(state.minHourOffset, state.maxHourOffset)
        if (clamped == state.hourOffset && !state.radarLoopEnabled) return
        val now = clock()
        _uiState.update { current ->
            val label = formatTimeLabel(clamped, current.activeZoneId, now)
            val next = current.copy(
                hourOffset = clamped,
                radarLoopEnabled = false,
                radarLoopTimeLabel = null,
                timeLabel = label,
                referenceTimeUtc = now
            )
            val refreshedReading = refreshTappedReading(next)
            next.copy(
                tilePlan = resolvePlanFor(next, now),
                tappedReading = refreshedReading
            )
        }
        rebuildVisualProducts()
    }

    fun toggleRadarLoop() {
        val current = _uiState.value
        if (!current.selectedLayer.supportsPastLoop) return
        if (current.isPlaying) {
            stopPlayback()
        }
        val enabling = !current.radarLoopEnabled
        val now = clock()
        _uiState.update { state ->
            if (!enabling) {
                val reset = state.copy(
                    radarLoopEnabled = false,
                    radarLoopTimeLabel = null,
                    timeLabel = formatTimeLabel(state.hourOffset, state.activeZoneId, now),
                    referenceTimeUtc = now
                )
                reset.copy(tilePlan = resolvePlanFor(reset, now))
            } else {
                val stepCount = computeLoopStepCount(state)
                val defaultIdx = (stepCount - 1).coerceAtLeast(0)
                val next = state.copy(
                    hourOffset = 0,
                    radarLoopEnabled = true,
                    radarLoopStepCount = stepCount,
                    radarLoopIndex = defaultIdx,
                    timeLabel = formatTimeLabel(0, state.activeZoneId, now),
                    referenceTimeUtc = now
                )
                val (plan, loopLabel) = resolvePlanAndLoopLabel(next, now)
                next.copy(
                    tilePlan = plan,
                    radarLoopTimeLabel = loopLabel,
                    tappedReading = refreshTappedReading(next)
                )
            }
        }
        maybeFetchRainViewerFrames()
        rebuildVisualProducts()
    }

    fun setRadarLoopIndex(index: Int, fromUserScrub: Boolean = true) {
        if (fromUserScrub && _uiState.value.isPlaying) {
            stopPlayback()
        }
        val current = _uiState.value
        val stepCount = computeLoopStepCount(current)
        if (stepCount <= 0) return
        val clamped = index.coerceIn(0, stepCount - 1)
        if (current.radarLoopEnabled && clamped == current.radarLoopIndex && stepCount == current.radarLoopStepCount) return
        val now = clock()
        _uiState.update { state ->
            val next = state.copy(
                hourOffset = 0,
                radarLoopEnabled = true,
                radarLoopStepCount = stepCount,
                radarLoopIndex = clamped,
                referenceTimeUtc = now
            )
            val (plan, loopLabel) = resolvePlanAndLoopLabel(next, now)
            next.copy(
                tilePlan = plan,
                radarLoopTimeLabel = loopLabel
            )
        }
    }

    fun togglePlayback() {
        if (_uiState.value.isPlaying) {
            stopPlayback()
        } else {
            startPlayback()
        }
    }

    fun onMapTapped(latitude: Double, longitude: Double) {
        val prevHourIndex = _uiState.value.gridHourIndex
        val now = clock()
        _uiState.update { current ->
            val next = current.copy(
                tappedLat = latitude,
                tappedLon = longitude,
                referenceTimeUtc = now,
                timeLabel = formatTimeLabel(current.hourOffset, current.activeZoneId, now)
            )
            val (plan, loopLabel) = if (prevHourIndex != next.gridHourIndex) {
                resolvePlanAndLoopLabel(next, now)
            } else {
                current.tilePlan to current.radarLoopTimeLabel
            }
            val (reading, hourlyTemps, hourlyPrecips) = refreshTappedDetails(next)
            next.copy(
                tilePlan = plan,
                radarLoopTimeLabel = loopLabel,
                tappedReading = reading,
                tappedHourlyTemps = hourlyTemps,
                tappedHourlyPrecip = hourlyPrecips
            )
        }
        if (prevHourIndex != _uiState.value.gridHourIndex) {
            rebuildVisualProducts()
        }
    }

    fun dismissTappedReading() {
        _uiState.update {
            it.copy(
                tappedLat = null,
                tappedLon = null,
                tappedReading = null,
                tappedHourlyTemps = emptyList(),
                tappedHourlyPrecip = emptyList()
            )
        }
    }

    fun updateFocusLocation(name: String, latitude: Double, longitude: Double, zoneId: ZoneId?) {
        val now = clock()
        focusedAnchorLat = latitude
        focusedAnchorLon = longitude
        priorityPlaces = buildPriorityPlacesList(
            focusName = name,
            focusLat = focusedAnchorLat,
            focusLon = focusedAnchorLon,
            places = priorityPlaces
        )
        _uiState.update { current ->
            val resolvedZone = zoneId ?: current.activeZoneId
            val next = current.copy(
                focusedPlaceName = name,
                cameraCenterLat = latitude,
                cameraCenterLon = longitude,
                activeZoneId = resolvedZone,
                timeLabel = formatTimeLabel(current.hourOffset, resolvedZone, now),
                referenceTimeUtc = now,
                tappedLat = null,
                tappedLon = null,
                tappedReading = null,
                tappedHourlyTemps = emptyList(),
                tappedHourlyPrecip = emptyList()
            )
            val (plan, loopLabel) = resolvePlanAndLoopLabel(next, now)
            next.copy(tilePlan = plan, radarLoopTimeLabel = loopLabel)
        }
        maybeFetchRainViewerFrames()
        maybeFetchLiveStormObservation()
        if (_uiState.value.selectedLayer == WeatherMapLayer.TEMPERATURE) {
            rebuildVisualProducts()
        }
    }

    fun dispose() {
        stopPlayback()
        fetchJob?.cancel()
        renderJob?.cancel()
        rainViewerJob?.cancel()
        liveStormJob?.cancel()
    }

    private fun maybeFetchRainViewerFrames(forceRefresh: Boolean = false) {
        val state = _uiState.value
        if (state.selectedLayer != WeatherMapLayer.STORMS || state.inEumetsatCoverage) return
        val nowMs = clock().toEpochMilli()
        val cacheExpired = state.rainViewerFrames.isEmpty() ||
            (nowMs - rainViewerFetchedAtMs) !in 0..RAINVIEWER_STATE_TTL_MS
        if (!forceRefresh && (!cacheExpired || rainViewerJob?.isActive == true)) return
        rainViewerJob?.cancel()
        rainViewerJob = scope.launch {
            val frames = WeatherTileSourceResolver.fetchRainViewerRadarFrames(forceRefresh = forceRefresh || cacheExpired)
            if (frames.isNotEmpty()) {
                val fetchedAt = clock()
                rainViewerFetchedAtMs = fetchedAt.toEpochMilli()
                _uiState.update { current ->
                    val withFrames = current.copy(rainViewerFrames = frames, referenceTimeUtc = fetchedAt)
                    val stepCount = computeLoopStepCount(withFrames)
                    val safeIdx = if (withFrames.radarLoopEnabled) {
                        withFrames.radarLoopIndex.coerceIn(0, (stepCount - 1).coerceAtLeast(0))
                    } else {
                        withFrames.radarLoopIndex
                    }
                    val adjusted = withFrames.copy(radarLoopStepCount = stepCount, radarLoopIndex = safeIdx)
                    val (plan, loopLabel) = resolvePlanAndLoopLabel(adjusted, fetchedAt)
                    adjusted.copy(tilePlan = plan, radarLoopTimeLabel = loopLabel)
                }
                rebuildVisualProducts()
            }
        }
    }

    private fun maybeFetchLiveStormObservation(forceRefresh: Boolean = false) {
        val client = liveStormClient ?: return
        val state = _uiState.value
        if (!state.inEumetsatCoverage) {
            if (state.liveStormObservation != null) {
                _uiState.update { it.copy(liveStormObservation = null) }
            }
            return
        }
        val lat = state.cameraCenterLat
        val lon = state.cameraCenterLon
        val nowMs = clock().toEpochMilli()
        val movedSignificantly = lastLiveStormLat.isNaN() ||
            abs(lat - lastLiveStormLat) > 0.15 ||
            abs(lon - lastLiveStormLon) > 0.15
        val expired = (nowMs - liveStormFetchedAtMs) !in 0..LIVE_STORM_TTL_MS
        if (!forceRefresh && !movedSignificantly && !expired) return
        if (liveStormJob?.isActive == true && !movedSignificantly) return
        liveStormJob?.cancel()
        liveStormJob = scope.launch {
            val obs = try {
                client.fetchLiveObservation(lat, lon)
            } catch (_: Exception) {
                null
            }
            lastLiveStormLat = lat
            lastLiveStormLon = lon
            liveStormFetchedAtMs = clock().toEpochMilli()
            _uiState.update { it.copy(liveStormObservation = obs) }
        }
    }

    private fun startPlayback() {
        playbackJob?.cancel()
        _uiState.update { it.copy(isPlaying = true) }
        playbackJob = scope.launch {
            while (isActive) {
                val cur = _uiState.value
                val stepDelayMs = when {
                    cur.radarLoopEnabled -> 750L
                    cur.tilePlan.rasterLayers.isNotEmpty() -> 950L
                    else -> 500L
                }
                delay(stepDelayMs)
                val latest = _uiState.value
                if (!latest.isPlaying) break
                if (latest.radarLoopEnabled && latest.radarLoopStepCount > 1) {
                    val nextIdx = (latest.radarLoopIndex + 1) % latest.radarLoopStepCount
                    setRadarLoopIndex(nextIdx, fromUserScrub = false)
                } else {
                    val nextHour = if (latest.hourOffset >= latest.maxHourOffset) {
                        latest.minHourOffset
                    } else {
                        latest.hourOffset + 1
                    }
                    setHourOffset(nextHour, fromUserScrub = false)
                }
            }
        }
    }

    private fun stopPlayback() {
        playbackJob?.cancel()
        playbackJob = null
        _uiState.update { it.copy(isPlaying = false) }
    }

    private suspend fun performGridFetch(
        bounds: MapViewportBounds,
        canonicalBounds: MapViewportBounds,
        forceRefresh: Boolean,
        allowFineCityTier: Boolean = false
    ) {
        _uiState.update { it.copy(gridStatus = WeatherMapGridStatus.Loading) }
        try {
            when (
                val result = gridClient.fetchGridForViewport(
                    viewport = bounds,
                    forceRefresh = forceRefresh,
                    allowFineCityTier = allowFineCityTier
                )
            ) {
                is WeatherGridFetchResult.Success -> applyLoadedComposite(result.composite)
                is WeatherGridFetchResult.RateLimited -> {
                    _uiState.update {
                        it.copy(gridStatus = WeatherMapGridStatus.Error(result.message, isRateLimit = true))
                    }
                }
                is WeatherGridFetchResult.Failure -> {
                    _uiState.update {
                        it.copy(gridStatus = WeatherMapGridStatus.Error(result.message, isRateLimit = false))
                    }
                }
            }
        } finally {
            if (inFlightCanonicalBounds == canonicalBounds) {
                inFlightCanonicalBounds = null
            }
        }
    }

    private fun applyLoadedComposite(composite: WeatherGridComposite) {
        val now = clock()
        _uiState.update { current ->
            val next = current.copy(
                gridComposite = composite,
                gridStatus = WeatherMapGridStatus.Ready,
                referenceTimeUtc = now,
                timeLabel = formatTimeLabel(current.hourOffset, current.activeZoneId, now)
            )
            val (plan, loopLabel) = resolvePlanAndLoopLabel(next, now)
            val (reading, hourlyTemps, hourlyPrecips) = refreshTappedDetails(next)
            next.copy(
                tilePlan = plan,
                radarLoopTimeLabel = loopLabel,
                tappedReading = reading,
                tappedHourlyTemps = hourlyTemps,
                tappedHourlyPrecip = hourlyPrecips
            )
        }
        rebuildVisualProducts()
    }

    private data class RenderedMapProducts(
        val bitmap: Bitmap?,
        val isobars: List<IsobarContourLine>,
        val pressureCenters: List<PressureCenterMarker>,
        val temperatureSpots: List<TemperatureSpotMarker>,
        val isotherms: List<IsothermContourLine>
    )

    private fun rebuildVisualProducts() {
        val snapshot = _uiState.value
        val composite = snapshot.gridComposite ?: return
        val plan = snapshot.tilePlan
        val hourIndex = snapshot.gridHourIndex
        val layer = snapshot.selectedLayer
        val windMode = snapshot.windMetricMode
        val viewport = lastViewport
        val placesSnapshot = priorityPlaces

        renderJob?.cancel()
        renderJob = scope.launch {
            val rendered = withContext(computeDispatcher) {
                val bmp = if (plan.useSmoothOpenMeteoField) {
                    try {
                        WeatherFieldMath.renderSmoothFieldBitmap(
                            composite = composite,
                            layer = layer,
                            hourIndex = hourIndex,
                            windMetricMode = windMode,
                            width = FIELD_BITMAP_SIZE,
                            height = FIELD_BITMAP_SIZE,
                            stormFieldMode = plan.stormFieldMode
                        )
                    } catch (_: Throwable) {
                        null
                    }
                } else {
                    null
                }
                val isobars = if (layer == WeatherMapLayer.PRESSURE) {
                    WeatherFieldMath.extractIsobarContours(composite, hourIndex)
                } else {
                    emptyList()
                }
                val centers = if (layer == WeatherMapLayer.PRESSURE) {
                    WeatherFieldMath.findPressureCenters(composite, hourIndex)
                } else {
                    emptyList()
                }
                val tempSpots = if (layer == WeatherMapLayer.TEMPERATURE) {
                    WeatherFieldMath.extractTemperatureSpots(
                        composite = composite,
                        hourIndex = hourIndex,
                        viewport = viewport,
                        priorityPlaces = placesSnapshot
                    )
                } else {
                    emptyList()
                }
                val isotherms = if (layer == WeatherMapLayer.TEMPERATURE) {
                    WeatherFieldMath.extractIsothermContours(
                        composite = composite,
                        hourIndex = hourIndex
                    )
                } else {
                    emptyList()
                }
                RenderedMapProducts(
                    bitmap = bmp,
                    isobars = isobars,
                    pressureCenters = centers,
                    temperatureSpots = tempSpots,
                    isotherms = isotherms
                )
            }

            _uiState.update { current ->
                current.copy(
                    smoothFieldBitmap = rendered.bitmap,
                    smoothFieldBounds = if (rendered.bitmap != null) composite.toBounds() else null,
                    isobars = rendered.isobars,
                    pressureCenters = rendered.pressureCenters,
                    temperatureSpots = rendered.temperatureSpots,
                    isotherms = rendered.isotherms
                )
            }
        }
    }

    private fun refreshTappedReading(state: WeatherMapUiState): MapPointReading? =
        refreshTappedDetails(state).first

    private fun refreshTappedDetails(
        state: WeatherMapUiState
    ): Triple<MapPointReading?, List<Pair<String, Double>>, List<Double>> {
        val lat = state.tappedLat ?: return Triple(null, emptyList(), emptyList())
        val lon = state.tappedLon ?: return Triple(null, emptyList(), emptyList())
        val composite = state.gridComposite ?: return Triple(null, emptyList(), emptyList())
        val matchedLabel = priorityPlaces.firstOrNull { (_, pt) ->
            abs(pt.latitude - lat) < 0.03 && abs(pt.longitude - lon) < 0.03
        }?.first
        val reading = WeatherFieldMath.samplePointReading(
            composite = composite,
            hourIndex = state.gridHourIndex,
            latitude = lat,
            longitude = lon,
            timeLabel = state.timeLabel,
            placeLabel = matchedLabel
        )
        val base = composite.baseGrid
        val startIdx = state.gridHourIndex.coerceIn(0, (base.hourCount - 1).coerceAtLeast(0))
        val endExclusive = (startIdx + 48).coerceAtMost(base.hourCount)
        val temps = ArrayList<Pair<String, Double>>((endExclusive - startIdx).coerceAtLeast(0))
        val precips = ArrayList<Double>((endExclusive - startIdx).coerceAtLeast(0))
        for (h in startIdx until endExclusive) {
            val pt = WeatherFieldMath.samplePointReading(
                composite = composite,
                hourIndex = h,
                latitude = lat,
                longitude = lon,
                timeLabel = "",
                placeLabel = null
            ) ?: continue
            val rawTs = base.hourlyTimesUtc.getOrNull(h).orEmpty()
            val label = formatUtcSlotForZone(rawTs, state.activeZoneId)
            temps.add(label to pt.temperatureC)
            precips.add(pt.precipitationMmH)
        }
        return Triple(reading, temps, precips)
    }

    private fun formatUtcSlotForZone(rawUtc: String, zoneId: ZoneId): String {
        if (rawUtc.isBlank()) return ""
        return try {
            val normalized = when {
                rawUtc.endsWith("Z") -> rawUtc
                rawUtc.length == 16 -> "${rawUtc}:00Z"
                else -> "${rawUtc}Z"
            }
            Instant.parse(normalized).atZone(zoneId).format(HOUR_FORMATTER)
        } catch (_: Exception) {
            rawUtc.substringAfter('T').take(5)
        }
    }

    private fun computeLoopStepCount(state: WeatherMapUiState): Int {
        if (!state.selectedLayer.supportsPastLoop) return 0
        return if (state.inEumetsatCoverage) {
            WeatherTileSourceResolver.EUMETSAT_LOOP_MINUTE_OFFSETS.size
        } else {
            WeatherTileSourceResolver.selectRainViewerLoopFrames(state.rainViewerFrames).size
        }
    }

    private fun resolvePlanAndLoopLabel(
        state: WeatherMapUiState,
        nowUtc: Instant
    ): Pair<ResolvedMapTilePlan, String?> {
        if (state.radarLoopEnabled && state.selectedLayer.supportsPastLoop && state.hourOffset <= 0) {
            return WeatherTileSourceResolver.resolveRadarLoop(
                layer = state.selectedLayer,
                centerLat = state.cameraCenterLat,
                centerLon = state.cameraCenterLon,
                loopIndex = state.radarLoopIndex,
                satelliteMode = state.satelliteMode,
                showLightning = state.showLightning,
                showStormEnergy = state.showStormEnergy,
                rainViewerFrames = state.rainViewerFrames,
                nowUtc = nowUtc
            )
        }
        return resolvePlanFor(state, nowUtc) to null
    }

    private fun buildPriorityPlacesList(
        focusName: String,
        focusLat: Double,
        focusLon: Double,
        places: List<Pair<String, GeoPoint>>
    ): List<Pair<String, GeoPoint>> {
        val result = mutableListOf<Pair<String, GeoPoint>>()
        if (focusName.isNotBlank()) {
            result.add(focusName to GeoPoint(focusLat, focusLon))
        }
        for ((name, pt) in places) {
            if (name.isBlank()) continue
            val exists = result.any { (_, existingPt) ->
                abs(existingPt.latitude - pt.latitude) < 0.02 &&
                    abs(existingPt.longitude - pt.longitude) < 0.02
            }
            if (!exists) {
                result.add(name to pt)
            }
        }
        return result
    }

    private fun resolvePlanFor(
        state: WeatherMapUiState,
        nowUtc: Instant = state.referenceTimeUtc ?: clock()
    ): ResolvedMapTilePlan {
        return WeatherTileSourceResolver.resolve(
            layer = state.selectedLayer,
            centerLat = state.cameraCenterLat,
            centerLon = state.cameraCenterLon,
            hourOffset = state.hourOffset,
            satelliteMode = state.satelliteMode,
            showLightning = state.showLightning,
            showStormEnergy = state.showStormEnergy,
            rainViewerFrames = state.rainViewerFrames,
            nowUtc = nowUtc
        )
    }

    private fun compositesEquivalent(a: WeatherGridComposite?, b: WeatherGridComposite?): Boolean {
        if (a === b) return true
        if (a == null || b == null) return false
        if (a.baseGrid !== b.baseGrid) return false
        if (a.detailGrids.size != b.detailGrids.size) return false
        for (i in a.detailGrids.indices) {
            if (a.detailGrids[i] !== b.detailGrids[i]) return false
        }
        return true
    }

    companion object {
        private const val CAMERA_IDLE_DEBOUNCE_MS = 350L
        private const val RAINVIEWER_STATE_TTL_MS = 5L * 60L * 1000L
        private const val LIVE_STORM_TTL_MS = 3L * 60L * 1000L
        private const val FIELD_BITMAP_SIZE = 256

        private val HOUR_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:00", Locale.US)
        private val DAY_HOUR_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("EEE HH:00", Locale.US)

        fun formatTimeLabel(hourOffset: Int, zoneId: ZoneId, now: Instant = Instant.now()): String {
            if (hourOffset == 0) return "Live · Now"
            val zonedNow = now.atZone(zoneId)
            val target = zonedNow.truncatedTo(ChronoUnit.HOURS).plusHours(hourOffset.toLong())
            if (hourOffset < 0) {
                val hrsAgo = -hourOffset
                return "${hrsAgo}h ago · ${target.format(HOUR_FORMATTER)}"
            }
            return if (target.toLocalDate() == zonedNow.toLocalDate()) {
                "Today · ${target.format(HOUR_FORMATTER)}"
            } else if (target.toLocalDate() == zonedNow.toLocalDate().plusDays(1)) {
                "Tomorrow · ${target.format(HOUR_FORMATTER)}"
            } else {
                target.format(DAY_HOUR_FORMATTER)
            }
        }
    }
}
