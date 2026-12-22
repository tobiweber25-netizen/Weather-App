package com.google.weatherapp.ui

import android.Manifest
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.LocationCity
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material.icons.filled.Map
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.google.weatherapp.data.map.WeatherMapLayer
import com.google.weatherapp.data.model.DailyItem
import com.google.weatherapp.data.model.HeroWeather
import com.google.weatherapp.data.model.HourlyItem
import com.google.weatherapp.data.model.SavedLocation
import com.google.weatherapp.data.model.SeverityRiskLevel
import com.google.weatherapp.data.model.SkyThemeType
import com.google.weatherapp.data.model.WeatherEffectType
import com.google.weatherapp.theme.*
import com.google.weatherapp.ui.components.*
import com.google.weatherapp.ui.map.WeatherMapLaunchConfig
import com.google.weatherapp.ui.map.WeatherMapScreen
import java.time.LocalTime
import sh.calvin.reorderable.ReorderableItem
import sh.calvin.reorderable.rememberReorderableLazyListState

private val WeatherMapLaunchConfigSaver = listSaver<WeatherMapLaunchConfig?, Any>(
    save = { cfg ->
        if (cfg == null) {
            emptyList()
        } else {
            listOf(
                cfg.latitude,
                cfg.longitude,
                cfg.placeName,
                cfg.timezone ?: "",
                cfg.initialLayer.name,
                cfg.sessionId
            )
        }
    },
    restore = { list ->
        if (list.isEmpty()) {
            null
        } else {
            WeatherMapLaunchConfig(
                latitude = list[0] as Double,
                longitude = list[1] as Double,
                placeName = list[2] as String,
                timezone = (list[3] as String).ifBlank { null },
                initialLayer = runCatching { WeatherMapLayer.valueOf(list[4] as String) }
                    .getOrDefault(WeatherMapLayer.WIND),
                sessionId = list[5] as Long
            )
        }
    }
)

enum class DashboardSection {
    HERO, ALERT, HOURLY, DAILY, TELEMETRY
}

@OptIn(ExperimentalMaterial3Api::class, androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
fun WeatherScreen(
    viewModel: WeatherViewModel,
    modifier: Modifier = Modifier,
    pendingDeepLink: com.google.weatherapp.NotificationDeepLink? = null,
    onConsumeDeepLink: () -> Unit = {}
) {
    val pageStates by viewModel.pageStates.collectAsStateWithLifecycle()
    val pageStories by viewModel.pageStories.collectAsStateWithLifecycle()
    val refreshingPages by viewModel.refreshingPages.collectAsStateWithLifecycle()
    val savedLocations by viewModel.savedLocations.collectAsStateWithLifecycle()
    val selectedCustomLocation by viewModel.selectedCustomLocation.collectAsStateWithLifecycle()
    val searchState by viewModel.searchState.collectAsStateWithLifecycle()
    val navigationEvent by viewModel.navigationEvent.collectAsStateWithLifecycle()
    val isDownloadingOfflinePack by viewModel.isDownloadingOfflinePack.collectAsStateWithLifecycle()
    val cachedPageTimestamps by viewModel.cachedPageTimestamps.collectAsStateWithLifecycle()
    val updateCheckState by viewModel.updateCheckState.collectAsStateWithLifecycle()
    val updateDownloadState by viewModel.updateDownloadState.collectAsStateWithLifecycle()
    val showUpdateDialog by viewModel.showUpdateDialog.collectAsStateWithLifecycle()
    val canInstallUnknownApps by viewModel.canInstallUnknownApps.collectAsStateWithLifecycle()

    val pages = remember(savedLocations) {
        listOf<SavedLocation?>(null) + savedLocations
    }
    val initialPageIndex = remember {
        viewModel.activePageIndex(selectedCustomLocation, savedLocations)
            .coerceIn(0, (pages.size - 1).coerceAtLeast(0))
    }
    val pagerState = rememberPagerState(
        initialPage = initialPageIndex,
        pageCount = { pages.size }
    )

    val context = androidx.compose.ui.platform.LocalContext.current
    val notificationPrefs = remember { com.google.weatherapp.notification.NotificationPreferences(context) }

    var selectedDay by remember { mutableStateOf<DailyItem?>(null) }
    var showLocationPicker by remember { mutableStateOf(false) }
    var showNotificationSheet by remember { mutableStateOf(false) }
    var showMenu by remember { mutableStateOf(false) }
    var alertExpandSignal by remember { mutableIntStateOf(0) }
    var activeWeatherMapLaunch by rememberSaveable(stateSaver = WeatherMapLaunchConfigSaver) {
        mutableStateOf<WeatherMapLaunchConfig?>(null)
    }

    val latestPages by rememberUpdatedState(pages)
    val latestNavigationEvent by rememberUpdatedState(navigationEvent)
    var isProgrammaticScroll by remember { mutableStateOf(false) }
    var handledNavigationSeq by remember { mutableLongStateOf(navigationEvent.seq) }

    // Sync ONLY user-initiated horizontal swipes -> ViewModel active location.
    // Structural savedLocations mutations (add/delete) adjust settledPage while isScrollInProgress == false
    // and must never hijack selection or revert a newly added/deleted city.
    LaunchedEffect(pagerState) {
        var sawUserScroll = false
        snapshotFlow {
            Triple(pagerState.settledPage, pagerState.isScrollInProgress, isProgrammaticScroll)
        }.collect { (settledPage, scrolling, programmatic) ->
            if (scrolling && !programmatic) {
                sawUserScroll = true
            } else if (!scrolling) {
                if (sawUserScroll && !programmatic && latestNavigationEvent.seq == handledNavigationSeq) {
                    sawUserScroll = false
                    selectedDay = null
                    viewModel.onSwipeToPage(settledPage)
                } else if (programmatic) {
                    sawUserScroll = false
                }
            }
        }
    }

    // Sync ONLY explicit programmatic navigation (picker selection, active city removal, dot click).
    // Never triggered by manual user swipes, so fast consecutive drags can never snap backwards.
    LaunchedEffect(navigationEvent.seq) {
        if (navigationEvent.seq == handledNavigationSeq) return@LaunchedEffect
        isProgrammaticScroll = true
        try {
            val resolveTargetIndex = {
                val curPages = latestPages
                val matched = curPages.indexOfFirst {
                    WeatherViewModel.pageKeyFor(it) == navigationEvent.targetKey
                }
                (if (matched >= 0) matched else 0).coerceIn(0, (curPages.size - 1).coerceAtLeast(0))
            }
            if (navigationEvent.snapImmediately) {
                val immediateTarget = resolveTargetIndex()
                pagerState.scrollToPage(immediateTarget)
                withFrameNanos { }
                val postMeasureTarget = resolveTargetIndex()
                if (pagerState.currentPage != postMeasureTarget) {
                    pagerState.scrollToPage(postMeasureTarget)
                }
            } else {
                // Allow HorizontalPager measure/key-matching to finish before smoothly animating
                withFrameNanos { }
                val targetIndex = resolveTargetIndex()
                if (!pagerState.isScrollInProgress && pagerState.currentPage != targetIndex) {
                    pagerState.animateScrollToPage(targetIndex)
                }
            }
        } finally {
            handledNavigationSeq = navigationEvent.seq
            isProgrammaticScroll = false
        }
    }

    // Keep adjacent neighbor pages warmed so swiping lands on real data instead of skeletons,
    // and trigger AI Weather Story ONLY for the settled active page.
    val settledPageKey = WeatherViewModel.pageKeyFor(pages.getOrNull(pagerState.settledPage))
    val settledPageState = pageStates[settledPageKey]
    LaunchedEffect(pagerState.settledPage, pages.size, settledPageState) {
        viewModel.prefetchAdjacentPages(pagerState.settledPage)
        viewModel.requestStoryForSettledPage(pagerState.settledPage)
    }
    var easterEggTapCount by remember { mutableIntStateOf(0) }
    var lastEasterEggTapTime by remember { mutableLongStateOf(0L) }
    val snackbarHostState = remember { SnackbarHostState() }
    LaunchedEffect(viewModel) {
        viewModel.refreshErrorEvent.collect { msg ->
            snackbarHostState.showSnackbar(msg)
        }
    }

    LifecycleStartEffect(viewModel) {
        viewModel.onAppForegrounded()
        onStopOrDispose {
            viewModel.onAppBackgrounded()
        }
    }

    LifecycleResumeEffect(viewModel) {
        viewModel.refreshInstallPermissionStatus()
        viewModel.onAppResumed()
        onPauseOrDispose { }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions ->
        val granted = permissions[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
            permissions[Manifest.permission.ACCESS_COARSE_LOCATION] == true
        if (granted) {
            viewModel.onLocationPermissionGranted()
        }
        val notifGranted = android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU &&
            permissions[Manifest.permission.POST_NOTIFICATIONS] == true
        if (notifGranted) {
            com.google.weatherapp.notification.WeatherNotificationScheduler.ensureScheduled(context)
        }
    }

    LaunchedEffect(Unit) {
        val permissionsToRequest = mutableListOf<String>()
        if (!viewModel.hasLocationPermission()) {
            permissionsToRequest.add(Manifest.permission.ACCESS_FINE_LOCATION)
            permissionsToRequest.add(Manifest.permission.ACCESS_COARSE_LOCATION)
        }
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
            val notifGranted = androidx.core.content.ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED
            if (!notifGranted && notificationPrefs.isWeatherNotificationsEnabled) {
                permissionsToRequest.add(Manifest.permission.POST_NOTIFICATIONS)
            } else if (notifGranted && notificationPrefs.isWeatherNotificationsEnabled) {
                com.google.weatherapp.notification.WeatherNotificationScheduler.ensureScheduled(context)
            }
        } else if (notificationPrefs.isWeatherNotificationsEnabled) {
            com.google.weatherapp.notification.WeatherNotificationScheduler.ensureScheduled(context)
        }
        if (permissionsToRequest.isNotEmpty()) {
            permissionLauncher.launch(permissionsToRequest.toTypedArray())
        }
    }

    LaunchedEffect(viewModel) {
        viewModel.checkForUpdatesSilentlyOnce()
    }

    val visiblePageLocation = pages.getOrNull(pagerState.currentPage)
    val isPendingSnap = navigationEvent.seq != handledNavigationSeq && navigationEvent.snapImmediately
    val visiblePageKey = if (isPendingSnap) {
        navigationEvent.targetKey
    } else {
        WeatherViewModel.pageKeyFor(visiblePageLocation)
    }
    // Never fall back to a different city's uiState so uncached pages never leak prior sky or sheet data
    val visibleUiState = pageStates[visiblePageKey] ?: WeatherUiState.Loading

    val defaultEffect = remember { getDefaultWeatherEffect() }
    val resolvedEffect = when (val state = visibleUiState) {
        is WeatherUiState.Success -> resolveActiveEffect(state.data.hero)
        else -> defaultEffect
    }

    val isDaytime = when (val state = visibleUiState) {
        is WeatherUiState.Success -> state.data.hero.isDaytime
        else -> defaultEffect != WeatherEffectType.CLEAR_NIGHT
    }

    val sunProgress = (visibleUiState as? WeatherUiState.Success)?.data?.telemetry?.sunProgress ?: 0.5f
    val isGoldenHour = isDaytime && (sunProgress < 0.20f || sunProgress > 0.80f) &&
        (resolvedEffect == WeatherEffectType.CLEAR_DAY || resolvedEffect == WeatherEffectType.CLOUDY)

    val isBrightSky = isDaytime && (
        resolvedEffect == WeatherEffectType.CLEAR_DAY ||
            resolvedEffect == WeatherEffectType.CLOUDY ||
            resolvedEffect == WeatherEffectType.SNOW
        )

    val targetSkyPalette = remember(resolvedEffect, isDaytime) {
        resolveSkyGradientStopColors(resolvedEffect, isDaytime)
    }

    val skyTopState = animateColorAsState(
        targetValue = targetSkyPalette.first,
        animationSpec = tween(durationMillis = 900),
        label = "sky_top"
    )
    val skyMidState = animateColorAsState(
        targetValue = targetSkyPalette.second,
        animationSpec = tween(durationMillis = 900),
        label = "sky_mid"
    )
    val skyBottomState = animateColorAsState(
        targetValue = targetSkyPalette.third,
        animationSpec = tween(durationMillis = 900),
        label = "sky_bottom"
    )

    var isScrolledPastHero by remember { mutableStateOf(false) }
    val topBarScrimAlphaState = animateFloatAsState(
        targetValue = if (isScrolledPastHero) 1f else 0f,
        animationSpec = tween(durationMillis = 260),
        label = "topbar_scrim_alpha"
    )

    var widgetOrder by remember {
        val defaultOrder = listOf(
            DashboardSection.HERO,
            DashboardSection.ALERT,
            DashboardSection.HOURLY,
            DashboardSection.DAILY,
            DashboardSection.TELEMETRY
        )
        val savedNames = viewModel.getDashboardSectionOrder()
        val restored = savedNames?.mapNotNull { name ->
            DashboardSection.entries.firstOrNull { it.name == name }
        }?.distinct().orEmpty()
        val fullOrder = if (restored.size == defaultOrder.size) {
            restored
        } else {
            restored + defaultOrder.filterNot { it in restored }
        }
        mutableStateOf(fullOrder)
    }

    fun openWeatherMap(layer: WeatherMapLayer) {
        val activeSuccessData = (visibleUiState as? WeatherUiState.Success)?.data
        val gpsSuccessData = (pageStates[WeatherViewModel.PAGE_KEY_GPS] as? WeatherUiState.Success)?.data
        val resolvedLat = activeSuccessData?.latitude
            ?: visiblePageLocation?.latitude
            ?: gpsSuccessData?.latitude
            ?: savedLocations.firstOrNull()?.latitude
        val resolvedLon = activeSuccessData?.longitude
            ?: visiblePageLocation?.longitude
            ?: gpsSuccessData?.longitude
            ?: savedLocations.firstOrNull()?.longitude

        if (resolvedLat != null && resolvedLon != null) {
            val resolvedName = activeSuccessData?.hero?.locationName
                ?: visiblePageLocation?.name
                ?: gpsSuccessData?.hero?.locationName
                ?: savedLocations.firstOrNull()?.name
                ?: "Current Location"
            val resolvedTz = activeSuccessData?.timezone ?: visiblePageLocation?.timezone
            activeWeatherMapLaunch = WeatherMapLaunchConfig(
                latitude = resolvedLat,
                longitude = resolvedLon,
                placeName = resolvedName,
                timezone = resolvedTz,
                initialLayer = layer,
                sessionId = System.nanoTime()
            )
        } else {
            Toast.makeText(
                context,
                "Waiting for location coordinates before opening Weather Map.",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    LaunchedEffect(pendingDeepLink?.seq) {
        val deepLink = pendingDeepLink ?: return@LaunchedEffect
        viewModel.selectPageIndex(0)
        when (deepLink.action) {
            com.google.weatherapp.notification.WeatherNotificationHelper.DEEP_LINK_OPEN_MAP -> {
                val targetLayer = WeatherMapLayer.entries.firstOrNull { it.name == deepLink.mapLayerName }
                    ?: WeatherMapLayer.STORMS
                openWeatherMap(targetLayer)
            }
            com.google.weatherapp.notification.WeatherNotificationHelper.DEEP_LINK_OPEN_ALERT_DETAILS -> {
                alertExpandSignal++
            }
            com.google.weatherapp.notification.WeatherNotificationHelper.DEEP_LINK_OPEN_FORECAST -> Unit
        }
        onConsumeDeepLink()
    }

    CompositionLocalProvider(LocalSkyIsBright provides isBrightSky) {
        Box(
            modifier = modifier
                .fillMaxSize()
                .drawBehind {
                    drawRect(
                        brush = Brush.verticalGradient(
                            colors = listOf(skyTopState.value, skyMidState.value, skyBottomState.value)
                        )
                    )
                    // Subtle zenith atmospheric depth & golden-hour/nocturnal horizon bloom
                    drawRect(
                        brush = Brush.verticalGradient(
                            colors = listOf(SkyZenithDepthWash, Transparent),
                            startY = 0f,
                            endY = size.height * 0.32f
                        )
                    )
                    if (isGoldenHour) {
                        val glowCenter = Offset(size.width * 0.5f, size.height * 0.82f)
                        drawCircle(
                            brush = Brush.radialGradient(
                                colors = listOf(
                                    GoldenHourBloomAmber,
                                    GoldenHourHorizonPeach,
                                    Transparent
                                ),
                                center = glowCenter,
                                radius = size.width * 0.95f
                            ),
                            radius = size.width * 0.95f,
                            center = glowCenter
                        )
                    } else if (!isDaytime) {
                        val nightCenter = Offset(size.width * 0.5f, size.height * 0.92f)
                        drawCircle(
                            brush = Brush.radialGradient(
                                colors = listOf(NocturnalHorizonGlow, Transparent),
                                center = nightCenter,
                                radius = size.width * 0.85f
                            ),
                            radius = size.width * 0.85f,
                            center = nightCenter
                        )
                    }
                }
        ) {
            val mapLaunch = activeWeatherMapLaunch
            if (mapLaunch != null) {
                // Full-screen Weather Map takes 100% of GPU & frame budget (no hidden 60fps sky animations behind it)
                val activeSuccessData = (visibleUiState as? WeatherUiState.Success)?.data
                val gpsSuccessData = (pageStates[WeatherViewModel.PAGE_KEY_GPS] as? WeatherUiState.Success)?.data
                val gpsSavedLocation = if (gpsSuccessData?.latitude != null && gpsSuccessData.longitude != null) {
                    SavedLocation(
                        name = gpsSuccessData.hero.locationName,
                        latitude = gpsSuccessData.latitude,
                        longitude = gpsSuccessData.longitude,
                        isCurrentGps = true,
                        timezone = gpsSuccessData.timezone
                    )
                } else null

                WeatherMapScreen(
                    launchConfig = mapLaunch,
                    gpsLocation = gpsSavedLocation,
                    savedLocations = savedLocations,
                    activeAlert = activeSuccessData?.alert,
                    onBack = { activeWeatherMapLaunch = null },
                    modifier = Modifier.fillMaxSize()
                )
            } else {
            val liveWeather = (visibleUiState as? WeatherUiState.Success)?.data
            if (liveWeather != null) {
                val modalOverlayOpen = selectedDay != null ||
                    showLocationPicker ||
                    showNotificationSheet ||
                    showUpdateDialog
                val liveIntensity = remember(resolvedEffect, liveWeather) {
                    computeEffectIntensity(resolvedEffect, liveWeather)
                }
                WeatherEffectOverlay(
                    effectType = resolvedEffect,
                    intensity = liveIntensity,
                    isPaused = modalOverlayOpen,
                    modifier = Modifier.fillMaxSize()
                )
            }

            // Adaptive atmospheric contrast scrim ensures crisp readability on both bright day & night skies
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        brush = Brush.verticalGradient(
                            colors = listOf(
                                SkyContrastScrimTop,
                                if (isBrightSky) SkyContrastScrimMidDark else SkyContrastScrimMidLight,
                                if (isBrightSky) SkyContrastScrimBottomDark else SkyContrastScrimBottomLight
                            )
                        )
                    )
            )

            Scaffold(
                snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
                topBar = {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .drawBehind {
                                val alpha = topBarScrimAlphaState.value
                                if (alpha > 0.01f) {
                                    drawRect(GlassHeaderScrim.copy(alpha = 0.82f * alpha))
                                }
                                if (alpha > 0.05f) {
                                    drawLine(
                                        color = GlassCardBorderLight.copy(alpha = 0.45f * alpha),
                                        start = Offset(0f, size.height),
                                        end = Offset(size.width, size.height),
                                        strokeWidth = 1f
                                    )
                                }
                            }
                    ) {
                        TopAppBar(
                            title = {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(SpacingTokens.Small),
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(CornerTokens.Small))
                                        .clearAndSetSemantics { contentDescription = "Almanac" }
                                        .clickable(
                                            indication = null,
                                            interactionSource = remember { MutableInteractionSource() }
                                        ) {
                                            val now = System.currentTimeMillis()
                                            if (now - lastEasterEggTapTime > 2000L) {
                                                easterEggTapCount = 1
                                            } else {
                                                easterEggTapCount++
                                            }
                                            lastEasterEggTapTime = now

                                            if (easterEggTapCount in 3..4) {
                                                Toast.makeText(
                                                    context,
                                                    "${5 - easterEggTapCount} taps to test OTA updates",
                                                    Toast.LENGTH_SHORT
                                                ).show()
                                            } else if (easterEggTapCount >= 5) {
                                                easterEggTapCount = 0
                                                Toast.makeText(
                                                    context,
                                                    "OTA Update Test Mode Activated!",
                                                    Toast.LENGTH_SHORT
                                                ).show()
                                                viewModel.checkForUpdatesManual(forceUpdate = true)
                                            }
                                        }
                                ) {
                                    Text(
                                        text = "Almanac",
                                        style = AlmanacWordmarkTextStyle,
                                        color = SkyTextPrimary
                                    )

                                    val successHero = (visibleUiState as? WeatherUiState.Success)?.data?.hero
                                    AnimatedVisibility(
                                        visible = isScrolledPastHero && successHero != null,
                                        enter = fadeIn(tween(220)),
                                        exit = fadeOut(tween(180))
                                    ) {
                                        if (successHero != null) {
                                            Row(
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(SpacingTokens.ExtraSmall),
                                                modifier = Modifier
                                                    .clip(RoundedCornerShape(CornerTokens.Pill))
                                                    .background(GlassPillHighlight)
                                                    .border(
                                                        BorderTokens.Hairline,
                                                        GlassRimSpecularTop,
                                                        RoundedCornerShape(CornerTokens.Pill)
                                                    )
                                                    .padding(
                                                        horizontal = SpacingTokens.Small,
                                                        vertical = SpacingTokens.Micro
                                                    )
                                            ) {
                                                Text(
                                                    text = "${successHero.locationName} · ${successHero.tempDegrees}°",
                                                    style = MaterialTheme.typography.labelMedium,
                                                    fontWeight = FontWeight.SemiBold,
                                                    color = SkyTextPrimary,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                            }
                                        }
                                    }
                                }
                            },
                            actions = {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier.padding(end = SpacingTokens.ExtraSmall)
                                ) {
                                    // Quick Frosted Location Switcher Button (48dp touch target)
                                    Box(
                                        contentAlignment = Alignment.Center,
                                        modifier = Modifier
                                            .size(SpacingTokens.Jumbo)
                                            .clip(CircleShape)
                                            .clickable {
                                                viewModel.refreshCachedTimestamps()
                                                showLocationPicker = true
                                            }
                                    ) {
                                        Box(
                                            contentAlignment = Alignment.Center,
                                            modifier = Modifier
                                                .size(ComponentTokens.TopBarActionButtonSize)
                                                .luminousGlass(cornerRadius = CornerTokens.Pill)
                                        ) {
                                            Icon(
                                                imageVector = Icons.Default.LocationOn,
                                                contentDescription = "Switch City",
                                                tint = SkyTextPrimary,
                                                modifier = Modifier.size(IconSizeTokens.Small)
                                            )
                                        }
                                    }

                                    // Frosted Options Menu Button (48dp touch target)
                                    Box {
                                        Box(
                                            contentAlignment = Alignment.Center,
                                            modifier = Modifier
                                                .size(SpacingTokens.Jumbo)
                                                .clip(CircleShape)
                                                .clickable { showMenu = true }
                                        ) {
                                            Box(
                                                contentAlignment = Alignment.Center,
                                                modifier = Modifier
                                                    .size(ComponentTokens.TopBarActionButtonSize)
                                                    .luminousGlass(cornerRadius = CornerTokens.Pill)
                                            ) {
                                                Icon(
                                                    imageVector = Icons.Default.MoreVert,
                                                    contentDescription = "Options menu",
                                                    tint = SkyTextPrimary,
                                                    modifier = Modifier.size(IconSizeTokens.Small)
                                                )
                                            }
                                        }

                                        DropdownMenu(
                                            expanded = showMenu,
                                            onDismissRequest = { showMenu = false },
                                            shape = RoundedCornerShape(CornerTokens.Large),
                                            containerColor = GlassMenuContainer,
                                            tonalElevation = ElevationTokens.Flat,
                                            shadowElevation = ElevationTokens.Level3,
                                            border = BorderStroke(BorderTokens.Hairline, GlassMenuBorder)
                                        ) {
                                            DropdownMenuItem(
                                                text = {
                                                    Text(
                                                        text = "Weather Map",
                                                        style = MaterialTheme.typography.bodyMedium,
                                                        fontWeight = FontWeight.SemiBold,
                                                        color = SkyTextPrimary
                                                    )
                                                },
                                                leadingIcon = {
                                                    Icon(
                                                        imageVector = Icons.Default.Map,
                                                        contentDescription = null,
                                                        tint = PrimaryDark
                                                    )
                                                },
                                                onClick = {
                                                    showMenu = false
                                                    openWeatherMap(WeatherMapLayer.WIND)
                                                }
                                            )
                                            DropdownMenuItem(
                                                text = {
                                                    Text(
                                                        text = "Locations",
                                                        style = MaterialTheme.typography.bodyMedium,
                                                        fontWeight = FontWeight.Medium,
                                                        color = SkyTextPrimary
                                                    )
                                                },
                                                leadingIcon = {
                                                    Icon(
                                                        imageVector = Icons.Default.LocationCity,
                                                        contentDescription = null,
                                                        tint = SunCoreGold
                                                    )
                                                },
                                                onClick = {
                                                    showMenu = false
                                                    viewModel.refreshCachedTimestamps()
                                                    showLocationPicker = true
                                                }
                                            )
                                            DropdownMenuItem(
                                                text = {
                                                    Text(
                                                        text = "Notifications & Briefings",
                                                        style = MaterialTheme.typography.bodyMedium,
                                                        fontWeight = FontWeight.Medium,
                                                        color = SkyTextPrimary
                                                    )
                                                },
                                                leadingIcon = {
                                                    Icon(
                                                        imageVector = Icons.Default.Notifications,
                                                        contentDescription = null,
                                                        tint = PrimaryDark
                                                    )
                                                },
                                                onClick = {
                                                    showMenu = false
                                                    showNotificationSheet = true
                                                }
                                            )
                                            DropdownMenuItem(
                                                text = {
                                                    Text(
                                                        text = "Check for Updates",
                                                        style = MaterialTheme.typography.bodyMedium,
                                                        fontWeight = FontWeight.Medium,
                                                        color = SkyTextPrimary
                                                    )
                                                },
                                                leadingIcon = {
                                                    Icon(
                                                        imageVector = Icons.Default.SystemUpdate,
                                                        contentDescription = null,
                                                        tint = TempBarMildColor
                                                    )
                                                },
                                                onClick = {
                                                    showMenu = false
                                                    viewModel.checkForUpdatesManual(forceUpdate = false)
                                                }
                                            )
                                        }
                                    }
                                }
                            },
                            colors = TopAppBarDefaults.topAppBarColors(
                                containerColor = Color.Transparent
                            )
                        )
                    }
                },
                containerColor = Color.Transparent,
                modifier = Modifier.fillMaxSize()
            ) { paddingValues ->
                // Full-bleed edge-to-edge swipeable city pages gliding smoothly behind the floating glass header
                Box(modifier = Modifier.fillMaxSize()) {
                    val hideShiftedPageDuringSnap = isPendingSnap &&
                        WeatherViewModel.pageKeyFor(visiblePageLocation) != navigationEvent.targetKey
                    HorizontalPager(
                        state = pagerState,
                        key = { index -> WeatherViewModel.pageKeyFor(pages.getOrNull(index)) },
                        beyondViewportPageCount = 1,
                        modifier = Modifier
                            .fillMaxSize()
                            .graphicsLayer { alpha = if (hideShiftedPageDuringSnap) 0f else 1f }
                    ) { pageIndex ->
                        val pageLocation = pages.getOrNull(pageIndex)
                        val pageKey = WeatherViewModel.pageKeyFor(pageLocation)
                        val pageState = pageStates[pageKey] ?: WeatherUiState.Loading
                        val isCurrentPage = pageIndex == pagerState.currentPage
                        val pageListState = rememberLazyListState()
                        val pageScrolledPastHero by remember(pageListState) {
                            derivedStateOf {
                                pageListState.firstVisibleItemIndex > 0 || pageListState.firstVisibleItemScrollOffset > 190
                            }
                        }
                        LaunchedEffect(isCurrentPage, pageScrolledPastHero) {
                            if (isCurrentPage) {
                                isScrolledPastHero = pageScrolledPastHero
                            }
                        }

                        val pullToRefreshState = rememberPullToRefreshState()
                        val isPageRefreshing = pageKey in refreshingPages
                        PullToRefreshBox(
                            isRefreshing = isPageRefreshing && isCurrentPage,
                            onRefresh = { viewModel.refreshPage(pageLocation) },
                            state = pullToRefreshState,
                            indicator = {
                                PullToRefreshDefaults.Indicator(
                                    state = pullToRefreshState,
                                    isRefreshing = isPageRefreshing && isCurrentPage,
                                    modifier = Modifier
                                        .align(Alignment.TopCenter)
                                        .padding(top = paddingValues.calculateTopPadding())
                                )
                            },
                            modifier = Modifier.fillMaxSize()
                        ) {
                            when (val state = pageState) {
                                is WeatherUiState.Loading -> {
                                    WeatherSkeletonPlaceholder(
                                        modifier = Modifier.padding(top = paddingValues.calculateTopPadding())
                                    )
                                }
                                is WeatherUiState.Error -> {
                                    Column(
                                        modifier = Modifier
                                            .fillMaxSize()
                                            .padding(paddingValues)
                                            .padding(SpacingTokens.Base),
                                        verticalArrangement = Arrangement.Center,
                                        horizontalAlignment = Alignment.CenterHorizontally
                                    ) {
                                        Column(
                                            modifier = Modifier
                                                .luminousGlass(cornerRadius = CornerTokens.Large, elevated = true)
                                                .padding(SpacingTokens.ExtraLarge),
                                            horizontalAlignment = Alignment.CenterHorizontally
                                        ) {
                                            Text(
                                                text = if (pageLocation != null) {
                                                    "Unable to load ${pageLocation.name}"
                                                } else {
                                                    "Unable to load weather"
                                                },
                                                style = MaterialTheme.typography.headlineMedium,
                                                color = SkyTextPrimary
                                            )
                                            Spacer(modifier = Modifier.height(SpacingTokens.Small))
                                            Text(
                                                text = state.message,
                                                style = MaterialTheme.typography.bodyMedium,
                                                color = SkyTextSecondary
                                            )
                                            Spacer(modifier = Modifier.height(SpacingTokens.Large))
                                            Row(horizontalArrangement = Arrangement.spacedBy(SpacingTokens.Small)) {
                                                Button(
                                                    onClick = { viewModel.retryPage(pageLocation) },
                                                    shape = RoundedCornerShape(CornerTokens.Pill)
                                                ) {
                                                    Text("Retry")
                                                }
                                                OutlinedButton(
                                                    onClick = { showLocationPicker = true },
                                                    shape = RoundedCornerShape(CornerTokens.Pill),
                                                    border = BorderStroke(BorderTokens.Hairline, GlassCardBorderLight)
                                                ) {
                                                    Text("Pick a Place", color = SkyTextPrimary)
                                                }
                                            }
                                        }
                                    }
                                }
                                is WeatherUiState.Success -> {
                                    val data = state.data
                                    val reorderableState = rememberReorderableLazyListState(pageListState) { from, to ->
                                        val fromIdx = widgetOrder.indexOfFirst { it.name == from.key }
                                        val toIdx = widgetOrder.indexOfFirst { it.name == to.key }
                                        if (fromIdx >= 0 && toIdx >= 0 && fromIdx != toIdx) {
                                            val updatedOrder = widgetOrder.toMutableList().apply {
                                                add(toIdx, removeAt(fromIdx))
                                            }
                                            widgetOrder = updatedOrder
                                            viewModel.saveDashboardSectionOrder(updatedOrder.map { it.name })
                                        }
                                    }

                                    LazyColumn(
                                        state = pageListState,
                                        modifier = Modifier.fillMaxSize(),
                                        contentPadding = PaddingValues(
                                            top = paddingValues.calculateTopPadding() + SpacingTokens.ExtraSmall,
                                            bottom = paddingValues.calculateBottomPadding() + SpacingTokens.Base
                                        ),
                                        verticalArrangement = Arrangement.spacedBy(SpacingTokens.Base)
                                    ) {
                                        val showAlertSection = data.alert.isVisible && (
                                            data.alert.riskLevel != SeverityRiskLevel.LOW ||
                                                data.alert.officialAlerts.isNotEmpty() ||
                                                data.alert.liveSatellite?.hasActiveStormOrLightning == true
                                            )
                                        val visibleWidgets = if (showAlertSection) {
                                            widgetOrder
                                        } else {
                                            widgetOrder.filter { it != DashboardSection.ALERT }
                                        }
                                        items(visibleWidgets, key = { it.name }) { widget ->
                                            ReorderableItem(reorderableState, key = widget.name) { isDragging ->
                                                val dragScale by animateFloatAsState(
                                                    targetValue = if (isDragging) 1.02f else 1f,
                                                    animationSpec = tween(160),
                                                    label = "drag_scale"
                                                )
                                                val baseModifier = Modifier
                                                    .longPressDraggableHandle()
                                                    .graphicsLayer {
                                                        scaleX = dragScale
                                                        scaleY = dragScale
                                                    }
                                                val widgetModifier = if (isDragging) {
                                                    baseModifier
                                                        .padding(horizontal = SpacingTokens.ExtraSmall)
                                                        .border(
                                                            width = BorderTokens.Subtle,
                                                            color = GlassActiveBorderGold,
                                                            shape = RoundedCornerShape(CornerTokens.Large)
                                                        )
                                                } else {
                                                    baseModifier
                                                }

                                                when (widget) {
                                                    DashboardSection.HERO -> HeroWeatherSection(
                                                        hero = data.hero,
                                                        hourlyList = data.hourlyList,
                                                        nowcast = data.nowcast,
                                                        telemetry = data.telemetry,
                                                        alert = data.alert,
                                                        locationTimezone = data.timezone ?: pageLocation?.timezone,
                                                        isCurrentGps = pageIndex == 0,
                                                        isOfflineData = data.isOfflineData,
                                                        pageCount = pages.size,
                                                        activePageIndex = pageIndex,
                                                        onSelectPageIndex = { idx ->
                                                            selectedDay = null
                                                            viewModel.selectPageIndex(idx)
                                                        },
                                                        onLocationClick = { showLocationPicker = true },
                                                        modifier = widgetModifier,
                                                        storyText = pageStories[pageKey],
                                                        ensemble = data.ensemble,
                                                        isActivePage = pageIndex == pagerState.settledPage
                                                    )
                                                    DashboardSection.ALERT -> SevereWeatherAlertPill(
                                                        alert = data.alert,
                                                        onOpenStormMap = { openWeatherMap(WeatherMapLayer.STORMS) },
                                                        modifier = widgetModifier,
                                                        expandSignal = alertExpandSignal
                                                    )
                                                    DashboardSection.HOURLY -> HourlyForecastStrip(
                                                        hourlyItems = data.hourlyList,
                                                        modifier = widgetModifier
                                                    )
                                                    DashboardSection.DAILY -> DailyForecastList(
                                                        dailyList = data.dailyList,
                                                        currentTemp = data.hero.tempDegrees,
                                                        onDayClick = { selectedDay = it },
                                                        modifier = widgetModifier
                                                    )
                                                    DashboardSection.TELEMETRY -> BentoTelemetryGrid(
                                                        telemetry = data.telemetry,
                                                        hourlyList = data.hourlyList,
                                                        isDaytime = data.hero.isDaytime,
                                                        onOpenWeatherMap = { layer -> openWeatherMap(layer) },
                                                        modifier = widgetModifier
                                                    )
                                                }
                                            }
                                        }
                                        item {
                                            Box(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .padding(top = SpacingTokens.Medium, bottom = SpacingTokens.ExtraLarge),
                                                contentAlignment = Alignment.Center
                                            ) {
                                                Row(
                                                    verticalAlignment = Alignment.CenterVertically,
                                                    horizontalArrangement = Arrangement.spacedBy(SpacingTokens.Small),
                                                    modifier = Modifier
                                                        .luminousGlass(cornerRadius = CornerTokens.Pill)
                                                        .clickable {
                                                            Toast.makeText(
                                                                context,
                                                                "Almanac v${com.google.weatherapp.BuildConfig.VERSION_NAME} (Code ${com.google.weatherapp.BuildConfig.VERSION_CODE})",
                                                                Toast.LENGTH_LONG
                                                            ).show()
                                                        }
                                                        .padding(
                                                            horizontal = SpacingTokens.Medium,
                                                            vertical = SpacingTokens.ExtraSmall
                                                        )
                                                ) {
                                                    Text(
                                                        text = "Almanac",
                                                        style = EditorialStoryTextStyle.copy(fontSize = MaterialTheme.typography.labelMedium.fontSize),
                                                        color = SkyTextSecondary
                                                    )
                                                    Text(
                                                        text = "·",
                                                        style = MaterialTheme.typography.labelSmall,
                                                        color = SkyTextMuted
                                                    )
                                                    Text(
                                                        text = "v${com.google.weatherapp.BuildConfig.VERSION_NAME}",
                                                        style = MaterialTheme.typography.labelSmall,
                                                        fontWeight = FontWeight.SemiBold,
                                                        color = SkyTextSecondary
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    val activeSuccessData = (visibleUiState as? WeatherUiState.Success)?.data
                    selectedDay?.let { currentDay ->
                        if (activeSuccessData != null) {
                            DayDetailModalSheet(
                                day = currentDay,
                                allDays = activeSuccessData.dailyList,
                                onSelectDay = { selectedDay = it },
                                onDismiss = { selectedDay = null }
                            )
                        }
                    }

                    if (showLocationPicker) {
                        LocationPickerSheet(
                            savedLocations = savedLocations,
                            selectedCustomLocation = selectedCustomLocation,
                            searchState = searchState,
                            isDownloadingOfflinePack = isDownloadingOfflinePack,
                            cachedPageTimestamps = cachedPageTimestamps,
                            pageStates = pageStates,
                            onDownloadOfflinePack = {
                                viewModel.downloadOfflinePack { synced, total ->
                                    val msg = when {
                                        synced == 0 -> "No internet connection — connect once to save offline forecasts."
                                        synced == total -> "Saved 10-day offline forecasts for all $synced places."
                                        else -> "Saved offline forecasts for $synced of $total places."
                                    }
                                    Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                                }
                            },
                            onSearchQueryChanged = { viewModel.searchCities(it) },
                            onSelectLocation = { loc ->
                                selectedDay = null
                                viewModel.selectLocation(loc)
                                showLocationPicker = false
                            },
                            onRemoveSavedLocation = { viewModel.removeSavedLocation(it) },
                            onReorderSavedLocations = { from, to -> viewModel.reorderSavedLocations(from, to) },
                            onRestoreSavedLocation = { loc, idx -> viewModel.restoreSavedLocation(loc, idx) },
                            onDismiss = {
                                viewModel.searchCities("")
                                showLocationPicker = false
                            }
                        )
                    }

                    if (showNotificationSheet) {
                        val successData = (visibleUiState as? WeatherUiState.Success)?.data
                        val gpsData = (pageStates[WeatherViewModel.PAGE_KEY_GPS] as? WeatherUiState.Success)?.data
                        EveningForecastSheet(
                            weatherData = successData,
                            deviceWeatherData = gpsData,
                            onDismiss = { showNotificationSheet = false }
                        )
                    }

                    if (showUpdateDialog) {
                        UpdateDialog(
                            checkState = updateCheckState,
                            downloadState = updateDownloadState,
                            canInstallUnknownApps = canInstallUnknownApps,
                            onDismiss = { viewModel.dismissUpdateDialog() },
                            onForceUpdateCheck = { viewModel.checkForUpdatesManual(forceUpdate = true) },
                            onRetryCheck = { viewModel.checkForUpdatesManual(forceUpdate = false) },
                            onStartDownload = { url -> viewModel.startUpdateDownload(url) },
                            onCancelDownload = { viewModel.cancelUpdateDownload() },
                            onRequestInstallPermission = {
                                if (!viewModel.openUnknownAppInstallSettings()) {
                                    Toast.makeText(
                                        context,
                                        "Unable to open app install settings on this device.",
                                        Toast.LENGTH_SHORT
                                    ).show()
                                }
                            },
                            onInstallApk = {
                                if (!viewModel.installDownloadedApk()) {
                                    Toast.makeText(
                                        context,
                                        "Unable to launch package installer.",
                                        Toast.LENGTH_SHORT
                                    ).show()
                                }
                            }
                        )
                    }
                }
            }
            }
        }
    }
}

internal fun getDefaultWeatherEffect(currentTime: LocalTime = LocalTime.now()): WeatherEffectType {
    val hour = currentTime.hour
    return if (hour in 6..18) WeatherEffectType.CLEAR_DAY else WeatherEffectType.CLEAR_NIGHT
}

internal fun resolveSkyGradientStopColors(
    effectType: WeatherEffectType,
    isDaytime: Boolean = true
): Triple<Color, Color, Color> {
    if (effectType == WeatherEffectType.CLEAR_NIGHT || !isDaytime) {
        return when (effectType) {
            WeatherEffectType.CLOUDY -> Triple(SkyNightOvercastStart, SkyNightOvercastMid, SkyNightOvercastEnd)
            WeatherEffectType.RAIN -> Triple(SkyNightRainStart, SkyNightRainMid, SkyNightRainEnd)
            WeatherEffectType.SNOW -> Triple(SkyNightSnowStart, SkyNightSnowMid, SkyNightSnowEnd)
            WeatherEffectType.THUNDERSTORM -> Triple(SkyNightStormStart, SkyNightStormMid, SkyNightStormEnd)
            else -> Triple(SkyNightClearStart, SkyNightClearMid, SkyNightClearEnd)
        }
    }
    return when (effectType) {
        WeatherEffectType.CLEAR_DAY -> Triple(SkyDayClearStart, SkyDayClearMid, SkyDayClearEnd)
        WeatherEffectType.CLOUDY -> Triple(SkyOvercastStart, SkyOvercastMid, SkyOvercastEnd)
        WeatherEffectType.RAIN -> Triple(SkyRainStart, SkyRainMid, SkyRainEnd)
        WeatherEffectType.SNOW -> Triple(SkySnowStart, SkySnowMid, SkySnowEnd)
        WeatherEffectType.THUNDERSTORM -> Triple(SkyStormStart, SkyStormMid, SkyStormEnd)
        else -> Triple(SkyDayClearStart, SkyDayClearMid, SkyDayClearEnd)
    }
}

internal fun resolveActiveEffect(hero: HeroWeather, choice: WeatherEffectType = WeatherEffectType.AUTO): WeatherEffectType {
    if (choice != WeatherEffectType.AUTO) return choice
    val cond = hero.conditionText.lowercase()
    val isClearOrSunny = cond.contains("clear") || cond.contains("sun")
    return when {
        cond.contains("thunder") || cond.contains("storm") || cond.contains("lightning") || (!isClearOrSunny && hero.skyTheme == SkyThemeType.THUNDERSTORM) ->
            WeatherEffectType.THUNDERSTORM
        cond.contains("snow") || cond.contains("sleet") || cond.contains("blizzard") || cond.contains("flurr") || hero.skyTheme == SkyThemeType.SNOW ->
            WeatherEffectType.SNOW
        cond.contains("rain") || cond.contains("drizzle") || cond.contains("shower") || (!isClearOrSunny && hero.skyTheme == SkyThemeType.RAIN) ->
            WeatherEffectType.RAIN
        cond.contains("cloud") || cond.contains("overcast") || cond.contains("fog") || cond.contains("mist") || (!isClearOrSunny && hero.skyTheme == SkyThemeType.OVERCAST) ->
            WeatherEffectType.CLOUDY
        !hero.isDaytime || hero.skyTheme == SkyThemeType.CLEAR_NIGHT ->
            WeatherEffectType.CLEAR_NIGHT
        else ->
            WeatherEffectType.CLEAR_DAY
    }
}

internal fun computeEffectIntensity(
    effectType: WeatherEffectType,
    data: com.google.weatherapp.data.model.WeatherDashboardData?
): Float {
    if (data == null) return 1.0f
    return when (effectType) {
        WeatherEffectType.RAIN, WeatherEffectType.THUNDERSTORM -> {
            val rate = maxOf(
                data.nowcast?.maxRateMmH ?: 0.0,
                data.telemetry.precipitationMm / 4.0
            )
            when {
                rate >= 8.0 -> 1.25f
                rate >= 2.5 -> 1.0f
                rate > 0.1 -> 0.72f
                else -> 0.55f
            }
        }
        WeatherEffectType.SNOW -> {
            val mm = data.nowcast?.maxRateMmH ?: data.telemetry.precipitationMm
            if (mm >= 3.0) 1.15f else 0.80f
        }
        WeatherEffectType.CLOUDY -> {
            val wind = data.telemetry.windSpeedKmH
            if (wind >= 35) 1.15f else 0.85f
        }
        else -> 1.0f
    }
}

internal fun resolveActiveEffectForDay(day: DailyItem, choice: WeatherEffectType = WeatherEffectType.AUTO): WeatherEffectType {
    if (choice != WeatherEffectType.AUTO) return choice
    val cond = day.conditionText.ifBlank { day.dayConditionText }.lowercase()
    val isClearOrSunny = (cond.contains("clear") || cond.contains("sun")) && !cond.contains("cloud")
    return when {
        cond.contains("thunder") || cond.contains("storm") || cond.contains("lightning") || (!isClearOrSunny && day.thunderstormProbability >= 40) ->
            WeatherEffectType.THUNDERSTORM
        cond.contains("snow") || cond.contains("sleet") || cond.contains("blizzard") || cond.contains("ice") || cond.contains("flurr") ->
            WeatherEffectType.SNOW
        cond.contains("rain") || cond.contains("drizzle") || cond.contains("shower") || (!isClearOrSunny && day.rainProbability >= 40) ->
            WeatherEffectType.RAIN
        cond.contains("cloud") || cond.contains("overcast") || cond.contains("fog") || cond.contains("mist") || (!isClearOrSunny && day.cloudCoverPercent >= 60) ->
            WeatherEffectType.CLOUDY
        else ->
            WeatherEffectType.CLEAR_DAY
    }
}

internal fun resolveActiveEffectForNight(day: DailyItem, choice: WeatherEffectType = WeatherEffectType.AUTO): WeatherEffectType {
    if (choice != WeatherEffectType.AUTO) return choice
    val cond = (if (day.nightConditionText.isNotBlank()) day.nightConditionText else day.conditionText).lowercase()
    val isClearOrSunny = (cond.contains("clear") || cond.contains("sun")) && !cond.contains("cloud")
    return when {
        cond.contains("thunder") || cond.contains("storm") || cond.contains("lightning") || (!isClearOrSunny && day.thunderstormProbability >= 40) ->
            WeatherEffectType.THUNDERSTORM
        cond.contains("snow") || cond.contains("sleet") || cond.contains("blizzard") || cond.contains("ice") || cond.contains("flurr") ->
            WeatherEffectType.SNOW
        cond.contains("rain") || cond.contains("drizzle") || cond.contains("shower") || (!isClearOrSunny && day.nightRainProbability >= 40) ->
            WeatherEffectType.RAIN
        cond.contains("cloud") || cond.contains("overcast") || cond.contains("fog") || cond.contains("mist") || (!isClearOrSunny && day.cloudCoverPercent >= 60) ->
            WeatherEffectType.CLOUDY
        else ->
            WeatherEffectType.CLEAR_NIGHT
    }
}

internal fun resolveActiveEffectForHourly(hour: HourlyItem, choice: WeatherEffectType = WeatherEffectType.AUTO): WeatherEffectType {
    if (choice != WeatherEffectType.AUTO) return choice
    val cond = hour.conditionText.lowercase()
    val isClearOrSunny = cond.contains("clear") || cond.contains("sun")
    return when {
        cond.contains("thunder") || cond.contains("storm") || cond.contains("lightning") ->
            WeatherEffectType.THUNDERSTORM
        cond.contains("snow") || cond.contains("sleet") || cond.contains("blizzard") || cond.contains("flurr") ->
            WeatherEffectType.SNOW
        cond.contains("rain") || cond.contains("drizzle") || cond.contains("shower") || (!isClearOrSunny && hour.rainProbability >= 50) ->
            WeatherEffectType.RAIN
        cond.contains("cloud") || cond.contains("overcast") || cond.contains("fog") || cond.contains("mist") ->
            WeatherEffectType.CLOUDY
        !hour.isDaytime ->
            WeatherEffectType.CLEAR_NIGHT
        else ->
            WeatherEffectType.CLEAR_DAY
    }
}
