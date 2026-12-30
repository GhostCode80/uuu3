package com.example.ui.screens

import android.app.TimePickerDialog
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Block
import androidx.compose.material.icons.outlined.Casino
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.Hub
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.Security
import androidx.compose.material.icons.outlined.Speed
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuAnchorType
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.example.data.AppPreferences
import com.example.ui.theme.LocalLiquidGlassPalette
import java.util.Locale
import kotlin.random.Random

@Composable
private fun glassFieldColors() = LocalLiquidGlassPalette.current.let { glass ->
    OutlinedTextFieldDefaults.colors(
        focusedBorderColor = glass.accentCyan,
        unfocusedBorderColor = glass.borderMid,
        focusedTextColor = glass.textPrimary,
        unfocusedTextColor = glass.textPrimary,
        focusedLabelColor = glass.accentCyan,
        unfocusedLabelColor = glass.textSecondary,
        cursorColor = glass.accentCyan,
        focusedContainerColor = glass.subtleFill,
        unfocusedContainerColor = glass.subtleFill.copy(alpha = 0.6f)
    )
}

@Composable
private fun GlassDialogFrame(
    title: String,
    subtitle: String,
    icon: @Composable () -> Unit,
    onDismiss: () -> Unit,
    footer: @Composable () -> Unit,
    content: @Composable () -> Unit
) {
    val glass = LocalLiquidGlassPalette.current
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        val shape = RoundedCornerShape(26.dp)
        Column(
            modifier = Modifier
                .fillMaxWidth(0.94f)
                .heightIn(max = 680.dp)
                .clip(shape)
                .background(glass.surfaceElevated.copy(alpha = 0.96f), shape)
                .border(
                    1.dp,
                    Brush.linearGradient(listOf(glass.borderTop, glass.borderMid, glass.borderBottom)),
                    shape
                )
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                icon()
                Spacer(Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(title, color = glass.textPrimary, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                    Text(subtitle, color = glass.textSecondary, fontSize = 12.sp)
                }
                IconButton(onClick = onDismiss) {
                    Icon(Icons.Outlined.Close, contentDescription = "Close", tint = glass.textSecondary)
                }
            }
            HorizontalDivider(color = glass.borderBottom)
            Column(
                modifier = Modifier
                    .weight(1f, fill = false)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                content()
            }
            HorizontalDivider(color = glass.borderBottom)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically
            ) {
                footer()
            }
        }
    }
}

@Composable
private fun SectionHeader(title: String, accent: Color = LocalLiquidGlassPalette.current.accentCyan) {
    Text(
        text = title.uppercase(Locale.US),
        color = accent,
        fontSize = 11.sp,
        fontWeight = FontWeight.Bold,
        letterSpacing = 0.8.sp,
        modifier = Modifier.padding(top = 4.dp)
    )
}

@Composable
private fun GlassCheckRow(
    label: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    subtitle: String? = null,
    testTag: String? = null
) {
    val glass = LocalLiquidGlassPalette.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .minimumInteractiveComponentSize()
            .clip(RoundedCornerShape(12.dp))
            .clickable { onCheckedChange(!checked) }
            .padding(horizontal = 4.dp, vertical = 4.dp)
            .then(if (testTag != null) Modifier.testTag(testTag) else Modifier),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Checkbox(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = CheckboxDefaults.colors(
                checkedColor = glass.accentCyan,
                uncheckedColor = glass.textSecondary,
                checkmarkColor = glass.onAccent
            )
        )
        Spacer(Modifier.width(4.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(label, color = glass.textPrimary, fontSize = 14.sp)
            if (!subtitle.isNullOrBlank()) {
                Text(subtitle, color = glass.textSecondary, fontSize = 11.sp)
            }
        }
    }
}

private val SCHEDULE_DAY_PRESETS = listOf(
    "EVERY_DAY" to "Every day",
    "WEEKDAYS" to "Weekdays",
    "WEEKENDS" to "Weekends"
)

private val WEEK_DAYS = listOf(
    "MON" to "Mon",
    "TUE" to "Tue",
    "WED" to "Wed",
    "THU" to "Thu",
    "FRI" to "Fri",
    "SAT" to "Sat",
    "SUN" to "Sun"
)

@Composable
fun SpeedSettingsDialog(
    prefs: AppPreferences,
    altLimitsActive: Boolean,
    onToggleAltMode: () -> Unit,
    onSave: (
        globalDlKbps: Int,
        globalUlKbps: Int,
        altDlKbps: Int,
        altUlKbps: Int,
        scheduleEnabled: Boolean,
        fromHour: Int,
        fromMinute: Int,
        toHour: Int,
        toMinute: Int,
        scheduleDays: String,
        rateLimitUtp: Boolean,
        rateLimitIpOverhead: Boolean,
        rateLimitLan: Boolean
    ) -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val glass = LocalLiquidGlassPalette.current
    var globalDl by remember { mutableStateOf(prefs.maxDownloadKbps.toString()) }
    var globalUl by remember { mutableStateOf(prefs.maxUploadKbps.toString()) }
    var altDl by remember { mutableStateOf(prefs.altDownloadKbps.toString()) }
    var altUl by remember { mutableStateOf(prefs.altUploadKbps.toString()) }
    var scheduleEnabled by remember { mutableStateOf(prefs.scheduleAltLimits) }
    var fromHour by remember { mutableIntStateOf(prefs.scheduleFromHour) }
    var fromMinute by remember { mutableIntStateOf(prefs.scheduleFromMinute) }
    var toHour by remember { mutableIntStateOf(prefs.scheduleToHour) }
    var toMinute by remember { mutableIntStateOf(prefs.scheduleToMinute) }
    var scheduleDays by remember { mutableStateOf(prefs.scheduleDays.ifBlank { "EVERY_DAY" }) }
    var rateLimitUtp by remember { mutableStateOf(prefs.rateLimitUtp) }
    var rateLimitIpOverhead by remember { mutableStateOf(prefs.rateLimitIpOverhead) }
    var rateLimitLan by remember { mutableStateOf(prefs.rateLimitLan) }

    val selectedSpecificDays = remember(scheduleDays) {
        when (scheduleDays) {
            "EVERY_DAY", "WEEKDAYS", "WEEKENDS" -> emptySet()
            else -> scheduleDays.split(",").map { it.trim().uppercase(Locale.US) }.filter { it.isNotEmpty() }.toSet()
        }
    }

    GlassDialogFrame(
        title = "Speed & Rate Limits",
        subtitle = "qBittorrent-style global, turtle & scheduled caps",
        icon = { Icon(Icons.Outlined.Speed, contentDescription = null, tint = glass.accentCyan, modifier = Modifier.size(26.dp)) },
        onDismiss = onDismiss,
        footer = {
            TextButton(onClick = onDismiss) {
                Text("Cancel", color = glass.textSecondary)
            }
            Spacer(Modifier.width(8.dp))
            Button(
                onClick = {
                    onSave(
                        globalDl.trim().toIntOrNull()?.coerceAtLeast(0) ?: 0,
                        globalUl.trim().toIntOrNull()?.coerceAtLeast(0) ?: 0,
                        altDl.trim().toIntOrNull()?.coerceAtLeast(0) ?: 0,
                        altUl.trim().toIntOrNull()?.coerceAtLeast(0) ?: 0,
                        scheduleEnabled,
                        fromHour,
                        fromMinute,
                        toHour,
                        toMinute,
                        scheduleDays.ifBlank { "EVERY_DAY" },
                        rateLimitUtp,
                        rateLimitIpOverhead,
                        rateLimitLan
                    )
                    onDismiss()
                },
                shape = RoundedCornerShape(50),
                colors = ButtonDefaults.buttonColors(containerColor = glass.accentCyan, contentColor = glass.onAccent),
                modifier = Modifier.testTag("speed_settings_save_button")
            ) {
                Text("Save Limits", fontWeight = FontWeight.SemiBold)
            }
        }
    ) {
        // Active mode banner
        Surface(
            shape = RoundedCornerShape(14.dp),
            color = (if (altLimitsActive) glass.accentAmber else glass.accentEmerald).copy(alpha = 0.14f),
            modifier = Modifier
                .fillMaxWidth()
                .border(
                    0.8.dp,
                    (if (altLimitsActive) glass.accentAmber else glass.accentEmerald).copy(alpha = 0.42f),
                    RoundedCornerShape(14.dp)
                )
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        if (altLimitsActive) "Turtle Mode Active (Alt Limits)" else "Global Speed Limits Active",
                        color = if (altLimitsActive) glass.accentAmber else glass.accentEmerald,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        "Tap toggle to switch between global & alternative caps anytime",
                        color = glass.textSecondary,
                        fontSize = 11.sp
                    )
                }
                Switch(
                    checked = altLimitsActive,
                    onCheckedChange = { onToggleAltMode() },
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = Color(0xFF1F1600),
                        checkedTrackColor = glass.accentAmber
                    ),
                    modifier = Modifier.testTag("speed_dialog_turtle_switch")
                )
            }
        }

        SectionHeader("Global Rate Limits (0 = ∞ Unlimited)", glass.accentCyan)
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedTextField(
                value = globalUl,
                onValueChange = { globalUl = it.filter(Char::isDigit) },
                label = { Text("Upload (KiB/s)") },
                placeholder = { Text("∞") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                colors = glassFieldColors(),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.weight(1f).testTag("global_ul_input")
            )
            OutlinedTextField(
                value = globalDl,
                onValueChange = { globalDl = it.filter(Char::isDigit) },
                label = { Text("Download (KiB/s)") },
                placeholder = { Text("∞") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                colors = glassFieldColors(),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.weight(1f).testTag("global_dl_input")
            )
        }

        SectionHeader("Alternative Rate Limits (Turtle Mode)", glass.accentAmber)
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedTextField(
                value = altUl,
                onValueChange = { altUl = it.filter(Char::isDigit) },
                label = { Text("Alt Upload (KiB/s)") },
                placeholder = { Text("10") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                colors = glassFieldColors(),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.weight(1f).testTag("alt_ul_input")
            )
            OutlinedTextField(
                value = altDl,
                onValueChange = { altDl = it.filter(Char::isDigit) },
                label = { Text("Alt Download (KiB/s)") },
                placeholder = { Text("2274") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                colors = glassFieldColors(),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.weight(1f).testTag("alt_dl_input")
            )
        }

        SectionHeader("Schedule Alternative Rate Limits", glass.accentViolet)
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.Schedule, contentDescription = null, tint = glass.accentViolet, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Enable automatic schedule", color = glass.textPrimary, fontSize = 14.sp)
            }
            Switch(
                checked = scheduleEnabled,
                onCheckedChange = { scheduleEnabled = it },
                colors = SwitchDefaults.colors(checkedTrackColor = glass.accentViolet),
                modifier = Modifier.testTag("schedule_alt_switch")
            )
        }
        if (scheduleEnabled) {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedButton(
                    onClick = {
                        TimePickerDialog(
                            context,
                            { _, h, m -> fromHour = h; fromMinute = m },
                            fromHour,
                            fromMinute,
                            true
                        ).show()
                    },
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.weight(1f).minimumInteractiveComponentSize().testTag("schedule_from_time")
                ) {
                    Text(String.format(Locale.US, "From  %02d:%02d", fromHour, fromMinute), color = glass.textPrimary)
                }
                OutlinedButton(
                    onClick = {
                        TimePickerDialog(
                            context,
                            { _, h, m -> toHour = h; toMinute = m },
                            toHour,
                            toMinute,
                            true
                        ).show()
                    },
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.weight(1f).minimumInteractiveComponentSize().testTag("schedule_to_time")
                ) {
                    Text(String.format(Locale.US, "To  %02d:%02d", toHour, toMinute), color = glass.textPrimary)
                }
            }
            Text("When:", color = glass.textSecondary, fontSize = 12.sp)
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                SCHEDULE_DAY_PRESETS.forEach { (key, label) ->
                    val active = scheduleDays == key
                    FilterChip(
                        selected = active,
                        onClick = { scheduleDays = key },
                        label = { Text(label, fontSize = 12.sp) },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = glass.accentViolet.copy(alpha = 0.24f),
                            selectedLabelColor = glass.textPrimary
                        ),
                        modifier = Modifier.minimumInteractiveComponentSize()
                    )
                }
            }
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                WEEK_DAYS.forEach { (code, label) ->
                    val active = code in selectedSpecificDays
                    FilterChip(
                        selected = active,
                        onClick = {
                            val next = selectedSpecificDays.toMutableSet()
                            if (active) next.remove(code) else next.add(code)
                            scheduleDays = if (next.isEmpty()) "EVERY_DAY" else next.joinToString(",")
                        },
                        label = { Text(label, fontSize = 11.sp) },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = glass.accentCyan.copy(alpha = 0.22f),
                            selectedLabelColor = glass.textPrimary
                        ),
                        modifier = Modifier.minimumInteractiveComponentSize()
                    )
                }
            }
        }

        SectionHeader("Rate Limits Settings", glass.accentMagenta)
        GlassCheckRow(
            label = "Apply rate limit to µTP protocol",
            checked = rateLimitUtp,
            onCheckedChange = { rateLimitUtp = it },
            testTag = "rate_limit_utp_check"
        )
        GlassCheckRow(
            label = "Apply rate limit to transport overhead",
            checked = rateLimitIpOverhead,
            onCheckedChange = { rateLimitIpOverhead = it },
            testTag = "rate_limit_overhead_check"
        )
        GlassCheckRow(
            label = "Apply rate limit to peers on LAN",
            checked = rateLimitLan,
            onCheckedChange = { rateLimitLan = it },
            testTag = "rate_limit_lan_check"
        )
    }
}

private val PEER_PROTOCOLS = listOf(
    "TCP_AND_UTP" to "TCP and µTP",
    "TCP" to "TCP only",
    "UTP" to "µTP only"
)

private val PROXY_TYPES = listOf(
    "NONE" to "None",
    "SOCKS5" to "SOCKS5",
    "SOCKS4" to "SOCKS4",
    "HTTP" to "HTTP"
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ConnectionSettingsDialog(
    prefs: AppPreferences,
    onSave: (
        peerProtocol: String,
        listenPort: Int,
        useUpnpNatPmp: Boolean,
        maxGlobalConnEnabled: Boolean,
        maxGlobalConn: Int,
        maxPerTorrentConnEnabled: Boolean,
        maxPerTorrentConn: Int,
        maxGlobalUlSlotsEnabled: Boolean,
        maxGlobalUlSlots: Int,
        maxPerTorrentUlSlotsEnabled: Boolean,
        maxPerTorrentUlSlots: Int,
        proxyType: String,
        proxyHost: String,
        proxyPort: Int,
        proxyHostnameLookup: Boolean,
        proxyAuthEnabled: Boolean,
        proxyUsername: String,
        proxyPlainPassword: String,
        keepExistingProxyPassword: Boolean,
        proxyForBt: Boolean,
        proxyForPeers: Boolean,
        proxyForRss: Boolean,
        proxyForGeneral: Boolean,
        ipFilterEnabled: Boolean,
        ipFilterPath: String,
        ipFilterTrackers: Boolean,
        bannedIpsText: String
    ) -> Unit,
    onImportIpFilterUri: (android.net.Uri) -> Unit,
    onReloadIpFilter: () -> Unit,
    onDismiss: () -> Unit
) {
    val glass = LocalLiquidGlassPalette.current
    var peerProtocol by remember { mutableStateOf(prefs.peerProtocol.ifBlank { "TCP_AND_UTP" }) }
    var protocolExpanded by remember { mutableStateOf(false) }

    var listenPort by remember { mutableStateOf(prefs.listenPort.toString()) }
    var useUpnp by remember { mutableStateOf(prefs.useUpnpNatPmp) }

    var maxGlobalConnEn by remember { mutableStateOf(prefs.maxGlobalConnectionsEnabled) }
    var maxGlobalConn by remember { mutableStateOf(prefs.maxGlobalConnections.toString()) }
    var maxPerTorrentConnEn by remember { mutableStateOf(prefs.maxPerTorrentConnectionsEnabled) }
    var maxPerTorrentConn by remember { mutableStateOf(prefs.maxPerTorrentConnections.toString()) }
    var maxGlobalUlEn by remember { mutableStateOf(prefs.maxGlobalUploadSlotsEnabled) }
    var maxGlobalUl by remember { mutableStateOf(prefs.maxGlobalUploadSlots.toString()) }
    var maxPerTorrentUlEn by remember { mutableStateOf(prefs.maxPerTorrentUploadSlotsEnabled) }
    var maxPerTorrentUl by remember { mutableStateOf(prefs.maxPerTorrentUploadSlots.toString()) }

    var proxyType by remember { mutableStateOf(prefs.proxyType.ifBlank { "NONE" }) }
    var proxyExpanded by remember { mutableStateOf(false) }
    var proxyHost by remember { mutableStateOf(prefs.proxyHost) }
    var proxyPort by remember { mutableStateOf(prefs.proxyPort.toString()) }
    var proxyHostnameLookup by remember { mutableStateOf(prefs.proxyHostnameLookup) }
    var proxyAuthEnabled by remember { mutableStateOf(prefs.proxyAuthEnabled) }
    var proxyUsername by remember { mutableStateOf(prefs.proxyUsername) }
    var proxyPassword by remember { mutableStateOf("") }
    var proxyForBt by remember { mutableStateOf(prefs.proxyForBitTorrent) }
    var proxyForPeers by remember { mutableStateOf(prefs.proxyForPeers) }
    var proxyForRss by remember { mutableStateOf(prefs.proxyForRss) }
    var proxyForGeneral by remember { mutableStateOf(prefs.proxyForGeneral) }

    var ipFilterEnabled by remember { mutableStateOf(prefs.ipFilterEnabled) }
    var ipFilterPath by remember(prefs.ipFilterPath) { mutableStateOf(prefs.ipFilterPath) }
    var ipFilterTrackers by remember { mutableStateOf(prefs.ipFilterApplyToTrackers) }
    var bannedIpsText by remember { mutableStateOf(prefs.bannedIpsText) }
    var bannedDialogOpen by remember { mutableStateOf(false) }

    val ipFilterPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            onImportIpFilterUri(uri)
        }
    }

    GlassDialogFrame(
        title = "Connection & Network",
        subtitle = "Protocols, listening port, limits, proxy & IP filter",
        icon = { Icon(Icons.Outlined.Hub, contentDescription = null, tint = glass.accentViolet, modifier = Modifier.size(26.dp)) },
        onDismiss = onDismiss,
        footer = {
            TextButton(onClick = onDismiss) {
                Text("Cancel", color = glass.textSecondary)
            }
            Spacer(Modifier.width(8.dp))
            Button(
                onClick = {
                    onSave(
                        peerProtocol,
                        listenPort.trim().toIntOrNull()?.coerceIn(1024, 65535) ?: 64219,
                        useUpnp,
                        maxGlobalConnEn,
                        maxGlobalConn.trim().toIntOrNull()?.coerceIn(10, 2000) ?: 200,
                        maxPerTorrentConnEn,
                        maxPerTorrentConn.trim().toIntOrNull()?.coerceIn(5, 500) ?: 60,
                        maxGlobalUlEn,
                        maxGlobalUl.trim().toIntOrNull()?.coerceIn(1, 200) ?: 20,
                        maxPerTorrentUlEn,
                        maxPerTorrentUl.trim().toIntOrNull()?.coerceIn(1, 100) ?: 4,
                        proxyType,
                        proxyHost,
                        proxyPort.trim().toIntOrNull()?.coerceIn(1, 65535) ?: 8080,
                        proxyHostnameLookup,
                        proxyAuthEnabled,
                        proxyUsername,
                        proxyPassword,
                        proxyPassword.isEmpty(),
                        proxyForBt,
                        proxyForPeers,
                        proxyForRss,
                        proxyForGeneral,
                        ipFilterEnabled,
                        ipFilterPath,
                        ipFilterTrackers,
                        bannedIpsText
                    )
                    onDismiss()
                },
                shape = RoundedCornerShape(50),
                colors = ButtonDefaults.buttonColors(containerColor = glass.accentViolet, contentColor = Color.White),
                modifier = Modifier.testTag("connection_settings_save_button")
            ) {
                Text("Apply Network", fontWeight = FontWeight.SemiBold)
            }
        }
    ) {
        SectionHeader("Peer Connection Protocol", glass.accentCyan)
        ExposedDropdownMenuBox(
            expanded = protocolExpanded,
            onExpandedChange = { protocolExpanded = it }
        ) {
            OutlinedTextField(
                value = PEER_PROTOCOLS.firstOrNull { it.first == peerProtocol }?.second ?: "TCP and µTP",
                onValueChange = {},
                readOnly = true,
                label = { Text("Protocol") },
                trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = protocolExpanded) },
                colors = glassFieldColors(),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .menuAnchor(MenuAnchorType.PrimaryNotEditable)
                    .testTag("peer_protocol_dropdown")
            )
            ExposedDropdownMenu(
                expanded = protocolExpanded,
                onDismissRequest = { protocolExpanded = false }
            ) {
                PEER_PROTOCOLS.forEach { (code, label) ->
                    DropdownMenuItem(
                        text = { Text(label) },
                        onClick = { peerProtocol = code; protocolExpanded = false }
                    )
                }
            }
        }

        SectionHeader("Listening Port", glass.accentCyan)
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedTextField(
                value = listenPort,
                onValueChange = { listenPort = it.filter(Char::isDigit) },
                label = { Text("Incoming port (default 64219)") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                colors = glassFieldColors(),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.weight(1f).testTag("listen_port_input")
            )
            OutlinedButton(
                onClick = { listenPort = Random.nextInt(10000, 65536).toString() },
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.minimumInteractiveComponentSize().testTag("random_port_button")
            ) {
                Icon(Icons.Outlined.Casino, contentDescription = null, tint = glass.accentCyan, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text("Random", color = glass.accentCyan, fontSize = 12.sp)
            }
        }
        GlassCheckRow(
            label = "Use UPnP / NAT-PMP port forwarding",
            checked = useUpnp,
            onCheckedChange = { useUpnp = it },
            testTag = "upnp_natpmp_check"
        )

        SectionHeader("Connections Limits", glass.accentEmerald)
        LimitRow("Global max connections", maxGlobalConnEn, { maxGlobalConnEn = it }, maxGlobalConn, { maxGlobalConn = it })
        LimitRow("Max connections per torrent", maxPerTorrentConnEn, { maxPerTorrentConnEn = it }, maxPerTorrentConn, { maxPerTorrentConn = it })
        LimitRow("Global max upload slots", maxGlobalUlEn, { maxGlobalUlEn = it }, maxGlobalUl, { maxGlobalUl = it })
        LimitRow("Max upload slots per torrent", maxPerTorrentUlEn, { maxPerTorrentUlEn = it }, maxPerTorrentUl, { maxPerTorrentUl = it })

        SectionHeader("Proxy Server", glass.accentAmber)
        ExposedDropdownMenuBox(
            expanded = proxyExpanded,
            onExpandedChange = { proxyExpanded = it }
        ) {
            OutlinedTextField(
                value = PROXY_TYPES.firstOrNull { it.first == proxyType }?.second ?: "None",
                onValueChange = {},
                readOnly = true,
                label = { Text("Proxy type") },
                trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = proxyExpanded) },
                colors = glassFieldColors(),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .menuAnchor(MenuAnchorType.PrimaryNotEditable)
                    .testTag("proxy_type_dropdown")
            )
            ExposedDropdownMenu(
                expanded = proxyExpanded,
                onDismissRequest = { proxyExpanded = false }
            ) {
                PROXY_TYPES.forEach { (code, label) ->
                    DropdownMenuItem(
                        text = { Text(label) },
                        onClick = { proxyType = code; proxyExpanded = false }
                    )
                }
            }
        }
        if (proxyType != "NONE") {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = proxyHost,
                    onValueChange = { proxyHost = it },
                    label = { Text("Host") },
                    singleLine = true,
                    colors = glassFieldColors(),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.weight(2f)
                )
                OutlinedTextField(
                    value = proxyPort,
                    onValueChange = { proxyPort = it.filter(Char::isDigit) },
                    label = { Text("Port") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    colors = glassFieldColors(),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.weight(1f)
                )
            }
            GlassCheckRow(
                label = "Perform hostname lookup via proxy",
                checked = proxyHostnameLookup,
                onCheckedChange = { proxyHostnameLookup = it }
            )
            GlassCheckRow(
                label = "Use proxy for authentication",
                checked = proxyAuthEnabled,
                onCheckedChange = { proxyAuthEnabled = it }
            )
            if (proxyAuthEnabled) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = proxyUsername,
                        onValueChange = { proxyUsername = it },
                        label = { Text("Username") },
                        singleLine = true,
                        colors = glassFieldColors(),
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedTextField(
                        value = proxyPassword,
                        onValueChange = { proxyPassword = it },
                        label = { Text(if (prefs.proxyEncryptedPassword.isNotBlank()) "Password (saved)" else "Password") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        colors = glassFieldColors(),
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.weight(1f)
                    )
                }
            }
            Text("Use proxy for:", color = glass.textSecondary, fontSize = 12.sp)
            Row(modifier = Modifier.fillMaxWidth()) {
                Box(modifier = Modifier.weight(1f)) {
                    GlassCheckRow("BitTorrent", proxyForBt, { proxyForBt = it })
                }
                Box(modifier = Modifier.weight(1f)) {
                    GlassCheckRow("Peer connections", proxyForPeers, { proxyForPeers = it })
                }
            }
            Row(modifier = Modifier.fillMaxWidth()) {
                Box(modifier = Modifier.weight(1f)) {
                    GlassCheckRow("RSS feeds", proxyForRss, { proxyForRss = it })
                }
                Box(modifier = Modifier.weight(1f)) {
                    GlassCheckRow("General", proxyForGeneral, { proxyForGeneral = it })
                }
            }
        }

        SectionHeader("IP Filtering", glass.accentMagenta)
        GlassCheckRow(
            label = "Filter path (.dat / .p2p / .p2b)",
            subtitle = ipFilterPath.ifBlank { "No filter file imported yet" },
            checked = ipFilterEnabled,
            onCheckedChange = { ipFilterEnabled = it },
            testTag = "ip_filter_enabled_check"
        )
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
                onClick = { ipFilterPicker.launch(arrayOf("*/*")) },
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.weight(1f).minimumInteractiveComponentSize().testTag("pick_ip_filter_button")
            ) {
                Icon(Icons.Outlined.FolderOpen, contentDescription = null, tint = glass.accentCyan, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text("Browse", color = glass.accentCyan, fontSize = 12.sp)
            }
            OutlinedButton(
                onClick = onReloadIpFilter,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.weight(1f).minimumInteractiveComponentSize().testTag("reload_ip_filter_button")
            ) {
                Icon(Icons.Outlined.Refresh, contentDescription = null, tint = glass.accentEmerald, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text("Reload", color = glass.accentEmerald, fontSize = 12.sp)
            }
        }
        GlassCheckRow(
            label = "Apply to trackers",
            checked = ipFilterTrackers,
            onCheckedChange = { ipFilterTrackers = it }
        )
        val bannedCount = remember(bannedIpsText) {
            bannedIpsText.lines().count { it.trim().isNotEmpty() && !it.trim().startsWith("#") }
        }
        OutlinedButton(
            onClick = { bannedDialogOpen = true },
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier.fillMaxWidth().minimumInteractiveComponentSize().testTag("banned_ips_button")
        ) {
            Icon(Icons.Outlined.Block, contentDescription = null, tint = glass.accentMagenta, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(6.dp))
            Text("Manually banned IP addresses ($bannedCount)", color = glass.textPrimary, fontSize = 13.sp)
        }
    }

    if (bannedDialogOpen) {
        var draft by remember { mutableStateOf(bannedIpsText) }
        GlassDialogFrame(
            title = "Banned IP Addresses",
            subtitle = "One IP, CIDR (1.2.3.0/24), or range (a-b) per line",
            icon = { Icon(Icons.Outlined.Security, contentDescription = null, tint = glass.accentMagenta) },
            onDismiss = { bannedDialogOpen = false },
            footer = {
                TextButton(onClick = { bannedDialogOpen = false }) {
                    Text("Cancel", color = glass.textSecondary)
                }
                Spacer(Modifier.width(8.dp))
                Button(
                    onClick = {
                        bannedIpsText = draft
                        bannedDialogOpen = false
                    },
                    shape = RoundedCornerShape(50),
                    colors = ButtonDefaults.buttonColors(containerColor = glass.accentMagenta, contentColor = Color.White)
                ) {
                    Text("Save List")
                }
            }
        ) {
            OutlinedTextField(
                value = draft,
                onValueChange = { draft = it },
                label = { Text("IPs / Ranges") },
                placeholder = { Text("192.168.100.5\n10.0.0.0/24\n203.0.113.1-203.0.113.50") },
                minLines = 6,
                maxLines = 12,
                colors = glassFieldColors(),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth()
            )
        }
    }
}

@Composable
private fun LimitRow(
    label: String,
    enabled: Boolean,
    onEnabledChange: (Boolean) -> Unit,
    value: String,
    onValueChange: (String) -> Unit
) {
    val glass = LocalLiquidGlassPalette.current
    Row(
        modifier = Modifier.fillMaxWidth().minimumInteractiveComponentSize(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Checkbox(
            checked = enabled,
            onCheckedChange = onEnabledChange,
            colors = CheckboxDefaults.colors(
                checkedColor = glass.accentEmerald,
                uncheckedColor = glass.textSecondary,
                checkmarkColor = glass.onAccent
            )
        )
        Text(
            label,
            color = if (enabled) glass.textPrimary else glass.textSecondary,
            fontSize = 13.sp,
            modifier = Modifier.weight(1f)
        )
        OutlinedTextField(
            value = value,
            onValueChange = { onValueChange(it.filter(Char::isDigit)) },
            enabled = enabled,
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            colors = glassFieldColors(),
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.width(86.dp)
        )
    }
}
