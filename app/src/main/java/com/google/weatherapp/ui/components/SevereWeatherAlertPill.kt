package com.google.weatherapp.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.*
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ElectricBolt
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Map
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import com.google.weatherapp.data.model.OfficialWeatherAlert
import com.google.weatherapp.data.model.SevereAlertInfo
import com.google.weatherapp.data.model.SeverityRiskLevel
import com.google.weatherapp.theme.*
import java.util.Locale

private fun alertDismissKey(alert: OfficialWeatherAlert): String =
    "${alert.title}|${alert.source}|${alert.areaName}|${alert.expiresEpochMs ?: alert.expiresLabel}"

private fun isConvectiveOrStormText(raw: String): Boolean {
    val lower = raw.lowercase(Locale.US)
    return lower.contains("storm") ||
        lower.contains("thunder") ||
        lower.contains("tornado") ||
        lower.contains("lightning") ||
        lower.contains("hail") ||
        lower.contains("cyclone") ||
        lower.contains("hurricane") ||
        lower.contains("squall") ||
        lower.contains("rain") ||
        lower.contains("flood")
}

@Composable
fun SevereWeatherAlertPill(
    alert: SevereAlertInfo,
    onOpenStormMap: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
    expandSignal: Int = 0
) {
    val hasActiveSatellite = alert.liveSatellite?.hasActiveStormOrLightning == true
    if (!alert.isVisible) return
    if (alert.riskLevel == SeverityRiskLevel.LOW && alert.officialAlerts.isEmpty() && !hasActiveSatellite) return

    var expanded by remember { mutableStateOf(false) }
    LaunchedEffect(expandSignal) {
        if (expandSignal > 0) expanded = true
    }

    var dismissedKeys by remember(alert.title, alert.officialAlerts.size) {
        mutableStateOf(emptySet<String>())
    }
    var stormDismissed by remember(alert.title, alert.thunderstormProbability) {
        mutableStateOf(false)
    }

    val visibleOfficialAlerts = remember(alert.officialAlerts, dismissedKeys) {
        alert.officialAlerts.filterNot { alertDismissKey(it) in dismissedKeys }
    }
    if (alert.officialAlerts.isNotEmpty() && visibleOfficialAlerts.isEmpty() &&
        alert.thunderstormProbability < 10 && !hasActiveSatellite
    ) {
        return
    }
    if (alert.officialAlerts.isEmpty() && stormDismissed) {
        return
    }

    val effectiveRisk = maxOf(
        alert.riskLevel,
        visibleOfficialAlerts.maxOfOrNull { it.severity } ?: SeverityRiskLevel.LOW
    )
    val isSevere = effectiveRisk == SeverityRiskLevel.SEVERE || effectiveRisk == SeverityRiskLevel.HIGH
    val containerTopColor = when {
        isSevere -> AlertSevereContainer
        effectiveRisk == SeverityRiskLevel.MODERATE -> AlertWarningContainer
        else -> AlertLowContainer
    }
    val containerBottomColor = containerTopColor.copy(alpha = (containerTopColor.alpha * 1.25f).coerceAtMost(0.88f))
    val contentColor = when {
        isSevere -> AlertSevereOnContainer
        effectiveRisk == SeverityRiskLevel.MODERATE -> AlertWarningOnContainer
        else -> AlertLowOnContainer
    }
    val borderColor = when {
        isSevere -> AlertSevereBorder
        effectiveRisk == SeverityRiskLevel.MODERATE -> AlertWarningBorder
        else -> GlassRimSpecularTop
    }
    val accentTint: Color = when (effectiveRisk) {
        SeverityRiskLevel.SEVERE -> AlertSevereBorder
        SeverityRiskLevel.HIGH -> AlertWarningBorder
        SeverityRiskLevel.MODERATE -> SunCoreGold
        SeverityRiskLevel.LOW -> AlertLowOnContainer
    }

    val icon = when (effectiveRisk) {
        SeverityRiskLevel.SEVERE -> Icons.Default.Warning
        SeverityRiskLevel.HIGH -> Icons.Default.ElectricBolt
        SeverityRiskLevel.MODERATE -> Icons.Default.ElectricBolt
        SeverityRiskLevel.LOW -> Icons.Default.Shield
    }

    val beaconAlphaState: State<Float>? = if (effectiveRisk >= SeverityRiskLevel.MODERATE) {
        val pulseTransition = rememberInfiniteTransition(label = "alert_beacon_pulse")
        pulseTransition.animateFloat(
            initialValue = 0.45f,
            targetValue = 1.0f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 1200, easing = FastOutSlowInEasing),
                repeatMode = RepeatMode.Reverse
            ),
            label = "beacon_alpha"
        )
    } else {
        null
    }

    val topOfficial = visibleOfficialAlerts.firstOrNull()
    val isOfficialHeadline = topOfficial != null &&
        !alert.sourceLabel.isNullOrBlank() &&
        alert.sourceLabel != alert.liveSatellite?.sourceLabel
    val displayTitle = when {
        visibleOfficialAlerts.isNotEmpty() && isOfficialHeadline -> topOfficial!!.title
        else -> alert.title
    }
    val extraCount = (visibleOfficialAlerts.size - 1).coerceAtLeast(0)

    val peakSuffix = alert.peakHourLabel?.let {
        if (it == "Now") " · Active Now" else " · Peak at $it"
    } ?: ""

    val isConvectiveOrStormAlert = alert.thunderstormProbability >= 10 ||
        hasActiveSatellite ||
        visibleOfficialAlerts.any { o -> isConvectiveOrStormText(o.title) || isConvectiveOrStormText(o.eventType) } ||
        isConvectiveOrStormText(alert.title)

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = SpacingTokens.Base)
            .luminousGlass(
                cornerRadius = CornerTokens.Large,
                accentBorderColor = borderColor,
                overrideTopColor = containerTopColor,
                overrideBottomColor = containerBottomColor
            )
            .clickable { expanded = !expanded }
            .padding(horizontal = SpacingTokens.Base, vertical = SpacingTokens.Medium)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(SpacingTokens.Small),
                modifier = Modifier.weight(1f)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Box(
                        modifier = Modifier
                            .size(IconSizeTokens.Large)
                            .graphicsLayer { alpha = beaconAlphaState?.value ?: 1.0f }
                            .clip(CircleShape)
                            .background(accentTint.copy(alpha = 0.22f))
                    )
                    Icon(
                        imageVector = icon,
                        contentDescription = "Weather Alert Indicator",
                        tint = accentTint,
                        modifier = Modifier.size(IconSizeTokens.Small)
                    )
                }

                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(SpacingTokens.Small)
                    ) {
                        Text(
                            text = displayTitle,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = contentColor,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                        if (extraCount > 0) {
                            Text(
                                text = "+$extraCount more",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold,
                                color = contentColor,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(CornerTokens.Pill))
                                    .background(GlassPillHighlight)
                                    .padding(horizontal = SpacingTokens.Small, vertical = SpacingTokens.Micro)
                            )
                        }
                    }
                    val liveSatSummary = alert.liveSatellite
                        ?.takeIf { it.hasActiveStormOrLightning }
                        ?.formatCompactSummary()
                    val headerMeta = when {
                        !liveSatSummary.isNullOrBlank() && !isOfficialHeadline ->
                            "$liveSatSummary · ${alert.liveSatellite?.sourceLabel ?: "Meteosat Live"}"
                        topOfficial != null && isOfficialHeadline -> buildString {
                            append(topOfficial.source)
                            if (topOfficial.areaName.isNotBlank()) append(" · ${topOfficial.areaName}")
                            if (topOfficial.expiresLabel.isNotBlank()) append(" · Until ${topOfficial.expiresLabel}")
                        }
                        else -> "24h Storm Probability: ${alert.thunderstormProbability}%$peakSuffix"
                    }
                    Text(
                        text = headerMeta,
                        style = MaterialTheme.typography.labelSmall,
                        color = contentColor.copy(alpha = 0.88f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            Icon(
                imageVector = if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                contentDescription = if (expanded) "Collapse storm details" else "Expand storm details",
                tint = contentColor,
                modifier = Modifier.size(IconSizeTokens.Small)
            )
        }

        AnimatedVisibility(visible = expanded) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = SpacingTokens.Medium),
                verticalArrangement = Arrangement.spacedBy(SpacingTokens.Small)
            ) {
                if (visibleOfficialAlerts.isEmpty()) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.Top
                    ) {
                        Text(
                            text = alert.subtitle,
                            style = MaterialTheme.typography.bodyMedium,
                            color = contentColor,
                            modifier = Modifier.weight(1f)
                        )
                        IconButton(
                            onClick = { stormDismissed = true },
                            modifier = Modifier.size(SpacingTokens.Jumbo)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Close,
                                contentDescription = "Dismiss alert",
                                tint = contentColor.copy(alpha = 0.85f),
                                modifier = Modifier.size(IconSizeTokens.Small)
                            )
                        }
                    }
                }

                val liveSatSummary = alert.liveSatellite
                    ?.takeIf { it.hasActiveStormOrLightning }
                    ?.formatCompactSummary()
                if (!liveSatSummary.isNullOrBlank()) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(SpacingTokens.ExtraSmall),
                        modifier = Modifier
                            .clip(RoundedCornerShape(CornerTokens.Small))
                            .background(GlassPillHighlight)
                            .padding(horizontal = SpacingTokens.Small, vertical = SpacingTokens.ExtraSmall)
                    ) {
                        Icon(
                            imageVector = Icons.Default.ElectricBolt,
                            contentDescription = null,
                            tint = MapHudLightningAccent,
                            modifier = Modifier.size(IconSizeTokens.Micro)
                        )
                        Text(
                            text = "$liveSatSummary · ${alert.liveSatellite?.sourceLabel ?: "Meteosat Live"}",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = contentColor
                        )
                    }
                }

                if (visibleOfficialAlerts.isNotEmpty()) {
                    visibleOfficialAlerts.forEach { official ->
                        val itemBorder = when (official.severity) {
                            SeverityRiskLevel.SEVERE -> AlertSevereBorder
                            SeverityRiskLevel.HIGH -> AlertWarningBorder
                            SeverityRiskLevel.MODERATE -> SunCoreGold
                            SeverityRiskLevel.LOW -> GlassRimSpecularMid
                        }
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(CornerTokens.Small))
                                .background(GlassPillHighlight.copy(alpha = 0.45f))
                                .border(BorderTokens.Hairline, itemBorder.copy(alpha = 0.65f), RoundedCornerShape(CornerTokens.Small))
                                .padding(horizontal = SpacingTokens.Medium, vertical = SpacingTokens.Small),
                            verticalArrangement = Arrangement.spacedBy(SpacingTokens.ExtraSmall)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = official.title,
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.SemiBold,
                                        color = contentColor
                                    )
                                    val metaLine = buildString {
                                        val sevBadge = official.severityLabel.ifBlank {
                                            official.severity.name.lowercase(Locale.US).replaceFirstChar { it.uppercase() }
                                        }
                                        append(sevBadge)
                                        if (official.source.isNotBlank()) append(" · ${official.source}")
                                        if (official.areaName.isNotBlank()) append(" · ${official.areaName}")
                                        if (official.expiresLabel.isNotBlank()) append(" · Until ${official.expiresLabel}")
                                    }
                                    Text(
                                        text = metaLine,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = contentColor.copy(alpha = 0.85f)
                                    )
                                }
                                IconButton(
                                    onClick = { dismissedKeys = dismissedKeys + alertDismissKey(official) },
                                    modifier = Modifier.size(SpacingTokens.Jumbo)
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Close,
                                        contentDescription = "Dismiss ${official.title}",
                                        tint = contentColor.copy(alpha = 0.85f),
                                        modifier = Modifier.size(IconSizeTokens.Small)
                                    )
                                }
                            }
                            if (official.description.isNotBlank()) {
                                Text(
                                    text = official.description,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = contentColor.copy(alpha = 0.94f)
                                )
                            }
                            if (official.instruction.isNotBlank()) {
                                Text(
                                    text = "SAFETY GUIDANCE",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = contentColor.copy(alpha = 0.85f)
                                )
                                Text(
                                    text = official.instruction,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = contentColor.copy(alpha = 0.92f)
                                )
                            }
                        }
                    }
                }

                if (alert.hourlyStormProbabilities.any { it > 0 }) {
                    Text(
                        text = "24-HOUR STORM PROBABILITY",
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = contentColor.copy(alpha = 0.85f)
                    )
                    DotMatrixGraph(
                        data = alert.hourlyStormProbabilities.map { it.toFloat() },
                        color = accentTint,
                        unitSuffix = "%",
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(ComponentTokens.AlertSparklineHeight)
                            .padding(vertical = SpacingTokens.ExtraSmall)
                    )
                }

                if (onOpenStormMap != null && isConvectiveOrStormAlert) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(SpacingTokens.ExtraSmall),
                        modifier = Modifier
                            .padding(top = SpacingTokens.ExtraSmall)
                            .defaultMinSize(minHeight = SpacingTokens.Jumbo)
                            .clip(RoundedCornerShape(CornerTokens.Pill))
                            .background(GlassPillHighlight)
                            .clickable(onClick = onOpenStormMap)
                            .padding(horizontal = SpacingTokens.Medium, vertical = SpacingTokens.Small)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Map,
                            contentDescription = null,
                            tint = accentTint,
                            modifier = Modifier.size(IconSizeTokens.Micro)
                        )
                        Text(
                            text = "View Storm & Lightning Map",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = contentColor
                        )
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowForward,
                            contentDescription = null,
                            tint = contentColor,
                            modifier = Modifier.size(IconSizeTokens.Micro)
                        )
                    }
                }
            }
        }
    }
}
