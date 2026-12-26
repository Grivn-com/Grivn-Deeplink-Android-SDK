package com.osdl.dynamiclinks

import android.content.Context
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
 *
 * All of this is per install. Android backups copy [prefs], so what another
 * install noted there (the app was removed and installed again, or moved to a
 * new phone) is forgotten, and this install asks as a first launch does
 * (GRIVN-491).
 *
 * @param install when this app was installed; null when Android didn't say,
 *   and then nothing is forgotten.
 */
internal class DeferredLookupGate(
    private val prefs: SharedPreferences,
    private val install: InstallTimes?,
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
            forgetNotesOfAnotherInstall()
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

    /**
     * Forgets the other two notes if another install wrote them, and notes
     * which install the notes are from now on. Runs before either is written,
     * so neither is ever stored without the install it belongs to.
     *
     * SDKs before 1.5.2 didn't note the install. If the app has been updated
     * since, their notes count as this install's: it may have asked, and
     * asking again could get someone else's click. If it was never updated,
     * this SDK is the only one this install has run, so the notes came from
     * a backup.
     */
    private fun forgetNotesOfAnotherInstall() {
        val noted = if (prefs.contains(KEY_INSTALLED_AT)) prefs.getLong(KEY_INSTALLED_AT, 0L) else null
        if (install == null) {
            // No install is later than this, so the notes count as this install's from now on.
            if (noted == null) prefs.edit().putLong(KEY_INSTALLED_AT, Long.MAX_VALUE).apply()
            return
        }
        if (noted == install.installedAt) return
        val edit = prefs.edit().putLong(KEY_INSTALLED_AT, install.installedAt)
        val fromAnotherInstall = if (noted != null) install.installedAt > noted else !install.updated
        if (fromAnotherInstall) edit.remove(KEY_STOPPED).remove(KEY_FIRST_TRY_AT)
        edit.apply()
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

        /** [InstallTimes.installedAt] of the install that wrote the two above; since 1.5.2. */
        private const val KEY_INSTALLED_AT = "installed_at_ms"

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
 * When this app was installed on this device and when it was last updated, by
 * the device's clock at the time. An update keeps [installedAt]; removing the
 * app and installing it again doesn't.
 */
internal class InstallTimes(val installedAt: Long, private val updatedAt: Long) {

    /** Whether the app has been updated since it was installed. */
    val updated: Boolean get() = updatedAt != installedAt

    companion object {
        /** This app's times; null when the package manager doesn't give them. */
        fun of(context: Context): InstallTimes? = try {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            InstallTimes(info.firstInstallTime, info.lastUpdateTime)
        } catch (_: Exception) {
            null
        }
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
