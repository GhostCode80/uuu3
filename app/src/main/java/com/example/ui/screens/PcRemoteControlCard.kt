package com.example.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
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
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Laptop
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.data.AppPreferences
import com.example.remote.RemoteAuthHelper
import com.example.ui.components.PillBadge
import com.example.ui.theme.AirAmber
import com.example.ui.theme.AirTeal

data class PcRemoteUiState(
    val isRunning: Boolean = false,
    val boundPort: Int = 8080,
    val urls: List<String> = emptyList(),
    val lastError: String = ""
)

@Composable
fun PcRemoteControlCard(
    prefs: AppPreferences,
    remoteState: PcRemoteUiState,
    onToggleEnabled: (Boolean) -> Unit,
    onStartStopServer: (Boolean) -> Unit,
    onSavePort: (Int) -> Unit,
    onSetPin: (String) -> Unit,
    onClearPin: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var portText by remember(prefs.remoteServerPort) { mutableStateOf(prefs.remoteServerPort.toString()) }
    var pinInput by remember { mutableStateOf("") }

    val previewUrls = remember(remoteState.isRunning, remoteState.urls, prefs.remoteServerPort) {
        if (remoteState.isRunning && remoteState.urls.isNotEmpty()) remoteState.urls
        else RemoteAuthHelper.formatUrls(prefs.remoteServerPort)
    }
    val primaryUrl = previewUrls.firstOrNull() ?: "http://127.0.0.1:${prefs.remoteServerPort}"
    val portParsed = portText.trim().toIntOrNull()
    val portValid = portParsed != null && portParsed in 1024..65535

    Card(
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Filled.Laptop, contentDescription = null, tint = if (remoteState.isRunning) AirTeal else MaterialTheme.colorScheme.primary)
                    Column {
                        Text("PC Remote Control", style = MaterialTheme.typography.titleMedium)
                        Text(
                            text = "Manage torrents & cloud uploads from your PC browser",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                PillBadge(
                    text = if (remoteState.isRunning) "RUNNING" else "STOPPED",
                    containerColor = if (remoteState.isRunning) AirTeal.copy(alpha = 0.16f) else MaterialTheme.colorScheme.surfaceVariant,
                    contentColor = if (remoteState.isRunning) AirTeal else MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                    Text("Enable PC Remote Control", style = MaterialTheme.typography.bodyMedium)
                    Text(
                        text = "Auto-starts web server & holds Wi-Fi lock in background",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = prefs.remoteServerEnabled,
                    onCheckedChange = onToggleEnabled,
                    modifier = Modifier.testTag("enable_pc_remote_switch")
                )
            }

            // Local IP / URL display with quick-copy button
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = if (remoteState.isRunning) AirTeal.copy(alpha = 0.10f) else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
                border = BorderStroke(
                    1.dp,
                    if (remoteState.isRunning) AirTeal.copy(alpha = 0.35f) else MaterialTheme.colorScheme.outlineVariant
                ),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(start = 12.dp, top = 8.dp, bottom = 8.dp, end = 4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = if (remoteState.isRunning) "Open in PC browser (same Wi-Fi / Tailscale)" else "Server address when started",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Text(
                                text = primaryUrl,
                                style = MaterialTheme.typography.titleSmall.copy(fontFamily = FontFamily.Monospace, fontWeight = FontWeight.SemiBold),
                                color = if (remoteState.isRunning) AirTeal else MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        IconButton(
                            onClick = {
                                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                cm.setPrimaryClip(ClipData.newPlainText("PC Remote URL", primaryUrl))
                                Toast.makeText(context, "Copied $primaryUrl", Toast.LENGTH_SHORT).show()
                            },
                            modifier = Modifier.testTag("copy_remote_url_button")
                        ) {
                            Icon(Icons.Filled.ContentCopy, contentDescription = "Copy URL", tint = if (remoteState.isRunning) AirTeal else MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    if (previewUrls.size > 1) {
                        Text(
                            text = "Also: ${previewUrls.drop(1).joinToString(" • ")}",
                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(end = 8.dp)
                        )
                    }
                }
            }

            if (remoteState.lastError.isNotBlank()) {
                Text(
                    text = remoteState.lastError,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
            }

            Button(
                onClick = { onStartStopServer(!remoteState.isRunning) },
                colors = if (remoteState.isRunning) {
                    ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.errorContainer,
                        contentColor = MaterialTheme.colorScheme.onErrorContainer
                    )
                } else {
                    ButtonDefaults.buttonColors()
                },
                modifier = Modifier.fillMaxWidth().testTag("toggle_remote_server_button")
            ) {
                Icon(
                    imageVector = if (remoteState.isRunning) Icons.Filled.Stop else Icons.Filled.PlayArrow,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(Modifier.width(8.dp))
                Text(if (remoteState.isRunning) "Stop Server" else "Start Server")
            }

            HorizontalDivider()

            // Configurable Port
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedTextField(
                    value = portText,
                    onValueChange = { portText = it.filter(Char::isDigit).take(5) },
                    label = { Text("Port (1024–65535)") },
                    singleLine = true,
                    isError = portText.isNotEmpty() && !portValid,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.weight(1f).testTag("remote_port_input")
                )
                OutlinedButton(
                    onClick = { portParsed?.let(onSavePort) },
                    enabled = portValid && portParsed != prefs.remoteServerPort,
                    modifier = Modifier.testTag("save_remote_port_button")
                ) {
                    Text("Save Port")
                }
            }

            // Optional PIN / Password Protection
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Icon(Icons.Filled.Lock, contentDescription = null, modifier = Modifier.size(16.dp), tint = if (prefs.hasRemoteServerPin) AirTeal else AirAmber)
                        Text(
                            text = if (prefs.hasRemoteServerPin) "PIN/Password Protection: ON" else "PIN/Password Protection: OFF",
                            style = MaterialTheme.typography.bodySmall,
                            color = if (prefs.hasRemoteServerPin) AirTeal else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    if (prefs.hasRemoteServerPin) {
                        TextButton(onClick = onClearPin, modifier = Modifier.testTag("clear_remote_pin_button")) {
                            Text("Remove PIN", color = MaterialTheme.colorScheme.error)
                        }
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    OutlinedTextField(
                        value = pinInput,
                        onValueChange = { pinInput = it },
                        label = { Text(if (prefs.hasRemoteServerPin) "New PIN / Password" else "Optional PIN / Password") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        modifier = Modifier.weight(1f).testTag("remote_pin_input")
                    )
                    OutlinedButton(
                        onClick = {
                            onSetPin(pinInput.trim())
                            pinInput = ""
                        },
                        enabled = pinInput.trim().length >= 4,
                        modifier = Modifier.testTag("save_remote_pin_button")
                    ) {
                        Text("Set PIN")
                    }
                }
                Text(
                    text = "Torrents added from PC inherit your default Cloud Drive auto-upload & auto-delete settings.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}
