package com.example.torrent

import okhttp3.OkHttpClient
import okhttp3.Request
import org.libtorrent4j.AnnounceEntry
import org.libtorrent4j.TorrentHandle
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * Curated fast, reliable public BitTorrent trackers & DHT bootstrap routers
 * plus helpers to download remote HTTP/HTTPS .torrent files.
 */
object TorrentTrackers {
    private const val MAX_TORRENT_BYTES = 25 * 1024 * 1024

    val DHT_BOOTSTRAP_NODES: String = listOf(
        "router.bittorrent.com:6881",
        "router.utorrent.com:6881",
        "dht.transmissionbt.com:6881",
        "dht.aelitis.com:6881",
        "router.silotis.us:6881"
    ).joinToString(",")

    val FAST_PUBLIC_TRACKERS: List<String> = listOf(
        "udp://tracker.opentrackr.org:1337/announce",
        "udp://open.stealth.si:80/announce",
        "udp://tracker.torrent.eu.org:451/announce",
        "udp://exodus.desync.com:6969/announce",
        "udp://open.demonii.com:1337/announce",
        "udp://tracker.openbittorrent.com:6969/announce",
        "udp://tracker.dler.org:6969/announce",
        "udp://explodie.org:6969/announce",
        "udp://tracker.tiny-vps.com:6969/announce",
        "udp://tracker.filemail.com:6969/announce",
        "udp://bt1.archive.org:6969/announce",
        "udp://bt2.archive.org:6969/announce",
        "https://tracker.tamersunion.org:443/announce",
        "https://tracker.gbitt.info:443/announce",
        "https://tracker.nanoha.org:443/announce"
    )

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    fun isRemoteTorrentUrl(input: String): Boolean {
        val trimmed = input.trim().lowercase()
        return trimmed.startsWith("http://") || trimmed.startsWith("https://")
    }

    fun appendDefaultTrackers(magnetUri: String): String {
        val existingLower = magnetUri.lowercase()
        val sb = StringBuilder(magnetUri.trim())
        FAST_PUBLIC_TRACKERS.forEach { tr ->
            val encoded = URLEncoder.encode(tr, "UTF-8")
            if (!existingLower.contains(encoded.lowercase()) && !existingLower.contains(tr.lowercase())) {
                sb.append("&tr=").append(encoded)
            }
        }
        return sb.toString()
    }

    /**
     * Injects any missing fast public trackers into an active TorrentHandle
     * and forces an immediate re-announce to wake up peer discovery.
     */
    fun boostHandle(handle: TorrentHandle): Int {
        if (!handle.isValid) return 0
        val existing = runCatching {
            handle.trackers().map { it.url().trim().lowercase() }.toSet()
        }.getOrDefault(emptySet())

        var added = 0
        FAST_PUBLIC_TRACKERS.forEachIndexed { idx, url ->
            if (url.lowercase() !in existing) {
                runCatching {
                    val entry = AnnounceEntry(url)
                    entry.tier((idx / 3).toShort())
                    handle.addTracker(entry)
                    added++
                }
            }
        }
        runCatching { handle.forceReannounce(0, -1) }
        return added
    }

    fun downloadRemoteTorrent(url: String): ByteArray {
        val req = Request.Builder()
            .url(url.trim())
            .header("User-Agent", "WaterDriveLive/1.0")
            .get()
            .build()
        httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IllegalStateException("Failed to fetch .torrent URL (HTTP ${resp.code})")
            }
            val bytes = resp.body?.bytes() ?: throw IllegalStateException("Empty .torrent response")
            if (bytes.isEmpty()) throw IllegalStateException("Downloaded .torrent file is empty")
            if (bytes.size > MAX_TORRENT_BYTES) throw IllegalStateException("Remote .torrent exceeds 25 MB limit")
            return bytes
        }
    }
}
