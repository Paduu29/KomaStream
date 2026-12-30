package com.paudinc.komastream.ui.components

import android.webkit.CookieManager as WebkitCookieManager
import android.graphics.Bitmap
import android.net.Uri
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.view.ViewGroup
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.unit.dp
import com.paudinc.komastream.provider.BROWSER_USER_AGENT
import com.paudinc.komastream.provider.hasBrowserClearance
import kotlinx.coroutines.delay

@Composable
fun BrowserBootstrapDialog(
    url: String,
    title: String = "Cloudflare",
    pendingTitle: String? = null,
    onClose: (verified: Boolean) -> Unit,
) {
    var webView by remember(url) { mutableStateOf<WebView?>(null) }
    var finishedUrl by remember(url) { mutableStateOf<String?>(null) }
    val latestOnClose by rememberUpdatedState(onClose)
    val cancel = { onClose(false) }

    BackHandler(onBack = cancel)

    LaunchedEffect(finishedUrl) {
        val page = finishedUrl ?: return@LaunchedEffect
        val cookies = WebkitCookieManager.getInstance()
        // A pre-existing cookie or a completed challenge interstitial is insufficient.
        // Wait for a successful main-frame navigation back to the requested host.
        if (Uri.parse(page).host != Uri.parse(url).host) return@LaunchedEffect
        while (true) {
            delay(400)
            if (hasBrowserClearance(url)) {
                cookies.flush()
                latestOnClose(true)
                break
            }
        }
    }

    Dialog(
        onDismissRequest = cancel,
        properties = DialogProperties(
            dismissOnBackPress = true,
            dismissOnClickOutside = false,
            usePlatformDefaultWidth = false,
        ),
    ) {
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = MaterialTheme.colorScheme.background,
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 8.dp, end = 4.dp, top = 8.dp, bottom = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onBackground,
                    )
                    Text(
                        text = "Complete verification to continue.",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    IconButton(onClick = cancel) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = "Close",
                        )
                    }
                }
                HorizontalDivider()
                Box(modifier = Modifier.fillMaxSize()) {
                    AndroidView(
                        modifier = Modifier.fillMaxSize(),
                        factory = { viewContext ->
                            WebView(viewContext).apply {
                                webView = this
                                settings.javaScriptEnabled = true
                                settings.domStorageEnabled = true
                                settings.cacheMode = WebSettings.LOAD_DEFAULT
                                settings.userAgentString = BROWSER_USER_AGENT
                                WebkitCookieManager.getInstance().setAcceptCookie(true)
                                WebkitCookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                                webViewClient = object : WebViewClient() {
                                    private var failed = false

                                    override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                                        finishedUrl = null
                                        failed = false
                                    }

                                    override fun onReceivedHttpError(
                                        view: WebView,
                                        request: WebResourceRequest,
                                        errorResponse: WebResourceResponse,
                                    ) {
                                        if (request.isForMainFrame) failed = true
                                    }

                                    override fun onPageFinished(view: WebView, url: String) {
                                        if (!failed && url == view.url && view.title != "Just a moment..." &&
                                            (pendingTitle == null || view.title != pendingTitle)
                                        ) {
                                            finishedUrl = url
                                        }
                                    }
                                }
                                loadUrl(url)
                            }
                        },
                    )
                }
            }
        }
    }

    DisposableEffect(url) {
        onDispose {
            webView?.let(::disposeWebView)
            webView = null
        }
    }
}

private fun disposeWebView(webView: WebView) {
    runCatching {
        webView.stopLoading()
        webView.loadUrl("about:blank")
        webView.clearHistory()
        webView.removeAllViews()
        (webView.parent as? ViewGroup)?.removeView(webView)
        webView.destroy()
    }
}
