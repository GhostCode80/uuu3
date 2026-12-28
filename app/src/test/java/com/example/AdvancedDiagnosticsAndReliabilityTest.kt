package com.example

import com.example.data.AppPreferences
import com.example.diagnostics.BlackBoxCategory
import com.example.diagnostics.BlackBoxEvent
import com.example.diagnostics.BlackBoxLevel
import com.example.diagnostics.BlackBoxLogger
import com.example.diagnostics.DiagnosticsAnalyzer
import com.example.diagnostics.MemoryPressureController
import com.example.protocol.TeraBoxCloudProvider
import com.example.protocol.TeraBoxCloudProvider.Companion.ChunkResponseVerdict
import com.example.protocol.TeraBoxCloudProvider.Companion.MergeResponseVerdict
import com.example.workers.UploadScheduler
import com.example.workers.UploadThrottleReason
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AdvancedDiagnosticsAndReliabilityTest {

    @Before
    fun setUp() {
        UploadScheduler.resetForTest(defaultMax = 4)
    }

    // -------------------------------------------------------------------------
    // 1. TeraBox errno 31355 & strict non-HTTP-200-only validation
    // -------------------------------------------------------------------------

    @Test
    fun chunkValidation_rejectsHtmlHttp200AndDetects31355AndMd5Mismatch() {
        // HTTP 200 with HTML MUST NEVER be treated as uploaded chunk
        val htmlRes = TeraBoxCloudProvider.validateChunkResponse(200, "<html>captcha</html>")
        assertEquals(ChunkResponseVerdict.NON_JSON_OR_INVALID_BODY, htmlRes.verdict)

        val emptyRes = TeraBoxCloudProvider.validateChunkResponse(200, "")
        assertEquals(ChunkResponseVerdict.NON_JSON_OR_INVALID_BODY, emptyRes.verdict)

        // errno 31355 via errno or error_code
        val e1 = TeraBoxCloudProvider.validateChunkResponse(200, """{"errno":31355}""")
        assertEquals(ChunkResponseVerdict.SESSION_EXPIRED_31355, e1.verdict)
        val e2 = TeraBoxCloudProvider.validateChunkResponse(400, """{"error_code":31355}""")
        assertEquals(ChunkResponseVerdict.SESSION_EXPIRED_31355, e2.verdict)

        // Rate limiting & 5xx
        assertEquals(ChunkResponseVerdict.RATE_LIMITED_429, TeraBoxCloudProvider.validateChunkResponse(429, "{}").verdict)
        assertEquals(ChunkResponseVerdict.SERVER_ERROR_5XX, TeraBoxCloudProvider.validateChunkResponse(503, "{}").verdict)

        // Chunk MD5 mismatch caught before MERGE_CREATE
        val localMd5 = "0123456789abcdef0123456789abcdef"
        val badMd5 = "fedcba9876543210fedcba9876543210"
        val mismatch = TeraBoxCloudProvider.validateChunkResponse(200, """{"md5":"$badMd5"}""", localMd5)
        assertEquals(ChunkResponseVerdict.MD5_MISMATCH, mismatch.verdict)

        // Valid JSON + matching MD5 succeeds
        val ok = TeraBoxCloudProvider.validateChunkResponse(200, """{"md5":"$localMd5"}""", localMd5)
        assertEquals(ChunkResponseVerdict.OK, ok.verdict)
    }

    @Test
    fun mergeValidation_neverTreatsHttp200AloneAsComplete() {
        assertEquals(
            MergeResponseVerdict.INVALID_RESPONSE,
            TeraBoxCloudProvider.validateMergeCreateResponse(200, "<html>error</html>", 1024L).verdict
        )
        assertEquals(
            MergeResponseVerdict.SESSION_EXPIRED_31355,
            TeraBoxCloudProvider.validateMergeCreateResponse(200, """{"errno":31355}""", 1024L).verdict
        )
        assertEquals(
            MergeResponseVerdict.ALREADY_EXISTS_MINUS_8,
            TeraBoxCloudProvider.validateMergeCreateResponse(200, """{"errno":-8}""", 1024L).verdict
        )
        assertEquals(
            MergeResponseVerdict.SIZE_OR_MD5_MISMATCH,
            TeraBoxCloudProvider.validateMergeCreateResponse(200, """{"errno":0,"size":512}""", 1024L).verdict
        )
        assertEquals(
            MergeResponseVerdict.TRANSIENT_SERVER_RETRY,
            TeraBoxCloudProvider.validateMergeCreateResponse(502, "bad gateway", 1024L).verdict
        )
        // Valid errno==0 STILL mandates independent /api/list verification
        assertEquals(
            MergeResponseVerdict.OK_NEEDS_LIST_VERIFY,
            TeraBoxCloudProvider.validateMergeCreateResponse(200, """{"errno":0,"size":1024}""", 1024L).verdict
        )
    }

    // -------------------------------------------------------------------------
    // 2. Multi-signal Adaptive Upload Controller
    // -------------------------------------------------------------------------

    @Test
    fun adaptiveController_distinguishesServerDelayAndHoldsConcurrency() {
        UploadScheduler.setConfiguredMaxConcurrency(4)
        val t0 = 2_000_000L

        // Feed fast transfer but elevated server response latency (TTFB/headers)
        repeat(5) { i ->
            UploadScheduler.recordChunkMetrics(
                chunkTransferMs = 4_100L,
                serverResponseMs = 3_900L,
                networkLatencyMs = 100L,
                storageReadMs = 80L,
                nowMs = t0 + i * 1_000L
            )
        }
        assertEquals(3, UploadScheduler.getEffectiveMaxConcurrency(nowMs = t0 + 6_000L))
        assertEquals(UploadThrottleReason.SERVER_THROTTLING, UploadScheduler.state.value.throttleReason)
        assertTrue(UploadScheduler.state.value.telemetry.serverThrottleHoldActive)

        // Even after fast chunks, server-throttle hold prevents premature step-up
        repeat(6) { i ->
            UploadScheduler.recordChunkMetrics(
                chunkTransferMs = 900L,
                serverResponseMs = 300L,
                networkLatencyMs = 50L,
                storageReadMs = 40L,
                nowMs = t0 + 10_000L + i * 500L
            )
        }
        assertEquals(3, UploadScheduler.getEffectiveMaxConcurrency(nowMs = t0 + 20_000L))

        // After 90s server throttle hold expires (extended while elevated p95 stayed in window), gradual recovery steps 3 -> 4
        val afterHold = t0 + 110_000L
        UploadScheduler.tickRecovery(nowMs = afterHold)
        assertEquals(4, UploadScheduler.getEffectiveMaxConcurrency(nowMs = afterHold + 100L))
    }

    @Test
    fun adaptiveController_detectsSlowLocalStorageAndComputesPercentiles() {
        UploadScheduler.setConfiguredMaxConcurrency(3)
        val t0 = 3_000_000L
        repeat(4) { i ->
            UploadScheduler.recordChunkMetrics(
                chunkTransferMs = 2_500L,
                serverResponseMs = 250L,
                networkLatencyMs = 100L,
                storageReadMs = 2_100L,
                nowMs = t0 + i * 500L
            )
        }
        assertEquals(UploadThrottleReason.STORAGE_SLOW, UploadScheduler.state.value.throttleReason)
        assertEquals(2, UploadScheduler.getEffectiveMaxConcurrency(nowMs = t0 + 3_000L))

        val stats = UploadScheduler.computeStats(listOf(100L, 200L, 300L, 400L, 1_000L))
        assertEquals(5, stats.count)
        assertEquals(400L, stats.avgMs)
        assertEquals(300L, stats.p50Ms)
        assertTrue(stats.p95Ms >= 400L)
    }

    // -------------------------------------------------------------------------
    // 3. Gradual MemoryPressureController (no blind 200 -> 120 cliff)
    // -------------------------------------------------------------------------

    @Test
    fun memoryPressureController_stepsGraduallyAndRecoversWithHysteresis() {
        val ctrl = MemoryPressureController(
            baseConnectionsLimit = 60,
            floorConnectionsLimit = 35,
            lowFreeRamBytes = 220L * 1024L * 1024L
        )
        val total = 2_780L * 1024L * 1024L
        val t0 = 100_000L

        // Healthy RAM keeps full 60 connections
        assertFalse(ctrl.evaluate(900L * 1024L * 1024L, 150L * 1024L * 1024L, total, false, t0).changed)
        assertEquals(60, ctrl.currentLimit)

        // Single elevated sample does NOT drop peers (hysteresis)
        assertFalse(ctrl.evaluate(200L * 1024L * 1024L, 250L * 1024L * 1024L, total, false, t0 + 1_000L).changed)
        assertEquals(60, ctrl.currentLimit)

        // Second consecutive elevated sample steps down gradually (60 -> 48)
        val d1 = ctrl.evaluate(200L * 1024L * 1024L, 250L * 1024L * 1024L, total, false, t0 + 20_000L)
        assertTrue(d1.changed)
        assertEquals(48, d1.newLimit)

        // Trim low steps down one more notch (48 -> 36)
        val trim = ctrl.onTrim(isCritical = false, nowMs = t0 + 40_000L)
        assertTrue(trim.changed)
        assertEquals(36, trim.newLimit)

        // 4 healthy samples after cooldown recover one step at a time (36 -> 48)
        var lastRec = d1
        repeat(4) { i ->
            lastRec = ctrl.evaluate(700L * 1024L * 1024L, 180L * 1024L * 1024L, total, false, t0 + 80_000L + i * 1_000L)
        }
        assertTrue(lastRec.changed)
        assertEquals(48, ctrl.currentLimit)
    }

    // -------------------------------------------------------------------------
    // 4. Secret Redaction & Structured BlackBoxEvent Serialization
    // -------------------------------------------------------------------------

    @Test
    fun blackBoxLogger_redactsCookiesTokensPasswordsAndUploadId() {
        val raw = "POST /api/create?uploadid=SECRET_UP_123&jsToken=ABC999&bdstoken=XYZ888 ndus=MY_NDUS_COOKIE BDUSS=MY_BDUSS password=hunter2 Authorization: Bearer eyJhbGciOiJIUzI1NiJ9"
        val clean = BlackBoxLogger.redactSecrets(raw)

        assertFalse(clean.contains("SECRET_UP_123"))
        assertFalse(clean.contains("ABC999"))
        assertFalse(clean.contains("XYZ888"))
        assertFalse(clean.contains("MY_NDUS_COOKIE"))
        assertFalse(clean.contains("MY_BDUSS"))
        assertFalse(clean.contains("hunter2"))
        assertFalse(clean.contains("eyJhbGciOiJIUzI1NiJ9"))
        assertTrue(clean.contains("[REDACTED]"))

        val ev = BlackBoxEvent(
            id = 7L,
            timestampMs = 1_700_000_000_000L,
            level = BlackBoxLevel.WARN,
            category = BlackBoxCategory.CLOUD_API,
            message = "MERGE_CREATE failed",
            metaJson = """{"errno":31355}""",
            subsystem = "TERABOX_UPLOAD",
            operationId = "up_abc123"
        )
        val json = JSONObject(ev.toJsonLine())
        assertEquals("TERABOX_UPLOAD", json.getString("subsystem"))
        assertEquals("up_abc123", json.getString("op_id"))
    }

    // -------------------------------------------------------------------------
    // 5. DiagnosticsAnalyzer 8-domain insights (no blind 200->120 suggestion)
    // -------------------------------------------------------------------------

    @Test
    fun diagnosticsAnalyzer_avoidsBlind200To120AdviceAndClassifiesAllDomains() {
        val tmp = File.createTempFile("diag_test_", ".jsonl")
        try {
            val lines = listOf(
                """{"id":1,"ts":1000,"level":"ERROR","cat":"SYSTEM","msg":"Memory trim","meta":{"avail_ram_mb":210,"pss_mb":240,"rss_mb":310,"native_heap_mb":95,"cpu_pct":82.5,"trim_level":15,"conn_limit":60,"bg_restricted":true}}""",
                """{"id":2,"ts":2000,"level":"WARN","cat":"SYSTEM","msg":"Memory trim","meta":{"avail_ram_mb":250,"pss_mb":230,"trim_level":10,"conn_limit":60}}""",
                """{"id":3,"ts":3000,"level":"WARN","cat":"SYSTEM","msg":"Memory trim","meta":{"avail_ram_mb":280,"pss_mb":220,"trim_level":10,"conn_limit":60}}""",
                """{"id":4,"ts":4000,"level":"ERROR","cat":"CLOUD_API","msg":"MERGE_CREATE errno=31355","meta":{"op":"MERGE_CREATE","http":200,"errno":31355,"chunk_bytes":4194304,"merge_ms":9500,"server_resp_ms":4200,"storage_read_ms":1900,"transfer_ms":6500,"retry":1}}""",
                """{"id":5,"ts":5000,"level":"WARN","cat":"CLOUD_API","msg":"HTTP 429","meta":{"op":"SUPERFILE2","http":429,"server_resp_ms":4500,"retry":2}}""",
                """{"id":6,"ts":6000,"level":"WARN","cat":"CLOUD_API","msg":"HTTP 503","meta":{"op":"SUPERFILE2","http":503,"server_resp_ms":4100,"error_class":"TIMEOUT"}}""",
                """{"id":7,"ts":7000,"level":"WARN","cat":"FILE_OP","msg":"Worker wait","meta":{"op":"WORKER_QUEUE_WAIT","queue_wait_ms":42000}}"""
            )
            tmp.writeText(lines.joinToString("\n"))

            val report = DiagnosticsAnalyzer.analyzeFiles(
                files = listOf(tmp),
                prefs = AppPreferences(maxGlobalConnections = 200),
                logsBytes = 1024L,
                effectiveProfileConnLimit = 60,
                tierLabel = "ULTRA-LIGHT"
            )

            assertEquals(3, report.trimMemoryCount)
            assertEquals(1, report.criticalTrimCount)
            assertEquals(240L, report.peakPssMb)
            assertEquals(310L, report.peakRssMb)
            assertEquals(95L, report.peakNativeHeapMb)
            assertEquals(1, report.errno31355Count)
            assertEquals(2, report.http429Or5xxCount)
            assertEquals(42_000L, report.maxQueueWaitMs)
            assertEquals(1, report.backgroundRestrictedEvents)

            val memInsight = report.insights.first { it.category == "MEMORY" }
            // MUST NOT blindly tell an ULTRA-LIGHT device already at 60 peers to lower from 200 to 120
            assertFalse(memInsight.recommendation.contains("200 to 120"))
            assertTrue(memInsight.recommendation.contains("activeCap=60"))

            val categories = report.insights.map { it.category }.toSet()
            assertTrue("UPLOAD SESSION" in categories)
            assertTrue("TERABOX SERVER" in categories)
            assertTrue("STORAGE" in categories)
            assertTrue("CPU / DEVICE" in categories)
            assertTrue("SCHEDULING" in categories)
        } finally {
            tmp.delete()
        }
    }

    // -------------------------------------------------------------------------
    // 6. System Data Flow Monitoring, Interruption Detection & Correlation
    // -------------------------------------------------------------------------

    @Test
    fun dataFlow_neverCountsTransmittedAsConfirmedUntilRemoteVerifyCompletes() {
        BlackBoxLogger.resetDataFlowForTest()
        val opId = "up_flow01"
        BlackBoxLogger.recordDataFlow(
            stage = com.example.diagnostics.DataFlowStage.STORAGE_READ,
            subsystem = "STORAGE",
            operationId = opId,
            detail = "read chunk 0",
            fileId = "t1::0",
            bytesDelta = 4_194_304L
        )
        BlackBoxLogger.recordDataFlow(
            stage = com.example.diagnostics.DataFlowStage.NET_TRANSMIT,
            subsystem = "TERABOX_UPLOAD",
            operationId = opId,
            detail = "sent chunk 0",
            fileId = "t1::0",
            bytesDelta = 4_194_304L
        )
        BlackBoxLogger.recordDataFlow(
            stage = com.example.diagnostics.DataFlowStage.SERVER_ACK,
            subsystem = "TERABOX_UPLOAD",
            operationId = opId,
            detail = "acked chunk 0",
            fileId = "t1::0",
            bytesDelta = 4_194_304L,
            durationMs = 600L
        )
        // Before UPLOAD_COMPLETE (after independent /api/list verify), confirmed MUST remain 0
        val before = BlackBoxLogger.liveDataFlow.value
        assertEquals(4_194_304L, before.uploadBytesRead)
        assertEquals(4_194_304L, before.uploadBytesTransmitted)
        assertEquals(4_194_304L, before.uploadBytesAcked)
        assertEquals(0L, before.uploadBytesConfirmed)

        // Only confirmed after UPLOAD_COMPLETE
        BlackBoxLogger.recordDataFlow(
            stage = com.example.diagnostics.DataFlowStage.UPLOAD_COMPLETE,
            subsystem = "TERABOX_UPLOAD",
            operationId = opId,
            detail = "verified via /api/list",
            fileId = "t1::0",
            bytesDelta = 4_194_304L
        )
        assertEquals(4_194_304L, BlackBoxLogger.liveDataFlow.value.uploadBytesConfirmed)
    }

    @Test
    fun interruptionAndRetentionAndBaseline_workCorrectly() {
        BlackBoxLogger.resetDataFlowForTest()
        BlackBoxLogger.setRetentionLimitMb(30)
        assertEquals(30L * 1024L * 1024L, BlackBoxLogger.maxLogsDirBytes)
        BlackBoxLogger.setRetentionLimitMb(1) // clamped to min 5 MB
        assertEquals(5L * 1024L * 1024L, BlackBoxLogger.maxLogsDirBytes)

        BlackBoxLogger.updateLiveFlowRates(uploadBps = 500_000L, downloadBps = 1_000_000L)
        BlackBoxLogger.saveBaselineSnapshot()
        assertEquals(500_000L, BlackBoxLogger.baseline.value?.uploadBps)

        BlackBoxLogger.logInterruption(
            category = com.example.diagnostics.InterruptionCategory.SERVER_DELAY,
            subsystem = "TERABOX_SESSION",
            operationId = "up_int01",
            fileId = "t1::2",
            previousState = "MERGING",
            newState = "SESSION_RESTART",
            measuredConditions = "errno=31355",
            rootCause = "Remote absent after 31355",
            isInferredCause = false,
            recoveryAction = "fresh_precreate",
            recoveryResult = "retrying",
            durationMs = 1_200L
        )
        assertEquals(1, BlackBoxLogger.interruptions.value.size)
        val rec = BlackBoxLogger.interruptions.value.first()
        assertEquals(com.example.diagnostics.InterruptionCategory.SERVER_DELAY, rec.category)
        assertFalse(rec.isInferredCause)

        val ev = BlackBoxEvent(
            id = 99L,
            timestampMs = 1_700_000_000_000L,
            level = BlackBoxLevel.INFO,
            category = BlackBoxCategory.CLOUD_API,
            message = "correlated",
            subsystem = "TERABOX_UPLOAD",
            operationId = "up_corr",
            jobId = "wm_1234",
            fileId = "t1::0",
            state = "UPLOAD_COMPLETE",
            recoveryStatus = "ok",
            monotonicMs = 55_000L
        )
        val json = JSONObject(ev.toJsonLine())
        assertEquals("wm_1234", json.getString("job_id"))
        assertEquals("t1::0", json.getString("file_id"))
        assertEquals("UPLOAD_COMPLETE", json.getString("state"))
        assertEquals("ok", json.getString("recovery"))
        assertEquals(55_000L, json.getLong("mono_ms"))
    }
}
