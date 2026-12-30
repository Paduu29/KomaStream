package com.paudinc.komastream.provider

import android.webkit.CookieManager
import okhttp3.OkHttpClient
import java.io.IOException

internal const val BROWSER_USER_AGENT =
    "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Mobile Safari/537.36"

internal class BrowserChallenge(
    val url: String,
    val pendingTitle: String? = null,
) : IOException("Browser verification still required")

internal fun hasBrowserClearance(url: String): Boolean =
    CookieManager.getInstance().getCookie(url).orEmpty().split(';').any {
        it.trim().startsWith("cf_clearance=") && it.substringAfter('=').isNotBlank()
    }

// Read the browser's current, URL-scoped cookies on each network hop, including redirects.
// Keeping Set-Cookie intact lets WebView enforce expiry, path and domain restrictions.
internal fun OkHttpClient.withBrowserSession(
    vararg domains: String,
    referers: Map<String, String> = emptyMap(),
): OkHttpClient =
    newBuilder().addNetworkInterceptor { chain ->
        val request = chain.request()
        val url = request.url
        if (!url.isHttps || domains.none { url.host == it || url.host.endsWith(".$it") }) {
            return@addNetworkInterceptor chain.proceed(request)
        }
        val cookies = CookieManager.getInstance()
        val sessionRequest = request.newBuilder()
            .header("User-Agent", BROWSER_USER_AGENT)
            .removeHeader("Cookie")
            .apply {
                referers[url.host]?.let { header("Referer", it) }
                cookies.getCookie(url.toString())?.takeIf { it.isNotBlank() }?.let { header("Cookie", it) }
            }
            .build()
        val response = chain.proceed(sessionRequest)
        response.headers("Set-Cookie").forEach { cookies.setCookie(url.toString(), it) }
        if (response.header("cf-mitigated").equals("challenge", ignoreCase = true)) {
            response.close()
            throw BrowserChallenge(url.toString())
        }
        response
    }.build()
