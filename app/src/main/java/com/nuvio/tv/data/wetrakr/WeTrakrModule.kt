package com.nuvio.tv.data.wetrakr

import android.content.Context
import com.nuvio.tv.BuildConfig
import com.nuvio.tv.core.di.Validated
import com.nuvio.tv.core.di.WeTrakr
import com.nuvio.tv.core.profile.ActiveRatingCap
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.data.local.LayoutPreferenceDataStore
import com.nuvio.tv.core.scout.ScoutPicksRepository
import com.nuvio.tv.core.tracking.TrackingAccountStore
import com.nuvio.tv.core.tracking.TrackingHistoryWriter
import com.nuvio.tv.core.tracking.TrackingLibraryProvider
import com.nuvio.tv.core.tracking.TrackingProgressProvider
import com.nuvio.tv.core.tracking.TrackingProvider
import com.nuvio.tv.core.tracking.TrackingProviderId
import com.nuvio.tv.core.tracking.TrackingSourceController
import dagger.Lazy
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.ElementsIntoSet
import java.io.File
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import okhttp3.OkHttpClient

/**
 * WeTrakr's bindings (Spec 166), in every build: no build carries an app key (D2); each TV gets its own pasted
 * ([WeTrakrAppIdStore]), and until then every call fails as signed out with nothing sent. The tracker, its Continue
 * Watching source and its mark writer join their sets here (W1d), its Library source too (W2a).
 */
@Module
@InstallIn(SingletonComponent::class)
object WeTrakrModule {

    /**
     * The shared TLS-validating client ([Validated]: app DNS, 30 s call timeout, identity headers that keep the caller's
     * User-Agent) minus its disk cache and redirects. OkHttp's own retry on a failed connection stays on: it covers a
     * stale keep-alive, and every write carries an idempotency key besides.
     */
    @Provides
    @Singleton
    @WeTrakr
    fun provideWeTrakrOkHttpClient(@Validated okHttpClient: OkHttpClient): OkHttpClient =
        okHttpClient.newBuilder().cache(null).followRedirects(false).followSslRedirects(false).build()

    /** `filesDir/wetrakr_app_id`: this TV's app key, every profile's. */
    @Provides
    @Singleton
    fun provideWeTrakrAppIdStore(@ApplicationContext context: Context): WeTrakrAppIdStore =
        WeTrakrAppIdStore(File(context.filesDir, "wetrakr_app_id"), Dispatchers.IO, CoroutineScope(SupervisorJob() + Dispatchers.IO))

    @Provides
    @Singleton
    fun provideWeTrakrConfiguration(appIds: WeTrakrAppIdStore): WeTrakrApiConfiguration =
        WeTrakrApiConfiguration(clientId = appIds::get, appVersion = BuildConfig.VERSION_NAME)

    @Provides
    @Singleton
    fun provideWeTrakrClient(@WeTrakr okHttpClient: OkHttpClient, configuration: WeTrakrApiConfiguration): WeTrakrClient =
        WeTrakrClient(OkHttpWeTrakrEngine(okHttpClient), configuration)

    @Provides
    @Singleton
    fun provideWeTrakrQuota(): WeTrakrQuota = WeTrakrQuota()

    /** More like this from WeTrakr (W3b): its own client, so a running sync never delays the detail page. */
    @Provides
    @Singleton
    fun provideWeTrakrRelated(
        @WeTrakr okHttpClient: OkHttpClient,
        configuration: WeTrakrApiConfiguration,
        quota: WeTrakrQuota
    ): WeTrakrRelated = WeTrakrRelated(WeTrakrClient(OkHttpWeTrakrEngine(okHttpClient), configuration), quota)

    /** Per-profile snapshots under `filesDir/wetrakr_sync` (Spec 166 W1c). */
    @Provides
    @Singleton
    fun provideWeTrakrSyncStore(@ApplicationContext context: Context): WeTrakrSyncStore =
        WeTrakrSyncStore(File(context.filesDir, "wetrakr_sync"), Dispatchers.IO)

    @Provides
    @Singleton
    fun provideWeTrakrTokens(client: WeTrakrClient, accounts: TrackingAccountStore, quota: WeTrakrQuota): WeTrakrTokens =
        WeTrakrTokens(client, accounts, quota)

    @Provides
    @Singleton
    fun provideWeTrakrSession(client: WeTrakrClient, tokens: WeTrakrTokens, quota: WeTrakrQuota): WeTrakrSession =
        WeTrakrSession(client, tokens, quota)

    /** Marks kept while paused, next to the snapshots (W1e). */
    @Provides
    @Singleton
    fun provideWeTrakrPendingMarks(@ApplicationContext context: Context): WeTrakrPendingMarks =
        WeTrakrPendingMarks(File(context.filesDir, "wetrakr_sync"), Dispatchers.IO)

    @Provides
    @Singleton
    fun provideWeTrakrSync(
        session: WeTrakrSession,
        store: WeTrakrSyncStore,
        accounts: TrackingAccountStore,
        writer: WeTrakrHistoryWriter
    ): WeTrakrSync = WeTrakrSync(session, store, accounts, replayPending = writer::replayPending)

    @Provides
    @Singleton
    fun provideWeTrakrRatings(
        accounts: TrackingAccountStore,
        sync: WeTrakrSync,
        store: WeTrakrSyncStore,
        session: WeTrakrSession
    ): WeTrakrRatings = WeTrakrRatings(accounts, sync, store, session)

    /** The detail Lists panel's own WeTrakr lists (W3d). */
    @Provides
    @Singleton
    fun provideWeTrakrLists(session: WeTrakrSession, store: WeTrakrSyncStore): WeTrakrLists = WeTrakrLists(session, store)

    /** Home's WeTrakr list rows (W3e): one instance, so what was read outlives Home's ViewModel. */
    @Provides
    @Singleton
    fun provideWeTrakrHomeRows(
        session: WeTrakrSession,
        store: WeTrakrSyncStore,
        accounts: TrackingAccountStore,
        profileManager: ProfileManager,
        ratingCap: ActiveRatingCap,
        layout: LayoutPreferenceDataStore
    ): WeTrakrHomeRows = WeTrakrHomeRows(
        session, store, accounts, profileManager, ratingCap, layout, CoroutineScope(SupervisorJob() + Dispatchers.Default)
    )

    @Provides
    @Singleton
    fun provideWeTrakrHistoryWriter(session: WeTrakrSession, pending: WeTrakrPendingMarks): WeTrakrHistoryWriter =
        WeTrakrHistoryWriter(session, pending)

    @Provides
    @Singleton
    @ElementsIntoSet
    fun provideWeTrakrHistoryWriters(writer: WeTrakrHistoryWriter): Set<TrackingHistoryWriter> = setOf(writer)

    @Provides
    @Singleton
    fun provideWeTrakrProgress(
        store: WeTrakrSyncStore,
        sync: WeTrakrSync,
        accounts: TrackingAccountStore,
        appIds: WeTrakrAppIdStore,
        profileManager: ProfileManager
    ): WeTrakrTrackingProgressProvider = WeTrakrTrackingProgressProvider(
        store, sync, accounts, appIds.appId, profileManager.activeProfileId,
        CoroutineScope(SupervisorJob() + Dispatchers.Default), Dispatchers.Default
    )

    @Provides
    @Singleton
    @ElementsIntoSet
    fun provideWeTrakrProgressProviders(progress: WeTrakrTrackingProgressProvider): Set<TrackingProgressProvider> = setOf(progress)

    @Provides
    @Singleton
    fun provideWeTrakrLibrary(
        store: WeTrakrSyncStore,
        sync: WeTrakrSync,
        writer: WeTrakrHistoryWriter,
        profileManager: ProfileManager
    ): WeTrakrTrackingLibraryProvider = WeTrakrTrackingLibraryProvider(
        store, sync, writer, profileManager.activeProfileId,
        CoroutineScope(SupervisorJob() + Dispatchers.Default), Dispatchers.Default
    )

    @Provides
    @Singleton
    @ElementsIntoSet
    fun provideWeTrakrLibraryProviders(library: WeTrakrTrackingLibraryProvider): Set<TrackingLibraryProvider> = setOf(library)

    /** The setup check's sign-in code, kept for the first Connect (K3). */
    @Provides
    @Singleton
    fun provideWeTrakrSpareCode(): WeTrakrSpareCode = WeTrakrSpareCode()

    /**
     * A new grant or a disconnect drops the profile's synced data, this TV's unsynced plays, marks and library changes, its
     * kept marks and the ratings Rate sent (all the old grant's).
     */
    @Provides
    @Singleton
    fun provideWeTrakrDeviceAuth(
        client: WeTrakrClient,
        configuration: WeTrakrApiConfiguration,
        accounts: TrackingAccountStore,
        session: WeTrakrSession,
        store: WeTrakrSyncStore,
        progress: WeTrakrTrackingProgressProvider,
        library: WeTrakrTrackingLibraryProvider,
        writer: WeTrakrHistoryWriter,
        scout: ScoutPicksRepository,
        spareCode: WeTrakrSpareCode
    ): WeTrakrDeviceAuth = WeTrakrDeviceAuth(client, configuration, accounts, session, onGrantChange = { profileId ->
        progress.forget(profileId)
        library.forget(profileId)
        store.clear(profileId)
        writer.clearPending(profileId)
        scout.clearWeTrakrSent(profileId)
    }, spareCode = spareCode)

    /**
     * A replaced or removed app key signs every profile out: logged out with the old key, sources back to Nuvio (Spec
     * 104 A4). Lazy: the source controller reads the provider registry this provider is part of.
     */
    @Provides
    @Singleton
    fun provideWeTrakrAppIdSetup(
        appIds: WeTrakrAppIdStore,
        client: WeTrakrClient,
        quota: WeTrakrQuota,
        deviceAuth: WeTrakrDeviceAuth,
        sourceController: Lazy<TrackingSourceController>,
        profileManager: ProfileManager,
        spareCode: WeTrakrSpareCode
    ): WeTrakrAppIdSetup = WeTrakrAppIdSetup(
        store = appIds,
        client = client,
        quota = quota,
        profileIds = { (profileManager.profiles.value.map { it.id } + profileManager.activeProfileId.value).distinct() },
        signOut = { profileId ->
            deviceAuth.disconnect(profileId)
            sourceController.get().onProviderDisconnected(TrackingProviderId.WETRAKR, profileId)
        },
        text = WETRAKR_SETUP_TEXT,
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
        spareCode = spareCode
    )

    /** One instance for the app: its [WeTrakrTrackingProvider.isAuthenticated] lives on its own scope. */
    @Provides
    @Singleton
    @ElementsIntoSet
    fun provideWeTrakrTrackingProvider(
        accounts: TrackingAccountStore,
        deviceAuth: WeTrakrDeviceAuth,
        setup: WeTrakrAppIdSetup,
        session: WeTrakrSession,
        writer: WeTrakrHistoryWriter,
        quota: WeTrakrQuota,
        profileManager: ProfileManager
    ): Set<TrackingProvider> = setOf(
        WeTrakrTrackingProvider(
            accounts, deviceAuth, setup,
            WeTrakrScrobbler(session, writer, BuildConfig.VERSION_NAME),
            quota, profileManager.activeProfileId,
            CoroutineScope(SupervisorJob() + Dispatchers.Default)
        )
    )
}
