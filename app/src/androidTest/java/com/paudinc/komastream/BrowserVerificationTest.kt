package com.paudinc.komastream

import com.paudinc.komastream.provider.BrowserChallenge
import com.paudinc.komastream.provider.providers.MangadotProvider
import com.paudinc.komastream.ui.viewmodel.BrowserVerification
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BrowserVerificationTest {
    private val provider = MangadotProvider()
    private val verification = BrowserVerification { provider.id }
    private val chapter = "https://mangadot.net/chapter/3592288?source=user"

    @Test fun resumesExactChapterOnce() = runBlocking {
        var attempts = 0
        val result = async {
            verification.load(provider) {
                if (++attempts == 1) throw BrowserChallenge(chapter)
                "pages"
            }
        }
        awaitDialog()
        assertEquals(chapter, verification.url)
        verification.finish(true)
        assertEquals("pages", result.await())
        assertEquals(2, attempts)
        assertNull(verification.url)
    }

    @Test fun cancellationAndRejectedClearanceDoNotReopenDialog() = runBlocking {
        for (verified in listOf(false, true)) {
            var attempts = 0
            val result = async {
                runCatching {
                    verification.load(provider) {
                        attempts++
                        throw BrowserChallenge(chapter)
                    }
                }.exceptionOrNull()
            }
            awaitDialog()
            verification.finish(verified)
            assertTrue(withTimeout(3000) { result.await() } is BrowserChallenge)
            assertEquals(if (verified) 2 else 1, attempts)
            assertNull(verification.url)
        }
    }

    @Test fun lateResponseFromBeforeVerificationDoesNotReopenDialog() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val late = async {
            var attempts = 0
            verification.load(provider) {
                if (++attempts == 1) {
                    started.complete(Unit)
                    check(release.await(5, TimeUnit.SECONDS))
                    throw BrowserChallenge(chapter)
                }
                "pages"
            }
        }
        started.await()
        val first = async {
            var attempts = 0
            verification.load(provider) {
                if (++attempts == 1) throw BrowserChallenge(chapter, "Welcome")
                "pages"
            }
        }
        awaitDialog()
        assertEquals("Welcome", verification.challenge?.pendingTitle)
        verification.finish(true)
        release.countDown()
        assertEquals("pages", first.await())
        assertEquals("pages", withTimeout(3000) { late.await() })
        assertNull(verification.url)
    }

    private suspend fun awaitDialog() = withTimeout(3000) {
        while (verification.url == null) delay(10)
    }
}
