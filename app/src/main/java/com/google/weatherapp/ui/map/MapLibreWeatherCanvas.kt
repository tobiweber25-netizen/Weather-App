package com.google.weatherapp.ui.map

import android.content.ComponentCallbacks2
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.PointF
import android.util.Log
import android.widget.FrameLayout
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.weatherapp.data.api.ApiClient
import com.google.weatherapp.data.map.*
import com.google.weatherapp.theme.MapCanvasFallbackBg
import com.google.weatherapp.theme.MapHudReticleCore
import com.google.weatherapp.theme.MapHudReticleGlow
import com.google.weatherapp.theme.MapIsobarStroke
import com.google.weatherapp.theme.MapIsothermFreezingStroke
import com.google.weatherapp.theme.MapIsothermStroke
import com.google.weatherapp.theme.MapPressureHighBadge
import com.google.weatherapp.theme.MapPressureLowBadge
import com.google.weatherapp.theme.MapTokens
import com.google.weatherapp.theme.PureWhite
import com.google.weatherapp.theme.SunCoreGold
import com.google.weatherapp.theme.Transparent
import org.maplibre.android.MapLibre
import org.maplibre.android.camera.CameraPosition
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.geometry.LatLngQuad
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapLibreMapOptions
import org.maplibre.android.maps.MapView
import org.maplibre.android.maps.Style
import org.maplibre.android.module.http.HttpRequestUtil
import org.maplibre.android.style.expressions.Expression
import org.maplibre.android.style.layers.CircleLayer
import org.maplibre.android.style.layers.LineLayer
import org.maplibre.android.style.layers.Property
import org.maplibre.android.style.layers.PropertyFactory
import org.maplibre.android.style.layers.RasterLayer
import org.maplibre.android.style.layers.SymbolLayer
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.android.style.sources.ImageSource
import org.maplibre.android.style.sources.RasterSource
import org.maplibre.android.style.sources.TileSet
import org.maplibre.geojson.Feature
import org.maplibre.geojson.FeatureCollection
import org.maplibre.geojson.LineString
import org.maplibre.geojson.Point
import kotlin.math.abs

data class MapCameraCommand(
    val latitude: Double,
    val longitude: Double,
    val zoom: Double,
    val token: Long,
    val bearingOnly: Boolean = false
)

/**
 * Native MapLibre OpenGL ES dark-vector map (OpenFreeMap Fiord with inline dark vector fallback) fused with:
 * - Smooth GPU-filtered Open-Meteo ImageSource overlays inserted BELOW borders & city names
 * - Live EUMETSAT Meteosat / NOAA GOES / Visual Crossing RasterSource layers BELOW city names
 * - Native GPU anti-aliased GeoJSON LineLayer for real 4 hPa sea-level pressure isobars
 * - Transparent 60fps hardware-accelerated WindParticleOverlayView above the map
 *
 * Initializes MapView before DisposableEffect so Android lifecycle events (onCreate -> onStart -> onResume)
 * always run deterministically before style loading, with TextureView mode for zero Compose flicker.
 */
@Composable
fun MapLibreWeatherCanvas(
    initialLatitude: Double,
    initialLongitude: Double,
    focusedAnchorLat: Double,
    focusedAnchorLon: Double,
    uiState: WeatherMapUiState,
    cameraCommand: MapCameraCommand?,
    styleReloadToken: Long,
    onViewportIdle: (MapViewportBounds) -> Unit,
    onMapTapped: (latitude: Double, longitude: Double) -> Unit,
    onCameraBearingChanged: (Double) -> Unit,
    onBasemapReadyChanged: (Boolean) -> Unit,
    onBasemapErrorChanged: (String?) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    // Ensure MapLibre native library and shared OkHttp client are initialized once before MapView creation
    remember(context) {
        MapLibre.getInstance(context.applicationContext)
        HttpRequestUtil.setOkHttpClient(ApiClient.okHttpClient)
        true
    }

    var mapLibreMap by remember { mutableStateOf<MapLibreMap?>(null) }
    var loadedStyle by remember { mutableStateOf<Style?>(null) }
    var resolvedStyleJson by remember { mutableStateOf<String?>(null) }
    var usedFallbackStyle by remember { mutableStateOf(false) }
    val activeExternalLayerIds = remember { mutableStateListOf<String>() }

    val latestOnViewportIdle by rememberUpdatedState(onViewportIdle)
    val latestOnMapTapped by rememberUpdatedState(onMapTapped)
    val latestOnCameraBearingChanged by rememberUpdatedState(onCameraBearingChanged)
    val latestOnBasemapReadyChanged by rememberUpdatedState(onBasemapReadyChanged)
    val latestOnBasemapErrorChanged by rememberUpdatedState(onBasemapErrorChanged)

    fun calibrateWindView(map: MapLibreMap, windView: WindParticleOverlayView) {
        if (windView.width <= 0 || windView.height <= 0) return
        val cam = map.cameraPosition
        val centerLat = cam.target?.latitude ?: 0.0
        windView.updateProjectionCalibration(
            bearingDegrees = cam.bearing,
            zoom = cam.zoom,
            centerLatitude = centerLat
        ) { sx, sy ->
            val ll = map.projection.fromScreenLocation(PointF(sx, sy))
            if (ll.latitude.isNaN() || ll.longitude.isNaN()) null else ll.latitude to ll.longitude
        }
    }

    fun emitCurrentBounds(map: MapLibreMap) {
        val region = map.projection.visibleRegion.latLngBounds
        val cam = map.cameraPosition
        val bounds = WeatherMapGridClient.normalizeVisibleViewport(
            south = region.latitudeSouth,
            west = region.longitudeWest,
            north = region.latitudeNorth,
            east = region.longitudeEast,
            centerLon = cam.target?.longitude ?: 0.0,
            zoom = cam.zoom
        )
        if (bounds != null) {
            latestOnViewportIdle(bounds)
        }
    }

    // Create MapView and WindParticleOverlayView deterministically BEFORE DisposableEffect
    val mapView = remember(context) {
        val options = MapLibreMapOptions.createFromAttributes(context, null)
            .textureMode(true)
            .foregroundLoadColor(MapCanvasFallbackBg.toArgb())
            .compassEnabled(false)
            .logoEnabled(false)
            .attributionEnabled(false)
            .camera(
                CameraPosition.Builder()
                    .target(LatLng(initialLatitude, initialLongitude))
                    .zoom(INITIAL_REGIONAL_ZOOM)
                    .build()
            )
        MapView(context, options).apply {
            onCreate(null)
        }
    }

    val windOverlayView = remember(context) {
        WindParticleOverlayView(context)
    }

    // Bind Android Lifecycle strictly to MapView on the VERY FIRST composition
    DisposableEffect(lifecycleOwner, mapView) {
        var isStarted = false
        var isResumed = false
        var isDestroyed = false

        val failListener = MapView.OnDidFailLoadingMapListener { errorMessage ->
            Log.w(TAG, "MapLibre failed loading map: $errorMessage")
            if (!usedFallbackStyle) {
                usedFallbackStyle = true
                resolvedStyleJson = WeatherTileSourceResolver.FALLBACK_DARK_VECTOR_STYLE_JSON
            } else {
                latestOnBasemapReadyChanged(false)
                latestOnBasemapErrorChanged("Map tiles couldn't load. Check your connection and retry.")
            }
        }
        mapView.addOnDidFailLoadingMapListener(failListener)

        val appContext = context.applicationContext
        val memoryCallbacks = object : ComponentCallbacks2 {
            override fun onConfigurationChanged(newConfig: Configuration) = Unit

            override fun onLowMemory() {
                if (!isDestroyed) mapView.onLowMemory()
            }

            @Suppress("DEPRECATION")
            override fun onTrimMemory(level: Int) {
                if (!isDestroyed && level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
                    mapView.onLowMemory()
                }
            }
        }
        appContext.registerComponentCallbacks(memoryCallbacks)

        val observer = LifecycleEventObserver { _, event ->
            if (isDestroyed) return@LifecycleEventObserver
            when (event) {
                Lifecycle.Event.ON_START -> if (!isStarted) {
                    mapView.onStart()
                    isStarted = true
                }
                Lifecycle.Event.ON_RESUME -> {
                    if (!isStarted) {
                        mapView.onStart()
                        isStarted = true
                    }
                    if (!isResumed) {
                        mapView.onResume()
                        isResumed = true
                    }
                    windOverlayView.setLifecycleActive(true)
                }
                Lifecycle.Event.ON_PAUSE -> {
                    windOverlayView.setLifecycleActive(false)
                    if (isResumed) {
                        mapView.onPause()
                        isResumed = false
                    }
                }
                Lifecycle.Event.ON_STOP -> {
                    windOverlayView.setLifecycleActive(false)
                    if (isStarted) {
                        mapView.onStop()
                        isStarted = false
                    }
                }
                Lifecycle.Event.ON_DESTROY -> {
                    windOverlayView.setLifecycleActive(false)
                    if (isResumed) {
                        mapView.onPause()
                        isResumed = false
                    }
                    if (isStarted) {
                        mapView.onStop()
                        isStarted = false
                    }
                    mapView.onDestroy()
                    isDestroyed = true
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)

        // Wire MapLibre callbacks once MapView is alive and lifecycle-bound
        var lastReportedBearing = Double.NaN
        mapView.getMapAsync { map ->
            mapLibreMap = map
            map.setMinZoomPreference(2.0)
            map.setMaxZoomPreference(13.5)
            map.uiSettings.isTiltGesturesEnabled = false
            map.uiSettings.isRotateGesturesEnabled = true

            map.addOnCameraMoveStartedListener {
                windOverlayView.setCameraMoving(true)
            }

            map.addOnCameraMoveListener {
                val bearing = map.cameraPosition.bearing
                if (lastReportedBearing.isNaN() || abs(bearing - lastReportedBearing) >= 1.5) {
                    lastReportedBearing = bearing
                    latestOnCameraBearingChanged(bearing)
                }
            }

            map.addOnCameraIdleListener {
                val bearing = map.cameraPosition.bearing
                if (lastReportedBearing.isNaN() || abs(bearing - lastReportedBearing) >= 0.05) {
                    lastReportedBearing = bearing
                    latestOnCameraBearingChanged(bearing)
                }
                calibrateWindView(map, windOverlayView)
                windOverlayView.setCameraMoving(false)
                emitCurrentBounds(map)
            }

            map.addOnMapClickListener { latLng ->
                latestOnMapTapped(latLng.latitude, latLng.longitude)
                true
            }
        }

        onDispose {
            windOverlayView.setLifecycleActive(false)
            appContext.unregisterComponentCallbacks(memoryCallbacks)
            mapView.removeOnDidFailLoadingMapListener(failListener)
            lifecycleOwner.lifecycle.removeObserver(observer)
            if (!isDestroyed) {
                if (isResumed) mapView.onPause()
                if (isStarted) mapView.onStop()
                mapView.onDestroy()
                isDestroyed = true
            }
        }
    }

    // Fetch/read cached Fiord style JSON over shared OkHttp in parallel with GPU surface creation
    LaunchedEffect(styleReloadToken) {
        latestOnBasemapErrorChanged(null)
        val (styleJson, isFiord) = WeatherTileSourceResolver.loadFiordOrFallbackStyleJson(
            forceRefresh = styleReloadToken > 0L
        )
        usedFallbackStyle = !isFiord
        resolvedStyleJson = styleJson
    }

    // Apply style JSON cleanly once BOTH MapLibreMap and style JSON are ready
    LaunchedEffect(mapLibreMap, resolvedStyleJson) {
        val map = mapLibreMap ?: return@LaunchedEffect
        val json = resolvedStyleJson ?: return@LaunchedEffect
        loadedStyle = null
        activeExternalLayerIds.clear()
        map.setStyle(Style.Builder().fromJson(json)) { style ->
            // Guarantee foreground cover clears immediately once style is ready
            mapView.foreground = null
            loadedStyle = style
            latestOnBasemapReadyChanged(true)
            latestOnBasemapErrorChanged(null)
            latestOnCameraBearingChanged(map.cameraPosition.bearing)
            calibrateWindView(map, windOverlayView)
            emitCurrentBounds(map)
        }
    }

    // Smooth programmatic camera jumps (re-center, saved-city quick jump, or compass reset)
    LaunchedEffect(cameraCommand?.token, mapLibreMap) {
        val cmd = cameraCommand ?: return@LaunchedEffect
        val map = mapLibreMap ?: return@LaunchedEffect
        val builder = CameraPosition.Builder()
            .bearing(0.0)
            .tilt(0.0)
        if (!cmd.bearingOnly) {
            builder.target(LatLng(cmd.latitude, cmd.longitude)).zoom(cmd.zoom)
        } else {
            val currentCam = map.cameraPosition
            builder.target(currentCam.target ?: LatLng(cmd.latitude, cmd.longitude))
                .zoom(currentCam.zoom)
        }
        map.animateCamera(CameraUpdateFactory.newCameraPosition(builder.build()), if (cmd.bearingOnly) 320 else 600)
    }

    // Sync smooth Open-Meteo color-field ImageSource whenever bitmap or layer opacity updates
    LaunchedEffect(
        loadedStyle,
        uiState.smoothFieldBitmap,
        uiState.smoothFieldBounds,
        uiState.tilePlan.openMeteoOverlayOpacity,
        uiState.tilePlan.useSmoothOpenMeteoField
    ) {
        val style = loadedStyle ?: return@LaunchedEffect
        syncSmoothImageLayer(
            style = style,
            bitmap = if (uiState.tilePlan.useSmoothOpenMeteoField) uiState.smoothFieldBitmap else null,
            bounds = uiState.smoothFieldBounds,
            opacity = uiState.tilePlan.openMeteoOverlayOpacity,
            activeExternalLayerIds = activeExternalLayerIds
        )
    }

    // Sync external live satellite / radar / lightning RasterSources (diffed by ID to avoid flashing!)
    LaunchedEffect(loadedStyle, uiState.tilePlan.rasterLayers) {
        val style = loadedStyle ?: return@LaunchedEffect
        syncExternalRasterLayers(
            style = style,
            desired = uiState.tilePlan.rasterLayers,
            activeIds = activeExternalLayerIds
        )
    }

    // Sync real sea-level pressure isobars via native MapLibre GeoJSON LineLayer
    LaunchedEffect(loadedStyle, uiState.isobars, uiState.selectedLayer) {
        val style = loadedStyle ?: return@LaunchedEffect
        syncIsobarLayer(
            style = style,
            isobars = if (uiState.selectedLayer == WeatherMapLayer.PRESSURE) uiState.isobars else emptyList()
        )
    }

    // Sync real 4°C temperature isotherms (with distinct 0°C freezing line) + labels via native MapLibre layers
    LaunchedEffect(loadedStyle, uiState.isotherms, uiState.selectedLayer, uiState.showIsotherms) {
        val style = loadedStyle ?: return@LaunchedEffect
        syncIsothermLayer(
            style = style,
            isotherms = if (uiState.selectedLayer == WeatherMapLayer.TEMPERATURE && uiState.showIsotherms) {
                uiState.isotherms
            } else {
                emptyList()
            }
        )
    }

    // Sync native GPU MapLibre overlays (focus city dot, temperature badges, H/L pressure centers, target reticle)
    val showTempSpots = uiState.selectedLayer == WeatherMapLayer.TEMPERATURE && uiState.showTemperatureBadges
    LaunchedEffect(loadedStyle, focusedAnchorLat, focusedAnchorLon, showTempSpots) {
        val style = loadedStyle ?: return@LaunchedEffect
        syncFocusCityLayer(
            style = style,
            lat = focusedAnchorLat,
            lon = focusedAnchorLon,
            visible = !showTempSpots
        )
    }

    LaunchedEffect(loadedStyle, uiState.temperatureSpots, showTempSpots) {
        val style = loadedStyle ?: return@LaunchedEffect
        syncTemperatureSpotsLayer(
            style = style,
            spots = if (showTempSpots) uiState.temperatureSpots else emptyList()
        )
    }

    LaunchedEffect(loadedStyle, uiState.pressureCenters, uiState.selectedLayer) {
        val style = loadedStyle ?: return@LaunchedEffect
        syncPressureCentersLayer(
            style = style,
            centers = if (uiState.selectedLayer == WeatherMapLayer.PRESSURE) uiState.pressureCenters else emptyList()
        )
    }

    LaunchedEffect(loadedStyle, uiState.tappedLat, uiState.tappedLon) {
        val style = loadedStyle ?: return@LaunchedEffect
        syncTappedReticleLayer(
            style = style,
            lat = uiState.tappedLat,
            lon = uiState.tappedLon
        )
    }

    // Sync frame-rate-independent WindParticleOverlayView state
    LaunchedEffect(
        windOverlayView,
        uiState.gridComposite,
        uiState.gridHourIndex,
        uiState.windMetricMode,
        uiState.showWindStreamlines,
        uiState.selectedLayer
    ) {
        val subtle = uiState.selectedLayer != WeatherMapLayer.WIND
        windOverlayView.updateWeatherState(
            composite = uiState.gridComposite,
            hourIndex = uiState.gridHourIndex,
            windMetricMode = uiState.windMetricMode,
            enabled = uiState.showWindStreamlines,
            subtleMode = subtle
        )
        val map = mapLibreMap
        if (map != null && !windOverlayView.isCalibrated && windOverlayView.width > 0) {
            calibrateWindView(map, windOverlayView)
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(MapCanvasFallbackBg)
    ) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                val container = FrameLayout(ctx)
                windOverlayView.addOnLayoutChangeListener { v, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
                    if (v.width > 0 && v.height > 0) {
                        val resized = (right - left) != (oldRight - oldLeft) ||
                            (bottom - top) != (oldBottom - oldTop)
                        val map = mapLibreMap
                        if (map != null && (resized || !windOverlayView.isCalibrated)) {
                            calibrateWindView(map, windOverlayView)
                            if (resized) {
                                emitCurrentBounds(map)
                            }
                        }
                    }
                }
                (mapView.parent as? android.view.ViewGroup)?.removeView(mapView)
                (windOverlayView.parent as? android.view.ViewGroup)?.removeView(windOverlayView)
                container.addView(
                    mapView,
                    FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT
                    )
                )
                container.addView(
                    windOverlayView,
                    FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT
                    )
                )
                container
            }
        )
    }
}

private const val TAG = "MapLibreWeatherCanvas"
private const val INITIAL_REGIONAL_ZOOM = 6.2
private const val SMOOTH_FIELD_SOURCE_ID = "almanac-smooth-field-source"
private const val SMOOTH_FIELD_LAYER_ID = "almanac-smooth-field-layer"
private const val ISOBAR_SOURCE_ID = "almanac-isobar-source"
private const val ISOBAR_LAYER_ID = "almanac-isobar-layer"
private const val ISOBAR_LABEL_LAYER_ID = "almanac-isobar-label-layer"
private const val ISOTHERM_SOURCE_ID = "almanac-isotherm-source"
private const val ISOTHERM_LAYER_ID = "almanac-isotherm-layer"
private const val ISOTHERM_LABEL_LAYER_ID = "almanac-isotherm-label-layer"
private const val ISOTHERM_FREEZING_SOURCE_ID = "almanac-isotherm-freezing-source"
private const val ISOTHERM_FREEZING_LAYER_ID = "almanac-isotherm-freezing-layer"
private const val ISOTHERM_FREEZING_LABEL_LAYER_ID = "almanac-isotherm-freezing-label-layer"
private const val FOCUS_CITY_SOURCE_ID = "almanac-focus-city-source"
private const val FOCUS_CITY_LAYER_ID = "almanac-focus-city-layer"
private const val TEMP_SPOTS_PRIORITY_SOURCE_ID = "almanac-temp-spots-priority-source"
private const val TEMP_SPOTS_PRIORITY_LAYER_ID = "almanac-temp-spots-priority-layer"
private const val TEMP_SPOTS_REGIONAL_SOURCE_ID = "almanac-temp-spots-regional-source"
private const val TEMP_SPOTS_REGIONAL_LAYER_ID = "almanac-temp-spots-regional-layer"
private const val PRESSURE_HIGH_SOURCE_ID = "almanac-pressure-high-source"
private const val PRESSURE_HIGH_LAYER_ID = "almanac-pressure-high-layer"
private const val PRESSURE_LOW_SOURCE_ID = "almanac-pressure-low-source"
private const val PRESSURE_LOW_LAYER_ID = "almanac-pressure-low-layer"
private const val TAPPED_RETICLE_SOURCE_ID = "almanac-tapped-reticle-source"
private const val TAPPED_RETICLE_GLOW_LAYER_ID = "almanac-tapped-reticle-glow"
private const val TAPPED_RETICLE_RING_LAYER_ID = "almanac-tapped-reticle-ring"
private const val TAPPED_RETICLE_CORE_LAYER_ID = "almanac-tapped-reticle-core"

private fun resolveAnchorLayerId(style: Style): String? {
    val preferred = WeatherTileSourceResolver.FIORD_LABEL_ANCHOR_LAYER_ID
    if (style.getLayer(preferred) != null) return preferred
    return style.layers.firstOrNull { layer ->
        layer.id.contains("boundary", ignoreCase = true) ||
            layer.id.contains("place_", ignoreCase = true)
    }?.id
}

private fun syncSmoothImageLayer(
    style: Style,
    bitmap: Bitmap?,
    bounds: MapViewportBounds?,
    opacity: Float,
    activeExternalLayerIds: List<String>
) {
    if (!style.isFullyLoaded) return
    val existingLayer = style.getLayerAs<RasterLayer>(SMOOTH_FIELD_LAYER_ID)
    if (bitmap == null || bitmap.isRecycled || bounds == null || opacity <= 0.01f) {
        existingLayer?.setProperties(PropertyFactory.visibility(Property.NONE))
        return
    }
    val quad = LatLngQuad(
        LatLng(bounds.north, bounds.west), // top-left
        LatLng(bounds.north, bounds.east), // top-right
        LatLng(bounds.south, bounds.east), // bottom-right
        LatLng(bounds.south, bounds.west)  // bottom-left
    )
    val existingSource = style.getSourceAs<ImageSource>(SMOOTH_FIELD_SOURCE_ID)
    if (existingSource != null) {
        existingSource.setImage(bitmap)
        existingSource.setCoordinates(quad)
    } else {
        style.addSource(ImageSource(SMOOTH_FIELD_SOURCE_ID, quad, bitmap))
    }
    if (existingLayer != null) {
        existingLayer.setProperties(
            PropertyFactory.visibility(Property.VISIBLE),
            PropertyFactory.rasterOpacity(opacity),
            PropertyFactory.rasterFadeDuration(120f)
        )
    } else {
        val layer = RasterLayer(SMOOTH_FIELD_LAYER_ID, SMOOTH_FIELD_SOURCE_ID).withProperties(
            PropertyFactory.rasterOpacity(opacity),
            PropertyFactory.rasterResampling(Property.RASTER_RESAMPLING_LINEAR),
            PropertyFactory.rasterFadeDuration(120f)
        )
        // Always stay underneath active satellite/radar raster layers AND underneath map borders/labels
        val firstExtLayerId = activeExternalLayerIds
            .map { "ext-layer-$it" }
            .firstOrNull { style.getLayer(it) != null }
        val anchor = firstExtLayerId ?: resolveAnchorLayerId(style)
        if (anchor != null) {
            style.addLayerBelow(layer, anchor)
        } else {
            style.addLayer(layer)
        }
    }
}

private fun syncExternalRasterLayers(
    style: Style,
    desired: List<ExternalRasterTileLayerSpec>,
    activeIds: MutableList<String>
) {
    if (!style.isFullyLoaded) return
    val desiredIds = desired.map { it.id }.toSet()

    // Remove stale external layers no longer in the active plan
    val toRemove = activeIds.filter { it !in desiredIds }
    for (id in toRemove) {
        val layerId = "ext-layer-$id"
        val sourceId = "ext-src-$id"
        if (style.getLayer(layerId) != null) style.removeLayer(layerId)
        if (style.getSource(sourceId) != null) style.removeSource(sourceId)
        activeIds.remove(id)
    }

    val anchor = resolveAnchorLayerId(style)
    for ((idx, spec) in desired.withIndex()) {
        val layerId = "ext-layer-${spec.id}"
        val sourceId = "ext-src-${spec.id}"
        val existing = style.getLayerAs<RasterLayer>(layerId)
        if (existing != null) {
            existing.setProperties(
                PropertyFactory.visibility(Property.VISIBLE),
                PropertyFactory.rasterOpacity(spec.opacity)
            )
            continue
        }
        val tileSet = TileSet("2.2.0", spec.urlTemplate).apply {
            minZoom = 0f
            maxZoom = spec.maxZoom
            spec.bounds?.let { b ->
                if (b.size == 4) {
                    setBounds(b[0], b[1], b[2], b[3])
                }
            }
        }
        style.addSource(RasterSource(sourceId, tileSet, spec.tileSize))
        val rasterLayer = RasterLayer(layerId, sourceId).withProperties(
            PropertyFactory.rasterOpacity(spec.opacity),
            PropertyFactory.rasterResampling(Property.RASTER_RESAMPLING_LINEAR),
            PropertyFactory.rasterFadeDuration(180f)
        )
        // Preserve bottom-to-top ordering in [desired] even when a lower layer (e.g. radar) arrives after an upper layer (e.g. lightning)
        val nextExistingLayerId = ((idx + 1) until desired.size)
            .map { "ext-layer-${desired[it].id}" }
            .firstOrNull { style.getLayer(it) != null }
        val insertBelow = nextExistingLayerId ?: anchor
        if (insertBelow != null) {
            style.addLayerBelow(rasterLayer, insertBelow)
        } else {
            style.addLayer(rasterLayer)
        }
        if (spec.id !in activeIds) {
            activeIds.add(spec.id)
        }
    }
}

private fun syncIsobarLayer(
    style: Style,
    isobars: List<IsobarContourLine>
) {
    if (!style.isFullyLoaded) return
    val features = isobars.mapNotNull { contour ->
        if (contour.points.size < 2) return@mapNotNull null
        val coords = contour.points.map { Point.fromLngLat(it.longitude, it.latitude) }
        Feature.fromGeometry(LineString.fromLngLats(coords)).apply {
            addNumberProperty("hpa", contour.pressureHpa)
            addStringProperty("label", "${contour.pressureHpa} hPa")
        }
    }
    val collection = FeatureCollection.fromFeatures(features)
    val existingSource = style.getSourceAs<GeoJsonSource>(ISOBAR_SOURCE_ID)
    if (existingSource != null) {
        existingSource.setGeoJson(collection)
    } else {
        style.addSource(GeoJsonSource(ISOBAR_SOURCE_ID, collection))
    }
    val visibility = if (features.isEmpty()) Property.NONE else Property.VISIBLE
    val existingLayer = style.getLayerAs<LineLayer>(ISOBAR_LAYER_ID)
    if (existingLayer != null) {
        existingLayer.setProperties(PropertyFactory.visibility(visibility))
    } else {
        val lineLayer = LineLayer(ISOBAR_LAYER_ID, ISOBAR_SOURCE_ID).withProperties(
            PropertyFactory.lineColor(MapIsobarStroke.toArgb()),
            PropertyFactory.lineWidth(MapTokens.IsobarLineWidthPx),
            PropertyFactory.lineCap(Property.LINE_CAP_ROUND),
            PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND),
            PropertyFactory.lineOpacity(0.86f),
            PropertyFactory.visibility(visibility)
        )
        val anchor = resolveAnchorLayerId(style)
        if (anchor != null) {
            style.addLayerBelow(lineLayer, anchor)
        } else {
            style.addLayer(lineLayer)
        }
    }
    val existingLabelLayer = style.getLayerAs<SymbolLayer>(ISOBAR_LABEL_LAYER_ID)
    if (existingLabelLayer != null) {
        existingLabelLayer.setProperties(PropertyFactory.visibility(visibility))
    } else {
        val labelLayer = SymbolLayer(ISOBAR_LABEL_LAYER_ID, ISOBAR_SOURCE_ID).withProperties(
            PropertyFactory.symbolPlacement(Property.SYMBOL_PLACEMENT_LINE),
            PropertyFactory.symbolSpacing(260f),
            PropertyFactory.textField(Expression.get("label")),
            PropertyFactory.textFont(arrayOf("Noto Sans Bold")),
            PropertyFactory.textSize(11f),
            PropertyFactory.textColor(MapIsobarStroke.toArgb()),
            PropertyFactory.textHaloColor(MapCanvasFallbackBg.toArgb()),
            PropertyFactory.textHaloWidth(1.8f),
            PropertyFactory.textMaxAngle(30f),
            PropertyFactory.visibility(visibility)
        )
        val anchor = resolveAnchorLayerId(style)
        if (anchor != null) {
            style.addLayerBelow(labelLayer, anchor)
        } else {
            style.addLayer(labelLayer)
        }
    }
}

private fun syncIsothermLayer(
    style: Style,
    isotherms: List<IsothermContourLine>
) {
    if (!style.isFullyLoaded) return
    val standardFeatures = isotherms
        .filter { !it.isFreezingLine && it.points.size >= 2 }
        .map { contour ->
            val coords = contour.points.map { Point.fromLngLat(it.longitude, it.latitude) }
            Feature.fromGeometry(LineString.fromLngLats(coords)).apply {
                addNumberProperty("tempC", contour.temperatureC)
                addStringProperty("label", "${contour.temperatureC}°")
            }
        }
    val freezingFeatures = isotherms
        .filter { it.isFreezingLine && it.points.size >= 2 }
        .map { contour ->
            val coords = contour.points.map { Point.fromLngLat(it.longitude, it.latitude) }
            Feature.fromGeometry(LineString.fromLngLats(coords)).apply {
                addNumberProperty("tempC", contour.temperatureC)
                addStringProperty("label", "${contour.temperatureC}°")
            }
        }

    val standardCollection = FeatureCollection.fromFeatures(standardFeatures)
    val existingStandardSource = style.getSourceAs<GeoJsonSource>(ISOTHERM_SOURCE_ID)
    if (existingStandardSource != null) {
        existingStandardSource.setGeoJson(standardCollection)
    } else {
        style.addSource(GeoJsonSource(ISOTHERM_SOURCE_ID, standardCollection))
    }

    val anchor = resolveAnchorLayerId(style)
    val standardVis = if (standardFeatures.isEmpty()) Property.NONE else Property.VISIBLE
    val existingStandardLayer = style.getLayerAs<LineLayer>(ISOTHERM_LAYER_ID)
    if (existingStandardLayer != null) {
        existingStandardLayer.setProperties(PropertyFactory.visibility(standardVis))
    } else {
        val standardLayer = LineLayer(ISOTHERM_LAYER_ID, ISOTHERM_SOURCE_ID).withProperties(
            PropertyFactory.lineColor(MapIsothermStroke.toArgb()),
            PropertyFactory.lineWidth(MapTokens.IsothermLineWidthPx),
            PropertyFactory.lineCap(Property.LINE_CAP_ROUND),
            PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND),
            PropertyFactory.lineOpacity(0.76f),
            PropertyFactory.visibility(standardVis)
        )
        if (anchor != null) {
            style.addLayerBelow(standardLayer, anchor)
        } else {
            style.addLayer(standardLayer)
        }
    }
    val existingStandardLabel = style.getLayerAs<SymbolLayer>(ISOTHERM_LABEL_LAYER_ID)
    if (existingStandardLabel != null) {
        existingStandardLabel.setProperties(PropertyFactory.visibility(standardVis))
    } else {
        val labelLayer = SymbolLayer(ISOTHERM_LABEL_LAYER_ID, ISOTHERM_SOURCE_ID).withProperties(
            PropertyFactory.symbolPlacement(Property.SYMBOL_PLACEMENT_LINE),
            PropertyFactory.symbolSpacing(260f),
            PropertyFactory.textField(Expression.get("label")),
            PropertyFactory.textFont(arrayOf("Noto Sans Bold")),
            PropertyFactory.textSize(10.5f),
            PropertyFactory.textColor(MapIsothermStroke.toArgb()),
            PropertyFactory.textHaloColor(MapCanvasFallbackBg.toArgb()),
            PropertyFactory.textHaloWidth(1.6f),
            PropertyFactory.textMaxAngle(30f),
            PropertyFactory.visibility(standardVis)
        )
        if (anchor != null) {
            style.addLayerBelow(labelLayer, anchor)
        } else {
            style.addLayer(labelLayer)
        }
    }

    val freezingCollection = FeatureCollection.fromFeatures(freezingFeatures)
    val existingFreezingSource = style.getSourceAs<GeoJsonSource>(ISOTHERM_FREEZING_SOURCE_ID)
    if (existingFreezingSource != null) {
        existingFreezingSource.setGeoJson(freezingCollection)
    } else {
        style.addSource(GeoJsonSource(ISOTHERM_FREEZING_SOURCE_ID, freezingCollection))
    }

    val freezingVis = if (freezingFeatures.isEmpty()) Property.NONE else Property.VISIBLE
    val existingFreezingLayer = style.getLayerAs<LineLayer>(ISOTHERM_FREEZING_LAYER_ID)
    if (existingFreezingLayer != null) {
        existingFreezingLayer.setProperties(PropertyFactory.visibility(freezingVis))
    } else {
        val freezingLayer = LineLayer(ISOTHERM_FREEZING_LAYER_ID, ISOTHERM_FREEZING_SOURCE_ID).withProperties(
            PropertyFactory.lineColor(MapIsothermFreezingStroke.toArgb()),
            PropertyFactory.lineWidth(MapTokens.IsothermFreezingLineWidthPx),
            PropertyFactory.lineDasharray(arrayOf(2.5f, 1.5f)),
            PropertyFactory.lineCap(Property.LINE_CAP_ROUND),
            PropertyFactory.lineJoin(Property.LINE_JOIN_ROUND),
            PropertyFactory.lineOpacity(0.95f),
            PropertyFactory.visibility(freezingVis)
        )
        if (anchor != null) {
            style.addLayerBelow(freezingLayer, anchor)
        } else {
            style.addLayer(freezingLayer)
        }
    }
    val existingFreezingLabel = style.getLayerAs<SymbolLayer>(ISOTHERM_FREEZING_LABEL_LAYER_ID)
    if (existingFreezingLabel != null) {
        existingFreezingLabel.setProperties(PropertyFactory.visibility(freezingVis))
    } else {
        val freezingLabelLayer = SymbolLayer(ISOTHERM_FREEZING_LABEL_LAYER_ID, ISOTHERM_FREEZING_SOURCE_ID).withProperties(
            PropertyFactory.symbolPlacement(Property.SYMBOL_PLACEMENT_LINE),
            PropertyFactory.symbolSpacing(220f),
            PropertyFactory.textField(Expression.get("label")),
            PropertyFactory.textFont(arrayOf("Noto Sans Bold")),
            PropertyFactory.textSize(11f),
            PropertyFactory.textColor(MapIsothermFreezingStroke.toArgb()),
            PropertyFactory.textHaloColor(MapCanvasFallbackBg.toArgb()),
            PropertyFactory.textHaloWidth(1.8f),
            PropertyFactory.textMaxAngle(30f),
            PropertyFactory.visibility(freezingVis)
        )
        if (anchor != null) {
            style.addLayerBelow(freezingLabelLayer, anchor)
        } else {
            style.addLayer(freezingLabelLayer)
        }
    }
}

private fun syncFocusCityLayer(
    style: Style,
    lat: Double,
    lon: Double,
    visible: Boolean
) {
    if (!style.isFullyLoaded) return
    val collection = FeatureCollection.fromFeature(
        Feature.fromGeometry(Point.fromLngLat(lon, lat))
    )
    val existingSource = style.getSourceAs<GeoJsonSource>(FOCUS_CITY_SOURCE_ID)
    if (existingSource != null) {
        existingSource.setGeoJson(collection)
    } else {
        style.addSource(GeoJsonSource(FOCUS_CITY_SOURCE_ID, collection))
    }
    val vis = if (visible) Property.VISIBLE else Property.NONE
    val existingLayer = style.getLayerAs<CircleLayer>(FOCUS_CITY_LAYER_ID)
    if (existingLayer != null) {
        existingLayer.setProperties(PropertyFactory.visibility(vis))
    } else {
        style.addLayer(
            CircleLayer(FOCUS_CITY_LAYER_ID, FOCUS_CITY_SOURCE_ID).withProperties(
                PropertyFactory.circleRadius(6f),
                PropertyFactory.circleColor(SunCoreGold.toArgb()),
                PropertyFactory.circleStrokeColor(MapCanvasFallbackBg.toArgb()),
                PropertyFactory.circleStrokeWidth(2.2f),
                PropertyFactory.visibility(vis)
            )
        )
    }
}

private fun syncTemperatureSpotsLayer(
    style: Style,
    spots: List<TemperatureSpotMarker>
) {
    if (!style.isFullyLoaded) return
    val priorityFeatures = mutableListOf<Feature>()
    val regionalFeatures = mutableListOf<Feature>()
    for (spot in spots) {
        val isNamed = spot.isPriorityCity && !spot.placeLabel.isNullOrBlank()
        val label = if (isNamed) "${spot.placeLabel} · ${spot.temperatureC}°" else "${spot.temperatureC}°"
        val feature = Feature.fromGeometry(Point.fromLngLat(spot.longitude, spot.latitude)).apply {
            addStringProperty("label", label)
        }
        if (isNamed) {
            priorityFeatures.add(feature)
        } else {
            regionalFeatures.add(feature)
        }
    }

    val priorityCollection = FeatureCollection.fromFeatures(priorityFeatures)
    val existingPrioritySource = style.getSourceAs<GeoJsonSource>(TEMP_SPOTS_PRIORITY_SOURCE_ID)
    if (existingPrioritySource != null) {
        existingPrioritySource.setGeoJson(priorityCollection)
    } else {
        style.addSource(GeoJsonSource(TEMP_SPOTS_PRIORITY_SOURCE_ID, priorityCollection))
    }
    val priorityVis = if (priorityFeatures.isEmpty()) Property.NONE else Property.VISIBLE
    val existingPriorityLayer = style.getLayerAs<SymbolLayer>(TEMP_SPOTS_PRIORITY_LAYER_ID)
    if (existingPriorityLayer != null) {
        existingPriorityLayer.setProperties(PropertyFactory.visibility(priorityVis))
    } else {
        style.addLayer(
            SymbolLayer(TEMP_SPOTS_PRIORITY_LAYER_ID, TEMP_SPOTS_PRIORITY_SOURCE_ID).withProperties(
                PropertyFactory.textField(Expression.get("label")),
                PropertyFactory.textFont(arrayOf("Noto Sans Bold")),
                PropertyFactory.textSize(13f),
                PropertyFactory.textColor(SunCoreGold.toArgb()),
                PropertyFactory.textHaloColor(MapCanvasFallbackBg.toArgb()),
                PropertyFactory.textHaloWidth(2.4f),
                PropertyFactory.textPadding(12f),
                PropertyFactory.textAllowOverlap(false),
                PropertyFactory.textIgnorePlacement(false),
                PropertyFactory.visibility(priorityVis)
            )
        )
    }

    val regionalCollection = FeatureCollection.fromFeatures(regionalFeatures)
    val existingRegionalSource = style.getSourceAs<GeoJsonSource>(TEMP_SPOTS_REGIONAL_SOURCE_ID)
    if (existingRegionalSource != null) {
        existingRegionalSource.setGeoJson(regionalCollection)
    } else {
        style.addSource(GeoJsonSource(TEMP_SPOTS_REGIONAL_SOURCE_ID, regionalCollection))
    }
    val regionalVis = if (regionalFeatures.isEmpty()) Property.NONE else Property.VISIBLE
    val existingRegionalLayer = style.getLayerAs<SymbolLayer>(TEMP_SPOTS_REGIONAL_LAYER_ID)
    if (existingRegionalLayer != null) {
        existingRegionalLayer.setProperties(PropertyFactory.visibility(regionalVis))
    } else {
        style.addLayerBelow(
            SymbolLayer(TEMP_SPOTS_REGIONAL_LAYER_ID, TEMP_SPOTS_REGIONAL_SOURCE_ID).withProperties(
                PropertyFactory.textField(Expression.get("label")),
                PropertyFactory.textFont(arrayOf("Noto Sans Bold")),
                PropertyFactory.textSize(12f),
                PropertyFactory.textColor(PureWhite.toArgb()),
                PropertyFactory.textHaloColor(MapCanvasFallbackBg.toArgb()),
                PropertyFactory.textHaloWidth(2.2f),
                PropertyFactory.textPadding(14f),
                PropertyFactory.textAllowOverlap(false),
                PropertyFactory.textIgnorePlacement(false),
                PropertyFactory.visibility(regionalVis)
            ),
            TEMP_SPOTS_PRIORITY_LAYER_ID
        )
    }
}

private fun syncPressureCentersLayer(
    style: Style,
    centers: List<PressureCenterMarker>
) {
    if (!style.isFullyLoaded) return
    val highFeatures = centers
        .filter { it.isHigh }
        .map { center ->
            Feature.fromGeometry(Point.fromLngLat(center.longitude, center.latitude)).apply {
                addStringProperty("label", "H\n${center.pressureHpa}")
            }
        }
    val lowFeatures = centers
        .filter { !it.isHigh }
        .map { center ->
            Feature.fromGeometry(Point.fromLngLat(center.longitude, center.latitude)).apply {
                addStringProperty("label", "L\n${center.pressureHpa}")
            }
        }

    fun syncCenterSubset(
        sourceId: String,
        layerId: String,
        features: List<Feature>,
        colorInt: Int
    ) {
        val collection = FeatureCollection.fromFeatures(features)
        val existingSource = style.getSourceAs<GeoJsonSource>(sourceId)
        if (existingSource != null) {
            existingSource.setGeoJson(collection)
        } else {
            style.addSource(GeoJsonSource(sourceId, collection))
        }
        val vis = if (features.isEmpty()) Property.NONE else Property.VISIBLE
        val existingLayer = style.getLayerAs<SymbolLayer>(layerId)
        if (existingLayer != null) {
            existingLayer.setProperties(PropertyFactory.visibility(vis))
        } else {
            style.addLayer(
                SymbolLayer(layerId, sourceId).withProperties(
                    PropertyFactory.textField(Expression.get("label")),
                    PropertyFactory.textFont(arrayOf("Noto Sans Bold")),
                    PropertyFactory.textSize(14f),
                    PropertyFactory.textColor(colorInt),
                    PropertyFactory.textHaloColor(MapCanvasFallbackBg.toArgb()),
                    PropertyFactory.textHaloWidth(2.4f),
                    PropertyFactory.textPadding(10f),
                    PropertyFactory.textAllowOverlap(false),
                    PropertyFactory.visibility(vis)
                )
            )
        }
    }

    syncCenterSubset(PRESSURE_HIGH_SOURCE_ID, PRESSURE_HIGH_LAYER_ID, highFeatures, MapPressureHighBadge.toArgb())
    syncCenterSubset(PRESSURE_LOW_SOURCE_ID, PRESSURE_LOW_LAYER_ID, lowFeatures, MapPressureLowBadge.toArgb())
}

private fun syncTappedReticleLayer(
    style: Style,
    lat: Double?,
    lon: Double?
) {
    if (!style.isFullyLoaded) return
    val features = if (lat != null && lon != null) {
        listOf(Feature.fromGeometry(Point.fromLngLat(lon, lat)))
    } else {
        emptyList()
    }
    val collection = FeatureCollection.fromFeatures(features)
    val existingSource = style.getSourceAs<GeoJsonSource>(TAPPED_RETICLE_SOURCE_ID)
    if (existingSource != null) {
        existingSource.setGeoJson(collection)
    } else {
        style.addSource(GeoJsonSource(TAPPED_RETICLE_SOURCE_ID, collection))
    }
    val vis = if (features.isEmpty()) Property.NONE else Property.VISIBLE
    val existingGlow = style.getLayerAs<CircleLayer>(TAPPED_RETICLE_GLOW_LAYER_ID)
    if (existingGlow != null) {
        existingGlow.setProperties(PropertyFactory.visibility(vis))
    } else {
        style.addLayer(
            CircleLayer(TAPPED_RETICLE_GLOW_LAYER_ID, TAPPED_RETICLE_SOURCE_ID).withProperties(
                PropertyFactory.circleRadius(16f),
                PropertyFactory.circleColor(MapHudReticleGlow.toArgb()),
                PropertyFactory.visibility(vis)
            )
        )
    }
    val existingRing = style.getLayerAs<CircleLayer>(TAPPED_RETICLE_RING_LAYER_ID)
    if (existingRing != null) {
        existingRing.setProperties(PropertyFactory.visibility(vis))
    } else {
        style.addLayer(
            CircleLayer(TAPPED_RETICLE_RING_LAYER_ID, TAPPED_RETICLE_SOURCE_ID).withProperties(
                PropertyFactory.circleRadius(11f),
                PropertyFactory.circleColor(Transparent.toArgb()),
                PropertyFactory.circleStrokeColor(MapHudReticleCore.toArgb()),
                PropertyFactory.circleStrokeWidth(2.4f),
                PropertyFactory.visibility(vis)
            )
        )
    }
    val existingCore = style.getLayerAs<CircleLayer>(TAPPED_RETICLE_CORE_LAYER_ID)
    if (existingCore != null) {
        existingCore.setProperties(PropertyFactory.visibility(vis))
    } else {
        style.addLayer(
            CircleLayer(TAPPED_RETICLE_CORE_LAYER_ID, TAPPED_RETICLE_SOURCE_ID).withProperties(
                PropertyFactory.circleRadius(4f),
                PropertyFactory.circleColor(SunCoreGold.toArgb()),
                PropertyFactory.visibility(vis)
            )
        )
    }
}
