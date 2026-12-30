package com.paudinc.komastream.ui.viewmodel

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.paudinc.komastream.provider.BrowserChallenge
import com.paudinc.komastream.provider.MangaProvider
import java.util.concurrent.ExecutionException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class BrowserVerification(private val selectedProvider: () -> String) {
    internal var challenge by mutableStateOf<BrowserChallenge?>(null)
        private set
    val url: String? get() = challenge?.url
    private var completion: CompletableDeferred<Boolean>? = null
    private var verificationCount = 0
    private var lastVerifiedUrl: String? = null

    fun finish(verified: Boolean) {
        val pending = completion
        if (verified && pending != null) {
            lastVerifiedUrl = url
            verificationCount++
        }
        completion = null
        challenge = null
        pending?.complete(verified)
    }

    // Called on the UI thread. Concurrent requests share one dialog. Only retry
    // once, so a rejected clearance cannot send the user into a verification loop.
    suspend fun <T> load(provider: MangaProvider, request: () -> T): T {
        val initialVerificationCount = verificationCount
        suspend fun execute(): T = withContext(Dispatchers.IO) {
            try {
                request()
            } catch (error: ExecutionException) {
                // Home feeds can fetch sections in parallel using Future.get().
                throw error.cause ?: error
            }
        }

        try {
            return execute()
        } catch (challenge: BrowserChallenge) {
            if (provider.id != selectedProvider()) throw challenge
            // A concurrent request can still return a challenge for the old
            // session after the dialog has already completed.
            if (verificationCount != initialVerificationCount && lastVerifiedUrl == challenge.url) return execute()
            val pending = completion ?: CompletableDeferred<Boolean>().also {
                completion = it
                this.challenge = challenge
            }
            if (!pending.await() || provider.id != selectedProvider()) throw challenge
            return execute()
        }
    }
}
