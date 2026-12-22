package com.osdl.dynamiclinks

import android.content.SharedPreferences
import java.security.MessageDigest

/**
 * Remembers which links this install has opened, so that an open can be reported
 * as `deeplink_first_open` or `deeplink_reopen`.
 *
 * Only a SHA-256 of each link is kept, never the link itself: the preferences file
 * is copied by Android backups. Versions before 1.5.1 stored the full link; those
 * entries are converted to hashes the first time the store is used.
 */
internal class OpenedLinkStore(private val prefs: SharedPreferences) {

    /**
     * Records [link] as opened and returns true if this install had not opened it
     * before. The link must be spelled the same way each time (the SDK passes the
     * incoming URI's string form).
     */
    fun markOpened(link: String): Boolean {
        synchronized(lock) {
            convertLegacyEntries()
            val key = KEY_PREFIX + sha256Hex(link)
            if (prefs.getBoolean(key, false)) return false
            prefs.edit().putBoolean(key, true).apply()
            return true
        }
    }

    /**
     * Replaces entries written before 1.5.1, keyed by the full link, with hashed
     * ones. Runs once per install; later calls return at once. [markOpened] calls it
     * too, so an open that arrives before this finishes is still classified right.
     */
    fun convertLegacyEntries() {
        synchronized(lock) {
            if (prefs.getBoolean(CONVERTED_KEY, false)) return
            val editor = prefs.edit()
            for ((key, value) in prefs.all) {
                if (!key.startsWith(LEGACY_PREFIX)) continue
                if (value == true) {
                    editor.putBoolean(KEY_PREFIX + sha256Hex(key.removePrefix(LEGACY_PREFIX)), true)
                }
                editor.remove(key)
            }
            editor.putBoolean(CONVERTED_KEY, true).apply()
        }
    }

    companion object {
        /** The preferences file, shared with earlier versions. */
        const val PREFS_NAME = "grivn_events"

        private const val KEY_PREFIX = "grivn_opened_sha256_"
        private const val LEGACY_PREFIX = "deeplink_opened_"
        private const val CONVERTED_KEY = "grivn_opened_legacy_converted"

        // One lock for every instance: they may all point at the same file.
        private val lock = Any()

        internal fun sha256Hex(text: String): String =
            MessageDigest.getInstance("SHA-256")
                .digest(text.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
    }
}
