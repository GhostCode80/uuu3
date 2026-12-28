package com.example.torrent

/**
 * Selectable torrent engine profile shared by the live engine, Room database,
 * Settings UI, and Downloads UI. Both profiles share the exact same
 * `torrent_sandbox`, Room DB/ledger, UploadScheduler, TeraBox uploader,
 * remote `/api/list` verification, and safe deletion infrastructure.
 */
enum class TorrentEngineProfile(val label: String, val shortLabel: String) {
    /** Existing custom sequential one-file-at-a-time / SRTF engine. */
    SEQUENTIAL("Sequential", "SEQ"),

    /** Conventional high-speed multi-file BitTorrent engine (rarest-first by default). */
    TRADITIONAL("Traditional", "TRAD");

    companion object {
        fun fromStored(value: String?): TorrentEngineProfile =
            entries.firstOrNull { it.name.equals(value?.trim(), ignoreCase = true) } ?: SEQUENTIAL
    }
}

/**
 * Piece selection strategy for the Traditional BitTorrent profile.
 */
enum class PieceSelectionStrategy(val label: String, val usesSequentialFlag: Boolean) {
    RAREST_FIRST("Rarest-First (Recommended)", usesSequentialFlag = false),
    SEQUENTIAL("Sequential Order", usesSequentialFlag = true);

    companion object {
        fun fromStored(value: String?): PieceSelectionStrategy =
            entries.firstOrNull { it.name.equals(value?.trim(), ignoreCase = true) } ?: RAREST_FIRST
    }
}

/**
 * Seeding behavior after a torrent finishes downloading in the Traditional profile.
 */
enum class TraditionalSeedingBehavior(val label: String) {
    STOP_AFTER_COMPLETE("Stop after complete"),
    SEED_TO_RATIO("Seed until ratio limit"),
    KEEP_SEEDING("Keep seeding");

    companion object {
        fun fromStored(value: String?): TraditionalSeedingBehavior =
            entries.firstOrNull { it.name.equals(value?.trim(), ignoreCase = true) } ?: STOP_AFTER_COMPLETE
    }
}

/**
 * Live zero-interruption profile transition state shown in Downloads & Settings UI.
 */
sealed class ProfileSwitchState {
    data object Idle : ProfileSwitchState()

    data class Switching(
        val from: TorrentEngineProfile,
        val to: TorrentEngineProfile
    ) : ProfileSwitchState()

    data class Active(
        val profile: TorrentEngineProfile,
        val confirmedAtMs: Long = System.currentTimeMillis()
    ) : ProfileSwitchState()

    data class Failed(
        val retainedProfile: TorrentEngineProfile,
        val attemptedProfile: TorrentEngineProfile,
        val reason: String
    ) : ProfileSwitchState()
}
