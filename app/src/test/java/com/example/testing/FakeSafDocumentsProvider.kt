package com.example.testing

import android.content.ContentProvider
import android.content.ContentValues
import android.content.res.AssetFileDescriptor
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Automated custom SAF [ContentProvider] for Robolectric testing across seekable,
 * non-seekable, unreliable-`skip()`, missing-timestamp, revoked-permission, transiently
 * failing, silently mutated (same URI/size), and sparse virtual multi-GB documents.
 */
class FakeSafDocumentsProvider : ContentProvider() {

    enum class Mode {
        SEEKABLE,
        NON_SEEKABLE,
        UNRELIABLE_SKIP,
        NO_LAST_MODIFIED,
        REVOKED_PERMISSION,
        TEMP_UNAVAILABLE,
        MUTABLE_SAME_SIZE,
        SPARSE_VIRTUAL_LARGE
    }

    data class DocSpec(
        val docId: String,
        val displayName: String,
        val mode: Mode,
        val sizeBytes: Long,
        val lastModifiedMs: Long = 1_700_000_000_000L,
        val backingFile: File? = null,
        @Volatile var bytes: ByteArray? = null,
        @Volatile var transientFailuresRemaining: Int = 0,
        @Volatile var revoked: Boolean = false,
        @Volatile var skipReturnCap: Long = 0L,
        val openCount: AtomicInteger = AtomicInteger(0)
    )

    override fun onCreate(): Boolean = true

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor {
        val docId = uri.lastPathSegment ?: error("Missing docId in $uri")
        val spec = docs[docId] ?: throw FileNotFoundException("No mock SAF doc: $docId")
        if (spec.mode == Mode.REVOKED_PERMISSION || spec.revoked) {
            throw SecurityException("Mock SAF permission revoked for $docId")
        }
        val cols = projection ?: arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED
        )
        val cursor = MatrixCursor(cols)
        val row: Array<Any?> = cols.map<String, Any?> { col ->
            when (col) {
                DocumentsContract.Document.COLUMN_DOCUMENT_ID -> spec.docId
                DocumentsContract.Document.COLUMN_DISPLAY_NAME -> spec.displayName
                DocumentsContract.Document.COLUMN_MIME_TYPE -> "application/octet-stream"
                DocumentsContract.Document.COLUMN_SIZE -> spec.sizeBytes
                DocumentsContract.Document.COLUMN_LAST_MODIFIED ->
                    if (spec.mode == Mode.NO_LAST_MODIFIED) null else spec.lastModifiedMs
                else -> null
            }
        }.toTypedArray()
        cursor.addRow(row)
        return cursor
    }

    override fun openAssetFile(uri: Uri, mode: String): AssetFileDescriptor {
        val docId = uri.lastPathSegment ?: throw FileNotFoundException("Missing docId")
        val spec = docs[docId] ?: throw FileNotFoundException("No mock SAF doc: $docId")
        spec.openCount.incrementAndGet()
        if (spec.mode == Mode.REVOKED_PERMISSION || spec.revoked) {
            throw SecurityException("Mock SAF permission revoked for $docId")
        }
        if (spec.transientFailuresRemaining > 0) {
            spec.transientFailuresRemaining--
            throw FileNotFoundException("Mock SAF temporarily unavailable for $docId")
        }
        return when (spec.mode) {
            Mode.SEEKABLE, Mode.MUTABLE_SAME_SIZE -> {
                val f = spec.backingFile ?: throw FileNotFoundException("No backing file for $docId")
                val pfd = ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY)
                AssetFileDescriptor(pfd, 0L, spec.sizeBytes)
            }
            else -> throw UnsupportedOperationException("Non-seekable mock SAF provider for $docId (${spec.mode})")
        }
    }

    override fun getType(uri: Uri): String = "application/octet-stream"
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0

    companion object {
        const val AUTHORITY = "com.example.testing.fake_saf"
        val docs = ConcurrentHashMap<String, DocSpec>()

        fun uriFor(docId: String): Uri =
            Uri.parse("content://$AUTHORITY/document/$docId")

        fun register(spec: DocSpec): Uri {
            docs[spec.docId] = spec
            return uriFor(spec.docId)
        }

        fun clearAll() {
            docs.clear()
        }

        /**
         * Opens a raw [InputStream] honoring the spec's exact non-seekable / unreliable-skip /
         * transient failure / revoked permission / sparse virtual generator behavior.
         */
        fun openStreamFor(spec: DocSpec): InputStream {
            spec.openCount.incrementAndGet()
            if (spec.mode == Mode.REVOKED_PERMISSION || spec.revoked) {
                throw SecurityException("Mock SAF permission revoked for ${spec.docId}")
            }
            if (spec.transientFailuresRemaining > 0) {
                spec.transientFailuresRemaining--
                throw IOException("Mock SAF temporarily unavailable for ${spec.docId}")
            }
            return when (spec.mode) {
                Mode.SPARSE_VIRTUAL_LARGE -> SparseDeterministicInputStream(spec.sizeBytes)
                Mode.UNRELIABLE_SKIP -> {
                    val base = spec.bytes?.let { ByteArrayInputStream(it) }
                        ?: spec.backingFile?.let { FileInputStream(it) }
                        ?: throw IOException("No data for ${spec.docId}")
                    object : InputStream() {
                        override fun read(): Int = base.read()
                        override fun read(b: ByteArray, off: Int, len: Int): Int = base.read(b, off, len)
                        override fun skip(n: Long): Long = if (spec.skipReturnCap <= 0L) 0L else minOf(n, spec.skipReturnCap)
                        override fun close() = base.close()
                    }
                }
                else -> {
                    spec.bytes?.let { ByteArrayInputStream(it) }
                        ?: spec.backingFile?.let { FileInputStream(it) }
                        ?: throw IOException("No data for ${spec.docId}")
                }
            }
        }
    }

    /**
     * Generates deterministic bytes on-the-fly with O(1) memory footprint to test
     * multi-GB SAF metadata without allocating gigabytes of heap or disk.
     */
    class SparseDeterministicInputStream(private val totalBytes: Long) : InputStream() {
        private var position: Long = 0L

        override fun read(): Int {
            if (position >= totalBytes) return -1
            val b = ((position * 31L + 17L) and 0xFFL).toInt()
            position++
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (position >= totalBytes) return -1
            val toRead = minOf(len.toLong(), totalBytes - position).toInt()
            for (i in 0 until toRead) {
                val p = position + i
                b[off + i] = ((p * 31L + 17L) and 0xFFL).toByte()
            }
            position += toRead
            return toRead
        }

        override fun skip(n: Long): Long = 0L
    }
}
