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
    var url by mutableStateOf<String?>(null)
        private set
    private var completion: CompletableDeferred<Boolean>? = null

    fun finish(verified: Boolean) {
        val pending = completion
        completion = null
        url = null
        pending?.complete(verified)
    }

    // Called on the UI thread. Concurrent requests share one dialog. Only retry
    // once, so a rejected clearance cannot send the user into a verification loop.
    suspend fun <T> load(provider: MangaProvider, request: () -> T): T {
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
            val pending = completion ?: CompletableDeferred<Boolean>().also {
                completion = it
                url = challenge.url
            }
            if (!pending.await() || provider.id != selectedProvider()) throw challenge
            return execute()
        }
    }
}
