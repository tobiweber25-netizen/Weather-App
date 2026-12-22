package com.google.weatherapp.data.api

import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDateTime

class RadarNowcastEngineTest {

    @Test
    fun latLonToTilePixel_mapsCapeTownWithinValidTileBounds() {
        val coord = RadarNowcastEngine.latLonToTilePixel(-33.9249, 18.4241, zoom = 6)
        assertEquals(6, coord.zoom)
        assertTrue(coord.tileX in 0..63)
        assertTrue(coord.tileY in 0..63)
        assertTrue(coord.pixelX in 0..255)
        assertTrue(coord.pixelY in 0..255)
    }

    @Test
    fun decodeRainViewerPixelMmH_decodesTransparentAndIntensityTiers() {
        assertEquals(0f, RadarNowcastEngine.decodeRainViewerPixelMmH(0x00000000), 0.001f)
        val lightBlue = 0xFF38BDF8.toInt()
        val green = 0xFF22C55E.toInt()
        val red = 0xFFEF4444.toInt()
        val magenta = 0xFFE879F9.toInt()

        val rLight = RadarNowcastEngine.decodeRainViewerPixelMmH(lightBlue)
        val rGreen = RadarNowcastEngine.decodeRainViewerPixelMmH(green)
        val rRed = RadarNowcastEngine.decodeRainViewerPixelMmH(red)
        val rMagenta = RadarNowcastEngine.decodeRainViewerPixelMmH(magenta)

        assertTrue(rLight in 0.5f..2.0f)
        assertTrue(rGreen > rLight)
        assertTrue(rRed > rGreen)
        assertTrue(rMagenta > rRed)
    }

    @Test
    fun estimateMotionAndProjectUpwindNowcast_detectsApproachingSyntheticStorm() {
        val w = 64
        val h = 64
        val prev = FloatArray(w * h)
        val curr = FloatArray(w * h)

        fun stampBlob(grid: FloatArray, cx: Int, cy: Int) {
            for (dy in -4..4) {
                for (dx in -4..4) {
                    val distSq = dx * dx + dy * dy
                    if (distSq <= 16) {
                        val x = cx + dx
                        val y = cy + dy
                        if (x in 0 until w && y in 0 until h) {
                            grid[y * w + x] = 8.0f - distSq * 0.2f
                        }
                    }
                }
            }
        }

        // Storm moving East (+4 px/frame, 0 px/frame) toward user at (32, 32)
        stampBlob(prev, cx = 20, cy = 32)
        stampBlob(curr, cx = 24, cy = 32)

        val (vx, vy) = RadarNowcastEngine.estimateMotionVector(
            prevGrid = prev,
            currGrid = curr,
            width = w,
            height = h,
            centerX = 24,
            centerY = 32,
            patchRadius = 14,
            maxShift = 6
        )
        assertEquals(4f, vx, 0.5f)
        assertEquals(0f, vy, 0.5f)

        val nowcast = RadarNowcastEngine.projectUpwindNowcast(
            currGrid = curr,
            width = w,
            height = h,
            userX = 32,
            userY = 32,
            vxPerFrame = vx,
            vyPerFrame = vy,
            nowLocal = LocalDateTime.of(2026, 12, 17, 14, 0)
        )
        assertNotNull(nowcast)
        assertTrue(nowcast!!.isPrecipitationImminent)
        assertEquals("LIVE RADAR NOWCAST", nowcast.headlineLabel)
        assertNotNull(nowcast.nextPrecipitationOnsetMinutes)
        assertTrue("Blob 8px upwind at 4px/10m should arrive around 10–30m", nowcast.nextPrecipitationOnsetMinutes!! in 10..30)
        assertEquals(7, nowcast.intervals.size)
    }

    @Test
    fun estimateMotionAndProjectUpwindNowcast_returnsZeroAndNullOnDryFrames() {
        val dry = FloatArray(64 * 64)
        val (vx, vy) = RadarNowcastEngine.estimateMotionVector(dry, dry, 64, 64, 32, 32)
        assertEquals(0f, vx, 0.001f)
        assertEquals(0f, vy, 0.001f)
        assertNull(RadarNowcastEngine.projectUpwindNowcast(dry, 64, 64, 32, 32, 0f, 0f))
    }
}
