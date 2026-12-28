package com.example.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.example.data.AppPreferences
import com.example.torrent.PieceSelectionStrategy
import com.example.torrent.TraditionalSeedingBehavior
import com.example.ui.components.HelpTopic
import com.example.ui.components.InfoIconButton
import com.example.ui.theme.AirTeal

/**
 * Dedicated settings section for the Traditional (Standard BitTorrent) profile.
 * All options here are genuinely wired to TorrentCloudService & TraditionalScheduler.
 * Sequential profile settings remain completely untouched in their own section.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TraditionalProfileSettingsSection(
    prefs: AppPreferences,
    onSave: (
        maxActiveTorrents: Int,
        maxActiveDownloads: Int,
        maxPerTorrentConnections: Int,
        maxGlobalConnections: Int,
        downloadLimitKbps: Int,
        uploadLimitKbps: Int,
        maxSimultaneousFiles: Int,
        pieceSelection: String,
        seedingBehavior: String,
        seedRatioLimit: Float
    ) -> Unit,
    modifier: Modifier = Modifier
) {
    var maxActiveTorrents by remember(prefs.traditionalMaxActiveTorrents) { mutableStateOf(prefs.traditionalMaxActiveTorrents.toString()) }
    var maxActiveDownloads by remember(prefs.traditionalMaxActiveDownloads) { mutableStateOf(prefs.traditionalMaxActiveDownloads.toString()) }
    var maxPerTorrentConn by remember(prefs.traditionalMaxPerTorrentConnections) { mutableStateOf(prefs.traditionalMaxPerTorrentConnections.toString()) }
    var maxGlobalConn by remember(prefs.traditionalMaxGlobalConnections) { mutableStateOf(prefs.traditionalMaxGlobalConnections.toString()) }
    var dlLimitKbps by remember(prefs.traditionalDownloadLimitKbps) { mutableStateOf(prefs.traditionalDownloadLimitKbps.toString()) }
    var ulLimitKbps by remember(prefs.traditionalUploadLimitKbps) { mutableStateOf(prefs.traditionalUploadLimitKbps.toString()) }
    var maxSimFiles by remember(prefs.traditionalMaxSimultaneousFiles) { mutableStateOf(prefs.traditionalMaxSimultaneousFiles.toString()) }
    var pieceSelection by remember(prefs.traditionalPieceSelection) { mutableStateOf(prefs.traditionalPieceSelectionEnum) }
    var seedingBehavior by remember(prefs.traditionalSeedingBehavior) { mutableStateOf(prefs.traditionalSeedingBehaviorEnum) }
    var seedRatioText by remember(prefs.traditionalSeedRatioLimit) { mutableStateOf(prefs.traditionalSeedRatioLimit.toString()) }

    LaunchedEffect(prefs) {
        maxActiveTorrents = prefs.traditionalMaxActiveTorrents.toString()
        maxActiveDownloads = prefs.traditionalMaxActiveDownloads.toString()
        maxPerTorrentConn = prefs.traditionalMaxPerTorrentConnections.toString()
        maxGlobalConn = prefs.traditionalMaxGlobalConnections.toString()
        dlLimitKbps = prefs.traditionalDownloadLimitKbps.toString()
        ulLimitKbps = prefs.traditionalUploadLimitKbps.toString()
        maxSimFiles = prefs.traditionalMaxSimultaneousFiles.toString()
        pieceSelection = prefs.traditionalPieceSelectionEnum
        seedingBehavior = prefs.traditionalSeedingBehaviorEnum
        seedRatioText = prefs.traditionalSeedRatioLimit.toString()
    }

    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
        modifier = modifier
            .fillMaxWidth()
            .testTag("traditional_settings_section")
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Traditional Settings",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = AirTeal
                    )
                    Text(
                        text = "Multi-file BitTorrent • applies only when Traditional is active",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                InfoIconButton(topic = HelpTopic.TRADITIONAL_SETTINGS)
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                OutlinedTextField(
                    value = maxActiveTorrents,
                    onValueChange = { maxActiveTorrents = it.filter(Char::isDigit).take(2) },
                    label = { Text("Max Active Torrents") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.weight(1f).testTag("trad_max_active_torrents")
                )
                OutlinedTextField(
                    value = maxActiveDownloads,
                    onValueChange = { maxActiveDownloads = it.filter(Char::isDigit).take(2) },
                    label = { Text("Max Active DL") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.weight(1f).testTag("trad_max_active_dl")
                )
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                OutlinedTextField(
                    value = maxPerTorrentConn,
                    onValueChange = { maxPerTorrentConn = it.filter(Char::isDigit).take(3) },
                    label = { Text("Per-Torrent Conn") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.weight(1f).testTag("trad_per_torrent_conn")
                )
                OutlinedTextField(
                    value = maxGlobalConn,
                    onValueChange = { maxGlobalConn = it.filter(Char::isDigit).take(4) },
                    label = { Text("Global Max Conn") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.weight(1f).testTag("trad_global_conn")
                )
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                OutlinedTextField(
                    value = dlLimitKbps,
                    onValueChange = { dlLimitKbps = it.filter(Char::isDigit).take(6) },
                    label = { Text("DL Limit KB/s (0=∞)") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.weight(1f).testTag("trad_dl_limit")
                )
                OutlinedTextField(
                    value = ulLimitKbps,
                    onValueChange = { ulLimitKbps = it.filter(Char::isDigit).take(6) },
                    label = { Text("UL Limit KB/s (0=∞)") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.weight(1f).testTag("trad_ul_limit")
                )
            }

            OutlinedTextField(
                value = maxSimFiles,
                onValueChange = { maxSimFiles = it.filter(Char::isDigit).take(3) },
                label = { Text("Max Simultaneous Files (0 = all eligible files)") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.fillMaxWidth().testTag("trad_max_sim_files")
            )

            Text(
                text = "Piece Selection Strategy",
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Medium
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                PieceSelectionStrategy.entries.forEach { strat ->
                    FilterChip(
                        selected = pieceSelection == strat,
                        onClick = { pieceSelection = strat },
                        label = { Text(strat.label, style = MaterialTheme.typography.labelSmall) },
                        modifier = Modifier.testTag("trad_piece_${strat.name.lowercase()}")
                    )
                }
            }

            Text(
                text = "After Download Completes (Device-Only Torrents)",
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Medium
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                TraditionalSeedingBehavior.entries.forEach { beh ->
                    FilterChip(
                        selected = seedingBehavior == beh,
                        onClick = { seedingBehavior = beh },
                        label = { Text(beh.label, style = MaterialTheme.typography.labelSmall) },
                        modifier = Modifier.testTag("trad_seed_${beh.name.lowercase()}")
                    )
                }
            }
            if (seedingBehavior == TraditionalSeedingBehavior.SEED_TO_RATIO) {
                OutlinedTextField(
                    value = seedRatioText,
                    onValueChange = { seedRatioText = it.filter { c -> c.isDigit() || c == '.' }.take(5) },
                    label = { Text("Seed Ratio Limit") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    modifier = Modifier.fillMaxWidth().testTag("trad_seed_ratio")
                )
            }

            Button(
                onClick = {
                    onSave(
                        maxActiveTorrents.toIntOrNull() ?: prefs.traditionalMaxActiveTorrents,
                        maxActiveDownloads.toIntOrNull() ?: prefs.traditionalMaxActiveDownloads,
                        maxPerTorrentConn.toIntOrNull() ?: prefs.traditionalMaxPerTorrentConnections,
                        maxGlobalConn.toIntOrNull() ?: prefs.traditionalMaxGlobalConnections,
                        dlLimitKbps.toIntOrNull() ?: 0,
                        ulLimitKbps.toIntOrNull() ?: 0,
                        maxSimFiles.toIntOrNull() ?: 0,
                        pieceSelection.name,
                        seedingBehavior.name,
                        seedRatioText.toFloatOrNull() ?: prefs.traditionalSeedRatioLimit
                    )
                },
                modifier = Modifier.fillMaxWidth().testTag("trad_save_button")
            ) {
                Text("Save Traditional Settings")
            }
        }
    }
}
