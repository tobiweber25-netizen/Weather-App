package com.google.weatherapp.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.DragHandle
import androidx.compose.material.icons.filled.LocationCity
import androidx.compose.material.icons.filled.MyLocation
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import com.google.weatherapp.data.local.OfflineForecastProjector
import com.google.weatherapp.data.model.SavedLocation
import com.google.weatherapp.data.model.SeverityRiskLevel
import com.google.weatherapp.data.model.WeatherDashboardData
import com.google.weatherapp.data.repository.LocationSearchEngine
import com.google.weatherapp.data.repository.WeatherMapper
import com.google.weatherapp.theme.*
import com.google.weatherapp.ui.LocationSearchState
import com.google.weatherapp.ui.WeatherUiState
import com.google.weatherapp.ui.WeatherViewModel
import com.google.weatherapp.ui.resolveActiveEffect
import kotlinx.coroutines.launch
import sh.calvin.reorderable.ReorderableItem
import sh.calvin.reorderable.rememberReorderableLazyListState
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class, androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
fun LocationPickerSheet(
    savedLocations: List<SavedLocation>,
    selectedCustomLocation: SavedLocation?,
    searchState: LocationSearchState,
    isDownloadingOfflinePack: Boolean = false,
    cachedPageTimestamps: Map<String, Long> = emptyMap(),
    pageStates: Map<String, WeatherUiState> = emptyMap(),
    onDownloadOfflinePack: (() -> Unit)? = null,
    onSearchQueryChanged: (String) -> Unit,
    onSelectLocation: (SavedLocation?) -> Unit,
    onRemoveSavedLocation: (SavedLocation) -> Unit,
    onReorderSavedLocations: ((Int, Int) -> Unit)? = null,
    onRestoreSavedLocation: ((SavedLocation, Int) -> Unit)? = null,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val isDark = isSystemInDarkTheme()
    val sheetBg = if (isDark) DayDetailSheetSurfaceDark else DayDetailSheetSurfaceLight
    val cardBg = if (isDark) DayDetailCardSurfaceDark else DayDetailCardSurfaceLight
    val cardBorder = if (isDark) DayDetailCardBorderDark else DayDetailCardBorderLight

    var query by remember { mutableStateOf("") }
    val snackbarHostState = remember { SnackbarHostState() }
    val coroutineScope = rememberCoroutineScope()
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current

    fun triggerRemoveWithUndo(city: SavedLocation, removedIndex: Int) {
        onRemoveSavedLocation(city)
        if (onRestoreSavedLocation != null) {
            coroutineScope.launch {
                snackbarHostState.currentSnackbarData?.dismiss()
                val result = snackbarHostState.showSnackbar(
                    message = "Removed ${city.name}",
                    actionLabel = "Undo",
                    duration = SnackbarDuration.Short
                )
                if (result == SnackbarResult.ActionPerformed) {
                    onRestoreSavedLocation(city, removedIndex)
                }
            }
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = sheetBg,
        shape = RoundedCornerShape(topStart = CornerTokens.ExtraLarge, topEnd = CornerTokens.ExtraLarge),
        modifier = modifier
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .imePadding()
                .navigationBarsPadding()
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = SpacingTokens.Base),
                verticalArrangement = Arrangement.spacedBy(SpacingTokens.Medium)
            ) {
                // Editorial Header
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Locations",
                        style = MaterialTheme.typography.headlineMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .size(SpacingTokens.Jumbo)
                            .clip(CircleShape)
                            .background(cardBg)
                            .border(BorderTokens.Hairline, cardBorder, CircleShape)
                            .clickable(onClick = onDismiss)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = "Close location switcher",
                            tint = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.size(IconSizeTokens.Small)
                        )
                    }
                }

                // Search Input
                OutlinedTextField(
                    value = query,
                    onValueChange = {
                        query = it
                        onSearchQueryChanged(it)
                    },
                    placeholder = {
                        Text(
                            text = "Search any city, suburb, or coordinates...",
                            style = MaterialTheme.typography.bodyMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    },
                    leadingIcon = {
                        Icon(
                            imageVector = Icons.Default.Search,
                            contentDescription = null,
                            modifier = Modifier.size(IconSizeTokens.Small)
                        )
                    },
                    trailingIcon = {
                        if (query.isNotEmpty()) {
                            IconButton(
                                onClick = {
                                    query = ""
                                    onSearchQueryChanged("")
                                }
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Close,
                                    contentDescription = "Clear search",
                                    modifier = Modifier.size(IconSizeTokens.Small)
                                )
                            }
                        }
                    },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(
                        onSearch = {
                            keyboardController?.hide()
                            focusManager.clearFocus()
                            onSearchQueryChanged(query)
                        }
                    ),
                    shape = RoundedCornerShape(CornerTokens.Pill),
                    modifier = Modifier.fillMaxWidth()
                )

                val listState = rememberLazyListState()
                val savedStartIndex = 1 + (if (onDownloadOfflinePack != null) 1 else 0) + (if (savedLocations.isNotEmpty()) 1 else 0)
                val reorderableState = rememberReorderableLazyListState(listState) { from, to ->
                    val fromSavedIdx = from.index - savedStartIndex
                    val toSavedIdx = to.index - savedStartIndex
                    if (fromSavedIdx in savedLocations.indices && toSavedIdx in savedLocations.indices) {
                        onReorderSavedLocations?.invoke(fromSavedIdx, toSavedIdx)
                    }
                }

                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(SpacingTokens.Small),
                    contentPadding = PaddingValues(bottom = SpacingTokens.Huge)
                ) {
                val trimmedQuery = query.trim()
                if (trimmedQuery.length >= 2) {
                    when (searchState) {
                        is LocationSearchState.Searching -> {
                            item {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(CornerTokens.Large))
                                        .background(cardBg)
                                        .border(BorderTokens.Hairline, cardBorder, RoundedCornerShape(CornerTokens.Large))
                                        .padding(SpacingTokens.Base),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(SpacingTokens.Medium)
                                ) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(IconSizeTokens.Small),
                                        strokeWidth = BorderTokens.Thick
                                    )
                                    Text(
                                        text = "Searching worldwide...",
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                        is LocationSearchState.Results -> {
                            item {
                                Text(
                                    text = "SEARCH RESULTS",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            items(
                                items = searchState.locations,
                                key = { "${it.name}_${it.latitude}_${it.longitude}" }
                            ) { city ->
                                LocationRowCard(
                                    title = city.name,
                                    subtitle = city.displaySubtitle.ifBlank {
                                        LocationSearchEngine.formatCoordinates(city.latitude, city.longitude)
                                    },
                                    isSelected = selectedCustomLocation != null &&
                                        LocationSearchEngine.isSamePlace(selectedCustomLocation, city),
                                    isGps = false,
                                    cardBg = cardBg,
                                    cardBorder = cardBorder,
                                    onClick = { onSelectLocation(city) },
                                    onDelete = null
                                )
                            }
                        }
                        is LocationSearchState.Empty -> {
                            item {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(CornerTokens.Large))
                                        .background(cardBg)
                                        .border(BorderTokens.Hairline, cardBorder, RoundedCornerShape(CornerTokens.Large))
                                        .padding(SpacingTokens.Base),
                                    verticalArrangement = Arrangement.spacedBy(SpacingTokens.ExtraSmall)
                                ) {
                                    Text(
                                        text = "No places found for \"${searchState.query}\"",
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.SemiBold,
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                    Text(
                                        text = "Try a city, suburb, postal code, landmark, or coordinates (e.g. 35.68, 139.65).",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                        is LocationSearchState.Error -> {
                            item {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(CornerTokens.Large))
                                        .background(cardBg)
                                        .border(BorderTokens.Hairline, cardBorder, RoundedCornerShape(CornerTokens.Large))
                                        .padding(SpacingTokens.Base),
                                    verticalArrangement = Arrangement.spacedBy(SpacingTokens.ExtraSmall)
                                ) {
                                    Text(
                                        text = "Place search unavailable",
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.SemiBold,
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                    Text(
                                        text = searchState.message,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                        LocationSearchState.Idle -> Unit
                    }
                } else {
                    // Current GPS Option
                    item(key = "gps_row") {
                        val gpsSavedTs = cachedPageTimestamps[WeatherViewModel.PAGE_KEY_GPS]
                        val gpsWeather = (pageStates[WeatherViewModel.PAGE_KEY_GPS] as? WeatherUiState.Success)?.data
                        val gpsSub = if (gpsSavedTs != null && gpsSavedTs > 0L) {
                            "Live GPS · Saved offline (${OfflineForecastProjector.formatOfflineAgeLabel(gpsSavedTs)})"
                        } else {
                            "Live GPS coordinates"
                        }
                        LocationRowCard(
                            title = gpsWeather?.hero?.locationName?.takeIf { it.isNotBlank() } ?: "Current Location",
                            subtitle = gpsSub,
                            weatherData = gpsWeather,
                            isSelected = selectedCustomLocation == null,
                            isGps = true,
                            cardBg = cardBg,
                            cardBorder = cardBorder,
                            onClick = { onSelectLocation(null) },
                            onDelete = null
                        )
                    }

                    if (onDownloadOfflinePack != null) {
                        item(key = "offline_pack_row") {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(CornerTokens.Large))
                                    .background(cardBg)
                                    .border(BorderTokens.Hairline, cardBorder, RoundedCornerShape(CornerTokens.Large))
                                    .clickable(enabled = !isDownloadingOfflinePack, onClick = onDownloadOfflinePack)
                                    .padding(horizontal = SpacingTokens.Base, vertical = SpacingTokens.Medium),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(SpacingTokens.Medium)
                            ) {
                                if (isDownloadingOfflinePack) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(IconSizeTokens.Small),
                                        strokeWidth = BorderTokens.Thick
                                    )
                                } else {
                                    Icon(
                                        imageVector = Icons.Default.CloudDownload,
                                        contentDescription = "Save all places for offline use",
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(IconSizeTokens.Medium)
                                    )
                                }
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = if (isDownloadingOfflinePack) "Saving offline forecasts..." else "Save All Places for Offline",
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.SemiBold,
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                    Text(
                                        text = "Downloads 10-day & hourly weather for your location and all saved stops before heading off-grid",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    }

                    if (savedLocations.isNotEmpty()) {
                        item(key = "saved_header") {
                            Spacer(modifier = Modifier.height(SpacingTokens.ExtraSmall))
                            Text(
                                text = "SAVED PLACES",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        itemsIndexed(
                            items = savedLocations,
                            key = { _, city -> "${city.name}_${city.latitude}_${city.longitude}" }
                        ) { idx, city ->
                            val itemKey = "${city.name}_${city.latitude}_${city.longitude}"
                            val isSelected = selectedCustomLocation != null &&
                                LocationSearchEngine.isSamePlace(selectedCustomLocation, city)
                            val pageKey = WeatherViewModel.pageKeyFor(city)
                            val savedWeather = (pageStates[pageKey] as? WeatherUiState.Success)?.data
                            val savedTs = cachedPageTimestamps[pageKey]
                            val baseSubtitle = city.displaySubtitle.ifBlank {
                                LocationSearchEngine.formatCoordinates(city.latitude, city.longitude)
                            }
                            val localTimeLabel = remember(city.timezone) {
                                formatCityLocalTime(city.timezone)
                            }
                            val fullSubtitle = buildList {
                                if (!localTimeLabel.isNullOrBlank()) add(localTimeLabel)
                                add(baseSubtitle)
                                if (savedTs != null && savedTs > 0L) {
                                    add("Offline (${OfflineForecastProjector.formatOfflineAgeLabel(savedTs)})")
                                }
                            }.joinToString(" · ")

                            ReorderableItem(reorderableState, key = itemKey) { isDragging ->
                                val dismissState = rememberSwipeToDismissBoxState(
                                    confirmValueChange = { value ->
                                        if (value == SwipeToDismissBoxValue.EndToStart) {
                                            triggerRemoveWithUndo(city, idx)
                                            true
                                        } else {
                                            false
                                        }
                                    }
                                )
                                SwipeToDismissBox(
                                    state = dismissState,
                                    enableDismissFromStartToEnd = false,
                                    backgroundContent = {
                                        Box(
                                            contentAlignment = Alignment.CenterEnd,
                                            modifier = Modifier
                                                .fillMaxSize()
                                                .clip(RoundedCornerShape(CornerTokens.Large))
                                                .background(AlertSevereContainer)
                                                .padding(horizontal = SpacingTokens.Large)
                                        ) {
                                            Icon(
                                                imageVector = Icons.Default.DeleteOutline,
                                                contentDescription = "Remove ${city.name}",
                                                tint = AlertSevereBorder
                                            )
                                        }
                                    }
                                ) {
                                    LocationRowCard(
                                        title = city.name,
                                        subtitle = fullSubtitle,
                                        weatherData = savedWeather,
                                        isSelected = isSelected,
                                        isGps = false,
                                        cardBg = if (isDragging) MaterialTheme.colorScheme.surfaceVariant else cardBg,
                                        cardBorder = if (isDragging) MaterialTheme.colorScheme.primary else cardBorder,
                                        onClick = { onSelectLocation(city) },
                                        onDelete = { triggerRemoveWithUndo(city, idx) },
                                        dragHandle = if (onReorderSavedLocations != null && savedLocations.size > 1) {
                                            {
                                                Icon(
                                                    imageVector = Icons.Default.DragHandle,
                                                    contentDescription = "Reorder ${city.name}",
                                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                                    modifier = Modifier
                                                        .size(IconSizeTokens.Medium)
                                                        .draggableHandle()
                                                )
                                            }
                                        } else {
                                            null
                                        }
                                    )
                                }
                            }
                        }
                    }
                }
            }
            }

            SnackbarHost(
                hostState = snackbarHostState,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(SpacingTokens.Base)
            )
        }
    }
}

@Composable
private fun LocationRowCard(
    title: String,
    subtitle: String,
    weatherData: WeatherDashboardData? = null,
    isSelected: Boolean,
    isGps: Boolean,
    cardBg: androidx.compose.ui.graphics.Color,
    cardBorder: androidx.compose.ui.graphics.Color,
    onClick: () -> Unit,
    onDelete: (() -> Unit)?,
    dragHandle: (@Composable () -> Unit)? = null
) {
    val activeBorder = if (isSelected) MaterialTheme.colorScheme.primary else cardBorder
    val hasActiveAlert = weatherData?.alert?.let {
        it.isVisible && it.riskLevel.ordinal >= SeverityRiskLevel.MODERATE.ordinal
    } == true
    val alertDotColor = if (weatherData?.alert?.riskLevel == SeverityRiskLevel.SEVERE ||
        weatherData?.alert?.riskLevel == SeverityRiskLevel.HIGH
    ) {
        AlertSevereBorder
    } else {
        SunCoreGold
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(CornerTokens.Large))
            .background(cardBg)
            .border(
                width = if (isSelected) BorderTokens.Subtle else BorderTokens.Hairline,
                color = activeBorder,
                shape = RoundedCornerShape(CornerTokens.Large)
            )
            .clickable(onClick = onClick)
            .padding(horizontal = SpacingTokens.Base, vertical = SpacingTokens.Medium),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(SpacingTokens.Medium),
            modifier = Modifier.weight(1f)
        ) {
            if (dragHandle != null) {
                dragHandle()
            }
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .size(IconSizeTokens.Large)
                    .clip(CircleShape)
                    .background(
                        if (isSelected) MaterialTheme.colorScheme.primaryContainer
                        else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
                    )
            ) {
                if (weatherData != null) {
                    NothingWeatherIcon(
                        effectType = resolveActiveEffect(weatherData.hero),
                        isPartlyCloudy = isPartlyCloudyCondition(weatherData.hero.conditionText),
                        isDaytime = weatherData.hero.isDaytime,
                        animate = false,
                        modifier = Modifier.size(IconSizeTokens.Medium)
                    )
                } else {
                    Icon(
                        imageVector = if (isGps) Icons.Default.MyLocation else Icons.Default.LocationCity,
                        contentDescription = null,
                        tint = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(IconSizeTokens.Small)
                    )
                }
            }
            Column(modifier = Modifier.weight(1f)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(SpacingTokens.ExtraSmall)
                ) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = if (isSelected) FontWeight.Bold else FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    if (isGps) {
                        Icon(
                            imageVector = Icons.Default.MyLocation,
                            contentDescription = "GPS",
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(IconSizeTokens.Micro)
                        )
                    }
                    if (hasActiveAlert) {
                        Box(
                            modifier = Modifier
                                .size(IconSizeTokens.StatusDot)
                                .clip(CircleShape)
                                .background(alertDotColor)
                        )
                    }
                }
                if (subtitle.isNotBlank()) {
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }

        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(SpacingTokens.ExtraSmall)
        ) {
            if (weatherData != null) {
                Text(
                    text = "${weatherData.hero.tempDegrees}°",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
            if (isSelected) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(IconSizeTokens.Medium)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.primary)
                ) {
                    Icon(
                        imageVector = Icons.Default.Check,
                        contentDescription = "Selected",
                        tint = MaterialTheme.colorScheme.onPrimary,
                        modifier = Modifier.size(IconSizeTokens.Micro)
                    )
                }
            }
            if (onDelete != null) {
                IconButton(onClick = onDelete) {
                    Icon(
                        imageVector = Icons.Default.DeleteOutline,
                        contentDescription = "Remove $title",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(IconSizeTokens.Small)
                    )
                }
            }
        }
    }
}

private val CITY_TIME_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm", Locale.US)

private fun formatCityLocalTime(timezone: String?): String? {
    val zone = WeatherMapper.parseZoneIdOrNull(timezone) ?: return null
    return try {
        ZonedDateTime.now(zone).format(CITY_TIME_FORMATTER)
    } catch (_: Exception) {
        null
    }
}
