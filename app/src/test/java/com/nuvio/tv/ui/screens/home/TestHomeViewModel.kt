package com.nuvio.tv.ui.screens.home

import com.nuvio.tv.core.contentfilter.ActiveContentFilter
import com.nuvio.tv.core.contentfilter.TitleTagLookup
import com.nuvio.tv.core.profile.testRatingCap
import com.nuvio.tv.core.tmdb.TmdbService
import com.nuvio.tv.data.local.CollectionsDataStore
import com.nuvio.tv.data.local.LayoutPreferenceDataStore
import com.nuvio.tv.data.local.PlayerSettings
import com.nuvio.tv.domain.repository.AddonRepository
import com.nuvio.tv.domain.repository.CatalogRepository
import com.nuvio.tv.domain.repository.MetaRepository
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf

/**
 * A HomeViewModel whose init stops at the profile gate, so a test starts only the pipelines it is about.
 * Set Dispatchers.Main before calling.
 */
internal fun testHomeViewModel(
    layoutPreferences: LayoutPreferenceDataStore = layoutPrefsStoreEmitting(),
    addonRepository: AddonRepository = mockk(relaxed = true),
    catalogRepository: CatalogRepository = mockk(relaxed = true),
    collectionsDataStore: CollectionsDataStore = mockk(relaxed = true),
    metaRepository: MetaRepository = mockk(relaxed = true),
    tmdbService: TmdbService = mockk(relaxed = true)
) = HomeViewModel(
    appContext = mockk(relaxed = true),
    addonRepository = addonRepository,
    catalogRepository = catalogRepository,
    watchProgressRepository = mockk(relaxed = true) { every { getAllEpisodeProgress(any()) } returns flowOf(emptyMap()) },
    libraryRepository = mockk(relaxed = true),
    metaRepository = metaRepository,
    collectionsDataStore = collectionsDataStore,
    layoutPreferenceDataStore = layoutPreferences,
    playerSettingsDataStore = mockk(relaxed = true) { every { playerSettings } returns flowOf(PlayerSettings()) },
    continueWatchingSettings = mockk(relaxed = true),
    authSessionNoticeDataStore = mockk(relaxed = true) { every { pendingNotice } returns emptyFlow() },
    tmdbService = tmdbService,
    trailerService = mockk(relaxed = true),
    trailerSettingsDataStore = mockk(relaxed = true),
    watchedSeriesStateHolder = mockk(relaxed = true),
    cwEnrichmentCache = mockk(relaxed = true) { every { cacheCleared } returns MutableStateFlow(0) },
    profileManager = mockk(relaxed = true) { every { activeProfileReady } returns MutableStateFlow(false) },
    streamRepository = mockk(relaxed = true),
    prefetchSelectionSupplier = mockk(relaxed = true),
    homeRefreshSignal = mockk(relaxed = true),
    posterOptions = mockk(relaxed = true),
    activeRatingCap = testRatingCap(),
    activeContentFilter = mockk<ActiveContentFilter> { coEvery { current() } returns null },
    titleTagLookup = mockk<TitleTagLookup>(relaxed = true) { every { changes } returns emptyFlow() },
    scoutHomeRow = mockk(relaxed = true),
    mdbListHomeRows = mockk(relaxed = true),
    weTrakrHomeRows = mockk(relaxed = true),
    tvRecommendationManager = mockk(relaxed = true),
    calendarRepository = mockk(relaxed = true)
)
