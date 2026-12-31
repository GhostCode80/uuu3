package com.example.ui.components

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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AudioFile
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.Code
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.FolderZip
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material.icons.filled.PictureAsPdf
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material.icons.filled.VideoFile
import androidx.compose.material.icons.rounded.InsertDriveFile
import androidx.compose.material.icons.rounded.SyncAlt
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.data.DriveProtocol
import com.example.data.RemoteFile
import com.example.ui.theme.DriveAccents
import com.example.ui.theme.JetBrainsMono
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.log10
import kotlin.math.pow

fun formatBytes(bytes: Long): String {
    if (bytes < 0L) return "—"
    if (bytes < 1024L) return "$bytes B"
    val units = arrayOf("B", "KB", "MB", "GB", "TB")
    val exp = (log10(bytes.toDouble()) / log10(1024.0)).toInt().coerceIn(1, units.lastIndex)
    val value = bytes / 1024.0.pow(exp.toDouble())
    return String.format(Locale.US, if (value >= 100) "%.0f %s" else "%.1f %s", value, units[exp])
}

fun formatSpeed(bytesPerSec: Long): String {
    if (bytesPerSec <= 0L) return ""
    return "${formatBytes(bytesPerSec)}/s"
}

fun formatRelativeDate(timestampMs: Long): String {
    if (timestampMs <= 0L) return "—"
    val sdf = SimpleDateFormat("MMM d, HH:mm", Locale.US)
    return sdf.format(Date(timestampMs))
}

fun protocolIcon(protocol: DriveProtocol): ImageVector = when (protocol) {
    DriveProtocol.LOCAL -> Icons.Filled.Storage
    DriveProtocol.SAF -> Icons.Filled.PhoneAndroid
    DriveProtocol.WEBDAV -> Icons.Filled.Cloud
    DriveProtocol.S3 -> Icons.Filled.Storage
    DriveProtocol.FTP -> Icons.Rounded.SyncAlt
    DriveProtocol.HTTP_INDEX -> Icons.Filled.Language
    DriveProtocol.GOOGLE_DRIVE,
    DriveProtocol.ONEDRIVE,
    DriveProtocol.DROPBOX,
    DriveProtocol.TERABOX,
    DriveProtocol.MEGA -> Icons.Filled.Cloud
    DriveProtocol.POOLED -> Icons.Filled.Folder
}

fun fileIconAndTint(file: RemoteFile): Pair<ImageVector, Color> {
    if (file.isDirectory) return Icons.Filled.Folder to Color(0xFFD97706)
    return when (file.extension) {
        "jpg", "jpeg", "png", "webp", "gif", "bmp" -> Icons.Filled.Image to Color(0xFF0284C7)
        "mp4", "mkv", "mov", "webm", "avi" -> Icons.Filled.VideoFile to Color(0xFF7C3AED)
        "mp3", "wav", "flac", "m4a", "ogg" -> Icons.Filled.AudioFile to Color(0xFF00897B)
        "pdf" -> Icons.Filled.PictureAsPdf to Color(0xFFDC2626)
        "zip", "rar", "7z", "tar", "gz" -> Icons.Filled.FolderZip to Color(0xFFB45309)
        "kt", "java", "py", "js", "ts", "json", "xml", "html", "css", "yml", "yaml", "sh", "sql" ->
            Icons.Filled.Code to Color(0xFF4F46E5)
        "md", "txt", "log", "csv", "tsv", "ini", "conf" -> Icons.Filled.Description to Color(0xFF0B63F6)
        else -> Icons.Rounded.InsertDriveFile to Color(0xFF64748B)
    }
}

fun driveAccentColor(accentIndex: Int): Color {
    return DriveAccents[accentIndex.mod(DriveAccents.size)]
}

@Composable
fun DriveLetterBadge(
    letter: String,
    accentIndex: Int,
    isMounted: Boolean,
    size: Dp = 48.dp
) {
    val accent = if (isMounted) driveAccentColor(accentIndex) else MaterialTheme.colorScheme.outline
    val bgBrush = Brush.linearGradient(
        colors = listOf(accent, accent.copy(alpha = 0.78f))
    )
    Box(
        modifier = Modifier
            .size(size)
            .clip(RoundedCornerShape(14.dp))
            .background(bgBrush),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = letter.trim().uppercase().take(1).ifEmpty { "D" } + ":",
            color = Color.White,
            fontFamily = JetBrainsMono,
            fontWeight = FontWeight.Bold,
            fontSize = if (size >= 48.dp) 18.sp else 13.sp
        )
        Box(
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(4.dp)
                .size(8.dp)
                .clip(CircleShape)
                .background(if (isMounted) Color(0xFF4ADE80) else Color(0xFFCBD5E1))
                .border(1.2.dp, Color.White, CircleShape)
        )
    }
}

@Composable
fun PillBadge(
    text: String,
    containerColor: Color,
    contentColor: Color,
    mono: Boolean = true
) {
    Surface(
        color = containerColor,
        contentColor = contentColor,
        shape = RoundedCornerShape(6.dp)
    ) {
        Text(
            text = text,
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
            style = if (mono) MaterialTheme.typography.labelSmall else MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1
        )
    }
}

@Composable
fun StorageUsageBar(
    usedBytes: Long,
    totalBytes: Long,
    accentColor: Color,
    modifier: Modifier = Modifier
) {
    val hasQuota = totalBytes > 0L && usedBytes >= 0L
    val fraction = if (hasQuota) (usedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else 0f
    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = if (hasQuota) "${formatBytes(usedBytes)} used" else "Quota reported on connect",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (hasQuota) {
                val freeBytes = (totalBytes - usedBytes).coerceAtLeast(0L)
                Text(
                    text = "${formatBytes(freeBytes)} free",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
        }
        Spacer(Modifier.height(6.dp))
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(6.dp)
                .clip(RoundedCornerShape(99.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant)
        ) {
            if (hasQuota) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(fraction.coerceAtLeast(0.02f))
                        .height(6.dp)
                        .clip(RoundedCornerShape(99.dp))
                        .background(if (fraction > 0.9f) MaterialTheme.colorScheme.error else accentColor)
                )
            }
        }
    }
}

@Composable
fun EmptyStateView(
    icon: ImageVector,
    title: String,
    subtitle: String,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 32.dp, vertical = 48.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Surface(
            shape = CircleShape,
            color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f),
            modifier = Modifier.size(72.dp)
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(34.dp)
                )
            }
        }
        Spacer(Modifier.height(16.dp))
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
            textAlign = TextAlign.Center
        )
        Spacer(Modifier.height(6.dp))
        Text(
            text = subtitle,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center
        )
        if (actionLabel != null && onAction != null) {
            Spacer(Modifier.height(18.dp))
            Button(onClick = onAction) {
                Text(actionLabel)
            }
        }
    }
}

@Composable
fun SectionHeader(
    title: String,
    trailing: String? = null,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
        if (trailing != null) {
            Spacer(Modifier.width(8.dp))
            Text(
                text = trailing,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.primary,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}
