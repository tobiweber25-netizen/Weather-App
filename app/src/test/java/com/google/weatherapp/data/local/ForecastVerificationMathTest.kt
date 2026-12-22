package com.google.weatherapp.data.local

import com.google.weatherapp.data.repository.WeatherConsensus
import org.junit.Assert.*
import org.junit.Test

class ForecastVerificationMathTest {

    @Test
    fun tileKeyFor_coarsensCoordinatesToQuarterDegreeGrid() {
        val keyA = VerificationMath.tileKeyFor(-33.9249, 18.4241)
        val keyB = VerificationMath.tileKeyFor(-33.9001, 18.4500)
        assertEquals(keyA, keyB)
        assertEquals("-34.00,18.50", keyA)
    }

    @Test
    fun leadBucketFor_snapsToStandardBuckets() {
        assertEquals(6, VerificationMath.leadBucketFor(2))
        assertEquals(6, VerificationMath.leadBucketFor(10))
        assertEquals(24, VerificationMath.leadBucketFor(20))
        assertEquals(48, VerificationMath.leadBucketFor(44))
        assertEquals(72, VerificationMath.leadBucketFor(90))
    }

    @Test
    fun shrunkBiasC_shrinksTowardZeroAndClampsTo2Point5C() {
        assertEquals(0.0, VerificationMath.shrunkBiasC(2.0, sampleCount = 0), 1e-6)
        val smallSampleBias = VerificationMath.shrunkBiasC(2.0, sampleCount = 2, priorWeight = 6.0)
        val largeSampleBias = VerificationMath.shrunkBiasC(2.0, sampleCount = 30, priorWeight = 6.0)
        assertTrue(smallSampleBias in 0.0..largeSampleBias)
        assertEquals(2.5, VerificationMath.shrunkBiasC(8.0, sampleCount = 100), 1e-6)
        assertEquals(-2.5, VerificationMath.shrunkBiasC(-8.0, sampleCount = 100), 1e-6)
    }

    @Test
    fun computeAdaptiveMultipliers_favorsLowerMaeAndClampsBounds() {
        val stats = mapOf(
            "ecmwf_ifs" to ModelSkillStats("ecmwf_ifs", 24, ewmaMaeC = 0.7, ewmaBiasC = 0.1, ewmaBrier = 0.08, sampleCount = 20),
            "gfs_seamless" to ModelSkillStats("gfs_seamless", 24, ewmaMaeC = 3.2, ewmaBiasC = -1.2, ewmaBrier = 0.25, sampleCount = 20)
        )
        val mult = VerificationMath.computeAdaptiveMultipliers(stats)
        assertTrue(mult.getValue("ecmwf_ifs") > mult.getValue("gfs_seamless"))
        mult.values.forEach { m ->
            assertTrue("Multiplier $m must stay in [0.45, 1.85]", m in 0.45..1.85)
        }
    }

    @Test
    fun metarParser_selectsNearestStationAndDetectsRain() {
        val json = """
            [
              {"lat": -33.96, "lon": 18.60, "temp": 19.0, "wxString": "-RA"},
              {"lat": -34.40, "lon": 19.10, "temp": 15.0, "wxString": ""}
            ]
        """.trimIndent()
        val obs = MetarParser.parseNearestObservation(json, targetLat = -33.93, targetLon = 18.55)
        assertNotNull(obs)
        assertEquals(19.0, obs!!.first, 0.01)
        assertTrue(obs.second)
        assertNull(MetarParser.parseNearestObservation(json, targetLat = 0.0, targetLon = 0.0))
    }

    @Test
    fun weatherConsensus_appliesAdaptiveBiasAndMultipliers() {
        val temps = mapOf(
            WeatherConsensus.MODEL_ECMWF_IFS to 20.0,
            WeatherConsensus.MODEL_GFS to 24.0
        )
        val base = WeatherConsensus.blendConsensusTemperature(null, temps, leadHours = 24)!!
        val adjustments = AdaptiveModelAdjustments(
            weightMultipliers = mapOf(
                WeatherConsensus.MODEL_ECMWF_IFS to 1.8,
                WeatherConsensus.MODEL_GFS to 0.5
            ),
            tempBiasC = mapOf(
                WeatherConsensus.MODEL_ECMWF_IFS to -0.5,
                WeatherConsensus.MODEL_GFS to -2.0
            )
        )
        val adapted = WeatherConsensus.blendConsensusTemperature(
            googleTemp = null,
            modelTemps = temps,
            leadHours = 24,
            adaptiveAdjustments = adjustments
        )!!
        assertTrue("Adaptive bias & weighting should pull temperature lower ($adapted vs $base)", adapted < base)
    }
}
