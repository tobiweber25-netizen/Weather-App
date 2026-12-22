package com.google.weatherapp.data.map

import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import com.google.weatherapp.data.api.ApiClient
import com.google.weatherapp.data.api.await
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.StringReader
import java.util.Locale
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.round

sealed interface WeatherGridFetchResult {
    data class Success(val composite: WeatherGridComposite, val fromCache: Boolean) : WeatherGridFetchResult {
        val grid: WeatherGridField get() = composite.baseGrid
    }
    data class RateLimited(val message: String) : WeatherGridFetchResult
    data class Failure(val message: String) : WeatherGridFetchResult
}

/**
 * Fetches a world-locked canonical 10x8 (80-point) 50-hour (-2h past + 48h forecast) real
 * meteorological grid from Open-Meteo in one gzipped request (~47 KB, ~1.0s) and maintains
 * a 15-minute spatial cache.
 *
 * Zoom stability guarantees:
 * - Coordinates are snapped to canonical power-of-2 world lattices (2°, 4°, 8°, 16°), never
 *   floating arbitrarily on pinch-zoom centers.
 * - Zooming IN inside a covered regional grid NEVER triggers a refetch or shifts values.
 * - Zooming OUT builds a [WeatherGridComposite] that preserves cached finer grids seamlessly
 *   inside the wider grid so already-viewed regions never flip wind direction or shift temps.
 * - Never fabricates fallback weather data on offline or HTTP 429 states.
 */
class WeatherMapGridClient(
    private val httpClient: OkHttpClient = ApiClient.okHttpClient,
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {
    private val cacheLock = Any()
    private val cachedGrids = ArrayDeque<WeatherGridField>()

    fun findCachedGrid(viewport: MapViewportBounds): WeatherGridField? =
        findCachedComposite(viewport)?.baseGrid

    fun findCachedComposite(
        viewport: MapViewportBounds,
        allowFineCityTier: Boolean = false
    ): WeatherGridComposite? {
        val now = clockMs()
        val targetBounds = computePaddedFetchBounds(viewport, allowFineCityTier = allowFineCityTier)
        val targetStep = (targetBounds.north - targetBounds.south) / (GRID_ROWS - 1).coerceAtLeast(1)
        val isMaxTier = targetStep >= MAX_CANONICAL_STEP_DEG - 0.1
        val minClampStep = if (allowFineCityTier) MIN_CITY_STEP_DEG else MIN_CANONICAL_STEP_DEG

        synchronized(cacheLock) {
            pruneExpiredLocked(now)
            // Prefer the FINEST (and freshest on tie) cached grid covering the viewport within its canonical domain
            val bestBase = cachedGrids
                .filter { entry ->
                    val stepOk = entry.latStepDeg <= targetStep + 0.05
                    if (!stepOk) return@filter false
                    val clampedViewport = clampViewportToCanonicalDomain(
                        viewport = viewport,
                        step = entry.latStepDeg,
                        minStep = minClampStep
                    )
                    entry.toBounds().coversViewport(clampedViewport) ||
                        (isMaxTier && boundsMatchApproximately(entry.toBounds(), targetBounds))
                }
                .minWithOrNull(
                    compareBy<WeatherGridField> { it.latStepDeg }
                        .thenByDescending { it.fetchEpochMs }
                )
                ?: return null

            return buildCompositeLocked(bestBase)
        }
    }

    /**
     * Used during tests or cache-priming to register an already-parsed real grid.
     */
    internal fun putCachedGrid(grid: WeatherGridField) {
        synchronized(cacheLock) {
            upsertGridLocked(grid)
        }
    }

    suspend fun fetchGridForViewport(
        viewport: MapViewportBounds,
        forceRefresh: Boolean = false,
        allowFineCityTier: Boolean = false
    ): WeatherGridFetchResult = withContext(Dispatchers.IO) {
        if (!forceRefresh) {
            findCachedComposite(viewport, allowFineCityTier = allowFineCityTier)?.let { cached ->
                return@withContext WeatherGridFetchResult.Success(cached, fromCache = true)
            }
        }

        val canonicalBounds = computePaddedFetchBounds(viewport, allowFineCityTier = allowFineCityTier)
        val url = buildOpenMeteoGridUrl(
            bounds = canonicalBounds,
            rows = GRID_ROWS,
            cols = GRID_COLS,
            forecastHours = FORECAST_HOURS,
            pastHours = PAST_HOURS
        )
        val request = Request.Builder().url(url).build()

        try {
            httpClient.newCall(request).await().use { response ->
                if (response.code == 429) {
                    return@withContext WeatherGridFetchResult.RateLimited(
                        "Map weather limit reached — please wait a moment and retry."
                    )
                }
                if (!response.isSuccessful) {
                    return@withContext WeatherGridFetchResult.Failure(
                        "Live weather data unavailable (HTTP ${response.code})."
                    )
                }
                val body = response.body?.string()
                    ?: return@withContext WeatherGridFetchResult.Failure("Empty weather grid response.")
                val parsed = parseMultiPointResponse(
                    rawJson = body,
                    bounds = canonicalBounds,
                    rows = GRID_ROWS,
                    cols = GRID_COLS,
                    fetchEpochMs = clockMs(),
                    pastHours = PAST_HOURS
                ) ?: return@withContext WeatherGridFetchResult.Failure(
                    "Unable to read live meteorological grid."
                )

                val composite = synchronized(cacheLock) {
                    pruneExpiredLocked(clockMs())
                    upsertGridLocked(parsed)
                    buildCompositeLocked(parsed)
                }
                WeatherGridFetchResult.Success(composite, fromCache = false)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            WeatherGridFetchResult.Failure(
                "Unable to reach live weather servers. Check your connection."
            )
        }
    }

    private fun pruneExpiredLocked(now: Long) {
        val iterator = cachedGrids.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (now - entry.fetchEpochMs > CACHE_TTL_MS) {
                iterator.remove()
            }
        }
    }

    private fun upsertGridLocked(grid: WeatherGridField) {
        val target = grid.toBounds()
        val iterator = cachedGrids.iterator()
        while (iterator.hasNext()) {
            val existing = iterator.next()
            if (boundsMatchApproximately(existing.toBounds(), target) &&
                existing.rows == grid.rows &&
                existing.cols == grid.cols
            ) {
                iterator.remove()
            }
        }
        cachedGrids.addLast(grid)
        while (cachedGrids.size > MAX_CACHED_REGIONS) {
            cachedGrids.removeFirst()
        }
    }

    private fun buildCompositeLocked(base: WeatherGridField): WeatherGridComposite {
        // Attach strictly finer cached grids overlapping base, ordered coarsest-to-finest
        val details = cachedGrids
            .filter { candidate ->
                candidate !== base &&
                    candidate.latStepDeg < base.latStepDeg - 0.1 &&
                    gridsOverlap(base, candidate)
            }
            .sortedByDescending { it.latStepDeg }
        return WeatherGridComposite(baseGrid = base, detailGrids = details)
    }

    companion object {
        // Shared across map sessions so reopening Weather Map within 15 minutes renders in 0ms
        val sharedInstance: WeatherMapGridClient by lazy { WeatherMapGridClient() }

        // 10x8 (80 pts) matches portrait mobile viewports on a world-locked canonical lattice (~1.0s)
        const val GRID_ROWS = 10
        const val GRID_COLS = 8
        const val PAST_HOURS = 2
        const val FORECAST_HOURS = 48
        const val MIN_CITY_STEP_DEG = 0.5
        const val MIN_CANONICAL_STEP_DEG = 2.0
        const val MAX_CANONICAL_STEP_DEG = 16.0
        internal val CANONICAL_STEPS_DEG = doubleArrayOf(2.0, 4.0, 8.0, 16.0)
        internal val CITY_CANONICAL_STEPS_DEG = doubleArrayOf(0.5, 1.0, 2.0, 4.0, 8.0, 16.0)
        const val CITY_FINE_ZOOM_THRESHOLD = 8.5

        private const val MAX_CANONICAL_LAT = 80.0
        private const val MAX_CANONICAL_LON = 180.0
        private const val CACHE_TTL_MS = 15L * 60L * 1000L
        private const val MAX_CACHED_REGIONS = 16
        private const val OPEN_METEO_FORECAST_ENDPOINT = "https://api.open-meteo.com/v1/forecast"
        private const val HOURLY_VARIABLES =
            "wind_speed_10m,wind_direction_10m,wind_gusts_10m,temperature_2m,precipitation,cloud_cover,pressure_msl,cape,weather_code"

        /**
         * Normalizes raw MapLibre visible bounds (including antimeridian-crossing Pacific viewports
         * where [west] >= [east]) into a valid non-wrapping geographic box around [centerLon].
         */
        fun normalizeVisibleViewport(
            south: Double,
            west: Double,
            north: Double,
            east: Double,
            centerLon: Double,
            zoom: Double
        ): MapViewportBounds? {
            if (!south.isFinite() || !west.isFinite() || !north.isFinite() || !east.isFinite()) {
                return null
            }
            val normSouth = south.coerceIn(-82.0, 82.0)
            val normNorth = north.coerceIn(-82.0, 82.0)
            if (normNorth <= normSouth) return null

            val normWest: Double
            val normEast: Double
            if (west < east) {
                normWest = west.coerceIn(-180.0, 180.0)
                normEast = east.coerceIn(-180.0, 180.0)
            } else {
                // Antimeridian crossing (e.g. west=172°, east=-174°): keep the camera's hemisphere
                val wrappedCenter = (((centerLon + 180.0) % 360.0) + 360.0) % 360.0 - 180.0
                if (wrappedCenter >= 0.0) {
                    normWest = west.coerceIn(-180.0, 179.5)
                    normEast = 180.0
                } else {
                    normWest = -180.0
                    normEast = east.coerceIn(-179.5, 180.0)
                }
            }
            if (normEast <= normWest) return null
            return MapViewportBounds(
                south = normSouth,
                west = normWest,
                north = normNorth,
                east = normEast,
                zoom = zoom
            )
        }

        /**
         * Estimates the initial regional camera viewport around (latitude, longitude) so weather grid
         * fetching starts at millisecond 0 in parallel with MapLibre GPU initialization and lands
         * on the exact same canonical snapped grid box once MapLibre settles.
         */
        fun estimateInitialViewport(
            latitude: Double,
            longitude: Double,
            zoom: Double = 6.2
        ): MapViewportBounds {
            // MapLibre GL world width = 512 * 2^zoom dp; typical portrait phone ~390x820 dp
            val worldDp = 512.0 * Math.pow(2.0, zoom.coerceIn(2.0, 13.5))
            val cosLat = cos(Math.toRadians(latitude.coerceIn(-75.0, 75.0))).coerceAtLeast(0.25)
            val halfLon = ((390.0 / worldDp) * 180.0).coerceIn(0.4, 70.0)
            val halfLat = ((820.0 / worldDp) * 180.0 * cosLat).coerceIn(0.4, 55.0)
            val south = (latitude - halfLat).coerceIn(-80.0, 79.0)
            val north = (latitude + halfLat).coerceIn(south + 0.5, 80.0)
            val west = (longitude - halfLon).coerceIn(-180.0, 179.0)
            val east = (longitude + halfLon).coerceIn(west + 0.5, 180.0)
            return MapViewportBounds(south = south, west = west, north = north, east = east, zoom = zoom)
        }

        /**
         * Snaps [viewport] to the finest canonical power-of-2 world lattice tier whose 10x8 box
         * comfortably covers the viewport within the canonical meteorological domain. All grid
         * sample points lie on exact multiples of step, preventing viewport-center drift and
         * keeping data geographically locked across zooms (including near ±180° / ±80°).
         */
        internal fun computePaddedFetchBounds(
            viewport: MapViewportBounds,
            allowFineCityTier: Boolean = false
        ): MapViewportBounds {
            val steps = if (allowFineCityTier && viewport.zoom >= CITY_FINE_ZOOM_THRESHOLD) {
                CITY_CANONICAL_STEPS_DEG
            } else {
                CANONICAL_STEPS_DEG
            }
            val minStep = if (allowFineCityTier) MIN_CITY_STEP_DEG else MIN_CANONICAL_STEP_DEG
            for (step in steps) {
                val gridLatSpan = (GRID_ROWS - 1) * step
                val gridLonSpan = (GRID_COLS - 1) * step
                val isMaxTier = step >= MAX_CANONICAL_STEP_DEG - 0.01
                val clampedViewport = clampViewportToCanonicalDomain(viewport, step, minStep = minStep)
                if (!isMaxTier &&
                    (gridLatSpan < clampedViewport.latSpan * 1.12 || gridLonSpan < clampedViewport.lonSpan * 1.12)
                ) {
                    continue
                }
                val candidate = snapBoundsToCanonicalStep(clampedViewport, step, gridLatSpan, gridLonSpan)
                if (isMaxTier || candidate.coversViewport(clampedViewport)) {
                    return candidate
                }
            }
            val maxStep = MAX_CANONICAL_STEP_DEG
            val clampedMax = clampViewportToCanonicalDomain(viewport, maxStep, minStep = minStep)
            return snapBoundsToCanonicalStep(
                viewport = clampedMax,
                step = maxStep,
                gridLatSpan = (GRID_ROWS - 1) * maxStep,
                gridLonSpan = (GRID_COLS - 1) * maxStep
            )
        }

        internal fun clampViewportToCanonicalDomain(
            viewport: MapViewportBounds,
            step: Double,
            minStep: Double = MIN_CANONICAL_STEP_DEG
        ): MapViewportBounds {
            val safeStep = step.coerceAtLeast(minStep)
            val maxLat = floor(MAX_CANONICAL_LAT / safeStep) * safeStep
            val maxLon = floor(MAX_CANONICAL_LON / safeStep) * safeStep
            val south = viewport.south.coerceIn(-maxLat, maxLat)
            val north = viewport.north.coerceIn(south, maxLat)
            val west = viewport.west.coerceIn(-maxLon, maxLon)
            val east = viewport.east.coerceIn(west, maxLon)
            return MapViewportBounds(
                south = south,
                west = west,
                north = north,
                east = east,
                zoom = viewport.zoom
            )
        }

        private fun snapBoundsToCanonicalStep(
            viewport: MapViewportBounds,
            step: Double,
            gridLatSpan: Double,
            gridLonSpan: Double
        ): MapViewportBounds {
            val maxLat = floor(MAX_CANONICAL_LAT / step) * step
            val minSouth = -maxLat
            val maxSouth = maxLat - gridLatSpan
            var south = round((viewport.centerLat - gridLatSpan * 0.5) / step) * step
            if (viewport.south < south && south - step >= minSouth && (south - step + gridLatSpan) >= viewport.north) {
                south -= step
            } else if (viewport.north > south + gridLatSpan && south + step <= maxSouth && (south + step) <= viewport.south) {
                south += step
            }
            south = south.coerceIn(minSouth, maxSouth)
            val north = south + gridLatSpan

            val maxLon = floor(MAX_CANONICAL_LON / step) * step
            val minWest = -maxLon
            val maxWest = maxLon - gridLonSpan
            var west = round((viewport.centerLon - gridLonSpan * 0.5) / step) * step
            if (viewport.west < west && west - step >= minWest && (west - step + gridLonSpan) >= viewport.east) {
                west -= step
            } else if (viewport.east > west + gridLonSpan && west + step <= maxWest && (west + step) <= viewport.west) {
                west += step
            }
            west = west.coerceIn(minWest, maxWest)
            val east = west + gridLonSpan

            return MapViewportBounds(
                south = south,
                west = west,
                north = north,
                east = east,
                zoom = viewport.zoom
            )
        }

        private fun boundsMatchApproximately(a: MapViewportBounds, b: MapViewportBounds): Boolean =
            abs(a.south - b.south) < 0.05 &&
                abs(a.north - b.north) < 0.05 &&
                abs(a.west - b.west) < 0.05 &&
                abs(a.east - b.east) < 0.05

        private fun gridsOverlap(a: WeatherGridField, b: WeatherGridField): Boolean {
            val latOverlap = minOf(a.northLat, b.northLat) - maxOf(a.southLat, b.southLat)
            val lonOverlap = minOf(a.eastLon, b.eastLon) - maxOf(a.westLon, b.westLon)
            return latOverlap > 0.1 && lonOverlap > 0.1
        }

        internal fun buildOpenMeteoGridUrl(
            bounds: MapViewportBounds,
            rows: Int = GRID_ROWS,
            cols: Int = GRID_COLS,
            forecastHours: Int = FORECAST_HOURS,
            pastHours: Int = PAST_HOURS
        ): String {
            val lats = StringBuilder(rows * cols * 7)
            val lons = StringBuilder(rows * cols * 8)
            val latStep = (bounds.north - bounds.south) / (rows - 1).coerceAtLeast(1)
            val lonStep = (bounds.east - bounds.west) / (cols - 1).coerceAtLeast(1)
            var first = true
            for (r in 0 until rows) {
                val lat = bounds.south + r * latStep
                for (c in 0 until cols) {
                    val lon = bounds.west + c * lonStep
                    if (!first) {
                        lats.append(',')
                        lons.append(',')
                    }
                    first = false
                    lats.append(String.format(Locale.US, "%.3f", lat))
                    lons.append(String.format(Locale.US, "%.3f", lon))
                }
            }
            val safePastHours = pastHours.coerceAtLeast(0)
            val pastParam = if (safePastHours > 0) "&past_hours=$safePastHours" else ""
            return "$OPEN_METEO_FORECAST_ENDPOINT?latitude=$lats&longitude=$lons" +
                "&hourly=$HOURLY_VARIABLES$pastParam&forecast_hours=$forecastHours&timezone=UTC"
        }

        internal fun parseMultiPointResponse(
            rawJson: String,
            bounds: MapViewportBounds,
            rows: Int = GRID_ROWS,
            cols: Int = GRID_COLS,
            fetchEpochMs: Long = System.currentTimeMillis(),
            pastHours: Int = 0
        ): WeatherGridField? {
            return try {
                val expectedPoints = rows * cols
                val reader = JsonReader(StringReader(rawJson))
                reader.isLenient = false
                val firstToken = reader.peek()
                if (firstToken != JsonToken.BEGIN_ARRAY && firstToken != JsonToken.BEGIN_OBJECT) {
                    return null
                }

                var hourlyTimes: List<String>? = null
                var hours = 0
                var windSpeed: FloatArray? = null
                var windDir: FloatArray? = null
                var windU: FloatArray? = null
                var windV: FloatArray? = null
                var windGusts: FloatArray? = null
                var temp: FloatArray? = null
                var precip: FloatArray? = null
                var clouds: FloatArray? = null
                var pressure: FloatArray? = null
                var cape: FloatArray? = null
                var wmo: IntArray? = null

                fun readFloatList(target: MutableList<Float>) {
                    target.clear()
                    if (reader.peek() != JsonToken.BEGIN_ARRAY) {
                        reader.skipValue()
                        return
                    }
                    reader.beginArray()
                    while (reader.hasNext()) {
                        if (reader.peek() == JsonToken.NULL) {
                            reader.nextNull()
                            target.add(Float.NaN)
                        } else {
                            target.add(reader.nextDouble().toFloat())
                        }
                    }
                    reader.endArray()
                }

                fun readIntList(target: MutableList<Int>) {
                    target.clear()
                    if (reader.peek() != JsonToken.BEGIN_ARRAY) {
                        reader.skipValue()
                        return
                    }
                    reader.beginArray()
                    while (reader.hasNext()) {
                        if (reader.peek() == JsonToken.NULL) {
                            reader.nextNull()
                            target.add(0)
                        } else {
                            target.add(reader.nextInt())
                        }
                    }
                    reader.endArray()
                }

                val ptTimes = ArrayList<String>(64)
                val ptWindSpeed = ArrayList<Float>(64)
                val ptWindDir = ArrayList<Float>(64)
                val ptWindGusts = ArrayList<Float>(64)
                val ptTemp = ArrayList<Float>(64)
                val ptPrecip = ArrayList<Float>(64)
                val ptClouds = ArrayList<Float>(64)
                val ptPressure = ArrayList<Float>(64)
                val ptCape = ArrayList<Float>(64)
                val ptWmo = ArrayList<Int>(64)

                fun processPointObject(pIdx: Int): Boolean {
                    if (reader.peek() != JsonToken.BEGIN_OBJECT) return false
                    var sawHourly = false
                    var sawWs = false
                    var sawWd = false
                    var sawTemp = false
                    ptTimes.clear()
                    ptWindSpeed.clear()
                    ptWindDir.clear()
                    ptWindGusts.clear()
                    ptTemp.clear()
                    ptPrecip.clear()
                    ptClouds.clear()
                    ptPressure.clear()
                    ptCape.clear()
                    ptWmo.clear()

                    reader.beginObject()
                    while (reader.hasNext()) {
                        val key = reader.nextName()
                        if (key == "hourly" && reader.peek() == JsonToken.BEGIN_OBJECT) {
                            sawHourly = true
                            reader.beginObject()
                            while (reader.hasNext()) {
                                when (reader.nextName()) {
                                    "time" -> {
                                        if (hourlyTimes == null && reader.peek() == JsonToken.BEGIN_ARRAY) {
                                            reader.beginArray()
                                            while (reader.hasNext()) {
                                                ptTimes.add(
                                                    if (reader.peek() == JsonToken.NULL) {
                                                        reader.nextNull(); ""
                                                    } else {
                                                        reader.nextString()
                                                    }
                                                )
                                            }
                                            reader.endArray()
                                        } else {
                                            reader.skipValue()
                                        }
                                    }
                                    "wind_speed_10m" -> { readFloatList(ptWindSpeed); sawWs = true }
                                    "wind_direction_10m" -> { readFloatList(ptWindDir); sawWd = true }
                                    "wind_gusts_10m" -> readFloatList(ptWindGusts)
                                    "temperature_2m" -> { readFloatList(ptTemp); sawTemp = true }
                                    "precipitation" -> readFloatList(ptPrecip)
                                    "cloud_cover" -> readFloatList(ptClouds)
                                    "pressure_msl" -> readFloatList(ptPressure)
                                    "cape" -> readFloatList(ptCape)
                                    "weather_code" -> readIntList(ptWmo)
                                    else -> reader.skipValue()
                                }
                            }
                            reader.endObject()
                        } else {
                            reader.skipValue()
                        }
                    }
                    reader.endObject()

                    if (!sawHourly || !sawWs || !sawWd || !sawTemp) return false

                    if (hourlyTimes == null) {
                        if (ptTimes.isEmpty()) return false
                        hourlyTimes = ptTimes.toList()
                        hours = ptTimes.size
                        val totalSlots = hours * expectedPoints
                        windSpeed = FloatArray(totalSlots)
                        windDir = FloatArray(totalSlots)
                        windU = FloatArray(totalSlots)
                        windV = FloatArray(totalSlots)
                        windGusts = FloatArray(totalSlots)
                        temp = FloatArray(totalSlots)
                        precip = FloatArray(totalSlots)
                        clouds = FloatArray(totalSlots)
                        pressure = FloatArray(totalSlots)
                        cape = FloatArray(totalSlots)
                        wmo = IntArray(totalSlots)
                    }

                    val wsArr = windSpeed ?: return false
                    val wdArr = windDir ?: return false
                    val uArr = windU ?: return false
                    val vArr = windV ?: return false
                    val wgArr = windGusts ?: return false
                    val tArr = temp ?: return false
                    val prArr = precip ?: return false
                    val clArr = clouds ?: return false
                    val pArr = pressure ?: return false
                    val cArr = cape ?: return false
                    val wmoArr = wmo ?: return false

                    var carryTemp = ptTemp.firstOrNull { !it.isNaN() } ?: 15f
                    var carryPressure = ptPressure.firstOrNull { !it.isNaN() } ?: 1013.25f

                    for (h in 0 until hours) {
                        val slot = h * expectedPoints + pIdx
                        val rawWs = ptWindSpeed.getOrElse(h) { Float.NaN }
                        val ws = if (rawWs.isNaN()) 0f else rawWs.coerceAtLeast(0f)
                        val rawWd = ptWindDir.getOrElse(h) { Float.NaN }
                        val wd = if (rawWd.isNaN()) 0f else rawWd
                        val (u, v) = WeatherFieldMath.windFromToDownwindUV(ws, wd)
                        wsArr[slot] = ws
                        wdArr[slot] = wd
                        uArr[slot] = u
                        vArr[slot] = v

                        val rawWg = ptWindGusts.getOrElse(h) { Float.NaN }
                        wgArr[slot] = (if (rawWg.isNaN()) ws else rawWg).coerceAtLeast(ws)

                        val rawTemp = ptTemp.getOrElse(h) { Float.NaN }
                        val safeTemp = if (!rawTemp.isNaN()) {
                            carryTemp = rawTemp
                            rawTemp
                        } else {
                            carryTemp
                        }
                        tArr[slot] = safeTemp

                        val rawPr = ptPrecip.getOrElse(h) { Float.NaN }
                        prArr[slot] = if (rawPr.isNaN()) 0f else rawPr.coerceAtLeast(0f)

                        val rawCl = ptClouds.getOrElse(h) { Float.NaN }
                        clArr[slot] = if (rawCl.isNaN()) 0f else rawCl.coerceIn(0f, 100f)

                        val rawP = ptPressure.getOrElse(h) { Float.NaN }
                        val safePressure = if (!rawP.isNaN()) {
                            carryPressure = rawP
                            rawP
                        } else {
                            carryPressure
                        }
                        pArr[slot] = safePressure

                        val rawCape = ptCape.getOrElse(h) { Float.NaN }
                        cArr[slot] = if (rawCape.isNaN()) 0f else rawCape.coerceAtLeast(0f)

                        wmoArr[slot] = ptWmo.getOrElse(h) { 0 }
                    }
                    return true
                }

                var pointCount = 0
                if (firstToken == JsonToken.BEGIN_ARRAY) {
                    reader.beginArray()
                    while (reader.hasNext()) {
                        if (pointCount >= expectedPoints) return null
                        if (!processPointObject(pointCount)) return null
                        pointCount++
                    }
                    reader.endArray()
                } else {
                    if (expectedPoints != 1) return null
                    if (!processPointObject(0)) return null
                    pointCount = 1
                }

                if (pointCount != expectedPoints || hourlyTimes == null || hours <= 0) return null

                WeatherGridField(
                    rows = rows,
                    cols = cols,
                    southLat = bounds.south,
                    northLat = bounds.north,
                    westLon = bounds.west,
                    eastLon = bounds.east,
                    zoomLevel = bounds.zoom,
                    fetchEpochMs = fetchEpochMs,
                    hourlyTimesUtc = hourlyTimes!!,
                    windSpeedKmH = windSpeed!!,
                    windDirectionDeg = windDir!!,
                    windU = windU!!,
                    windV = windV!!,
                    windGustsKmH = windGusts!!,
                    temperatureC = temp!!,
                    precipitationMm = precip!!,
                    cloudCoverPct = clouds!!,
                    pressureHpa = pressure!!,
                    capeJkg = cape!!,
                    weatherCode = wmo!!,
                    pastHours = pastHours.coerceIn(0, (hours - 1).coerceAtLeast(0))
                )
            } catch (_: Exception) {
                null
            }
        }
    }
}
