package com.osdl.dynamiclinks

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * GRIVN-491: Android backups copy what the deferred lookup notes. An install
 * that finds another install's notes asks once, as a new install does; an
 * app that was only updated doesn't ask again.
 */
class RestoredNotesTest {

    private val day = 24 * 60 * 60 * 1000L
    private val firstInstall = 1_000_000_000_000L
    private var clock = firstInstall
    private var prefs = InMemoryPrefs()

    /** How many lookups a launch of the app makes: the process starts, and the SDK checks twice. */
    private fun launch(installedAt: Long, updatedAt: Long = installedAt, answer: Boolean = true): Int =
        launch(InstallTimes(installedAt, updatedAt), answer)

    private fun launch(install: InstallTimes?, answer: Boolean = true): Int = runBlocking {
        var asked = 0
        val gate = DeferredLookupGate(prefs, install) { clock }
        repeat(2) {
            gate.run(false) {
                asked++
                if (answer) DeferredDeeplinkData(found = false, linkData = null) else null
            }
        }
        asked
    }

    @Test
    fun aReinstallAsksOnce() {
        assertEquals(1, launch(firstInstall))
        clock += 30 * day
        val reinstall = clock
        assertEquals(1, launch(reinstall))
        assertEquals(0, launch(reinstall))
    }

    @Test
    fun aReinstallHasItsOwn48Hours() {
        launch(firstInstall, answer = false)
        clock += DeferredLookupGate.MATCH_WINDOW_MS + 1
        val reinstall = clock
        assertEquals(2, launch(reinstall, answer = false))
        clock += DeferredLookupGate.MATCH_WINDOW_MS - 1
        assertEquals(1, launch(reinstall))
    }

    @Test
    fun anUpdateDoesNotAskAgain() {
        assertEquals(1, launch(firstInstall))
        assertEquals(0, launch(firstInstall, updatedAt = firstInstall + 5 * day))
        assertEquals(0, launch(firstInstall, updatedAt = firstInstall + 9 * day))
    }

    @Test
    fun anUpdateFromAnOlderSdkDoesNotAsk_andALaterReinstallDoes() {
        // Before 1.5.1 there was only the first; 1.5.1 notes both.
        for (notes in listOf(olderSdkNotes(), olderSdkNotes(firstTryAt = firstInstall))) {
            prefs = notes
            assertEquals(0, launch(firstInstall, updatedAt = firstInstall + 5 * day))
            val reinstall = firstInstall + 9 * day
            // Updated before it was first opened: only the noted install tells the two apart.
            assertEquals(1, launch(reinstall, updatedAt = reinstall + day))
        }
    }

    @Test
    fun aReinstallWithNotesOfAnOlderSdkAsks() {
        val reinstall = firstInstall + 5 * day
        clock = reinstall
        for (notes in listOf(olderSdkNotes(), olderSdkNotes(firstTryAt = firstInstall))) {
            prefs = notes
            assertEquals(1, launch(reinstall))
            assertEquals(0, launch(reinstall))
        }
    }

    @Test
    fun aClockTurnedBackDoesNotAskAtEveryLaunch() {
        clock = firstInstall - 5 * day
        assertEquals(1, launch(firstInstall))
        assertEquals(0, launch(firstInstall))
        // A new install by an earlier clock can't be told from a mistake: don't ask.
        assertEquals(0, launch(firstInstall - 4 * day))
        assertEquals(1, launch(firstInstall - 3 * day))
    }

    @Test
    fun withoutTheInstallTimeNothingIsForgotten() {
        prefs = olderSdkNotes()
        assertEquals(0, launch(install = null))
        assertEquals(0, launch(firstInstall))
        assertEquals(0, launch(install = null))
        assertEquals(1, launch(firstInstall + day))
    }

    @Test
    fun anInstallThatFirstRanWithoutItsTimeDoesNotAskAgain() {
        assertEquals(1, launch(install = null))
        assertEquals(0, launch(firstInstall))
        assertEquals(1, launch(firstInstall + day))
    }

    @Test
    fun theNotesAreNeverStoredWithoutTheirInstall() {
        for (install in listOf(InstallTimes(firstInstall, firstInstall), null)) {
            for (force in listOf(false, true)) {
                val stored = mutableListOf<Map<String, *>>()
                val gate = DeferredLookupGate(InMemoryPrefs { stored += it }, install) { clock }
                runBlocking { gate.run(force) { DeferredDeeplinkData(found = false, linkData = null) } }
                assertEquals(true, stored.last()["first_launch_checked"])
                for (state in stored) assertTrue("$state", "installed_at_ms" in state)
            }
        }
    }

    /** What an SDK before 1.5.2 leaves once it has asked; only 1.5.1 noted [firstTryAt]. */
    private fun olderSdkNotes(firstTryAt: Long? = null) = InMemoryPrefs().apply {
        edit().putBoolean("first_launch_checked", true).apply()
        if (firstTryAt != null) edit().putLong("first_lookup_at_ms", firstTryAt).apply()
    }
}
