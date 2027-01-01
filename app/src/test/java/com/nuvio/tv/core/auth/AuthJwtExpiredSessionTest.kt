package com.nuvio.tv.core.auth

import com.nuvio.tv.data.local.AuthSessionNoticeDataStore
import com.nuvio.tv.domain.model.AuthState
import com.nuvio.tv.domain.model.ServerConfiguration
import io.github.jan.supabase.auth.Auth
import io.github.jan.supabase.auth.AuthConfig
import io.github.jan.supabase.auth.SessionManager
import io.github.jan.supabase.auth.status.RefreshFailureCause
import io.github.jan.supabase.auth.status.SessionStatus
import io.github.jan.supabase.auth.user.UserInfo
import io.github.jan.supabase.auth.user.UserSession
import io.github.jan.supabase.postgrest.Postgrest
import io.mockk.coEvery
import io.mockk.Called
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.IOException
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** A8 Y5-1 (ysosrs 7f6bdc045): a JWT-expired error with no session held is no reason to sign out and wipe. */
class AuthJwtExpiredSessionTest {
    private class Fixture(
        val auth: Auth,
        val reset: AccountLocalDataResetService,
        val manager: AuthManager,
        val notices: AuthSessionNoticeDataStore,
        val status: MutableStateFlow<SessionStatus>,
        val postgrest: Postgrest
    )

    /** [restore] stands in for auth.loadFromStorage(); by default it never settles, like the library's retry loop. */
    private fun fixture(
        restore: suspend () -> Boolean = { awaitCancellation() },
        initialStatus: SessionStatus = SessionStatus.Initializing
    ): Fixture {
        val auth = mockk<Auth>(relaxed = true)
        val status = MutableStateFlow(initialStatus)
        every { auth.sessionStatus } returns status
        // loadFromStorage()'s default argument reads config (a generic getter a relaxed mock cannot answer).
        every { auth.config } returns AuthConfig()
        coEvery { auth.loadFromStorage(any()) } coAnswers { restore() }
        val notices = mockk<AuthSessionNoticeDataStore>(relaxed = true)
        coEvery { notices.markUnexpectedNuvioLogoutIfNeeded() } returns true
        val reset = mockk<AccountLocalDataResetService>(relaxed = true)
        val postgrest = mockk<Postgrest>(relaxed = true)
        val manager = AuthManager(
            auth,
            postgrest,
            OkHttpClient(),
            notices,
            reset,
            mockk<ServerConfiguration>(relaxed = true)
        )
        return Fixture(auth, reset, manager, notices, status, postgrest)
    }

    private suspend fun Fixture.close() {
        val scope = manager.javaClass.getDeclaredField("scope").apply { isAccessible = true }.get(manager) as CoroutineScope
        scope.coroutineContext[Job]!!.cancelAndJoin()
    }

    private fun Fixture.assertSignInKept() {
        coVerify(exactly = 0) { auth.clearSession() }
        coVerify(exactly = 0) { reset.clearAfterSignOut() }
        assertNotEquals(AuthState.SignedOut, manager.authState.value)
    }

    @Test
    fun `jwt expired with no session held keeps the sign-in and local data`() = runBlocking {
        val fixture = fixture()
        try {
            every { fixture.auth.currentSessionOrNull() } returns null

            assertFalse(fixture.manager.refreshSessionIfJwtExpired(IllegalStateException("JWT expired")))

            fixture.assertSignInKept()
        } finally {
            fixture.close()
        }
    }

    @Test
    fun `jwt expired keeps the sign-in when the session is gone by the time the refresh starts`() = runBlocking {
        val fixture = fixture()
        try {
            val session = UserSession(
                accessToken = "access",
                refreshToken = "refresh",
                expiresIn = 3600L,
                tokenType = "bearer",
                user = null
            )
            every { fixture.auth.currentSessionOrNull() } returnsMany listOf(session, null)

            assertFalse(fixture.manager.refreshSessionIfJwtExpired(IllegalStateException("JWT expired")))

            fixture.assertSignInKept()
        } finally {
            fixture.close()
        }
    }

    // Spec 162 S6 round 3 (1f6c4f3e): the session lost during validation leaves no user, so the Authenticated
    // handler neither sets FullAccount nor resets the explicit-logout marker.
    @Test
    fun `a session lost during validation does not become FullAccount`() = runBlocking {
        val fixture = fixture()
        try {
            val user = mockk<UserInfo> {
                every { id } returns "u1"
                every { email } returns "a@example.com"
            }
            var lost = false
            every { fixture.auth.currentUserOrNull() } answers { if (lost) null else user }
            every { fixture.auth.currentAccessTokenOrNull() } answers { if (lost) null else "token-a" }
            every { fixture.auth.currentSessionOrNull() } returns null
            coEvery { fixture.auth.retrieveUserForCurrentSession(false) } answers {
                lost = true
                throw IOException("Unable to resolve host")
            }
            val session = UserSession(
                accessToken = "token-a",
                refreshToken = "refresh",
                expiresIn = 3600L,
                tokenType = "bearer",
                user = null
            )

            fixture.status.value = SessionStatus.Authenticated(session)
            withTimeout(2_000) { while (!lost) delay(10) }
            delay(100)

            assertFalse(fixture.manager.authState.value is AuthState.FullAccount)
            coVerify(exactly = 0) { fixture.notices.markNuvioAuthenticated() }
            fixture.assertSignInKept()
        } finally {
            fixture.close()
        }
    }

    // Spec 162 S6 (Arshad be99d277): a saved login whose refresh keeps failing (app-key 401, retryable) opens
    // signed in instead of a blank screen, keeping the session for the library's retry.
    @Test
    fun `refresh failure with a saved login opens signed in and keeps the session`() = runBlocking {
        val fixture = fixture()
        try {
            val user = mockk<UserInfo> {
                every { id } returns "u1"
                every { email } returns "a@example.com"
            }
            val saved = UserSession(
                accessToken = "expired",
                refreshToken = "refresh",
                expiresIn = 3600L,
                tokenType = "bearer",
                user = user
            )
            val sessionManager = mockk<SessionManager>()
            coEvery { sessionManager.loadSession() } returns saved
            every { fixture.auth.sessionManager } returns sessionManager
            every { fixture.auth.currentSessionOrNull() } returns null
            every { fixture.auth.currentUserOrNull() } returns null

            fixture.status.value = SessionStatus.RefreshFailure(
                RefreshFailureCause.NetworkError(TransientAuthRefreshException(401))
            )
            withTimeout(2_000) { while (fixture.manager.authState.value is AuthState.Loading) delay(10) }

            assertEquals(
                AuthState.FullAccount(userId = "u1", email = "a@example.com", sessionPending = true),
                fixture.manager.authState.value
            )
            assertFalse(fixture.manager.hasLiveSession())
            // F1: no get_sync_owner without a live session; own id only as the asked-for fallback, nothing cached.
            assertEquals("u1", fixture.manager.getEffectiveUserId())
            assertNull(fixture.manager.getEffectiveUserId(fallbackToOwnIdOnFailure = false))
            verify { fixture.postgrest wasNot Called }
            coVerify(exactly = 0) { fixture.notices.markNuvioAuthenticated() }
            fixture.assertSignInKept()
        } finally {
            fixture.close()
        }
    }

    @Test
    fun `refresh failure without a saved login keeps waiting`() = runBlocking {
        val fixture = fixture()
        try {
            val sessionManager = mockk<SessionManager>()
            coEvery { sessionManager.loadSession() } returns null
            every { fixture.auth.sessionManager } returns sessionManager
            every { fixture.auth.currentSessionOrNull() } returns null

            fixture.status.value = SessionStatus.RefreshFailure(
                RefreshFailureCause.NetworkError(TransientAuthRefreshException(401))
            )
            coVerify(timeout = 2_000) { sessionManager.loadSession() }
            assertEquals(AuthState.Loading, fixture.manager.authState.value)
            fixture.assertSignInKept()
        } finally {
            fixture.close()
        }
    }
    // Spec 162 S6 F2: the library's retry succeeding publishes the live FullAccount, an unequal value, so every
    // FullAccount listener runs again with a session.
    @Test
    fun `retry success after the pending open publishes the live FullAccount`() = runBlocking {
        val fixture = fixture()
        try {
            val user = mockk<UserInfo> {
                every { id } returns "u1"
                every { email } returns "a@example.com"
            }
            val saved = UserSession(
                accessToken = "expired",
                refreshToken = "refresh",
                expiresIn = 3600L,
                tokenType = "bearer",
                user = user
            )
            val sessionManager = mockk<SessionManager>()
            coEvery { sessionManager.loadSession() } returns saved
            every { fixture.auth.sessionManager } returns sessionManager
            var live = false
            every { fixture.auth.currentUserOrNull() } answers { if (live) user else null }
            every { fixture.auth.currentAccessTokenOrNull() } answers { if (live) "token-new" else null }
            every { fixture.auth.currentSessionOrNull() } answers { if (live) saved else null }
            coEvery { fixture.auth.retrieveUserForCurrentSession(false) } returns user
            val seen = mutableListOf<AuthState>()
            val collector = launch(Dispatchers.IO) { fixture.manager.authState.collect { seen += it } }
            // Subscribed (its first value, Loading, is in) before the pending value can be published and replaced.
            withTimeout(2_000) { while (seen.isEmpty()) delay(10) }

            fixture.status.value = SessionStatus.RefreshFailure(
                RefreshFailureCause.NetworkError(TransientAuthRefreshException(503))
            )
            withTimeout(2_000) { while ((fixture.manager.authState.value as? AuthState.FullAccount)?.sessionPending != true) delay(10) }
            assertFalse(fixture.manager.hasLiveSession())

            live = true
            fixture.status.value = SessionStatus.Authenticated(saved.copy(accessToken = "token-new"))
            withTimeout(2_000) { while ((fixture.manager.authState.value as? AuthState.FullAccount)?.sessionPending != false) delay(10) }
            delay(50)
            collector.cancelAndJoin()

            assertEquals(AuthState.FullAccount(userId = "u1", email = "a@example.com"), fixture.manager.authState.value)
            assertTrue(fixture.manager.hasLiveSession())
            assertTrue(seen.contains(AuthState.FullAccount(userId = "u1", email = "a@example.com", sessionPending = true)))
            fixture.assertSignInKept()
        } finally {
            fixture.close()
        }
    }

    // Spec 162 S6 F3 (round 4): a sign-out from the pending open stops the restore first, and a later RefreshFailure
    // does not reopen the account.
    @Test
    fun `sign-out from the pending open cancels the restore and stays signed out`() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        val fixture = fixture(restore = {
            started.complete(Unit)
            try {
                awaitCancellation()
            } finally {
                cancelled.complete(Unit)
            }
        })
        try {
            val user = mockk<UserInfo> {
                every { id } returns "u1"
                every { email } returns "a@example.com"
            }
            val sessionManager = mockk<SessionManager>()
            coEvery { sessionManager.loadSession() } returns UserSession(
                accessToken = "expired",
                refreshToken = "refresh",
                expiresIn = 3600L,
                tokenType = "bearer",
                user = user
            )
            every { fixture.auth.sessionManager } returns sessionManager
            every { fixture.auth.currentSessionOrNull() } returns null
            every { fixture.auth.currentUserOrNull() } returns null
            withTimeout(2_000) { started.await() }
            fixture.status.value = SessionStatus.RefreshFailure(
                RefreshFailureCause.NetworkError(TransientAuthRefreshException(503))
            )
            withTimeout(2_000) { while ((fixture.manager.authState.value as? AuthState.FullAccount)?.sessionPending != true) delay(10) }

            fixture.manager.signOut()

            withTimeout(2_000) { cancelled.await() }
            assertEquals(AuthState.SignedOut, fixture.manager.authState.value)
            // A later retry failure (a new cause instance, so the flow emits) must not reopen the account; the
            // handler returns before reading the saved session when the state is not Loading.
            fixture.status.value = SessionStatus.RefreshFailure(
                RefreshFailureCause.NetworkError(TransientAuthRefreshException(503))
            )
            delay(200)
            assertEquals(AuthState.SignedOut, fixture.manager.authState.value)
            coVerify(exactly = 1) { sessionManager.loadSession() }
        } finally {
            fixture.close()
        }
    }

    // Unreadable storage is not a server refusal: signed out, no unexpected-logout notice, no wipe.
    @Test
    fun `an unreadable saved session opens signed out without a wipe`() = runBlocking {
        // The library's own first status: from Initializing, a collector that starts after the restore failed would set Loading again.
        val fixture = fixture(
            restore = { throw IOException("corrupt session storage") },
            initialStatus = SessionStatus.NotAuthenticated(isSignOut = false)
        )
        try {
            withTimeout(2_000) { while (fixture.manager.authState.value !is AuthState.SignedOut) delay(10) }

            coVerify(exactly = 0) { fixture.reset.clearAfterSignOut() }
            coVerify(exactly = 0) { fixture.notices.markUnexpectedNuvioLogoutIfNeeded() }
        } finally {
            fixture.close()
        }
    }

    // Spec 162 S6 F3: no saved session settles signed out through the old no-session path, once; the library's
    // NotAuthenticated(isSignOut = false) is not acted on by itself. It is the collector's first value here (StateFlow
    // delivers the current value on subscribe), and the RefreshFailure after it proves the collector got past it.
    @Test
    fun `no saved session settles signed out`() = runBlocking {
        val settle = CompletableDeferred<Boolean>()
        val fixture = fixture(
            restore = { settle.await() },
            initialStatus = SessionStatus.NotAuthenticated(isSignOut = false)
        )
        try {
            val sessionManager = mockk<SessionManager>()
            coEvery { sessionManager.loadSession() } returns null
            every { fixture.auth.sessionManager } returns sessionManager
            // Let the collector subscribe and read the initial value before the next status replaces it.
            withTimeout(2_000) { while (fixture.status.subscriptionCount.value == 0) delay(10) }
            delay(50)
            fixture.status.value = SessionStatus.RefreshFailure(
                RefreshFailureCause.NetworkError(TransientAuthRefreshException(503))
            )
            coVerify(timeout = 2_000) { sessionManager.loadSession() }
            assertEquals(AuthState.Loading, fixture.manager.authState.value)
            coVerify(exactly = 0) { fixture.notices.markUnexpectedNuvioLogoutIfNeeded() }

            settle.complete(false)
            withTimeout(2_000) { while (fixture.manager.authState.value !is AuthState.SignedOut) delay(10) }
            coVerify(exactly = 1) { fixture.notices.markUnexpectedNuvioLogoutIfNeeded() }
        } finally {
            fixture.close()
        }
    }
    // Arshad f339093a: a refresh failing mid-session (box woke before the network) marks the live account pending, so
    // the recovery publishes an unequal live value and every FullAccount listener runs again.
    @Test
    fun `a refresh failing mid-session marks the account pending until the retry succeeds`() = runBlocking {
        val fixture = fixture()
        try {
            val user = mockk<UserInfo> {
                every { id } returns "u1"
                every { email } returns "a@example.com"
            }
            val session = UserSession(
                accessToken = "token-a",
                refreshToken = "refresh",
                expiresIn = 3600L,
                tokenType = "bearer",
                user = user
            )
            var live = true
            every { fixture.auth.currentUserOrNull() } answers { if (live) user else null }
            every { fixture.auth.currentAccessTokenOrNull() } answers { if (live) "token-a" else null }
            every { fixture.auth.currentSessionOrNull() } answers { if (live) session else null }
            coEvery { fixture.auth.retrieveUserForCurrentSession(false) } returns user
            val liveAccount = AuthState.FullAccount(userId = "u1", email = "a@example.com")

            fixture.status.value = SessionStatus.Authenticated(session)
            withTimeout(2_000) { while (fixture.manager.authState.value != liveAccount) delay(10) }

            live = false
            fixture.status.value = SessionStatus.RefreshFailure(
                RefreshFailureCause.NetworkError(IOException("Unable to resolve host"))
            )
            withTimeout(2_000) { while (fixture.manager.authState.value != liveAccount.copy(sessionPending = true)) delay(10) }
            assertFalse(fixture.manager.hasLiveSession())

            live = true
            fixture.status.value = SessionStatus.Authenticated(session.copy(accessToken = "token-b"))
            withTimeout(2_000) { while (fixture.manager.authState.value != liveAccount) delay(10) }
            assertTrue(fixture.manager.hasLiveSession())
            fixture.assertSignInKept()
        } finally {
            fixture.close()
        }
    }

    // F3: a server switch while the saved session's restore still retries stops the restore first.
    @Test
    fun `a server switch during the restore cancels it`() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        val fixture = fixture(restore = {
            started.complete(Unit)
            try {
                awaitCancellation()
            } finally {
                cancelled.complete(Unit)
            }
        })
        try {
            withTimeout(2_000) { started.await() }

            assertTrue(fixture.manager.prepareForServerSwitch().isSuccess)

            withTimeout(2_000) { cancelled.await() }
            assertEquals(AuthState.SignedOut, fixture.manager.authState.value)
        } finally {
            fixture.close()
        }
    }
}
