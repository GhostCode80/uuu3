package com.example.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.data.AppPreferences
import com.example.diagnostics.AppEventLogger
import com.example.diagnostics.EventLevel
import com.example.ui.components.formatRelativeDate
import com.example.ui.theme.AirAmber
import com.example.ui.theme.AirRed
import com.example.ui.theme.AirTeal
import com.example.ui.theme.LocalLiquidGlassPalette

/**
 * Top-bar accessible Notifications dialog displaying recovery alerts, storage warnings,
 * errors, and recent transfer events without cluttering Settings.
 */
@Composable
fun NotificationsDialog(
    prefs: AppPreferences,
    onResumeAfterUserTap: () -> Unit,
    onOpenNotificationSettings: () -> Unit,
    onDismiss: () -> Unit
) {
    val glass = LocalLiquidGlassPalette.current
    val events by AppEventLogger.events.collectAsStateWithLifecycle()
    val alerts = remember(events) {
        events.filter { it.level == EventLevel.WARN || it.level == EventLevel.ERROR }.take(15)
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(Icons.Filled.Notifications, contentDescription = null, tint = glass.accentCyan)
                Text("Notifications & Alerts")
            }
        },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth().heightIn(max = 380.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                if (prefs.bootRecoveryNeedsUserTap && prefs.bootRecoveryStatus.isNotBlank()) {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = AirAmber.copy(alpha = 0.14f),
                        border = BorderStroke(1.dp, AirAmber.copy(alpha = 0.45f)),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = "Recovery Action Needed",
                                style = MaterialTheme.typography.titleSmall,
                                color = AirAmber,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                text = prefs.bootRecoveryStatus,
                                style = MaterialTheme.typography.bodySmall,
                                color = glass.textPrimary
                            )
                            Button(
                                onClick = {
                                    onResumeAfterUserTap()
                                    onDismiss()
                                },
                                modifier = Modifier.fillMaxWidth().testTag("notif_tap_to_resume_button")
                            ) {
                                Icon(Icons.Filled.CloudUpload, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Resume Now")
                            }
                        }
                    }
                }

                if (alerts.isEmpty() && !prefs.bootRecoveryNeedsUserTap) {
                    Text(
                        text = "All clear — no active warnings, errors, or recovery alerts.",
                        style = MaterialTheme.typography.bodySmall,
                        color = glass.textSecondary
                    )
                } else {
                    LazyColumn(
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        items(alerts, key = { "alert_${it.id}" }) { ev ->
                            val tint = if (ev.level == EventLevel.ERROR) AirRed else AirAmber
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = tint.copy(alpha = 0.10f),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Row(
                                    modifier = Modifier.padding(10.dp),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalAlignment = Alignment.Top
                                ) {
                                    Icon(Icons.Filled.WarningAmber, contentDescription = null, tint = tint, modifier = Modifier.size(16.dp))
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(ev.message, style = MaterialTheme.typography.bodySmall, color = glass.textPrimary)
                                        Text(
                                            "${ev.category.name} • ${formatRelativeDate(ev.timestampMs)}",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = AirTeal
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Close") }
        },
        dismissButton = {
            TextButton(
                onClick = {
                    onDismiss()
                    onOpenNotificationSettings()
                }
            ) {
                Text("Preferences")
            }
        }
    )
}
