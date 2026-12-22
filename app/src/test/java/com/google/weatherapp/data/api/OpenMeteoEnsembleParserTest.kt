package com.google.weatherapp.data.api

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import org.junit.Assert.*
import org.junit.Test

class OpenMeteoEnsembleParserTest {

    @Test
    fun parse_computes80PlusMemberPercentilesPrecipProbAndDailyConfidence() {
        val hourly = JsonObject()
        val timeArr = JsonArray()
        for (day in 1..2) {
            for (h in 0 until 24) {
                timeArr.add(String.format("2026-12-%02dT%02d:00", day, h))
            }
        }
        hourly.add("time", timeArr)

        // 82 members spanning 10.0°C .. 26.2°C evenly on day 1, and wider spread on day 2
        val totalMembers = 82
        for (m in 0 until totalMembers) {
            val tArr = JsonArray()
            val pArr = JsonArray()
            for (day in 1..2) {
                for (h in 0 until 24) {
                    val diurnal = if (h in 10..16) 6.0 else 0.0
                    val spread = if (day == 1) (m - 41) * 0.05 else (m - 41) * 0.25
                    tArr.add(18.0 + diurnal + spread)
                    val rainMm = if (day == 1 && h == 12 && m < 20) 0.8 else if (day == 2 && h == 14 && m < 60) 1.5 else 0.0
                    pArr.add(rainMm)
                }
            }
            hourly.add("temperature_2m_member${m.toString().padStart(2, '0')}", tArr)
            hourly.add("precipitation_member${m.toString().padStart(2, '0')}", pArr)
        }

        val root = JsonObject().apply { add("hourly", hourly) }
        val parsed = OpenMeteoEnsembleParser.parse(root)
        assertNotNull(parsed)
        assertEquals(82, parsed!!.totalMembers)

        val day1Hour = parsed.hourlyByTime["2026-12-01T12:00"]
        assertNotNull(day1Hour)
        assertEquals(82, day1Hour!!.memberCount)
        assertTrue(day1Hour.p10TempC < day1Hour.p50TempC)
        assertTrue(day1Hour.p50TempC < day1Hour.p90TempC)
        assertEquals(24, day1Hour.precipProbPercent) // 20 / 82 ≈ 24%

        val day1 = parsed.dailyByDate["2026-12-01"]
        val day2 = parsed.dailyByDate["2026-12-02"]
        assertNotNull(day1)
        assertNotNull(day2)
        assertTrue("Tighter day 1 ensemble must have higher confidence than wider day 2", day1!!.confidencePercent > day2!!.confidencePercent)
        assertTrue("Day 2 spread must exceed day 1 spread", day2.spreadDegrees > day1.spreadDegrees)
        assertEquals(24, day1.precipProbPercent)
        assertEquals(73, day2.precipProbPercent) // 60 / 82 ≈ 73%
    }

    @Test
    fun parse_returnsNullForMissingHourlyOrEmptyMembers() {
        assertNull(OpenMeteoEnsembleParser.parse(null))
        assertNull(OpenMeteoEnsembleParser.parse(JsonObject()))
        val emptyHourly = JsonObject().apply {
            add("hourly", JsonObject().apply {
                add("time", JsonArray().apply { add("2026-12-01T00:00") })
            })
        }
        assertNull(OpenMeteoEnsembleParser.parse(emptyHourly))
    }
}
