package com.example.protocol

import android.content.Context
import java.io.File
import java.security.MessageDigest

/**
 * Strict Byte-Capped LRU Streaming Chunk Cache (2 GB - 10 GB configurable).
 * Supports video/document streaming via HTTP Range chunks and automatically evicts oldest
 * chunks so low-storage Android devices never fill up or crash.
 */
class LruStreamingCache(context: Context) {

    private val chunkRoot = File(context.cacheDir, "lru_chunks").apply { mkdirs() }
    val chunkSizeBytes = 1024 * 1024 // 1 MB chunk size

    private fun chunkFile(driveId: String, remotePath: String, chunkIndex: Long): File {
        val key = MessageDigest.getInstance("SHA-256")
            .digest("$driveId:${PathUtils.normalize(remotePath)}".toByteArray())
            .joinToString("") { "%02x".format(it) }
            .take(16)
        val dir = File(chunkRoot, key).apply { mkdirs() }
        return File(dir, "c_$chunkIndex.bin")
    }

    suspend fun readRangeCached(
        provider: CloudProvider,
        driveId: String,
        remotePath: String,
        offset: Long,
        length: Int,
        maxCacheBytes: Long
    ): ByteArray {
        val chunkIdx = offset / chunkSizeBytes
        val offsetInChunk = (offset % chunkSizeBytes).toInt()
        val file = chunkFile(driveId, remotePath, chunkIdx)

        val chunkData = if (file.exists() && file.length() > offsetInChunk) {
            file.setLastModified(System.currentTimeMillis()) // Touch for LRU
            file.readBytes()
        } else {
            val fetched = provider.readRange(remotePath, chunkIdx * chunkSizeBytes, chunkSizeBytes)
            if (fetched.isNotEmpty()) {
                file.parentFile?.mkdirs()
                file.writeBytes(fetched)
                evictIfOverLimit(maxCacheBytes)
            }
            fetched
        }

        if (offsetInChunk >= chunkData.size) return ByteArray(0)
        val end = (offsetInChunk + length).coerceAtMost(chunkData.size)
        return chunkData.copyOfRange(offsetInChunk, end)
    }

    fun evictIfOverLimit(maxCacheBytes: Long) {
        var total = totalChunkBytes()
        if (total <= maxCacheBytes) return
        val files = chunkRoot.walkTopDown()
            .filter { it.isFile }
            .sortedBy { it.lastModified() }
            .toList()
        for (f in files) {
            if (total <= maxCacheBytes) break
            val len = f.length()
            if (f.delete()) total -= len
        }
    }

    fun totalChunkBytes(): Long {
        if (!chunkRoot.exists()) return 0L
        return chunkRoot.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }

    fun clear() {
        chunkRoot.deleteRecursively()
        chunkRoot.mkdirs()
    }
}
