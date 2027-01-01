package com.nuvio.tv.core.auth

import kotlinx.coroutines.CancellationException

/**
 * The one wrapper for signed-in sync calls. Refuses (throws, sending nothing) while [AuthManager.hasLiveSession] is
 * false, so a push never goes out as an anonymous caller and a pull never applies an anonymous answer over local
 * state (A8 Y5-1, ysosrs 7f6bdc045; Spec 162 S6 F1). Then runs [block]; if it fails with an expired JWT that
 * refreshes successfully, runs it once more (cancellation always propagates).
 */
internal suspend fun <T> AuthManager.withJwtRefreshRetry(block: suspend () -> T): T {
    check(hasLiveSession()) { "No signed-in session for sync" }
    return try {
        block()
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        if (!refreshSessionIfJwtExpired(error)) throw error
        block()
    }
}
