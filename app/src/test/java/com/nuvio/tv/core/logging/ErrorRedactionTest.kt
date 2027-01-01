package com.nuvio.tv.core.logging

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.UnknownHostException

/** Spec 162 S7 (A4 B5-18): logged errors keep their shape and lose request secrets. */
class ErrorRedactionTest {
    private val jwt = "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJ1MSJ9.c2lnbmF0dXJl"

    @Test
    fun `request headers, bearer tokens and JWTs are removed from a message`() {
        val message = """
            Request failed: 401
            URL: https://example.supabase.co/rest/v1/rpc/sync_pull_profiles
            Headers: [apikey=sb_publishable_abc, Authorization=Bearer $jwt]
            Body: {"token":"$jwt"} and bearer opaque-token-123
        """.trimIndent()

        val cleaned = message.withoutRequestSecrets()

        assertFalse(cleaned.contains("sb_publishable_abc"))
        assertFalse(cleaned.contains(jwt))
        assertFalse(cleaned.contains("opaque-token-123"))
        assertTrue(cleaned.contains("Headers: REDACTED"))
        assertTrue(cleaned.contains("bearer REDACTED"))
        assertTrue(cleaned.contains("URL: https://example.supabase.co/rest/v1/rpc/sync_pull_profiles"))
    }

    @Test
    fun `forLog keeps class names, stack and causes with each message cleaned`() {
        val cause = IllegalStateException("token $jwt")
        val error = IOException("Headers: [Authorization=Bearer $jwt]", cause)

        val logged = error.forLog()

        assertEquals("java.io.IOException: Headers: REDACTED", logged.toString())
        assertEquals(error.stackTrace.toList(), logged.stackTrace.toList())
        val loggedCause = logged.cause!!
        assertEquals("java.lang.IllegalStateException: token REDACTED", loggedCause.toString())
        assertEquals(cause.stackTrace.toList(), loggedCause.stackTrace.toList())
        assertEquals(null, loggedCause.cause)
    }

    @Test
    fun `an error without a message keeps the bare class name`() {
        assertEquals("java.io.IOException", IOException().forLog().toString())
    }

    @Test
    fun `a chain with an unknown host is passed through unchanged`() {
        val error = IOException("Unable to reach", UnknownHostException("example.supabase.co"))

        assertSame(error, error.forLog())
    }

    @Test
    fun `the diagnostic summary is cleaned too`() {
        val summary = IOException("Authorization=Bearer $jwt").diagnosticSummary()

        assertFalse(summary.contains(jwt))
        assertTrue(summary.startsWith("IOException: "))
    }
    // supabase-kt 3.2.1 RestException message shape (Supabase/.../exceptions/RestException.kt).
    @Test
    fun `the real supabase-kt RestException message loses its headers`() {
        val message = """
            invalid_grant (Invalid Refresh Token)
            URL: https://example.supabase.co/auth/v1/token?grant_type=refresh_token
            Headers: [Authorization=[Bearer $jwt], apikey=[sb_publishable_abc], X-Client-Info=[supabase-kt/3.2.1]]
            Http Method: POST
        """.trimIndent()

        val cleaned = message.withoutRequestSecrets()

        assertFalse(cleaned.contains(jwt))
        assertFalse(cleaned.contains("sb_publishable_abc"))
        assertTrue(cleaned.contains("invalid_grant (Invalid Refresh Token)"))
        assertTrue(cleaned.contains("Http Method: POST"))
    }

    @Test
    fun `a JWT after a word character and an opaque refresh token in a JSON excerpt are removed`() {
        val cleaned = ("Unexpected JSON token at offset 12 JSON input: {\"refresh_token\":\"v1.opaque-refresh\"," +
            "\"next\":\"token_$jwt\"}").withoutRequestSecrets()

        assertFalse(cleaned.contains("v1.opaque-refresh"))
        assertFalse(cleaned.contains(jwt))
    }

    @Test
    fun `suppressed errors are kept and cleaned`() {
        val original = IllegalStateException("Bearer $jwt")
        val error = IOException("clear failed").apply { addSuppressed(original) }

        val suppressed = error.forLog().suppressed.single()

        assertEquals("java.lang.IllegalStateException: Bearer REDACTED", suppressed.toString())
        assertEquals(original.stackTrace.toList(), suppressed.stackTrace.toList())
    }

    @Test
    fun `cyclic and very long cause chains stay bounded`() {
        val first = IOException("a")
        val second = IOException("b", first)
        first.initCause(second)
        var chainLength = 0
        var current: Throwable? = first.forLog()
        while (current != null) {
            chainLength++
            current = current.cause
        }
        assertEquals(16, chainLength)

        var long: Throwable = IOException("root")
        repeat(40) { long = IOException("level $it", long) }
        chainLength = 0
        current = long.forLog()
        while (current != null) {
            chainLength++
            current = current.cause
        }
        assertEquals(16, chainLength)
    }
    @Test
    fun `plain messages with session words survive unchanged`() {
        val message = "Session refresh failed transiently; refresh token present, retrying in 5s"

        assertEquals(message, message.withoutRequestSecrets())
    }

    @Test
    fun `a whole JSON message keeps its other fields and loses credential values`() {
        val cleaned = """{"error":"invalid_grant","refresh_token":"v1.opaque","status":400}""".withoutRequestSecrets()

        assertTrue(cleaned.contains("invalid_grant"))
        assertTrue(cleaned.contains("400"))
        assertFalse(cleaned.contains("v1.opaque"))
    }

    @Test(timeout = 2_000)
    fun `an unterminated backslash-heavy credential value does not backtrack`() {
        val cleaned = ("{\"token\": \"" + "\\a".repeat(5_000)).withoutRequestSecrets()

        assertFalse(cleaned.contains("\\a\\a"))
    }

    @Test
    fun `a bearer value inside JSON keeps the closing quote, so the next credential is still found`() {
        val cleaned = """{"authorization":"Bearer abc","refresh_token":"v1.opaque"}""".withoutRequestSecrets()

        assertFalse(cleaned.contains("abc"))
        assertFalse(cleaned.contains("v1.opaque"))
    }

    @Test
    fun `a message too deeply nested to clean is withheld, never thrown`() {
        val deep = "[".repeat(200_000) + "]".repeat(200_000)

        val cleaned = deep.withoutRequestSecrets()

        assertTrue(cleaned == deep || cleaned.startsWith("[message withheld"))
    }

    @Test
    fun `the printed stack trace carries class names and no secret`() {
        val printed = IOException("Headers: [Authorization=[Bearer $jwt]]", IllegalStateException("token $jwt"))
            .forLog()
            .stackTraceToString()

        assertTrue(printed.startsWith("java.io.IOException: Headers: REDACTED"))
        assertTrue(printed.contains("Caused by: java.lang.IllegalStateException: token REDACTED"))
        assertFalse(printed.contains(jwt))
    }
}
