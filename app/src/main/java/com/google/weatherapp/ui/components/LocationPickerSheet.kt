package com.google.weatherapp.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.LocationCity
import androidx.compose.material.icons.filled.MyLocation
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import com.google.weatherapp.data.local.OfflineForecastProjector
import com.google.weatherapp.data.model.SavedLocation
import com.google.weatherapp.data.repository.LocationSearchEngine
import com.google.weatherapp.theme.*
import com.google.weatherapp.ui.LocationSearchState
import com.google.weatherapp.ui.WeatherViewModel

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LocationPickerSheet(
    savedLocations: List<SavedLocation>,
    selectedCustomLocation: SavedLocation?,
    searchState: LocationSearchState,
    isDownloadingOfflinePack: Boolean = false,
    cachedPageTimestamps: Map<String, Long> = emptyMap(),
    onDownloadOfflinePack: (() -> Unit)? = null,
    onSearchQueryChanged: (String) -> Unit,
    onSelectLocation: (SavedLocation?) -> Unit,
    onRemoveSavedLocation: (SavedLocation) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val isDark = isSystemInDarkTheme()
    val sheetBg = if (isDark) DayDetailSheetSurfaceDark else DayDetailSheetSurfaceLight
    val cardBg = if (isDark) DayDetailCardSurfaceDark else DayDetailCardSurfaceLight
    val cardBorder = if (isDark) DayDetailCardBorderDark else DayDetailCardBorderLight

    var query by remember { mutableStateOf("") }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = sheetBg,
        shape = RoundedCornerShape(topStart = CornerTokens.ExtraLarge, topEnd = CornerTokens.ExtraLarge),
        modifier = modifier
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = ComponentTokens.LocationSearchMaxHeight)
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
                        .size(ComponentTokens.TopBarActionButtonSize)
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
                        style = MaterialTheme.typography.bodyMedium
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
                shape = RoundedCornerShape(CornerTokens.Pill),
                modifier = Modifier.fillMaxWidth()
            )

            LazyColumn(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(SpacingTokens.Small),
                contentPadding = PaddingValues(bottom = SpacingTokens.ExtraLarge)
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
                    item {
                        val gpsSavedTs = cachedPageTimestamps[WeatherViewModel.PAGE_KEY_GPS]
                        val gpsSub = if (gpsSavedTs != null && gpsSavedTs > 0L) {
                            "Live GPS · Saved offline (${OfflineForecastProjector.formatOfflineAgeLabel(gpsSavedTs)})"
                        } else {
                            "Live GPS coordinates"
                        }
                        LocationRowCard(
                            title = "Current Location",
                            subtitle = gpsSub,
                            isSelected = selectedCustomLocation == null,
                            isGps = true,
                            cardBg = cardBg,
                            cardBorder = cardBorder,
                            onClick = { onSelectLocation(null) },
                            onDelete = null
                        )
                    }

                    if (onDownloadOfflinePack != null) {
                        item {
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
                        item {
                            Spacer(modifier = Modifier.height(SpacingTokens.ExtraSmall))
                            Text(
                                text = "SAVED PLACES",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        items(
                            items = savedLocations,
                            key = { "${it.name}_${it.latitude}_${it.longitude}" }
                        ) { city ->
                            val isSelected = selectedCustomLocation != null &&
                                LocationSearchEngine.isSamePlace(selectedCustomLocation, city)
                            val savedTs = cachedPageTimestamps[WeatherViewModel.pageKeyFor(city)]
                            val baseSubtitle = city.displaySubtitle.ifBlank {
                                LocationSearchEngine.formatCoordinates(city.latitude, city.longitude)
                            }
                            val fullSubtitle = if (savedTs != null && savedTs > 0L) {
                                "$baseSubtitle · Offline ready (${OfflineForecastProjector.formatOfflineAgeLabel(savedTs)})"
                            } else {
                                baseSubtitle
                            }
                            LocationRowCard(
                                title = city.name,
                                subtitle = fullSubtitle,
                                isSelected = isSelected,
                                isGps = false,
                                cardBg = cardBg,
                                cardBorder = cardBorder,
                                onClick = { onSelectLocation(city) },
                                onDelete = { onRemoveSavedLocation(city) }
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun LocationRowCard(
    title: String,
    subtitle: String,
    isSelected: Boolean,
    isGps: Boolean,
    cardBg: androidx.compose.ui.graphics.Color,
    cardBorder: androidx.compose.ui.graphics.Color,
    onClick: () -> Unit,
    onDelete: (() -> Unit)?
) {
    val activeBorder = if (isSelected) MaterialTheme.colorScheme.primary else cardBorder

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
                Icon(
                    imageVector = if (isGps) Icons.Default.MyLocation else Icons.Default.LocationCity,
                    contentDescription = null,
                    tint = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(IconSizeTokens.Small)
                )
            }
            Column {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = if (isSelected) FontWeight.Bold else FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface
                )
                if (subtitle.isNotBlank()) {
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        Row(verticalAlignment = Alignment.CenterVertically) {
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
