package com.google.weatherapp.data.api

import android.graphics.BitmapFactory
import com.google.weatherapp.data.map.RainViewerRadarFrame
import com.google.weatherapp.data.map.WeatherTileSourceResolver
import com.google.weatherapp.data.model.MinutelyPrecipInterval
import com.google.weatherapp.data.model.PrecipitationNowcast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.roundToInt
import kotlin.math.tan

data class TilePixelCoord(
    val zoom: Int,
    val tileX: Int,
    val tileY: Int,
    val pixelX: Int,
    val pixelY: Int
)

/**
 * Pure JVM-testable 1-tile upwind optical-flow radar nowcaster using single 256x256
 * RainViewer Doppler tiles (~5 KB each, <2 ms CPU block-matching advection).
 */
object RadarNowcastEngine {

    private val TIME_FMT = DateTimeFormatter.ofPattern("HH:mm", Locale.US)

    fun latLonToTilePixel(
        latitude: Double,
        longitude: Double,
        zoom: Int = 6,
        tileSize: Int = 256
    ): TilePixelCoord {
        val clampedLat = latitude.coerceIn(-85.0, 85.0)
        val n = (1 shl zoom).toDouble()
        val xFloat = ((longitude + 180.0) / 360.0) * n
        val latRad = Math.toRadians(clampedLat)
        val yFloat = (1.0 - ln(tan(latRad) + 1.0 / cos(latRad)) / PI) / 2.0 * n
        val maxTile = (1 shl zoom) - 1
        val tileX = floor(xFloat).toInt().coerceIn(0, maxTile)
        val tileY = floor(yFloat).toInt().coerceIn(0, maxTile)
        val pixelX = ((xFloat - tileX) * tileSize).toInt().coerceIn(0, tileSize - 1)
        val pixelY = ((yFloat - tileY) * tileSize).toInt().coerceIn(0, tileSize - 1)
        return TilePixelCoord(zoom, tileX, tileY, pixelX, pixelY)
    }

    /**
     * Decodes a RainViewer scheme-2 ARGB pixel to approximate precipitation intensity (mm/h).
     */
    fun decodeRainViewerPixelMmH(argb: Int): Float {
        val alpha = (argb ushr 24) and 0xFF
        if (alpha < 35) return 0f
        val r = (argb ushr 16) and 0xFF
        val g = (argb ushr 8) and 0xFF
        val b = argb and 0xFF

        return when {
            r > 180 && b > 160 -> 36f
            r > 190 && g < 110 && b < 110 -> 26f
            r > 200 && g in 110..185 && b < 90 -> 14f
            r > 200 && g > 185 && b < 95 -> 8.5f
            g >= 145 && g >= r && g >= b -> 3.5f
            b >= 135 && r < 140 -> if (g > 150) 1.4f else 0.7f
            else -> 0.35f
        }
    }

    fun bitmapPixelsToRainGrid(pixels: IntArray): FloatArray =
        FloatArray(pixels.size) { decodeRainViewerPixelMmH(pixels[it]) }

    /**
     * Estimates local storm motion vector (vx, vy in pixels per frame step) via SAD block matching
     * over a local neighborhood around `(centerX, centerY)`. Returns `(0f, 0f)` when dry.
     */
    fun estimateMotionVector(
        prevGrid: FloatArray,
        currGrid: FloatArray,
        width: Int,
        height: Int,
        centerX: Int,
        centerY: Int,
        patchRadius: Int = 24,
        maxShift: Int = 10
    ): Pair<Float, Float> {
        if (width <= 0 || height <= 0 || prevGrid.size < width * height || currGrid.size < width * height) {
            return 0f to 0f
        }
        val xStart = (centerX - patchRadius).coerceIn(maxShift, (width - 1 - maxShift).coerceAtLeast(maxShift))
        val xEnd = (centerX + patchRadius).coerceIn(xStart, (width - 1 - maxShift).coerceAtLeast(xStart))
        val yStart = (centerY - patchRadius).coerceIn(maxShift, (height - 1 - maxShift).coerceAtLeast(maxShift))
        val yEnd = (centerY + patchRadius).coerceIn(yStart, (height - 1 - maxShift).coerceAtLeast(yStart))

        var activeWet = 0
        for (y in yStart..yEnd) {
            val row = y * width
            for (x in xStart..xEnd) {
                if (currGrid[row + x] >= 0.2f) activeWet++
            }
        }
        if (activeWet < 6) return 0f to 0f

        var bestSad = Float.MAX_VALUE
        var bestDx = 0
        var bestDy = 0

        for (dy in -maxShift..maxShift) {
            for (dx in -maxShift..maxShift) {
                var sad = 0f
                for (y in yStart..yEnd) {
                    val cRow = y * width
                    val pRow = (y - dy) * width
                    for (x in xStart..xEnd) {
                        sad += abs(currGrid[cRow + x] - prevGrid[pRow + (x - dx)])
                    }
                }
                // Slight prior favoring smaller displacements on flat/ambiguous rain shields
                val penalized = sad + (dx * dx + dy * dy) * 0.02f
                if (penalized < bestSad) {
                    bestSad = penalized
                    bestDx = dx
                    bestDy = dy
                }
            }
        }
        return bestDx.toFloat() to bestDy.toFloat()
    }

    /**
     * Advects upwind radar echoes across 0..60 minutes (10-min steps) over `(userX, userY)`,
     * optionally blending with RainViewer's published `nowcastGrids` when available.
     */
    fun projectUpwindNowcast(
        currGrid: FloatArray,
        width: Int,
        height: Int,
        userX: Int,
        userY: Int,
        vxPerFrame: Float,
        vyPerFrame: Float,
        nowcastGrids: List<FloatArray> = emptyList(),
        nowLocal: LocalDateTime = LocalDateTime.now(),
        stepMinutes: Int = 10
    ): PrecipitationNowcast? {
        if (width <= 0 || height <= 0 || currGrid.size < width * height) return null

        fun sampleNeighborhoodRate(grid: FloatArray, fx: Float, fy: Float): Float {
            val cx = fx.roundToInt().coerceIn(0, width - 1)
            val cy = fy.roundToInt().coerceIn(0, height - 1)
            var sum = 0f
            var maxV = 0f
            var count = 0
            for (oy in -1..1) {
                val sy = (cy + oy).coerceIn(0, height - 1)
                for (ox in -1..1) {
                    val sx = (cx + ox).coerceIn(0, width - 1)
                    val v = grid[sy * width + sx]
                    sum += v
                    if (v > maxV) maxV = v
                    count++
                }
            }
            val mean = if (count > 0) sum / count else 0f
            return mean * 0.6f + maxV * 0.4f
        }

        val intervals = ArrayList<MinutelyPrecipInterval>(7)
        val ratesMmH = ArrayList<Double>(7)
        for (step in 0..6) {
            val minuteOffset = step * stepMinutes
            val advected = sampleNeighborhoodRate(
                grid = currGrid,
                fx = userX - vxPerFrame * step,
                fy = userY - vyPerFrame * step
            )
            val blended = if (step > 0 && (step - 1) in nowcastGrids.indices) {
                val fcGrid = nowcastGrids[step - 1]
                if (fcGrid.size >= width * height) {
                    val nc = sampleNeighborhoodRate(fcGrid, userX.toFloat(), userY.toFloat())
                    (advected + nc) * 0.5f
                } else {
                    advected
                }
            } else {
                advected
            }
            val roundedRate = ((blended.coerceAtLeast(0f)) * 10.0).roundToInt() / 10.0
            val intervalMm = ((roundedRate * (stepMinutes / 60.0)) * 100.0).roundToInt() / 100.0
            val prob = when {
                roundedRate >= 2.0 -> 90
                roundedRate >= 0.5 -> 75
                roundedRate >= 0.2 -> 55
                else -> 10
            }
            val wmo = when {
                roundedRate >= 7.6 -> 65
                roundedRate >= 2.5 -> 63
                roundedRate >= 0.2 -> 61
                else -> 0
            }
            ratesMmH.add(roundedRate)
            intervals.add(
                MinutelyPrecipInterval(
                    minuteOffset = minuteOffset,
                    timeLabel = nowLocal.plusMinutes(minuteOffset.toLong()).format(TIME_FMT),
                    precipMm = intervalMm,
                    probabilityPercent = prob,
                    weatherCode = wmo
                )
            )
        }

        val maxRate = ratesMmH.maxOrNull() ?: 0.0
        if (maxRate < 0.15) return null

        val onsetIdx = ratesMmH.indexOfFirst { it >= 0.2 }.takeIf { it >= 0 }
        val onset = onsetIdx?.let { intervals[it].minuteOffset }
        val isWetNow = ratesMmH.first() >= 0.2
        val cessation = if (onsetIdx != null) {
            ((onsetIdx + 1)..ratesMmH.lastIndex)
                .firstOrNull { ratesMmH[it] < 0.15 }
                ?.let { intervals[it].minuteOffset }
        } else {
            null
        }
        val peakText = String.format(Locale.US, "%.1f mm/h", maxRate)
        val summary = when {
            isWetNow && cessation != null -> "Radar rain active now · easing in ~$cessation min"
            isWetNow -> "Radar rain active now · up to $peakText"
            onset != null -> "Radar echoes approaching in ~$onset min (~$peakText)"
            else -> "Light radar moisture detected nearby"
        }

        return PrecipitationNowcast(
            summaryText = summary,
            isPrecipitationImminent = true,
            nextPrecipitationOnsetMinutes = onset,
            maxRateMmH = maxRate,
            intervals = intervals,
            rainCessationMinutes = cessation,
            isHighRes15Min = true,
            headlineLabel = "LIVE RADAR NOWCAST",
            onsetRateMmH = onsetIdx?.let { ratesMmH[it] } ?: maxRate,
            precipitationLabel = "Rain"
        )
    }
}

class RadarNowcastClient(
    baseClient: OkHttpClient = ApiClient.okHttpClient
) {
    private val httpClient: OkHttpClient = baseClient.newBuilder()
        .connectTimeout(2500, TimeUnit.MILLISECONDS)
        .readTimeout(2500, TimeUnit.MILLISECONDS)
        .callTimeout(3000, TimeUnit.MILLISECONDS)
        .build()

    private val cacheLock = Any()
    private val tileCache = object : LinkedHashMap<String, CachedNowcast>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedNowcast>?): Boolean =
            size > 16
    }

    suspend fun fetchRadarNowcast(
        latitude: Double,
        longitude: Double,
        nowLocal: LocalDateTime = LocalDateTime.now()
    ): PrecipitationNowcast? = withContext(Dispatchers.IO) {
        val key = String.format(Locale.US, "%.1f,%.1f", latitude, longitude)
        val nowMs = System.currentTimeMillis()
        synchronized(cacheLock) {
            val cached = tileCache[key]
            if (cached != null && (nowMs - cached.fetchedAtMs) in 0..NOWCAST_CACHE_TTL_MS) {
                return@withContext cached.nowcast
            }
        }

        val frames = WeatherTileSourceResolver.fetchRainViewerRadarFrames()
        val pastFrames = frames.filter { !it.isNowcast }.takeLast(3)
        if (pastFrames.size < 2) return@withContext null
        val nowcastFrames = frames.filter { it.isNowcast }.take(3)

        val coord = RadarNowcastEngine.latLonToTilePixel(latitude, longitude, zoom = RADAR_ZOOM)
        val prevFrame = pastFrames[pastFrames.size - 2]
        val currFrame = pastFrames.last()

        val result = withTimeoutOrNull(2500L) {
            coroutineScope {
                val prevDef = async { fetchTileGrid(prevFrame, coord) }
                val currDef = async { fetchTileGrid(currFrame, coord) }
                val ncDefs = nowcastFrames.map { f -> async { fetchTileGrid(f, coord) } }

                val prevGrid = prevDef.await() ?: return@coroutineScope null
                val currGrid = currDef.await() ?: return@coroutineScope null
                val ncGrids = ncDefs.awaitAll().filterNotNull()

                val (vx, vy) = RadarNowcastEngine.estimateMotionVector(
                    prevGrid = prevGrid,
                    currGrid = currGrid,
                    width = TILE_SIZE,
                    height = TILE_SIZE,
                    centerX = coord.pixelX,
                    centerY = coord.pixelY
                )
                RadarNowcastEngine.projectUpwindNowcast(
                    currGrid = currGrid,
                    width = TILE_SIZE,
                    height = TILE_SIZE,
                    userX = coord.pixelX,
                    userY = coord.pixelY,
                    vxPerFrame = vx,
                    vyPerFrame = vy,
                    nowcastGrids = ncGrids,
                    nowLocal = nowLocal
                )
            }
        }

        synchronized(cacheLock) {
            tileCache[key] = CachedNowcast(nowMs, result)
        }
        result
    }

    private suspend fun fetchTileGrid(frame: RainViewerRadarFrame, coord: TilePixelCoord): FloatArray? {
        val url = "$RAINVIEWER_TILE_HOST${frame.path}/$TILE_SIZE/${coord.zoom}/${coord.tileX}/${coord.tileY}/2/1_1.png"
        return try {
            val req = Request.Builder().url(url).build()
            val bytes = httpClient.newCall(req).await().use { resp ->
                if (!resp.isSuccessful) return null
                resp.body?.bytes()
            } ?: return null
            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
            try {
                if (bmp.width != TILE_SIZE || bmp.height != TILE_SIZE) return null
                val pixels = IntArray(TILE_SIZE * TILE_SIZE)
                bmp.getPixels(pixels, 0, TILE_SIZE, 0, 0, TILE_SIZE, TILE_SIZE)
                RadarNowcastEngine.bitmapPixelsToRainGrid(pixels)
            } finally {
                bmp.recycle()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    private data class CachedNowcast(
        val fetchedAtMs: Long,
        val nowcast: PrecipitationNowcast?
    )

    companion object {
        private const val RADAR_ZOOM = 6
        private const val TILE_SIZE = 256
        private const val RAINVIEWER_TILE_HOST = "https://tilecache.rainviewer.com"
        private const val NOWCAST_CACHE_TTL_MS = 5L * 60L * 1000L
    }
}
