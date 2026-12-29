package com.osdl.dynamiclinks

import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Locale

/** GRIVN-496: the deferred lookup sends a language the way browsers do. */
class DeviceLanguageTest {

    @Test
    fun languageWithoutRegionOrScript() {
        assertEquals("es", DeviceFingerprint.languageCode(Locale("es", "ES")))
        assertEquals("zh", DeviceFingerprint.languageCode(Locale.forLanguageTag("zh-Hans-CN")))
        assertEquals("fil", DeviceFingerprint.languageCode(Locale("fil", "PH")))
        assertEquals("unknown", DeviceFingerprint.languageCode(null))
    }

    @Test
    fun oldCodesAreSentAsTodays() {
        assertEquals("id", DeviceFingerprint.languageCode(Locale("in", "ID")))
        assertEquals("he", DeviceFingerprint.languageCode(Locale("iw", "IL")))
    }
}
