package com.google.weatherapp.data

import com.google.gson.Gson
import com.google.weatherapp.data.model.*
import org.junit.Assert.*
import org.junit.Test

class WeatherCacheTest {

    @Test
    fun testWeatherDashboardDataSerializationAndDeserialization() {
        val dailyItem = DailyItem(
            dayLabel = "Tomorrow",
            dateText = "9/30",
            minTemp = 14,
            maxTemp = 28,
            rainProbability = 40,
            iconUri = "https://maps.gstatic.com/weather/v1/isolated_tstorms.png",
            conditionText = "Thunderstorms",
            morningWind = "AM: 14 km/h NW",
            afternoonWind = "PM: 22 km/h SE",
            fullDateString = "Wednesday, Sep 30",
            feelsLikeMaxTemp = 29,
            feelsLikeMinTemp = 13,
            precipitationMm = 4.2,
            uvIndex = 7,
            uvCategory = "High",
            humidityPercent = 65,
            thunderstormProbability = 55,
            cloudCoverPercent = 40,
            sunriseTime = "06:12",
            sunsetTime = "18:05",
            dayConditionText = "Isolated Thunderstorms",
            dayIconUri = "day_uri",
            nightConditionText = "Scattered Showers",
            nightIconUri = "night_uri",
            dayWindSpeedKmH = 14,
            dayWindDirection = "NW",
            nightWindSpeedKmH = 22,
            nightWindDirection = "SE"
        )

        val sample = WeatherDashboardData(
            hero = HeroWeather(25, 26, 28, 14, "Mostly Sunny", "uri", true, "Johannesburg", SkyThemeType.CLEAR_DAY),
            alert = SevereAlertInfo(SeverityRiskLevel.LOW, 10, "Title", "Subtitle", false),
            hourlyList = emptyList(),
            dailyList = listOf(dailyItem),
            telemetry = BentoTelemetry(10, "N", 15, 0.0, 5, "Moderate", 50, 10, 1010, "06:00", "18:00")
        )

        val gson = Gson()
        val json = gson.toJson(sample)
        val deserialized = gson.fromJson(json, WeatherDashboardData::class.java)

        assertNotNull("Deserialized data must not be null", deserialized)
        assertEquals(sample.hero.tempDegrees, deserialized.hero.tempDegrees)
        assertEquals(sample.hero.locationName, deserialized.hero.locationName)
        assertEquals(1, deserialized.dailyList.size)

        val deserializedDaily = deserialized.dailyList.first()
        assertEquals(dailyItem.dayLabel, deserializedDaily.dayLabel)
        assertEquals(dailyItem.dateText, deserializedDaily.dateText)
        assertEquals(dailyItem.maxTemp, deserializedDaily.maxTemp)
        assertEquals(dailyItem.minTemp, deserializedDaily.minTemp)
        assertEquals(dailyItem.feelsLikeMaxTemp, deserializedDaily.feelsLikeMaxTemp)
        assertEquals(dailyItem.precipitationMm, deserializedDaily.precipitationMm, 0.001)
        assertEquals(dailyItem.uvIndex, deserializedDaily.uvIndex)
        assertEquals(dailyItem.uvCategory, deserializedDaily.uvCategory)
        assertEquals(dailyItem.thunderstormProbability, deserializedDaily.thunderstormProbability)
        assertEquals(dailyItem.sunriseTime, deserializedDaily.sunriseTime)
        assertEquals(dailyItem.sunsetTime, deserializedDaily.sunsetTime)
        assertEquals(dailyItem.dayConditionText, deserializedDaily.dayConditionText)
        assertEquals(dailyItem.nightConditionText, deserializedDaily.nightConditionText)
        assertNotNull(deserializedDaily.hourlyForecast)
        assertEquals(dailyItem.hourlyList.size, deserializedDaily.hourlyList.size)
    }

    @Test
    fun testLegacyDailyItemDeserializationWithMissingFields() {
        // Simulates old cache JSON without newly added fields
        val legacyJson = """
            {
                "dayLabel": "Friday",
                "dateText": "10/02",
                "minTemp": 12,
                "maxTemp": 24,
                "rainProbability": 10,
                "conditionText": "Sunny",
                "morningWind": "AM: 8 km/h S",
                "afternoonWind": "PM: 10 km/h SW"
            }
        """.trimIndent()

        val gson = Gson()
        val daily = gson.fromJson(legacyJson, DailyItem::class.java)

        assertNotNull(daily)
        assertEquals("Friday", daily.dayLabel)
        assertEquals("10/02", daily.dateText)
        assertEquals(12, daily.minTemp)
        assertEquals(24, daily.maxTemp)
        assertEquals(10, daily.rainProbability)
        assertEquals("Sunny", daily.conditionText)
        assertEquals("AM: 8 km/h S", daily.morningWind)
        assertEquals("PM: 10 km/h SW", daily.afternoonWind)
        // Default fields should be handled gracefully
        assertNull(daily.feelsLikeMaxTemp)
        assertNull(daily.feelsLikeMinTemp)
        assertEquals(0.0, daily.precipitationMm, 0.001)
        assertEquals(0, daily.uvIndex)
        assertTrue(daily.hourlyForecast.isNullOrEmpty())
    }

    @Test
    fun testCardinalDirectionParsingAndDegreesConversion() {
        assertEquals("N", com.google.weatherapp.data.repository.WeatherMapper.parseCardinal("NORTH"))
        assertEquals("ENE", com.google.weatherapp.data.repository.WeatherMapper.parseCardinal("EAST_NORTHEAST"))
        assertEquals("SW", com.google.weatherapp.data.repository.WeatherMapper.parseCardinal("SOUTH_WEST"))
        assertEquals("NNW", com.google.weatherapp.data.repository.WeatherMapper.parseCardinal("NORTH_NORTHWEST"))
        assertEquals("—", com.google.weatherapp.data.repository.WeatherMapper.parseCardinal(null))

        assertEquals("N", com.google.weatherapp.data.repository.WeatherMapper.degreesToCardinal(0))
        assertEquals("NE", com.google.weatherapp.data.repository.WeatherMapper.degreesToCardinal(45))
        assertEquals("E", com.google.weatherapp.data.repository.WeatherMapper.degreesToCardinal(90))
        assertEquals("SSE", com.google.weatherapp.data.repository.WeatherMapper.degreesToCardinal(157))
        assertEquals("S", com.google.weatherapp.data.repository.WeatherMapper.degreesToCardinal(180))
        assertEquals("WNW", com.google.weatherapp.data.repository.WeatherMapper.degreesToCardinal(292))
        assertEquals("N", com.google.weatherapp.data.repository.WeatherMapper.degreesToCardinal(360))

        assertEquals(0, com.google.weatherapp.data.repository.WeatherMapper.cardinalToDegrees("NORTH"))
        assertEquals(68, com.google.weatherapp.data.repository.WeatherMapper.cardinalToDegrees("ENE"))
        assertEquals(180, com.google.weatherapp.data.repository.WeatherMapper.cardinalToDegrees("S"))
    }

    @Test
    fun testBentoTelemetryNewFieldsSerialization() {
        val telemetry = BentoTelemetry(
            windSpeedKmH = 18,
            windDirection = "ENE",
            windDegrees = 68,
            windGustKmH = 26,
            precipitationMm = 1.2,
            uvIndex = 8,
            maxUvIndex = 9,
            uvCategory = "Very High",
            humidityPercent = 45,
            dewPointDegrees = 11,
            pressureHpa = 1018,
            sunriseTime = "06:14",
            sunsetTime = "18:22"
        )
        val gson = Gson()
        val json = gson.toJson(telemetry)
        val deserialized = gson.fromJson(json, BentoTelemetry::class.java)

        assertEquals(68, deserialized.windDegrees)
        assertEquals(9, deserialized.maxUvIndex)
        assertEquals("ENE", deserialized.windDirection)
    }

    @Test
    fun testRegionalModelResolution() {
        val repo = com.google.weatherapp.data.repository.WeatherRepository()
        assertEquals("gfs_seamless", repo.resolveBestRegionalModels(40.7128, -74.0060))
        assertEquals("icon_seamless", repo.resolveBestRegionalModels(48.137, 11.575))
        assertEquals("meteofrance_seamless", repo.resolveBestRegionalModels(48.8566, 2.3522))
        assertEquals("jma_seamless", repo.resolveBestRegionalModels(35.6762, 139.6503))
        assertEquals("ukmo_seamless", repo.resolveBestRegionalModels(51.5074, -0.1278))
        assertEquals("bom_access_global", repo.resolveBestRegionalModels(-33.8688, 151.2093))
        assertEquals("best_match", repo.resolveBestRegionalModels(-26.2041, 28.0473))
    }

    @Test
    fun testPrecipitationNowcastParsing() {
        val minutely = com.google.weatherapp.data.api.OpenMeteoMinutely15(
            time = listOf("2026-10-21T14:30", "2026-10-21T14:45", "2026-10-21T15:00", "2026-10-21T15:15"),
            precipitation = listOf(0.0, 0.4, 1.2, 0.2),
            precipitationProbability = listOf(10, 60, 85, 40),
            weatherCode = listOf(0, 61, 63, 61)
        )
        val nowcast = com.google.weatherapp.data.repository.WeatherMapper.parsePrecipitationNowcast(
            minutely,
            java.time.ZoneId.of("UTC"),
            referenceNow = java.time.LocalDateTime.parse("2026-10-21T14:15")
        )
        assertNotNull(nowcast)
        assertTrue(nowcast!!.isPrecipitationImminent)
        // Open-Meteo 14:45 label covers [14:30..14:45), which starts 15 min after 14:15
        assertEquals(15, nowcast.nextPrecipitationOnsetMinutes)
        assertEquals(4.8, nowcast.maxRateMmH, 0.1) // 1.2 mm in 15m = 4.8 mm/h
        assertTrue(nowcast.summaryText.contains("Rain starting in ~15 min"))
    }

    @Test
    fun testEnsembleDispersionComputation() {
        // High consensus case: Google and OpenMeteo very close
        val tight = com.google.weatherapp.data.repository.WeatherMapper.computeEnsembleDispersion(
            currentTemp = 20,
            gTemp = 20.2,
            omTemp = 19.8,
            gHigh = 24.0,
            omHigh = 24.2,
            gPop = 20,
            omPop = 22
        )
        assertTrue(tight.confidencePercent >= 90)
        assertEquals("High Agreement", tight.confidenceTier)
        assertEquals(19, tight.p10Temp)
        assertEquals(21, tight.p90Temp)

        // Divergence case: 3.5°C gap between convective and global
        val loose = com.google.weatherapp.data.repository.WeatherMapper.computeEnsembleDispersion(
            currentTemp = 18,
            gTemp = 20.0,
            omTemp = 16.5,
            gHigh = 24.0,
            omHigh = 19.0,
            gPop = 80,
            omPop = 20
        )
        assertTrue(loose.confidencePercent < 75)
        assertEquals("High Uncertainty", loose.confidenceTier)
        assertTrue(loose.modelSpreadDegrees >= 3.0)
    }

    @Test
    fun testNetworkStatusHelperCaptivePortalRequiresValidatedCapability() {
        assertFalse(
            "Captive portal (INTERNET without VALIDATED) must be treated as offline",
            com.google.weatherapp.data.local.NetworkStatusHelper.evaluateCapabilities(
                hasInternet = true,
                hasValidated = false
            )
        )
        assertFalse(
            com.google.weatherapp.data.local.NetworkStatusHelper.evaluateCapabilities(
                hasInternet = false,
                hasValidated = true
            )
        )
        assertTrue(
            com.google.weatherapp.data.local.NetworkStatusHelper.evaluateCapabilities(
                hasInternet = true,
                hasValidated = true
            )
        )
    }

    @Test
    fun testWeatherLocalDataSourceFileCacheSharedLruAndClearCache() {
        val tempCacheDir = java.nio.file.Files.createTempDirectory("weather_cache_test").toFile()
        try {
            val sharedPrefsMap = java.util.concurrent.ConcurrentHashMap<String, Any>()
            val sharedPrefs = object : android.content.SharedPreferences {
                override fun getAll(): MutableMap<String, *> = HashMap(sharedPrefsMap)
                override fun getString(key: String?, defValue: String?): String? = sharedPrefsMap[key] as? String ?: defValue
                override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = defValues
                override fun getInt(key: String?, defValue: Int): Int = sharedPrefsMap[key] as? Int ?: defValue
                override fun getLong(key: String?, defValue: Long): Long = sharedPrefsMap[key] as? Long ?: defValue
                override fun getFloat(key: String?, defValue: Float): Float = sharedPrefsMap[key] as? Float ?: defValue
                override fun getBoolean(key: String?, defValue: Boolean): Boolean = sharedPrefsMap[key] as? Boolean ?: defValue
                override fun contains(key: String?): Boolean = sharedPrefsMap.containsKey(key)
                override fun edit(): android.content.SharedPreferences.Editor = object : android.content.SharedPreferences.Editor {
                    private val updates = LinkedHashMap<String, Any?>()
                    private var clearAll = false
                    override fun putString(key: String?, value: String?) = apply { if (key != null) updates[key] = value }
                    override fun putStringSet(key: String?, values: MutableSet<String>?) = apply { if (key != null) updates[key] = values }
                    override fun putInt(key: String?, value: Int) = apply { if (key != null) updates[key] = value }
                    override fun putLong(key: String?, value: Long) = apply { if (key != null) updates[key] = value }
                    override fun putFloat(key: String?, value: Float) = apply { if (key != null) updates[key] = value }
                    override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) updates[key] = value }
                    override fun remove(key: String?) = apply { if (key != null) updates[key] = null }
                    override fun clear() = apply { clearAll = true }
                    override fun commit(): Boolean { apply(); return true }
                    override fun apply() {
                        if (clearAll) sharedPrefsMap.clear()
                        updates.forEach { (k, v) -> if (v == null) sharedPrefsMap.remove(k) else sharedPrefsMap[k] = v }
                    }
                }
                override fun registerOnSharedPreferenceChangeListener(listener: android.content.SharedPreferences.OnSharedPreferenceChangeListener?) {}
                override fun unregisterOnSharedPreferenceChangeListener(listener: android.content.SharedPreferences.OnSharedPreferenceChangeListener?) {}
            }

            val context = object : android.content.ContextWrapper(null) {
                override fun getApplicationContext(): android.content.Context = this
                override fun getCacheDir(): java.io.File = tempCacheDir
                override fun getSharedPreferences(name: String?, mode: Int): android.content.SharedPreferences = sharedPrefs
            }

            val today = java.time.LocalDate.now(java.time.ZoneId.of("Europe/London"))
            val todayStr = "${today.monthValue}/${today.dayOfMonth}"
            val london = SavedLocation("London", "England", "United Kingdom", 51.5074, -0.1278, timezone = "Europe/London")
            val dashboard = WeatherDashboardData(
                hero = HeroWeather(16, 15, 19, 11, "Clear", null, true, "London", SkyThemeType.CLEAR_DAY, lastUpdatedEpochMs = System.currentTimeMillis()),
                alert = SevereAlertInfo(SeverityRiskLevel.LOW, 0, "", "", false),
                hourlyList = emptyList(),
                dailyList = listOf(DailyItem("Today", todayStr, 11, 19, 0, null, "Clear", "", "")),
                telemetry = BentoTelemetry(10, "W", 15, 0.0, 2, "Low", 60, 8, 1016, "06:00", "18:00"),
                timezone = "Europe/London",
                latitude = london.latitude,
                longitude = london.longitude
            )

            val instance1 = com.google.weatherapp.data.local.WeatherLocalDataSource(context)
            instance1.saveWeather(dashboard, targetLocation = london, updateActiveSlot = true)
            instance1.saveDeviceWeather(dashboard.copy(hero = dashboard.hero.copy(locationName = "GPS Spot")))

            // Heavy JSON blobs must live in cacheDir/weather_cache, NOT in SharedPreferences
            val cacheDir = instance1.weatherCacheDirectory()!!
            assertTrue(cacheDir.exists())
            val files = cacheDir.listFiles()?.map { it.name }.orEmpty()
            assertTrue("Expected per-city loc_*.json file", files.any { it.startsWith("loc_") && it.endsWith(".json") })
            assertTrue("Expected device_weather.json", "device_weather.json" in files)
            assertNull(sharedPrefs.getString("cached_weather_location_map_json", null))
            assertNull(sharedPrefs.getString("cached_weather_json", null))
            assertNull(sharedPrefs.getString("device_weather_json", null))
            assertNotNull(sharedPrefs.getString("cached_weather_location_index_json", null))

            // Delete per-city disk file; a second WeatherLocalDataSource instance must still hit shared LRU
            cacheDir.listFiles()?.filter { it.name.startsWith("loc_") }?.forEach { it.delete() }
            val instance2 = com.google.weatherapp.data.local.WeatherLocalDataSource(context)
            val fromSharedLru = instance2.getCachedWeatherForLocation(london)
            assertNotNull("Second instance must share in-memory LRU cache", fromSharedLru)
            assertEquals("London", fromSharedLru?.hero?.locationName)
            assertEquals("GPS Spot", instance2.getDeviceWeather()?.hero?.locationName)

            // clearCache() must remove all files, LRU entries, AND device weather
            instance2.clearCache()
            assertTrue(cacheDir.listFiles().isNullOrEmpty())
            assertNull(instance2.getCachedWeatherForLocation(london))
            assertNull(instance2.getDeviceWeather())
            assertNull(instance2.getLatestCachedWeatherIgnoringTtl())
        } finally {
            tempCacheDir.deleteRecursively()
        }
    }
}
