package com.nuvio.tv.core.sync

import com.nuvio.tv.core.auth.AuthManager
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.data.local.StartupSyncPreferences
import com.nuvio.tv.domain.model.AuthState
import com.nuvio.tv.domain.model.UserProfile
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * Spec 162 S6: the startup pull waits for a live session (F2) and pulls the stored profile, also when a forced
 * resync was parked behind a running pull (A8 Y5-1); failed per-profile pushes are re-sent before the download
 * (7799fdea, f339093a). By default the profiles pull fails, so a pass only shows which profile it started for
 * (StartupSyncPreferences.getState is its first read).
 */
class StartupSyncServiceTest {
    private class Fixture(
        val service: StartupSyncService,
        val authState: MutableStateFlow<AuthState>,
        val storedProfileId: MutableStateFlow<Int?>,
        val preferences: StartupSyncPreferences,
        val profileSync: ProfileSyncService,
        val authManager: AuthManager,
        val addonSync: AddonSyncService,
        val homeCatalogSync: HomeCatalogSettingsSyncService,
        val pushHealth: SyncPushHealth,
        val live: () -> Unit
    )

    private fun fixture(
        initial: AuthState,
        liveAtStart: Boolean,
        profilesPull: Result<List<UserProfile>> = Result.failure(IOException("offline")),
        pushHealth: SyncPushHealth = SyncPushHealth(),
        addonPush: Result<Unit> = Result.success(Unit)
    ): Fixture {
        val addonSync = mockk<AddonSyncService>(relaxed = true)
        // As the real service: every push records its outcome in push health.
        coEvery { addonSync.pushToRemote(any()) } answers {
            addonPush.also { pushHealth.record(SyncDomain.ADDONS, firstArg(), it) }
        }
        var live = liveAtStart
        val authState = MutableStateFlow(initial)
        val authManager = mockk<AuthManager>(relaxed = true) {
            every { this@mockk.authState } returns authState
            every { hasLiveSession() } answers { live }
        }
        val storedProfileId = MutableStateFlow<Int?>(3)
        val profileManager = mockk<ProfileManager>(relaxed = true) {
            every { activeProfileId } returns MutableStateFlow(1)
            every { this@mockk.storedActiveProfileId } returns storedProfileId
        }
        val profileSync = mockk<ProfileSyncService>(relaxed = true)
        coEvery { profileSync.pullFromRemote(any()) } returns profilesPull
        coEvery { profileSync.pushToRemote() } returns Result.success(Unit)
        // Result is a value class: steps outside their own try get explicit answers.
        coEvery { addonSync.fetchAndApplyRemoteAddonUrls(any()) } returns Result.success(emptyList())
        val profileSettingsSync = mockk<ProfileSettingsSyncService>(relaxed = true)
        coEvery { profileSettingsSync.pullCurrentProfileFromRemote(any()) } returns Result.success(false)
        val collectionSync = mockk<CollectionSyncService>(relaxed = true)
        coEvery { collectionSync.pullFromRemote(any()) } returns Result.success(false)
        val homeCatalogSync = mockk<HomeCatalogSettingsSyncService>(relaxed = true)
        coEvery { homeCatalogSync.pullFromRemote(any()) } returns Result.success(false)
        coEvery { homeCatalogSync.pushToRemote(any(), any()) } returns Result.success(Unit)
        val preferences = mockk<StartupSyncPreferences>(relaxed = true)
        val service = StartupSyncService(
            authManager = authManager,
            addonSyncService = addonSync,
            collectionSyncService = collectionSync,
            homeCatalogSettingsSyncService = homeCatalogSync,
            watchProgressSyncService = mockk(relaxed = true),
            librarySyncService = mockk(relaxed = true),
            watchedItemsSyncService = mockk(relaxed = true),
            profileSettingsSyncService = profileSettingsSync,
            profileSyncService = profileSync,
            addonRepository = mockk(relaxed = true),
            libraryRepository = mockk(relaxed = true),
            watchProgressPreferences = mockk(relaxed = true),
            profileManager = profileManager,
            startupSyncPreferences = preferences,
            pushHealth = pushHealth,
            cwEnrichmentCache = mockk(relaxed = true)
        )
        return Fixture(
            service, authState, storedProfileId, preferences, profileSync, authManager, addonSync, homeCatalogSync, pushHealth
        ) {
            live = true
        }
    }

    private suspend fun Fixture.close() {
        val scope = service.javaClass.getDeclaredField("scope").apply { isAccessible = true }.get(service) as CoroutineScope
        scope.coroutineContext[Job]!!.cancelAndJoin()
    }

    @Test
    fun `a pending FullAccount starts no pull and the live one pulls the stored profile`() = runBlocking {
        val fixture = fixture(
            initial = AuthState.FullAccount(userId = "u1", email = "a@example.com", sessionPending = true),
            liveAtStart = false
        )
        try {
            // The pending pass reached the live-session check in scheduleStartupPull and stopped there.
            verify(timeout = 2_000) { fixture.authManager.hasLiveSession() }
            coVerify(exactly = 0) { fixture.preferences.getState(any()) }
            coVerify(exactly = 0) { fixture.profileSync.pullFromRemote(any()) }

            fixture.live()
            fixture.authState.value = AuthState.FullAccount(userId = "u1", email = "a@example.com")

            coVerify(timeout = 2_000) { fixture.preferences.getState(3) }
            coVerify(timeout = 2_000) { fixture.profileSync.pullFromRemote(any()) }
            coVerify(exactly = 0) { fixture.preferences.getState(1) }
        } finally {
            fixture.close()
        }
    }

    @Test
    fun `a forced resync parked behind a running pull re-runs for the profile it named`() = runBlocking {
        val fixture = fixture(
            initial = AuthState.FullAccount(userId = "u1", email = "a@example.com"),
            liveAtStart = true
        )
        try {
            coVerify(timeout = 2_000) { fixture.preferences.getState(3) }

            fixture.storedProfileId.value = 5
            fixture.service.requestSyncNow()
            // The stored profile moves on again: the parked request must still run for the profile it named (5).
            fixture.storedProfileId.value = 7

            // The running pull fails its three attempts (3 s apart), then the parked request runs for profile 5.
            coVerify(timeout = 15_000) { fixture.preferences.getState(5) }
            coVerify(exactly = 0) { fixture.preferences.getState(7) }
            coVerify(exactly = 0) { fixture.preferences.getState(1) }
        } finally {
            fixture.close()
        }
    }

    // Spec 162 S6 (Arshad 7799fdea): a push that failed while the saved login was still retrying (sessionPending) is
    // re-sent before the first live download; while it still fails, that domain keeps its local copy. The failure is
    // recorded after the pending pass saw the account: the collector clears push health for a new user.
    private suspend fun Fixture.goLiveAfterFailedPush(domain: SyncDomain, profileId: Int?) {
        verify(timeout = 2_000) { authManager.hasLiveSession() }
        pushHealth.record(domain, profileId, Result.failure<Unit>(IOException("refused while pending")))
        live()
        authState.value = AuthState.FullAccount(userId = "u1", email = "a@example.com")
    }

    private val pending = AuthState.FullAccount(userId = "u1", email = "a@example.com", sessionPending = true)

    @Test
    fun `a failed addon push is re-sent before the addon download`() = runBlocking {
        val fixture = fixture(
            initial = pending,
            liveAtStart = false,
            profilesPull = Result.success(emptyList())
        )
        val addonSync = fixture.addonSync
        try {
            fixture.goLiveAfterFailedPush(SyncDomain.ADDONS, 3)

            coVerify(timeout = 2_000) { addonSync.fetchAndApplyRemoteAddonUrls(3) }
            coVerifyOrder {
                addonSync.pushToRemote(3)
                addonSync.fetchAndApplyRemoteAddonUrls(3)
            }
            assertTrue(fixture.pushHealth.state.value.failed.isEmpty())
        } finally {
            fixture.close()
        }
    }

    @Test
    fun `an addon push that still fails keeps the local addons`() = runBlocking {
        val fixture = fixture(
            initial = pending,
            liveAtStart = false,
            profilesPull = Result.success(emptyList()),
            addonPush = Result.failure(IOException("still refused"))
        )
        val addonSync = fixture.addonSync
        try {
            fixture.goLiveAfterFailedPush(SyncDomain.ADDONS, 3)

            coVerify(timeout = 2_000) { addonSync.pushToRemote(3) }
            // The broad pull finished (its bookkeeping runs after every step) without the addon download.
            coVerify(timeout = 5_000) { fixture.preferences.markFullPull(3, "u1", any()) }
            coVerify(exactly = 0) { addonSync.fetchAndApplyRemoteAddonUrls(any()) }
            // A skipped domain is not a clean sync, and the change stays counted as waiting.
            coVerify(exactly = 0) { fixture.preferences.markSyncOk(any()) }
            assertTrue(FailedPush(SyncDomain.ADDONS, 3) in fixture.pushHealth.state.value.failed)
        } finally {
            fixture.close()
        }
    }

    // f339093a: the account-wide profiles list is never re-sent; the pull decides (a profile deleted offline comes back).
    @Test
    fun `a failed profiles push is not re-sent and the profiles pull runs`() = runBlocking {
        val fixture = fixture(
            initial = pending,
            liveAtStart = false,
            profilesPull = Result.success(emptyList())
        )
        try {
            fixture.goLiveAfterFailedPush(SyncDomain.PROFILES, null)

            coVerify(timeout = 2_000) { fixture.profileSync.pullFromRemote(any()) }
            coVerify(timeout = 5_000) { fixture.preferences.markFullPull(3, "u1", any()) }
            coVerify(exactly = 0) { fixture.profileSync.pushToRemote() }
            // The pull decided the list, so the failed push no longer counts as a change waiting.
            assertTrue(fixture.pushHealth.state.value.failed.isEmpty())
        } finally {
            fixture.close()
        }
    }

    // The home-catalog push sends only for the active profile (1 here): a pass for profile 3 keeps its local layout
    // and the waiting mark instead of a no-op "success".
    @Test
    fun `a failed home catalog push for an inactive profile keeps the local layout`() = runBlocking {
        val fixture = fixture(
            initial = pending,
            liveAtStart = false,
            profilesPull = Result.success(emptyList())
        )
        try {
            fixture.goLiveAfterFailedPush(SyncDomain.HOME_CATALOG, 3)

            coVerify(timeout = 5_000) { fixture.preferences.markFullPull(3, "u1", any()) }
            coVerify(exactly = 0) { fixture.homeCatalogSync.pushToRemote(any(), any()) }
            coVerify(exactly = 0) { fixture.homeCatalogSync.pullFromRemote(any()) }
            assertTrue(FailedPush(SyncDomain.HOME_CATALOG, 3) in fixture.pushHealth.state.value.failed)
        } finally {
            fixture.close()
        }
    }
}
