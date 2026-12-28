package com.example.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.CleaningServices
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material.icons.outlined.Storage
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.torrent.SandboxLimitMode
import com.example.torrent.SandboxPressureLevel
import com.example.torrent.SandboxStoragePolicy
import com.example.torrent.SandboxStorageSnapshot
import com.example.ui.theme.LocalLiquidGlassPalette
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Reusable Liquid Glass Sandbox Storage Controller used on both the Storage Dashboard
 * and Settings -> Storage Management.
 *
 * All displayed metrics come from real [SandboxStorageSnapshot] state backed by StatFs,
 * Room/torrent_sandbox tracking, DeviceProfile safety reserves, and DataStore preferences.
 */
@Composable
fun SandboxStorageControllerCard(
    snapshot: SandboxStorageSnapshot,
    configuredMode: SandboxLimitMode,
    configuredManualLimitMb: Int,
    onApply: (mode: SandboxLimitMode, manualLimitMb: Int) -> Unit,
    onClearSandboxTemp: (() -> Unit)? = null,
    tagPrefix: String = "sandbox_ctrl",
    modifier: Modifier = Modifier
) {
    val glass = LocalLiquidGlassPalette.current

    var draftMode by remember { mutableStateOf(configuredMode) }
    var draftManualMb by remember {
        mutableIntStateOf(
            configuredManualLimitMb.coerceIn(
                SandboxStoragePolicy.MIN_MANUAL_LIMIT_MB,
                SandboxStoragePolicy.MAX_MANUAL_LIMIT_MB
            )
        )
    }
    var numericGbInput by remember {
        mutableStateOf(String.format(Locale.US, "%.1f", draftManualMb / 1024f))
    }
    var inputError by remember { mutableStateOf<String?>(null) }

    // Sync draft state when persisted prefs update externally (e.g. from the other screen)
    LaunchedEffect(configuredMode, configuredManualLimitMb) {
        draftMode = configuredMode
        val clamped = configuredManualLimitMb.coerceIn(
            SandboxStoragePolicy.MIN_MANUAL_LIMIT_MB,
            SandboxStoragePolicy.MAX_MANUAL_LIMIT_MB
        )
        draftManualMb = clamped
        numericGbInput = String.format(Locale.US, "%.1f", clamped / 1024f)
        inputError = null
    }

    // Live preview snapshot reflecting un-applied draft values
    val previewSnapshot = remember(draftMode, draftManualMb, snapshot) {
        SandboxStoragePolicy.computeSnapshot(
            mode = draftMode,
            manualLimitMb = draftManualMb,
            totalPhoneStorageBytes = snapshot.totalPhoneStorageBytes,
            availablePhysicalStorageBytes = snapshot.availablePhysicalStorageBytes,
            currentSandboxUsageBytes = snapshot.currentSandboxUsageBytes,
            protectedReserveBytes = snapshot.protectedReserveBytes,
            pendingPieceWriteBytes = snapshot.pendingPieceWriteBytes,
            selectedRemainingBytes = snapshot.selectedRemainingBytes,
            hasLargeCloudTorrent = snapshot.isLargeTorrentCapActive
        )
    }

    val hasUnsavedChanges = draftMode != configuredMode ||
        (draftMode == SandboxLimitMode.MANUAL && draftManualMb != configuredManualLimitMb)

    val pressureAccent = when (previewSnapshot.pressureLevel) {
        SandboxPressureLevel.HEALTHY -> glass.accentEmerald
        SandboxPressureLevel.ELEVATED -> glass.accentCyan
        SandboxPressureLevel.HIGH -> glass.accentAmber
        SandboxPressureLevel.CRITICAL -> glass.accentRose
    }

    val maxSliderMb = remember(snapshot.physicalStorageSafeLimitBytes) {
        val physicalMb = (snapshot.physicalStorageSafeLimitBytes / SandboxStoragePolicy.MIB).toInt()
        maxOf(
            SandboxStoragePolicy.MIN_MANUAL_LIMIT_MB,
            minOf(SandboxStoragePolicy.MAX_MANUAL_LIMIT_MB, maxOf(physicalMb, draftManualMb, 4096))
        )
    }

    GlassCard(
        accentGlow = pressureAccent,
        cornerRadius = 22.dp,
        modifier = modifier
            .fillMaxWidth()
            .testTag("${tagPrefix}_card")
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.weight(1f)
                ) {
                    GlassIconSquircle(
                        icon = Icons.Outlined.Storage,
                        accent = pressureAccent,
                        size = 40.dp,
                        iconSize = 20.dp
                    )
                    Spacer(Modifier.width(12.dp))
                    Column {
                        Text(
                            text = "Sandbox Storage Controller",
                            style = MaterialTheme.typography.titleMedium,
                            color = glass.textPrimary,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = "${formatBytes(previewSnapshot.currentSandboxUsageBytes)} used of ${formatBytes(previewSnapshot.effectiveLimitBytes)} effective",
                            style = MaterialTheme.typography.labelSmall,
                            color = glass.textSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                Spacer(Modifier.width(8.dp))
                GlassBadge(
                    text = previewSnapshot.pressureLevel.label,
                    accent = pressureAccent
                )
            }

            // Real-time luminous usage bar
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                GlowingProgressBar(
                    progress = previewSnapshot.utilizationRatio,
                    startColor = if (previewSnapshot.pressureLevel == SandboxPressureLevel.CRITICAL) glass.accentRose else glass.accentCyan,
                    endColor = pressureAccent,
                    height = 8.dp
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = "${(previewSnapshot.utilizationRatio * 100f).roundToInt()}% utilized",
                        color = glass.textSecondary,
                        fontSize = 11.sp
                    )
                    Text(
                        text = "${formatBytes(previewSnapshot.remainingSandboxCapacityBytes)} safe headroom",
                        color = pressureAccent,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium
                    )
                }
            }

            // Automatic / Manual Segmented Selector
            GlassSegmentedControl(
                options = listOf(
                    GlassSegmentOption(
                        value = SandboxLimitMode.AUTOMATIC,
                        label = "Automatic",
                        icon = Icons.Outlined.AutoAwesome,
                        accent = glass.accentCyan,
                        testTag = "${tagPrefix}_mode_auto"
                    ),
                    GlassSegmentOption(
                        value = SandboxLimitMode.MANUAL,
                        label = "Manual",
                        icon = Icons.Outlined.Tune,
                        accent = glass.accentSky,
                        testTag = "${tagPrefix}_mode_manual"
                    )
                ),
                selectedValue = draftMode,
                onSelect = {
                    draftMode = it
                    inputError = null
                },
                modifier = Modifier.fillMaxWidth()
            )

            // Manual Controls (Glowing Slider + Numeric GB Input)
            AnimatedVisibility(visible = draftMode == SandboxLimitMode.MANUAL) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(glass.subtleFill)
                        .border(0.75.dp, glass.borderMid, RoundedCornerShape(14.dp))
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Preferred Sandbox Limit",
                                color = glass.textPrimary,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium
                            )
                            Text(
                                text = "Bounded by physical free space & safety reserve",
                                color = glass.textSecondary,
                                fontSize = 11.sp
                            )
                        }
                        Spacer(Modifier.width(10.dp))
                        OutlinedTextField(
                            value = numericGbInput,
                            onValueChange = { raw ->
                                numericGbInput = raw
                                val parsed = raw.trim().toDoubleOrNull()
                                if (parsed == null) {
                                    inputError = "Enter a number between 1.0 and 20.0 GB"
                                } else {
                                    val clampedGb = parsed.coerceIn(1.0, 20.0)
                                    draftManualMb = (clampedGb * 1024.0).roundToInt()
                                        .coerceIn(
                                            SandboxStoragePolicy.MIN_MANUAL_LIMIT_MB,
                                            SandboxStoragePolicy.MAX_MANUAL_LIMIT_MB
                                        )
                                    inputError = if (parsed < 1.0 || parsed > 20.0) {
                                        "Clamped to 1.0–20.0 GB range"
                                    } else null
                                }
                            },
                            singleLine = true,
                            label = { Text("GB", fontSize = 11.sp) },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                            isError = inputError != null,
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedBorderColor = glass.accentCyan,
                                unfocusedBorderColor = glass.borderMid,
                                focusedTextColor = glass.textPrimary,
                                unfocusedTextColor = glass.textPrimary,
                                focusedLabelColor = glass.accentCyan,
                                unfocusedLabelColor = glass.textSecondary,
                                cursorColor = glass.accentCyan
                            ),
                            modifier = Modifier
                                .width(104.dp)
                                .testTag("${tagPrefix}_numeric_input")
                        )
                    }
                    if (inputError != null) {
                        Text(
                            text = inputError.orEmpty(),
                            color = glass.accentAmber,
                            fontSize = 11.sp
                        )
                    }
                    Slider(
                        value = draftManualMb.toFloat().coerceIn(
                            SandboxStoragePolicy.MIN_MANUAL_LIMIT_MB.toFloat(),
                            maxSliderMb.toFloat()
                        ),
                        onValueChange = { raw ->
                            val snapped = ((raw / 256f).roundToInt() * 256)
                                .coerceIn(SandboxStoragePolicy.MIN_MANUAL_LIMIT_MB, maxSliderMb)
                            draftManualMb = snapped
                            numericGbInput = String.format(Locale.US, "%.1f", snapped / 1024f)
                            inputError = null
                        },
                        valueRange = SandboxStoragePolicy.MIN_MANUAL_LIMIT_MB.toFloat()..maxSliderMb.toFloat(),
                        colors = SliderDefaults.colors(
                            thumbColor = glass.accentCyan,
                            activeTrackColor = glass.accentCyan,
                            inactiveTrackColor = glass.trackBg
                        ),
                        modifier = Modifier.testTag("${tagPrefix}_gb_slider")
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text("1.0 GB", color = glass.textSecondary, fontSize = 10.sp)
                        Text(
                            text = String.format(Locale.US, "%.1f GB selected", draftManualMb / 1024f),
                            color = glass.accentCyan,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            String.format(Locale.US, "%.1f GB", maxSliderMb / 1024f),
                            color = glass.textSecondary,
                            fontSize = 10.sp
                        )
                    }
                }
            }

            // Metrics Grid (All 7 Required Real Storage Indicators)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(glass.subtleFill)
                    .border(0.75.dp, glass.borderBottom, RoundedCornerShape(14.dp))
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    StorageMetricCell("Total Phone Storage", formatBytesOrDash(previewSnapshot.totalPhoneStorageBytes), glass.textPrimary, Modifier.weight(1f))
                    StorageMetricCell("Available Physical", formatBytesOrDash(previewSnapshot.availablePhysicalStorageBytes), glass.accentSky, Modifier.weight(1f))
                }
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    StorageMetricCell("Current Sandbox Usage", formatBytes(previewSnapshot.currentSandboxUsageBytes), glass.textPrimary, Modifier.weight(1f))
                    StorageMetricCell("Configured Limit", formatBytes(previewSnapshot.configuredLimitBytes), glass.accentCyan, Modifier.weight(1f))
                }
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    StorageMetricCell("Effective Limit", formatBytes(previewSnapshot.effectiveLimitBytes), pressureAccent, Modifier.weight(1f))
                    StorageMetricCell("Protected Reserve", formatBytes(previewSnapshot.protectedReserveBytes), glass.accentEmerald, Modifier.weight(1f))
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    StorageMetricCell("Remaining Sandbox Capacity", formatBytes(previewSnapshot.remainingSandboxCapacityBytes), pressureAccent, Modifier.weight(1f))
                    Icon(
                        imageVector = Icons.Outlined.Shield,
                        contentDescription = "Protected storage reserve active",
                        tint = glass.accentEmerald,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }

            // Explanation / Pressure Warning Callout
            val isWarning = previewSnapshot.pressureLevel == SandboxPressureLevel.HIGH ||
                previewSnapshot.pressureLevel == SandboxPressureLevel.CRITICAL ||
                previewSnapshot.isBelowCurrentUsage ||
                previewSnapshot.cappedByPhysicalStorage
            val calloutAccent = if (isWarning) pressureAccent else glass.accentCyan
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(calloutAccent.copy(alpha = 0.12f))
                    .border(0.7.dp, calloutAccent.copy(alpha = 0.35f), RoundedCornerShape(12.dp))
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = if (isWarning) Icons.Outlined.WarningAmber else Icons.Outlined.Shield,
                    contentDescription = if (isWarning) "Storage warning" else "Storage protection active",
                    tint = calloutAccent,
                    modifier = Modifier.size(16.dp)
                )
                Text(
                    text = previewSnapshot.explanation,
                    color = glass.textPrimary,
                    fontSize = 11.sp,
                    lineHeight = 15.sp,
                    modifier = Modifier.weight(1f)
                )
            }

            // Apply + Optional Clear Temp Action Row
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (onClearSandboxTemp != null) {
                    GlassButton(
                        onClick = onClearSandboxTemp,
                        style = GlassButtonStyle.SECONDARY,
                        accent = glass.accentSky,
                        modifier = Modifier
                            .weight(1f)
                            .testTag("${tagPrefix}_clear_temp_button")
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.CleaningServices,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Text(
                            text = "Clear Temp",
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1
                        )
                    }
                }
                GlassButton(
                    onClick = { onApply(draftMode, draftManualMb) },
                    style = if (hasUnsavedChanges) GlassButtonStyle.PRIMARY else GlassButtonStyle.TONAL,
                    accent = glass.accentCyan,
                    enabled = inputError == null || inputError?.startsWith("Clamped") == true,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("${tagPrefix}_apply_button")
                ) {
                    Icon(
                        imageVector = if (hasUnsavedChanges) Icons.Outlined.Tune else Icons.Outlined.CheckCircle,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Text(
                        text = if (hasUnsavedChanges) "Apply" else "Applied",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1
                    )
                }
            }
        }
    }
}

@Composable
private fun StorageMetricCell(
    label: String,
    value: String,
    valueColor: Color,
    modifier: Modifier = Modifier
) {
    val glass = LocalLiquidGlassPalette.current
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            text = label,
            color = glass.textSecondary,
            fontSize = 10.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        Text(
            text = value,
            color = valueColor,
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

private fun formatBytesOrDash(bytes: Long): String =
    if (bytes > 0L) formatBytes(bytes) else "—"
