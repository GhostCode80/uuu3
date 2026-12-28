package com.example.workers

/**
 * Compatibility facade delegating to [UploadScheduler].
 * Default concurrency is now 2 (configurable 1–4) with strict 1 sequential chunk stream per file.
 */
object GlobalUploadCoordinator {
    const val DEFAULT_MAX_ACTIVE_TORRENT_UPLOADS = UploadScheduler.DEFAULT_MAX_CONCURRENCY

    var maxActiveTorrentUploads: Int
        get() = UploadScheduler.getConfiguredMaxConcurrency()
        set(value) {
            UploadScheduler.setConfiguredMaxConcurrency(value)
        }

    fun tryAcquire(fileRowId: String, maxSlots: Int = UploadScheduler.getEffectiveMaxConcurrency()): Boolean {
        return UploadScheduler.tryAcquire(fileRowId = fileRowId, maxSlotsOverride = maxSlots)
    }

    fun release(fileRowId: String) {
        UploadScheduler.release(fileRowId)
    }

    fun activeCount(): Int = UploadScheduler.activeCount()

    fun isActive(fileRowId: String): Boolean = UploadScheduler.isActive(fileRowId)

    fun activeSnapshot(): Set<String> = UploadScheduler.activeSnapshot()

    fun clearForTest() {
        UploadScheduler.resetForTest(DEFAULT_MAX_ACTIVE_TORRENT_UPLOADS)
    }
}
