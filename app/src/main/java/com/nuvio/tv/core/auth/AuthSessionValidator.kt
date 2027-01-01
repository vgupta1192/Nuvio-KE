package com.nuvio.tv.core.auth

import io.github.jan.supabase.auth.Auth
import io.github.jan.supabase.exceptions.RestException
import io.ktor.client.plugins.ClientRequestException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal enum class AuthSessionValidationResult {
    VALID,
    INVALID_SESSION,
    EXPIRED_ACCESS_TOKEN,
    TRANSIENT_FAILURE
}

internal data class AuthSessionValidationOutcome(
    val result: AuthSessionValidationResult,
    val error: Throwable? = null
)

internal class AuthSessionValidator(
    private val auth: Auth
) {
    private val mutex = Mutex()
    @Volatile
    private var validatedAccessToken: String? = null

    suspend fun validate(force: Boolean): AuthSessionValidationOutcome =
        mutex.withLock {
            // No token here: the caller saw a user, so the session left in between (the same race as a
            // token that moves on mid-check); the next library status decides (round 3, 1f6c4f3e).
            val accessToken = auth.currentAccessTokenOrNull()?.takeIf { it.isNotBlank() }
                ?: return@withLock tokenMovedOnOutcome(error = null)
            if (!force && validatedAccessToken == accessToken) {
                return@withLock AuthSessionValidationOutcome(
                    AuthSessionValidationResult.VALID
                )
            }

            try {
                val remoteUser = auth.retrieveUserForCurrentSession(false)
                if (auth.currentAccessTokenOrNull() != accessToken) {
                    return@withLock tokenMovedOnOutcome(error = null)
                }
                val localUser = auth.currentUserOrNull()
                if (
                    localUser == null ||
                    remoteUser.id != localUser.id ||
                    remoteUser.email.isNullOrBlank()
                ) {
                    AuthSessionValidationOutcome(
                        AuthSessionValidationResult.INVALID_SESSION
                    )
                } else {
                    validatedAccessToken = accessToken
                    AuthSessionValidationOutcome(
                        AuthSessionValidationResult.VALID
                    )
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                if (auth.currentAccessTokenOrNull() != accessToken) {
                    return@withLock tokenMovedOnOutcome(error)
                }
                AuthSessionValidationOutcome(
                    result = when {
                        error.isJwtExpiredAuthError() ->
                            AuthSessionValidationResult.EXPIRED_ACCESS_TOKEN
                        error.isInvalidRemoteSessionError() ->
                            AuthSessionValidationResult.INVALID_SESSION
                        else ->
                            AuthSessionValidationResult.TRANSIENT_FAILURE
                    },
                    error = error
                )
            }
        }

    /**
     * The token moved on while this check ran (a library refresh or clear), so this check judged a token
     * that is no longer in use. A new session is VALID. With no session left this check never decides,
     * whatever the error (network, JWT expired, refused): the next library status does, NotAuthenticated
     * (a clear or sign-out, which owns the sign-out and its notice) or Authenticated (a refresh retry that
     * succeeded) (Spec 162 S6, Arshad 2026-11-28, escalation 02edbbc7). TRANSIENT_FAILURE keeps the cached
     * state until then.
     */
    private fun tokenMovedOnOutcome(error: Throwable?): AuthSessionValidationOutcome {
        if (auth.currentSessionOrNull() != null) {
            markCurrentSessionValidated()
            return AuthSessionValidationOutcome(AuthSessionValidationResult.VALID)
        }
        return AuthSessionValidationOutcome(AuthSessionValidationResult.TRANSIENT_FAILURE, error)
    }

    fun markCurrentSessionValidated() {
        validatedAccessToken = auth.currentAccessTokenOrNull()
    }

    fun reset() {
        validatedAccessToken = null
    }
}

private fun Throwable.isInvalidRemoteSessionError(): Boolean {
    findCause<RestException>()?.let { error ->
        if (
            isInvalidRemoteSessionResponse(
                statusCode = error.statusCode,
                message = "${error.error} ${error.description} ${error.message.orEmpty()}"
            )
        ) {
            return true
        }
    }

    findCause<ClientRequestException>()?.let { error ->
        if (
            isInvalidRemoteSessionResponse(
                statusCode = error.response.status.value,
                message = error.message.orEmpty()
            )
        ) {
            return true
        }
    }

    return isInvalidRemoteSessionResponse(
        statusCode = null,
        message = causeMessages()
    )
}
