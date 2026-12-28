package com.example.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.LinearScale
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.torrent.ProfileSwitchState
import com.example.torrent.TorrentEngineProfile
import com.example.ui.theme.LocalLiquidGlassPalette

/**
 * Shared segmented toggle `[ Sequential ] [ Traditional ]` with live zero-interruption
 * transition indicator (`Switching to ...` -> `... Active`, or failure retaining previous
 * profile with one-tap retry). Used at the top of Downloads, Dashboard, and Settings.
 */
@Composable
fun EngineProfileToggleBar(
    activeProfile: TorrentEngineProfile,
    switchState: ProfileSwitchState,
    onSelectProfile: (TorrentEngineProfile) -> Unit,
    modifier: Modifier = Modifier,
    showDescription: Boolean = false
) {
    val glass = LocalLiquidGlassPalette.current
    val isSwitching = switchState is ProfileSwitchState.Switching
    val highlightedProfile = when (switchState) {
        is ProfileSwitchState.Switching -> switchState.to
        is ProfileSwitchState.Active -> switchState.profile
        is ProfileSwitchState.Failed -> switchState.retainedProfile
        ProfileSwitchState.Idle -> activeProfile
    }

    val options = remember(glass.accentCyan, glass.accentEmerald) {
        TorrentEngineProfile.entries.map { profile ->
            GlassSegmentOption(
                value = profile,
                label = profile.label,
                icon = if (profile == TorrentEngineProfile.TRADITIONAL) Icons.Filled.Bolt else Icons.Filled.LinearScale,
                accent = if (profile == TorrentEngineProfile.TRADITIONAL) glass.accentEmerald else glass.accentCyan,
                testTag = "profile_toggle_${profile.name.lowercase()}"
            )
        }
    }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        GlassSegmentedControl(
            options = options,
            selectedValue = highlightedProfile,
            onSelect = { profile ->
                if (!isSwitching && profile != activeProfile) {
                    onSelectProfile(profile)
                }
            },
            enabled = !isSwitching,
            cornerRadius = 16.dp
        )

        when (switchState) {
            is ProfileSwitchState.Switching -> {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 4.dp)
                        .testTag("profile_switch_status"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(14.dp),
                        strokeWidth = 2.dp,
                        color = glass.accentAmber
                    )
                    Text(
                        text = "Switching to ${switchState.to.label}… (live, no stop/restart)",
                        style = MaterialTheme.typography.labelSmall,
                        color = glass.accentAmber,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            is ProfileSwitchState.Failed -> {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 4.dp)
                        .testTag("profile_switch_status"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        modifier = Modifier.weight(1f),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.ErrorOutline,
                            contentDescription = "Switch failed",
                            tint = glass.accentRose,
                            modifier = Modifier.size(15.dp)
                        )
                        Text(
                            text = "Kept ${switchState.retainedProfile.label}: ${switchState.reason}",
                            style = MaterialTheme.typography.labelSmall,
                            color = glass.accentRose,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    TextButton(
                        onClick = { onSelectProfile(switchState.attemptedProfile) },
                        modifier = Modifier.testTag("profile_switch_retry")
                    ) {
                        Text("Retry", style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
            else -> {
                val activeLabel = when (activeProfile) {
                    TorrentEngineProfile.SEQUENTIAL -> "Sequential Active • strict file order & SRTF buffer guard"
                    TorrentEngineProfile.TRADITIONAL -> "Traditional Active • multi-file rarest-first BitTorrent"
                }
                val activeAccent = if (activeProfile == TorrentEngineProfile.TRADITIONAL) glass.accentEmerald else glass.accentCyan
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 4.dp)
                        .testTag("profile_switch_status"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.CheckCircle,
                        contentDescription = null,
                        tint = activeAccent,
                        modifier = Modifier.size(14.dp)
                    )
                    Text(
                        text = if (showDescription) activeLabel else "${activeProfile.label} Active",
                        style = MaterialTheme.typography.labelSmall,
                        color = activeAccent,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}
