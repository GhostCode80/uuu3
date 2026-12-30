package com.example.torrent

import org.libtorrent4j.swig.address
import org.libtorrent4j.swig.error_code
import org.libtorrent4j.swig.ip_filter
import java.io.File

/**
 * Lightweight parser converting PeerGuardian (.p2p / .p2b), eMule (.dat),
 * and manual newline-separated IP/range/CIDR lists into a libtorrent4j [ip_filter].
 * Caps loaded rules cleanly to protect heap usage on <3 GB RAM devices.
 */
object IpFilterParser {
    private const val MAX_RULES = 25_000
    private val IPV4_REGEX = Regex("""\b(\d{1,3}(?:\.\d{1,3}){3})\b""")

    fun buildFilter(blocklistPath: String, manualBannedIps: String): Pair<ip_filter, Int> {
        val filter = ip_filter()
        var ruleCount = 0

        if (manualBannedIps.isNotBlank()) {
            for (rawLine in manualBannedIps.lineSequence()) {
                if (ruleCount >= MAX_RULES) break
                val line = rawLine.substringBefore('#').trim()
                if (line.isEmpty()) continue
                if (addLineRule(filter, line)) ruleCount++
            }
        }

        if (blocklistPath.isNotBlank() && ruleCount < MAX_RULES) {
            val file = File(blocklistPath)
            if (file.exists() && file.isFile && file.length() > 0L) {
                runCatching {
                    val lower = file.name.lowercase()
                    if (lower.endsWith(".p2b")) {
                        // PeerGuardian binary (.p2b) fallback: bounded 2 MB read so large files never spike heap on <3 GB RAM
                        val maxBytes = 2 * 1024 * 1024
                        val out = java.io.ByteArrayOutputStream(minOf(file.length().toInt().coerceAtLeast(1024), maxBytes))
                        val chunk = ByteArray(16 * 1024)
                        var remaining = maxBytes
                        file.inputStream().use { input ->
                            while (remaining > 0) {
                                val read = input.read(chunk, 0, minOf(chunk.size, remaining))
                                if (read <= 0) break
                                out.write(chunk, 0, read)
                                remaining -= read
                            }
                        }
                        val text = out.toByteArray().decodeToString()
                        for (line in text.lineSequence()) {
                            if (ruleCount >= MAX_RULES) break
                            if (addLineRule(filter, line)) ruleCount++
                        }
                    } else {
                        file.bufferedReader().useLines { lines ->
                            for (rawLine in lines) {
                                if (ruleCount >= MAX_RULES) break
                                val line = rawLine.trim()
                                if (line.isEmpty() || line.startsWith("#")) continue
                                if (addLineRule(filter, line)) ruleCount++
                            }
                        }
                    }
                }
            }
        }
        return filter to ruleCount
    }

    private fun addLineRule(filter: ip_filter, line: String): Boolean {
        val rangePart = if (line.contains(':')) line.substringAfterLast(':') else line
        val ips = IPV4_REGEX.findAll(rangePart).map { it.value }.toList()
        if (ips.isEmpty()) {
            // Try plain single IPv6 address
            val ec = error_code()
            val addr = address.from_string(rangePart.substringBefore('/').trim(), ec)
            if (ec.value() == 0) {
                filter.add_rule(addr, addr, 1L)
                return true
            }
            return false
        }
        val startStr = ips[0]
        val endStr = if (ips.size >= 2) ips[1] else {
            val cidrMatch = Regex("""/(\d{1,2})\b""").find(rangePart)
            if (cidrMatch != null) {
                val prefix = cidrMatch.groupValues[1].toIntOrNull()?.coerceIn(0, 32) ?: 32
                cidrEndIp(startStr, prefix) ?: startStr
            } else startStr
        }
        val ec1 = error_code()
        val ec2 = error_code()
        val startAddr = address.from_string(startStr, ec1)
        val endAddr = address.from_string(endStr, ec2)
        if (ec1.value() != 0 || ec2.value() != 0) return false
        return runCatching {
            filter.add_rule(startAddr, endAddr, 1L)
            true
        }.getOrDefault(false)
    }

    private fun cidrEndIp(ip: String, prefix: Int): String? {
        val parts = ip.split('.').mapNotNull { it.toIntOrNull() }
        if (parts.size != 4 || parts.any { it !in 0..255 }) return null
        val ipInt = (parts[0] shl 24) or (parts[1] shl 16) or (parts[2] shl 8) or parts[3]
        val mask = if (prefix == 0) 0 else (-1 shl (32 - prefix))
        val endInt = ipInt or mask.inv()
        return "${(endInt ushr 24) and 0xFF}.${(endInt ushr 16) and 0xFF}.${(endInt ushr 8) and 0xFF}.${endInt and 0xFF}"
    }
}
