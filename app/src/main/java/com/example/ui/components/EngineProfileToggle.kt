package com.example.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.LinearScale
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.torrent.ProfileSwitchState
import com.example.torrent.TorrentEngineProfile
import com.example.ui.theme.AirAmber
import com.example.ui.theme.AirTeal
import com.example.ui.theme.GlassCyan
import com.example.ui.theme.GlassSurfaceBorder

/**
 * Shared segmented toggle `[ Sequential ] [ Traditional ]` with live zero-interruption
 * transition indicator (`Switching to ...` -> `... Active`, or failure retaining previous
 * profile with one-tap retry). Used at the top of Downloads and in Settings.
 */
@Composable
fun EngineProfileToggleBar(
    activeProfile: TorrentEngineProfile,
    switchState: ProfileSwitchState,
    onSelectProfile: (TorrentEngineProfile) -> Unit,
    modifier: Modifier = Modifier,
    showDescription: Boolean = false
) {
    val isSwitching = switchState is ProfileSwitchState.Switching
    val highlightedProfile = when (switchState) {
        is ProfileSwitchState.Switching -> switchState.to
        is ProfileSwitchState.Active -> switchState.profile
        is ProfileSwitchState.Failed -> switchState.retainedProfile
        ProfileSwitchState.Idle -> activeProfile
    }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Surface(
            shape = RoundedCornerShape(14.dp),
            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
            border = BorderStroke(1.dp, GlassSurfaceBorder),
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(4.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                TorrentEngineProfile.entries.forEach { profile ->
                    val selected = highlightedProfile == profile
                    val bgColor = if (selected) {
                        if (profile == TorrentEngineProfile.TRADITIONAL) AirTeal.copy(alpha = 0.22f)
                        else GlassCyan.copy(alpha = 0.20f)
                    } else Color.Transparent
                    val border = if (selected) {
                        BorderStroke(
                            1.dp,
                            if (profile == TorrentEngineProfile.TRADITIONAL) AirTeal.copy(alpha = 0.7f)
                            else GlassCyan.copy(alpha = 0.7f)
                        )
                    } else null
                    val fgColor = if (selected) {
                        if (profile == TorrentEngineProfile.TRADITIONAL) AirTeal else GlassCyan
                    } else MaterialTheme.colorScheme.onSurfaceVariant

                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = bgColor,
                        border = border,
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(10.dp))
                            .clickable(enabled = !isSwitching && profile != activeProfile) {
                                onSelectProfile(profile)
                            }
                            .testTag("profile_toggle_${profile.name.lowercase()}")
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 10.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.Center
                        ) {
                            Icon(
                                imageVector = if (profile == TorrentEngineProfile.TRADITIONAL) Icons.Filled.Bolt else Icons.Filled.LinearScale,
                                contentDescription = null,
                                tint = fgColor,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = profile.label,
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                color = fgColor,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }
        }

        // Transition / confirmation / failure status pill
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
                        color = AirAmber
                    )
                    Text(
                        text = "Switching to ${switchState.to.label}… (live, no stop/restart)",
                        style = MaterialTheme.typography.labelSmall,
                        color = AirAmber,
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
                            tint = MaterialTheme.colorScheme.error,
                            modifier = Modifier.size(15.dp)
                        )
                        Text(
                            text = "Kept ${switchState.retainedProfile.label}: ${switchState.reason}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.error,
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
                        tint = if (activeProfile == TorrentEngineProfile.TRADITIONAL) AirTeal else GlassCyan,
                        modifier = Modifier.size(14.dp)
                    )
                    Text(
                        text = if (showDescription) activeLabel else "${activeProfile.label} Active",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (activeProfile == TorrentEngineProfile.TRADITIONAL) AirTeal else GlassCyan,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}
