package com.example.torrent

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.content.FileProvider
import java.io.File

/**
 * Android intent & Play Store bridge for the LibreTorrent app
 * (`org.proninyaroslav.libretorrent`). Safe on Android 11+ (API 30+) with <queries> manifest entry.
 */
object LibreTorrentBridge {
    const val PACKAGE_NAME = "org.proninyaroslav.libretorrent"
    private const val PLAY_STORE_MARKET = "market://details?id=$PACKAGE_NAME"
    private const val PLAY_STORE_WEB = "https://play.google.com/store/apps/details?id=$PACKAGE_NAME"

    fun isInstalled(context: Context): Boolean = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.packageManager.getPackageInfo(PACKAGE_NAME, PackageManager.PackageInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(PACKAGE_NAME, 0)
        }
        true
    }.getOrDefault(false)

    fun openApp(context: Context): Result<Unit> = runCatching {
        val launch = context.packageManager.getLaunchIntentForPackage(PACKAGE_NAME)
            ?: error("LibreTorrent app is not installed on this device")
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(launch)
    }

    fun openPlayStore(context: Context): Result<Unit> = runCatching {
        val marketIntent = Intent(Intent.ACTION_VIEW, Uri.parse(PLAY_STORE_MARKET)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (marketIntent.resolveActivity(context.packageManager) != null) {
            context.startActivity(marketIntent)
        } else {
            val webIntent = Intent(Intent.ACTION_VIEW, Uri.parse(PLAY_STORE_WEB)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(webIntent)
        }
    }

    /**
     * Dispatches a magnet URI, infohash, remote .torrent URL, or local .torrent file directly
     * to LibreTorrent via ACTION_VIEW, falling back to Android's torrent chooser if not installed.
     */
    fun sendMagnetOrUrlToApp(context: Context, input: String, fallbackName: String = ""): Result<String> = runCatching {
        val trimmed = input.trim()
        val resolvedUri = when {
            trimmed.startsWith("magnet:", ignoreCase = true) -> Uri.parse(trimmed)
            TorrentTrackers.isRemoteTorrentUrl(trimmed) -> Uri.parse(trimmed)
            trimmed.startsWith("file://", ignoreCase = true) -> {
                val f = File(Uri.parse(trimmed).path ?: error("Invalid .torrent file path"))
                FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", f)
            }
            trimmed.startsWith("content://", ignoreCase = true) -> Uri.parse(trimmed)
            else -> {
                val hash = TorrentCloudService.extractInfoHash(trimmed)
                if (hash.isNotBlank()) Uri.parse(buildMagnetFromInfoHash(hash, fallbackName))
                else error("Enter a valid magnet link, infohash, or .torrent URL/file")
            }
        }

        val isTorrentFile = resolvedUri.scheme == "content" || resolvedUri.scheme == "file"
        val intent = Intent(Intent.ACTION_VIEW).apply {
            if (isTorrentFile) {
                setDataAndType(resolvedUri, "application/x-bittorrent")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } else {
                data = resolvedUri
            }
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

        if (isInstalled(context)) {
            intent.setPackage(PACKAGE_NAME)
            try {
                context.startActivity(intent)
                return@runCatching "Sent to LibreTorrent"
            } catch (_: Exception) {
                intent.setPackage(null)
            }
        }

        val chooser = Intent.createChooser(intent, "Open torrent with").apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(chooser)
        "Opened torrent chooser (install LibreTorrent for direct launch)"
    }

    fun buildMagnetFromInfoHash(infoHash: String, displayName: String = ""): String {
        val clean = infoHash.trim().lowercase()
        val dn = displayName.trim()
        val base = "magnet:?xt=urn:btih:$clean"
        val withName = if (dn.isNotBlank()) "$base&dn=${Uri.encode(dn)}" else base
        val trackers = TorrentTrackers.FAST_PUBLIC_TRACKERS.take(6).joinToString("") { "&tr=${Uri.encode(it)}" }
        return "$withName$trackers"
    }
}
