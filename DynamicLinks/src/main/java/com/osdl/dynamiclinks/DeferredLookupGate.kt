package com.osdl.dynamiclinks

import android.content.SharedPreferences
import com.osdl.dynamiclinks.network.ApiResponse
import com.osdl.dynamiclinks.network.DeferredDeeplinkResponse
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Decides when the deferred lookup asks the backend (GRIVN-392).
 *
 * A lookup that gets no answer (no network, a timeout, a 5xx or 429, Play's
 * referrer service not reachable yet) is asked again at the next call, so an
 * install whose first launch was offline still gets its link. Asking stops
 * for good once the backend has answered, or [MATCH_WINDOW_MS] after the
 * first try. Within a process one lookup runs at a time: a call made while
 * one is running gets not-found, as a call after the answer does, so a link
 * is handed out once.
 */
internal class DeferredLookupGate(
    private val prefs: SharedPreferences,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val running = AtomicBoolean(false)

    /**
     * Runs [lookup] unless asking has stopped (with [force] it runs anyway),
     * and returns its answer; not-found when it didn't run or got no answer.
     *
     * @param lookup asks the backend, and returns null when there was no answer.
     */
    suspend fun run(force: Boolean, lookup: suspend () -> DeferredDeeplinkData?): DeferredDeeplinkData {
        if (!running.compareAndSet(false, true)) return NOT_FOUND
        try {
            if (!force && askingHasStopped()) return NOT_FOUND
            val answer = lookup() ?: return NOT_FOUND
            stopAsking()
            return answer
        } finally {
            running.set(false)
        }
    }

    /** Forgets everything, so the next call asks as a first launch does (for testing). */
    fun reset() {
        prefs.edit().remove(KEY_STOPPED).remove(KEY_FIRST_TRY_AT).apply()
    }

    /** Whether asking has stopped; past the window it stops now. Notes the first try's time. */
    private fun askingHasStopped(): Boolean {
        if (prefs.getBoolean(KEY_STOPPED, false)) return true
        val now = now()
        val firstTry = prefs.getLong(KEY_FIRST_TRY_AT, -1L)
        // Not tried yet, or the clock was turned back: the window starts now.
        if (firstTry < 0 || now < firstTry) {
            prefs.edit().putLong(KEY_FIRST_TRY_AT, now).apply()
            return false
        }
        if (now - firstTry < MATCH_WINDOW_MS) return false
        stopAsking()
        return true
    }

    private fun stopAsking() {
        prefs.edit().putBoolean(KEY_STOPPED, true).apply()
    }

    companion object {
        const val PREFS_NAME = "grivn_deferred_deeplink"

        /**
         * Set once asking has stopped. SDKs before 1.5.1 set it before their
         * one request, so an install that has run one of them never asks again.
         */
        private const val KEY_STOPPED = "first_launch_checked"
        private const val KEY_FIRST_TRY_AT = "first_lookup_at_ms"

        /**
         * How long after the first try asking goes on. The backend matches a
         * click for 48 hours at most (docs/features/analytics.md), and the
         * click came before the first launch, so after this nothing can
         * match. Change it together with the backend's window.
         */
        const val MATCH_WINDOW_MS = 48L * 60 * 60 * 1000

        private val NOT_FOUND = DeferredDeeplinkData(found = false, linkData = null)
    }
}

/**
 * The backend's answer to a deferred lookup: what it found; not-found for a
 * request it refused (a 4xx other than 429); or null when the lookup got no
 * answer (no network, a timeout, a 5xx, a 429, a body that can't be read).
 */
internal fun ApiResponse<DeferredDeeplinkResponse>.deferredAnswer(): DeferredDeeplinkResponse? = when (this) {
    is ApiResponse.Success -> data
    is ApiResponse.Error -> {
        val error = exception
        val refused = error is DynamicLinksSDKError.ServerError && error.code in 400..499 && error.code != 429
        if (refused) DeferredDeeplinkResponse(found = false, linkData = null, matchTier = null) else null
    }
}
