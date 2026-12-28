package com.example.ui.screens

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.example.data.CredentialVault
import com.example.data.DriveEntity
import com.example.protocol.TeraBoxCookieHelper

private const val TB_BROWSER_UA =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"

/**
 * Built-in authenticated TeraBox Web Folder Browser:
 * Injects every saved session cookie into CookieManager and opens the live desktop web file manager.
 * Guarantees full folder access, uploads, downloads, and captcha verification even when TeraBox's
 * unofficial JSON API blocks or challenges direct REST calls.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun TeraBoxWebBrowserDialog(
    drive: DriveEntity,
    onSessionRefreshed: (cookieHeader: String, jsToken: String, bdstoken: String, hostUrl: String) -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val initialHost = remember(drive.hostUrl) {
        TeraBoxCookieHelper.sanitizeHost(drive.hostUrl).ifBlank { "https://www.1024terabox.com" }
    }
    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    var progress by remember { mutableIntStateOf(0) }
    var rendererCrashed by remember { mutableStateOf(false) }
    var fileUploadCallback by remember { mutableStateOf<ValueCallback<Array<Uri>>?>(null) }

    val uploadPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        fileUploadCallback?.onReceiveValue(if (uris.isNotEmpty()) uris.toTypedArray() else null)
        fileUploadCallback = null
    }

    // Seed CookieManager with saved cookies across ALL TeraBox mirrors before opening
    remember(drive.id) {
        val cm = CookieManager.getInstance()
        cm.setAcceptCookie(true)
        val raw = CredentialVault.decrypt(drive.encryptedPassword)
        val bundle = TeraBoxCookieHelper.decodeSession(raw)
        val targets = (TeraBoxCookieHelper.ALL_TERABOX_HOSTS + initialHost).distinct()
        bundle.cookieHeader.split(";").map { it.trim() }.filter { it.contains("=") }.forEach { pair ->
            targets.forEach { host ->
                runCatching { cm.setCookie(host, "$pair; Path=/; Secure") }
            }
        }
        runCatching { cm.flush() }
        true
    }

    DisposableEffect(Unit) {
        onDispose {
            fileUploadCallback?.onReceiveValue(null)
            fileUploadCallback = null
            safeDestroyTeraBrowser(webViewRef)
            webViewRef = null
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)
    ) {
        Surface(
            color = MaterialTheme.colorScheme.background,
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                Surface(color = MaterialTheme.colorScheme.surface, tonalElevation = 2.dp, modifier = Modifier.fillMaxWidth()) {
                    Column {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            IconButton(onClick = onDismiss) {
                                Icon(Icons.Filled.Close, contentDescription = "Close browser")
                            }
                            Column(modifier = Modifier.weight(1f)) {
                                Text(drive.name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(
                                    "Web Cloud Browser • ${initialHost.removePrefix("https://www.")}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            IconButton(onClick = { webViewRef?.reload() }) {
                                Icon(Icons.Filled.Refresh, contentDescription = "Reload")
                            }
                            IconButton(onClick = {
                                val target = webViewRef?.url ?: "$initialHost/main?category=all"
                                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(target)))
                            }) {
                                Icon(Icons.AutoMirrored.Filled.OpenInNew, contentDescription = "Open in Chrome")
                            }
                        }
                        if (progress in 1..99) {
                            LinearProgressIndicator(progress = { progress / 100f }, modifier = Modifier.fillMaxWidth())
                        }
                    }
                }

                if (rendererCrashed) {
                    Box(modifier = Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                        Column(verticalArrangement = Arrangement.spacedBy(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                            Text("Web browser stopped responding", style = MaterialTheme.typography.titleMedium)
                            Text(
                                "TeraBox's heavy desktop site ran out of WebView memory. Open it directly in Chrome instead.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Button(onClick = {
                                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("$initialHost/main?category=all")))
                            }) {
                                Icon(Icons.AutoMirrored.Filled.OpenInNew, null, Modifier.size(16.dp))
                                Spacer(Modifier.width(8.dp))
                                Text("Open in Chrome")
                            }
                        }
                    }
                } else {
                    AndroidView(
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                        factory = { ctx ->
                            WebView(ctx).apply {
                                layoutParams = ViewGroup.LayoutParams(
                                    ViewGroup.LayoutParams.MATCH_PARENT,
                                    ViewGroup.LayoutParams.MATCH_PARENT
                                )
                                val cm = CookieManager.getInstance()
                                cm.setAcceptCookie(true)
                                cm.setAcceptThirdPartyCookies(this, true)
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                                    runCatching { setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, true) }
                                }
                                settings.apply {
                                    javaScriptEnabled = true
                                    domStorageEnabled = true
                                    useWideViewPort = true
                                    loadWithOverviewMode = true
                                    setSupportZoom(true)
                                    builtInZoomControls = true
                                    displayZoomControls = false
                                    mediaPlaybackRequiresUserGesture = true
                                    userAgentString = TB_BROWSER_UA
                                    mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                                }
                                webChromeClient = object : WebChromeClient() {
                                    override fun onProgressChanged(view: WebView?, newProgress: Int) {
                                        progress = newProgress
                                    }

                                    override fun onShowFileChooser(
                                        webView: WebView?,
                                        filePathCallback: ValueCallback<Array<Uri>>?,
                                        fileChooserParams: FileChooserParams?
                                    ): Boolean {
                                        fileUploadCallback?.onReceiveValue(null)
                                        fileUploadCallback = filePathCallback
                                        uploadPicker.launch(arrayOf("*/*"))
                                        return true
                                    }
                                }
                                webViewClient = object : WebViewClient() {
                                    override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                                        val url = request?.url?.toString().orEmpty()
                                        if (url.startsWith("market://") || url.startsWith("intent://") || url.contains("play.google.com/store")) {
                                            return true
                                        }
                                        return false
                                    }

                                    override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                                        super.onPageStarted(view, url, favicon)
                                    }

                                    override fun onPageFinished(view: WebView?, url: String?) {
                                        super.onPageFinished(view, url)
                                        val allCookies = (TeraBoxCookieHelper.ALL_TERABOX_HOSTS + listOfNotNull(url)).distinct()
                                            .mapNotNull { runCatching { cm.getCookie(it) }.getOrNull() }
                                        val mergedBase = TeraBoxCookieHelper.mergeAll(allCookies)
                                        if (mergedBase.contains("ndus=") && view != null) {
                                            runCatching {
                                                view.evaluateJavascript(
                                                    "(function(){return JSON.stringify({c:document.cookie||'',j:(window.jsToken||''),b:(window.yunData&&window.yunData.bdstoken)||''});})()"
                                                ) { rawJson ->
                                                    val parsedObj = runCatching {
                                                        val unquoted = org.json.JSONArray("[$rawJson]").getString(0)
                                                        org.json.JSONObject(unquoted)
                                                    }.getOrNull()
                                                    val merged = TeraBoxCookieHelper.mergeAll(listOf(mergedBase, parsedObj?.optString("c")))
                                                    val host = TeraBoxCookieHelper.sanitizeHost(url).ifBlank { initialHost }
                                                    onSessionRefreshed(
                                                        merged,
                                                        parsedObj?.optString("j").orEmpty(),
                                                        parsedObj?.optString("b").orEmpty(),
                                                        host
                                                    )
                                                }
                                            }
                                        }
                                    }

                                    override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                                        webViewRef = null
                                        safeDestroyTeraBrowser(view)
                                        rendererCrashed = true
                                        return true
                                    }
                                }
                                webViewRef = this
                                loadUrl("$initialHost/main?category=all")
                            }
                        },
                        onRelease = { view ->
                            if (webViewRef === view) webViewRef = null
                            safeDestroyTeraBrowser(view)
                        }
                    )
                }
            }
        }
    }
}

private fun safeDestroyTeraBrowser(webView: WebView?) {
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
