package com.example.protocol

import android.content.Context
import com.example.data.CredentialVault
import com.example.data.DriveEntity
import com.example.data.DriveProtocol
import java.io.File
import java.security.MessageDigest

object DriveClientFactory {
    fun create(context: Context, drive: DriveEntity): CloudProvider {
        val password = CredentialVault.decrypt(drive.encryptedPassword)
        return when (drive.protocolEnum) {
            DriveProtocol.LOCAL -> CloudProvider.ClientAdapter(drive, LocalDriveClient(context, drive))
            DriveProtocol.SAF -> CloudProvider.ClientAdapter(drive, SafDriveClient(context, drive))
            DriveProtocol.WEBDAV -> CloudProvider.ClientAdapter(drive, WebDavDriveClient(drive, password))
            DriveProtocol.S3 -> S3CloudProvider(drive, password)
            DriveProtocol.FTP -> CloudProvider.ClientAdapter(drive, FtpDriveClient(drive, password))
            DriveProtocol.HTTP_INDEX -> CloudProvider.ClientAdapter(drive, HttpIndexDriveClient(drive))
            DriveProtocol.TERABOX -> TeraBoxCloudProvider(drive, password)
            DriveProtocol.GOOGLE_DRIVE,
            DriveProtocol.ONEDRIVE,
            DriveProtocol.DROPBOX,
            DriveProtocol.MEGA -> BridgeCloudProvider(drive, password)
            DriveProtocol.POOLED -> PooledCloudProvider(context, drive)
        }
    }
}

class OfflineCacheManager(private val context: Context) {

    val cacheRoot: File = File(context.cacheDir, "drive_cache").apply { mkdirs() }
    val sharedDir: File = File(context.cacheDir, "shared").apply { mkdirs() }

    fun cacheKey(driveId: String, remotePath: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("$driveId:${PathUtils.normalize(remotePath)}".toByteArray())
            .joinToString("") { "%02x".format(it) }
            .take(20)
        return "${driveId}_$digest"
    }

    fun getCacheFile(driveId: String, remotePath: String): File {
        cacheRoot.mkdirs()
        val safeName = PathUtils.nameOf(remotePath).replace(Regex("[^A-Za-z0-9._-]"), "_").take(48)
        val dir = File(cacheRoot, driveId).apply { mkdirs() }
        return File(dir, "${cacheKey(driveId, remotePath)}_$safeName")
    }

    fun totalCacheBytes(): Long {
        if (!cacheRoot.exists()) return 0L
        return cacheRoot.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }

    fun cachedFileCount(): Int {
        if (!cacheRoot.exists()) return 0
        return cacheRoot.walkTopDown().count { it.isFile }
    }

    fun clearDriveCache(driveId: String) {
        File(cacheRoot, driveId).deleteRecursively()
    }

    fun clearAllCache() {
        cacheRoot.deleteRecursively()
        cacheRoot.mkdirs()
        sharedDir.deleteRecursively()
        sharedDir.mkdirs()
    }

    fun pruneToLimit(limitBytes: Long) {
        var current = totalCacheBytes()
        if (current <= limitBytes) return
        val files = cacheRoot.walkTopDown().filter { it.isFile }.sortedBy { it.lastModified() }.toList()
        for (f in files) {
            if (current <= limitBytes) break
            val len = f.length()
            if (f.delete()) current -= len
        }
    }
}
