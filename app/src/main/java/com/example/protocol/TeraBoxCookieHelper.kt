package com.example.protocol

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.PersistableBundle
import org.json.JSONArray
import org.json.JSONObject

data class ParsedTeraBoxCookies(
    val ndusValue: String,
    val fullHeader: String,
    val keys: List<String>,
    val detectedHost: String = "",
    val jsToken: String = "",
    val bdstoken: String = ""
) {
    val hasNdus: Boolean get() = ndusValue.length >= 8
    val hasAnySessionCookie: Boolean
        get() = hasNdus || keys.any {
            it.equals("BDUSS", true) ||
                it.equals("STOKEN", true) ||
                it.equals("ndut_fmt", true) ||
                it.equals("TSID", true) ||
                it.equals("csrfToken", true)
        }
    val ndusPair: String get() = if (ndusValue.isNotBlank()) "ndus=$ndusValue" else ""
}

data class TeraBoxSessionBundle(
    val cookieHeader: String,
    val jsToken: String = "",
    val bdstoken: String = "",
    val hostUrl: String = ""
) {
    fun encode(): String {
        if (jsToken.isBlank() && bdstoken.isBlank()) return cookieHeader.trim()
        return JSONObject().apply {
            put("cookie", cookieHeader.trim())
            if (jsToken.isNotBlank()) put("jsToken", jsToken.trim())
            if (bdstoken.isNotBlank()) put("bdstoken", bdstoken.trim())
            if (hostUrl.isNotBlank()) put("hostUrl", hostUrl.trim().trimEnd('/'))
        }.toString()
    }
}

/**
 * Universal TeraBox cookie & session extractor, merger, encoder, and secure clipboard helper.
 *
 * Supports ALL major import formats:
 * - Raw `ndus` value
 * - Standard `Cookie:` header (or full DevTools Request Headers block)
 * - Cookie-Editor JSON array / object export
 * - Netscape `cookies.txt` (tab-separated)
 * - Browser "Copy as cURL" command (extracts cookies AND mirror URL)
 * - UK Uploader 2 encrypted session bundle JSON (cookie + jsToken + bdstoken + hostUrl)
 */
object TeraBoxCookieHelper {

    /**
     * All known TeraBox regional mirrors, apex domains, and `dm.` API subdomains so
     * CookieManager captures EVERY session cookie regardless of which mirror redirected during login.
     */
    val ALL_TERABOX_HOSTS: List<String> = listOf(
        "https://www.1024terabox.com",
        "https://1024terabox.com",
        "https://dm.1024terabox.com",
        "https://www.1024tera.com",
        "https://1024tera.com",
        "https://www.terabox.com",
        "https://terabox.com",
        "https://dm.terabox.com",
        "https://www.terabox.app",
        "https://terabox.app",
        "https://www.teraboxapp.com",
        "https://teraboxapp.com",
        "https://www.dubox.com",
        "https://dubox.com",
        "https://www.mirrobox.com",
        "https://www.nephobox.com",
        "https://www.momerybox.com",
        "https://www.freeterabox.com",
        "https://www.tibibox.com",
        "https://www.4funbox.com"
    )

    val MIRROR_CHOICES: List<Pair<String, String>> = listOf(
        "https://www.1024terabox.com" to "1024terabox.com",
        "https://www.terabox.com" to "terabox.com",
        "https://www.1024tera.com" to "1024tera.com",
        "https://www.terabox.app" to "terabox.app",
        "https://www.teraboxapp.com" to "teraboxapp.com",
        "https://www.freeterabox.com" to "freeterabox.com",
        "https://www.nephobox.com" to "nephobox.com"
    )

    private val PRIORITY_KEYS = listOf(
        "ndus", "ndut_fmt", "BDUSS", "STOKEN", "browserid", "TSID",
        "csrfToken", "SBOX_CSRF_TOKEN", "PANPSC", "pcsett", "lang",
        "BIDUPSID", "BAIDUID", "PSTM", "BAIDUID_BFESS"
    )

    fun decodeSession(storedRaw: String): TeraBoxSessionBundle {
        val trimmed = storedRaw.trim()
        if (trimmed.startsWith("{")) {
            val obj = runCatching { JSONObject(trimmed) }.getOrNull()
            if (obj != null && obj.has("cookie")) {
                return TeraBoxSessionBundle(
                    cookieHeader = obj.optString("cookie").trim(),
                    jsToken = obj.optString("jsToken").trim(),
                    bdstoken = obj.optString("bdstoken").trim(),
                    hostUrl = sanitizeHost(obj.optString("hostUrl"))
                )
            }
        }
        val parsed = parse(trimmed)
        return TeraBoxSessionBundle(
            cookieHeader = parsed?.fullHeader ?: trimmed,
            jsToken = parsed?.jsToken.orEmpty(),
            bdstoken = parsed?.bdstoken.orEmpty(),
            hostUrl = parsed?.detectedHost.orEmpty()
        )
    }

    fun sanitizeHost(rawUrl: String?): String {
        val clean = rawUrl?.trim().orEmpty()
        if (clean.isBlank()) return ""
        val withScheme = if (clean.startsWith("http://", true) || clean.startsWith("https://", true)) clean else "https://$clean"
        return runCatching {
            val uri = java.net.URI(withScheme)
            val host = uri.host?.lowercase().orEmpty()
            if (host.isBlank() || host.contains(" ")) "" else "https://$host"
        }.getOrDefault("")
    }

    fun parse(rawInput: String): ParsedTeraBoxCookies? {
        val trimmed = rawInput.trim()
        if (trimmed.length < 8) return null

        val map = LinkedHashMap<String, String>()
        var detectedHost = ""
        var jsToken = ""
        var bdstoken = ""

        // 0. UK Uploader 2 Session Bundle JSON
        if (trimmed.startsWith("{")) {
            val obj = runCatching { JSONObject(trimmed) }.getOrNull()
            if (obj != null && obj.has("cookie")) {
                jsToken = obj.optString("jsToken").trim()
                bdstoken = obj.optString("bdstoken").trim()
                detectedHost = sanitizeHost(obj.optString("hostUrl"))
                val inner = obj.optString("cookie")
                parseCookiePairsInto(inner, map)
            }
        }

        // 1. Copy-as-cURL command (bash / PowerShell / cmd)
        if (map.isEmpty() && trimmed.startsWith("curl ", ignoreCase = true)) {
            Regex("""https?://([A-Za-z0-9.\-]+(?:tera|dubox|nepho|mirro|momery|tibi|4fun)[A-Za-z0-9.\-]*)""", RegexOption.IGNORE_CASE)
                .find(trimmed)?.groupValues?.get(1)?.let { host ->
                    detectedHost = "https://${host.lowercase()}"
                }
            Regex("""(?:-H|--header)\s+['"]?[Cc]ookie:\s*([^'"\r\n]+)['"]?""")
                .findAll(trimmed).forEach { match ->
                    parseCookiePairsInto(match.groupValues[1], map)
                }
            Regex("""(?:-b|--cookie)\s+['"]([^'"]+)['"]""")
                .findAll(trimmed).forEach { match ->
                    parseCookiePairsInto(match.groupValues[1], map)
                }
            Regex("""[?&]jsToken=([A-Za-z0-9%_\-]+)""").find(trimmed)?.groupValues?.get(1)?.let {
                jsToken = it
            }
            Regex("""[?&]bdstoken=([A-Za-z0-9%_\-]+)""").find(trimmed)?.groupValues?.get(1)?.let {
                bdstoken = it
            }
        }

        // 2. Cookie-Editor JSON array or object export
        if (map.isEmpty() && trimmed.startsWith("[")) {
            runCatching {
                val arr = JSONArray(trimmed)
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val name = obj.optString("name").trim()
                    val value = obj.optString("value").trim()
                    val domain = obj.optString("domain").trim().trimStart('.')
                    if (detectedHost.isBlank() && domain.contains("tera", true)) {
                        detectedHost = sanitizeHost(if (domain.startsWith("www.")) domain else "www.$domain")
                    }
                    if (name.isNotEmpty() && value.isNotEmpty() && isSafeCookieToken(name)) {
                        map[name] = value
                    }
                }
            }
        } else if (map.isEmpty() && trimmed.startsWith("{")) {
            runCatching {
                val obj = JSONObject(trimmed)
                if (obj.has("name") && obj.has("value")) {
                    val name = obj.optString("name").trim()
                    val value = obj.optString("value").trim()
                    if (name.isNotEmpty() && value.isNotEmpty() && isSafeCookieToken(name)) {
                        map[name] = value
                    }
                } else {
                    val keys = obj.keys()
                    while (keys.hasNext()) {
                        val k = keys.next().trim()
                        val v = obj.optString(k).trim()
                        if (k.isNotEmpty() && v.isNotEmpty() && isSafeCookieToken(k)) {
                            map[k] = v
                        }
                    }
                }
            }
        }

        // 3. Netscape cookies.txt (tab-separated 7 columns: domain flag path secure expires name value)
        if (map.isEmpty() && trimmed.contains('\t')) {
            trimmed.lines().forEach { line ->
                val cleanLine = line.trim()
                if (cleanLine.isEmpty() || (cleanLine.startsWith("#") && !cleanLine.startsWith("#HttpOnly_"))) return@forEach
                val cols = cleanLine.removePrefix("#HttpOnly_").split('\t')
                if (cols.size >= 7) {
                    val domain = cols[0].trim().trimStart('.')
                    val name = cols[5].trim()
                    val value = cols[6].trim()
                    if (detectedHost.isBlank() && domain.contains("tera", true)) {
                        detectedHost = sanitizeHost(if (domain.startsWith("www.")) domain else "www.$domain")
                    }
                    if (name.isNotEmpty() && value.isNotEmpty() && isSafeCookieToken(name)) {
                        map[name] = value
                    }
                }
            }
        }

        // 4. DevTools multi-line Request Headers block containing "cookie: ..."
        if (map.isEmpty() && trimmed.contains('\n') && Regex("""(?im)^cookie:\s*.+""").containsMatchIn(trimmed)) {
            Regex("""(?im)^cookie:\s*(.+)$""").findAll(trimmed).forEach { match ->
                parseCookiePairsInto(match.groupValues[1], map)
            }
            Regex("""(?im)^(?:origin|referer):\s*(https?://[^\s/]+)""").find(trimmed)?.groupValues?.get(1)?.let {
                detectedHost = sanitizeHost(it)
            }
        }

        // 5. Standard Cookie header string (e.g. "Cookie: browserid=...; ndus=...")
        if (map.isEmpty() && trimmed.contains("=")) {
            parseCookiePairsInto(trimmed, map)
        }

        // 6. Raw ndus token (single value without '=' or whitespace)
        if (map.isEmpty() && !trimmed.contains(' ') && !trimmed.contains('\n') && !trimmed.contains(';') &&
            !trimmed.startsWith("{") && !trimmed.startsWith("[") && trimmed.length >= 12
        ) {
            map["ndus"] = trimmed
        }

        if (map.isEmpty()) return null

        val ordered = orderCookies(map)
        val ndusVal = ordered["ndus"].orEmpty()
        val header = ordered.entries.joinToString("; ") { "${it.key}=${it.value}" }
        return ParsedTeraBoxCookies(
            ndusValue = ndusVal,
            fullHeader = header,
            keys = ordered.keys.toList(),
            detectedHost = detectedHost,
            jsToken = jsToken,
            bdstoken = bdstoken
        )
    }

    /**
     * Merges cookies from ANY number of sources (CookieManager across all mirrors, apex domains,
     * `dm.` subdomains, active URL, `document.cookie`, etc.) while keeping the most complete value.
     */
    fun mergeAll(sources: List<String?>): String {
        val map = LinkedHashMap<String, String>()
        sources.forEach { raw ->
            if (raw.isNullOrBlank()) return@forEach
            val cleaned = unquoteJsString(raw)
            parseCookiePairsInto(cleaned, map)
        }
        return orderCookies(map).entries.joinToString("; ") { "${it.key}=${it.value}" }
    }

    fun merge(cookieManagerHeader: String, documentCookieRaw: String?): String =
        mergeAll(listOf(cookieManagerHeader, documentCookieRaw))

    fun extractFromClipboardCandidate(raw: String?): ParsedTeraBoxCookies? {
        if (raw.isNullOrBlank()) return null
        val lower = raw.lowercase()
        val looksLikeTeraBox = lower.contains("ndus") ||
            lower.contains("ndut_fmt") ||
            lower.contains("browserid") ||
            lower.contains("bduss") ||
            lower.contains("stoken") ||
            lower.contains("terabox") ||
            lower.contains("1024tera") ||
            lower.contains("dubox")
        if (!looksLikeTeraBox) return null
        return parse(raw)
    }

    fun readClipboardText(context: Context): String? = runCatching {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return null
        if (!cm.hasPrimaryClip()) return null
        val clip = cm.primaryClip ?: return null
        if (clip.itemCount == 0) return null
        clip.getItemAt(0)?.coerceToText(context)?.toString()
    }.getOrNull()

    fun copySensitiveToClipboard(context: Context, label: String, value: String): Boolean = runCatching {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return false
        val clip = ClipData.newPlainText(label, value).apply {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                description.extras = PersistableBundle().apply {
                    putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
                }
            }
        }
        cm.setPrimaryClip(clip)
        true
    }.getOrDefault(false)

    private fun parseCookiePairsInto(raw: String, target: MutableMap<String, String>) {
        val cleaned = raw.trim()
            .removePrefix("Cookie:")
            .removePrefix("cookie:")
            .replace("\r", ";")
            .replace("\n", ";")
        cleaned.split(";").forEach { part ->
            val idx = part.indexOf('=')
            if (idx <= 0) return@forEach
            val name = part.substring(0, idx).trim()
            val value = part.substring(idx + 1).trim()
            if (name.isNotEmpty() && value.isNotEmpty() && isSafeCookieToken(name) &&
                !name.equals("path", true) && !name.equals("domain", true) &&
                !name.equals("expires", true) && !name.equals("max-age", true) &&
                !name.equals("samesite", true)
            ) {
                val existing = target[name]
                if (existing == null || value.length >= existing.length) {
                    target[name] = value
                }
            }
        }
    }

    private fun orderCookies(map: Map<String, String>): LinkedHashMap<String, String> {
        val ordered = LinkedHashMap<String, String>()
        PRIORITY_KEYS.forEach { key ->
            val match = map.entries.firstOrNull { it.key.equals(key, ignoreCase = true) }
            if (match != null) ordered[match.key] = match.value
        }
        map.forEach { (k, v) ->
            if (!ordered.containsKey(k)) ordered[k] = v
        }
        return ordered
    }

    private fun isSafeCookieToken(name: String): Boolean {
        return name.all { it.isLetterOrDigit() || it == '_' || it == '-' || it == '.' }
    }

    private fun unquoteJsString(jsResult: String?): String {
        if (jsResult.isNullOrBlank() || jsResult == "null") return ""
        val trimmed = jsResult.trim()
        if (trimmed.startsWith("\"") && trimmed.endsWith("\"")) {
            return runCatching {
                JSONArray("[$trimmed]").getString(0)
            }.getOrDefault(trimmed.trim('"'))
        }
        return trimmed
    }
}
