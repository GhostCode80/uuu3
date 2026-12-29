package com.example.ui.screens

import android.content.Intent
import android.net.Uri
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.rememberModalBottomSheetState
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.data.CacheMode
import com.example.data.ConnectionTestResult
import com.example.data.DriveEntity
import com.example.data.DriveProtocol
import com.example.ui.components.protocolIcon
import com.example.ui.theme.AirTeal
import com.example.ui.theme.DriveAccents

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AddEditDriveSheet(
    existingDrive: DriveEntity?,
    initialProtocol: DriveProtocol?,
    suggestedLetter: String,
    defaultReadOnly: Boolean,
    testingConnection: Boolean,
    testResult: ConnectionTestResult?,
    onClearTestResult: () -> Unit,
    onTestConnection: (DriveEntity, String) -> Unit,
    onSave: (DriveEntity, String, Boolean) -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    var protocol by remember {
        mutableStateOf(existingDrive?.protocolEnum ?: initialProtocol ?: DriveProtocol.WEBDAV)
    }
    var name by remember { mutableStateOf(existingDrive?.name ?: "") }
    var driveLetter by remember { mutableStateOf(existingDrive?.driveLetter ?: suggestedLetter) }
    var hostUrl by remember { mutableStateOf(existingDrive?.hostUrl ?: "") }
    var portText by remember {
        mutableStateOf(
            (existingDrive?.port ?: protocol.defaultPort).let { if (it > 0) it.toString() else "" }
        )
    }
    var basePath by remember { mutableStateOf(existingDrive?.basePath ?: "/") }
    var username by remember { mutableStateOf(existingDrive?.username ?: "") }
    var password by remember { mutableStateOf("") }
    var showPassword by remember { mutableStateOf(false) }
    var safTreeUri by remember { mutableStateOf(existingDrive?.safTreeUri ?: "") }
    var useTls by remember { mutableStateOf(existingDrive?.useTls ?: true) }
    var allowSelfSigned by remember { mutableStateOf(existingDrive?.allowSelfSigned ?: false) }
    var anonymousFtp by remember { mutableStateOf(existingDrive?.anonymousFtp ?: false) }
    var readOnly by remember { mutableStateOf(existingDrive?.readOnly ?: defaultReadOnly) }
    var autoMount by remember { mutableStateOf(existingDrive?.autoMountOnStartup ?: true) }
    var cacheMode by remember { mutableStateOf(existingDrive?.cacheModeEnum ?: CacheMode.SMART_CACHE) }
    var accentIndex by remember { mutableIntStateOf(existingDrive?.accentIndex ?: 0) }
    var validationError by remember { mutableStateOf<String?>(null) }

    val folderPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree()
    ) { uri: Uri? ->
        if (uri != null) {
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            }
            safTreeUri = uri.toString()
            if (name.isBlank()) {
                name = uri.lastPathSegment?.substringAfterLast(':')?.substringAfterLast('/')?.ifBlank { "Android Folder" } ?: "Android Folder"
            }
            validationError = null
        }
    }

    LaunchedEffect(Unit) { onClearTestResult() }

    fun buildDraft(): DriveEntity {
        val cleanName = name.trim().ifEmpty { protocol.displayName }
        return DriveEntity(
            id = existingDrive?.id ?: "",
            name = cleanName,
            driveLetter = driveLetter.trim().uppercase().take(1).ifEmpty { suggestedLetter },
            protocol = protocol.name,
            hostUrl = hostUrl.trim(),
            port = portText.toIntOrNull() ?: 0,
            basePath = basePath.trim().ifEmpty { "/" },
            username = username.trim(),
            encryptedPassword = existingDrive?.encryptedPassword ?: "",
            safTreeUri = safTreeUri,
            useTls = useTls,
            allowSelfSigned = allowSelfSigned,
            anonymousFtp = anonymousFtp,
            isMounted = existingDrive?.isMounted ?: true,
            autoMountOnStartup = autoMount,
            readOnly = if (!protocol.supportsWrite) true else readOnly,
            cacheMode = cacheMode.name,
            cacheLimitMb = existingDrive?.cacheLimitMb ?: 250,
            accentIndex = accentIndex,
            totalSpaceBytes = existingDrive?.totalSpaceBytes ?: -1L,
            usedSpaceBytes = existingDrive?.usedSpaceBytes ?: -1L,
            lastConnectedMs = existingDrive?.lastConnectedMs ?: 0L,
            createdAtMs = existingDrive?.createdAtMs ?: System.currentTimeMillis()
        )
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = if (existingDrive == null) "Mount New Drive" else "Configure ${existingDrive.normalizedLetter}",
                    style = MaterialTheme.typography.headlineSmall
                )
                IconButton(onClick = onDismiss) {
                    Icon(Icons.Filled.Close, contentDescription = stringResource(R.string.cd_close))
                }
            }

            // Protocol picker
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Protocol", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    DriveProtocol.entries.forEach { p ->
                        FilterChip(
                            selected = protocol == p,
                            enabled = existingDrive == null || existingDrive.protocolEnum == p,
                            onClick = {
                                protocol = p
                                if (existingDrive == null) {
                                    driveLetter = p.defaultLetter.toString()
                                    portText = if (p.defaultPort > 0) p.defaultPort.toString() else ""
                                    readOnly = if (!p.supportsWrite) true else defaultReadOnly
                                }
                                onClearTestResult()
                            },
                            label = { Text(p.displayName) },
                            leadingIcon = { Icon(protocolIcon(p), null, Modifier.size(16.dp)) },
                            modifier = Modifier.testTag("protocol_chip_${p.name.lowercase()}")
                        )
                    }
                }
            }

            // Display Name + Drive Letter
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Drive Name") },
                    placeholder = { Text("e.g. Home Nextcloud") },
                    singleLine = true,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("drive_name_input")
                )
                OutlinedTextField(
                    value = driveLetter,
                    onValueChange = { v -> driveLetter = v.filter { it.isLetter() }.uppercase().take(1) },
                    label = { Text("Letter") },
                    placeholder = { Text("W") },
                    singleLine = true,
                    suffix = { Text(":") },
                    modifier = Modifier
                        .width(90.dp)
                        .testTag("drive_letter_input")
                )
            }

            // Protocol-specific fields
            when (protocol) {
                DriveProtocol.SAF -> {
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Text(
                                text = if (safTreeUri.isBlank()) "Pick any folder on your phone, SD card, USB drive, or another cloud provider installed on Android."
                                else "Linked folder:\n$safTreeUri",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            OutlinedButton(
                                onClick = { folderPicker.launch(null) },
                                modifier = Modifier.testTag("pick_saf_folder_button")
                            ) {
                                Icon(Icons.Filled.FolderOpen, null, Modifier.size(18.dp))
                                Spacer(Modifier.width(8.dp))
                                Text(if (safTreeUri.isBlank()) "Choose Android Folder" else "Change Folder")
                            }
                        }
                    }
                }
                DriveProtocol.LOCAL -> {
                    Surface(
                        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f),
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = "Creates an isolated real disk directory inside app storage. Ideal for fast offline staging, local notes, and syncing with WebDAV/FTP drives.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.padding(14.dp)
                        )
                    }
                }
                DriveProtocol.POOLED -> {
                    Surface(
                        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f),
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = "Combines every other mounted drive into one unified virtual disk (P:), displaying each account as a top-level folder and summing free space.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.padding(14.dp)
                        )
                    }
                }
                else -> {
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        OutlinedTextField(
                            value = hostUrl,
                            onValueChange = { hostUrl = it; validationError = null },
                            label = {
                                Text(
                                    when {
                                        protocol == DriveProtocol.S3 -> "S3 Bucket Endpoint URL"
                                        protocol == DriveProtocol.FTP -> "FTP Host / IP"
                                        protocol == DriveProtocol.HTTP_INDEX -> "HTTP Directory URL"
                                        protocol.isBridgeCloud -> "${protocol.displayName} WebDAV/Bridge URL"
                                        else -> "WebDAV Server URL"
                                    }
                                )
                            },
                            placeholder = {
                                Text(
                                    when {
                                        protocol == DriveProtocol.S3 -> "https://bucket.s3.amazonaws.com"
                                        protocol == DriveProtocol.FTP -> "ftp.example.com"
                                        protocol.isBridgeCloud -> "https://your-rclone-or-webdav-bridge/dav"
                                        else -> "https://cloud.example.com/dav"
                                    }
                                )
                            },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                            modifier = Modifier
                                .weight(1f)
                                .testTag("drive_host_input")
                        )
                        if (protocol != DriveProtocol.HTTP_INDEX) {
                            OutlinedTextField(
                                value = portText,
                                onValueChange = { portText = it.filter { ch -> ch.isDigit() }.take(5) },
                                label = { Text("Port") },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                modifier = Modifier.width(90.dp)
                            )
                        }
                    }

                    OutlinedTextField(
                        value = basePath,
                        onValueChange = { basePath = it },
                        label = { Text("Remote Root Path") },
                        placeholder = { Text("/") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )

                    if (protocol == DriveProtocol.FTP) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("Anonymous FTP login", style = MaterialTheme.typography.bodyMedium)
                            Switch(checked = anonymousFtp, onCheckedChange = { anonymousFtp = it })
                        }
                    }

                    if (protocol != DriveProtocol.HTTP_INDEX && (protocol != DriveProtocol.FTP || !anonymousFtp)) {
                        OutlinedTextField(
                            value = username,
                            onValueChange = { username = it },
                            label = { Text(if (protocol == DriveProtocol.S3) "Access Key ID" else "Username / Account") },
                            singleLine = true,
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("drive_username_input")
                        )
                        OutlinedTextField(
                            value = password,
                            onValueChange = { password = it },
                            label = {
                                Text(
                                    if (existingDrive?.encryptedPassword?.isNotEmpty() == true) "Secret / Token (leave blank to keep)"
                                    else if (protocol == DriveProtocol.S3) "Bearer Token / Secret"
                                    else "Password / App Token"
                                )
                            },
                            singleLine = true,
                            visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
                            trailingIcon = {
                                IconButton(onClick = { showPassword = !showPassword }) {
                                    Icon(
                                        if (showPassword) Icons.Filled.VisibilityOff else Icons.Filled.Visibility,
                                        contentDescription = "Toggle password visibility"
                                    )
                                }
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("drive_password_input")
                        )
                    }

                    if (protocol == DriveProtocol.WEBDAV) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("Use HTTPS / TLS", style = MaterialTheme.typography.bodyMedium)
                                Text("Recommended for remote clouds", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            Switch(checked = useTls, onCheckedChange = { useTls = it })
                        }
                        if (useTls) {
                            Text(
                                text = "HTTPS uses standard certificate and hostname verification.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }

                        // Honest note about Google Drive / OneDrive / Dropbox WebDAV bridge
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier.padding(12.dp),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                verticalAlignment = Alignment.Top
                            ) {
                                Icon(Icons.Filled.Info, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(18.dp))
                                Text(
                                    text = "Works directly with Nextcloud, ownCloud, Koofr, Box WebDAV, pCloud, Synology NAS, or rclone serve webdav (for Google Drive/OneDrive/Dropbox with zero API cost).",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                    val trimmedHost = hostUrl.trim()
                    val isUnencryptedConnection = protocol == DriveProtocol.FTP ||
                        protocol == DriveProtocol.HTTP_INDEX ||
                        (protocol == DriveProtocol.WEBDAV && !useTls) ||
                        trimmedHost.startsWith("http://", ignoreCase = true)
                    if (isUnencryptedConnection) {
                        Surface(
                            color = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.7f),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("unencrypted_connection_warning")
                        ) {
                            Row(
                                modifier = Modifier.padding(12.dp),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                verticalAlignment = Alignment.Top
                            ) {
                                Icon(
                                    Icons.Filled.ErrorOutline,
                                    contentDescription = "Unencrypted connection warning",
                                    tint = MaterialTheme.colorScheme.onTertiaryContainer,
                                    modifier = Modifier.size(18.dp)
                                )
                                Text(
                                    text = "Unencrypted connection: HTTP and plain FTP transmit credentials and file data without encryption. Use HTTPS, FTPS, or SFTP whenever supported. Keep plaintext connections to trusted local LAN hosts.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onTertiaryContainer
                                )
                            }
                        }
                    }
                }
            }

            HorizontalDivider()

            // Accent Color Selector
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Badge Accent", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    DriveAccents.forEachIndexed { idx, color ->
                        Box(
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .size(30.dp)
                                .clip(CircleShape)
                                .background(color)
                                .then(
                                    if (accentIndex == idx) Modifier.border(2.5.dp, MaterialTheme.colorScheme.onSurface, CircleShape)
                                    else Modifier
                                )
                                .clickable { accentIndex = idx }
                        )
                    }
                }
            }

            // Cache Mode
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Cache Strategy", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    CacheMode.entries.forEach { mode ->
                        FilterChip(
                            selected = cacheMode == mode,
                            onClick = { cacheMode = mode },
                            label = { Text(mode.displayName) }
                        )
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Read-Only Protection", style = MaterialTheme.typography.bodyMedium)
                    Text("Prevents accidental edits or deletes", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Switch(
                    checked = if (!protocol.supportsWrite) true else readOnly,
                    enabled = protocol.supportsWrite,
                    onCheckedChange = { readOnly = it }
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Mount automatically on startup", style = MaterialTheme.typography.bodyMedium)
                Switch(checked = autoMount, onCheckedChange = { autoMount = it })
            }

            validationError?.let { err ->
                Text(err, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }

            if (testResult != null) {
                Surface(
                    color = if (testResult.success) AirTeal.copy(alpha = 0.14f) else MaterialTheme.colorScheme.errorContainer,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(12.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            if (testResult.success) Icons.Filled.CheckCircle else Icons.Filled.ErrorOutline,
                            contentDescription = null,
                            tint = if (testResult.success) AirTeal else MaterialTheme.colorScheme.error
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = testResult.message,
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.Medium,
                                color = if (testResult.success) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onErrorContainer
                            )
                            if (testResult.latencyMs > 0L) {
                                Text(
                                    text = "Response time: ${testResult.latencyMs} ms",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                OutlinedButton(
                    onClick = {
                        if (protocol == DriveProtocol.SAF && safTreeUri.isBlank()) {
                            validationError = "Choose an Android folder first."
                            return@OutlinedButton
                        }
                        if (protocol != DriveProtocol.LOCAL && protocol != DriveProtocol.SAF && protocol != DriveProtocol.POOLED && hostUrl.isBlank()) {
                            validationError = "Enter a server/bridge URL."
                            return@OutlinedButton
                        }
                        validationError = null
                        onTestConnection(buildDraft(), password)
                    },
                    enabled = !testingConnection,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("test_connection_button")
                ) {
                    if (testingConnection) {
                        CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(8.dp))
                    }
                    Text(stringResource(R.string.action_test_connection))
                }
                Button(
                    onClick = {
                        if (protocol == DriveProtocol.SAF && safTreeUri.isBlank()) {
                            validationError = "Choose an Android folder first."
                            return@Button
                        }
                        if (protocol != DriveProtocol.LOCAL && protocol != DriveProtocol.SAF && protocol != DriveProtocol.POOLED && hostUrl.isBlank()) {
                            validationError = "Enter a server/bridge URL."
                            return@Button
                        }
                        onSave(buildDraft(), password, existingDrive != null)
                        onDismiss()
                    },
                    modifier = Modifier
                        .weight(1f)
                        .testTag("save_drive_button")
                ) {
                    Text(stringResource(R.string.action_save))
                }
            }
        }
    }
}
