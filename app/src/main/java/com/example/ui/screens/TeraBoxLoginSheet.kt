package com.example.ui.screens

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Message
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.data.DriveEntity
import com.example.protocol.ParsedTeraBoxCookies
import com.example.protocol.TeraBoxCookieHelper
import com.example.protocol.TeraBoxSessionBundle
import com.example.ui.theme.AirTeal
import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject

private const val DESKTOP_CHROME_UA =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"

private const val EXTRACT_PAGE_TOKENS_JS = """
(function() {
  try {
    var html = document.documentElement ? document.documentElement.innerHTML : '';
    var js = window.jsToken || '';
    if (!js) {
      var m1 = html.match(/fn%28%22([A-Fa-f0-9]+)%22%29/);
      var m2 = html.match(/"jsToken"\s*:\s*"([^"]+)"/);
      js = (m1 && m1[1]) || (m2 && m2[1]) || '';
    }
    var bds = (window.yunData && window.yunData.bdstoken) || '';
    if (!bds) {
      var m3 = html.match(/"bdstoken"\s*:\s*"([^"]+)"/);
      bds = (m3 && m3[1]) || '';
    }
    return JSON.stringify({ c: document.cookie || '', j: js, b: bds, u: location.href || '' });
  } catch (e) {
    return JSON.stringify({ c: document.cookie || '', j: '', b: '', u: location.href || '' });
  }
})();
"""

/**
 * Complete TeraBox Login & Universal Credential Importer:
 * - Captures cookies across ALL 20 TeraBox mirrors, apex domains, `dm.` subdomains, live URL, and document.cookie
 * - Extracts `jsToken` and `bdstoken` straight from the authenticated page
 * - Supports re-logging in on an existing TeraBox drive in place
 * - Universal Paste/Import supports: raw ndus, Cookie header, Cookie-Editor JSON, Netscape cookies.txt,
 *   DevTools Request Headers, and Copy-as-cURL
 * - Includes safe WebView teardown + onRenderProcessGone recovery + STUN error filter
 */
@OptIn(ExperimentalLayoutApi::class)
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun TeraBoxLoginDialog(
    existingDrive: DriveEntity? = null,
    onAuthenticated: (accountLabel: String, sessionBundleOrCookie: String, hostUrl: String) -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    var tabIndex by remember { mutableIntStateOf(0) }
    var selectedHost by remember {
        mutableStateOf(
            TeraBoxCookieHelper.sanitizeHost(existingDrive?.hostUrl).ifBlank { TeraBoxCookieHelper.MIRROR_CHOICES.first().first }
        )
    }
    var customHost by remember { mutableStateOf(selectedHost) }
    var manualCookie by remember { mutableStateOf("") }
    var manualJsToken by remember { mutableStateOf("") }
    var manualBdstoken by remember { mutableStateOf("") }
    var showAdvanced by remember { mutableStateOf(false) }
    var accountLabel by remember { mutableStateOf(existingDrive?.name ?: "My TeraBox") }
    var loadProgress by remember { mutableIntStateOf(0) }
    var autoCopyAndMount by remember { mutableStateOf(existingDrive == null) }
    var detectedParsed by remember { mutableStateOf<ParsedTeraBoxCookies?>(null) }
    var detectedHost by remember { mutableStateOf(selectedHost) }
    var detectedJsToken by remember { mutableStateOf("") }
    var detectedBdstoken by remember { mutableStateOf("") }
    var lastAutoHandledSignature by remember { mutableStateOf("") }
    var statusNotice by remember { mutableStateOf<String?>(null) }
    var autoMountTriggered by remember { mutableStateOf(false) }
    var mainWebView by remember { mutableStateOf<WebView?>(null) }
    var popupWebView by remember { mutableStateOf<WebView?>(null) }
    var rendererCrashed by remember { mutableStateOf(false) }
    var webViewGeneration by remember { mutableIntStateOf(0) }

    val parsedManual = remember(manualCookie, manualJsToken, manualBdstoken, customHost) {
        TeraBoxCookieHelper.parse(manualCookie)?.let { p ->
            p.copy(
                jsToken = manualJsToken.trim().ifBlank { p.jsToken },
                bdstoken = manualBdstoken.trim().ifBlank { p.bdstoken },
                detectedHost = TeraBoxCookieHelper.sanitizeHost(customHost).ifBlank { p.detectedHost }
            )
        }
    }

    fun buildEncodedBundle(cookieHeader: String, js: String, bds: String, host: String): String {
        return TeraBoxSessionBundle(
            cookieHeader = cookieHeader,
            jsToken = js,
            bdstoken = bds,
            hostUrl = host
        ).encode()
    }

    fun handleCapturedSession(mergedCookies: String, host: String, js: String, bds: String) {
        val parsed = TeraBoxCookieHelper.parse(mergedCookies) ?: return
        if (!parsed.hasAnySessionCookie) return
        val cleanHost = TeraBoxCookieHelper.sanitizeHost(host).ifBlank { selectedHost }
        val finalJs = js.trim().ifBlank { detectedJsToken }
        val finalBds = bds.trim().ifBlank { detectedBdstoken }
        val enriched = parsed.copy(detectedHost = cleanHost, jsToken = finalJs, bdstoken = finalBds)

        detectedParsed = enriched
        detectedHost = cleanHost
        detectedJsToken = finalJs
        detectedBdstoken = finalBds
        manualCookie = enriched.fullHeader
        if (finalJs.isNotBlank()) manualJsToken = finalJs
        if (finalBds.isNotBlank()) manualBdstoken = finalBds
        customHost = cleanHost

        val sig = "${enriched.ndusValue}|${enriched.keys.size}|${finalJs.take(8)}|${finalBds.take(8)}"
        if (sig != lastAutoHandledSignature && enriched.hasNdus) {
            lastAutoHandledSignature = sig
            val copied = TeraBoxCookieHelper.copySensitiveToClipboard(
                context,
                "TeraBox Session Cookies",
                enriched.fullHeader
            )
            statusNotice = buildString {
                append("Captured ${enriched.keys.size} cookie(s)")
                if (finalJs.isNotBlank()) append(" + jsToken")
                if (finalBds.isNotBlank()) append(" + bdstoken")
                if (copied) append(" • Auto-copied")
            }
        }
    }

    // Aggregates cookies across ALL 20 mirrors, apex domains, `dm.` subdomains, active URL, AND JS tokens!
    fun captureAllFromWebView(cm: CookieManager, webView: WebView?) {
        val activeUrl = webView?.url.orEmpty()
        val hostCandidates = (TeraBoxCookieHelper.ALL_TERABOX_HOSTS + listOf(selectedHost, activeUrl))
            .filter { it.startsWith("http", true) }
            .distinct()

        val allCookieStrings = mutableListOf<String>()
        var hostWithNdus = ""
        for (url in hostCandidates) {
            val c = runCatching { cm.getCookie(url).orEmpty() }.getOrDefault("")
            if (c.isNotBlank()) {
                allCookieStrings.add(c)
                if (hostWithNdus.isBlank() && c.contains("ndus=") && c.substringAfter("ndus=").substringBefore(";").length >= 8) {
                    hostWithNdus = TeraBoxCookieHelper.sanitizeHost(url)
                }
            }
        }
        if (allCookieStrings.isEmpty()) return
        val combined = TeraBoxCookieHelper.mergeAll(allCookieStrings)
        if (!combined.contains("ndus=")) return
        runCatching { cm.flush() }

        val targetHost = hostWithNdus.ifBlank { TeraBoxCookieHelper.sanitizeHost(activeUrl) }.ifBlank { selectedHost }
        if (webView != null) {
            runCatching {
                webView.evaluateJavascript(EXTRACT_PAGE_TOKENS_JS) { raw ->
                    val obj = runCatching {
                        val unquoted = JSONArray("[$raw]").getString(0)
                        JSONObject(unquoted)
                    }.getOrNull()
                    val fullMerged = TeraBoxCookieHelper.mergeAll(listOf(combined, obj?.optString("c")))
                    val js = obj?.optString("j").orEmpty()
                    val bds = obj?.optString("b").orEmpty()
                    val pageHost = TeraBoxCookieHelper.sanitizeHost(obj?.optString("u")).ifBlank { targetHost }
                    handleCapturedSession(fullMerged, pageHost, js, bds)
                }
            }.onFailure {
                handleCapturedSession(combined, targetHost, "", "")
            }
        } else {
            handleCapturedSession(combined, targetHost, "", "")
        }
    }

    fun scanClipboard(overwriteExisting: Boolean) {
        if (!overwriteExisting && manualCookie.isNotBlank()) return
        val raw = TeraBoxCookieHelper.readClipboardText(context) ?: return
        val parsed = if (overwriteExisting) {
            TeraBoxCookieHelper.parse(raw)
        } else {
            TeraBoxCookieHelper.extractFromClipboardCandidate(raw)
        }
        if (parsed != null) {
            manualCookie = parsed.fullHeader
            if (parsed.jsToken.isNotBlank()) manualJsToken = parsed.jsToken
            if (parsed.bdstoken.isNotBlank()) manualBdstoken = parsed.bdstoken
            if (parsed.detectedHost.isNotBlank()) {
                selectedHost = parsed.detectedHost
                customHost = parsed.detectedHost
            }
            statusNotice = buildString {
                append(if (parsed.hasNdus) "Auto-detected ndus + ${(parsed.keys.size - 1).coerceAtLeast(0)} cookie(s)" else "Detected ${parsed.keys.size} cookie(s)")
                if (parsed.jsToken.isNotBlank()) append(" + jsToken")
                if (parsed.detectedHost.isNotBlank()) append(" on ${parsed.detectedHost.removePrefix("https://www.")}")
            }
        } else if (overwriteExisting) {
            statusNotice = "No cookie/cURL/JSON found in clipboard"
        }
    }

    LaunchedEffect(tabIndex, selectedHost, rendererCrashed) {
        if (tabIndex != 0 || rendererCrashed) return@LaunchedEffect
        val cm = CookieManager.getInstance()
        while (true) {
            captureAllFromWebView(cm, mainWebView)
            delay(1200L)
        }
    }

    LaunchedEffect(detectedParsed?.ndusValue, detectedJsToken, autoCopyAndMount) {
        val parsed = detectedParsed ?: return@LaunchedEffect
        if (autoCopyAndMount && !autoMountTriggered && tabIndex == 0 && parsed.hasNdus) {
            autoMountTriggered = true
            delay(1800L) // give a beat for jsToken/bdstoken capture to settle
            val latest = detectedParsed ?: parsed
            val encoded = buildEncodedBundle(latest.fullHeader, detectedJsToken, detectedBdstoken, detectedHost)
            onAuthenticated(accountLabel.ifBlank { "My TeraBox" }, encoded, detectedHost)
        }
    }

    LaunchedEffect(tabIndex) {
        if (tabIndex == 1) {
            safeDestroyWebView(popupWebView)
            popupWebView = null
            safeDestroyWebView(mainWebView)
            mainWebView = null
            scanClipboard(overwriteExisting = false)
        }
    }

    DisposableEffect(lifecycleOwner, tabIndex) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME && tabIndex == 1) {
                scanClipboard(overwriteExisting = false)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    DisposableEffect(Unit) {
        onDispose {
            safeDestroyWebView(popupWebView)
            popupWebView = null
            safeDestroyWebView(mainWebView)
            mainWebView = null
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)
    ) {
        Surface(
            color = MaterialTheme.colorScheme.background,
            modifier = Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                Surface(color = MaterialTheme.colorScheme.surface, tonalElevation = 2.dp, modifier = Modifier.fillMaxWidth()) {
                    Column {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            IconButton(onClick = onDismiss) { Icon(Icons.Filled.Close, contentDescription = "Close") }
                            Column(modifier = Modifier.weight(1f)) {
                                Text(if (existingDrive != null) "Refresh TeraBox Session" else "TeraBox Login", style = MaterialTheme.typography.titleMedium)
                                Text(
                                    "Captures ALL cookies across 20 mirrors + jsToken",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            if (tabIndex == 0 && detectedParsed == null) {
                                IconButton(onClick = { mainWebView?.reload() }) {
                                    Icon(Icons.Filled.Refresh, contentDescription = "Reload login page")
                                }
                            }
                            detectedParsed?.let { parsed ->
                                Button(
                                    onClick = {
                                        val encoded = buildEncodedBundle(parsed.fullHeader, detectedJsToken, detectedBdstoken, detectedHost)
                                        onAuthenticated(accountLabel.ifBlank { "My TeraBox" }, encoded, detectedHost)
                                    },
                                    modifier = Modifier.padding(end = 6.dp).testTag("terabox_header_mount_button")
                                ) {
                                    Icon(Icons.Filled.CheckCircle, null, Modifier.size(16.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text(if (existingDrive != null) "Update" else "Mount T:")
                                }
                            }
                        }

                        PrimaryTabRow(selectedTabIndex = tabIndex) {
                            Tab(
                                selected = tabIndex == 0,
                                onClick = { tabIndex = 0 },
                                text = { Text("Web Login") },
                                icon = { Icon(Icons.Filled.Language, null, Modifier.size(18.dp)) }
                            )
                            Tab(
                                selected = tabIndex == 1,
                                onClick = { tabIndex = 1 },
                                text = { Text("Import / Paste") },
                                icon = { Icon(Icons.Filled.Key, null, Modifier.size(18.dp)) }
                            )
                        }

                        if (tabIndex == 0) {
                            Row(
                                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 6.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                FilterChip(
                                    selected = autoCopyAndMount,
                                    onClick = { autoCopyAndMount = !autoCopyAndMount },
                                    leadingIcon = { Icon(Icons.Filled.AutoAwesome, null, Modifier.size(16.dp)) },
                                    label = { Text("Auto-copy & mount", style = MaterialTheme.typography.labelSmall) },
                                    modifier = Modifier.testTag("terabox_auto_capture_chip")
                                )
                                TeraBoxCookieHelper.MIRROR_CHOICES.forEach { (host, label) ->
                                    FilterChip(
                                        selected = selectedHost == host,
                                        onClick = {
                                            selectedHost = host
                                            customHost = host
                                            mainWebView?.loadUrl("$host/main?category=all")
                                        },
                                        label = { Text(label, style = MaterialTheme.typography.labelSmall) }
                                    )
                                }
                            }
                            if (loadProgress in 1..99) {
                                LinearProgressIndicator(progress = { loadProgress / 100f }, modifier = Modifier.fillMaxWidth())
                            }
                        }
                    }
                }

                if (tabIndex == 0) {
                    detectedParsed?.let { parsed ->
                        CapturedSessionBanner(
                            host = detectedHost,
                            parsed = parsed,
                            autoMounting = autoCopyAndMount && autoMountTriggered,
                            notice = statusNotice,
                            onCopyNdus = {
                                val ok = TeraBoxCookieHelper.copySensitiveToClipboard(context, "TeraBox ndus", parsed.ndusPair)
                                statusNotice = if (ok) "Copied ndus cookie" else "Copy failed"
                            },
                            onCopyAll = {
                                val ok = TeraBoxCookieHelper.copySensitiveToClipboard(context, "TeraBox Cookies", parsed.fullHeader)
                                statusNotice = if (ok) "Copied all ${parsed.keys.size} cookies" else "Copy failed"
                            },
                            onCopyBundle = {
                                val bundle = buildEncodedBundle(parsed.fullHeader, detectedJsToken, detectedBdstoken, detectedHost)
                                val ok = TeraBoxCookieHelper.copySensitiveToClipboard(context, "TeraBox Session Bundle", bundle)
                                statusNotice = if (ok) "Copied full session bundle JSON" else "Copy failed"
                            }
                        )
                    }

                    Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                        if (rendererCrashed) {
                            RendererRecoveryCard(
                                host = selectedHost,
                                onRetry = {
                                    safeDestroyWebView(popupWebView); popupWebView = null
                                    safeDestroyWebView(mainWebView); mainWebView = null
                                    rendererCrashed = false
                                    webViewGeneration += 1
                                },
                                onOpenChrome = {
                                    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("$selectedHost/main?category=all")))
                                    tabIndex = 1
                                },
                                onPasteCookie = { tabIndex = 1 }
                            )
                        } else {
                            androidx.compose.runtime.key(webViewGeneration) {
                                AndroidView(
                                    modifier = Modifier.fillMaxSize(),
                                    factory = { ctx ->
                                        WebView(ctx).apply {
                                            layoutParams = ViewGroup.LayoutParams(
                                                ViewGroup.LayoutParams.MATCH_PARENT,
                                                ViewGroup.LayoutParams.MATCH_PARENT
                                            )
                                            val cm = CookieManager.getInstance()
                                            cm.setAcceptCookie(true)
                                            cm.setAcceptThirdPartyCookies(this, true)
                                            configureDesktopWebView(this)

                                            webChromeClient = object : WebChromeClient() {
                                                override fun onProgressChanged(view: WebView?, newProgress: Int) {
                                                    loadProgress = newProgress
                                                }

                                                override fun onCreateWindow(
                                                    view: WebView?,
                                                    isDialog: Boolean,
                                                    isUserGesture: Boolean,
                                                    resultMsg: Message?
                                                ): Boolean {
                                                    if (rendererCrashed) return false
                                                    val popup = WebView(ctx).apply {
                                                        layoutParams = ViewGroup.LayoutParams(
                                                            ViewGroup.LayoutParams.MATCH_PARENT,
                                                            ViewGroup.LayoutParams.MATCH_PARENT
                                                        )
                                                        cm.setAcceptThirdPartyCookies(this, true)
                                                        configureDesktopWebView(this)
                                                        webChromeClient = object : WebChromeClient() {
                                                            override fun onCloseWindow(window: WebView?) {
                                                                val target = popupWebView
                                                                popupWebView = null
                                                                safeDestroyWebView(target ?: window)
                                                            }
                                                        }
                                                        webViewClient = object : WebViewClient() {
                                                            override fun onPageStarted(w: WebView?, url: String?, favicon: Bitmap?) {
                                                                super.onPageStarted(w, url, favicon)
                                                                if (url?.contains("tera", true) == true) w?.let(::stripInvalidStunServers)
                                                            }

                                                            override fun shouldOverrideUrlLoading(w: WebView?, req: WebResourceRequest?): Boolean = false

                                                            override fun onRenderProcessGone(w: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                                                                popupWebView = null
                                                                safeDestroyWebView(w)
                                                                return true
                                                            }
                                                        }
                                                    }
                                                    safeDestroyWebView(popupWebView)
                                                    popupWebView = popup
                                                    val transport = resultMsg?.obj as? WebView.WebViewTransport
                                                    transport?.webView = popup
                                                    resultMsg?.sendToTarget()
                                                    return true
                                                }
                                            }

                                            webViewClient = object : WebViewClient() {
                                                override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                                                    super.onPageStarted(view, url, favicon)
                                                    if (url?.contains("tera", true) == true) view?.let(::stripInvalidStunServers)
                                                }

                                                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                                                    val url = request?.url?.toString().orEmpty()
                                                    if (url.startsWith("market://") || url.startsWith("intent://") || url.contains("play.google.com/store")) {
                                                        return true
                                                    }
                                                    return false
                                                }

                                                override fun onPageFinished(view: WebView?, url: String?) {
                                                    super.onPageFinished(view, url)
                                                    captureAllFromWebView(cm, view)
                                                }

                                                override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                                                    safeDestroyWebView(popupWebView); popupWebView = null
                                                    mainWebView = null
                                                    safeDestroyWebView(view)
                                                    rendererCrashed = true
                                                    return true
                                                }
                                            }

                                            mainWebView = this
                                            loadUrl("$selectedHost/main?category=all")
                                        }
                                    },
                                    onRelease = { view ->
                                        if (mainWebView === view) mainWebView = null
                                        safeDestroyWebView(view)
                                    }
                                )
                            }
                        }

                        popupWebView?.let { pop ->
                            Surface(
                                color = MaterialTheme.colorScheme.surface,
                                shadowElevation = 8.dp,
                                modifier = Modifier.fillMaxSize().padding(8.dp),
                                shape = RoundedCornerShape(16.dp)
                            ) {
                                Column(modifier = Modifier.fillMaxSize()) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween
                                    ) {
                                        Text("Sign-in window", style = MaterialTheme.typography.titleSmall)
                                        IconButton(onClick = {
                                            popupWebView = null
                                            safeDestroyWebView(pop)
                                        }) { Icon(Icons.Filled.Close, contentDescription = "Close popup") }
                                    }
                                    AndroidView(
                                        modifier = Modifier.weight(1f).fillMaxWidth(),
                                        factory = { pop },
                                        onRelease = { safeDestroyWebView(it) }
                                    )
                                }
                            }
                        }
                    }
                } else {
                    Column(
                        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = "Paste ANY format: raw ndus, full Cookie header, Copy as cURL, Cookie-Editor JSON, Netscape cookies.txt, or DevTools Request Headers. All cookies + mirror URL + jsToken are auto-extracted.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(14.dp)
                            )
                        }

                        statusNotice?.let { msg ->
                            Surface(color = AirTeal.copy(alpha = 0.14f), shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth()) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Icon(Icons.Filled.CheckCircle, null, tint = AirTeal, modifier = Modifier.size(16.dp))
                                    Text(msg, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurface)
                                }
                            }
                        }

                        Row(modifier = Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            TeraBoxCookieHelper.MIRROR_CHOICES.forEach { (host, label) ->
                                FilterChip(
                                    selected = selectedHost == host,
                                    onClick = { selectedHost = host; customHost = host },
                                    label = { Text(label) }
                                )
                            }
                        }

                        OutlinedTextField(
                            value = accountLabel,
                            onValueChange = { accountLabel = it },
                            label = { Text("Drive Label") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )

                        OutlinedTextField(
                            value = manualCookie,
                            onValueChange = { manualCookie = it; statusNotice = null },
                            label = { Text("ndus, Cookie header, cURL, JSON, or cookies.txt") },
                            placeholder = { Text("curl 'https://www.1024terabox.com/...' -H 'Cookie: ...'") },
                            maxLines = 6,
                            modifier = Modifier.fillMaxWidth().testTag("terabox_cookie_input")
                        )

                        FilterChip(
                            selected = showAdvanced,
                            onClick = { showAdvanced = !showAdvanced },
                            label = { Text(if (showAdvanced) "Hide Advanced (Mirror / jsToken / bdstoken)" else "Advanced: Mirror / jsToken / bdstoken") }
                        )

                        if (showAdvanced) {
                            OutlinedTextField(
                                value = customHost,
                                onValueChange = { customHost = it },
                                label = { Text("Mirror Host URL") },
                                placeholder = { Text("https://www.1024terabox.com") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                            OutlinedTextField(
                                value = manualJsToken,
                                onValueChange = { manualJsToken = it },
                                label = { Text("jsToken (optional)") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                            OutlinedTextField(
                                value = manualBdstoken,
                                onValueChange = { manualBdstoken = it },
                                label = { Text("bdstoken (optional)") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                        }

                        parsedManual?.let { parsed ->
                            Surface(color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f), shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth()) {
                                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Text(
                                        text = if (parsed.hasNdus) "Extracted ${parsed.keys.size} cookie(s) — ready to mount"
                                        else if (parsed.hasAnySessionCookie) "Found ${parsed.keys.size} session cookie(s) (add ndus for best API access)"
                                        else "Detected ${parsed.keys.size} cookie(s) — missing ndus",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = if (parsed.hasNdus) AirTeal else MaterialTheme.colorScheme.error
                                    )
                                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                        parsed.keys.forEach { key ->
                                            val highlight = key.equals("ndus", true) || key.equals("ndut_fmt", true) || key.equals("browserid", true) || key.equals("BDUSS", true)
                                            Surface(
                                                color = if (highlight) AirTeal.copy(alpha = 0.22f) else MaterialTheme.colorScheme.secondaryContainer,
                                                shape = RoundedCornerShape(8.dp)
                                            ) {
                                                Text(key, style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp))
                                            }
                                        }
                                        if (parsed.jsToken.isNotBlank()) {
                                            Surface(color = MaterialTheme.colorScheme.primary.copy(alpha = 0.2f), shape = RoundedCornerShape(8.dp)) {
                                                Text("jsToken", style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp))
                                            }
                                        }
                                        if (parsed.bdstoken.isNotBlank()) {
                                            Surface(color = MaterialTheme.colorScheme.primary.copy(alpha = 0.2f), shape = RoundedCornerShape(8.dp)) {
                                                Text("bdstoken", style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp))
                                            }
                                        }
                                    }
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                                        OutlinedButton(
                                            onClick = {
                                                val ok = TeraBoxCookieHelper.copySensitiveToClipboard(context, "TeraBox ndus", parsed.ndusPair)
                                                statusNotice = if (ok) "Copied ndus cookie" else "Copy failed"
                                            },
                                            enabled = parsed.hasNdus,
                                            modifier = Modifier.weight(1f).testTag("terabox_copy_ndus_button")
                                        ) {
                                            Icon(Icons.Filled.ContentCopy, null, Modifier.size(16.dp))
                                            Spacer(Modifier.width(6.dp))
                                            Text("Copy ndus")
                                        }
                                        OutlinedButton(
                                            onClick = {
                                                val ok = TeraBoxCookieHelper.copySensitiveToClipboard(context, "TeraBox Cookies", parsed.fullHeader)
                                                statusNotice = if (ok) "Copied all ${parsed.keys.size} cookies" else "Copy failed"
                                            },
                                            modifier = Modifier.weight(1f).testTag("terabox_copy_all_button")
                                        ) {
                                            Icon(Icons.Filled.ContentCopy, null, Modifier.size(16.dp))
                                            Spacer(Modifier.width(6.dp))
                                            Text("Copy All")
                                        }
                                    }
                                }
                            }
                        }

                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                            OutlinedButton(
                                onClick = { scanClipboard(overwriteExisting = true) },
                                modifier = Modifier.weight(1f).testTag("terabox_smart_paste_button")
                            ) {
                                Icon(Icons.Filled.ContentPaste, null, Modifier.size(16.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Smart Paste")
                            }
                            OutlinedButton(
                                onClick = {
                                    val host = TeraBoxCookieHelper.sanitizeHost(customHost).ifBlank { selectedHost }
                                    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("$host/main?category=all")))
                                },
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(Icons.AutoMirrored.Filled.OpenInNew, null, Modifier.size(16.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Open Chrome")
                            }
                        }

                        Button(
                            onClick = {
                                val host = TeraBoxCookieHelper.sanitizeHost(customHost).ifBlank { selectedHost }
                                val encoded = buildEncodedBundle(
                                    cookieHeader = parsedManual?.fullHeader ?: manualCookie.trim(),
                                    js = parsedManual?.jsToken ?: manualJsToken.trim(),
                                    bds = parsedManual?.bdstoken ?: manualBdstoken.trim(),
                                    host = host
                                )
                                onAuthenticated(accountLabel.ifBlank { "My TeraBox" }, encoded, host)
                            },
                            enabled = parsedManual?.hasAnySessionCookie == true || manualCookie.trim().length >= 8,
                            modifier = Modifier.fillMaxWidth().testTag("terabox_connect_button")
                        ) {
                            Icon(Icons.Filled.CheckCircle, null, Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text(if (existingDrive != null) "Update TeraBox Session" else "Mount T:")
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CapturedSessionBanner(
    host: String,
    parsed: ParsedTeraBoxCookies,
    autoMounting: Boolean,
    notice: String?,
    onCopyNdus: () -> Unit,
    onCopyAll: () -> Unit,
    onCopyBundle: () -> Unit
) {
    Surface(color = AirTeal.copy(alpha = 0.14f), modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(Icons.Filled.CheckCircle, null, tint = AirTeal, modifier = Modifier.size(18.dp))
                Text(
                    text = buildString {
                        append(notice ?: "Signed in on ${host.removePrefix("https://www.")}")
                        if (autoMounting) append(" • Mounting T:…")
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                parsed.keys.forEach { key ->
                    val highlight = key.equals("ndus", true) || key.equals("ndut_fmt", true) || key.equals("browserid", true)
                    Surface(
                        color = if (highlight) AirTeal.copy(alpha = 0.28f) else MaterialTheme.colorScheme.surface.copy(alpha = 0.7f),
                        shape = RoundedCornerShape(8.dp)
                    ) {
                        Text(key, style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp))
                    }
                }
                if (parsed.jsToken.isNotBlank()) {
                    Surface(color = MaterialTheme.colorScheme.primary.copy(alpha = 0.25f), shape = RoundedCornerShape(8.dp)) {
                        Text("jsToken", style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp))
                    }
                }
                if (parsed.bdstoken.isNotBlank()) {
                    Surface(color = MaterialTheme.colorScheme.primary.copy(alpha = 0.25f), shape = RoundedCornerShape(8.dp)) {
                        Text("bdstoken", style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp))
                    }
                }
            }
            Row(modifier = Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onCopyNdus, modifier = Modifier.testTag("terabox_banner_copy_ndus")) {
                    Icon(Icons.Filled.ContentCopy, null, Modifier.size(14.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Copy ndus", style = MaterialTheme.typography.labelSmall)
                }
                OutlinedButton(onClick = onCopyAll, modifier = Modifier.testTag("terabox_banner_copy_all")) {
                    Icon(Icons.Filled.ContentCopy, null, Modifier.size(14.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Copy All", style = MaterialTheme.typography.labelSmall)
                }
                OutlinedButton(onClick = onCopyBundle, modifier = Modifier.testTag("terabox_banner_copy_bundle")) {
                    Icon(Icons.Filled.ContentCopy, null, Modifier.size(14.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Copy Bundle", style = MaterialTheme.typography.labelSmall)
                }
            }
        }
    }
}

@Composable
private fun RendererRecoveryCard(
    host: String,
    onRetry: () -> Unit,
    onOpenChrome: () -> Unit,
    onPasteCookie: () -> Unit
) {
    Box(modifier = Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
        Surface(color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f), shape = RoundedCornerShape(20.dp), modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(Icons.Filled.WarningAmber, contentDescription = null, tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(36.dp))
                Text("Embedded login page stopped responding", style = MaterialTheme.typography.titleMedium)
                Text(
                    "TeraBox's heavy desktop site ran out of WebView memory. You can retry, or sign in via Chrome (${host.removePrefix("https://www.")}) and copy your cookies / cURL — Water Drive Live will auto-detect everything.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Button(onClick = onOpenChrome, modifier = Modifier.fillMaxWidth().testTag("terabox_recovery_chrome_button")) {
                    Icon(Icons.AutoMirrored.Filled.OpenInNew, null, Modifier.size(16.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Sign In Using Chrome")
                }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                    OutlinedButton(onClick = onRetry, modifier = Modifier.weight(1f).testTag("terabox_recovery_retry_button")) {
                        Icon(Icons.Filled.Refresh, null, Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Retry")
                    }
                    OutlinedButton(onClick = onPasteCookie, modifier = Modifier.weight(1f).testTag("terabox_recovery_paste_button")) {
                        Icon(Icons.Filled.Key, null, Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Import")
                    }
                }
            }
        }
    }
}

private fun safeDestroyWebView(webView: WebView?) {
    if (webView == null || webView.tag == "destroyed") return
    webView.tag = "destroyed"
    runCatching {
        webView.stopLoading()
        webView.onPause()
        webView.webChromeClient = null
        webView.webViewClient = WebViewClient()
        (webView.parent as? ViewGroup)?.removeView(webView)
        webView.removeAllViews()
        webView.post { runCatching { webView.destroy() } }
    }
}

@SuppressLint("SetJavaScriptEnabled")
private fun configureDesktopWebView(webView: WebView) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        runCatching { webView.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, true) }
    }
    webView.settings.apply {
        javaScriptEnabled = true
        domStorageEnabled = true
        useWideViewPort = true
        loadWithOverviewMode = true
        setSupportZoom(true)
        builtInZoomControls = true
        displayZoomControls = false
        mediaPlaybackRequiresUserGesture = true
        cacheMode = WebSettings.LOAD_DEFAULT
        userAgentString = DESKTOP_CHROME_UA
        setSupportMultipleWindows(true)
        javaScriptCanOpenWindowsAutomatically = true
        mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
    }
}

private const val STRIP_BROKEN_STUN_JS = """
(function() {
  try {
    if (window.__tbStunPatched) return;
    window.__tbStunPatched = true;
    ['RTCPeerConnection', 'webkitRTCPeerConnection'].forEach(function(name) {
      var Orig = window[name];
      if (!Orig) return;
      function Patched(config, constraints) {
        if (config && Array.isArray(config.iceServers)) {
          var cleanServers = config.iceServers.map(function(srv) {
            if (!srv || !srv.urls) return srv;
            var urls = Array.isArray(srv.urls) ? srv.urls : [srv.urls];
            var filtered = urls.filter(function(u) {
              return String(u).indexOf('mozilla1.com') === -1;
            });
            return Object.assign({}, srv, { urls: filtered });
          }).filter(function(srv) {
            if (!srv || !srv.urls) return true;
            return Array.isArray(srv.urls) ? srv.urls.length > 0 : String(srv.urls).length > 0;
          });
          config = Object.assign({}, config, { iceServers: cleanServers });
        }
        return new Orig(config, constraints);
      }
      Patched.prototype = Orig.prototype;
      Object.setPrototypeOf(Patched, Orig);
      window[name] = Patched;
    });
  } catch (e) {}
})();
"""

private fun stripInvalidStunServers(webView: WebView) {
    runCatching { webView.evaluateJavascript(STRIP_BROKEN_STUN_JS, null) }
}
