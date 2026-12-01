package dev.pocketworkbench

import android.annotation.SuppressLint
import android.net.Uri
import android.webkit.*
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import java.io.ByteArrayInputStream
import java.io.File

internal sealed interface PreviewTarget {
    val title: String
    val url: String
    data class Static(val root: File, val projectId: String, override val title: String) : PreviewTarget {
        val host = "preview-${projectId.lowercase()}.pocketworkbench.invalid"
        override val url = "https://$host/"
    }
    data class Loopback(val port: Int, val allowedPorts: Set<Int>) : PreviewTarget {
        override val title = "Local server · $port"
        override val url = "http://127.0.0.1:$port/"
    }
}

private fun response(status: Int, reason: String, message: String): WebResourceResponse =
    WebResourceResponse("text/plain", "UTF-8", status, reason, mapOf("Cache-Control" to "no-store"), ByteArrayInputStream(message.toByteArray()))

private fun staticResponse(target: PreviewTarget.Static, request: WebResourceRequest): WebResourceResponse {
    if (request.method != "GET" && request.method != "HEAD") return response(405, "Method Not Allowed", "Static preview supports GET and HEAD.")
    return try {
        val root = target.root.canonicalFile
        val segments = request.url.pathSegments
        if (segments.any { it.isEmpty() || it.startsWith(".") || '/' in it || '\\' in it }) return response(403, "Forbidden", "This path is outside the preview.")
        var file = root
        for (segment in segments) {
            file = File(file, segment)
            if (java.nio.file.Files.isSymbolicLink(file.toPath())) return response(403, "Forbidden", "Symbolic links are unavailable in preview.")
        }
        if (file.isDirectory) file = File(file, "index.html")
        if (!file.exists() && request.isForMainFrame && segments.lastOrNull()?.contains('.') == false) file = File(root, "index.html")
        if (java.nio.file.Files.isSymbolicLink(file.toPath()) || !file.canonicalPath.startsWith(root.path + File.separator)) return response(403, "Forbidden", "This path is outside the preview.")
        if (!file.isFile) return response(404, "Not Found", "File not found.")
        val mime = when (file.extension.lowercase()) {
            "js", "mjs", "cjs" -> "application/javascript"
            "css" -> "text/css"
            "json", "map" -> "application/json"
            "html", "htm" -> "text/html"
            "svg" -> "image/svg+xml"
            "wasm" -> "application/wasm"
            else -> MimeTypeMap.getSingleton().getMimeTypeFromExtension(file.extension.lowercase()) ?: "application/octet-stream"
        }
        val charset = if (mime.startsWith("text/") || mime in setOf("application/javascript", "application/json", "image/svg+xml")) "UTF-8" else null
        WebResourceResponse(mime, charset, 200, "OK", mapOf("Cache-Control" to "no-store", "X-Content-Type-Options" to "nosniff"),
            if (request.method == "HEAD") ByteArrayInputStream(ByteArray(0)) else file.inputStream())
    } catch (_: Exception) { response(500, "Preview Error", "Could not read the preview file.") }
}

private fun isMainOrigin(target: PreviewTarget, uri: Uri): Boolean = when (target) {
    is PreviewTarget.Static -> uri.scheme == "https" && uri.host == target.host && uri.port in setOf(-1, 443)
    is PreviewTarget.Loopback -> uri.scheme == "http" && uri.host in setOf("127.0.0.1", "localhost") && uri.port == target.port
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
internal fun LocalPreviewDialog(target: PreviewTarget, onDismiss: () -> Unit) {
    val context = LocalContext.current
    var allowExternal by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val external = remember(target) { java.util.concurrent.atomic.AtomicBoolean(false) }
    val webView = remember(target) {
        WebView(context).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.javaScriptCanOpenWindowsAutomatically = false
            settings.setSupportMultipleWindows(false)
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            settings.safeBrowsingEnabled = true
            settings.cacheMode = WebSettings.LOAD_NO_CACHE
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, false)
            webChromeClient = WebChromeClient()
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                    request.isForMainFrame && !isMainOrigin(target, request.url)

                override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                    val uri = request.url
                    if (target is PreviewTarget.Static && isMainOrigin(target, uri)) return staticResponse(target, request)
                    if (target is PreviewTarget.Loopback && uri.scheme == "http" && uri.host in setOf("127.0.0.1", "localhost") &&
                        (uri.port == target.port || !request.isForMainFrame && uri.port in target.allowedPorts)) return null
                    if (external.get() && !request.isForMainFrame && uri.scheme == "https" &&
                        uri.host !in setOf("127.0.0.1", "localhost", "::1")) return null
                    return response(403, "Blocked", "This resource is outside the selected preview.")
                }

                override fun onReceivedError(view: WebView, request: WebResourceRequest, failure: WebResourceError) {
                    if (request.isForMainFrame) error = "Preview could not load. Check the local server and reload."
                }
            }
        }
    }
    DisposableEffect(webView) {
        val disposed = java.util.concurrent.atomic.AtomicBoolean(false)
        // The embedded browser is used only for previews. Start a fresh browser session
        // for each preview to avoid sharing localhost cookies/storage between projects.
        WebStorage.getInstance().deleteAllData()
        CookieManager.getInstance().removeAllCookies {
            if (!disposed.get()) webView.loadUrl(target.url)
        }
        onDispose {
            disposed.set(true)
            webView.stopLoading()
            webView.destroy()
        }
    }
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.fillMaxSize().imePadding()) {
                Row(Modifier.fillMaxWidth().padding(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = onDismiss) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, "Close preview") }
                    Column(Modifier.weight(1f)) {
                        Text(target.title, fontSize = 17.sp)
                        Text("On-device preview", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 11.sp)
                    }
                    IconButton(onClick = { error = null; webView.reload() }) { Icon(Icons.Outlined.Refresh, "Reload preview") }
                }
                Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("External HTTPS resources", modifier = Modifier.weight(1f), fontSize = 12.sp)
                    Switch(checked = allowExternal, onCheckedChange = { allowExternal = it; external.set(it); webView.reload() })
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error, fontSize = 12.sp, modifier = Modifier.padding(12.dp)) }
                HorizontalDivider()
                AndroidView(factory = { webView }, modifier = Modifier.fillMaxWidth().weight(1f))
            }
        }
    }
}
