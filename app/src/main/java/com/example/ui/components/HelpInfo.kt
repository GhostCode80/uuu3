package com.example.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.ui.theme.AirAmber
import com.example.ui.theme.AirTeal

/**
 * Centralized plain-English help topics displayed whenever the user taps any (i) button
 * across Drives, Torrents, Transfers, and Settings.
 */
enum class HelpTopic(
    val title: String,
    val whatItDoes: String,
    val whyItMatters: String,
    val recommended: String
) {
    // --- Virtual Storage & Drives ---
    VIRTUAL_DRIVE_SAF(
        title = "Virtual Drive (T: TeraBox) — No Root",
        whatItDoes = "Mounts your TeraBox cloud drive using Android's built-in Storage Access Framework (SAF DocumentsProvider) so it appears directly in Android's Files app and media players like a virtual disk.",
        whyItMatters = "Android blocks apps from creating a fake /sdcard2 hardware drive without root. Using SAF lets you browse and stream TeraBox files with zero local storage used.",
        recommended = "Keep T: Mounted"
    ),
    MOUNT_DRIVE(
        title = "Mount / Unmount Drive",
        whatItDoes = "Connects or disconnects this drive letter from Water Drive Live and Android's system Files picker without deleting any remote files.",
        whyItMatters = "Only mounted drives appear inside Files and can receive automatic torrent uploads.",
        recommended = "Mounted for T:"
    ),
    SYSTEM_FILES_MOUNT(
        title = "Open in System Files",
        whatItDoes = "Opens Android's native Files picker directly at your mounted virtual drives so you can play videos or share files in other apps.",
        whyItMatters = "No full download needed—files stream on demand over Wi-Fi.",
        recommended = "Use for streaming"
    ),
    QUICK_ACTIONS_DRIVES(
        title = "Quick Actions",
        whatItDoes = "One-tap shortcuts to sign in to TeraBox, paste a magnet link, pick a .torrent file, or mount WebDAV, S3, FTP, or local folders.",
        whyItMatters = "Saves digging through menus when adding torrents or new cloud disks.",
        recommended = "Sign in to TeraBox first"
    ),
    TERABOX_LOGIN(
        title = "TeraBox Login (Google / Cookies)",
        whatItDoes = "Links your TeraBox account securely using Android Keystore AES-256-GCM encryption so the app can list, stream, and upload files to T:.",
        whyItMatters = "Your session stays strictly on your phone with zero third-party relay servers.",
        recommended = "Refresh if HTTP 403/4000023"
    ),
    PROTOCOL_CHIPS(
        title = "Drive Protocols (WebDAV / S3 / FTP / SAF)",
        whatItDoes = "Lets you mount cloud servers, NAS boxes, object storage, or an Android folder alongside TeraBox—each with its own drive letter.",
        whyItMatters = "You can pool or sync files between any two mounted drives directly.",
        recommended = "Pick only what you use"
    ),
    LRU_CACHE_STAT(
        title = "LRU Streaming Cache",
        whatItDoes = "Stores recently opened chunks of cloud files temporarily on disk so seeking videos and re-opening documents feels instant.",
        whyItMatters = "Automatically deletes oldest chunks once the cap is reached so your 32 GB storage never fills up.",
        recommended = "512 MB cap on 32 GB phone"
    ),

    // --- Dual Torrent Engine Profiles ---
    ONE_TAP_ADD(
        title = "Add Torrent Target Mode",
        whatItDoes = "Lets you choose whether a new magnet, 40-char infohash, or .torrent streams straight into your mounted cloud drive (T: TeraBox) or saves to Phone Only storage.",
        whyItMatters = "Your last choice is remembered automatically, and downloads always follow your active engine profile (Sequential or Traditional).",
        recommended = "Cloud Stream (T:)"
    ),
    ENGINE_PROFILE_SWITCH(
        title = "Dual Engine Profiles (Live Switching)",
        whatItDoes = "Switches between Sequential (strict one-file/SRTF window with low storage pressure) and Traditional (standard multi-file rarest-first BitTorrent for maximum swarm speed) live without stopping torrents or losing progress.",
        whyItMatters = "Both profiles share the exact same torrent_sandbox, TeraBox upload queue, remote verification, and safe deletion rules.",
        recommended = "Sequential for 30GB+ / Traditional for speed"
    ),
    TRADITIONAL_SETTINGS(
        title = "Traditional BitTorrent Settings",
        whatItDoes = "Configures max active torrents, active downloads, global and per-torrent connection caps, speed limits, simultaneous file cap, piece selection strategy, and post-completion seeding behavior.",
        whyItMatters = "Applies only when Traditional mode is active; Sequential settings stay completely untouched.",
        recommended = "Rarest-First, Stop after complete"
    ),

    // --- Built-in Engine & Speed Optimizations ---
    CONVEYOR_BANNER(
        title = "Conveyor Status & 4-Episode Window",
        whatItDoes = "Shows your live downloading file, live TeraBox upload (with RESUMED badge if continuing after a drop), staging meter, and current parallel mode.",
        whyItMatters = "Under 55% buffer with <1 GB episodes, downloads up to 4 files at once for peak Wi-Fi speed; tightens to 2 files (55–79%) and 1 file (≥80%) to finish cleanly.",
        recommended = "Keep active"
    ),
    SWARM_SPEED_TUNING(
        title = "High-Speed Swarm Tuning",
        whatItDoes = "Configures libtorrent4j with up to 350 peers (stepping down to 160 only if free RAM drops below 220 MB), 16 unchoke slots, torrent_connect_boost=50, prefer_tcp, announce_to_all_trackers, partial-piece priority, and strict end-game.",
        whyItMatters = "Maximizes multi-episode Wi-Fi download speed while keeping 2.78 GB RAM phones protected from crashes.",
        recommended = "Automatic"
    ),
    UPLINK_GUARD(
        title = "Asymmetric Uplink Guard",
        whatItDoes = "While torrent download speed is above 600 KB/s, limits TeraBox uploads to 1 stream at 200 KB/s so TCP ACK packets aren't starved. Once downloading slows or stops, unleashes full 2-stream 4 MB upload speed.",
        whyItMatters = "Prevents cloud uploads from choking your download speed on home Wi-Fi or mobile connections.",
        recommended = "ON"
    ),
    FASTEST_FIRST_SRTF(
        title = "Fastest-First (SRTF Scheduler)",
        whatItDoes = "Ranks unfinished files by shortest remaining time (etaScore) and focuses bandwidth on the fastest-finishing 1–4 files instead of spreading speed thin across 50 files.",
        whyItMatters = "Gets completed episodes straight into TeraBox faster so local storage frees up continuously.",
        recommended = "ON"
    ),
    SEQUENTIAL_MODE(
        title = "Sequential vs Rarest-First",
        whatItDoes = "OFF uses Rarest-First piece picking inside the active window (fastest swarm speed). ON downloads pieces from start to finish in order.",
        whyItMatters = "Rarest-First finishes multi-episode torrents noticeably faster by keeping peers feeding rare pieces.",
        recommended = "OFF (Rarest-First)"
    ),
    BOOST_TRACKERS(
        title = "Boost Public Trackers & Re-announce",
        whatItDoes = "Injects verified fast public trackers and forces an immediate re-announce on active torrents.",
        whyItMatters = "Helps stalled or low-seed torrents discover more peers quickly.",
        recommended = "Tap if speed stalls"
    ),
    SPEED_LIMITS(
        title = "Global Speed Limits",
        whatItDoes = "Sets an optional ceiling (KB/s) on built-in engine download and upload speeds (0 = unlimited).",
        whyItMatters = "Useful when sharing Wi-Fi with video calls or streaming.",
        recommended = "Unlimited (0)"
    ),
    SPEED_LOG_RECORDER(
        title = "Download & Speed Log Recorder",
        whatItDoes = "Tracks peak download/upload speeds, session averages, and per-torrent speed history across Sequential and Traditional profiles.",
        whyItMatters = "Helps compare speeds between profiles and verify optimizations actually worked.",
        recommended = "View anytime"
    ),
    TERABOX_FILE_LIMIT(
        title = "TeraBox 3.95 GB Limit & Quarantine",
        whatItDoes = "Flags files over TeraBox's 3.95 GB single-file cap so they don't fail endlessly, and quarantines any file that fails upload 3 times in a row so it never jams the conveyor.",
        whyItMatters = "Keeps healthy episodes flowing; quarantined files can be retried with 1 tap.",
        recommended = "Retry after checking connection"
    ),

    // --- Transfers & Sync ---
    FOLDER_COMPARE_SYNC(
        title = "Folder Compare & Sync",
        whatItDoes = "Compares two mounted drive folders side by side and uploads only missing or newer files.",
        whyItMatters = "Fast way to mirror backups or move folders between cloud drives without duplicates.",
        recommended = "Use between mounted drives"
    ),
    TRANSFER_QUEUE(
        title = "Transfer Queue",
        whatItDoes = "Lists active, queued, finished, and failed cloud uploads/downloads/moves with retry and cancel actions.",
        whyItMatters = "Gives full visibility into every byte moving between your device and mounted drives.",
        recommended = "Clear finished occasionally"
    ),

    // --- Settings & Stability ---
    DEVICE_HEALTH(
        title = "Device Health & RAM Guard",
        whatItDoes = "Monitors available RAM, CPU tier, and free storage on your phone so engine peer limits automatically adapt under pressure.",
        whyItMatters = "On 3 GB RAM phones (like TECNO-LC7), stepping peers down to 160 under 220 MB free RAM prevents sudden app crashes.",
        recommended = "Automatic protection"
    ),
    SANDBOX_CAP_SLIDER(
        title = "Staging & Sandbox Cap (0.5 GB steps)",
        whatItDoes = "Controls maximum temporary storage allowed for the shared torrent sandbox before auto-pausing downloads (applies to both Sequential and Traditional profiles).",
        whyItMatters = "Default 6.5 GB leaves ~3.5 GB breathing room on a 10 GB free phone so Android stays responsive.",
        recommended = "6.5 GB on ~10 GB free"
    ),
    CLEAR_SANDBOX_TEMP(
        title = "Clear Sandbox Temp",
        whatItDoes = "Removes leftover orphaned temporary files from the built-in torrent sandbox while leaving active uploads and verified cloud files untouched.",
        whyItMatters = "Reclaims space instantly if a torrent was canceled midway.",
        recommended = "Run if space looks stuck"
    ),
    SUBTITLES_LAST(
        title = "Download Subtitles (.ass / .srt) Last",
        whatItDoes = "In Sequential mode, downloads subtitle files after main video episodes (never skipped).",
        whyItMatters = "Prioritizes getting heavy video files off your phone first.",
        recommended = "ON (Sequential)"
    ),
    SKIP_SIDECARS(
        title = "Skip .nfo / .txt Sidecars",
        whatItDoes = "Skips tiny .nfo/.txt clutter files so they don't consume extra TeraBox API calls.",
        whyItMatters = "Reduces extra API calls on torrents with dozens of text files.",
        recommended = "ON"
    ),
    SRTF_WINDOW_SLIDER(
        title = "SRTF Active Window Limit",
        whatItDoes = "Sets the maximum number of simultaneous files allowed in Sequential mode when staging usage is below 55% and files are under 1 GB (4 recommended).",
        whyItMatters = "Higher values maximize Wi-Fi throughput on multi-episode torrents; automatically narrows to 2× (55–79%) and 1× (≥80%).",
        recommended = "4 files"
    ),
    AUTO_UPLOAD_WATCHER(
        title = "WorkManager Auto-Upload Watcher",
        whatItDoes = "Periodic 15-minute backup scanner for any bound folder. Finished torrent files upload immediately via UploadScheduler as soon as they complete.",
        whyItMatters = "Zero waiting for torrent uploads, while keeping periodic backup available for other folders.",
        recommended = "Automatic for torrents"
    ),
    WAKE_LOCK(
        title = "Battery Wake-Lock",
        whatItDoes = "Keeps the CPU awake during active background downloads and uploads so Android doesn't pause transfers when the screen turns off.",
        whyItMatters = "Prevents mid-upload Wi-Fi stalls on aggressive battery-saving phones like TECNO/Infinix.",
        recommended = "ON for overnight queues"
    ),
    WIFI_ONLY(
        title = "Wi-Fi Only Remote Transfers",
        whatItDoes = "Pauses background cloud/auto-upload tasks on cellular data to protect mobile data plans.",
        whyItMatters = "Essential if your phone has a limited mobile data cap.",
        recommended = "ON if on metered data"
    ),
    AUTO_MOUNT(
        title = "Auto-Mount on Startup",
        whatItDoes = "Automatically reconnects saved drives (like T: TeraBox) when Water Drive Live opens.",
        whyItMatters = "Ensures T: stays ready in Files and for automatic torrent uploads immediately.",
        recommended = "ON"
    ),
    CONFIRM_DELETE(
        title = "Confirm Before Delete",
        whatItDoes = "Shows a confirmation prompt before deleting files or folders from mounted drives.",
        whyItMatters = "Prevents accidental deletion of cloud files.",
        recommended = "ON"
    ),
    DEFAULT_READ_ONLY(
        title = "Default Read-Only Mode",
        whatItDoes = "Protects newly added drives from edits or deletions unless you explicitly enable writing.",
        whyItMatters = "Keep OFF for drives like T: TeraBox that receive automatic uploads.",
        recommended = "OFF for upload targets"
    ),
    SAVE_CREDS_SECURELY(
        title = "Save Credentials Securely",
        whatItDoes = "Encrypts passwords, cookies, and session tokens using Android Keystore AES-256-GCM before saving locally.",
        whyItMatters = "Protects your TeraBox and cloud drive accounts even if someone reads app files.",
        recommended = "Always ON"
    ),
    THEME_MODE(
        title = "Appearance (Theme)",
        whatItDoes = "Switches between Dark Slate (default), Light Mist, or System theme.",
        whyItMatters = "Dark mode improves readability and reduces OLED/screen eye strain during night monitoring.",
        recommended = "Dark or System"
    ),
    EVENT_LOG(
        title = "In-App Event & Crash Log",
        whatItDoes = "Records crashes, Android 11 exit reasons, memory trims, torrent errors, and cloud upload confirmations so issues are easy to diagnose.",
        whyItMatters = "Lets you copy and share exact failure details if anything stops midway.",
        recommended = "Check after unexpected stops"
    ),
    CONNECTION_LOGS(
        title = "Connection Logs",
        whatItDoes = "Shows latency and success/error results from drive mount and connection tests.",
        whyItMatters = "Quickly confirms whether TeraBox, WebDAV, S3, or FTP servers are reachable.",
        recommended = "Diagnostics only"
    )
}

/**
 * Accessible (48.dp touch target) outlined (i) button that explains any feature in plain language.
 */
@Composable
fun InfoIconButton(
    topic: HelpTopic,
    modifier: Modifier = Modifier
) {
    var open by remember { mutableStateOf(false) }

    IconButton(
        onClick = { open = true },
        modifier = modifier.testTag("info_btn_${topic.name.lowercase()}")
    ) {
        Icon(
            imageVector = Icons.Outlined.Info,
            contentDescription = "Info about ${topic.title}",
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(18.dp)
        )
    }

    if (open) {
        InfoHelpDialog(topic = topic, onDismiss = { open = false })
    }
}

@Composable
fun InfoHelpDialog(
    topic: HelpTopic,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = Icons.Outlined.Info,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(22.dp)
                )
                Text(
                    text = topic.title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold
                )
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = topic.whatItDoes,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Text(
                            text = "Why it matters",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = AirAmber
                        )
                        Text(
                            text = topic.whyItMatters,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                PillBadge(
                    text = "RECOMMENDED: ${topic.recommended}",
                    containerColor = AirTeal.copy(alpha = 0.16f),
                    contentColor = AirTeal
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.testTag("info_dialog_got_it")
            ) {
                Text("Got it")
            }
        }
    )
}
