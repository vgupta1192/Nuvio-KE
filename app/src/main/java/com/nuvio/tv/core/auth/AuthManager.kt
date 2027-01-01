package com.nuvio.tv.core.auth

import android.os.SystemClock
import android.util.Log
import com.nuvio.tv.core.logging.diagnosticSummary
import com.nuvio.tv.core.logging.forLog
import com.nuvio.tv.core.util.StartupLatencyTrace
import com.nuvio.tv.data.local.AuthSessionNoticeDataStore
import com.nuvio.tv.data.remote.supabase.TvLoginExchangeResult
import com.nuvio.tv.data.remote.supabase.TvLoginPollResult
import com.nuvio.tv.data.remote.supabase.TvLoginStartResult
import com.nuvio.tv.domain.model.AuthState
import com.nuvio.tv.domain.model.ServerConfiguration
import io.github.jan.supabase.auth.Auth
import io.github.jan.supabase.auth.status.SessionStatus
import io.github.jan.supabase.postgrest.Postgrest
import io.ktor.client.plugins.ClientRequestException
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.plugins.ServerResponseException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import com.nuvio.tv.core.di.BackendAuth
import javax.inject.Singleton
import javax.net.ssl.SSLException

private const val TAG = "AuthManager"
/** How long the start gate may wait for a session restore before it renders as SignedOut. */
private const val AUTH_LOADING_TIMEOUT_MS = 20_000L
private const val AUTH_ENDPOINT_PASSWORD = "/auth/v1/token?grant_type=password"
private const val AUTH_ENDPOINT_REFRESH = "/auth/v1/token?grant_type=refresh_token"
private const val AUTH_ENDPOINT_START_TV_LOGIN = "/rest/v1/rpc/start_tv_login_session"
private const val AUTH_ENDPOINT_POLL_TV_LOGIN = "/rest/v1/rpc/poll_tv_login_session"
private const val AUTH_ENDPOINT_EXCHANGE_TV_LOGIN = "/functions/v1/tv-logins-exchange"
private val tvLoginRequestCounter = AtomicLong(0L)
private val authJsonMediaType = "application/json".toMediaType()

private enum class SessionRefreshResult {
    REFRESHED,
    INVALID_SESSION,
    TRANSIENT_FAILURE
}

private data class SessionRefreshOutcome(
    val result: SessionRefreshResult,
    val error: Throwable? = null
)

@Singleton
class AuthManager @Inject constructor(
    private val auth: Auth,
    private val postgrest: Postgrest,
    // Validated TLS for default and custom backends alike: passwords and tokens ride these calls.
    @param:BackendAuth private val authHttpClient: OkHttpClient,
    private val authSessionNoticeDataStore: AuthSessionNoticeDataStore,
    private val accountLocalDataResetService: AccountLocalDataResetService,
    private val serverConfiguration: ServerConfiguration
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val json = Json { ignoreUnknownKeys = true }
    private val refreshMutex = Mutex()
    private val sessionValidator = AuthSessionValidator(auth)

    private val _authState = MutableStateFlow<AuthState>(AuthState.Loading)
    val authState: StateFlow<AuthState> = _authState.asStateFlow()

    /**
     * Sent whenever a session was cleared or none was found (an explicit sign-out included), sometimes twice for one
     * end. A new sign-in the server refuses goes from signed out to signed out, which [authState] does not emit (Spec
     * 201 L9-08).
     */
    private val _sessionEnded = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val sessionEnded: SharedFlow<Unit> = _sessionEnded.asSharedFlow()

    private val _signingOut = MutableStateFlow(false)

    /** True while [startSignOut]'s sign-out runs, the local wipe included. */
    val signingOut: StateFlow<Boolean> = _signingOut.asStateFlow()

    /** From the user's sign-out until its session is cleared: a check still running must not sign this account in again. */
    @Volatile
    private var endingSession = false

    @Volatile
    private var cachedEffectiveUserId: String? = null
    @Volatile
    private var cachedEffectiveUserSourceUserId: String? = null

    /**
     * Spec 162 S6 F3: the startup restore runs here, not in the library (Auth autoLoadFromStorage = false,
     * SupabaseModule). In supabase-kt 3.2.1 an expired saved session's refresh-retry loop runs inside
     * loadFromStorage and clearSession() does not stop it, so a sign-out during the retry could be undone by a later
     * success; cancelling this job stops it (SupabaseStartupRestoreTest).
     */
    // Lazy so it exists before the status collector can reach stopSavedSessionRestore(); started after the collector.
    private val restoreJob: Job = scope.launch(start = CoroutineStart.LAZY) { restoreSavedSession() }

    init {
        observeSessionStatus()
        restoreJob.start()
        loadingWatchdog()
    }

    /**
     * A session restore that never answers (a backend the TV cannot reach, a stalled connect)
     * would leave [AuthState.Loading] up forever, and the start gate renders a blank screen while
     * Loading. After [AUTH_LOADING_TIMEOUT_MS] fall back to SignedOut: the start gate then shows
     * the sign-in screen. The session itself is untouched — a late restore still emits
     * Authenticated and flips the app back to the account.
     */
    private fun loadingWatchdog() {
        scope.launch {
            delay(AUTH_LOADING_TIMEOUT_MS)
            if (_authState.value is AuthState.Loading) {
                Log.w(TAG, "Auth still Loading after ${AUTH_LOADING_TIMEOUT_MS}ms; falling back to SignedOut so the start gate can render")
                _authState.value = AuthState.SignedOut
            }
        }
    }

    private suspend fun restoreSavedSession() {
        // Spec 177 S1: the saved-session read and its refresh retry are the app's own startup cost
        // before the first screen; `auth_session_restored` (below) closes it.
        StartupLatencyTrace.mark("auth_restore_start")
        val found = try {
            auth.loadFromStorage()
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (e: Exception) {
            // Unreadable storage is not a server refusal: open signed out, wiping nothing.
            Log.e(TAG, "Saved session could not be loaded", e.forLog())
            _authState.compareAndSet(AuthState.Loading, AuthState.SignedOut)
            return
        }
        Log.d(TAG, "Saved session restore settled found=$found")
        // No saved session: the path the library's own NotAuthenticated() took before F3.
        if (!found && _authState.value is AuthState.Loading) handleUnexpectedSignedOut()
    }

    private suspend fun stopSavedSessionRestore() {
        if (restoreJob.isActive) {
            Log.w(TAG, "Stopping the saved session restore")
            restoreJob.cancelAndJoin()
        }
    }

    private fun observeSessionStatus() {
        scope.launch {
            auth.sessionStatus.collect { status ->
                when (status) {
                    is SessionStatus.Authenticated -> {
                        // Spec 69 M1: restored session in hand; gate_auth_resolved follows the validation.
                        // On a signed-out start this first fires at sign-in instead (large t).
                        StartupLatencyTrace.markOnce("auth_session_restored")
                        val user = auth.currentUserOrNull()
                        val tokenPresent = auth.currentAccessTokenOrNull()?.isNotBlank() == true
                        Log.d(TAG, "SessionStatus.Authenticated userPresent=${user != null} emailPresent=${!user?.email.isNullOrBlank()} tokenPresent=$tokenPresent")
                        if (user != null) {
                            if (cachedEffectiveUserSourceUserId != user.id) {
                                cachedEffectiveUserId = null
                                cachedEffectiveUserSourceUserId = null
                            }
                            if (user.email.isNullOrBlank()) {
                                clearInvalidRemoteSession()
                            } else if (
                                validateAuthenticatedSession(force = false) &&
                                // Re-read across the validation's suspension: a session lost meanwhile leaves no
                                // user (the next library status decides), and a stale user must not become
                                // FullAccount or reset the explicit-logout marker (Spec 162 S6). endingSession covers a
                                // sign-out that has not cleared the session yet.
                                auth.currentUserOrNull()?.id == user.id && !endingSession
                            ) {
                                _authState.value = AuthState.FullAccount(userId = user.id, email = user.email!!)
                                authSessionNoticeDataStore.markNuvioAuthenticated()
                            }
                        } else {
                            clearInvalidRemoteSession()
                        }
                    }
                    // The library's NotAuthenticated(isSignOut = false) only marks "not loaded yet" with auto load off
                    // (AuthImpl.init); restoreSavedSession owns the no-session outcome (F3).
                    is SessionStatus.NotAuthenticated -> if (!status.isSignOut) {
                        Log.d(TAG, "SessionStatus.NotAuthenticated before the restore; waiting for it")
                    } else {
                        val session = auth.currentSessionOrNull()
                        val refreshToken = session?.refreshToken?.takeIf { it.isNotBlank() }
                        Log.d(TAG, "SessionStatus.NotAuthenticated refreshTokenPresent=${refreshToken != null} authState=${_authState.value.nameForLog()}")
                        if (refreshToken != null) {
                            scope.launch {
                                val outcome = refreshCurrentSessionSerialized(
                                    observedRefreshToken = refreshToken,
                                    reason = "Session became unauthenticated"
                                )
                                when (outcome.result) {
                                    SessionRefreshResult.REFRESHED -> Unit
                                    SessionRefreshResult.INVALID_SESSION -> {
                                        clearInvalidRemoteSession(outcome.error)
                                    }
                                    SessionRefreshResult.TRANSIENT_FAILURE -> {
                                        Log.w(TAG, "Session refresh failed transiently; keeping current auth state")
                                    }
                                }
                            }
                        } else {
                            handleUnexpectedSignedOut()
                        }
                    }
                    is SessionStatus.Initializing -> {
                        Log.d(TAG, "SessionStatus.Initializing")
                        _authState.value = AuthState.Loading
                    }
                    is SessionStatus.RefreshFailure -> resolveFromSavedLoginWhileRetrying()
                }
            }
        }
    }

    /**
     * Spec 162 S6 (Arshad be99d277): the library keeps retrying a failed refresh of the saved session (an app-key
     * refusal is retryable, AuthRefreshResponsePolicy) and holds no live session meanwhile, so AuthState would stay
     * Loading and the app blank. When a saved login exists, open signed in from it with sessionPending; the session
     * is kept, and hasLiveSession() stays false (withJwtRefreshRetry and the sign-in listeners send nothing) until
     * the library's retry succeeds (Authenticated publishes the unequal live FullAccount, F2) or the server refuses
     * the token (NotAuthenticated). A refresh failing mid-session (a live FullAccount, e.g. the box woke before the
     * network) marks it pending the same way, so recovery re-runs what the gap skipped (Arshad f339093a).
     */
    private suspend fun resolveFromSavedLoginWhileRetrying() {
        val current = _authState.value
        if (current is AuthState.FullAccount) {
            if (!current.sessionPending) {
                Log.d(TAG, "SessionStatus.RefreshFailure on a live account; marking it pending")
                _authState.compareAndSet(current, current.copy(sessionPending = true))
            }
            return
        }
        if (current !is AuthState.Loading) return
        val user = try {
            auth.sessionManager.loadSession()?.user
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (e: Exception) {
            Log.w(TAG, "SessionStatus.RefreshFailure: saved session unreadable; still waiting", e.forLog())
            return
        }
        val email = user?.email?.takeIf { it.isNotBlank() }
        Log.d(TAG, "SessionStatus.RefreshFailure savedUserPresent=${user != null} emailPresent=${email != null}")
        if (user == null || email == null) return
        if (cachedEffectiveUserSourceUserId != user.id) {
            cachedEffectiveUserId = null
            cachedEffectiveUserSourceUserId = null
        }
        _authState.compareAndSet(
            AuthState.Loading,
            AuthState.FullAccount(userId = user.id, email = email, sessionPending = true)
        )
    }

    val isAuthenticated: Boolean
        get() = _authState.value is AuthState.FullAccount

    val currentUserId: String?
        get() = when (val state = _authState.value) {
            is AuthState.FullAccount -> state.userId
            else -> null
        }

    /**
     * True while the signed-in account is also the user the auth library holds a session for. Without one,
     * a request would go out as an anonymous caller (A8 Y5-1).
     */
    fun hasLiveSession(): Boolean {
        val userId = currentUserId ?: return false
        return auth.currentUserOrNull()?.id == userId
    }

    /**
     * Returns the effective user ID for data operations.
     * For sync-linked devices, this returns the sync owner's user ID.
     * For direct users, returns their own user ID.
     */
    suspend fun getEffectiveUserId(fallbackToOwnIdOnFailure: Boolean = true): String? {
        val userId = currentUserId ?: return null
        if (cachedEffectiveUserSourceUserId != userId) {
            cachedEffectiveUserId = null
            cachedEffectiveUserSourceUserId = null
        }
        cachedEffectiveUserId?.let { return it }
        // Without a live session get_sync_owner would go out anonymously (Spec 162 S6 F1): nothing asked, nothing cached.
        if (!hasLiveSession()) return if (fallbackToOwnIdOnFailure) userId else null

        suspend fun resolveAndCache(): String {
            val result = postgrest.rpc("get_sync_owner")
            val effectiveId = result.decodeAs<String>()
            cachedEffectiveUserId = effectiveId
            cachedEffectiveUserSourceUserId = userId
            return effectiveId
        }

        return try {
            resolveAndCache()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (refreshSessionIfJwtExpired(e)) {
                return try {
                    resolveAndCache()
                } catch (retryCancellation: CancellationException) {
                    throw retryCancellation
                } catch (retryError: Exception) {
                    if (fallbackToOwnIdOnFailure) {
                        Log.e(TAG, "Failed to get effective user ID after refresh; falling back to own ID", retryError.forLog())
                        userId
                    } else {
                        Log.e(TAG, "Failed to get effective user ID after refresh", retryError.forLog())
                        null
                    }
                }
            }

            if (fallbackToOwnIdOnFailure) {
                Log.e(TAG, "Failed to get effective user ID, falling back to own ID", e.forLog())
                userId
            } else {
                Log.e(TAG, "Failed to get effective user ID", e.forLog())
                null
            }
        }
    }

    suspend fun signInWithEmail(email: String, password: String): Result<Unit> {
        return try {
            val payload = buildJsonObject {
                put("email", email)
                put("password", password)
            }.toString()
            val body = executeSupabaseJsonRequest(
                endpoint = AUTH_ENDPOINT_PASSWORD,
                url = supabaseUrl(AUTH_ENDPOINT_PASSWORD),
                headers = supabaseHeaders(),
                body = payload
            ).body
            val result = json.decodeFromString<TvLoginExchangeResult>(body)
            Log.d(TAG, "Sign in token response tokenType=${result.tokenType ?: "-"} expiresIn=${result.expiresIn ?: "-"} accessTokenPresent=${result.accessToken.isNotBlank()} refreshTokenPresent=${result.refreshToken.isNotBlank()}")
            auth.importTokenResponse(result)
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Sign in failed", e.forLog())
            Result.failure(e)
        }
    }

    /**
     * Signs out in the app's own scope, so leaving the screen that asked cannot stop it before the server answers (Spec
     * 201 L9-04). Ignored while one runs.
     */
    fun startSignOut() {
        if (!_signingOut.compareAndSet(expect = false, update = true)) return
        scope.launch {
            try {
                signOut()
            } finally {
                _signingOut.value = false
            }
        }
    }

    suspend fun signOut(explicit: Boolean = true) {
        stopSavedSessionRestore()
        sessionValidator.reset()
        endingSession = true
        try {
            if (explicit) {
                authSessionNoticeDataStore.markNuvioExplicitLogout()
            } else {
                authSessionNoticeDataStore.markUnexpectedNuvioLogoutIfNeeded()
            }
            endSession()
        } finally {
            endingSession = false
        }
        cachedEffectiveUserId = null
        cachedEffectiveUserSourceUserId = null
        _authState.value = AuthState.SignedOut
        accountLocalDataResetService.clearAfterSignOut()
    }

    /** Ends the session on the server, and on this TV whether or not the server took it. */
    private suspend fun endSession() {
        try {
            auth.signOut()
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (e: Exception) {
            // The library clears the saved session only after the server answered (supabase-kt 3.2.1): without this the
            // next start signs in again (Spec 201 L9-02).
            Log.e(TAG, "Sign out failed on the server; clearing the session on this TV", e.forLog())
            clearLocalSession(cause = e)
        }
    }

    suspend fun prepareForServerSwitch(): Result<Unit> {
        val hadSession = auth.currentSessionOrNull() != null || _authState.value is AuthState.FullAccount
        stopSavedSessionRestore()
        sessionValidator.reset()
        val sessionClearResult = try {
            auth.clearSession()
            Result.success(Unit)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (clearError: Exception) {
            Result.failure(clearError)
        }
        if (sessionClearResult.isFailure) return sessionClearResult
        cachedEffectiveUserId = null
        cachedEffectiveUserSourceUserId = null
        _authState.value = AuthState.SignedOut
        authSessionNoticeDataStore.markNuvioExplicitLogout()
        if (hadSession) accountLocalDataResetService.clearAfterSignOut()
        return Result.success(Unit)
    }

    private suspend fun handleUnexpectedSignedOut() {
        sessionValidator.reset()
        cachedEffectiveUserId = null
        cachedEffectiveUserSourceUserId = null
        _authState.value = AuthState.SignedOut
        if (authSessionNoticeDataStore.markUnexpectedNuvioLogoutIfNeeded()) {
            accountLocalDataResetService.clearAfterSignOut()
        }
        _sessionEnded.tryEmit(Unit)
    }

    suspend fun refreshSessionIfJwtExpired(error: Throwable): Boolean {
        if (!error.isJwtExpiredAuthError()) return false
        val refreshToken = auth.currentSessionOrNull()?.refreshToken?.takeIf { it.isNotBlank() }
            ?: run {
                // No session held right now is not a server refusal: keep the sign-in and local data (A8 Y5-1).
                Log.w(TAG, "JWT expired but no refresh token available; cannot refresh session")
                return false
            }
        val outcome = refreshCurrentSessionSerialized(
            observedRefreshToken = refreshToken,
            reason = "JWT expired"
        )
        // Only a refusal from the server (an error in hand) ends the session; a session that vanished
        // between the read above and the refresh is kept.
        if (outcome.result == SessionRefreshResult.INVALID_SESSION && outcome.error != null) {
            clearInvalidRemoteSession(outcome.error)
        }
        return outcome.result == SessionRefreshResult.REFRESHED
    }

    private suspend fun validateAuthenticatedSession(force: Boolean): Boolean =
        sessionValidator.validate(force).let { outcome ->
            when (outcome.result) {
                AuthSessionValidationResult.VALID -> true
                AuthSessionValidationResult.EXPIRED_ACCESS_TOKEN -> {
                    val error = outcome.error
                    if (error == null) {
                        clearInvalidRemoteSession()
                        false
                    } else {
                        val refreshed = refreshSessionIfJwtExpired(error)
                        if (refreshed) {
                            sessionValidator.markCurrentSessionValidated()
                            true
                        } else {
                            _authState.value !is AuthState.SignedOut
                        }
                    }
                }
                AuthSessionValidationResult.INVALID_SESSION -> {
                    outcome.error?.let { error ->
                        Log.w(TAG, "Supabase session is no longer active; clearing local authentication", error.forLog())
                    }
                    clearInvalidRemoteSession(outcome.error)
                    false
                }
                AuthSessionValidationResult.TRANSIENT_FAILURE -> {
                    Log.w(TAG, "Unable to validate Supabase session; keeping cached authentication", outcome.error?.forLog())
                    true
                }
            }
        }

    private suspend fun clearInvalidRemoteSession(error: Throwable? = null) {
        stopSavedSessionRestore()
        sessionValidator.reset()
        clearLocalSession(cause = error)
        handleUnexpectedSignedOut()
    }

    /** Drops the session held and saved on this TV, without asking the server. */
    private suspend fun clearLocalSession(cause: Throwable?) {
        try {
            auth.clearSession()
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (clearError: Throwable) {
            if (cause != null) clearError.addSuppressed(cause)
            Log.w(TAG, "Failed to clear the Supabase session", clearError.forLog())
        }
    }

    private suspend fun refreshCurrentSessionSerialized(
        observedRefreshToken: String?,
        reason: String
    ): SessionRefreshOutcome = refreshMutex.withLock {
        val currentRefreshToken = auth.currentSessionOrNull()?.refreshToken?.takeIf { it.isNotBlank() }
        if (currentRefreshToken == null) {
            Log.w(TAG, "$reason but no refresh token available; cannot refresh session")
            return@withLock SessionRefreshOutcome(SessionRefreshResult.INVALID_SESSION)
        }
        if (observedRefreshToken != null && currentRefreshToken != observedRefreshToken) {
            Log.d(TAG, "$reason; session was already refreshed by another request")
            return@withLock SessionRefreshOutcome(SessionRefreshResult.REFRESHED)
        }
        return@withLock try {
            Log.w(TAG, "$reason; refreshing Supabase session")
            val payload = buildJsonObject {
                put("refresh_token", currentRefreshToken)
            }.toString()
            val body = executeSupabaseJsonRequest(
                endpoint = AUTH_ENDPOINT_REFRESH,
                url = supabaseUrl(AUTH_ENDPOINT_REFRESH),
                headers = supabaseHeaders(),
                body = payload
            ).body
            val result = json.decodeFromString<TvLoginExchangeResult>(body)
            Log.d(TAG, "Supabase session refresh token response tokenType=${result.tokenType ?: "-"} expiresIn=${result.expiresIn ?: "-"} accessTokenPresent=${result.accessToken.isNotBlank()} refreshTokenPresent=${result.refreshToken.isNotBlank()}")
            if (auth.sessionStatus.value is SessionStatus.NotAuthenticated) {
                // Signed out while the refresh ran: importing it would sign the TV in again. RefreshFailure also holds no
                // session, but its login is kept, so there the new token is taken.
                Log.w(TAG, "$reason; the session ended during the refresh, dropping the new token")
                return@withLock SessionRefreshOutcome(SessionRefreshResult.INVALID_SESSION)
            }
            auth.importTokenResponse(result)
            SessionRefreshOutcome(SessionRefreshResult.REFRESHED)
        } catch (refreshCancellation: CancellationException) {
            throw refreshCancellation
        } catch (refreshError: Exception) {
            val result = refreshError.toSessionRefreshResult()
            if (result == SessionRefreshResult.INVALID_SESSION) {
                Log.e(TAG, "Supabase session refresh failed with invalid session", refreshError.forLog())
            } else {
                Log.w(TAG, "Supabase session refresh failed transiently", refreshError.forLog())
            }
            SessionRefreshOutcome(result, refreshError)
        }
    }

    suspend fun startTvLoginSession(
        deviceNonce: String,
        deviceName: String?,
        redirectBaseUrl: String,
        traceId: Long? = null
    ): Result<TvLoginStartResult> {
        val startedAtMs = SystemClock.elapsedRealtime()
        val trace = qrTrace(traceId)
        Log.d(TAG, "$trace startTvLoginSession begin deviceNamePresent=${!deviceName.isNullOrBlank()} redirectPresent=${redirectBaseUrl.isNotBlank()}")
        return try {
            val result = startTvLoginSessionRpc(
                deviceNonce = deviceNonce,
                deviceName = deviceName,
                redirectBaseUrl = redirectBaseUrl,
                traceId = traceId
            )
            Log.d(TAG, "$trace startTvLoginSession ok elapsedMs=${SystemClock.elapsedRealtime() - startedAtMs} codePresent=${result.code.isNotBlank()} urlLength=${result.webUrl.length} expiresAt=${result.expiresAt} pollInterval=${result.pollIntervalSeconds}")
            Result.success(result)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val message = e.markerText().orEmpty().lowercase()
            val shouldRetryLegacySignature = !deviceName.isNullOrBlank() &&
                message.contains("could not find the function") &&
                message.contains("start_tv_login_session") &&
                message.contains("p_device_name")

            if (shouldRetryLegacySignature) {
                return try {
                    Log.w(TAG, "$trace start_tv_login_session legacy signature detected; retrying without p_device_name elapsedMs=${SystemClock.elapsedRealtime() - startedAtMs} error=${e.diagnosticSummary()}")
                    val result = startTvLoginSessionRpc(
                        deviceNonce = deviceNonce,
                        deviceName = null,
                        redirectBaseUrl = redirectBaseUrl,
                        traceId = traceId
                    )
                    Log.d(TAG, "$trace startTvLoginSession legacy retry ok elapsedMs=${SystemClock.elapsedRealtime() - startedAtMs} codePresent=${result.code.isNotBlank()} urlLength=${result.webUrl.length} expiresAt=${result.expiresAt} pollInterval=${result.pollIntervalSeconds}")
                    Result.success(result)
                } catch (retryCancellation: CancellationException) {
                    throw retryCancellation
                } catch (retryError: Exception) {
                    Log.e(TAG, "$trace startTvLoginSession legacy retry failed elapsedMs=${SystemClock.elapsedRealtime() - startedAtMs} error=${retryError.diagnosticSummary()}", retryError.forLog())
                    Result.failure(retryError)
                }
            }

            Log.e(TAG, "$trace startTvLoginSession failed elapsedMs=${SystemClock.elapsedRealtime() - startedAtMs} error=${e.diagnosticSummary()}", e.forLog())
            Result.failure(e)
        }
    }

    private suspend fun startTvLoginSessionRpc(
        deviceNonce: String,
        deviceName: String?,
        redirectBaseUrl: String,
        traceId: Long?
    ): TvLoginStartResult {
        val startedAtMs = SystemClock.elapsedRealtime()
        val trace = qrTrace(traceId)
        val params = buildJsonObject {
            put("p_device_nonce", deviceNonce)
            put("p_redirect_base_url", redirectBaseUrl)
            if (!deviceName.isNullOrBlank()) put("p_device_name", deviceName)
        }
        Log.d(TAG, "$trace rpc start_tv_login_session request deviceNamePresent=${!deviceName.isNullOrBlank()}")
        val body = executeSupabaseJsonRequest(
            endpoint = AUTH_ENDPOINT_START_TV_LOGIN,
            url = supabaseUrl(AUTH_ENDPOINT_START_TV_LOGIN),
            headers = supabaseHeaders(),
            body = params.toString()
        ).body
        val results = json.decodeFromString<List<TvLoginStartResult>>(body)
        Log.d(TAG, "$trace rpc start_tv_login_session response rows=${results.size} elapsedMs=${SystemClock.elapsedRealtime() - startedAtMs}")
        return results.firstOrNull()
            ?: throw Exception("Empty response from start_tv_login_session")
    }

    suspend fun pollTvLoginSession(
        code: String,
        deviceNonce: String,
        traceId: Long? = null,
        attempt: Int? = null
    ): Result<TvLoginPollResult> {
        val startedAtMs = SystemClock.elapsedRealtime()
        val trace = qrTrace(traceId)
        return try {
            Log.d(TAG, "$trace pollTvLoginSession begin attempt=${attempt ?: "-"}")
            val params = buildJsonObject {
                put("p_code", code)
                put("p_device_nonce", deviceNonce)
            }
            val body = executeSupabaseJsonRequest(
                endpoint = AUTH_ENDPOINT_POLL_TV_LOGIN,
                url = supabaseUrl(AUTH_ENDPOINT_POLL_TV_LOGIN),
                headers = supabaseHeaders(),
                body = params.toString()
            ).body
            val results = json.decodeFromString<List<TvLoginPollResult>>(body)
            val result = results.firstOrNull()
                ?: throw Exception("Empty response from poll_tv_login_session")
            Log.d(TAG, "$trace pollTvLoginSession ok attempt=${attempt ?: "-"} rows=${results.size} status=${result.status} expiresAt=${result.expiresAt ?: "-"} pollInterval=${result.pollIntervalSeconds ?: "-"} elapsedMs=${SystemClock.elapsedRealtime() - startedAtMs}")
            Result.success(result)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "$trace pollTvLoginSession failed attempt=${attempt ?: "-"} elapsedMs=${SystemClock.elapsedRealtime() - startedAtMs} error=${e.diagnosticSummary()}", e.forLog())
            Result.failure(e)
        }
    }

    suspend fun exchangeTvLoginSession(
        code: String,
        deviceNonce: String,
        traceId: Long? = null
    ): Result<Unit> {
        val startedAtMs = SystemClock.elapsedRealtime()
        val trace = qrTrace(traceId)
        return try {
            val payload = buildJsonObject {
                put("code", code)
                put("device_nonce", deviceNonce)
            }.toString()
            val url = supabaseUrl(AUTH_ENDPOINT_EXCHANGE_TV_LOGIN)
            Log.d(TAG, "$trace exchangeTvLoginSession request payloadBytes=${payload.length}")
            val body = executeSupabaseJsonRequest(
                endpoint = AUTH_ENDPOINT_EXCHANGE_TV_LOGIN,
                url = url,
                headers = supabaseHeaders(),
                body = payload
            ).body
            val result = json.decodeFromString<TvLoginExchangeResult>(body)
            Log.d(TAG, "$trace exchangeTvLoginSession decoded tokenType=${result.tokenType ?: "-"} expiresIn=${result.expiresIn ?: "-"} accessTokenPresent=${result.accessToken.isNotBlank()} refreshTokenPresent=${result.refreshToken.isNotBlank()}")
            auth.importTokenResponse(result)
            Log.d(TAG, "$trace exchangeTvLoginSession imported auth token elapsedMs=${SystemClock.elapsedRealtime() - startedAtMs}")
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "$trace exchangeTvLoginSession failed elapsedMs=${SystemClock.elapsedRealtime() - startedAtMs} error=${e.diagnosticSummary()}", e.forLog())
            Result.failure(e)
        }
    }

    private suspend fun executeSupabaseJsonRequest(
        endpoint: String,
        url: String,
        headers: Map<String, String>,
        body: String,
        method: String = "POST"
    ): AuthHttpResponse {
        val requestId = tvLoginRequestCounter.incrementAndGet()
        return try {
            executeSupabaseJsonRequestAttempt(
                requestId = requestId,
                attempt = "primary",
                endpoint = endpoint,
                url = url,
                headers = headers,
                body = body,
                method = method
            )
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (primaryError: Exception) {
            val fallbackUrl = supabaseFallbackUrl(endpoint)
            if (fallbackUrl == null || !primaryError.shouldRetryWithAuthFallback()) {
                throw primaryError
            }
            Log.w(TAG, "auth request #$requestId endpoint=$endpoint retrying origin fallback reason=${primaryError.diagnosticSummary()}")
            try {
                executeSupabaseJsonRequestAttempt(
                    requestId = requestId,
                    attempt = "origin_fallback",
                    endpoint = endpoint,
                    url = fallbackUrl,
                    headers = headers,
                    body = body,
                    method = method
                )
            } catch (fallbackError: Exception) {
                fallbackError.addSuppressed(primaryError)
                throw fallbackError
            }
        }
    }

    private suspend fun executeSupabaseJsonRequestAttempt(
        requestId: Long,
        attempt: String,
        endpoint: String,
        url: String,
        headers: Map<String, String>,
        body: String,
        method: String
    ): AuthHttpResponse {
        val startedAtMs = SystemClock.elapsedRealtime()
        Log.d(TAG, "auth request #$requestId attempt=$attempt method=$method endpoint=$endpoint payloadBytes=${body.length}")
        val requestBuilder = Request.Builder().url(url)
        headers.forEach { (name, value) -> requestBuilder.header(name, value) }
        when (method.uppercase()) {
            "POST" -> requestBuilder.post(body.toRequestBody(authJsonMediaType))
            else -> error("Unsupported auth request method: $method")
        }
        val request = requestBuilder.build()
        return try {
            withContext(Dispatchers.IO) {
                authHttpClient.newCall(request).execute().use { response ->
                    val responseBody = response.body.string()
                    Log.d(TAG, "auth response #$requestId attempt=$attempt endpoint=$endpoint http=${response.code} success=${response.isSuccessful} bodyBytes=${responseBody.length} elapsedMs=${SystemClock.elapsedRealtime() - startedAtMs}")
                    if (!response.isSuccessful) {
                        // Error bodies only: success bodies carry tokens and the TV-login
                        // code/web URL, which the credential-key redaction does not catch.
                        Log.d(TAG, "auth response #$requestId error body=${redactAuthCredentials(responseBody).orEmpty()}")
                        throw AuthHttpException(endpoint, response.code, responseBody)
                    }
                    AuthHttpResponse(response.code, responseBody)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "auth request #$requestId attempt=$attempt endpoint=$endpoint failed elapsedMs=${SystemClock.elapsedRealtime() - startedAtMs} error=${e.diagnosticSummary()}", e.forLog())
            throw e
        }
    }

    private fun supabaseUrl(endpoint: String): String =
        "${serverConfiguration.backendUrl.trimEnd('/')}$endpoint"

    private fun supabaseFallbackUrl(endpoint: String): String? {
        val primary = serverConfiguration.backendUrl.trimEnd('/')
        val fallback = serverConfiguration.fallbackBackendUrl.orEmpty().trim().trimEnd('/')
        if (fallback.isBlank()) return null
        if (primary.equals(fallback, ignoreCase = true)) return null
        return "$fallback$endpoint"
    }

    private fun supabaseHeaders(accessToken: String? = null): Map<String, String> =
        buildMap {
            put("apikey", serverConfiguration.publishableKey)
            put("Content-Type", "application/json")
            put("Accept", "application/json")
            if (!accessToken.isNullOrBlank()) put("Authorization", "Bearer $accessToken")
        }
}

private data class AuthHttpResponse(
    val statusCode: Int,
    val body: String
)

// The body stays out of the message: messages reach logs (diagnosticSummary, stack traces)
// unredacted. Classification reads it through markerText() / responseBody.
internal class AuthHttpException(
    val endpoint: String,
    val statusCode: Int,
    val responseBody: String
) : Exception("Auth request failed endpoint=$endpoint status=$statusCode")

private fun qrTrace(traceId: Long?): String =
    if (traceId == null) "QR_LOGIN" else "QR_LOGIN[$traceId]"

internal fun AuthState.nameForLog(): String =
    when (this) {
        is AuthState.FullAccount -> "FullAccount"
        AuthState.Loading -> "Loading"
        AuthState.SignedOut -> "SignedOut"
    }

private fun Throwable.toSessionRefreshResult(): SessionRefreshResult {
    findCause<AuthHttpException>()?.let { error ->
        return if (isInvalidAuthRefreshResponse(error.statusCode, error.responseBody)) {
            SessionRefreshResult.INVALID_SESSION
        } else {
            SessionRefreshResult.TRANSIENT_FAILURE
        }
    }

    if (hasCause<HttpRequestTimeoutException>() ||
        hasCause<ServerResponseException>() ||
        hasCause<UnknownHostException>() ||
        hasCause<SocketTimeoutException>() ||
        hasCause<ConnectException>() ||
        hasCause<NoRouteToHostException>() ||
        hasCause<SSLException>() ||
        hasCause<IOException>()
    ) {
        return SessionRefreshResult.TRANSIENT_FAILURE
    }

    findCause<ClientRequestException>()?.let { error ->
        val status = error.response.status.value
        return if (isInvalidAuthRefreshResponse(status, error.message.orEmpty())) {
            SessionRefreshResult.INVALID_SESSION
        } else {
            SessionRefreshResult.TRANSIENT_FAILURE
        }
    }

    val message = causeMessages().lowercase()
    if (isInvalidAuthSessionMessage(message)) {
        return SessionRefreshResult.INVALID_SESSION
    }

    return SessionRefreshResult.TRANSIENT_FAILURE
}

private fun Throwable.shouldRetryWithAuthFallback(): Boolean {
    findCause<AuthHttpException>()?.let { error ->
        return error.statusCode in setOf(408, 500, 502, 503, 504, 520, 521, 522, 523, 524, 525, 526, 530) ||
            error.responseBody.contains("cloudflare", ignoreCase = true) ||
            error.responseBody.contains("cf-error-code", ignoreCase = true)
    }

    return hasCause<UnknownHostException>() ||
        hasCause<ConnectException>() ||
        hasCause<NoRouteToHostException>() ||
        hasCause<SSLException>()
}
