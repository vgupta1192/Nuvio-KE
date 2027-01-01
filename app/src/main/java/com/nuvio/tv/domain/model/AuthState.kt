package com.nuvio.tv.domain.model

sealed class AuthState {
    data object SignedOut : AuthState()
    data object Loading : AuthState()
    /**
     * [sessionPending]: opened from the saved login while the auth library still retries its refresh, so no request
     * can go out as this account yet (AuthManager.hasLiveSession). The live value that follows is unequal, so every
     * listener keyed on the state value runs again once the session is live (Spec 162 S6 F2); one keyed on a derived
     * Boolean would not.
     */
    data class FullAccount(
        val userId: String,
        val email: String,
        val sessionPending: Boolean = false
    ) : AuthState()
}
