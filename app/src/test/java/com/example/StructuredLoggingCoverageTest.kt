package com.example

import android.content.Context
import android.net.Uri
import android.system.ErrnoException
import android.system.OsConstants
import androidx.test.core.app.ApplicationProvider
import com.example.diagnostics.AppEventLogger
import com.example.diagnostics.BlackBoxLogger
import com.example.diagnostics.EventCategory
import com.example.protocol.NonSeekableSafStager
import com.example.protocol.SafChunkedUploadSource
import com.example.protocol.SafSourceIdentity
import com.example.protocol.SkipProgressGuard
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileNotFoundException
import java.nio.file.Files

/**
 * Verifies structured, bounded, secret-redacted diagnostic events added across
 * SAF probing/staging, SkipProgressGuard, and AppEventLogger categories.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class StructuredLoggingCoverageTest {

    private lateinit var context: Context
    private lateinit var tempDir: File

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        tempDir = Files.createTempDirectory("struct_log_test_").toFile()
        AppEventLogger.init(context)
        AppEventLogger.clear()
        SkipProgressGuard.resetAllForTests()
    }

    @After
    fun tearDown() {
        SkipProgressGuard.resetAllForTests()
        runCatching { tempDir.deleteRecursively() }
    }

    @Test
    fun appEventLogger_supportsAllNewCategoriesAndRedactsSecrets() {
        val secretMsg = "auth failed ndus=SECRET_NDUS_VALUE bdstoken=SECRET_BDS password=MY_PASS Authorization: Bearer SECRET_JWT_123"
        AppEventLogger.info(EventCategory.SAF_STAGING, "staging event ok")
        AppEventLogger.info(EventCategory.CHECKPOINT, "checkpoint event ok")
        AppEventLogger.info(EventCategory.BACKUP, "backup event ok")
        AppEventLogger.info(EventCategory.NETWORK, secretMsg)
        AppEventLogger.info(EventCategory.UI_ACTION, "POST_NOTIFICATIONS permission result: granted=true")

        val expectedCategories = setOf(
            EventCategory.SAF_STAGING,
            EventCategory.CHECKPOINT,
            EventCategory.BACKUP,
            EventCategory.NETWORK,
            EventCategory.UI_ACTION
        )
        val events = AppEventLogger.events.value.filter { it.category in expectedCategories }
        assertEquals(5, events.size)
        val categories = events.map { it.category }.toSet()
        assertTrue(EventCategory.SAF_STAGING in categories)
        assertTrue(EventCategory.CHECKPOINT in categories)
        assertTrue(EventCategory.BACKUP in categories)
        assertTrue(EventCategory.NETWORK in categories)
        assertTrue(EventCategory.UI_ACTION in categories)

        val networkEvent = events.first { it.category == EventCategory.NETWORK }.message
        assertFalse("ndus must be redacted", networkEvent.contains("SECRET_NDUS_VALUE"))
        assertFalse("bdstoken must be redacted", networkEvent.contains("SECRET_BDS"))
        assertFalse("password must be redacted", networkEvent.contains("MY_PASS"))
        assertFalse("bearer token must be redacted", networkEvent.contains("SECRET_JWT_123"))
    }

    @Test
    fun safProbe_logsDistinctEventsForTransientSecurityAndNonSeekable() {
        val identity = SafSourceIdentity("content://test/doc_log", 8L * 1024L * 1024L, 1000L, "doc_log.bin")

        val transientSrc = SafChunkedUploadSource(
            contentResolver = null,
            uri = Uri.parse(identity.docUri),
            initialIdentity = identity,
            streamOpener = { ByteArrayInputStream(ByteArray(0)) },
            seekableDescriptorOpener = { throw FileNotFoundException("Temporary wake") }
        )
        runCatching { transientSrc.probeRandomAccess() }

        val revokedSrc = SafChunkedUploadSource(
            contentResolver = null,
            uri = Uri.parse(identity.docUri),
            initialIdentity = identity,
            streamOpener = { ByteArrayInputStream(ByteArray(0)) },
            seekableDescriptorOpener = { throw SecurityException("Permission gone") }
        )
        runCatching { revokedSrc.probeRandomAccess() }

        val espipeSrc = SafChunkedUploadSource(
            contentResolver = null,
            uri = Uri.parse(identity.docUri),
            initialIdentity = identity,
            streamOpener = { ByteArrayInputStream(ByteArray(0)) },
            seekableDescriptorOpener = { throw ErrnoException("lseek", OsConstants.ESPIPE) }
        )
        assertFalse(espipeSrc.probeRandomAccess())

        val msgs = BlackBoxLogger.events.value.map { it.message }
        assertTrue("Expected SAF_PROBE_TRANSIENT_ERROR", msgs.any { it.contains("SAF_PROBE_TRANSIENT_ERROR") })
        assertTrue("Expected SAF_PROBE_PERMISSION_REVOKED", msgs.any { it.contains("SAF_PROBE_PERMISSION_REVOKED") })
        assertTrue("Expected SAF_PROBE_NON_SEEKABLE", msgs.any { it.contains("SAF_PROBE_NON_SEEKABLE") })
    }

    @Test
    fun stagingPreflightAndSkipGuard_logDeniedAndNoProgressPauseEvents() {
        val stager = NonSeekableSafStager(
            stagingDir = File(tempDir, "files/saf_upload_stage"),
            availableSpaceProvider = { 10L * 1024L * 1024L } // too small for 64 MiB + 32 MiB reserve
        )
        val identity = SafSourceIdentity("content://test/big_log", 64L * 1024L * 1024L, 1000L, "big_log.bin")
        val src = SafChunkedUploadSource(
            contentResolver = null,
            uri = Uri.parse(identity.docUri),
            initialIdentity = identity,
            streamOpener = { ByteArrayInputStream(ByteArray(0)) },
            seekableDescriptorOpener = { null }
        )
        stager.preflightCheck("tx_log_cap", src, 4 * 1024 * 1024)

        SkipProgressGuard.recordRun("tx_log_skip", offsetReached = 4_000_000L, rereadBytes = 4_000_000L, skipDurationMs = 10_000L, chunkUploaded = false)
        SkipProgressGuard.recordRun("tx_log_skip", offsetReached = 4_100_000L, rereadBytes = 4_100_000L, skipDurationMs = 10_000L, chunkUploaded = false)

        val events = BlackBoxLogger.events.value
        assertTrue("Expected SAF_PREFLIGHT_DENIED", events.any { it.message.contains("SAF_PREFLIGHT_DENIED") })
        assertTrue("Expected NO_PROGRESS_PAUSE state", events.any { it.subsystem == "SKIP_GUARD" && it.state == "NO_PROGRESS_PAUSE" })
    }
}
