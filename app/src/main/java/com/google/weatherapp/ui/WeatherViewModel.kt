package com.google.weatherapp.ui

import android.app.Application
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.google.weatherapp.data.local.NetworkStatusHelper
import com.google.weatherapp.data.local.WeatherLocalDataSource
import com.google.weatherapp.data.model.SavedLocation
import com.google.weatherapp.data.repository.LocationSearchEngine
import com.google.weatherapp.data.repository.WeatherRepository
import com.google.weatherapp.location.LocationClient
import com.google.weatherapp.update.AppUpdateManager
import com.google.weatherapp.update.UpdateCheckState
import com.google.weatherapp.update.UpdateDownloadState
import com.google.weatherapp.ui.components.AiWeatherStoryService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

data class PageNavigationEvent(
    val targetKey: String,
    val seq: Long = 0L,
    val snapImmediately: Boolean = false
)

class WeatherViewModel @JvmOverloads constructor(
    application: Application,
    private val repository: WeatherRepository = WeatherRepository(
        localDataSource = WeatherLocalDataSource(application),
        verificationDb = com.google.weatherapp.data.local.ForecastVerificationDb(application)
    ),
    private val locationClient: LocationClient = LocationClient(application),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val enablePolling: Boolean = true,
    private val scopeOverride: CoroutineScope? = null
) : AndroidViewModel(application) {

    private val vmScope: CoroutineScope
        get() = scopeOverride ?: viewModelScope

    private val _pageStates = MutableStateFlow<Map<String, WeatherUiState>>(emptyMap())
    val pageStates: StateFlow<Map<String, WeatherUiState>> = _pageStates.asStateFlow()

    private val _pageStories = MutableStateFlow<Map<String, String>>(emptyMap())
    val pageStories: StateFlow<Map<String, String>> = _pageStories.asStateFlow()

    private val _refreshErrorEvent = MutableSharedFlow<String>(extraBufferCapacity = 1)
    val refreshErrorEvent: SharedFlow<String> = _refreshErrorEvent.asSharedFlow()

    private val aiStoryService: AiWeatherStoryService by lazy {
        AiWeatherStoryService(context = getApplication())
    }

    private val _refreshingPages = MutableStateFlow<Set<String>>(emptySet())
    val refreshingPages: StateFlow<Set<String>> = _refreshingPages.asStateFlow()

    private val _savedLocations = MutableStateFlow<List<SavedLocation>>(repository.getSavedLocations())
    val savedLocations: StateFlow<List<SavedLocation>> = _savedLocations.asStateFlow()

    private val _selectedCustomLocation = MutableStateFlow<SavedLocation?>(repository.getSelectedCustomLocation())
    val selectedCustomLocation: StateFlow<SavedLocation?> = _selectedCustomLocation.asStateFlow()

    val isRefreshing: StateFlow<Boolean> = combine(
        _selectedCustomLocation,
        _refreshingPages
    ) { selected, refreshing ->
        pageKeyFor(selected) in refreshing
    }.stateIn(vmScope, SharingStarted.Eagerly, false)

    private val _searchState = MutableStateFlow<LocationSearchState>(LocationSearchState.Idle)
    val searchState: StateFlow<LocationSearchState> = _searchState.asStateFlow()

    private val _isDownloadingOfflinePack = MutableStateFlow(false)
    val isDownloadingOfflinePack: StateFlow<Boolean> = _isDownloadingOfflinePack.asStateFlow()

    private val _cachedPageTimestamps = MutableStateFlow<Map<String, Long>>(emptyMap())
    val cachedPageTimestamps: StateFlow<Map<String, Long>> = _cachedPageTimestamps.asStateFlow()

    private val updateManager: AppUpdateManager by lazy { AppUpdateManager(getApplication()) }
    private val _updateCheckState = MutableStateFlow<UpdateCheckState>(UpdateCheckState.Idle)
    val updateCheckState: StateFlow<UpdateCheckState> = _updateCheckState.asStateFlow()
    private val _updateDownloadState = MutableStateFlow<UpdateDownloadState>(UpdateDownloadState.Idle)
    val updateDownloadState: StateFlow<UpdateDownloadState> = _updateDownloadState.asStateFlow()
    private val _showUpdateDialog = MutableStateFlow(false)
    val showUpdateDialog: StateFlow<Boolean> = _showUpdateDialog.asStateFlow()
    private val _canInstallUnknownApps = MutableStateFlow(false)
    val canInstallUnknownApps: StateFlow<Boolean> = _canInstallUnknownApps.asStateFlow()

    private var navSequence = 0L
    private val _navigationEvent = MutableStateFlow(
        PageNavigationEvent(
            targetKey = pageKeyFor(_selectedCustomLocation.value),
            seq = 0L,
            snapImmediately = false
        )
    )
    val navigationEvent: StateFlow<PageNavigationEvent> = _navigationEvent.asStateFlow()

    private val pageJobs = mutableMapOf<String, Job>()
    private val pageFetchTimestamps = ConcurrentHashMap<String, Long>()
    private var searchJob: Job? = null
    private var prefetchJob: Job? = null
    private var widgetUpdateJob: Job? = null
    private var pollingJob: Job? = null
    private var storyJob: Job? = null
    private var lastRequestedStoryKey: String? = null
    private var updateCheckJob: Job? = null
    private var updateDownloadJob: Job? = null
    private var downloadedApkFile: File? = null
    private var hasRunSilentUpdateCheck = false
    @Volatile
    private var lastKnownLocationPermission = locationClient.hasLocationPermission()
    @Volatile
    private var hasHydratedCache = false

    fun hasLocationPermission(): Boolean = locationClient.hasLocationPermission()

    fun getDashboardSectionOrder(): List<String>? = repository.getDashboardSectionOrder()

    fun saveDashboardSectionOrder(order: List<String>) {
        repository.saveDashboardSectionOrder(order)
    }

    fun refreshCachedTimestamps() {
        vmScope.launch(ioDispatcher) {
            val rawTimestamps = repository.getCachedTimestampsByKey()
            val mapped = mutableMapOf<String, Long>()
            val gpsCoords = locationClient.getCachedCoordinates()
            val gpsKey = repository.locationCacheKeyFor(null, gpsCoords?.latitude, gpsCoords?.longitude)
            val gpsTs = listOfNotNull(
                gpsKey?.let { rawTimestamps[it] },
                rawTimestamps["gps"]
            ).maxOrNull()
            if (gpsTs != null && gpsTs > 0L) {
                mapped[PAGE_KEY_GPS] = gpsTs
            }
            _savedLocations.value.forEach { loc ->
                val cacheKey = repository.locationCacheKeyFor(loc)
                val ts = cacheKey?.let { rawTimestamps[it] }
                if (ts != null && ts > 0L) {
                    mapped[pageKeyFor(loc)] = ts
                }
            }
            _cachedPageTimestamps.value = mapped
        }
    }

    /**
     * Downloads fresh 10-day + hourly forecasts for Current Location and every saved place
     * so the entire trip is ready for up to 10 days of offline viewing and alerts.
     */
    fun downloadOfflinePack(onFinished: (syncedCount: Int, totalCount: Int) -> Unit = { _, _ -> }) {
        if (_isDownloadingOfflinePack.value) return
        vmScope.launch {
            if (!NetworkStatusHelper.isOnline(getApplication())) {
                onFinished(0, _savedLocations.value.size + 1)
                return@launch
            }
            _isDownloadingOfflinePack.value = true
            var synced = 0
            val saved = _savedLocations.value
            val total = saved.size + 1
            try {
                withContext(ioDispatcher) {
                    // 1. Current GPS location
                    try {
                        val coords = locationClient.fetchLocation(forceFresh = false)
                        if (coords != null) {
                            val activeIsGps = pageKeyFor(_selectedCustomLocation.value) == PAGE_KEY_GPS
                            val data = repository.getWeatherData(
                                latitude = coords.latitude,
                                longitude = coords.longitude,
                                resolvedLocationName = coords.locationName,
                                altitude = coords.altitude,
                                targetLocation = null,
                                shouldUpdateActiveCacheSlot = { activeIsGps },
                                includeSecondaryFeeds = true
                            )
                            _pageStates.update { it + (PAGE_KEY_GPS to WeatherUiState.Success(data)) }
                            pageFetchTimestamps[PAGE_KEY_GPS] = System.currentTimeMillis()
                            synced++
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        // Continue syncing remaining places
                    }

                    // 2. Every saved place
                    for (loc in saved) {
                        try {
                            val key = pageKeyFor(loc)
                            val isActive = { pageKeyFor(_selectedCustomLocation.value) == key }
                            val data = repository.getWeatherData(
                                latitude = loc.latitude,
                                longitude = loc.longitude,
                                resolvedLocationName = loc.name,
                                fallbackTimezone = loc.timezone,
                                targetLocation = loc,
                                shouldUpdateActiveCacheSlot = isActive,
                                includeSecondaryFeeds = false
                            )
                            _pageStates.update { it + (key to WeatherUiState.Success(data)) }
                            pageFetchTimestamps[key] = System.currentTimeMillis()
                            synced++
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            // Continue syncing remaining places
                        }
                    }
                }
                refreshCachedTimestamps()
            } finally {
                _isDownloadingOfflinePack.value = false
                onFinished(synced, total)
            }
        }
    }

    /**
     * Ordered swipe pages: index 0 is always Current Location (null), followed by each saved place.
     */
    fun activePageIndex(
        selected: SavedLocation? = _selectedCustomLocation.value,
        saved: List<SavedLocation> = _savedLocations.value
    ): Int {
        if (selected == null || selected.isCurrentGps) return 0
        val idx = saved.indexOfFirst { LocationSearchEngine.isSamePlace(it, selected) }
        return if (idx >= 0) idx + 1 else 0
    }

    fun locationForPage(
        pageIndex: Int,
        saved: List<SavedLocation> = _savedLocations.value
    ): SavedLocation? {
        if (pageIndex <= 0) return null
        return saved.getOrNull(pageIndex - 1)
    }

    init {
        // Hydrate multi-city disk cache off the main thread in a single JSON parse
        vmScope.launch {
            val hydrated = withContext(ioDispatcher) {
                loadHydratedCachedPages()
            }
            if (hydrated.isNotEmpty()) {
                _pageStates.update { existing ->
                    val merged = existing.toMutableMap()
                    hydrated.forEach { (k, v) ->
                        if (merged[k] !is WeatherUiState.Success) {
                            merged[k] = v
                        }
                    }
                    merged
                }
                hydrated.forEach { (k, state) ->
                    val success = state as? WeatherUiState.Success
                    if (success != null && !success.data.isOfflineData && success.data.hero.lastUpdatedEpochMs > 0L) {
                        pageFetchTimestamps.putIfAbsent(k, success.data.hero.lastUpdatedEpochMs)
                    }
                }
            }
            hasHydratedCache = true
            refreshCachedTimestamps()
            val activeLoc = _selectedCustomLocation.value
            val activeKey = pageKeyFor(activeLoc)
            val initialCached = _pageStates.value[activeKey]
            val isOnline = NetworkStatusHelper.isOnline(getApplication())
            if (initialCached is WeatherUiState.Success) {
                if (isOnline && pageJobs[activeKey]?.isActive != true) {
                    fetchPageWeather(location = activeLoc, showInitialLoading = false)
                }
            } else {
                if (pageJobs[activeKey]?.isActive != true) {
                    fetchPageWeather(location = activeLoc, showInitialLoading = true)
                }
            }
            if (isOnline) {
                prefetchAdjacentPages(activePageIndex())
            }
        }
        if (enablePolling) {
            observeNetworkRecovery()
        }
    }

    private fun loadHydratedCachedPages(): Map<String, WeatherUiState> {
        val allCached = repository.getAllOfflineWeatherEntries()
        val initialMap = mutableMapOf<String, WeatherUiState>()
        val lastCoords = locationClient.getCachedCoordinates()
        val gpsCacheKey = repository.locationCacheKeyFor(
            location = null,
            gpsLatitude = lastCoords?.latitude,
            gpsLongitude = lastCoords?.longitude
        )
        val gpsData = gpsCacheKey?.let { allCached[it] }
            ?: repository.getOfflineWeatherForLocation(
                location = null,
                gpsLatitude = lastCoords?.latitude,
                gpsLongitude = lastCoords?.longitude
            )
        if (gpsData != null) {
            initialMap[PAGE_KEY_GPS] = WeatherUiState.Success(gpsData)
        }
        _savedLocations.value.forEach { loc ->
            val cacheKey = repository.locationCacheKeyFor(location = loc)
            if (cacheKey != null) {
                allCached[cacheKey]?.let { initialMap[pageKeyFor(loc)] = WeatherUiState.Success(it) }
            }
        }
        return initialMap
    }

    fun onAppForegrounded() {
        if (!enablePolling || pollingJob?.isActive == true) return
        pollingJob = vmScope.launch {
            while (true) {
                delay(POLL_INTERVAL_MS)
                val activeLoc = _selectedCustomLocation.value
                val key = pageKeyFor(activeLoc)
                if (NetworkStatusHelper.isOnline(getApplication()) && pageJobs[key]?.isActive != true) {
                    fetchPageWeather(location = activeLoc, showInitialLoading = false)
                }
            }
        }
    }

    fun onAppBackgrounded() {
        pollingJob?.cancel()
        pollingJob = null
    }

    fun onAppResumed() {
        val hasPerm = locationClient.hasLocationPermission()
        if (!lastKnownLocationPermission && hasPerm) {
            lastKnownLocationPermission = true
            onLocationPermissionGranted()
        } else if (lastKnownLocationPermission && !hasPerm) {
            lastKnownLocationPermission = false
            locationClient.clearCachedCoordinates()
        }

        if (hasHydratedCache && NetworkStatusHelper.isOnline(getApplication())) {
            val activeLoc = _selectedCustomLocation.value
            val activeKey = pageKeyFor(activeLoc)
            val activeState = _pageStates.value[activeKey]
            val lastFetch = pageFetchTimestamps[activeKey] ?: 0L
            val isStale = lastFetch == 0L ||
                (System.currentTimeMillis() - lastFetch) > POLL_INTERVAL_MS ||
                (activeState as? WeatherUiState.Success)?.data?.isOfflineData == true
            if (isStale && pageJobs[activeKey]?.isActive != true) {
                fetchPageWeather(
                    location = activeLoc,
                    showInitialLoading = activeState !is WeatherUiState.Success
                )
            }
        }
    }

    private fun observeNetworkRecovery() {
        vmScope.launch {
            var wasOnline = NetworkStatusHelper.isOnline(getApplication())
            NetworkStatusHelper.observeConnectivity(getApplication()).collect { isOnline ->
                if (!wasOnline && isOnline && hasHydratedCache) {
                    val activeLoc = _selectedCustomLocation.value
                    val activeKey = pageKeyFor(activeLoc)
                    val activeState = _pageStates.value[activeKey]
                    val lastFetch = pageFetchTimestamps[activeKey] ?: 0L
                    val needsRefresh = activeState == null ||
                        activeState is WeatherUiState.Error ||
                        activeState is WeatherUiState.Loading ||
                        (activeState as? WeatherUiState.Success)?.data?.isOfflineData == true ||
                        (System.currentTimeMillis() - lastFetch) > POLL_INTERVAL_MS
                    if (needsRefresh && pageJobs[activeKey]?.isActive != true) {
                        fetchPageWeather(
                            location = activeLoc,
                            showInitialLoading = activeState !is WeatherUiState.Success
                        )
                    }
                    prefetchAdjacentPages(activePageIndex())
                }
                wasOnline = isOnline
            }
        }
    }

    fun checkForUpdatesSilentlyOnce() {
        if (hasRunSilentUpdateCheck) return
        hasRunSilentUpdateCheck = true
        vmScope.launch {
            val result = updateManager.checkForUpdates(forceUpdate = false)
            if (result is UpdateCheckState.UpdateAvailable && !_showUpdateDialog.value) {
                _updateCheckState.value = result
                refreshInstallPermissionStatus()
                _showUpdateDialog.value = true
            }
        }
    }

    fun checkForUpdatesManual(forceUpdate: Boolean = false) {
        updateDownloadJob?.cancel()
        updateDownloadJob = null
        updateCheckJob?.cancel()
        downloadedApkFile = null
        refreshInstallPermissionStatus()
        _showUpdateDialog.value = true
        _updateCheckState.value = UpdateCheckState.Checking
        _updateDownloadState.value = UpdateDownloadState.Idle
        updateCheckJob = vmScope.launch {
            _updateCheckState.value = updateManager.checkForUpdates(forceUpdate = forceUpdate)
        }
    }

    fun startUpdateDownload(downloadUrl: String? = null) {
        val available = _updateCheckState.value as? UpdateCheckState.UpdateAvailable
        val targetUrl = downloadUrl ?: available?.downloadUrl ?: return
        val expectedSize = if (available?.downloadUrl == targetUrl) available.assetSize else 0L
        val expectedSha256 = if (available?.downloadUrl == targetUrl) available.sha256 else null

        updateDownloadJob?.cancel()
        updateDownloadJob = vmScope.launch {
            _updateDownloadState.value = UpdateDownloadState.Downloading(0f, 0L, expectedSize)
            val result = updateManager.downloadApk(
                downloadUrl = targetUrl,
                expectedSize = expectedSize,
                expectedSha256 = expectedSha256
            ) { progress, read, total ->
                _updateDownloadState.value = UpdateDownloadState.Downloading(progress, read, total)
            }
            result.onSuccess { file ->
                downloadedApkFile = file
                refreshInstallPermissionStatus()
                _updateDownloadState.value = UpdateDownloadState.ReadyToInstall(file.absolutePath)
            }.onFailure { err ->
                _updateDownloadState.value = UpdateDownloadState.Error(err.message ?: "Download failed")
            }
        }
    }

    fun cancelUpdateDownload() {
        updateDownloadJob?.cancel()
        updateDownloadJob = null
        _updateDownloadState.value = UpdateDownloadState.Idle
        _showUpdateDialog.value = false
    }

    fun dismissUpdateDialog() {
        if (_updateDownloadState.value is UpdateDownloadState.Downloading) {
            cancelUpdateDownload()
            return
        }
        _showUpdateDialog.value = false
        if (_updateDownloadState.value is UpdateDownloadState.Error) {
            _updateDownloadState.value = UpdateDownloadState.Idle
        }
    }

    fun refreshInstallPermissionStatus() {
        _canInstallUnknownApps.value = runCatching { updateManager.canInstallUnknownApps() }.getOrDefault(false)
    }

    fun openUnknownAppInstallSettings(): Boolean = updateManager.openUnknownAppInstallSettings()

    fun installDownloadedApk(): Boolean = downloadedApkFile?.let { updateManager.installApk(it) } ?: false

    private fun emitNavigationEvent(target: SavedLocation?, snapImmediately: Boolean) {
        navSequence += 1L
        _navigationEvent.value = PageNavigationEvent(
            targetKey = pageKeyFor(target),
            seq = navSequence,
            snapImmediately = snapImmediately
        )
    }

    fun loadWeatherData() {
        val activeLoc = _selectedCustomLocation.value
        val key = pageKeyFor(activeLoc)
        if (pageJobs[key]?.isActive == true) return
        fetchPageWeather(location = activeLoc, showInitialLoading = true)
    }

    fun retryPage(location: SavedLocation?) {
        val key = pageKeyFor(location)
        pageJobs[key]?.cancel()
        fetchPageWeather(location = location, showInitialLoading = true, forceFreshLocation = location == null)
    }

    fun refresh() {
        refreshPage(_selectedCustomLocation.value)
    }

    fun refreshPage(location: SavedLocation?) {
        val target = location?.takeUnless { it.isCurrentGps }
        val key = pageKeyFor(target)
        pageJobs[key]?.cancel()
        fetchPageWeather(
            location = target,
            showInitialLoading = false,
            forceFreshLocation = target == null
        )
    }

    fun onLocationPermissionGranted() {
        pageJobs[PAGE_KEY_GPS]?.cancel()
        val isOnGps = _selectedCustomLocation.value == null
        val currentState = _pageStates.value[PAGE_KEY_GPS]
        fetchPageWeather(
            location = null,
            showInitialLoading = currentState !is WeatherUiState.Success,
            forceFreshLocation = true
        )
        if (!isOnGps) {
            // Also keep currently viewed custom location fresh
            val activeLoc = _selectedCustomLocation.value
            if (activeLoc != null && _pageStates.value[pageKeyFor(activeLoc)] !is WeatherUiState.Success) {
                fetchPageWeather(location = activeLoc, showInitialLoading = true)
            }
        }
    }

    fun requestStoryForSettledPage(pageIndex: Int) {
        val loc = locationForPage(pageIndex)
        val pageKey = pageKeyFor(loc)
        val successData = (_pageStates.value[pageKey] as? WeatherUiState.Success)?.data ?: return

        val immediateSeed = successData.hero.weatherStory?.takeIf { it.isNotBlank() }
            ?: _pageStories.value[pageKey]
            ?: aiStoryService.buildOfflineStory(successData.hero, successData.telemetry, successData.alert)
        if (_pageStories.value[pageKey] == null) {
            _pageStories.update { it + (pageKey to immediateSeed) }
        }
        if (successData.hero.weatherStory != null) return

        val bucketKey = "$pageKey|${
            aiStoryService.buildStoryCacheKey(
                hero = successData.hero,
                telemetry = successData.telemetry,
                alert = successData.alert,
                nowcast = successData.nowcast,
                isOffline = successData.isOfflineData
            )
        }"
        if (lastRequestedStoryKey == bucketKey && _pageStories.value.containsKey(pageKey)) {
            return
        }
        lastRequestedStoryKey = bucketKey
        storyJob?.cancel()
        storyJob = vmScope.launch {
            val generated = aiStoryService.generateStory(
                hero = successData.hero,
                telemetry = successData.telemetry,
                alert = successData.alert,
                nowcast = successData.nowcast,
                isOffline = successData.isOfflineData
            )
            if (!generated.isNullOrBlank()) {
                _pageStories.update { it + (pageKey to generated) }
            }
        }
    }

    fun reorderSavedLocations(fromIndex: Int, toIndex: Int) {
        val current = _savedLocations.value
        if (fromIndex !in current.indices || toIndex !in current.indices || fromIndex == toIndex) return
        val updated = current.toMutableList().apply {
            add(toIndex, removeAt(fromIndex))
        }
        _savedLocations.value = updated
        repository.saveLocations(updated)
    }

    fun restoreSavedLocation(location: SavedLocation, index: Int) {
        val normalized = location.takeUnless { it.isCurrentGps } ?: return
        val current = _savedLocations.value
        if (current.any { LocationSearchEngine.isSamePlace(it, normalized) }) return
        val insertIdx = index.coerceIn(0, current.size)
        val updated = current.toMutableList().apply {
            add(insertIdx, normalized)
        }
        _savedLocations.value = updated
        repository.saveLocations(updated)
    }

    fun searchCities(query: String) {
        searchJob?.cancel()
        val trimmed = query.trim()
        if (trimmed.length < 2) {
            _searchState.value = LocationSearchState.Idle
            return
        }
        searchJob = vmScope.launch {
            delay(250L)
            _searchState.value = LocationSearchState.Searching
            val gpsCoords = locationClient.getCachedCoordinates()
            _searchState.value = repository.searchPlaces(
                query = trimmed,
                biasLat = gpsCoords?.latitude,
                biasLon = gpsCoords?.longitude
            )
        }
    }

    /**
     * Called ONLY when the user finishes a manual horizontal swipe to [pageIndex]
     * (0 = GPS, 1..N = saved places). Never emits a programmatic PageNavigationEvent,
     * preventing fast consecutive swipes from snapping backwards mid-drag.
     */
    fun onSwipeToPage(pageIndex: Int) {
        val target = locationForPage(pageIndex)
        val current = _selectedCustomLocation.value
        val alreadyActive = if (target == null) {
            current == null
        } else {
            current != null && LocationSearchEngine.isSamePlace(current, target)
        }
        if (alreadyActive) {
            prefetchAdjacentPages(pageIndex)
            return
        }

        _selectedCustomLocation.value = target
        repository.setSelectedCustomLocation(target)
        activatePageStateAndFetchIfNeeded(target, forceFreshGps = false)
        prefetchAdjacentPages(pageIndex)
    }

    /**
     * Called when the user explicitly taps a page indicator dot.
     */
    fun selectPageIndex(pageIndex: Int) {
        val target = locationForPage(pageIndex)
        val current = _selectedCustomLocation.value
        val alreadyActive = if (target == null) {
            current == null
        } else {
            current != null && LocationSearchEngine.isSamePlace(current, target)
        }
        if (!alreadyActive) {
            _selectedCustomLocation.value = target
            repository.setSelectedCustomLocation(target)
            activatePageStateAndFetchIfNeeded(target, forceFreshGps = false)
        }
        emitNavigationEvent(target, snapImmediately = false)
        prefetchAdjacentPages(pageIndex)
    }

    fun selectLocation(
        location: SavedLocation?,
        snapImmediately: Boolean = false
    ) {
        val normalized = location?.takeUnless { it.isCurrentGps }
        var effectiveLocation = normalized
        if (normalized != null) {
            val currentList = _savedLocations.value.toMutableList()
            val existing = currentList.firstOrNull { LocationSearchEngine.isSamePlace(it, normalized) }
            if (existing != null) {
                effectiveLocation = existing
            } else {
                currentList.add(0, normalized)
                _savedLocations.value = currentList
                repository.saveLocations(currentList)
            }
        }
        _selectedCustomLocation.value = effectiveLocation
        repository.setSelectedCustomLocation(effectiveLocation)
        _searchState.value = LocationSearchState.Idle
        emitNavigationEvent(effectiveLocation, snapImmediately = snapImmediately)
        activatePageStateAndFetchIfNeeded(effectiveLocation, forceFreshGps = effectiveLocation == null)
        prefetchAdjacentPages(activePageIndex(effectiveLocation, _savedLocations.value))
    }

    fun removeSavedLocation(location: SavedLocation) {
        val currentSaved = _savedLocations.value
        val removedMatches = currentSaved.filter { LocationSearchEngine.isSamePlace(it, location) }
        val removedKeys = buildSet {
            add(pageKeyFor(location))
            removedMatches.forEach { add(pageKeyFor(it)) }
        }
        removedKeys.forEach { key ->
            pageJobs.remove(key)?.cancel()
            pageFetchTimestamps.remove(key)
        }
        _refreshingPages.update { it - removedKeys }
        _pageStates.update { it - removedKeys }

        val updated = currentSaved.filterNot { LocationSearchEngine.isSamePlace(it, location) }
        _savedLocations.value = updated
        repository.saveLocations(updated)

        val activeCustom = _selectedCustomLocation.value
        if (activeCustom != null && LocationSearchEngine.isSamePlace(activeCustom, location)) {
            selectLocation(null, snapImmediately = true)
        } else {
            prefetchAdjacentPages(activePageIndex())
        }
    }

    /**
     * Silently warms immediate neighbor pages (centerIndex ± 1) so horizontal swiping
     * lands on real weather data instead of skeleton placeholders, without triggering
     * pull-to-refresh spinners, blocking the active city load, or overwriting the active widget cache slot.
     */
    fun prefetchAdjacentPages(centerIndex: Int) {
        if (!hasHydratedCache) return
        prefetchJob?.cancel()
        val runPrefetch = {
            val saved = _savedLocations.value
            val maxPageIndex = saved.size
            listOf(centerIndex - 1, centerIndex + 1).forEach { neighborIdx ->
                if (neighborIdx !in 0..maxPageIndex) return@forEach
                val neighborLoc = locationForPage(neighborIdx, saved)
                val key = pageKeyFor(neighborLoc)
                if (_pageStates.value[key] is WeatherUiState.Success) return@forEach
                if (pageJobs[key]?.isActive == true) return@forEach
                if (neighborLoc == null && !hasLocationPermission() && locationClient.getCachedCoordinates() == null) {
                    return@forEach
                }
                fetchPageWeather(
                    location = neighborLoc,
                    showInitialLoading = false,
                    forceFreshLocation = false,
                    isPrefetch = true
                )
            }
        }
        if (!enablePolling) {
            runPrefetch()
        } else {
            prefetchJob = vmScope.launch {
                delay(PREFETCH_DEBOUNCE_MS)
                runPrefetch()
            }
        }
    }

    private fun scheduleWidgetUpdate(data: com.google.weatherapp.data.model.WeatherDashboardData) {
        widgetUpdateJob?.cancel()
        widgetUpdateJob = vmScope.launch(ioDispatcher) {
            try {
                com.google.weatherapp.widget.WeatherWidgetUpdater.updateAllWidgets(
                    context = getApplication(),
                    preloadedData = data
                )
            } catch (_: Exception) {
                // Ignore widget IPC exceptions in headless/test environments
            }
        }
    }

    private fun activatePageStateAndFetchIfNeeded(
        target: SavedLocation?,
        forceFreshGps: Boolean
    ) {
        val key = pageKeyFor(target)
        val existingState = _pageStates.value[key]

        if (existingState is WeatherUiState.Success) {
            // Always keep KEY_CACHED_WEATHER and home widgets synced to the newly active city,
            // even when within the 5-minute swipe refresh throttle window.
            vmScope.launch(ioDispatcher) {
                repository.syncActiveWidgetCache(
                    data = existingState.data,
                    targetLocation = target,
                    shouldUpdate = { pageKeyFor(_selectedCustomLocation.value) == key }
                )
            }
            scheduleWidgetUpdate(existingState.data)

            // Refresh silently if older than 5 minutes so swiping back and forth doesn't hammer APIs
            val lastFetch = pageFetchTimestamps[key] ?: 0L
            val ageMs = System.currentTimeMillis() - lastFetch
            if ((forceFreshGps || lastFetch == 0L || ageMs > SWIPE_REFRESH_THROTTLE_MS) &&
                (forceFreshGps || pageJobs[key]?.isActive != true)
            ) {
                fetchPageWeather(
                    location = target,
                    showInitialLoading = false,
                    forceFreshLocation = forceFreshGps
                )
            }
        } else {
            _pageStates.update { it + (key to WeatherUiState.Loading) }
            if (forceFreshGps || pageJobs[key]?.isActive != true) {
                fetchPageWeather(
                    location = target,
                    showInitialLoading = true,
                    forceFreshLocation = forceFreshGps,
                    checkDiskCacheFirst = true
                )
            }
        }
    }

    private fun fetchPageWeather(
        location: SavedLocation?,
        showInitialLoading: Boolean = false,
        forceFreshLocation: Boolean = false,
        isPrefetch: Boolean = false,
        checkDiskCacheFirst: Boolean = false
    ) {
        val key = pageKeyFor(location)
        val isActivePage = { pageKeyFor(_selectedCustomLocation.value) == key }

        pageJobs[key]?.cancel()
        lateinit var myJob: Job
        myJob = vmScope.launch(start = CoroutineStart.LAZY) {
            try {
                var loadedFromDisk = false
                if (isPrefetch || checkDiskCacheFirst) {
                    val diskCached = withContext(ioDispatcher) {
                        val lastCoords = if (location == null) locationClient.getCachedCoordinates() else null
                        repository.getCachedWeatherForLocation(
                            location = location,
                            gpsLatitude = lastCoords?.latitude,
                            gpsLongitude = lastCoords?.longitude
                        ) ?: repository.getOfflineWeatherForLocation(
                            location = location,
                            gpsLatitude = lastCoords?.latitude,
                            gpsLongitude = lastCoords?.longitude
                        )
                    }
                    if (diskCached != null) {
                        loadedFromDisk = true
                        val cachedState = WeatherUiState.Success(diskCached)
                        _pageStates.update { it + (key to cachedState) }
                        if (!diskCached.isOfflineData && diskCached.hero.lastUpdatedEpochMs > 0L) {
                            pageFetchTimestamps.putIfAbsent(key, diskCached.hero.lastUpdatedEpochMs)
                        }
                        if (isActivePage()) {
                            withContext(ioDispatcher) {
                                repository.syncActiveWidgetCache(
                                    data = diskCached,
                                    targetLocation = location,
                                    shouldUpdate = isActivePage
                                )
                            }
                            scheduleWidgetUpdate(diskCached)
                        }
                        if (isPrefetch) return@launch
                    }
                }

                // Short-circuit cleanly when device is offline: serve projected cached forecast immediately
                if (!NetworkStatusHelper.isOnline(getApplication())) {
                    val offlineData = withContext(ioDispatcher) {
                        val lastCoords = if (location == null) locationClient.getCachedCoordinates() else null
                        repository.getOfflineWeatherForLocation(
                            location = location,
                            gpsLatitude = lastCoords?.latitude,
                            gpsLongitude = lastCoords?.longitude
                        )
                    }
                    if (offlineData != null) {
                        val offlineState = WeatherUiState.Success(offlineData)
                        _pageStates.update { it + (key to offlineState) }
                        if (isActivePage()) {
                            withContext(ioDispatcher) {
                                repository.syncActiveWidgetCache(
                                    data = offlineData,
                                    targetLocation = location,
                                    shouldUpdate = isActivePage
                                )
                            }
                            scheduleWidgetUpdate(offlineData)
                        }
                        return@launch
                    } else if (!isPrefetch) {
                        val errState = WeatherUiState.Error(
                            "You're offline and no saved forecast is stored for this location yet. Connect once to save up to 10 days for offline use."
                        )
                        _pageStates.update { it + (key to errState) }
                        return@launch
                    } else {
                        return@launch
                    }
                }

                val existing = _pageStates.value[key]
                if (!isPrefetch) {
                    if ((showInitialLoading && !loadedFromDisk) || existing !is WeatherUiState.Success) {
                        _pageStates.update { it + (key to WeatherUiState.Loading) }
                        _refreshingPages.update { it - key }
                    } else {
                        _refreshingPages.update { it + key }
                    }
                }

                val data = if (location != null && !location.isCurrentGps) {
                    repository.getWeatherData(
                        latitude = location.latitude,
                        longitude = location.longitude,
                        resolvedLocationName = location.name,
                        fallbackTimezone = location.timezone,
                        targetLocation = location,
                        shouldUpdateActiveCacheSlot = isActivePage,
                        includeSecondaryFeeds = !isPrefetch
                    )
                } else {
                    val coords = locationClient.fetchLocation(forceFresh = forceFreshLocation)
                        ?: throw Exception("Location unavailable. Please enable location services or pick a place.")
                    repository.getWeatherData(
                        latitude = coords.latitude,
                        longitude = coords.longitude,
                        resolvedLocationName = coords.locationName,
                        altitude = coords.altitude,
                        targetLocation = null,
                        shouldUpdateActiveCacheSlot = isActivePage,
                        includeSecondaryFeeds = !isPrefetch
                    )
                }

                // Backfill resolved IANA timezone onto the saved location if it came from Photon without one
                if (location != null && location.timezone.isNullOrBlank() && !data.timezone.isNullOrBlank()) {
                    val updatedList = _savedLocations.value.map { saved ->
                        if (LocationSearchEngine.isSamePlace(saved, location)) {
                            saved.copy(timezone = data.timezone)
                        } else {
                            saved
                        }
                    }
                    _savedLocations.value = updatedList
                    repository.saveLocations(updatedList)
                    if (_selectedCustomLocation.value?.let { LocationSearchEngine.isSamePlace(it, location) } == true) {
                        val updatedSelected = _selectedCustomLocation.value?.copy(timezone = data.timezone)
                        _selectedCustomLocation.value = updatedSelected
                        repository.setSelectedCustomLocation(updatedSelected)
                    }
                }

                val successState = WeatherUiState.Success(data)
                pageFetchTimestamps[key] = System.currentTimeMillis()
                _pageStates.update { it + (key to successState) }

                if (isActivePage()) {
                    scheduleWidgetUpdate(data)
                }
                if (location == null || location.isCurrentGps) {
                    com.google.weatherapp.notification.WeatherNotificationScheduler.checkAndDispatchEventAlerts(
                        context = getApplication(),
                        data = data
                    )
                }
                Log.d("WeatherViewModel", "Weather data loaded for $key (${data.hero.locationName})")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("WeatherViewModel", "Error loading weather data for $key", e)
                val current = _pageStates.value[key]
                if (current is WeatherUiState.Success) {
                    if (!isPrefetch && isActivePage()) {
                        _refreshErrorEvent.tryEmit("Couldn't refresh weather — showing last saved forecast")
                    }
                } else if (!isPrefetch || isActivePage()) {
                    val fallback = withContext(ioDispatcher) {
                        val lastCoords = if (location == null) locationClient.getCachedCoordinates() else null
                        repository.getCachedWeatherForLocation(
                            location = location,
                            gpsLatitude = lastCoords?.latitude,
                            gpsLongitude = lastCoords?.longitude
                        ) ?: repository.getOfflineWeatherForLocation(
                            location = location,
                            gpsLatitude = lastCoords?.latitude,
                            gpsLongitude = lastCoords?.longitude
                        )
                    }
                    val resolvedState = if (fallback != null) {
                        WeatherUiState.Success(fallback)
                    } else {
                        WeatherUiState.Error(e.localizedMessage ?: "Failed to load weather data")
                    }
                    _pageStates.update { it + (key to resolvedState) }
                }
            } finally {
                if (pageJobs[key] === myJob) {
                    _refreshingPages.update { it - key }
                }
            }
        }
        pageJobs[key] = myJob
        myJob.start()
    }

    companion object {
        const val PAGE_KEY_GPS = "gps"
        private const val POLL_INTERVAL_MS = 15 * 60 * 1000L
        private const val SWIPE_REFRESH_THROTTLE_MS = 5 * 60 * 1000L
        private const val PREFETCH_DEBOUNCE_MS = 850L

        fun pageKeyFor(location: SavedLocation?): String {
            if (location == null || location.isCurrentGps) return PAGE_KEY_GPS
            return "%.4f,%.4f".format(Locale.US, location.latitude, location.longitude)
        }
    }
}
