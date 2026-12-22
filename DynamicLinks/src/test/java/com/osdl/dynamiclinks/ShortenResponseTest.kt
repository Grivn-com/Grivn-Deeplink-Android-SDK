package com.osdl.dynamiclinks

import com.google.gson.Gson
import com.osdl.dynamiclinks.network.ApiResponse
import com.osdl.dynamiclinks.network.DeeplinkResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What shorten() returns, read from the create-link response the way ApiService
 * reads it: `warnings` must be a list even when the backend leaves it out, because
 * the public type says it is never null.
 */
class ShortenResponseTest {

    private fun parse(json: String) =
        Gson().fromJson(json, DeeplinkResponse::class.java).toShortenResponse()

    private val base = "\"id\":\"42\",\"short_link\":\"https://example.grivn.com/AbCd\",\"link\":\"https://example.com/p\""

    @Test
    fun missingWarningsBecomeAnEmptyList() {
        val response = parse("{$base}").getOrNull()!!
        assertEquals(0, response.warnings.size)
        assertEquals("42", response.id)
        assertEquals("https://example.grivn.com/AbCd", response.shortLinkString)
        assertEquals("https://example.com/p", response.link)
    }

    @Test
    fun nullWarningsBecomeAnEmptyList() {
        assertEquals(0, parse("""{$base,"warnings":null}""").getOrNull()!!.warnings.size)
    }

    @Test
    fun warningsAreRead() {
        val response = parse(
            """{$base,"warnings":[{"warningCode":"UNRECOGNIZED_PARAM","warningMessage":"Unknown key: x"}]}"""
        ).getOrNull()!!
        assertEquals(
            listOf(DynamicLinkShortenResponse.Warning("UNRECOGNIZED_PARAM", "Unknown key: x")),
            response.warnings
        )
    }

    @Test
    fun missingRequiredFieldIsAParseError() {
        val result = parse("""{"short_link":"https://example.grivn.com/AbCd","link":"https://example.com/p"}""")
        assertTrue(result is ApiResponse.Error)
        assertTrue(result.exceptionOrNull() is DynamicLinksSDKError.ParseError)
    }
}
