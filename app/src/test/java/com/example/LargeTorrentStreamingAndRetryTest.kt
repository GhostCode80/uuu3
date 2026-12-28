package com.example

import com.example.data.TorrentState
import com.example.protocol.TeraBoxCloudProvider
import com.example.torrent.TorrentCloudService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LargeTorrentStreamingAndRetryTest {

    private val gb = 1024L * 1024L * 1024L
    private val mb = 1024L * 1024L

    @Test
    fun largeTorrentUsesStrictTwoGbBufferCap() {
        val result = TorrentCloudService.computeEffectiveBufferThresholds(
            hasLargeCloudTorrent = true,
            userCapBytes = 6656L * mb,
            freeDiskBytes = 20L * gb,
            sandboxBytes = 1L * gb,
            minFreeReserveBytes = 512L * mb
        )

        assertTrue(result.isLargeTorrentCapActive)
        assertEquals(2L * gb, result.capBytes)
        assertEquals(2L * gb, result.pauseThreshold)
        assertEquals(1600L * mb, result.resumeThreshold)
    }

    @Test
    fun normalTorrentPreservesConfiguredCapAndPercentages() {
        val userCap = 6656L * mb
        val result = TorrentCloudService.computeEffectiveBufferThresholds(
            hasLargeCloudTorrent = false,
            userCapBytes = userCap,
            freeDiskBytes = 20L * gb,
            sandboxBytes = 1L * gb,
            minFreeReserveBytes = 512L * mb
        )

        assertFalse(result.isLargeTorrentCapActive)
        assertEquals(userCap, result.capBytes)
        assertEquals((userCap * 0.92).toLong(), result.pauseThreshold)
        assertEquals((userCap * 0.80).toLong(), result.resumeThreshold)
    }

    @Test
    fun largeTorrentCapRespectsTightAvailableDiskSpace() {
        val result = TorrentCloudService.computeEffectiveBufferThresholds(
            hasLargeCloudTorrent = true,
            userCapBytes = 6656L * mb,
            freeDiskBytes = 1200L * mb,
            sandboxBytes = 500L * mb,
            minFreeReserveBytes = 512L * mb
        )

        assertTrue(result.isLargeTorrentCapActive)
        assertEquals(1188L * mb, result.capBytes)
        assertEquals(1188L * mb, result.pauseThreshold)
        assertTrue(result.resumeThreshold < result.pauseThreshold)
    }

    @Test
    fun singleLargeFileWithoutBacklogDoesNotDeadlockAtTwoGbCap() {
        // Under 2 GB: never pause
        assertFalse(
            TorrentCloudService.shouldPauseForUploadBuffer(
                sandboxBytes = 1800L * mb,
                pauseThreshold = 2L * gb,
                isLargeTorrentCapActive = true,
                hasCompletedPendingUploadOrCleanup = true
            )
        )
        // Over 2 GB with NO completed files awaiting upload/deletion: allow current file to finish
        assertFalse(
            TorrentCloudService.shouldPauseForUploadBuffer(
                sandboxBytes = 2200L * mb,
                pauseThreshold = 2L * gb,
                isLargeTorrentCapActive = true,
                hasCompletedPendingUploadOrCleanup = false
            )
        )
        // At/over 2 GB WITH completed file waiting to upload/verify/delete: pause immediately
        assertTrue(
            TorrentCloudService.shouldPauseForUploadBuffer(
                sandboxBytes = 2L * gb,
                pauseThreshold = 2L * gb,
                isLargeTorrentCapActive = true,
                hasCompletedPendingUploadOrCleanup = true
            )
        )
        // Non-large cap keeps strict threshold behavior
        assertTrue(
            TorrentCloudService.shouldPauseForUploadBuffer(
                sandboxBytes = 6200L * mb,
                pauseThreshold = 6123L * mb,
                isLargeTorrentCapActive = false,
                hasCompletedPendingUploadOrCleanup = false
            )
        )
    }

    @Test
    fun teraboxExpiredSessionRetriesUpToThreeFreshPrecreates() {
        assertEquals(3, TeraBoxCloudProvider.MAX_SESSION_31355_RETRIES)
    }

    @Test
    fun bufferWaitStatusReasonMatchesRequiredText() {
        assertEquals(
            "Waiting for Upload Buffer to Free Space",
            TorrentCloudService.STATUS_WAITING_FOR_UPLOAD_BUFFER
        )
        assertEquals("Buffer Wait", TorrentState.PAUSED_CAP.label)
    }
}
