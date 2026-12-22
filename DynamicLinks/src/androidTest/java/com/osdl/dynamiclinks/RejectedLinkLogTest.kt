package com.osdl.dynamiclinks

import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * A rejected link is logged at warn level by host only: warnings may reach logs an
 * app ships, and a full link can tell what the user opened. Runs on a device or
 * emulator (`connectedAndroidTest`), because `android.net.Uri` is a stub on the JVM.
 */
@RunWith(AndroidJUnit4::class)
class RejectedLinkLogTest {

    private val warnings = mutableListOf<String>()
    private val link = Uri.parse("https://other.example.com/private/path?token=s3cret")

    @Before
    fun captureWarnings() {
        DynamicLinksSDK.setLogger(object : DynamicLinksLogHandler {
            override fun log(level: LogLevel, tag: String, message: String, throwable: Throwable?) {
                if (level == LogLevel.WARN || level == LogLevel.ERROR) warnings += message
            }
        })
        DynamicLinksSDK.setLogLevel(LogLevel.WARN)
        DynamicLinksSDK.init(baseUrl = "https://api.invalid", secretKey = "grivn_pk_test")
    }

    @After
    fun silence() {
        DynamicLinksSDK.setLogLevel(LogLevel.NONE)
    }

    @Test
    fun hostNotInAllowedHosts() {
        DynamicLinksSDK.configure(listOf("example.grivn.com"))
        assertRejectedAndLoggedByHostOnly()
    }

    @Test
    fun allowedHostsEmpty() {
        DynamicLinksSDK.configure(emptyList())
        assertRejectedAndLoggedByHostOnly()
    }

    private fun assertRejectedAndLoggedByHostOnly() {
        try {
            runBlocking { DynamicLinksSDK.handleDynamicLink(link) }
            fail("expected InvalidDynamicLink")
        } catch (_: DynamicLinksSDKError.InvalidDynamicLink) {
        }
        assertTrue(warnings.any { it.contains("other.example.com") })
        assertFalse(warnings.any { it.contains("/private/path") || it.contains("s3cret") })
    }
}
