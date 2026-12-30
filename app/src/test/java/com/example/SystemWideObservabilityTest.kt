package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.data.AppPreferences
import com.example.diagnostics.BlackBoxCategory
import com.example.diagnostics.BlackBoxEvent
import com.example.diagnostics.BlackBoxLevel
import com.example.diagnostics.BlackBoxLogger
import com.example.diagnostics.DiagnosticBundleExporter
import com.example.diagnostics.DiagnosticCorrelation
import com.example.diagnostics.DiagnosticEventNames
import com.example.diagnostics.DiagnosticOutcome
import com.example.diagnostics.DiagnosticRedactor
import com.example.diagnostics.DiagnosticSchema
import com.example.diagnostics.DiagnosticSeverity
import com.example.diagnostics.DiagnosticsAnalyzer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipFile

/**
 * Comprehensive verification of the v2 system-wide structured event logging, privacy redaction,
 * crash/rotation reliability, sampling, separated byte metrics, and offline diagnostic bundle export.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SystemWideObservabilityTest {

    private lateinit var context: Context
    private lateinit var tempDir: File

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        tempDir = Files.createTempDirectory("obs_test_").toFile()
        DiagnosticCorrelation.resetSaltForTests("0123456789abcdef0123456789abcdef")
        DiagnosticCorrelation.resetSequenceForTests()
        BlackBoxLogger.resetDataFlowForTest()
        BlackBoxLogger.clearAllLogs(context)
        BlackBoxLogger.applyConfig(
            enabled = true,
            detailLevel = DiagnosticSeverity.DEBUG,
            retentionMb = DiagnosticSchema.DEFAULT_RETENTION_MB
        )
    }

    @After
    fun tearDown() {
        BlackBoxLogger.forceDiskFullSimulationForTests = false
        BlackBoxLogger.debugSampleEveryN = 1
        BlackBoxLogger.setRetentionLimitMb(DiagnosticSchema.DEFAULT_RETENTION_MB)
        runCatching { tempDir.deleteRecursively() }
    }

    @Test
    fun structuredEvents_correlateAcrossSubsystemsWithSaltedHashesAndMonotonicSeq() {
        val corrId = DiagnosticCorrelation.newCorrelationId("up")
        val rawTransferId = "tx_secret_movie_4k_2026"
        val rawTorrentHash = "abcdef0123456789abcdef0123456789abcdef01"

        BlackBoxLogger.logStructured(
            eventName = DiagnosticEventNames.TORRENT_ADDED,
            severity = DiagnosticSeverity.INFO,
            category = BlackBoxCategory.TORRENT_STATE,
            component = "TORRENT_ENGINE",
            message = "Torrent queued",
            correlationId = corrId,
            torrentIdRaw = rawTorrentHash
        )
        BlackBoxLogger.logStructured(
            eventName = DiagnosticEventNames.UPLOAD_QUEUED,
            severity = DiagnosticSeverity.INFO,
            category = BlackBoxCategory.FILE_OP,
            component = "UPLOAD_SCHEDULER",
            message = "Upload enqueued",
            correlationId = corrId,
            transferIdRaw = rawTransferId
        )
        BlackBoxLogger.logStructured(
            eventName = DiagnosticEventNames.TERABOX_SESSION_CREATED,
            severity = DiagnosticSeverity.INFO,
            category = BlackBoxCategory.CLOUD_API,
            component = "TERABOX_UPLOAD",
            message = "Session created",
            correlationId = corrId,
            transferIdRaw = rawTransferId
        )

        val events = BlackBoxLogger.events.value.filter { it.correlationId == corrId }.reversed()
        assertEquals(3, events.size)
        assertTrue(events[0].sequenceNumber < events[1].sequenceNumber)
        assertTrue(events[1].sequenceNumber < events[2].sequenceNumber)
        assertEquals(events[1].transferIdHash, events[2].transferIdHash)
        assertTrue(events[0].torrentIdHash.startsWith("tor_"))
        assertTrue(events[1].transferIdHash.startsWith("tr_"))
        // Raw IDs must never appear in serialized JSONL
        val jsonLine = events[1].toJsonLine()
        assertFalse(jsonLine.contains(rawTransferId))
        assertFalse(events[0].toJsonLine().contains(rawTorrentHash))
        assertEquals(DiagnosticSchema.EVENT_SCHEMA_VERSION, JSONObject(jsonLine).getInt("schema_v"))
    }

    @Test
    fun stateTransitions_suppressNoOpTransitionsAndRecordRealChanges() {
        val loggedSame = BlackBoxLogger.recordStateTransition(
            eventName = DiagnosticEventNames.TORRENT_STATE_CHANGED,
            category = BlackBoxCategory.TORRENT_STATE,
            component = "TORRENT_ENGINE",
            previousState = "DOWNLOADING",
            newState = "DOWNLOADING",
            reasonCode = "tick"
        )
        assertFalse("Identical state transition must be suppressed", loggedSame)

        val loggedDiff = BlackBoxLogger.recordStateTransition(
            eventName = DiagnosticEventNames.TORRENT_STATE_CHANGED,
            category = BlackBoxCategory.TORRENT_STATE,
            component = "TORRENT_ENGINE",
            previousState = "QUEUED",
            newState = "UPLOADING",
            reasonCode = "slot_granted",
            correlationId = "up_state1"
        )
        assertTrue(loggedDiff)
        val ev = BlackBoxLogger.events.value.first()
        assertEquals("QUEUED", ev.previousState)
        assertEquals("UPLOADING", ev.newState)
        assertEquals("slot_granted", ev.reasonCode)
    }

    @Test
    fun cancellationException_isNeverClassifiedAsError() {
        assertEquals(
            DiagnosticSeverity.INFO,
            DiagnosticCorrelation.severityForThrowable(CancellationException("budget reached"))
        )
        assertEquals(
            DiagnosticSeverity.ERROR,
            DiagnosticCorrelation.severityForThrowable(IllegalStateException("boom"))
        )
    }

    @Test
    fun privacyRedactor_stripsAllSensitiveFieldsPathsUrisIpsAndHashes() {
        val samples = listOf(
            "Cookie: ndus=SUPER_NDUS_VAL; BDUSS=SUPER_BDUSS_VAL; stoken=SUPER_STOKEN",
            "Authorization: Bearer SECRET_BEARER_TOKEN_XYZ",
            "POST https://www.terabox.com/api/create?uploadid=UP999&jsToken=JS888&bdstoken=BD777&sign=SIG666",
            "ftp://alice:MyFtpPass99@files.example.com/dir",
            "magnet:?xt=urn:btih:0123456789abcdef0123456789abcdef01234567&tr=https://tracker.private/passkey=PK123",
            "content://com.android.externalstorage.documents/document/primary%3AMovies%2Fprivate.mp4",
            "/data/user/0/com.aistudio.galiiairdriw.kqxmvz/files/mounts/local/secret.mkv",
            "/storage/emulated/0/Download/private_video.mp4",
            "peer=185.220.101.42:6881 ipv6=[2001:db8::1]:51413",
            "backup_password=MyBackupSecret!42",
            "source_sha256=aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        )
        val redacted = samples.map { DiagnosticRedactor.redact(it) }
        val forbidden = listOf(
            "SUPER_NDUS_VAL", "SUPER_BDUSS_VAL", "SUPER_STOKEN", "SECRET_BEARER_TOKEN_XYZ",
            "UP999", "JS888", "BD777", "SIG666", "MyFtpPass99", "PK123",
            "private.mp4", "secret.mkv", "private_video.mp4",
            "185.220.101.42", "2001:db8::1", "MyBackupSecret!42",
            "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        )
        val combined = redacted.joinToString("\n")
        for (secret in forbidden) {
            assertFalse("Secret leaked after redaction: $secret\nOutput:\n$combined", combined.contains(secret))
        }

        val cleanMeta = DiagnosticRedactor.sanitizeMetadata(
            mapOf(
                "password" to "hunter2",
                "ndus" to "ndus_val",
                "file_path" to "/storage/emulated/0/secret.mp4",
                "document_uri" to "content://secret/doc",
                "peer_ip" to "10.20.30.40",
                "sha256" to "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
                "safe_count" to 42,
                "bad key with spaces" to "ignored"
            )
        )
        assertEquals("[REDACTED]", cleanMeta.getString("password"))
        assertEquals("[REDACTED]", cleanMeta.getString("ndus"))
        assertEquals("[REDACTED]", cleanMeta.getString("file_path"))
        assertEquals("[REDACTED]", cleanMeta.getString("document_uri"))
        assertEquals("[REDACTED]", cleanMeta.getString("peer_ip"))
        assertEquals("[REDACTED]", cleanMeta.getString("sha256"))
        assertEquals(42, cleanMeta.getInt("safe_count"))
        assertFalse(cleanMeta.has("bad key with spaces"))

        val sanitizedErr = DiagnosticRedactor.sanitizeThrowableMessage(
            IllegalStateException("Failed reading /storage/emulated/0/Movies/x.mp4?token=TOPSECRET")
        )
        assertFalse(sanitizedErr.contains("TOPSECRET"))
        assertFalse(sanitizedErr.contains("Movies/x.mp4"))
    }

    @Test
    fun jsonlRecovery_skipsTruncatedFinalRecordAndPreservesValidEvents() {
        val logFile = File(tempDir, "uk_uploader_session_test.jsonl")
        val ev1 = BlackBoxEvent(1L, 1000L, BlackBoxLevel.INFO, BlackBoxCategory.SYSTEM, "Valid first")
        val ev2 = BlackBoxEvent(2L, 2000L, BlackBoxLevel.ERROR, BlackBoxCategory.CLOUD_API, "Valid second")
        logFile.writeText(ev1.toJsonLine() + "\n" + ev2.toJsonLine() + "\n{\"id\":3,\"ts\":3000,\"msg\":\"trunc")

        val (parsed, corrupted) = BlackBoxLogger.loadEventsFromJsonlFile(logFile)
        assertEquals(2, parsed.size)
        assertEquals(1, corrupted)
        assertEquals("Valid first", parsed[0].message)
        assertEquals("Valid second", parsed[1].message)
    }

    @Test
    fun rotationCap_deletesOldestSegmentsWhenOverConfiguredLimit() {
        val rotDir = File(tempDir, "rot_logs").apply { mkdirs() }
        val f1 = File(rotDir, "uk_uploader_session_20260101.jsonl").apply {
            writeBytes(ByteArray(6000) { 'a'.code.toByte() })
            setLastModified(1000L)
        }
        val f2 = File(rotDir, "uk_uploader_session_20260102.jsonl").apply {
            writeBytes(ByteArray(6000) { 'b'.code.toByte() })
            setLastModified(2000L)
        }
        val f3 = File(rotDir, "uk_uploader_session_20260103.jsonl").apply {
            writeBytes(ByteArray(6000) { 'c'.code.toByte() })
            setLastModified(3000L)
        }

        BlackBoxLogger.enforceRotationCap(rotDir, capBytesOverride = 12_500L)
        assertFalse("Oldest log segment should be deleted", f1.exists())
        assertTrue(f2.exists())
        assertTrue(f3.exists())
    }

    @Test
    fun diskFullSimulation_recordsDroppedEventsWithoutThrowing() {
        BlackBoxLogger.forceDiskFullSimulationForTests = true
        BlackBoxLogger.logStructured(
            eventName = DiagnosticEventNames.APP_STORAGE_CHECK,
            severity = DiagnosticSeverity.INFO,
            category = BlackBoxCategory.SYSTEM,
            component = "TEST",
            message = "Disk full info event"
        )
        BlackBoxLogger.flushNowForTests(context)
        val stats = BlackBoxLogger.statsSnapshot(context)
        assertTrue("Dropped events counter must increment under disk-full failure", stats.droppedEvents >= 1L)
    }

    @Test
    fun debugSamplingAndCriticalPreservation_workWhenLoggingDisabledOrLowered() {
        BlackBoxLogger.debugSampleEveryN = 4
        repeat(8) { i ->
            BlackBoxLogger.logStructured(
                eventName = DiagnosticEventNames.PERF_SNAPSHOT,
                severity = DiagnosticSeverity.DEBUG,
                category = BlackBoxCategory.SYSTEM,
                component = "SAMPLER",
                message = "sample_$i"
            )
        }
        val debugStats = BlackBoxLogger.statsSnapshot(context)
        assertEquals(6L, debugStats.droppedDebugEvents)
        assertEquals(2L, debugStats.totalRecorded)

        // Disable logging — CRITICAL must still be retained
        BlackBoxLogger.applyConfig(enabled = false, detailLevel = DiagnosticSeverity.ERROR, retentionMb = 15)
        BlackBoxLogger.logStructured(
            eventName = DiagnosticEventNames.CLOUD_UPLOAD_COMPLETED,
            severity = DiagnosticSeverity.INFO,
            category = BlackBoxCategory.CLOUD_API,
            component = "TEST",
            message = "Should be suppressed when disabled"
        )
        BlackBoxLogger.logStructured(
            eventName = DiagnosticEventNames.APP_UNCAUGHT_EXCEPTION,
            severity = DiagnosticSeverity.CRITICAL,
            category = BlackBoxCategory.CRASH,
            component = "TEST",
            message = "Critical fault must survive disabled flag"
        )
        val afterCrit = BlackBoxLogger.events.value
        assertTrue(afterCrit.any { it.eventName == DiagnosticEventNames.APP_UNCAUGHT_EXCEPTION })
        assertFalse(afterCrit.any { it.eventName == DiagnosticEventNames.CLOUD_UPLOAD_COMPLETED })
    }

    @Test
    fun separatedTransferMetrics_keepAllByteCountersIndependent() {
        BlackBoxLogger.recordSeparatedBytes(
            sourceRead = 1000L,
            stagingWritten = 2000L,
            networkTransmitted = 3000L,
            remoteAcked = 4000L,
            remoteReused = 5000L,
            duplicateRetransmitted = 6000L,
            sandboxDeleted = 7000L,
            sourceReread = 8000L
        )
        val m = BlackBoxLogger.separatedMetrics.value
        assertEquals(1000L, m.sourceBytesRead)
        assertEquals(2000L, m.stagingBytesWritten)
        assertEquals(3000L, m.networkBytesTransmitted)
        assertEquals(4000L, m.remoteBytesAcked)
        assertEquals(5000L, m.remoteBytesReused)
        assertEquals(6000L, m.duplicateBytesRetransmitted)
        assertEquals(7000L, m.sandboxBytesDeleted)
        assertEquals(8000L, m.sourceRereadBytes)
    }

    @Test
    fun diagnosticBundleExport_producesVerifiedChecksummedZipWithNoSecrets() = runBlocking {
        BlackBoxLogger.logStructured(
            eventName = DiagnosticEventNames.TERABOX_CHUNK_UPLOAD_FAILED,
            severity = DiagnosticSeverity.WARN,
            category = BlackBoxCategory.CLOUD_API,
            component = "TERABOX_UPLOAD",
            message = "Upload retry ndus=BUNDLE_SECRET_NDUS password=BUNDLE_SECRET_PASS https://x.test/a?uploadid=BUNDLE_UID"
        )
        BlackBoxLogger.flushNowForTests(context)

        val zipFile = File(tempDir, "diagnostics_export.zip")
        val prefs = AppPreferences(
            diagLoggingEnabled = true,
            diagDetailLevel = "INFO",
            diagMaxStorageMb = 15,
            autoBackupDestinationUri = "content://secret/backup_folder"
        )
        val result = DiagnosticBundleExporter.exportToFile(context, prefs, zipFile)
        assertTrue(result.isSuccess)
        val bundle = result.getOrThrow()
        assertTrue(bundle.sizeBytes > 0L)
        assertEquals(zipFile.length(), bundle.sizeBytes)
        assertTrue(bundle.entryCount >= 6)
        assertEquals(64, bundle.manifestSha256.length)

        ZipFile(zipFile).use { zf ->
            val manifestText = zf.getInputStream(zf.getEntry("manifest.json")).bufferedReader().readText()
            val manifest = JSONObject(manifestText)
            assertEquals(DiagnosticSchema.EVENT_SCHEMA_VERSION, manifest.getInt("event_schema_version"))
            assertEquals(DiagnosticSchema.BUNDLE_SCHEMA_VERSION, manifest.getInt("bundle_schema_version"))
            assertTrue(manifest.getBoolean("privacy_redacted"))

            val shaIndex = JSONObject(zf.getInputStream(zf.getEntry("integrity/sha256.json")).bufferedReader().readText())
            for (key in shaIndex.keys()) {
                if (key == "integrity/sha256.json") continue
                val entryBytes = zf.getInputStream(zf.getEntry(key)).readBytes()
                assertEquals("SHA-256 mismatch for $key", shaIndex.getString(key), DiagnosticBundleExporter.sha256Hex(entryBytes))
            }

            // Scan every entry in the ZIP for leaked secrets or raw URIs
            val forbidden = listOf("BUNDLE_SECRET_NDUS", "BUNDLE_SECRET_PASS", "BUNDLE_UID", "content://secret/backup_folder")
            val entries = zf.entries()
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                val text = zf.getInputStream(entry).bufferedReader().readText()
                for (secret in forbidden) {
                    assertFalse("Secret $secret leaked inside zip entry ${entry.name}", text.contains(secret))
                }
            }
        }
    }

    @Test
    fun diagnosticAnalyzer_andLoggerOverhead_remainLightweight() {
        val logFile = File(tempDir, "perf_test.jsonl")
        logFile.writeText(
            """{"schema_v":2,"id":1,"ts":1000,"sev":"WARN","level":"WARN","cat":"CLOUD_API","event":"TERABOX_SESSION_EXPIRED","msg":"Session expired","meta":{"errno":31355}}""" + "\n" +
                """{"schema_v":2,"id":2,"ts":2000,"sev":"WARN","level":"WARN","cat":"FILE_OP","event":"SAF_STAGING_PREFLIGHT_BLOCKED","msg":"Blocked"}""" + "\n" +
                """{"schema_v":2,"id":3,"ts":3000,"sev":"INFO","level":"INFO","cat":"FILE_OP","event":"CHUNK_CHECKPOINT_ROLLED_FORWARD","msg":"Recovered"}""" + "\n" +
                "{truncated"
        )
        val report = DiagnosticsAnalyzer.analyzeFiles(listOf(logFile), AppPreferences())
        assertEquals(3, report.totalEventsScanned)
        assertEquals(1, report.corruptedLinesSkipped)
        assertEquals(1, report.sessionFailureCount)
        assertEquals(1, report.safStagingFailureCount)
        assertEquals(1, report.checkpointRecoveryCount)

        // Lightweight enqueue latency check (100 structured events should stay fast)
        val startNs = System.nanoTime()
        repeat(100) { idx ->
            BlackBoxLogger.logStructured(
                eventName = DiagnosticEventNames.CHUNK_SOURCE_READ_COMPLETED,
                severity = DiagnosticSeverity.INFO,
                category = BlackBoxCategory.FILE_OP,
                component = "PERF_BENCH",
                message = "bench_$idx",
                durationMs = 12L
            )
        }
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
        assertTrue("100 async structured log calls should remain fast, took ${elapsedMs}ms", elapsedMs < 2000L)
        assertNotEquals("", DiagnosticCorrelation.hashId("tr", "abc"))
    }
}
