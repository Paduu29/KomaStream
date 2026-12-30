package com.paudinc.komastream.provider

import android.content.Context
import android.net.Uri
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONTokener
import org.jsoup.Jsoup
import org.jsoup.nodes.Document

// For sites that accept the verified browser session only in WebView. Called on
// the provider's IO thread. A fresh challenge must return to the visible dialog.
internal fun loadBrowserDocument(context: Context, url: String): Document {
    val origin = Uri.parse(url)
    fun sameOrigin(uri: Uri) = uri.scheme == "https" && uri.host == origin.host && uri.port == origin.port
    val (location, html) = runBlocking(Dispatchers.Main) {
        val result = CompletableDeferred<Pair<String, String>>()
        val browser = WebView(context.applicationContext)
        try {
            browser.settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                blockNetworkImage = true
                userAgentString = BROWSER_USER_AGENT
            }
            browser.webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                    if (!request.isForMainFrame || sameOrigin(request.url)) return false
                    result.completeExceptionally(IOException("Unexpected provider redirect"))
                    return true
                }

                override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: WebResourceResponse) {
                    if (!request.isForMainFrame) return
                    val challenge = response.responseHeaders.orEmpty().any { (name, value) ->
                        name.equals("cf-mitigated", true) && value.equals("challenge", true)
                    }
                    result.completeExceptionally(
                        if (challenge) BrowserChallenge(request.url.toString())
                        else IOException("Provider returned HTTP ${response.statusCode}")
                    )
                    view.stopLoading()
                }

                override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                    if (request.isForMainFrame) result.completeExceptionally(IOException(error.description.toString()))
                }

                override fun onPageFinished(view: WebView, location: String) {
                    if (result.isCompleted || location != view.url || !sameOrigin(Uri.parse(location))) return
                    if (view.title == "Just a moment...") {
                        result.completeExceptionally(BrowserChallenge(location))
                        return
                    }
                    view.evaluateJavascript("document.documentElement.outerHTML") { value ->
                        if (location == view.url) result.complete(location to value)
                    }
                }
            }
            browser.loadUrl(url)
            withTimeoutOrNull(20_000) { result.await() } ?: throw IOException("Provider page timed out")
        } finally {
            browser.stopLoading()
            browser.destroy()
        }
    }
    val source = JSONTokener(html).nextValue() as? String ?: throw IOException("Missing provider page")
    return Jsoup.parse(source, location)
}
