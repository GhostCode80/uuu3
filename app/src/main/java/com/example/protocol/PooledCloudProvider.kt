package com.example.protocol

import android.content.Context
import com.example.data.AirMountDatabase
import com.example.data.ConnectionTestResult
import com.example.data.DriveEntity
import com.example.data.DriveProtocol
import com.example.data.RemoteFile
import com.example.data.StorageQuota
import kotlinx.coroutines.runBlocking
import java.io.InputStream
import java.io.OutputStream

/**
 * Multi-Account Storage Pooling Engine:
 * Combines all mounted drives into ONE unified virtual drive (P:), presenting each account
 * as a top-level virtual directory and summing their free/total quota.
 */
class PooledCloudProvider(
    private val context: Context,
    private val poolDrive: DriveEntity
) : CloudProvider {

    override val providerType: DriveProtocol = DriveProtocol.POOLED
    override val displayLabel: String = "Pool (${poolDrive.normalizedLetter})"
    override val supportsWrite: Boolean get() = !poolDrive.readOnly

    private fun memberDrives(): List<DriveEntity> = runBlocking {
        AirMountDatabase.getInstance(context).driveDao().getMountedSync()
            .filter { it.id != poolDrive.id && it.protocolEnum != DriveProtocol.POOLED }
    }

    private fun resolveTarget(virtualPath: String): Pair<DriveEntity, String> {
        val norm = PathUtils.normalize(virtualPath)
        val seg = norm.trimStart('/').substringBefore('/')
        val rest = "/" + norm.trimStart('/').substringAfter('/', "")
        val member = memberDrives().firstOrNull { poolFolderName(it) == seg }
            ?: throw IllegalStateException("Pooled account '$seg' not found or unmounted")
        return member to PathUtils.normalize(rest)
    }

    private fun poolFolderName(d: DriveEntity): String {
        return "${d.driveLetter.uppercase().take(1)}_${d.name.replace(Regex("[^A-Za-z0-9_-]"), "_")}"
    }

    override suspend fun list(path: String): List<RemoteFile> {
        val norm = PathUtils.normalize(path)
        if (norm == "/") {
            return memberDrives().map { d ->
                RemoteFile(
                    name = poolFolderName(d),
                    path = "/${poolFolderName(d)}",
                    isDirectory = true,
                    sizeBytes = 0L,
                    lastModifiedMs = d.lastConnectedMs,
                    mimeType = "vnd.android.document/directory"
                )
            }
        }
        val (member, innerPath) = resolveTarget(norm)
        val prefix = "/${poolFolderName(member)}"
        return DriveClientFactory.create(context, member).list(innerPath).map { f ->
            f.copy(path = PathUtils.join(prefix, f.path))
        }
    }

    override suspend fun readBytes(path: String, maxBytes: Long): ByteArray {
        val (member, innerPath) = resolveTarget(path)
        return DriveClientFactory.create(context, member).readBytes(innerPath, maxBytes)
    }

    override suspend fun writeBytes(path: String, data: ByteArray, mimeType: String) {
        val (member, innerPath) = resolveTarget(path)
        DriveClientFactory.create(context, member).writeBytes(innerPath, data, mimeType)
    }

    override suspend fun downloadToStream(path: String, output: OutputStream, onProgress: (Long, Long) -> Unit): Long {
        val (member, innerPath) = resolveTarget(path)
        return DriveClientFactory.create(context, member).downloadToStream(innerPath, output, onProgress)
    }

    override suspend fun uploadFromStream(path: String, input: InputStream, totalBytes: Long, mimeType: String, onProgress: (Long, Long) -> Unit): Long {
        val (member, innerPath) = resolveTarget(path)
        return DriveClientFactory.create(context, member).uploadFromStream(innerPath, input, totalBytes, mimeType, onProgress)
    }

    override suspend fun createFolder(parentPath: String, folderName: String) {
        val (member, innerPath) = resolveTarget(parentPath)
        DriveClientFactory.create(context, member).createFolder(innerPath, folderName)
    }

    override suspend fun rename(path: String, newName: String) {
        val (member, innerPath) = resolveTarget(path)
        DriveClientFactory.create(context, member).rename(innerPath, newName)
    }

    override suspend fun delete(path: String, isDirectory: Boolean) {
        val (member, innerPath) = resolveTarget(path)
        DriveClientFactory.create(context, member).delete(innerPath, isDirectory)
    }

    override suspend fun getStorageInfo(): StorageQuota? {
        val members = memberDrives().filter { it.totalSpaceBytes > 0L && it.usedSpaceBytes >= 0L }
        if (members.isEmpty()) return null
        return StorageQuota(
            totalBytes = members.sumOf { it.totalSpaceBytes },
            usedBytes = members.sumOf { it.usedSpaceBytes }
        )
    }

    override suspend fun testConnection(): ConnectionTestResult {
        val count = memberDrives().size
        return ConnectionTestResult(
            success = count > 0,
            message = if (count > 0) "Pooling $count mounted drive(s)" else "Mount at least one account to populate pool",
            latencyMs = 1L,
            quota = getStorageInfo()
        )
    }
}
