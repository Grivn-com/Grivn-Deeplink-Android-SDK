package com.osdl.dynamiclinks

import com.osdl.dynamiclinks.network.ApiResponse
import com.osdl.dynamiclinks.network.ApiService
import com.osdl.dynamiclinks.network.DeferredDeeplinkResponse
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * GRIVN-392: the deferred lookup is asked again until the backend has
 * answered, for at most 48 hours, one lookup at a time.
 */
class DeferredLookupGateTest {

    private val found = DeferredDeeplinkData(found = true, linkData = mapOf("deeplink_id" to "AbCd1234"))
    private val notFound = DeferredDeeplinkData(found = false, linkData = null)

    private var clock = 1_000_000_000_000L
    private val prefs = InMemoryPrefs()
    private val gate = DeferredLookupGate(prefs) { clock }

    /** A lookup through ApiService, as the SDK makes it; counts its calls. */
    private var asked = 0
    private fun lookupAt(baseUrl: String): suspend () -> DeferredDeeplinkData? = {
        asked++
        ApiService(baseUrl, "grivn_pk_test", timeout = 1)
            .getDeferredDeeplink(userAgent = "ua", installReferrerUnavailable = true)
            .deferredAnswer()
            ?.let { DeferredDeeplinkData(found = it.found, linkData = it.linkData) }
    }

    @Test
    fun noAnswerIsAskedAgain_noNetwork() = runBlocking {
        assertEquals(notFound, gate.run(false, lookupAt(StubBackend.closedPortUrl())))
        assertEquals(notFound, gate.run(false, lookupAt("http://deferred-lookup.invalid")))
        StubBackend().use { backend ->
            backend.reply(200, StubBackend.deferredBody(found = true))
            assertEquals(found, gate.run(false, lookupAt(backend.baseUrl)))
        }
        assertEquals(3, asked)
    }

    @Test
    fun noAnswerIsAskedAgain_timeout() = runBlocking {
        StubBackend().use { backend ->
            backend.stall().reply(200, StubBackend.deferredBody(found = true))
            assertEquals(notFound, gate.run(false, lookupAt(backend.baseUrl)))
            assertEquals(found, gate.run(false, lookupAt(backend.baseUrl)))
        }
    }

    @Test
    fun noAnswerIsAskedAgain_serverErrorsAndRateLimit() = runBlocking {
        StubBackend().use { backend ->
            backend.reply(500).reply(502).reply(503).reply(504).reply(429)
                .reply(200, StubBackend.deferredBody(found = true))
            repeat(5) { assertEquals(notFound, gate.run(false, lookupAt(backend.baseUrl))) }
            assertEquals(found, gate.run(false, lookupAt(backend.baseUrl)))
            assertEquals(6, backend.requests.get())
        }
    }

    @Test
    fun anAnswerStopsAsking_found() = runBlocking {
        StubBackend().use { backend ->
            backend.reply(200, StubBackend.deferredBody(found = true))
            assertEquals(found, gate.run(false, lookupAt(backend.baseUrl)))
            assertEquals(notFound, gate.run(false, lookupAt(backend.baseUrl)))
            assertEquals(1, backend.requests.get())
        }
    }

    @Test
    fun anAnswerStopsAsking_notFound() = runBlocking {
        StubBackend().use { backend ->
            backend.reply(200, StubBackend.deferredBody(found = false))
            assertEquals(notFound, gate.run(false, lookupAt(backend.baseUrl)))
            assertEquals(notFound, gate.run(false, lookupAt(backend.baseUrl)))
            assertEquals(1, backend.requests.get())
        }
    }

    @Test
    fun anAnswerStopsAsking_refusedRequest() = runBlocking {
        for (status in listOf(400, 401, 403, 404)) {
            gate.reset()
            StubBackend().use { backend ->
                backend.reply(status)
                assertEquals(notFound, gate.run(false, lookupAt(backend.baseUrl)))
                assertEquals(notFound, gate.run(false, lookupAt(backend.baseUrl)))
                assertEquals("HTTP $status", 1, backend.requests.get())
            }
        }
    }

    @Test
    fun askingStopsAfterTheMatchWindow() = runBlocking {
        assertEquals(notFound, gate.run(false) { asked++; null })
        clock += DeferredLookupGate.MATCH_WINDOW_MS - 1
        assertEquals(notFound, gate.run(false) { asked++; null })
        assertEquals(2, asked)

        clock += 1
        assertEquals(notFound, gate.run(false) { asked++; found })
        assertEquals(2, asked)
        // stopped for good: the clock going back doesn't restart it
        clock -= DeferredLookupGate.MATCH_WINDOW_MS
        assertEquals(notFound, gate.run(false) { asked++; found })
        assertEquals(2, asked)
    }

    @Test
    fun aClockTurnedBackRestartsTheWindowFromThere() = runBlocking {
        assertEquals(notFound, gate.run(false) { asked++; null })
        clock -= 24 * 60 * 60 * 1000L
        assertEquals(notFound, gate.run(false) { asked++; null })
        clock += DeferredLookupGate.MATCH_WINDOW_MS - 1
        assertEquals(notFound, gate.run(false) { asked++; null })
        clock += 1
        assertEquals(notFound, gate.run(false) { asked++; null })
        assertEquals(3, asked)
    }

    @Test
    fun twoCallsAtOnceSendOneRequest() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val first = async(Dispatchers.Default) {
            gate.run(false) {
                asked++
                entered.complete(Unit)
                release.await()
                found
            }
        }
        entered.await()
        val second = gate.run(false) { asked++; found }
        release.complete(Unit)

        assertEquals(found, first.await())
        assertEquals(notFound, second)
        assertEquals(1, asked)
    }

    @Test
    fun aCallAfterARunWithoutAnAnswerAsksAgain() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val first = async(Dispatchers.Default) {
            gate.run(false) {
                asked++
                entered.complete(Unit)
                release.await()
                null
            }
        }
        entered.await()
        assertEquals(notFound, gate.run(false) { asked++; found })
        release.complete(Unit)
        assertEquals(notFound, first.await())

        assertEquals(found, gate.run(false) { asked++; found })
        assertEquals(2, asked)
    }

    @Test
    fun forceAsksEvenAfterTheAnswer() = runBlocking {
        assertEquals(found, gate.run(false) { found })
        assertEquals(notFound, gate.run(false) { asked++; found })
        assertEquals(found, gate.run(true) { asked++; found })
        assertEquals(1, asked)
    }

    @Test
    fun resetAsksAgain() = runBlocking {
        assertEquals(found, gate.run(false) { found })
        gate.reset()
        assertEquals(found, gate.run(false) { asked++; found })
        assertEquals(1, asked)
    }

    @Test
    fun anInstallThatRanAnOlderSdkDoesNotAskAgain() = runBlocking {
        // SDKs before 1.5.1 set this before their one request
        prefs.edit().putBoolean("first_launch_checked", true).apply()
        assertEquals(notFound, gate.run(false) { asked++; found })
        assertEquals(0, asked)
    }

    @Test
    fun whatCountsAsAnAnswer() {
        val data = DeferredDeeplinkResponse(found = true, linkData = null, matchTier = "exact")
        assertEquals(data, ApiResponse.success(data).deferredAnswer())

        for (status in listOf(400, 401, 403, 404, 422)) {
            val answer = ApiResponse.error<DeferredDeeplinkResponse>(DynamicLinksSDKError.ServerError("HTTP $status", status)).deferredAnswer()
            assertNotNull("HTTP $status", answer)
            assertFalse("HTTP $status", answer!!.found)
        }
        for (status in listOf(429, 500, 502, 503, 504)) {
            assertNull("HTTP $status", ApiResponse.error<DeferredDeeplinkResponse>(DynamicLinksSDKError.ServerError("HTTP $status", status)).deferredAnswer())
        }
        assertNull(ApiResponse.error<DeferredDeeplinkResponse>(DynamicLinksSDKError.NetworkError("offline", null)).deferredAnswer())
        assertNull(ApiResponse.error<DeferredDeeplinkResponse>(DynamicLinksSDKError.ParseError("garbled", null)).deferredAnswer())
    }

    @Test
    fun theFirstTryIsNotedOnlyOnce() = runBlocking {
        gate.run(false) { null }
        val firstTry = prefs.getLong("first_lookup_at_ms", -1L)
        assertEquals(clock, firstTry)
        clock += 1000
        gate.run(false) { null }
        assertEquals(firstTry, prefs.getLong("first_lookup_at_ms", -1L))
    }
}
