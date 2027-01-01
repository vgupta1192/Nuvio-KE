package com.nuvio.tv.core.auth

import io.github.jan.supabase.auth.Auth
import io.github.jan.supabase.auth.user.UserInfo
import io.github.jan.supabase.auth.user.UserSession
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

/**
 * Spec 162 S6 (Arshad 2026-11-28, escalation 02edbbc7): when the access token moves on while a check
 * runs, the check never signs out. A new session is VALID; with none left it is TRANSIENT_FAILURE
 * whatever the error, since the library's clear queues the NotAuthenticated that owns the sign-out.
 * With the token unchanged the error decides as before.
 */
class AuthSessionValidatorTest {

    private fun user(id: String = "u1", email: String? = "a@example.com"): UserInfo = mockk {
        every { this@mockk.id } returns id
        every { this@mockk.email } returns email
    }

    /** Token A when the check starts, [after] once retrieveUser has run (or thrown). */
    private fun auth(after: String?, session: UserSession?, retrieve: () -> UserInfo): Auth {
        val auth = mockk<Auth>(relaxed = true)
        var retrieved = false
        every { auth.currentAccessTokenOrNull() } answers { if (retrieved) after else "token-a" }
        every { auth.currentSessionOrNull() } returns session
        every { auth.currentUserOrNull() } returns user()
        coEvery { auth.retrieveUserForCurrentSession(false) } answers {
            retrieved = true
            retrieve()
        }
        return auth
    }

    private fun validate(auth: Auth) = runBlocking { AuthSessionValidator(auth).validate(force = true) }

    private val network = IOException("Unable to resolve host")
    private val jwtExpired = IllegalStateException("401 JWT expired")
    private val sessionNotFound = IllegalStateException("session_not_found")

    @Test
    fun `token moved on with no session is transient whatever the error`() {
        listOf(network, jwtExpired, sessionNotFound).forEach { error ->
            val outcome = validate(auth(after = null, session = null) { throw error })
            assertEquals(error.message, AuthSessionValidationResult.TRANSIENT_FAILURE, outcome.result)
            assertSame(error, outcome.error)
        }
    }

    @Test
    fun `token moved on with no session after a successful lookup is transient`() {
        val outcome = validate(auth(after = null, session = null) { user() })
        assertEquals(AuthSessionValidationResult.TRANSIENT_FAILURE, outcome.result)
    }

    @Test
    fun `no token at the start is transient, not a sign-out`() {
        val auth = mockk<Auth>(relaxed = true)
        every { auth.currentAccessTokenOrNull() } returns null
        every { auth.currentSessionOrNull() } returns null
        assertEquals(AuthSessionValidationResult.TRANSIENT_FAILURE, validate(auth).result)
    }

    @Test
    fun `token moved on to a new session is valid`() {
        val session = mockk<UserSession>(relaxed = true)
        assertEquals(
            AuthSessionValidationResult.VALID,
            validate(auth(after = "token-b", session = session) { throw network }).result
        )
        assertEquals(
            AuthSessionValidationResult.VALID,
            validate(auth(after = "token-b", session = session) { user() }).result
        )
    }

    @Test
    fun `unchanged token keeps the error's own result`() {
        val session = mockk<UserSession>(relaxed = true)
        fun unchanged(error: Throwable) = validate(auth(after = "token-a", session = session) { throw error }).result
        assertEquals(AuthSessionValidationResult.TRANSIENT_FAILURE, unchanged(network))
        assertEquals(AuthSessionValidationResult.EXPIRED_ACCESS_TOKEN, unchanged(jwtExpired))
        assertEquals(AuthSessionValidationResult.INVALID_SESSION, unchanged(sessionNotFound))
        assertEquals(
            AuthSessionValidationResult.VALID,
            validate(auth(after = "token-a", session = session) { user() }).result
        )
    }
}
