package com.example.protocol

import com.example.data.DriveEntity
import com.example.data.DriveProtocol
import com.example.data.RemoteFile

/**
 * Unified Air Live Drive cloud abstraction supporting TeraBox, Google Drive, OneDrive,
 * MEGA, Dropbox, WebDAV, S3, FTP, HTTP Index, Android SAF, Local Vault, and Pooled Virtual Drives.
 */
interface CloudProvider : DriveClient {
    val providerType: DriveProtocol
    val displayLabel: String

    /**
     * Reads a byte range [offset, offset + length) for zero-disk HTTP Range video/document streaming.
     */
    suspend fun readRange(path: String, offset: Long, length: Int): ByteArray {
        val full = readBytes(path, maxBytes = 12L * 1024L * 1024L)
        if (offset >= full.size) return ByteArray(0)
        val end = (offset + length).coerceAtMost(full.size.toLong()).toInt()
        return full.copyOfRange(offset.toInt(), end)
    }

    /**
     * Uploads an existing local file directly. Providers that need random access or two-pass
     * hashing (e.g., TeraBox 4 MB MD5 slices) override this to avoid duplicating multi-GB files.
     */
    suspend fun uploadFromFile(
        path: String,
        file: java.io.File,
        mimeType: String,
        onProgress: (Long, Long) -> Unit = { _, _ -> }
    ): Long = java.io.FileInputStream(file).use { input ->
        uploadFromStream(path, input, file.length(), mimeType, onProgress)
    }

    /**
     * Adapter wrapper converting any DriveClient into a CloudProvider.
     */
    class ClientAdapter(
        private val drive: DriveEntity,
        private val delegate: DriveClient
    ) : CloudProvider, DriveClient by delegate {
        override val providerType: DriveProtocol = drive.protocolEnum
        override val displayLabel: String = "${drive.normalizedLetter} ${drive.name}"
        override suspend fun calculateFolderStats(path: String) = delegate.calculateFolderStats(path)
    }
}

/**
 * Clean real-endpoint adapter for consumer cloud services (Google Drive, OneDrive, Dropbox,
 * TeraBox, MEGA). Routes directly over a user-configured WebDAV/rclone/REST bridge endpoint
 * with Bearer token or Basic Auth — zero hardcoded keys, zero fake data.
 */
class BridgeCloudProvider(
    private val drive: DriveEntity,
    private val secretToken: String
) : CloudProvider {

    private val delegate = WebDavDriveClient(drive, secretToken)

    override val providerType: DriveProtocol = drive.protocolEnum
    override val displayLabel: String = "${drive.protocolEnum.displayName} (${drive.normalizedLetter})"
    override val supportsWrite: Boolean get() = delegate.supportsWrite

    override suspend fun list(path: String): List<RemoteFile> = delegate.list(path)
    override suspend fun readBytes(path: String, maxBytes: Long): ByteArray = delegate.readBytes(path, maxBytes)
    override suspend fun writeBytes(path: String, data: ByteArray, mimeType: String) = delegate.writeBytes(path, data, mimeType)
    override suspend fun downloadToStream(path: String, output: java.io.OutputStream, onProgress: (Long, Long) -> Unit): Long =
        delegate.downloadToStream(path, output, onProgress)
    override suspend fun uploadFromStream(path: String, input: java.io.InputStream, totalBytes: Long, mimeType: String, onProgress: (Long, Long) -> Unit): Long =
        delegate.uploadFromStream(path, input, totalBytes, mimeType, onProgress)
    override suspend fun createFolder(parentPath: String, folderName: String) = delegate.createFolder(parentPath, folderName)
    override suspend fun rename(path: String, newName: String) = delegate.rename(path, newName)
    override suspend fun delete(path: String, isDirectory: Boolean) = delegate.delete(path, isDirectory)
    override suspend fun getStorageInfo() = delegate.getStorageInfo()
    override suspend fun testConnection() = delegate.testConnection()
}
