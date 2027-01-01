package com.nuvio.tv.core.auth

import com.nuvio.tv.data.local.AuthSessionNoticeDataStore
import com.nuvio.tv.domain.model.AuthState
import com.nuvio.tv.domain.model.ServerConfiguration
import io.github.jan.supabase.SupabaseClient
import io.github.jan.supabase.auth.Auth
import io.github.jan.supabase.auth.MemoryCodeVerifierCache
import io.github.jan.supabase.auth.MemorySessionManager
import io.github.jan.supabase.auth.auth
import io.github.jan.supabase.auth.status.SessionStatus
import io.github.jan.supabase.auth.user.UserInfo
import io.github.jan.supabase.auth.user.UserSession
import io.github.jan.supabase.createSupabaseClient
import io.ktor.client.engine.okhttp.OkHttp
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Spec 201 L9-02, L9-04, L9-08: AuthManager over the real supabase-kt Auth plugin and a local server. */
class AuthSignOutTest {
    private lateinit var server: MockWebServer
    private lateinit var client: SupabaseClient
    private lateinit var manager: AuthManager
    private val reset = mockk<AccountLocalDataResetService>(relaxed = true)
    private val notices = mockk<AuthSessionNoticeDataStore>(relaxed = true)
    private val logouts = AtomicInteger()
    private var logoutAnswer: () -> MockResponse = { MockResponse().setResponseCode(204) }
    private var userAnswer: () -> MockResponse = {
        MockResponse().setHeader("Content-Type", "application/json")
            .setBody("""{"id":"u1","aud":"authenticated","email":"a@example.com"}""")
    }
    private var tokenAnswer: () -> MockResponse = { MockResponse().setResponseCode(400) }
    @Volatile private var hadAuth = false
    @Volatile private var explicitLogout = false

    @Before
    fun setUp() {
        server = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    if (request.path.orEmpty().startsWith("/auth/v1/logout")) {
                        logouts.incrementAndGet()
                        logoutAnswer()
                    } else if (request.path.orEmpty().startsWith("/auth/v1/token")) {
                        tokenAnswer()
                    } else {
                        userAnswer()
                    }
            }
            start()
        }
        // The store's own two flags (AuthSessionNoticeDataStore).
        coEvery { notices.markNuvioAuthenticated() } answers { hadAuth = true; explicitLogout = false }
        coEvery { notices.markNuvioExplicitLogout() } answers { hadAuth = false; explicitLogout = true }
        coEvery { notices.markUnexpectedNuvioLogoutIfNeeded() } answers {
            (hadAuth && !explicitLogout).also { hadAuth = false; explicitLogout = false }
        }
    }

    @After
    fun tearDown() = runBlocking {
        val scope = AuthManager::class.java.getDeclaredField("scope").apply { isAccessible = true }.get(manager) as CoroutineScope
        scope.coroutineContext[Job]!!.cancelAndJoin()
        client.auth.close()
        server.shutdown()
    }

    private fun session(email: String?) = UserSession(
        accessToken = "access",
        refreshToken = "refresh",
        expiresIn = 3600L,
        tokenType = "bearer",
        user = UserInfo(aud = "authenticated", id = "u1", email = email)
    )

    private fun open(saved: UserSession?) {
        client = createSupabaseClient(server.url("/").toString().trimEnd('/'), "test-key") {
            httpEngine = OkHttp.create()
            install(Auth) {
                autoLoadFromStorage = false
                enableLifecycleCallbacks = false
                sessionManager = MemorySessionManager(saved)
                codeVerifierCache = MemoryCodeVerifierCache()
            }
        }
        manager = AuthManager(
            client.auth, mockk(relaxed = true), OkHttpClient(), notices, reset,
            mockk<ServerConfiguration>(relaxed = true) {
                every { backendUrl } returns server.url("/").toString()
                every { fallbackBackendUrl } returns null
            }
        )
    }

    /** Signed in and recorded so: the manager writes the record just after it publishes the state. */
    private suspend fun awaitSignedIn() {
        awaitState { it is AuthState.FullAccount }
        withTimeout(5_000) { while (!hadAuth) delay(10) }
    }

    private suspend fun awaitState(wanted: (AuthState) -> Boolean) = withTimeout(5_000) { manager.authState.first(wanted) }

    @Test
    fun `a sign-out the server does not take still drops the saved login`() = runBlocking {
        listOf<() -> MockResponse>(
            { MockResponse().setResponseCode(500).setBody("{}") },
            { MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST) }
        ).forEachIndexed { round, answer ->
            if (round > 0) client.auth.close()
            logoutAnswer = answer
            open(session("a@example.com"))
            awaitSignedIn()

            manager.signOut()

            assertEquals(AuthState.SignedOut, manager.authState.value)
            assertNull(client.auth.sessionManager.loadSession())
            assertNull(client.auth.currentSessionOrNull())
            assertEquals(SessionStatus.NotAuthenticated(isSignOut = true), client.auth.sessionStatus.value)
            coVerify(exactly = round + 1) { reset.clearAfterSignOut() }
        }
    }

    @Test
    fun `a started sign-out runs on its own to the wipe, and a second press meanwhile does nothing`() = runBlocking {
        val answer = CountDownLatch(1)
        logoutAnswer = {
            answer.await(5, TimeUnit.SECONDS)
            MockResponse().setResponseCode(204)
        }
        open(session("a@example.com"))
        awaitSignedIn()

        manager.startSignOut()
        withTimeout(5_000) { while (logouts.get() == 0) delay(10) }
        manager.startSignOut()
        // Time for a second request, had the press started one.
        delay(200)
        // What the Sign out row shows while it waits (Spec 201 L9-04).
        assertTrue(manager.signingOut.value)
        answer.countDown()

        awaitState { it is AuthState.SignedOut }
        delay(300)
        assertFalse(manager.signingOut.value)
        coVerify(exactly = 1) { reset.clearAfterSignOut() }
        assertEquals(1, logouts.get())
    }

    @Test
    fun `a session check that ends during the sign-out does not bring the account back or wipe twice`() = runBlocking {
        open(session("a@example.com"))
        awaitSignedIn()
        val checkAnswer = CountDownLatch(1)
        val checks = AtomicInteger()
        userAnswer = {
            checks.incrementAndGet()
            checkAnswer.await(5, TimeUnit.SECONDS)
            MockResponse().setResponseCode(503).setBody("{}")
        }
        val answer = CountDownLatch(1)
        logoutAnswer = {
            answer.await(5, TimeUnit.SECONDS)
            MockResponse().setResponseCode(500).setBody("{}")
        }
        // A refreshed token, so the manager checks the session again.
        client.auth.importSession(session("a@example.com").copy(accessToken = "access-2"))
        withTimeout(5_000) { while (checks.get() == 0) delay(10) }

        manager.startSignOut()
        withTimeout(5_000) { while (logouts.get() == 0) delay(10) }
        checkAnswer.countDown()
        delay(300)
        answer.countDown()

        awaitState { it is AuthState.SignedOut }
        delay(300)
        assertEquals(AuthState.SignedOut, manager.authState.value)
        coVerify(exactly = 1) { notices.markNuvioAuthenticated() }
        coVerify(exactly = 1) { reset.clearAfterSignOut() }
    }

    @Test
    fun `a token refresh that answers after the sign-out does not sign the TV in again`() = runBlocking {
        val answer = CountDownLatch(1)
        val refreshes = AtomicInteger()
        tokenAnswer = {
            refreshes.incrementAndGet()
            answer.await(5, TimeUnit.SECONDS)
            MockResponse().setHeader("Content-Type", "application/json")
                .setBody("""{"access_token":"access-2","refresh_token":"refresh-2","expires_in":3600,"token_type":"bearer"}""")
        }
        open(session("a@example.com"))
        awaitSignedIn()
        val refresh = async(Dispatchers.IO) { manager.refreshSessionIfJwtExpired(IllegalStateException("JWT expired")) }
        withTimeout(5_000) { while (refreshes.get() == 0) delay(10) }

        manager.signOut()
        answer.countDown()

        assertEquals(false, withTimeout(5_000) { refresh.await() })
        assertNull(client.auth.sessionManager.loadSession())
        assertEquals(AuthState.SignedOut, manager.authState.value)
    }

    @Test
    fun `a new session without an email is reported as ended although the state stays signed out`() = runBlocking {
        open(saved = null)
        awaitState { it is AuthState.SignedOut }
        val cleared = SessionStatus.NotAuthenticated(isSignOut = true)
        val ended = async(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
            // Skips the one the start without a saved session may still be sending.
            manager.sessionEnded.first { client.auth.sessionStatus.value == cleared }
        }

        client.auth.importSession(session(email = null))

        withTimeout(5_000) { ended.await() }
        assertEquals(AuthState.SignedOut, manager.authState.value)
        assertNull(client.auth.sessionManager.loadSession())
    }
}
