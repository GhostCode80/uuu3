package com.example.testing

import com.example.data.UploadCheckpointDao
import com.example.data.UploadCheckpointEntity
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * Delegating [UploadCheckpointDao] wrapper that records real Room checkpoint persistence
 * latency and injects deterministic failures BEFORE or AFTER Room `upsert(...)` commits.
 *
 * - `failBeforeUpsertCount`: simulates crash DURING Room checkpoint persistence (pending sidecar
 *   written, Room row NOT updated yet).
 * - `failAfterUpsertCount`: simulates crash BETWEEN Room and sidecar commit (Room row IS updated,
 *   sidecar `commitPendingWrite` never executes).
 */
class FaultInjectingCheckpointDao(
    private val delegate: UploadCheckpointDao
) : UploadCheckpointDao {

    val failBeforeUpsertOnCall = AtomicInteger(-1)
    val failAfterUpsertOnCall = AtomicInteger(-1)
    val upsertCallCount = AtomicInteger(0)
    val upsertLatenciesMs = CopyOnWriteArrayList<Long>()

    override suspend fun getById(fileRowId: String): UploadCheckpointEntity? =
        delegate.getById(fileRowId)

    override suspend fun getAllSync(): List<UploadCheckpointEntity> =
        delegate.getAllSync()

    override suspend fun upsert(checkpoint: UploadCheckpointEntity) {
        val callNum = upsertCallCount.incrementAndGet()
        if (failBeforeUpsertOnCall.get() == callNum) {
            failBeforeUpsertOnCall.set(-1)
            throw IOException("Injected crash DURING Room checkpoint upsert (call #$callNum, nextPartSeq=${checkpoint.nextPartSeq})")
        }
        val t0 = System.nanoTime()
        delegate.upsert(checkpoint)
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
        upsertLatenciesMs.add(elapsedMs)
        if (failAfterUpsertOnCall.get() == callNum) {
            failAfterUpsertOnCall.set(-1)
            throw IOException("Injected crash BETWEEN Room commit and sidecar commit (call #$callNum, nextPartSeq=${checkpoint.nextPartSeq})")
        }
    }

    override suspend fun deleteById(fileRowId: String) =
        delegate.deleteById(fileRowId)

    override suspend fun deleteForTorrentPrefix(prefix: String) =
        delegate.deleteForTorrentPrefix(prefix)
}
