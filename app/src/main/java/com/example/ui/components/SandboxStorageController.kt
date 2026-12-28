package com.example.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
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
import androidx.compose.material3.TextButton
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
 * Hosts both:
 * 1. Fixed Manual Sandbox Storage Allocation (or Automatic if explicitly chosen)
 * 2. Independent user-configurable Safe Headroom (protected reserve)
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
    configuredSafeHeadroomMb: Int = 0,
    onApplySafeHeadroomMb: (Int) -> Unit = {},
    onClearSandboxTemp: (() -> Unit)? = null,
    tagPrefix: String = "sandbox_ctrl",
    modifier: Modifier = Modifier
) {
    val glass = LocalLiquidGlassPalette.current

    val mandatoryFloorBytes = snapshot.mandatorySafetyFloorBytes.coerceAtLeast(0L)
    val mandatoryFloorMb = (mandatoryFloorBytes / SandboxStoragePolicy.MIB).toInt()
        .coerceAtLeast(SandboxStoragePolicy.MIN_SAFE_HEADROOM_MB)

    // --- Sandbox Allocation Draft State (Independent of Safe Headroom) ---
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
        mutableStateOf(formatInputGb(draftManualMb))
    }
    var inputError by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(configuredMode, configuredManualLimitMb) {
        draftMode = configuredMode
        val clamped = configuredManualLimitMb.coerceIn(
            SandboxStoragePolicy.MIN_MANUAL_LIMIT_MB,
            SandboxStoragePolicy.MAX_MANUAL_LIMIT_MB
        )
        draftManualMb = clamped
        numericGbInput = formatInputGb(clamped)
        inputError = null
    }

    // --- Safe Headroom Draft State (Independent of Sandbox Allocation) ---
    val activeHeadroomMb = if (configuredSafeHeadroomMb <= 0) mandatoryFloorMb else maxOf(configuredSafeHeadroomMb, mandatoryFloorMb)
    var draftHeadroomMb by remember { mutableIntStateOf(activeHeadroomMb) }
    var draftHeadroomIsDefault by remember { mutableStateOf(configuredSafeHeadroomMb <= 0) }
    var headroomGbInput by remember { mutableStateOf(formatInputGb(activeHeadroomMb)) }
    var headroomInputError by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(configuredSafeHeadroomMb, mandatoryFloorMb) {
        draftHeadroomIsDefault = configuredSafeHeadroomMb <= 0
        val resolved = if (configuredSafeHeadroomMb <= 0) mandatoryFloorMb else maxOf(configuredSafeHeadroomMb, mandatoryFloorMb)
        draftHeadroomMb = resolved
        headroomGbInput = formatInputGb(resolved)
        headroomInputError = null
    }

    val previewHeadroomMbArg = if (draftHeadroomIsDefault) 0 else draftHeadroomMb
    val previewReserveBytes = remember(previewHeadroomMbArg, mandatoryFloorBytes) {
        SandboxStoragePolicy.resolveProtectedReserveBytes(
            configuredSafeHeadroomMb = previewHeadroomMbArg,
            mandatoryFloorBytes = mandatoryFloorBytes
        )
    }
    val headroomValidation = remember(
        previewHeadroomMbArg,
        mandatoryFloorBytes,
        snapshot.availablePhysicalStorageBytes,
        snapshot.totalPhoneStorageBytes
    ) {
        SandboxStoragePolicy.validateSafeHeadroom(
            configuredSafeHeadroomMb = previewHeadroomMbArg,
            mandatoryFloorBytes = mandatoryFloorBytes,
            availablePhysicalStorageBytes = if (snapshot.availablePhysicalStorageBytes > 0L) snapshot.availablePhysicalStorageBytes else Long.MAX_VALUE,
            totalPhoneStorageBytes = snapshot.totalPhoneStorageBytes
        )
    }

    // Live preview snapshot reflecting un-applied draft values
    val previewSnapshot = remember(draftMode, draftManualMb, previewReserveBytes, snapshot) {
        SandboxStoragePolicy.computeSnapshot(
            mode = draftMode,
            manualLimitMb = draftManualMb,
            totalPhoneStorageBytes = snapshot.totalPhoneStorageBytes,
            availablePhysicalStorageBytes = if (snapshot.availablePhysicalStorageBytes > 0L) snapshot.availablePhysicalStorageBytes else Long.MAX_VALUE,
            currentSandboxUsageBytes = snapshot.currentSandboxUsageBytes,
            protectedReserveBytes = previewReserveBytes,
            pendingPieceWriteBytes = snapshot.pendingPieceWriteBytes,
            selectedRemainingBytes = snapshot.selectedRemainingBytes,
            hasLargeCloudTorrent = snapshot.isLargeTorrentCapActive,
            mandatorySafetyFloorBytes = mandatoryFloorBytes
        )
    }

    val hasUnsavedAllocationChanges = draftMode != configuredMode ||
        (draftMode == SandboxLimitMode.MANUAL && draftManualMb != configuredManualLimitMb)

    val hasUnsavedHeadroomChanges = if (draftHeadroomIsDefault) {
        configuredSafeHeadroomMb > 0
    } else {
        configuredSafeHeadroomMb <= 0 || draftHeadroomMb != configuredSafeHeadroomMb
    }

    val pressureAccent = when (previewSnapshot.pressureLevel) {
        SandboxPressureLevel.HEALTHY -> glass.accentEmerald
        SandboxPressureLevel.ELEVATED -> glass.accentCyan
        SandboxPressureLevel.HIGH -> glass.accentAmber
        SandboxPressureLevel.CRITICAL -> glass.accentRose
    }

    val safetyAccent = if (previewSnapshot.isConfiguredLimitPhysicallySafe) glass.accentEmerald else glass.accentAmber

    val maxHeadroomSliderMb = remember(snapshot.totalPhoneStorageBytes, mandatoryFloorMb, draftHeadroomMb) {
        val totalMb = if (snapshot.totalPhoneStorageBytes > 0L) {
            (snapshot.totalPhoneStorageBytes / SandboxStoragePolicy.MIB).toInt()
        } else {
            SandboxStoragePolicy.MAX_SAFE_HEADROOM_MB
        }
        maxOf(
            mandatoryFloorMb + 1024,
            minOf(SandboxStoragePolicy.MAX_SAFE_HEADROOM_MB, maxOf(totalMb, draftHeadroomMb, 10240))
        )
    }

    val configuredHeadroomLabel = remember(configuredSafeHeadroomMb, mandatoryFloorBytes) {
        if (configuredSafeHeadroomMb <= 0) {
            "Safe Headroom: ${SandboxStoragePolicy.formatGbTrim(mandatoryFloorBytes)} (Default)"
        } else {
            val resolvedBytes = SandboxStoragePolicy.resolveProtectedReserveBytes(configuredSafeHeadroomMb, mandatoryFloorBytes)
            "Safe Headroom: ${SandboxStoragePolicy.formatGbTrim(resolvedBytes)}"
        }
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
                        text = "${formatBytes(previewSnapshot.remainingSandboxCapacityBytes)} remaining safe capacity",
                        color = pressureAccent,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium
                    )
                }
            }

            // Manual (Fixed) / Automatic Segmented Selector
            GlassSegmentedControl(
                options = listOf(
                    GlassSegmentOption(
                        value = SandboxLimitMode.MANUAL,
                        label = "Fixed Manual",
                        icon = Icons.Outlined.Tune,
                        accent = glass.accentCyan,
                        testTag = "${tagPrefix}_mode_manual"
                    ),
                    GlassSegmentOption(
                        value = SandboxLimitMode.AUTOMATIC,
                        label = "Automatic",
                        icon = Icons.Outlined.AutoAwesome,
                        accent = glass.accentSky,
                        testTag = "${tagPrefix}_mode_auto"
                    )
                ),
                selectedValue = draftMode,
                onSelect = {
                    draftMode = it
                    inputError = null
                },
                modifier = Modifier.fillMaxWidth()
            )

            // Manual Fixed Allocation Controls (Full 1–20 GB Slider + Numeric GB Input)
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
                                text = "Fixed Storage Allocation",
                                color = glass.textPrimary,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium
                            )
                            Text(
                                text = "Shared by Sequential & Traditional • Never auto-resized",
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
                            SandboxStoragePolicy.MAX_MANUAL_LIMIT_MB.toFloat()
                        ),
                        onValueChange = { raw ->
                            val snapped = ((raw / 512f).roundToInt() * 512)
                                .coerceIn(
                                    SandboxStoragePolicy.MIN_MANUAL_LIMIT_MB,
                                    SandboxStoragePolicy.MAX_MANUAL_LIMIT_MB
                                )
                            draftManualMb = snapped
                            numericGbInput = formatInputGb(snapped)
                            inputError = null
                        },
                        valueRange = SandboxStoragePolicy.MIN_MANUAL_LIMIT_MB.toFloat()..SandboxStoragePolicy.MAX_MANUAL_LIMIT_MB.toFloat(),
                        colors = SliderDefaults.colors(
                            thumbColor = glass.accentCyan,
                            activeTrackColor = glass.accentCyan,
                            inactiveTrackColor = glass.trackBg
                        ),
                        modifier = Modifier.testTag("${tagPrefix}_gb_slider")
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("1 GB", color = glass.textSecondary, fontSize = 10.sp)
                        Text(
                            text = "${SandboxStoragePolicy.formatGbTrim(draftManualMb.toLong() * SandboxStoragePolicy.MIB)} selected",
                            color = glass.accentCyan,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text("20 GB", color = glass.textSecondary, fontSize = 10.sp)
                    }
                }
            }

            // Apply Allocation + Optional Clear Temp Row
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
                    style = if (hasUnsavedAllocationChanges) GlassButtonStyle.PRIMARY else GlassButtonStyle.TONAL,
                    accent = glass.accentCyan,
                    enabled = inputError == null || inputError?.startsWith("Clamped") == true,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("${tagPrefix}_apply_button")
                ) {
                    Icon(
                        imageVector = if (hasUnsavedAllocationChanges) Icons.Outlined.Tune else Icons.Outlined.CheckCircle,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Text(
                        text = if (hasUnsavedAllocationChanges) "Apply Allocation" else "Allocation Applied",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            // Independent Safe Headroom Control (Existing Reserve Threshold)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(glass.subtleFill)
                    .border(0.75.dp, glass.borderMid, RoundedCornerShape(14.dp))
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = configuredHeadroomLabel,
                            color = glass.textPrimary,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.testTag("${tagPrefix}_headroom_label")
                        )
                        Text(
                            text = "Physical free space reserve • Min floor ${SandboxStoragePolicy.formatGbTrim(mandatoryFloorBytes)}",
                            color = glass.textSecondary,
                            fontSize = 11.sp
                        )
                    }
                    Spacer(Modifier.width(10.dp))
                    OutlinedTextField(
                        value = headroomGbInput,
                        onValueChange = { raw ->
                            headroomGbInput = raw
                            val parsed = raw.trim().toDoubleOrNull()
                            if (parsed == null) {
                                headroomInputError = "Enter a number (min ${SandboxStoragePolicy.formatGbTrim(mandatoryFloorBytes)})"
                            } else {
                                val reqMb = (parsed * 1024.0).roundToInt()
                                val maxMb = SandboxStoragePolicy.MAX_SAFE_HEADROOM_MB
                                draftHeadroomIsDefault = false
                                draftHeadroomMb = reqMb.coerceIn(mandatoryFloorMb, maxMb)
                                headroomInputError = when {
                                    reqMb < mandatoryFloorMb ->
                                        "Minimum mandatory floor enforced (${SandboxStoragePolicy.formatGbTrim(mandatoryFloorBytes)})"
                                    reqMb > maxMb ->
                                        "Clamped to max ${SandboxStoragePolicy.formatGbTrim(maxMb.toLong() * SandboxStoragePolicy.MIB)}"
                                    else -> null
                                }
                            }
                        },
                        singleLine = true,
                        label = { Text("GB", fontSize = 11.sp) },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        isError = headroomInputError != null || headroomValidation.exceedsTotalStorage,
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = glass.accentEmerald,
                            unfocusedBorderColor = glass.borderMid,
                            focusedTextColor = glass.textPrimary,
                            unfocusedTextColor = glass.textPrimary,
                            focusedLabelColor = glass.accentEmerald,
                            unfocusedLabelColor = glass.textSecondary,
                            cursorColor = glass.accentEmerald
                        ),
                        modifier = Modifier
                            .width(104.dp)
                            .testTag("${tagPrefix}_headroom_input")
                    )
                }

                Slider(
                    value = draftHeadroomMb.toFloat().coerceIn(
                        mandatoryFloorMb.toFloat(),
                        maxHeadroomSliderMb.toFloat()
                    ),
                    onValueChange = { raw ->
                        val snapped = ((raw / 512f).roundToInt() * 512)
                            .coerceIn(mandatoryFloorMb, maxHeadroomSliderMb)
                        draftHeadroomIsDefault = false
                        draftHeadroomMb = snapped
                        headroomGbInput = formatInputGb(snapped)
                        headroomInputError = null
                    },
                    valueRange = mandatoryFloorMb.toFloat()..maxHeadroomSliderMb.toFloat(),
                    colors = SliderDefaults.colors(
                        thumbColor = glass.accentEmerald,
                        activeTrackColor = glass.accentEmerald,
                        inactiveTrackColor = glass.trackBg
                    ),
                    modifier = Modifier.testTag("${tagPrefix}_headroom_slider")
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        SandboxStoragePolicy.formatGbTrim(mandatoryFloorBytes),
                        color = glass.textSecondary,
                        fontSize = 10.sp
                    )
                    Text(
                        text = if (draftHeadroomIsDefault) {
                            "Using Default (${SandboxStoragePolicy.formatGbTrim(mandatoryFloorBytes)})"
                        } else {
                            "${SandboxStoragePolicy.formatGbTrim(draftHeadroomMb.toLong() * SandboxStoragePolicy.MIB)} selected"
                        },
                        color = glass.accentEmerald,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        SandboxStoragePolicy.formatGbTrim(maxHeadroomSliderMb.toLong() * SandboxStoragePolicy.MIB),
                        color = glass.textSecondary,
                        fontSize = 10.sp
                    )
                }

                val headroomMsg = headroomInputError ?: headroomValidation.warningMessage
                if (headroomMsg != null) {
                    val msgColor = if (headroomValidation.exceedsTotalStorage) glass.accentRose else glass.accentAmber
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.WarningAmber,
                            contentDescription = "Safe Headroom validation warning",
                            tint = msgColor,
                            modifier = Modifier.size(15.dp)
                        )
                        Text(
                            text = headroomMsg,
                            color = msgColor,
                            fontSize = 11.sp,
                            lineHeight = 14.sp
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (configuredSafeHeadroomMb > 0 || !draftHeadroomIsDefault) {
                        TextButton(
                            onClick = {
                                draftHeadroomIsDefault = true
                                draftHeadroomMb = mandatoryFloorMb
                                headroomGbInput = formatInputGb(mandatoryFloorMb)
                                headroomInputError = null
                                onApplySafeHeadroomMb(0)
                            },
                            modifier = Modifier.testTag("${tagPrefix}_headroom_reset_button")
                        ) {
                            Text(
                                text = "Use Default",
                                fontSize = 12.sp,
                                color = glass.textSecondary
                            )
                        }
                    } else {
                        Spacer(Modifier.weight(0.5f))
                    }
                    GlassButton(
                        onClick = {
                            val mbToSave = if (draftHeadroomIsDefault) 0 else draftHeadroomMb
                            onApplySafeHeadroomMb(mbToSave)
                        },
                        style = if (hasUnsavedHeadroomChanges) GlassButtonStyle.PRIMARY else GlassButtonStyle.TONAL,
                        accent = glass.accentEmerald,
                        enabled = !headroomValidation.exceedsTotalStorage &&
                            (headroomInputError == null ||
                                headroomInputError?.startsWith("Minimum mandatory") == true ||
                                headroomInputError?.startsWith("Clamped") == true),
                        modifier = Modifier
                            .weight(1f)
                            .testTag("${tagPrefix}_headroom_apply_button")
                    ) {
                        Icon(
                            imageVector = if (hasUnsavedHeadroomChanges) Icons.Outlined.Shield else Icons.Outlined.CheckCircle,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Text(
                            text = if (hasUnsavedHeadroomChanges) "Apply Headroom" else "Headroom Applied",
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }

            // Metrics Grid (All Required Real Storage & Safety Indicators)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(glass.subtleFill)
                    .border(0.75.dp, glass.borderBottom, RoundedCornerShape(14.dp))
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Allocation Safety Status",
                        color = glass.textSecondary,
                        fontSize = 10.sp
                    )
                    GlassBadge(
                        text = if (previewSnapshot.isConfiguredLimitPhysicallySafe) "Physically Safe" else "Constrained by Phone",
                        accent = safetyAccent
                    )
                }
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    StorageMetricCell("Configured Allocation", formatBytes(previewSnapshot.configuredLimitBytes), glass.accentCyan, Modifier.weight(1f))
                    StorageMetricCell("Effective Limit", formatBytes(previewSnapshot.effectiveLimitBytes), pressureAccent, Modifier.weight(1f))
                }
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    StorageMetricCell("Occupied Sandbox", formatBytes(previewSnapshot.currentSandboxUsageBytes), glass.textPrimary, Modifier.weight(1f))
                    StorageMetricCell("Remaining Capacity", formatBytes(previewSnapshot.remainingSandboxCapacityBytes), pressureAccent, Modifier.weight(1f))
                }
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    StorageMetricCell("Phone Storage Free", formatBytesOrDash(previewSnapshot.availablePhysicalStorageBytes), glass.accentSky, Modifier.weight(1f))
                    StorageMetricCell("Total Phone Storage", formatBytesOrDash(previewSnapshot.totalPhoneStorageBytes), glass.textPrimary, Modifier.weight(1f))
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    StorageMetricCell(
                        "Safe Headroom (Protected Reserve)",
                        formatBytes(previewSnapshot.protectedReserveBytes),
                        glass.accentEmerald,
                        Modifier.weight(1f)
                    )
                    Icon(
                        imageVector = Icons.Outlined.Shield,
                        contentDescription = "Protected Safe Headroom reserve active",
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

private fun formatInputGb(mb: Int): String {
    val gb = mb / 1024f
    return String.format(Locale.US, "%.1f", gb).removeSuffix(".0")
}

private fun formatBytesOrDash(bytes: Long): String =
    if (bytes > 0L) formatBytes(bytes) else "—"
