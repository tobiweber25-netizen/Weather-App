package com.google.weatherapp.data.local

import android.content.Context
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.google.weatherapp.data.model.SavedLocation
import com.google.weatherapp.data.model.WeatherDashboardData
import com.google.weatherapp.data.repository.LocationSearchEngine
import com.google.weatherapp.data.repository.WeatherMapper
import java.io.File
import java.security.MessageDigest
import java.time.ZonedDateTime
import java.util.Locale

class WeatherLocalDataSource(
    context: Context,
    private val gson: Gson = Gson()
) {
    private val appContext: Context = context.applicationContext ?: context
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val cacheDir: File? = runCatching {
        appContext.cacheDir?.let { File(it, WEATHER_CACHE_DIR) }
    }.getOrNull()
    private val namespaceKey: String = runCatching {
        cacheDir?.canonicalPath
    }.getOrNull() ?: "prefs_${System.identityHashCode(prefs)}"

    private val namespace: CacheNamespaceState
        get() = synchronized(NAMESPACES_LOCK) {
            namespaces.getOrPut(namespaceKey) { CacheNamespaceState() }
        }

    internal data class CachedWeatherEntry(
        val timestampMs: Long,
        val data: WeatherDashboardData
    )

    private class CacheNamespaceState {
        val lock = Any()
        val lru = object : LinkedHashMap<String, CachedWeatherEntry>(MAX_CACHED_LOCATIONS, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedWeatherEntry>?): Boolean {
                return size > MAX_CACHED_LOCATIONS
            }
        }
        var activeWeather: WeatherDashboardData? = null
        var deviceWeather: CachedWeatherEntry? = null
        var memoizedRawMapJson: String? = null
        var memoizedLocationMap: Map<String, CachedWeatherEntry> = emptyMap()
    }

    internal fun weatherCacheDirectory(): File? = cacheDir

    fun getCachedWeather(
        maxAgeMs: Long = 30 * 60 * 1000L,
        latitude: Double? = null,
        longitude: Double? = null
    ): WeatherDashboardData? {
        val expectedKey = currentLocationKey(latitude, longitude)
        if (expectedKey != null) {
            getCachedWeatherForKey(expectedKey, maxAgeMs)?.let { return it }
        }

        // Active/legacy single-slot fallback (strictly verified for location match, TTL, and local date)
        val timestamp = prefs.getLong(KEY_CACHE_TIMESTAMP, 0L)
        val now = System.currentTimeMillis()
        if (timestamp == 0L || (now - timestamp) !in 0..maxAgeMs) {
            return null
        }
        val cachedLoc = prefs.getString(KEY_CACHE_LOCATION, null)
        if (expectedKey != null) {
            if (cachedLoc != expectedKey) return null
        } else {
            if (cachedLoc == null || (!cachedLoc.startsWith("gps_") && cachedLoc != "gps")) return null
        }
        val data = getLatestCachedWeatherIgnoringTtl() ?: return null
        return validateFreshForLocalDate(data)
    }

    /**
     * Reads a cached forecast for a specific city or GPS slot (used for instant horizontal swiping).
     * Never serves weather belonging to a different location or a different calendar day.
     */
    fun getCachedWeatherForLocation(
        location: SavedLocation?,
        gpsLatitude: Double? = null,
        gpsLongitude: Double? = null,
        maxAgeMs: Long = 30 * 60 * 1000L
    ): WeatherDashboardData? {
        val key = locationKeyFor(location, gpsLatitude, gpsLongitude) ?: return null
        return getCachedWeatherForKey(key, maxAgeMs)
    }

    private fun getCachedWeatherForKey(key: String, maxAgeMs: Long): WeatherDashboardData? {
        val now = System.currentTimeMillis()
        val ns = namespace
        val entry = synchronized(ns.lock) {
            if (cacheDir != null) {
                ns.lru[key]?.let { return@synchronized it }
                val index = loadIndexLocked(ns)
                val ts = index[key]
                if (ts != null && (ts == 0L || (now - ts) !in 0..maxAgeMs)) {
                    return@synchronized null
                }
                val fromFile = readEntryFile(locFileFor(cacheDir, key))
                if (fromFile != null) {
                    ns.lru[key] = fromFile
                    return@synchronized fromFile
                }
                val legacy = loadLegacyLocationCacheMapLocked(ns)[key]
                if (legacy != null) {
                    ns.lru[key] = legacy
                }
                legacy
            } else {
                loadLegacyLocationCacheMapLocked(ns)[key]
            }
        } ?: return null
        if (entry.timestampMs == 0L || (now - entry.timestampMs) !in 0..maxAgeMs) {
            return null
        }
        return validateFreshForLocalDate(entry.data)
    }

    /**
     * Reads and validates all fresh location cache entries.
     */
    fun getAllCachedWeatherEntries(maxAgeMs: Long = 30 * 60 * 1000L): Map<String, WeatherDashboardData> {
        val now = System.currentTimeMillis()
        val ns = namespace
        val rawMap = synchronized(ns.lock) {
            loadAllEntriesLocked(ns)
        }
        if (rawMap.isEmpty()) return emptyMap()
        val result = LinkedHashMap<String, WeatherDashboardData>(rawMap.size)
        rawMap.forEach { (key, entry) ->
            if (entry.timestampMs != 0L && (now - entry.timestampMs) in 0..maxAgeMs) {
                val fresh = validateFreshForLocalDate(entry.data)
                if (fresh != null) {
                    result[key] = fresh
                }
            }
        }
        return result
    }

    /**
     * Reads all cached entries that can still be projected forward to today's date (up to 10 days offline).
     * Fresh entries within [freshMaxAgeMs] are returned live; older entries are projected via
     * [OfflineForecastProjector] so offline startup works instantly without errors.
     */
    fun getAllOfflineWeatherEntries(
        nowEpochMs: Long = System.currentTimeMillis(),
        freshMaxAgeMs: Long = 30 * 60 * 1000L
    ): Map<String, WeatherDashboardData> {
        val ns = namespace
        val rawMap = synchronized(ns.lock) {
            loadAllEntriesLocked(ns)
        }
        if (rawMap.isEmpty()) return emptyMap()
        val result = LinkedHashMap<String, WeatherDashboardData>(rawMap.size)
        rawMap.forEach { (key, entry) ->
            val isFresh = entry.timestampMs != 0L && (nowEpochMs - entry.timestampMs) in 0..freshMaxAgeMs
            val freshValid = if (isFresh) validateFreshForLocalDate(entry.data) else null
            if (freshValid != null) {
                result[key] = freshValid
            } else {
                val projected = OfflineForecastProjector.projectForOfflineUse(entry.data, nowEpochMs)
                if (projected != null) {
                    result[key] = projected
                }
            }
        }
        return result
    }

    /**
     * Reads a saved forecast for a location for offline use (up to 10 days old), projecting it
     * forward to today's date and current local hour. For GPS pages, falls back to the last
     * saved device weather even if the user has traveled more than 1 km while offline.
     */
    fun getOfflineWeatherForLocation(
        location: SavedLocation?,
        gpsLatitude: Double? = null,
        gpsLongitude: Double? = null,
        nowEpochMs: Long = System.currentTimeMillis()
    ): WeatherDashboardData? {
        val ns = namespace
        val exactKey = locationKeyFor(location, gpsLatitude, gpsLongitude)
        if (exactKey != null) {
            val exactEntry = synchronized(ns.lock) {
                if (cacheDir != null) {
                    ns.lru[exactKey]
                        ?: readEntryFile(locFileFor(cacheDir, exactKey))?.also { ns.lru[exactKey] = it }
                        ?: loadLegacyLocationCacheMapLocked(ns)[exactKey]
                } else {
                    loadLegacyLocationCacheMapLocked(ns)[exactKey]
                }
            }
            exactEntry?.data?.let { data ->
                OfflineForecastProjector.projectForOfflineUse(data, nowEpochMs)?.let { return it }
            }
        }

        if (location == null || location.isCurrentGps) {
            getDeviceWeather(maxAgeMs = Long.MAX_VALUE, now = nowEpochMs)?.let { deviceData ->
                OfflineForecastProjector.projectForOfflineUse(deviceData, nowEpochMs)?.let { return it }
            }
            // Fall back to the most recent cached GPS slot if available
            val rawMap = synchronized(ns.lock) {
                loadAllEntriesLocked(ns)
            }
            val latestGps = rawMap.entries
                .filter { it.key == "gps" || it.key.startsWith("gps_") }
                .maxByOrNull { it.value.timestampMs }
                ?.value?.data
            if (latestGps != null) {
                OfflineForecastProjector.projectForOfflineUse(latestGps, nowEpochMs)?.let { return it }
            }
        }
        return null
    }

    fun getCachedTimestampsByKey(): Map<String, Long> {
        val ns = namespace
        val result = LinkedHashMap<String, Long>()
        synchronized(ns.lock) {
            if (cacheDir != null) {
                val index = loadIndexLocked(ns)
                if (index.isNotEmpty()) {
                    index.forEach { (key, ts) ->
                        if (ts > 0L) result[key] = ts
                    }
                } else {
                    loadLegacyLocationCacheMapLocked(ns).forEach { (key, entry) ->
                        if (entry.timestampMs > 0L) result[key] = entry.timestampMs
                    }
                }
            } else {
                loadLegacyLocationCacheMapLocked(ns).forEach { (key, entry) ->
                    if (entry.timestampMs > 0L) result[key] = entry.timestampMs
                }
            }
        }
        val deviceTs = prefs.getLong(KEY_DEVICE_WEATHER_TIMESTAMP, 0L)
        if (deviceTs > 0L) {
            result["gps"] = maxOf(result["gps"] ?: 0L, deviceTs)
        }
        return result
    }

    fun getDashboardSectionOrder(): List<String>? {
        val raw = prefs.getString(KEY_DASHBOARD_SECTION_ORDER, null) ?: return null
        return raw.split(",").map { it.trim() }.filter { it.isNotEmpty() }.takeIf { it.isNotEmpty() }
    }

    fun saveDashboardSectionOrder(order: List<String>) {
        try {
            prefs.edit().putString(KEY_DASHBOARD_SECTION_ORDER, order.joinToString(",")).apply()
        } catch (_: Exception) {
            // Ignore write failure
        }
    }

    internal fun validateFreshForLocalDate(
        data: WeatherDashboardData?,
        referenceNow: ZonedDateTime? = null
    ): WeatherDashboardData? {
        if (data == null || data.dailyList.isEmpty()) return null
        val firstDaily = data.dailyList.firstOrNull()
        if (firstDaily != null && firstDaily.dateText.isNotBlank()) {
            val zoneId = WeatherMapper.resolveZoneId(data.timezone)
            val nowZoned = referenceNow?.withZoneSameInstant(zoneId) ?: ZonedDateTime.now(zoneId)
            val nowLocalDate = nowZoned.toLocalDate()
            val updatedAtMs = data.hero.lastUpdatedEpochMs
            if (WeatherMapper.matchesDailyItemDate(firstDaily, nowLocalDate, updatedAtMs, zoneId)) {
                return data
            }
            // Between 00:00 and 06:59 local time, Google's 07:00–07:00 meteorological day may
            // start on yesterday with today immediately following; treat that as fresh until 07:00.
            val yesterday = nowLocalDate.minusDays(1)
            val isValidEarlyMorningMetDay = nowZoned.hour < 7 &&
                WeatherMapper.matchesDailyItemDate(firstDaily, yesterday, updatedAtMs, zoneId) &&
                data.dailyList.any { WeatherMapper.matchesDailyItemDate(it, nowLocalDate, updatedAtMs, zoneId) }
            if (!isValidEarlyMorningMetDay) {
                return null
            }
        }
        return data
    }

    fun getLatestCachedWeatherIgnoringTtl(): WeatherDashboardData? {
        val ns = namespace
        synchronized(ns.lock) {
            if (cacheDir != null) {
                ns.activeWeather?.let { return it }
                readDataFile(activeWeatherFile(cacheDir))?.let {
                    ns.activeWeather = it
                    return it
                }
            }
        }
        val json = prefs.getString(KEY_CACHED_WEATHER, null) ?: return null
        return try {
            gson.fromJson(json, WeatherDashboardData::class.java)?.also { parsed ->
                if (cacheDir != null) {
                    synchronized(ns.lock) { ns.activeWeather = parsed }
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Reads the latest cached forecast that actually belongs to the currently active location
     * (either the selected custom city or the device's GPS location), ignoring TTL for offline
     * widget rendering. Never substitutes a different city when the active slot lags behind.
     */
    fun getLatestCachedWeatherForActiveLocation(): WeatherDashboardData? {
        val activeCustom = getSelectedCustomLocation()
        val cachedLoc = prefs.getString(KEY_CACHE_LOCATION, null)
        return if (activeCustom != null && !activeCustom.isCurrentGps) {
            val expectedKey = customLocationKey(activeCustom.latitude, activeCustom.longitude)
            if (cachedLoc == expectedKey) {
                getLatestCachedWeatherIgnoringTtl()
            } else {
                val ns = namespace
                synchronized(ns.lock) {
                    if (cacheDir != null) {
                        ns.lru[expectedKey]?.data
                            ?: readEntryFile(locFileFor(cacheDir, expectedKey))?.also { ns.lru[expectedKey] = it }?.data
                            ?: loadLegacyLocationCacheMapLocked(ns)[expectedKey]?.data
                    } else {
                        loadLegacyLocationCacheMapLocked(ns)[expectedKey]?.data
                    }
                } ?: if (cachedLoc == null) getLatestCachedWeatherIgnoringTtl() else null
            }
        } else {
            if (cachedLoc == "gps" || cachedLoc?.startsWith("gps_") == true) {
                getLatestCachedWeatherIgnoringTtl() ?: getDeviceWeather(maxAgeMs = Long.MAX_VALUE)
            } else {
                getDeviceWeather(maxAgeMs = Long.MAX_VALUE)
                    ?: if (cachedLoc == null) getLatestCachedWeatherIgnoringTtl() else null
            }
        }
    }

    /**
     * Syncs the active widget/legacy cache slot when switching to an
     * already-cached page without re-fetching, so widget redraws/resizes never revert to a prior city.
     * Evaluates [shouldUpdate] inside [ns.lock] to prevent rapid-swipe race clobbering.
     */
    fun updateActiveCacheSlot(
        data: WeatherDashboardData,
        targetLocation: SavedLocation? = getSelectedCustomLocation(),
        shouldUpdate: () -> Boolean = { true }
    ) {
        try {
            val isGps = targetLocation == null || targetLocation.isCurrentGps
            val cacheKey = if (!isGps) {
                customLocationKey(targetLocation!!.latitude, targetLocation.longitude)
            } else {
                val lat = data.latitude
                val lon = data.longitude
                if (lat != null && lon != null) gpsLocationKey(lat, lon) else "gps"
            }

            val ns = namespace
            synchronized(ns.lock) {
                if (!shouldUpdate()) return
                val existingTimestamp = if (cacheDir != null) {
                    ns.lru[cacheKey]?.timestampMs
                        ?: loadIndexLocked(ns)[cacheKey]
                } else {
                    loadLegacyLocationCacheMapLocked(ns)[cacheKey]?.timestampMs
                }?.takeIf { it > 0L }
                    ?: data.hero.lastUpdatedEpochMs.takeIf { it > 0L }
                    ?: System.currentTimeMillis()

                if (cacheDir != null) {
                    ensureCacheDir(cacheDir)
                    writeFileAtomic(activeWeatherFile(cacheDir), gson.toJson(data))
                    ns.activeWeather = data
                    prefs.edit()
                        .remove(KEY_CACHED_WEATHER)
                        .putLong(KEY_CACHE_TIMESTAMP, existingTimestamp)
                        .putString(KEY_CACHE_LOCATION, cacheKey)
                        .apply()
                } else {
                    prefs.edit()
                        .putString(KEY_CACHED_WEATHER, gson.toJson(data))
                        .putLong(KEY_CACHE_TIMESTAMP, existingTimestamp)
                        .putString(KEY_CACHE_LOCATION, cacheKey)
                        .apply()
                }
            }
        } catch (_: Exception) {
            // Ignore cache write failure
        }
    }

    fun saveWeather(
        data: WeatherDashboardData,
        targetLocation: SavedLocation? = getSelectedCustomLocation(),
        updateActiveSlot: Boolean = true,
        shouldUpdateActiveSlot: () -> Boolean = { updateActiveSlot }
    ) {
        try {
            val isGps = targetLocation == null || targetLocation.isCurrentGps
            val cacheKey = if (!isGps) {
                customLocationKey(targetLocation!!.latitude, targetLocation.longitude)
            } else {
                val lat = data.latitude
                val lon = data.longitude
                if (lat != null && lon != null) gpsLocationKey(lat, lon) else "gps"
            }

            val now = System.currentTimeMillis()
            val ns = namespace
            val dir = cacheDir
            if (dir != null) {
                val entry = CachedWeatherEntry(timestampMs = now, data = data)
                val entryJson = gson.toJson(entry)
                val dataJson = if (isGps || shouldUpdateActiveSlot()) gson.toJson(data) else null
                synchronized(ns.lock) {
                    ensureCacheDir(dir)
                    writeFileAtomic(locFileFor(dir, cacheKey), entryJson)

                    val index = loadIndexLocked(ns).toMutableMap()
                    index[cacheKey] = now
                    while (index.size > MAX_CACHED_LOCATIONS) {
                        val oldestKey = index.entries
                            .filter { it.key != cacheKey }
                            .minByOrNull { it.value }?.key ?: break
                        index.remove(oldestKey)
                        ns.lru.remove(oldestKey)
                        runCatching { locFileFor(dir, oldestKey).delete() }
                    }
                    ns.lru[cacheKey] = entry

                    val editor = prefs.edit()
                        .putString(KEY_LOCATION_CACHE_INDEX, gson.toJson(index))
                        .remove(KEY_LOCATION_CACHE_MAP)
                        .remove(KEY_CACHED_WEATHER)
                        .remove(KEY_DEVICE_WEATHER)

                    if (shouldUpdateActiveSlot()) {
                        writeFileAtomic(activeWeatherFile(dir), dataJson ?: gson.toJson(data))
                        ns.activeWeather = data
                        editor
                            .putLong(KEY_CACHE_TIMESTAMP, now)
                            .putString(KEY_CACHE_LOCATION, cacheKey)
                    }
                    if (isGps) {
                        writeFileAtomic(deviceWeatherFile(dir), dataJson ?: gson.toJson(data))
                        ns.deviceWeather = entry
                        editor.putLong(KEY_DEVICE_WEATHER_TIMESTAMP, now)
                    }
                    editor.apply()
                }
            } else {
                val singleDataJson = if (isGps || shouldUpdateActiveSlot()) gson.toJson(data) else null
                synchronized(ns.lock) {
                    val updatedMap = loadLegacyLocationCacheMapLocked(ns).toMutableMap()
                    updatedMap[cacheKey] = CachedWeatherEntry(timestampMs = now, data = data)
                    while (updatedMap.size > MAX_CACHED_LOCATIONS) {
                        val oldestKey = updatedMap.entries
                            .filter { it.key != cacheKey }
                            .minByOrNull { it.value.timestampMs }?.key ?: break
                        updatedMap.remove(oldestKey)
                    }

                    val mapJson = gson.toJson(updatedMap)
                    ns.memoizedRawMapJson = mapJson
                    ns.memoizedLocationMap = updatedMap

                    val editor = prefs.edit()
                        .putString(KEY_LOCATION_CACHE_MAP, mapJson)

                    if (shouldUpdateActiveSlot()) {
                        editor
                            .putString(KEY_CACHED_WEATHER, singleDataJson ?: gson.toJson(data))
                            .putLong(KEY_CACHE_TIMESTAMP, now)
                            .putString(KEY_CACHE_LOCATION, cacheKey)
                    }
                    if (isGps) {
                        editor
                            .putString(KEY_DEVICE_WEATHER, singleDataJson ?: gson.toJson(data))
                            .putLong(KEY_DEVICE_WEATHER_TIMESTAMP, now)
                    }
                    editor.apply()
                }
            }
        } catch (_: Exception) {
            // Ignore cache write failure
        }
    }

    /**
     * Forecast for where the device physically is. Kept separate from the dashboard cache so that
     * browsing or swiping to another city never changes what notifications and alerts are about.
     */
    fun saveDeviceWeather(data: WeatherDashboardData) {
        try {
            val now = System.currentTimeMillis()
            val dataJson = gson.toJson(data)
            val ns = namespace
            if (cacheDir != null) {
                synchronized(ns.lock) {
                    ensureCacheDir(cacheDir)
                    writeFileAtomic(deviceWeatherFile(cacheDir), dataJson)
                    ns.deviceWeather = CachedWeatherEntry(timestampMs = now, data = data)
                    prefs.edit()
                        .remove(KEY_DEVICE_WEATHER)
                        .putLong(KEY_DEVICE_WEATHER_TIMESTAMP, now)
                        .apply()
                }
            } else {
                prefs.edit()
                    .putString(KEY_DEVICE_WEATHER, dataJson)
                    .putLong(KEY_DEVICE_WEATHER_TIMESTAMP, now)
                    .apply()
            }
        } catch (_: Exception) {
            // Ignore cache write failure
        }
    }

    fun getDeviceWeather(
        maxAgeMs: Long = Long.MAX_VALUE,
        now: Long = System.currentTimeMillis()
    ): WeatherDashboardData? {
        val ts = prefs.getLong(KEY_DEVICE_WEATHER_TIMESTAMP, 0L)
        val age = now - ts
        if (age < 0L || age > maxAgeMs) return null
        val ns = namespace
        if (cacheDir != null) {
            synchronized(ns.lock) {
                val mem = ns.deviceWeather
                if (mem != null && mem.timestampMs == ts && mem.data.dailyList.isNotEmpty()) {
                    return mem.data
                }
                val fromFile = readDataFile(deviceWeatherFile(cacheDir))?.takeIf { it.dailyList.isNotEmpty() }
                if (fromFile != null) {
                    ns.deviceWeather = CachedWeatherEntry(timestampMs = ts, data = fromFile)
                    return fromFile
                }
            }
        }
        val json = prefs.getString(KEY_DEVICE_WEATHER, null) ?: return null
        return try {
            gson.fromJson(json, WeatherDashboardData::class.java)
                ?.takeIf { it.dailyList.isNotEmpty() }
                ?.also { parsed ->
                    if (cacheDir != null) {
                        synchronized(ns.lock) {
                            ns.deviceWeather = CachedWeatherEntry(timestampMs = ts, data = parsed)
                        }
                    }
                }
        } catch (_: Exception) {
            null
        }
    }

    fun getSavedLocations(): List<SavedLocation> {
        val json = prefs.getString(KEY_SAVED_LOCATIONS, null) ?: return defaultPopularCities()
        return try {
            val type = object : TypeToken<List<SavedLocation>>() {}.type
            val parsed = gson.fromJson<List<SavedLocation>>(json, type) ?: return defaultPopularCities()
            sanitizeSavedLocations(parsed)
        } catch (_: Exception) {
            defaultPopularCities()
        }
    }

    fun saveLocations(locations: List<SavedLocation>) {
        try {
            val sanitized = sanitizeSavedLocations(locations)
            val json = gson.toJson(sanitized)
            prefs.edit().putString(KEY_SAVED_LOCATIONS, json).apply()
        } catch (_: Exception) {
            // Ignore write failure
        }
    }

    private fun sanitizeSingleLocation(loc: SavedLocation?): SavedLocation? {
        if (loc == null || loc.isCurrentGps) return null
        @Suppress("SENSELESS_COMPARISON")
        val rawName = if (loc.name == null) "" else loc.name.trim()
        if (rawName.isBlank()) return null
        if (!loc.latitude.isFinite() || !loc.longitude.isFinite()) return null
        if (loc.latitude !in -90.0..90.0 || loc.longitude !in -180.0..180.0) return null
        @Suppress("SENSELESS_COMPARISON")
        val safeAdmin = if (loc.adminArea == null) "" else loc.adminArea
        @Suppress("SENSELESS_COMPARISON")
        val safeCountry = if (loc.country == null) "" else loc.country
        return if (rawName != loc.name || safeAdmin != loc.adminArea || safeCountry != loc.country) {
            loc.copy(name = rawName, adminArea = safeAdmin, country = safeCountry)
        } else {
            loc
        }
    }

    internal fun sanitizeSavedLocations(raw: List<SavedLocation?>): List<SavedLocation> {
        val sanitized = mutableListOf<SavedLocation>()
        val seenPagerKeys = HashSet<String>(raw.size)
        for (rawLoc in raw) {
            val loc = sanitizeSingleLocation(rawLoc) ?: continue
            val pagerKey = "%.4f,%.4f".format(Locale.US, loc.latitude, loc.longitude)
            if (pagerKey in seenPagerKeys) continue
            if (sanitized.any { LocationSearchEngine.isSamePlace(it, loc) }) continue
            seenPagerKeys.add(pagerKey)
            sanitized.add(loc)
        }
        return sanitized
    }

    fun getSelectedCustomLocation(): SavedLocation? {
        val json = prefs.getString(KEY_ACTIVE_CUSTOM_LOCATION, null) ?: return null
        return try {
            sanitizeSingleLocation(gson.fromJson(json, SavedLocation::class.java))
        } catch (_: Exception) {
            null
        }
    }

    fun setSelectedCustomLocation(location: SavedLocation?) {
        try {
            if (location == null || location.isCurrentGps) {
                prefs.edit().remove(KEY_ACTIVE_CUSTOM_LOCATION).apply()
            } else {
                prefs.edit().putString(KEY_ACTIVE_CUSTOM_LOCATION, gson.toJson(location)).apply()
            }
        } catch (_: Exception) {
            // Ignore write failure
        }
    }

    fun clearCache() {
        val ns = namespace
        synchronized(ns.lock) {
            ns.lru.clear()
            ns.activeWeather = null
            ns.deviceWeather = null
            ns.memoizedRawMapJson = null
            ns.memoizedLocationMap = emptyMap()
            cacheDir?.let { dir ->
                runCatching {
                    if (dir.exists()) {
                        dir.listFiles()?.forEach { it.delete() }
                    }
                }
            }
            prefs.edit()
                .remove(KEY_CACHED_WEATHER)
                .remove(KEY_CACHE_TIMESTAMP)
                .remove(KEY_CACHE_LOCATION)
                .remove(KEY_LOCATION_CACHE_MAP)
                .remove(KEY_LOCATION_CACHE_INDEX)
                .remove(KEY_DEVICE_WEATHER)
                .remove(KEY_DEVICE_WEATHER_TIMESTAMP)
                .apply()
        }
    }

    fun currentLocationKey(latitude: Double? = null, longitude: Double? = null): String? {
        val loc = getSelectedCustomLocation()
        return locationKeyFor(loc, latitude, longitude)
    }

    fun locationKeyFor(
        location: SavedLocation?,
        gpsLatitude: Double? = null,
        gpsLongitude: Double? = null
    ): String? {
        if (location != null && !location.isCurrentGps) {
            return customLocationKey(location.latitude, location.longitude)
        }
        if (gpsLatitude != null && gpsLongitude != null) {
            return gpsLocationKey(gpsLatitude, gpsLongitude)
        }
        return null
    }

    private fun customLocationKey(latitude: Double, longitude: Double): String =
        "%.3f,%.3f".format(Locale.US, latitude, longitude)

    private fun gpsLocationKey(latitude: Double, longitude: Double): String =
        "gps_%.2f,%.2f".format(Locale.US, latitude, longitude)

    private fun loadIndexLocked(ns: CacheNamespaceState): Map<String, Long> {
        val indexJson = prefs.getString(KEY_LOCATION_CACHE_INDEX, null)
        if (!indexJson.isNullOrBlank()) {
            return try {
                val type = object : TypeToken<Map<String, Long>>() {}.type
                gson.fromJson<Map<String, Long>>(indexJson, type) ?: emptyMap()
            } catch (_: Exception) {
                emptyMap()
            }
        }
        val legacyMap = loadLegacyLocationCacheMapLocked(ns)
        if (legacyMap.isEmpty()) return emptyMap()
        return legacyMap.mapValues { it.value.timestampMs }
    }

    private fun loadAllEntriesLocked(ns: CacheNamespaceState): Map<String, CachedWeatherEntry> {
        val dir = cacheDir ?: return loadLegacyLocationCacheMapLocked(ns)
        val index = loadIndexLocked(ns)
        if (index.isEmpty()) {
            return loadLegacyLocationCacheMapLocked(ns)
        }
        val result = LinkedHashMap<String, CachedWeatherEntry>(index.size)
        val legacy by lazy { loadLegacyLocationCacheMapLocked(ns) }
        index.forEach { (key, _) ->
            val mem = ns.lru[key]
            if (mem != null) {
                result[key] = mem
            } else {
                val fromFile = readEntryFile(locFileFor(dir, key)) ?: legacy[key]
                if (fromFile != null) {
                    ns.lru[key] = fromFile
                    result[key] = fromFile
                }
            }
        }
        return result
    }

    private fun loadLegacyLocationCacheMapLocked(ns: CacheNamespaceState): Map<String, CachedWeatherEntry> {
        val json = prefs.getString(KEY_LOCATION_CACHE_MAP, null)
        if (json == null) {
            ns.memoizedRawMapJson = null
            ns.memoizedLocationMap = emptyMap()
            return emptyMap()
        }
        if (json == ns.memoizedRawMapJson) {
            return ns.memoizedLocationMap
        }
        val parsed = try {
            val type = object : TypeToken<Map<String, CachedWeatherEntry>>() {}.type
            gson.fromJson<Map<String, CachedWeatherEntry>>(json, type) ?: emptyMap()
        } catch (_: Exception) {
            emptyMap()
        }
        ns.memoizedRawMapJson = json
        ns.memoizedLocationMap = parsed
        return parsed
    }

    private fun ensureCacheDir(dir: File) {
        if (!dir.exists()) dir.mkdirs()
    }

    private fun locFileFor(dir: File, key: String): File {
        return File(dir, "loc_${sha256Prefix16(key)}.json")
    }

    private fun activeWeatherFile(dir: File): File = File(dir, "active_weather.json")

    private fun deviceWeatherFile(dir: File): File = File(dir, "device_weather.json")

    private fun readEntryFile(file: File): CachedWeatherEntry? {
        if (!file.exists()) return null
        return try {
            gson.fromJson(file.readText(Charsets.UTF_8), CachedWeatherEntry::class.java)
        } catch (_: Exception) {
            null
        }
    }

    private fun readDataFile(file: File): WeatherDashboardData? {
        if (!file.exists()) return null
        return try {
            gson.fromJson(file.readText(Charsets.UTF_8), WeatherDashboardData::class.java)
        } catch (_: Exception) {
            null
        }
    }

    private fun writeFileAtomic(target: File, content: String) {
        val parent = target.parentFile
        if (parent != null && !parent.exists()) parent.mkdirs()
        val tmp = File(parent, "${target.name}.tmp")
        tmp.writeText(content, Charsets.UTF_8)
        if (!tmp.renameTo(target)) {
            target.writeText(content, Charsets.UTF_8)
            tmp.delete()
        }
    }

    private fun sha256Prefix16(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(16)
        for (i in 0 until 8) {
            sb.append(String.format(Locale.US, "%02x", digest[i].toInt() and 0xFF))
        }
        return sb.toString()
    }

    private fun defaultPopularCities(): List<SavedLocation> = listOf(
        SavedLocation("Cape Town", "Western Cape", "South Africa", -33.9249, 18.4241, timezone = "Africa/Johannesburg", countryCode = "ZA"),
        SavedLocation("Johannesburg", "Gauteng", "South Africa", -26.2041, 28.0473, timezone = "Africa/Johannesburg", countryCode = "ZA"),
        SavedLocation("London", "England", "United Kingdom", 51.5074, -0.1278, timezone = "Europe/London", countryCode = "GB"),
        SavedLocation("Tokyo", "Tokyo", "Japan", 35.6762, 139.6503, timezone = "Asia/Tokyo", countryCode = "JP")
    )

    companion object {
        private val NAMESPACES_LOCK = Any()
        private val namespaces = HashMap<String, CacheNamespaceState>()
        private const val WEATHER_CACHE_DIR = "weather_cache"
        private const val PREFS_NAME = "weather_dashboard_cache"
        private const val KEY_CACHED_WEATHER = "cached_weather_json"
        private const val KEY_CACHE_TIMESTAMP = "cached_weather_timestamp"
        private const val KEY_CACHE_LOCATION = "cached_weather_location_key"
        private const val KEY_LOCATION_CACHE_MAP = "cached_weather_location_map_json"
        private const val KEY_LOCATION_CACHE_INDEX = "cached_weather_location_index_json"
        private const val KEY_DEVICE_WEATHER = "device_weather_json"
        private const val KEY_DEVICE_WEATHER_TIMESTAMP = "device_weather_timestamp"
        private const val KEY_SAVED_LOCATIONS = "saved_locations_json"
        private const val KEY_ACTIVE_CUSTOM_LOCATION = "active_custom_location_json"
        private const val KEY_DASHBOARD_SECTION_ORDER = "dashboard_section_order"
        private const val MAX_CACHED_LOCATIONS = 16
    }
}
