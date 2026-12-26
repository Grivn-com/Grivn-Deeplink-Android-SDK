package com.osdl.dynamiclinks

import android.content.SharedPreferences
import com.osdl.dynamiclinks.network.ApiService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The record of opened links behind deeplink_first_open / deeplink_reopen: it keeps
 * hashes only, converts entries written before 1.5.1, and stays empty when there is
 * no event tracker to report to.
 */
class OpenedLinkStoreTest {

    private val link = "https://example.grivn.com/AbCd1234?utm_source=newsletter"

    @Test
    fun firstOpenThenReopen() {
        val store = OpenedLinkStore(InMemoryPrefs())
        assertTrue(store.markOpened(link))
        assertFalse(store.markOpened(link))
        assertTrue(store.markOpened("https://example.grivn.com/other"))
    }

    @Test
    fun storesAHashNotTheLink() {
        val prefs = InMemoryPrefs()
        OpenedLinkStore(prefs).markOpened(link)

        val keys = prefs.all.keys
        assertTrue(keys.contains("grivn_opened_sha256_" + OpenedLinkStore.sha256Hex(link)))
        assertFalse(keys.any { it.contains("example.grivn.com") })
    }

    @Test
    fun sha256HexMatchesTheStandardVector() {
        // Same value on iOS, so both SDKs name an entry the same way.
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            OpenedLinkStore.sha256Hex("abc")
        )
    }

    @Test
    fun linkOpenedBeforeUpgradeIsStillAReopen() {
        val prefs = InMemoryPrefs()
        prefs.edit().putBoolean("deeplink_opened_$link", true).apply()

        assertFalse(OpenedLinkStore(prefs).markOpened(link))
        assertFalse(prefs.all.keys.any { it.startsWith("deeplink_opened_") })
        assertFalse(prefs.all.keys.any { it.contains("example.grivn.com") })
    }

    @Test
    fun conversionLeavesOtherEntriesAlone() {
        val prefs = InMemoryPrefs()
        prefs.edit().putBoolean("deeplink_opened_$link", true).putString("app_value", "kept").apply()

        OpenedLinkStore(prefs).convertLegacyEntries()

        assertEquals("kept", prefs.getString("app_value", null))
        assertTrue(prefs.contains("grivn_opened_sha256_" + OpenedLinkStore.sha256Hex(link)))
    }

    @Test
    fun withoutATrackerNothingIsRecorded() {
        val prefs = InMemoryPrefs()
        DynamicLinksSDK.reportOpen(link, tracker = null, store = OpenedLinkStore(prefs))
        assertTrue(prefs.all.isEmpty())
    }

    @Test
    fun withATrackerTheHashIsRecorded() {
        val prefs = InMemoryPrefs()
        val tracker = EventTracker(
            apiService = ApiService(baseUrl = "https://api.invalid", secretKey = "grivn_pk_test", timeout = 1),
            projectId = "p",
            deviceId = "d",
            deviceType = "android",
            osVersion = "14",
            appVersion = "1",
            sdkVersion = "test"
        )
        DynamicLinksSDK.reportOpen(link, tracker, OpenedLinkStore(prefs))
        assertTrue(prefs.contains("grivn_opened_sha256_" + OpenedLinkStore.sha256Hex(link)))
    }
}

/**
 * SharedPreferences kept in a map, for JVM tests (the android.jar one is a stub).
 *
 * @param onStored gets everything stored, after each edit.
 */
internal class InMemoryPrefs(private val onStored: (Map<String, *>) -> Unit = {}) : SharedPreferences {
    private val values = mutableMapOf<String, Any?>()

    override fun getAll(): Map<String, *> = values.toMap()
    override fun getString(key: String, defValue: String?) = values[key] as String? ?: defValue
    @Suppress("UNCHECKED_CAST")
    override fun getStringSet(key: String, defValues: Set<String>?) = values[key] as Set<String>? ?: defValues
    override fun getInt(key: String, defValue: Int) = values[key] as Int? ?: defValue
    override fun getLong(key: String, defValue: Long) = values[key] as Long? ?: defValue
    override fun getFloat(key: String, defValue: Float) = values[key] as Float? ?: defValue
    override fun getBoolean(key: String, defValue: Boolean) = values[key] as Boolean? ?: defValue
    override fun contains(key: String) = values.containsKey(key)
    override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener) {}
    override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener) {}

    override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
        private val puts = mutableMapOf<String, Any?>()
        private val removes = mutableSetOf<String>()
        private var clear = false

        private fun put(key: String, value: Any?): SharedPreferences.Editor {
            puts[key] = value
            return this
        }

        override fun putString(key: String, value: String?) = put(key, value)
        override fun putStringSet(key: String, values: Set<String>?) = put(key, values)
        override fun putInt(key: String, value: Int) = put(key, value)
        override fun putLong(key: String, value: Long) = put(key, value)
        override fun putFloat(key: String, value: Float) = put(key, value)
        override fun putBoolean(key: String, value: Boolean) = put(key, value)

        override fun remove(key: String): SharedPreferences.Editor {
            removes += key
            return this
        }

        override fun clear(): SharedPreferences.Editor {
            clear = true
            return this
        }

        // Same order as Android: clear, then removals, then puts.
        override fun commit(): Boolean {
            if (clear) values.clear()
            removes.forEach { values.remove(it) }
            values.putAll(puts)
            onStored(all)
            return true
        }

        override fun apply() {
            commit()
        }
    }
}
