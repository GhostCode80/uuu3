package com.example

import com.example.data.DriveEntity
import com.example.data.DriveProtocol
import com.example.protocol.TeraBoxCloudProvider
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files

class ReliabilityPatchTest {
    private lateinit var tempDir: File

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("tb_reliability_test_").toFile()
        TeraBoxCloudProvider.tempCacheDir = tempDir
    }

    @After
    fun tearDown() {
        TeraBoxCloudProvider.tempCacheDir = null
        tempDir.deleteRecursively()
    }

    @Test
    fun cleanupStaleTempFiles_deletesOnlyOldTeraBoxTempFiles() {
        val oldMs = System.currentTimeMillis() - (10 * 60 * 1000L)
        val staleTemp = File(tempDir, "tb_up_stale.tmp").apply {
            writeText("old")
            setLastModified(oldMs)
        }
        val freshTemp = File(tempDir, "tb_up_fresh.tmp").apply {
            writeText("new")
            setLastModified(System.currentTimeMillis())
        }
        val unrelated = File(tempDir, "keep_me.dat").apply {
            writeText("data")
            setLastModified(oldMs)
        }

        TeraBoxCloudProvider.cleanupStaleTempFiles()

        assertFalse("Stale tb_up_*.tmp should be removed", staleTemp.exists())
        assertTrue("Fresh tb_up_*.tmp should be preserved", freshTemp.exists())
        assertTrue("Unrelated file should be preserved", unrelated.exists())
    }

    @Test
    fun uploadFromStream_rejectsOversizeBeforeCreatingTempFile() = runBlocking {
        val drive = DriveEntity(
            id = "tbox_test",
            name = "TeraBox Test",
            driveLetter = "T",
            protocol = DriveProtocol.TERABOX.name
        )
        val provider = TeraBoxCloudProvider(drive, "")

        var thrown: Throwable? = null
        try {
            provider.uploadFromStream(
                path = "/Torrents/too_big.mkv",
                input = ByteArrayInputStream(ByteArray(0)),
                totalBytes = TeraBoxCloudProvider.MAX_SINGLE_FILE_BYTES + 1L,
                mimeType = "video/x-matroska"
            )
        } catch (t: Throwable) {
            thrown = t
        }

        assertTrue("Expected oversize error", thrown?.message?.contains("3.95 GB") == true)
        assertEquals("No temp file should be created for oversize input", 0, tempDir.listFiles()?.size ?: 0)
    }

    @Test
    fun uploadFromStream_cleansTempFileOnFailure() = runBlocking {
        val drive = DriveEntity(
            id = "tbox_test",
            name = "TeraBox Test",
            driveLetter = "T",
            protocol = DriveProtocol.TERABOX.name
        )
        val provider = TeraBoxCloudProvider(drive, "")

        var thrown: Throwable? = null
        try {
            provider.uploadFromStream(
                path = "/Torrents/sample.txt",
                input = ByteArrayInputStream("hello".toByteArray()),
                totalBytes = 5L,
                mimeType = "text/plain"
            )
        } catch (t: Throwable) {
            thrown = t
        }

        assertTrue("Expected login failure without credentials", thrown != null)
        assertEquals("Temp file must be deleted in finally block", 0, tempDir.listFiles()?.size ?: 0)
    }
}
