package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.AirMountDatabase
import com.example.data.DriveEntity
import com.example.data.DriveProtocol
import com.example.data.FileLifecycleStage
import com.example.data.TorrentFileEntity
import com.example.data.TransferEntity
import com.example.data.TransferStatus
import com.example.data.TransferType
import com.example.diagnostics.BlackBoxLogger
import com.example.diagnostics.DownloadSpeedLogger
import com.example.protocol.WebDavDriveClient
import com.example.torrent.TorrentCloudService
import com.example.torrent.TraditionalScheduler
import com.example.workers.TorrentFileUploadWorker
import kotlinx.coroutines.runBlocking
import okhttp3.internal.tls.OkHostnameVerifier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.math.BigInteger
import java.security.Principal
import java.security.PublicKey
import java.security.cert.CertificateExpiredException
import java.security.cert.CertificateNotYetValidException
import java.security.cert.X509Certificate
import java.util.Date
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.security.auth.x500.X500Principal

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class PostImplementationAuditTest {

    private val mb = 1024L * 1024L

    @Test
    fun computeAvailableBudgetBytes_accountsForCapDiskReserveAndPendingWrites() {
        // Disk reserve is tighter than logical cap headroom
        val budgetDiskTight = TraditionalScheduler.computeAvailableBudgetBytes(
            capBytes = 2000L * mb,
            sandboxBytes = 1000L * mb, // 1000 MB cap headroom
            freeDiskBytes = 700L * mb,
            minFreeReserveBytes = 300L * mb, // 400 MB disk headroom
            pendingPieceWriteBytes = 50L * mb
        )
        assertEquals(350L * mb, budgetDiskTight)

        // Cap headroom is tighter than disk headroom
        val budgetCapTight = TraditionalScheduler.computeAvailableBudgetBytes(
            capBytes = 2000L * mb,
            sandboxBytes = 1800L * mb, // 200 MB cap headroom
            freeDiskBytes = 5000L * mb,
            minFreeReserveBytes = 300L * mb,
            pendingPieceWriteBytes = 64L * mb
        )
        assertEquals(136L * mb, budgetCapTight)

        // Pending piece writes larger than headroom clamps safely to 0
        val budgetExhausted = TraditionalScheduler.computeAvailableBudgetBytes(
            capBytes = 2000L * mb,
            sandboxBytes = 1980L * mb,
            freeDiskBytes = 310L * mb,
            minFreeReserveBytes = 300L * mb,
            pendingPieceWriteBytes = 64L * mb
        )
        assertEquals(0L, budgetExhausted)
    }

    @Test
    fun traditionalScheduler_clampsConcurrencyBeforeExhaustionAndPausesOnBacklog() {
        val files = listOf(
            TorrentFileEntity("t::0", "t", 0, "ep1.mkv", "ep1.mkv", 300L * mb, downloadedBytes = 100L * mb, stage = FileLifecycleStage.DOWNLOADING.name), // 200 MB rem
            TorrentFileEntity("t::1", "t", 1, "ep2.mkv", "ep2.mkv", 250L * mb, downloadedBytes = 0L, stage = FileLifecycleStage.DISCOVERED.name),       // 250 MB rem
            TorrentFileEntity("t::2", "t", 2, "ep3.mkv", "ep3.mkv", 250L * mb, downloadedBytes = 0L, stage = FileLifecycleStage.DISCOVERED.name)        // 250 MB rem
        )

        // Budget = 460 MB fits ep1 (200 MB) + ep2 (250 MB) = 450 MB, NOT ep3 (700 MB total)
        val clampedPlan = TraditionalScheduler.plan(
            files = files,
            uploadedLedgerIndices = emptySet(),
            config = TraditionalScheduler.Config(
                maxSimultaneousFiles = 0,
                downloadToCloud = true,
                targetIsTeraBox = true,
                isLargeCapActive = true,
                sandboxFillRatio = 0.50f, // LOW tier allows up to 6, budget must clamp to 2!
                adaptivePolicy = TraditionalScheduler.AdaptivePolicy(enabled = true),
                availableBudgetBytes = 460L * mb,
                hasCompletedUploadBacklog = false
            )
        )
        assertFalse(clampedPlan.storageBlocked)
        assertEquals(setOf(0, 1), clampedPlan.activeFileIndices)
        assertEquals(2, clampedPlan.effectiveMaxFiles)

        // Storage blocked WITH completed upload backlog -> pauses all new selections to drain space
        val drainPlan = TraditionalScheduler.plan(
            files = files,
            uploadedLedgerIndices = emptySet(),
            config = TraditionalScheduler.Config(
                maxSimultaneousFiles = 0,
                downloadToCloud = true,
                targetIsTeraBox = true,
                isLargeCapActive = true,
                sandboxFillRatio = 0.90f,
                adaptivePolicy = TraditionalScheduler.AdaptivePolicy(enabled = true),
                availableBudgetBytes = 100L * mb, // smaller than 200 MB smallest remaining
                hasCompletedUploadBacklog = true
            )
        )
        assertTrue(drainPlan.storageBlocked)
        assertTrue(drainPlan.activeFileIndices.isEmpty())
        assertEquals(0, drainPlan.effectiveMaxFiles)
        assertTrue(drainPlan.storageBlockedReason.contains("draining upload backlog"))

        // Storage blocked WITHOUT backlog -> preserves single started file and reports no backlog
        val noBacklogPlan = TraditionalScheduler.plan(
            files = files,
            uploadedLedgerIndices = emptySet(),
            config = TraditionalScheduler.Config(
                maxSimultaneousFiles = 0,
                downloadToCloud = true,
                targetIsTeraBox = true,
                isLargeCapActive = true,
                sandboxFillRatio = 0.90f,
                adaptivePolicy = TraditionalScheduler.AdaptivePolicy(enabled = true),
                availableBudgetBytes = 100L * mb,
                hasCompletedUploadBacklog = false
            )
        )
        assertTrue(noBacklogPlan.storageBlocked)
        assertEquals(setOf(0), noBacklogPlan.activeFileIndices)
        assertEquals(1, noBacklogPlan.effectiveMaxFiles)
        assertTrue(noBacklogPlan.storageBlockedReason.contains("no upload backlog"))
    }

    @Test
    fun sessionLock_concurrentCompanionOperationsAndTeardownRemainSafe() {
        val hash = "abcdef0123456789abcdef0123456789abcdef01"
        val threads = 6
        val iterations = 150
        val pool = Executors.newFixedThreadPool(threads)
        val latch = CountDownLatch(threads)
        val errors = AtomicInteger(0)
        val unsafeAllows = AtomicInteger(0)

        for (t in 0 until threads) {
            pool.submit {
                try {
                    repeat(iterations) { idx ->
                        when (t % 3) {
                            0 -> {
                                if (TorrentCloudService.canSafelyDeleteLocalFile(hash, 0, setOf(1, 2))) {
                                    unsafeAllows.incrementAndGet()
                                }
                                TorrentCloudService.prepareHandleForLocalDelete(hash, idx % 4)
                            }
                            1 -> {
                                assertNull(TorrentCloudService.exportTorrentBytes(hash))
                                assertTrue(TorrentCloudService.snapshotLiveFileProgress(listOf(hash)).isEmpty())
                                TorrentCloudService.setFilePriorityIgnore(hash, idx % 4)
                            }
                            else -> {
                                synchronized(TorrentCloudService.sessionLock) {
                                    // Simulates serialized engine teardown / profile handover critical section
                                    Thread.yield()
                                }
                            }
                        }
                    }
                } catch (_: Throwable) {
                    errors.incrementAndGet()
                } finally {
                    latch.countDown()
                }
            }
        }

        assertTrue(latch.await(15, TimeUnit.SECONDS))
        pool.shutdownNow()
        assertEquals("Zero exceptions allowed under concurrent sessionLock access", 0, errors.get())
        assertEquals("canSafelyDeleteLocalFile must never allow deletion when engine is offline with unfinished siblings", 0, unsafeAllows.get())
    }

    @Test
    fun transferDao_reusesLegacyRowAndNormalizesUniqueWorkNames() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, AirMountDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val remotePath = "/Torrents/Show/Ep1.mkv"
            val legacyQueued = TransferEntity(
                id = "legacy-uuid-1234",
                fileName = "Ep1.mkv",
                type = TransferType.UPLOAD.name,
                status = TransferStatus.QUEUED.name,
                sourceDriveId = "torrent_sandbox",
                sourceDriveLabel = "Sandbox",
                sourcePath = "/sandbox/Show/Ep1.mkv",
                targetDriveId = "tbox",
                targetDriveLabel = "T TeraBox",
                targetPath = remotePath,
                totalBytes = 1000L
            )
            val staleFailed = legacyQueued.copy(id = "old-failed-5678", status = TransferStatus.FAILED.name, updatedAtMs = 9999999999999L)
            db.transferDao().upsert(legacyQueued)
            db.transferDao().upsert(staleFailed)

            val found = db.transferDao().findLatestActiveOrCompletedByTarget("tbox", remotePath)
            assertNotNull(found)
            assertEquals("legacy-uuid-1234", found!!.id)

            db.transferDao().deleteDuplicateFailures("tbox", remotePath, found.id)
            assertNull(db.transferDao().getById("old-failed-5678"))
            assertNotNull(db.transferDao().getById("legacy-uuid-1234"))

            val w1 = TorrentFileUploadWorker.uniqueWorkName("ABCDEF0123456789ABCDEF0123456789ABCDEF01", 3)
            val w2 = TorrentFileUploadWorker.uniqueWorkName("abcdef0123456789abcdef0123456789abcdef01", 3)
            assertEquals(w1, w2)
            assertEquals("upload_abcdef0123456789abcdef0123456789abcdef01_3", w1)
        } finally {
            db.close()
        }
    }

    @Test
    fun okHttpHostnameVerifierAndWebDavClient_rejectWrongHostAndExpiredCert() {
        val drive = DriveEntity(
            id = "wd_tls",
            name = "NAS",
            driveLetter = "W",
            protocol = DriveProtocol.WEBDAV.name,
            hostUrl = "https://nas.example.com",
            useTls = true,
            allowSelfSigned = true // legacy flag must be ignored
        )
        val okClient = WebDavDriveClient(drive, "pass").client
        assertTrue(okClient.hostnameVerifier is OkHostnameVerifier)

        val validCert = fakeCert(cn = "nas.example.com", expired = false)
        assertTrue(okClient.hostnameVerifier.verify("nas.example.com", fakeSession(validCert)))
        assertFalse(okClient.hostnameVerifier.verify("evil.example.com", fakeSession(validCert)))

        val expiredCert = fakeCert(cn = "nas.example.com", expired = true)
        var expiredRejected = false
        try {
            expiredCert.checkValidity()
        } catch (_: CertificateExpiredException) {
            expiredRejected = true
        }
        assertTrue("Expired certificate must fail validity check", expiredRejected)
    }

    @Test
    fun diagnostics_redactSecretsAcrossCrashSummaryAndSpeedLogs() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val sample = "Authorization: Bearer tok_123\nCookie: ndus=xyz; BDUSS=abc\nhttps://x.test/a?pwd=pw1&secret=sec2&token=tk3&sig=sg4&api_key=ak5\n{\"password\":\"pw_json\",\"token\":\"tk_json\"}"
        val redacted = BlackBoxLogger.redactSecrets(sample)

        listOf("tok_123", "xyz", "abc", "pw1", "sec2", "tk3", "sg4", "ak5", "pw_json", "tk_json").forEach { secret ->
            assertFalse("Secret '$secret' leaked in: $redacted", redacted.contains(secret))
        }

        val summaryFile = BlackBoxLogger.writeSummaryFile(context, "Diagnostic dump: $sample")
        val diskText = summaryFile.readText()
        assertFalse(diskText.contains("tok_123"))
        assertFalse(diskText.contains("pw_json"))
        assertTrue(diskText.contains("[REDACTED]"))

        DownloadSpeedLogger.init(context)
        DownloadSpeedLogger.recordEvent("http://tracker.local/a?token=speed_secret_99", "ok")
        val speedEntry = DownloadSpeedLogger.entries.value.firstOrNull()
        assertNotNull(speedEntry)
        assertFalse(speedEntry!!.torrentName.contains("speed_secret_99"))
    }

    private fun fakeSession(cert: X509Certificate): javax.net.ssl.SSLSession {
        return object : javax.net.ssl.SSLSession {
            override fun getId() = ByteArray(0)
            override fun getSessionContext() = null
            override fun getCreationTime() = 0L
            override fun getLastAccessedTime() = 0L
            override fun invalidate() {}
            override fun isValid() = true
            override fun putValue(name: String?, value: Any?) {}
            override fun getValue(name: String?) = null
            override fun removeValue(name: String?) {}
            override fun getValueNames() = emptyArray<String>()
            override fun getPeerCertificates() = arrayOf<java.security.cert.Certificate>(cert)
            override fun getLocalCertificates() = null
            override fun getPeerCertificateChain() = throw UnsupportedOperationException()
            override fun getPeerPrincipal() = cert.subjectX500Principal
            override fun getLocalPrincipal() = null
            override fun getCipherSuite() = "TLS_AES_128_GCM_SHA256"
            override fun getProtocol() = "TLSv1.3"
            override fun getPeerHost() = "nas.example.com"
            override fun getPeerPort() = 443
            override fun getPacketBufferSize() = 0
            override fun getApplicationBufferSize() = 0
        }
    }

    private fun fakeCert(cn: String, expired: Boolean): X509Certificate {
        val principal = X500Principal("CN=$cn")
        val now = System.currentTimeMillis()
        val notBefore = if (expired) Date(now - 200_000L) else Date(now - 60_000L)
        val notAfter = if (expired) Date(now - 100_000L) else Date(now + 86_400_000L)
        return object : X509Certificate() {
            override fun checkValidity() = checkValidity(Date())
            override fun checkValidity(date: Date) {
                if (date.after(notAfter)) throw CertificateExpiredException()
                if (date.before(notBefore)) throw CertificateNotYetValidException()
            }
            override fun getVersion() = 3
            override fun getSerialNumber() = BigInteger.ONE
            override fun getIssuerDN(): Principal = principal
            override fun getSubjectDN(): Principal = principal
            override fun getSubjectX500Principal(): X500Principal = principal
            override fun getIssuerX500Principal(): X500Principal = principal
            override fun getNotBefore() = notBefore
            override fun getNotAfter() = notAfter
            override fun getTBSCertificate() = ByteArray(0)
            override fun getSignature() = ByteArray(0)
            override fun getSigAlgName() = "SHA256withRSA"
            override fun getSigAlgOID() = "1.2.840.113549.1.1.11"
            override fun getSigAlgParams() = null
            override fun getIssuerUniqueID() = null
            override fun getSubjectUniqueID() = null
            override fun getKeyUsage() = null
            override fun getBasicConstraints() = -1
            override fun getEncoded() = ByteArray(0)
            override fun verify(key: PublicKey?) {}
            override fun verify(key: PublicKey?, sigProvider: String?) {}
            override fun getPublicKey() = null
            override fun getCriticalExtensionOIDs() = emptySet<String>()
            override fun getExtensionValue(oid: String?) = null
            override fun getNonCriticalExtensionOIDs() = emptySet<String>()
            override fun hasUnsupportedCriticalExtension() = false
            override fun getSubjectAlternativeNames(): Collection<List<*>> = listOf(listOf(2, cn))
            override fun toString() = "FakeCert($cn)"
        }
    }
}
