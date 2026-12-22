package com.google.weatherapp.ui.map

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.google.weatherapp.data.api.ApiClient
import com.google.weatherapp.data.map.*
import com.google.weatherapp.data.model.LiveSatelliteStormObservation
import com.google.weatherapp.data.model.SavedLocation
import com.google.weatherapp.data.model.SevereAlertInfo
import com.google.weatherapp.data.model.SeverityRiskLevel
import com.google.weatherapp.data.repository.WeatherMapper
import com.google.weatherapp.theme.*
import com.google.weatherapp.ui.components.luminousGlass
import java.time.ZoneId
import java.util.Locale
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Immutable snapshot captured once when launching WeatherMapScreen so background
 * dashboard refreshes never reset or stall the active map session.
 */
data class WeatherMapLaunchConfig(
    val latitude: Double,
    val longitude: Double,
    val placeName: String,
    val timezone: String?,
    val initialLayer: WeatherMapLayer = WeatherMapLayer.WIND,
    val sessionId: Long = System.nanoTime()
)

/**
 * Full-screen Windy-inspired Weather Map styled natively in Almanac's Luminous Glass theme.
 * Opened from the top-right Options dropdown or contextual expanded-card shortcuts.
 * Displays 100% real data (OpenFreeMap Fiord + EUMETSAT MTG space satellite + Open-Meteo + Visual Crossing).
 */
@Composable
fun WeatherMapScreen(
    launchConfig: WeatherMapLaunchConfig,
    gpsLocation: SavedLocation?,
    savedLocations: List<SavedLocation>,
    activeAlert: SevereAlertInfo?,
    onBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    BackHandler(onBack = onBack)

    val initialLatitude = launchConfig.latitude
    val initialLongitude = launchConfig.longitude
    val initialPlaceName = launchConfig.placeName
    val initialTimezone = launchConfig.timezone
    val initialLayer = launchConfig.initialLayer

    val coroutineScope = rememberCoroutineScope()
    val initialZone = remember(launchConfig.sessionId) {
        WeatherMapper.parseZoneIdOrNull(initialTimezone) ?: ZoneId.systemDefault()
    }
    val initialPriorityPlaces = remember(launchConfig.sessionId, gpsLocation, savedLocations) {
        buildList {
            if (initialPlaceName.isNotBlank()) {
                add(initialPlaceName to GeoPoint(initialLatitude, initialLongitude))
            }
            gpsLocation?.let { loc ->
                add(loc.name to GeoPoint(loc.latitude, loc.longitude))
            }
            savedLocations.forEach { loc ->
                add(loc.name to GeoPoint(loc.latitude, loc.longitude))
            }
        }
    }
    val controller = remember(launchConfig.sessionId) {
        WeatherMapStateHolder(
            scope = coroutineScope,
            initialLayer = initialLayer,
            initialLatitude = initialLatitude,
            initialLongitude = initialLongitude,
            initialPlaceName = initialPlaceName,
            initialZoneId = initialZone,
            initialPriorityPlaces = initialPriorityPlaces,
            liveStormClient = ApiClient.eumetsatLiveStormClient
        )
    }
    DisposableEffect(controller) {
        onDispose { controller.dispose() }
    }

    val uiState by controller.uiState.collectAsStateWithLifecycle()
    var cameraCommand by remember(launchConfig.sessionId) { mutableStateOf<MapCameraCommand?>(null) }
    var showCityJumpMenu by remember { mutableStateOf(false) }
    var focusedAnchorLat by remember(launchConfig.sessionId) { mutableDoubleStateOf(initialLatitude) }
    var focusedAnchorLon by remember(launchConfig.sessionId) { mutableDoubleStateOf(initialLongitude) }
    var focusedZoneId by remember(launchConfig.sessionId) { mutableStateOf(initialZone) }
    var cameraBearing by remember(launchConfig.sessionId) { mutableDoubleStateOf(0.0) }
    var showStormBanner by remember(launchConfig.sessionId) { mutableStateOf(false) }
    var isBasemapReady by remember(launchConfig.sessionId) { mutableStateOf(false) }
    var basemapError by remember(launchConfig.sessionId) { mutableStateOf<String?>(null) }
    var styleReloadToken by remember(launchConfig.sessionId) { mutableLongStateOf(0L) }

    LaunchedEffect(uiState.focusedPlaceName, focusedAnchorLat, focusedAnchorLon, gpsLocation, savedLocations) {
        val places = buildList {
            if (uiState.focusedPlaceName.isNotBlank()) {
                add(uiState.focusedPlaceName to GeoPoint(focusedAnchorLat, focusedAnchorLon))
            }
            gpsLocation?.let { loc ->
                add(loc.name to GeoPoint(loc.latitude, loc.longitude))
            }
            savedLocations.forEach { loc ->
                add(loc.name to GeoPoint(loc.latitude, loc.longitude))
            }
        }
        controller.updatePriorityPlaces(places)
    }

    val effectiveSatelliteObs = uiState.liveStormObservation ?: activeAlert?.liveSatellite
    val hasAlertToSurface = (activeAlert != null &&
        (activeAlert.riskLevel.ordinal >= SeverityRiskLevel.HIGH.ordinal ||
            activeAlert.liveSatellite?.hasActiveStormOrLightning == true)) ||
        effectiveSatelliteObs?.hasActiveStormOrLightning == true

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(MapCanvasFallbackBg)
    ) {
        // 1. Full-bleed native GPU Fiord vector map + native symbol/contour overlays + 60fps wind particles
        MapLibreWeatherCanvas(
            initialLatitude = initialLatitude,
            initialLongitude = initialLongitude,
            focusedAnchorLat = focusedAnchorLat,
            focusedAnchorLon = focusedAnchorLon,
            uiState = uiState,
            cameraCommand = cameraCommand,
            styleReloadToken = styleReloadToken,
            onViewportIdle = { bounds -> controller.onViewportIdle(bounds) },
            onMapTapped = { lat, lon -> controller.onMapTapped(lat, lon) },
            onCameraBearingChanged = { bearing -> cameraBearing = bearing },
            onBasemapReadyChanged = { ready -> isBasemapReady = ready },
            onBasemapErrorChanged = { err -> basemapError = err },
            modifier = Modifier.fillMaxSize()
        )

        // 2. Top Floating Luminous Glass Header & Sub-Mode Chips
        Column(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
                .statusBarsPadding()
                .padding(horizontal = SpacingTokens.Medium, vertical = SpacingTokens.Small),
            verticalArrangement = Arrangement.spacedBy(SpacingTokens.Small)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(SpacingTokens.Small)
            ) {
                // Back button
                MapCircularGlassButton(
                    icon = Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = "Back to weather dashboard",
                    onClick = onBack
                )

                // City & Honest Source Status Pill (tap to quick-jump saved cities)
                Box(modifier = Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                        modifier = Modifier
                            .fillMaxWidth()
                            .luminousGlass(
                                cornerRadius = CornerTokens.Pill,
                                overrideTopColor = MapHudSurfaceTop,
                                overrideBottomColor = MapHudSurfaceBottom
                            )
                            .clickable { showCityJumpMenu = true }
                            .padding(horizontal = SpacingTokens.Medium, vertical = SpacingTokens.Small)
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(SpacingTokens.ExtraSmall)
                            ) {
                                Text(
                                    text = uiState.focusedPlaceName,
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.SemiBold,
                                    color = SkyTextPrimary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f, fill = false)
                                )
                                Icon(
                                    imageVector = Icons.Default.KeyboardArrowDown,
                                    contentDescription = "Jump to city",
                                    tint = SkyTextSecondary,
                                    modifier = Modifier.size(IconSizeTokens.Micro)
                                )
                            }
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(SpacingTokens.ExtraSmall)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(IconSizeTokens.StatusDot)
                                        .clip(CircleShape)
                                        .background(
                                            if (uiState.hourOffset <= 0) MapHudLivePulseGreen else SunCoreGold
                                        )
                                )
                                Text(
                                    text = uiState.tilePlan.sourceBadge,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = SkyTextSecondary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }

                        if (!isBasemapReady || uiState.gridStatus is WeatherMapGridStatus.Loading) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(IconSizeTokens.Small),
                                strokeWidth = BorderTokens.Thick,
                                color = PrimaryDark
                            )
                        }
                    }

                    DropdownMenu(
                        expanded = showCityJumpMenu,
                        onDismissRequest = { showCityJumpMenu = false },
                        shape = RoundedCornerShape(CornerTokens.Large),
                        containerColor = GlassMenuContainer,
                        border = BorderStroke(BorderTokens.Hairline, GlassMenuBorder)
                    ) {
                        val jumpTargets = buildList {
                            gpsLocation?.let { add(it) }
                            savedLocations.forEach { loc ->
                                if (gpsLocation == null ||
                                    kotlin.math.abs(loc.latitude - gpsLocation.latitude) > 0.02 ||
                                    kotlin.math.abs(loc.longitude - gpsLocation.longitude) > 0.02
                                ) {
                                    add(loc)
                                }
                            }
                        }
                        if (jumpTargets.isEmpty()) {
                            DropdownMenuItem(
                                text = { Text(initialPlaceName, color = SkyTextPrimary) },
                                leadingIcon = {
                                    Icon(Icons.Default.MyLocation, null, tint = SunCoreGold)
                                },
                                onClick = {
                                    showCityJumpMenu = false
                                    cameraCommand = MapCameraCommand(
                                        latitude = initialLatitude,
                                        longitude = initialLongitude,
                                        zoom = 6.2,
                                        token = System.nanoTime()
                                    )
                                }
                            )
                        } else {
                            jumpTargets.forEach { loc ->
                                DropdownMenuItem(
                                    text = {
                                        Column {
                                            Text(
                                                text = loc.name,
                                                style = MaterialTheme.typography.bodyMedium,
                                                fontWeight = FontWeight.Medium,
                                                color = SkyTextPrimary
                                            )
                                            if (loc.displaySubtitle.isNotBlank()) {
                                                Text(
                                                    text = loc.displaySubtitle,
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = SkyTextMuted
                                                )
                                            }
                                        }
                                    },
                                    leadingIcon = {
                                        Icon(
                                            imageVector = if (loc.isCurrentGps) Icons.Default.MyLocation else Icons.Default.LocationOn,
                                            contentDescription = null,
                                            tint = if (loc.isCurrentGps) SunCoreGold else PrimaryDark
                                        )
                                    },
                                    onClick = {
                                        showCityJumpMenu = false
                                        val z = WeatherMapper.parseZoneIdOrNull(loc.timezone)
                                        focusedAnchorLat = loc.latitude
                                        focusedAnchorLon = loc.longitude
                                        focusedZoneId = z ?: initialZone
                                        controller.updateFocusLocation(loc.name, loc.latitude, loc.longitude, z)
                                        cameraCommand = MapCameraCommand(
                                            latitude = loc.latitude,
                                            longitude = loc.longitude,
                                            zoom = 6.2,
                                            token = System.nanoTime()
                                        )
                                    }
                                )
                            }
                        }
                    }
                }

                // Flowing Wind Streamlines Toggle (works over ANY layer, Windy-style!)
                MapCircularGlassButton(
                    icon = Icons.Default.Air,
                    contentDescription = if (uiState.showWindStreamlines) "Hide flowing wind lines" else "Show flowing wind lines",
                    isActive = uiState.showWindStreamlines,
                    onClick = { controller.toggleWindStreamlines() }
                )

                // Re-center on active focused location (keeps chosen city intact!)
                MapCircularGlassButton(
                    icon = Icons.Default.MyLocation,
                    contentDescription = "Center map on active city",
                    onClick = {
                        controller.updateFocusLocation(
                            uiState.focusedPlaceName,
                            focusedAnchorLat,
                            focusedAnchorLon,
                            focusedZoneId
                        )
                        cameraCommand = MapCameraCommand(
                            latitude = focusedAnchorLat,
                            longitude = focusedAnchorLon,
                            zoom = 6.2,
                            token = System.nanoTime()
                        )
                    }
                )
            }

            // Auto-hiding North Compass Reset Pill when map is rotated
            AnimatedVisibility(visible = abs(cameraBearing) >= 2.0, enter = fadeIn(), exit = fadeOut()) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(SpacingTokens.ExtraSmall),
                    modifier = Modifier
                        .defaultMinSize(minWidth = SpacingTokens.Jumbo, minHeight = SpacingTokens.Jumbo)
                        .luminousGlass(
                            cornerRadius = CornerTokens.Pill,
                            accentBorderColor = GlassActiveBorderGold,
                            overrideTopColor = MapHudElevatedTop,
                            overrideBottomColor = MapHudElevatedBottom
                        )
                        .clickable {
                            cameraCommand = MapCameraCommand(
                                latitude = focusedAnchorLat,
                                longitude = focusedAnchorLon,
                                zoom = 6.2,
                                token = System.nanoTime(),
                                bearingOnly = true
                            )
                        }
                        .padding(horizontal = SpacingTokens.Medium, vertical = SpacingTokens.ExtraSmall)
                ) {
                    Icon(
                        imageVector = Icons.Default.Navigation,
                        contentDescription = "Reset map North",
                        tint = SunCoreGold,
                        modifier = Modifier
                            .size(IconSizeTokens.Micro)
                            .graphicsLayer { rotationZ = -cameraBearing.toFloat() }
                    )
                    Text(
                        text = "N",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Bold,
                        color = SkyTextPrimary
                    )
                }
            }

            // Contextual Sub-Mode Chips + Active Alert Pill (visible on all layers)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(SpacingTokens.Small),
                verticalAlignment = Alignment.CenterVertically
            ) {
                when (uiState.selectedLayer) {
                    WeatherMapLayer.WIND -> {
                        WindMetricMode.entries.forEach { mode ->
                            MapSubModeChip(
                                label = mode.label,
                                selected = uiState.windMetricMode == mode,
                                onClick = { controller.setWindMetricMode(mode) }
                            )
                        }
                    }

                    WeatherMapLayer.STORMS -> {
                        if (uiState.hourOffset <= 0) {
                            MapSubModeChip(
                                label = if (uiState.inEumetsatCoverage) "15m Loop" else "Radar Loop",
                                icon = Icons.Default.History,
                                selected = uiState.radarLoopEnabled,
                                activeTint = RainDropCyan,
                                onClick = { controller.toggleRadarLoop() }
                            )
                        }
                        val supportsLightning = (uiState.inEumetsatCoverage && uiState.hourOffset <= 0) ||
                            (uiState.inUsCoverage && uiState.hourOffset == 0)
                        if (supportsLightning) {
                            MapSubModeChip(
                                label = "Lightning",
                                icon = Icons.Default.ElectricBolt,
                                selected = uiState.showLightning,
                                activeTint = MapHudLightningAccent,
                                onClick = { controller.toggleLightning() }
                            )
                        }
                        if (uiState.hourOffset <= 0 && uiState.tilePlan.rasterLayers.isNotEmpty()) {
                            MapSubModeChip(
                                label = "Storm Energy",
                                icon = Icons.Default.Thunderstorm,
                                selected = uiState.showStormEnergy,
                                activeTint = MapHudStormAccent,
                                onClick = { controller.toggleStormEnergy() }
                            )
                        }
                    }

                    WeatherMapLayer.SATELLITE -> {
                        if (uiState.hourOffset <= 0 && uiState.inEumetsatCoverage) {
                            MapSubModeChip(
                                label = "15m Loop",
                                icon = Icons.Default.History,
                                selected = uiState.radarLoopEnabled,
                                activeTint = RainDropCyan,
                                onClick = { controller.toggleRadarLoop() }
                            )
                            SatelliteMode.entries.forEach { mode ->
                                MapSubModeChip(
                                    label = mode.label,
                                    selected = uiState.satelliteMode == mode,
                                    onClick = { controller.setSatelliteMode(mode) }
                                )
                            }
                        }
                    }

                    WeatherMapLayer.TEMPERATURE -> {
                        MapSubModeChip(
                            label = "Temp Values",
                            icon = Icons.Default.Thermostat,
                            selected = uiState.showTemperatureBadges,
                            onClick = { controller.toggleTemperatureBadges() }
                        )
                        MapSubModeChip(
                            label = "Contours (4°C)",
                            icon = Icons.Default.Timeline,
                            selected = uiState.showIsotherms,
                            onClick = { controller.toggleIsotherms() }
                        )
                    }

                    WeatherMapLayer.PRESSURE -> Unit
                }

                if (hasAlertToSurface) {
                    val chipTitle = effectiveSatelliteObs?.formatCompactSummary()
                        ?: activeAlert?.title
                        ?: "Storm Watch"
                    MapAlertBadgeChip(
                        title = chipTitle,
                        onClick = {
                            if (uiState.selectedLayer != WeatherMapLayer.STORMS) {
                                controller.selectLayer(WeatherMapLayer.STORMS)
                            }
                            showStormBanner = !showStormBanner
                        }
                    )
                }
            }

            // Expandable Storm Arrival Banner
            AnimatedVisibility(visible = showStormBanner && hasAlertToSurface, enter = fadeIn(), exit = fadeOut()) {
                val arrivalText = effectiveSatelliteObs?.formatCompactSummary()
                    ?: activeAlert?.subtitle
                    ?: activeAlert?.title
                    ?: "Active storm cell nearby"
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(SpacingTokens.Small),
                    modifier = Modifier
                        .fillMaxWidth()
                        .luminousGlass(
                            cornerRadius = CornerTokens.Medium,
                            accentBorderColor = AlertSevereBorder,
                            overrideTopColor = AlertSevereContainer,
                            overrideBottomColor = MapHudSurfaceBottom
                        )
                        .padding(horizontal = SpacingTokens.Medium, vertical = SpacingTokens.Small)
                ) {
                    Icon(
                        imageVector = Icons.Default.Thunderstorm,
                        contentDescription = null,
                        tint = MapHudLightningAccent,
                        modifier = Modifier.size(IconSizeTokens.Small)
                    )
                    Text(
                        text = arrivalText,
                        style = MaterialTheme.typography.labelMedium,
                        color = SkyTextPrimary,
                        modifier = Modifier.weight(1f)
                    )
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .size(SpacingTokens.Jumbo)
                            .clip(CircleShape)
                            .clickable { showStormBanner = false }
                    ) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = "Dismiss storm summary",
                            tint = SkyTextSecondary,
                            modifier = Modifier.size(IconSizeTokens.Micro)
                        )
                    }
                }
            }

            // Honest Error / Rate-Limit Banner (basemap OR weather grid — never hides failures)
            val errStatus = uiState.gridStatus as? WeatherMapGridStatus.Error
            val bannerMessage = basemapError ?: errStatus?.message
            AnimatedVisibility(visible = bannerMessage != null, enter = fadeIn(), exit = fadeOut()) {
                if (bannerMessage != null) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                        modifier = Modifier
                            .fillMaxWidth()
                            .luminousGlass(
                                cornerRadius = CornerTokens.Medium,
                                accentBorderColor = AlertWarningBorder,
                                overrideTopColor = AlertWarningContainer,
                                overrideBottomColor = MapHudSurfaceBottom
                            )
                            .padding(horizontal = SpacingTokens.Medium, vertical = SpacingTokens.ExtraSmall)
                    ) {
                        Text(
                            text = bannerMessage,
                            style = MaterialTheme.typography.labelMedium,
                            color = SkyTextPrimary,
                            modifier = Modifier.weight(1f)
                        )
                        Spacer(modifier = Modifier.width(SpacingTokens.Small))
                        Box(
                            contentAlignment = Alignment.Center,
                            modifier = Modifier
                                .defaultMinSize(minWidth = SpacingTokens.Jumbo, minHeight = SpacingTokens.Jumbo)
                                .clip(RoundedCornerShape(CornerTokens.Pill))
                                .clickable {
                                    if (basemapError != null || !isBasemapReady) {
                                        styleReloadToken += 1L
                                    }
                                    controller.retryFetch()
                                }
                                .padding(horizontal = SpacingTokens.Small)
                        ) {
                            Text(
                                text = "Retry",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.Bold,
                                color = SunCoreGold
                            )
                        }
                    }
                }
            }
        }

        // 3. Right-Edge Vertical Frosted Layer Rail (Windy Ergonomics)
        Column(
            modifier = Modifier
                .align(Alignment.CenterEnd)
                .displayCutoutPadding()
                .navigationBarsPadding()
                .padding(end = SpacingTokens.Small)
                .width(MapTokens.LayerRailWidth)
                .verticalScroll(rememberScrollState())
                .luminousGlass(
                    cornerRadius = CornerTokens.Large,
                    overrideTopColor = MapHudSurfaceTop,
                    overrideBottomColor = MapHudSurfaceBottom
                )
                .padding(vertical = SpacingTokens.ExtraSmall, horizontal = SpacingTokens.ExtraSmall),
            verticalArrangement = Arrangement.spacedBy(SpacingTokens.Micro),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            WeatherMapLayer.entries.forEach { layer ->
                val isSelected = uiState.selectedLayer == layer
                MapLayerRailItem(
                    layer = layer,
                    selected = isSelected,
                    onClick = { controller.selectLayer(layer) }
                )
            }
        }

        // 4. Bottom Stack: Tap-Anywhere Readout Card + Legend & Playable Timeline Dock
        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = SpacingTokens.Medium, vertical = SpacingTokens.Small),
            verticalArrangement = Arrangement.spacedBy(SpacingTokens.Small),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            AnimatedVisibility(
                visible = uiState.tappedReading != null,
                enter = slideInVertically { it / 2 } + fadeIn(),
                exit = slideOutVertically { it / 2 } + fadeOut()
            ) {
                uiState.tappedReading?.let { reading ->
                    MapPointInspectorCard(
                        reading = reading,
                        focusedLat = focusedAnchorLat,
                        focusedLon = focusedAnchorLon,
                        focusedPlaceName = uiState.focusedPlaceName,
                        liveSatellite = effectiveSatelliteObs,
                        hourlyTemps = uiState.tappedHourlyTemps,
                        hourlyPrecip = uiState.tappedHourlyPrecip,
                        onDismiss = { controller.dismissTappedReading() },
                        modifier = Modifier.widthIn(max = MapTokens.InspectorMaxWidth)
                    )
                }
            }

            MapBottomTimelineDock(
                uiState = uiState,
                onTogglePlay = { controller.togglePlayback() },
                onScrubHour = { hour -> controller.setHourOffset(hour, fromUserScrub = true) },
                onScrubLoopIndex = { idx -> controller.setRadarLoopIndex(idx, fromUserScrub = true) },
                onJumpNow = {
                    if (uiState.radarLoopEnabled) {
                        controller.toggleRadarLoop()
                    }
                    controller.setHourOffset(0, fromUserScrub = true)
                }
            )
        }
    }
}

@Composable
private fun MapCircularGlassButton(
    icon: ImageVector,
    contentDescription: String,
    isActive: Boolean = false,
    onClick: () -> Unit
) {
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .size(MapTokens.TopControlButtonSize)
            .luminousGlass(
                cornerRadius = CornerTokens.Pill,
                accentBorderColor = if (isActive) GlassActiveBorderGold else null,
                overrideTopColor = if (isActive) MapHudElevatedTop else MapHudSurfaceTop,
                overrideBottomColor = if (isActive) MapHudElevatedBottom else MapHudSurfaceBottom
            )
            .clickable(onClick = onClick)
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            tint = if (isActive) SunCoreGold else SkyTextPrimary,
            modifier = Modifier.size(IconSizeTokens.Small)
        )
    }
}

@Composable
private fun MapSubModeChip(
    label: String,
    selected: Boolean,
    icon: ImageVector? = null,
    activeTint: Color = SunCoreGold,
    onClick: () -> Unit
) {
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .defaultMinSize(minHeight = SpacingTokens.Jumbo)
            .clickable(onClick = onClick)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(SpacingTokens.ExtraSmall),
            modifier = Modifier
                .height(MapTokens.SubModeChipHeight)
                .luminousGlass(
                    cornerRadius = CornerTokens.Pill,
                    accentBorderColor = if (selected) activeTint.copy(alpha = 0.85f) else null,
                    overrideTopColor = if (selected) MapHudElevatedTop else MapHudSurfaceTop,
                    overrideBottomColor = if (selected) MapHudElevatedBottom else MapHudSurfaceBottom
                )
                .padding(horizontal = SpacingTokens.Medium)
        ) {
            if (icon != null) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = if (selected) activeTint else SkyTextMuted,
                    modifier = Modifier.size(IconSizeTokens.Micro)
                )
            }
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                color = if (selected) SkyTextPrimary else SkyTextMuted
            )
        }
    }
}

@Composable
private fun MapAlertBadgeChip(
    title: String,
    onClick: () -> Unit
) {
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .defaultMinSize(minHeight = SpacingTokens.Jumbo)
            .clickable(onClick = onClick)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(SpacingTokens.ExtraSmall),
            modifier = Modifier
                .height(MapTokens.SubModeChipHeight)
                .luminousGlass(
                    cornerRadius = CornerTokens.Pill,
                    accentBorderColor = AlertSevereBorder,
                    overrideTopColor = AlertSevereContainer,
                    overrideBottomColor = MapHudSurfaceBottom
                )
                .padding(horizontal = SpacingTokens.Medium)
        ) {
            Icon(
                imageVector = Icons.Default.Warning,
                contentDescription = "View active storm warning on Storms layer",
                tint = SunCoreGold,
                modifier = Modifier.size(IconSizeTokens.Micro)
            )
            Text(
                text = title,
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.SemiBold,
                color = AlertSevereOnContainer,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun MapLayerRailItem(
    layer: WeatherMapLayer,
    selected: Boolean,
    onClick: () -> Unit
) {
    val icon = when (layer) {
        WeatherMapLayer.WIND -> Icons.Default.Air
        WeatherMapLayer.STORMS -> Icons.Default.Thunderstorm
        WeatherMapLayer.SATELLITE -> Icons.Default.SatelliteAlt
        WeatherMapLayer.TEMPERATURE -> Icons.Default.Thermostat
        WeatherMapLayer.PRESSURE -> Icons.Default.Compress
    }
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
        modifier = Modifier
            .fillMaxWidth()
            .height(MapTokens.LayerRailItemHeight)
            .clip(RoundedCornerShape(CornerTokens.Medium))
            .background(if (selected) MapHudActiveChipFill else Transparent)
            .then(
                if (selected) {
                    Modifier.border(
                        width = BorderTokens.Hairline,
                        color = GlassActiveBorderGold,
                        shape = RoundedCornerShape(CornerTokens.Medium)
                    )
                } else {
                    Modifier
                }
            )
            .clickable(onClick = onClick)
            .padding(vertical = SpacingTokens.ExtraSmall)
    ) {
        Icon(
            imageVector = icon,
            contentDescription = layer.fullTitle,
            tint = if (selected) SunCoreGold else SkyTextSecondary,
            modifier = Modifier.size(MapTokens.LayerRailIconSize)
        )
        Spacer(modifier = Modifier.height(SpacingTokens.Micro))
        Text(
            text = layer.shortLabel,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            color = if (selected) SkyTextPrimary else SkyTextMuted,
            maxLines = 1
        )
    }
}

@Composable
private fun MapPointInspectorCard(
    reading: MapPointReading,
    focusedLat: Double,
    focusedLon: Double,
    focusedPlaceName: String,
    liveSatellite: LiveSatelliteStormObservation?,
    hourlyTemps: List<Pair<String, Double>>,
    hourlyPrecip: List<Double>,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    var showForecastChart by remember(reading.latitude, reading.longitude) { mutableStateOf(false) }
    val coordLabel = String.format(
        Locale.US,
        "%.2f°%s, %.2f°%s",
        abs(reading.latitude),
        if (reading.latitude >= 0) "N" else "S",
        abs(reading.longitude),
        if (reading.longitude >= 0) "E" else "W"
    )
    val distanceLabel = remember(reading.latitude, reading.longitude, focusedLat, focusedLon, focusedPlaceName) {
        formatRelativeDistanceAndBearing(
            fromLat = focusedLat,
            fromLon = focusedLon,
            toLat = reading.latitude,
            toLon = reading.longitude,
            placeName = focusedPlaceName
        )
    }
    Column(
        modifier = modifier
            .fillMaxWidth()
            .luminousGlass(
                cornerRadius = CornerTokens.Large,
                overrideTopColor = MapHudElevatedTop,
                overrideBottomColor = MapHudElevatedBottom
            )
            .padding(horizontal = SpacingTokens.Base, vertical = SpacingTokens.Medium),
        verticalArrangement = Arrangement.spacedBy(SpacingTokens.Small)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = reading.placeLabel ?: coordLabel,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = SkyTextPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = if (distanceLabel != null) {
                        "${reading.timeLabel} · $distanceLabel"
                    } else {
                        "${reading.timeLabel} · Model Grid"
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = SkyTextMuted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .size(SpacingTokens.Jumbo)
                    .clip(CircleShape)
                    .clickable(onClick = onDismiss)
            ) {
                Icon(
                    imageVector = Icons.Default.Close,
                    contentDescription = "Close location readout",
                    tint = SkyTextSecondary,
                    modifier = Modifier.size(IconSizeTokens.Small)
                )
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            InspectorMetricCell(
                label = "WIND",
                value = "${reading.windSpeedKmH} km/h ${reading.windCompassFrom}",
                sub = "Gusts ${reading.windGustKmH} km/h"
            )
            InspectorMetricCell(
                label = "TEMP",
                value = String.format(Locale.US, "%.1f°C", reading.temperatureC),
                sub = "Clouds ${reading.cloudCoverPct}%"
            )
            InspectorMetricCell(
                label = "PRESSURE",
                value = "${reading.pressureHpa} hPa",
                sub = if (reading.precipitationMmH >= 0.1) {
                    String.format(Locale.US, "Rain %.1f mm/h", reading.precipitationMmH)
                } else {
                    "Dry"
                }
            )
        }

        val satSummary = liveSatellite?.formatCompactSummary()
        if (!satSummary.isNullOrBlank()) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(SpacingTokens.ExtraSmall)
            ) {
                Icon(
                    imageVector = Icons.Default.SatelliteAlt,
                    contentDescription = null,
                    tint = RainDropCyan,
                    modifier = Modifier.size(IconSizeTokens.Micro)
                )
                Text(
                    text = satSummary,
                    style = MaterialTheme.typography.labelSmall,
                    color = SkyTextSecondary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (reading.capeJkg >= 150 || reading.isThunderstormCode) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(SpacingTokens.ExtraSmall),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(
                        imageVector = Icons.Default.ElectricBolt,
                        contentDescription = null,
                        tint = MapHudLightningAccent,
                        modifier = Modifier.size(IconSizeTokens.Micro)
                    )
                    Text(
                        text = "Storm Energy: ${reading.capeJkg} J/kg · ${reading.capeTier.label}",
                        style = MaterialTheme.typography.labelSmall,
                        color = SkyTextSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            } else {
                Spacer(modifier = Modifier.weight(1f))
            }

            if (hourlyTemps.size >= 4) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(SpacingTokens.Micro),
                    modifier = Modifier
                        .defaultMinSize(minHeight = SpacingTokens.Jumbo)
                        .clip(RoundedCornerShape(CornerTokens.Pill))
                        .clickable { showForecastChart = !showForecastChart }
                        .padding(horizontal = SpacingTokens.Small)
                ) {
                    Text(
                        text = "48h Forecast",
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = SunCoreGold
                    )
                    Icon(
                        imageVector = if (showForecastChart) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                        contentDescription = "Toggle 48-hour forecast sparkline",
                        tint = SunCoreGold,
                        modifier = Modifier.size(IconSizeTokens.Micro)
                    )
                }
            }
        }

        AnimatedVisibility(visible = showForecastChart && hourlyTemps.size >= 4) {
            PointInspectorSparkline(
                hourlyTemps = hourlyTemps,
                hourlyPrecip = hourlyPrecip
            )
        }
    }
}

@Composable
private fun PointInspectorSparkline(
    hourlyTemps: List<Pair<String, Double>>,
    hourlyPrecip: List<Double>
) {
    val temps = remember(hourlyTemps) { hourlyTemps.map { it.second.toFloat() } }
    val minT = temps.minOrNull() ?: 0f
    val maxT = temps.maxOrNull() ?: 1f
    val maxRain = remember(hourlyPrecip) { hourlyPrecip.maxOrNull()?.toFloat()?.coerceAtLeast(1f) ?: 1f }
    val density = LocalDensity.current
    val strokePx = with(density) { BorderTokens.Thick.toPx() }

    Column(
        verticalArrangement = Arrangement.spacedBy(SpacingTokens.ExtraSmall),
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(CornerTokens.Medium))
            .background(MapHudSurfaceTop)
            .padding(SpacingTokens.Small)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = String.format(Locale.US, "%.0f°..%.0f°C over 48h", minT, maxT),
                style = MaterialTheme.typography.labelSmall,
                color = SkyTextSecondary
            )
            val totalRain = hourlyPrecip.sum()
            if (totalRain >= 0.2) {
                Text(
                    text = String.format(Locale.US, "%.1f mm rain", totalRain),
                    style = MaterialTheme.typography.labelSmall,
                    color = RainDropCyan
                )
            }
        }
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(SpacingTokens.Jumbo)
        ) {
            if (temps.size < 2) return@Canvas
            val w = size.width
            val h = size.height
            val span = (maxT - minT).coerceAtLeast(2f)
            val barW = (w / temps.size.toFloat()).coerceAtLeast(2f)
            for (i in hourlyPrecip.indices) {
                val p = hourlyPrecip[i].toFloat()
                if (p > 0.05f) {
                    val bh = (p / maxRain).coerceIn(0.08f, 0.7f) * h
                    drawRect(
                        color = RainDropCyan.copy(alpha = 0.45f),
                        topLeft = Offset(i * barW, h - bh),
                        size = Size((barW * 0.75f).coerceAtLeast(1f), bh)
                    )
                }
            }
            val path = Path()
            for (i in temps.indices) {
                val x = (i.toFloat() / (temps.size - 1)) * w
                val normY = ((temps[i] - minT) / span).coerceIn(0f, 1f)
                val y = h * 0.85f - normY * (h * 0.70f)
                if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            drawPath(
                path = path,
                color = SunCoreGold,
                style = Stroke(width = strokePx, cap = StrokeCap.Round)
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(text = hourlyTemps.firstOrNull()?.first.orEmpty(), style = MaterialTheme.typography.labelSmall, color = SkyTextMuted)
            Text(text = hourlyTemps.getOrNull(hourlyTemps.size / 2)?.first.orEmpty(), style = MaterialTheme.typography.labelSmall, color = SkyTextMuted)
            Text(text = hourlyTemps.lastOrNull()?.first.orEmpty(), style = MaterialTheme.typography.labelSmall, color = SkyTextMuted)
        }
    }
}

private fun formatRelativeDistanceAndBearing(
    fromLat: Double,
    fromLon: Double,
    toLat: Double,
    toLon: Double,
    placeName: String
): String? {
    val earthKm = 6371.0
    val dLat = Math.toRadians(toLat - fromLat)
    val dLon = Math.toRadians(toLon - fromLon)
    val a = sin(dLat * 0.5) * sin(dLat * 0.5) +
        cos(Math.toRadians(fromLat)) * cos(Math.toRadians(toLat)) *
        sin(dLon * 0.5) * sin(dLon * 0.5)
    val distKm = (2.0 * earthKm * atan2(sqrt(a), sqrt((1.0 - a).coerceAtLeast(0.0)))).roundToInt()
    if (distKm <= 2) return null
    val y = sin(dLon) * cos(Math.toRadians(toLat))
    val x = cos(Math.toRadians(fromLat)) * sin(Math.toRadians(toLat)) -
        sin(Math.toRadians(fromLat)) * cos(Math.toRadians(toLat)) * cos(dLon)
    val bearing = ((Math.toDegrees(atan2(y, x)) % 360.0) + 360.0) % 360.0
    val dirs = arrayOf("N", "NNE", "NE", "ENE", "E", "ESE", "SE", "SSE", "S", "SSW", "SW", "WSW", "W", "WNW", "NW", "NNW")
    val compass = dirs[((bearing + 11.25) / 22.5).toInt() % 16]
    return if (placeName.isNotBlank()) {
        "$distKm km $compass of $placeName"
    } else {
        "$distKm km $compass"
    }
}

@Composable
private fun InspectorMetricCell(
    label: String,
    value: String,
    sub: String
) {
    Column(verticalArrangement = Arrangement.spacedBy(SpacingTokens.Micro)) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = SkyTextMuted
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.SemiBold,
            color = SkyTextPrimary
        )
        Text(
            text = sub,
            style = MaterialTheme.typography.labelSmall,
            color = SkyTextSecondary
        )
    }
}

@Composable
private fun MapBottomTimelineDock(
    uiState: WeatherMapUiState,
    onTogglePlay: () -> Unit,
    onScrubHour: (Int) -> Unit,
    onScrubLoopIndex: (Int) -> Unit,
    onJumpNow: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .luminousGlass(
                cornerRadius = CornerTokens.Large,
                overrideTopColor = MapHudSurfaceTop,
                overrideBottomColor = MapHudSurfaceBottom
            )
            .padding(horizontal = SpacingTokens.Medium, vertical = SpacingTokens.Compact),
        verticalArrangement = Arrangement.spacedBy(SpacingTokens.Small)
    ) {
        // 1. Active Layer Color Legend Bar (Lightning/CAPE separated cleanly from continuous rain gradient)
        val rawStops = uiState.tilePlan.legendStops ?: uiState.selectedLayer.legendStops
        val hasBolt = rawStops.any { it.label == "Bolt" }
        val showCapeBadge = uiState.showStormEnergy ||
            (uiState.selectedLayer == WeatherMapLayer.STORMS &&
                uiState.tilePlan.stormFieldMode == StormFieldMode.PRECIPITATION_AND_CAPE)
        val gradientStops = rawStops.filterNot { it.label == "Bolt" }
        val barColors = if (gradientStops.size >= 2) {
            gradientStops.map { it.color }
        } else {
            listOf(MapRainLight, MapRainExtreme)
        }

        Column(verticalArrangement = Arrangement.spacedBy(SpacingTokens.Micro)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(SpacingTokens.Small)
            ) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .height(MapTokens.LegendBarHeight)
                        .clip(RoundedCornerShape(CornerTokens.Pill))
                        .background(brush = Brush.horizontalGradient(colors = barColors))
                )
                if (hasBolt) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(SpacingTokens.Micro),
                        modifier = Modifier
                            .clip(RoundedCornerShape(CornerTokens.Pill))
                            .background(MapHudElevatedTop)
                            .border(BorderTokens.Hairline, MapHudLightningAccent.copy(alpha = 0.6f), RoundedCornerShape(CornerTokens.Pill))
                            .padding(horizontal = SpacingTokens.ExtraSmall, vertical = SpacingTokens.Micro)
                    ) {
                        Icon(
                            imageVector = Icons.Default.ElectricBolt,
                            contentDescription = "Lightning",
                            tint = MapHudLightningAccent,
                            modifier = Modifier.size(IconSizeTokens.Micro)
                        )
                        Text(
                            text = "Bolt",
                            style = MaterialTheme.typography.labelSmall,
                            color = SkyTextPrimary
                        )
                    }
                }
                if (showCapeBadge) {
                    Text(
                        text = "CAPE",
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = MapCapeExtreme,
                        modifier = Modifier
                            .clip(RoundedCornerShape(CornerTokens.Pill))
                            .background(MapHudElevatedTop)
                            .border(BorderTokens.Hairline, MapCapeHigh.copy(alpha = 0.6f), RoundedCornerShape(CornerTokens.Pill))
                            .padding(horizontal = SpacingTokens.ExtraSmall, vertical = SpacingTokens.Micro)
                    )
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                gradientStops.forEach { stop ->
                    Text(
                        text = stop.label,
                        style = MaterialTheme.typography.labelSmall,
                        color = SkyTextMuted
                    )
                }
                Text(
                    text = uiState.selectedLayer.unitLabel,
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = SkyTextSecondary
                )
            }
        }

        // 2. Play/Pause + Timeline Scrubber (or 15m Radar Loop) + Always-Visible Attribution
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(SpacingTokens.Small)
        ) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .size(MapTokens.TimelinePlayButtonSize)
                    .clip(CircleShape)
                    .background(if (uiState.isPlaying) MapHudActiveChipFill else GlassPillHighlight)
                    .border(
                        width = BorderTokens.Hairline,
                        color = if (uiState.isPlaying) GlassActiveBorderGold else MapHudBorderSubtle,
                        shape = CircleShape
                    )
                    .clickable(onClick = onTogglePlay)
            ) {
                Icon(
                    imageVector = if (uiState.isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                    contentDescription = if (uiState.isPlaying) "Pause forecast animation" else "Play forecast animation",
                    tint = if (uiState.isPlaying) SunCoreGold else SkyTextPrimary,
                    modifier = Modifier.size(IconSizeTokens.Small)
                )
            }

            Column(modifier = Modifier.weight(1f)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(SpacingTokens.ExtraSmall),
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(
                            text = if (uiState.radarLoopEnabled) {
                                uiState.radarLoopTimeLabel ?: uiState.timeLabel
                            } else {
                                uiState.timeLabel
                            },
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = SkyTextPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (uiState.hourOffset != 0 || uiState.radarLoopEnabled) {
                            Box(
                                contentAlignment = Alignment.Center,
                                modifier = Modifier
                                    .defaultMinSize(minWidth = SpacingTokens.Jumbo, minHeight = SpacingTokens.Large)
                                    .clip(RoundedCornerShape(CornerTokens.Pill))
                                    .background(MapHudActiveChipFill)
                                    .clickable(onClick = onJumpNow)
                                    .padding(horizontal = SpacingTokens.Small, vertical = SpacingTokens.Micro)
                            ) {
                                Text(
                                    text = "Now",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = SunCoreGold
                                )
                            }
                        }
                    }
                    Text(
                        text = uiState.tilePlan.attributionLabel,
                        style = MaterialTheme.typography.labelSmall,
                        color = SkyTextMuted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                if (uiState.radarLoopEnabled && uiState.radarLoopStepCount > 1) {
                    Slider(
                        value = uiState.radarLoopIndex.toFloat(),
                        onValueChange = { onScrubLoopIndex(it.roundToInt()) },
                        valueRange = 0f..(uiState.radarLoopStepCount - 1).toFloat(),
                        steps = (uiState.radarLoopStepCount - 2).coerceAtLeast(0),
                        colors = SliderDefaults.colors(
                            thumbColor = RainDropCyan,
                            activeTrackColor = RainDropCyan,
                            inactiveTrackColor = GlassSegmentedTrackBg
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = SpacingTokens.ExtraLarge)
                    )
                } else {
                    Slider(
                        value = uiState.hourOffset.toFloat(),
                        onValueChange = { onScrubHour(it.roundToInt()) },
                        valueRange = uiState.minHourOffset.toFloat()..uiState.maxHourOffset.toFloat(),
                        colors = SliderDefaults.colors(
                            thumbColor = SunCoreGold,
                            activeTrackColor = PrimaryDark,
                            inactiveTrackColor = GlassSegmentedTrackBg
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = SpacingTokens.ExtraLarge)
                    )
                }
            }
        }
    }
}
