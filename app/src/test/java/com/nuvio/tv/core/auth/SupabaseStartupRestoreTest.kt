package com.nuvio.tv.core.auth

import io.github.jan.supabase.SupabaseClient
import io.github.jan.supabase.annotations.SupabaseInternal
import io.github.jan.supabase.auth.Auth
import io.github.jan.supabase.auth.MemoryCodeVerifierCache
import io.github.jan.supabase.auth.MemorySessionManager
import io.github.jan.supabase.auth.auth
import io.github.jan.supabase.auth.status.SessionStatus
import io.github.jan.supabase.auth.user.UserSession
import io.github.jan.supabase.createSupabaseClient
import io.ktor.client.engine.okhttp.OkHttp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds

/**
 * Spec 162 S6 F3 smoke + intent (a) through the real library, real supabase-kt 3.2.1 Auth plugin: with autoLoadFromStorage off the library starts at
 * NotAuthenticated(isSignOut = false), and cancelling the job that runs loadFromStorage stops the expired session's
 * refresh-retry loop, so a later server answer can never bring a signed-out session back.
 */
class SupabaseStartupRestoreTest {
    private lateinit var server: MockWebServer
    private val clients = mutableListOf<SupabaseClient>()

    @Before
    fun setUp() {
        server = MockWebServer().apply { start() }
    }

    @After
    fun tearDown() = runBlocking {
        clients.forEach { it.auth.close() }
        server.shutdown()
    }

    private fun expiredSession() = UserSession(
        accessToken = "expired-access",
        refreshToken = "saved-refresh",
        expiresIn = 3600L,
        tokenType = "bearer",
        user = null,
        expiresAt = Clock.System.now() - 1.hours
    )

    @OptIn(SupabaseInternal::class)
    private fun client(saved: UserSession?): Auth = createSupabaseClient(
        supabaseUrl = server.url("/").toString().trimEnd('/'),
        supabaseKey = "test-key"
    ) {
        httpEngine = OkHttp.create()
        httpConfig { installAuthRefreshRetryValidator() }
        install(Auth) {
            autoLoadFromStorage = false
            alwaysAutoRefresh = true
            autoSaveToStorage = true
            enableLifecycleCallbacks = false
            sessionManager = MemorySessionManager(saved)
            codeVerifierCache = MemoryCodeVerifierCache()
            retryDelay = 50.milliseconds
        }
    }.also { clients += it }.auth

    @Test
    fun `without auto load the library starts at a non-sign-out NotAuthenticated`() {
        val auth = client(expiredSession())

        assertEquals(SessionStatus.NotAuthenticated(isSignOut = false), auth.sessionStatus.value)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `cancelling the restore job stops the refresh retry before any import`() = runBlocking {
        val saved = expiredSession()
        val auth = client(saved)
        repeat(50) { server.enqueue(MockResponse().setResponseCode(503).setBody("{}")) }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val restore = scope.launch { auth.loadFromStorage() }
            withTimeout(5_000) { while (auth.sessionStatus.value !is SessionStatus.RefreshFailure) delay(10) }
            withTimeout(5_000) { while (server.requestCount < 2) delay(10) }

            restore.cancelAndJoin()
            // A request already written before the cancel may still be counted by the server's reader thread.
            delay(100)
            val requestsAtCancel = server.requestCount
            delay(400)

            assertEquals(requestsAtCancel, server.requestCount)
            assertTrue(auth.sessionStatus.value is SessionStatus.RefreshFailure)
            assertFalse(auth.sessionStatus.value is SessionStatus.Authenticated)
            assertEquals(saved.refreshToken, auth.sessionManager.loadSession()?.refreshToken)
        } finally {
            scope.cancel()
        }
    }
    // Intent (a) (A8 Y6-1): an app-key refusal on the library's own refresh is a network-class failure: the session is
    // kept and the library keeps retrying, with the validator having read the body.
    @Test
    fun `an app-key 401 on the refresh keeps the saved session and retries`() = runBlocking {
        val saved = expiredSession()
        val auth = client(saved)
        repeat(50) {
            server.enqueue(MockResponse().setResponseCode(401).setBody("""{"message":"Invalid API key"}"""))
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            scope.launch { auth.loadFromStorage() }
            withTimeout(5_000) { while (server.requestCount < 3) delay(10) }

            assertTrue(auth.sessionStatus.value is SessionStatus.RefreshFailure)
            assertEquals(saved.refreshToken, auth.sessionManager.loadSession()?.refreshToken)
        } finally {
            scope.cancel()
        }
    }

    // A real refusal (400, which the validator passes through unread) still ends the session, and the library marks it
    // a sign-out (isSignOut = true), the status AuthManager acts on (F3 ignores only isSignOut = false).
    @Test
    fun `a refused refresh token clears the session as a sign-out`() = runBlocking {
        val auth = client(expiredSession())
        server.enqueue(
            MockResponse().setResponseCode(400)
                .setBody("""{"error":"invalid_grant","error_description":"Invalid Refresh Token: Refresh Token Not Found"}""")
        )

        withTimeout(5_000) { auth.loadFromStorage() }

        assertEquals(SessionStatus.NotAuthenticated(isSignOut = true), auth.sessionStatus.value)
        assertNull(auth.sessionManager.loadSession())
        assertEquals(1, server.requestCount)
    }
}
