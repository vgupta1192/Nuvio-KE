package com.nuvio.tv.ui.screens.stream

import androidx.lifecycle.SavedStateHandle
import com.nuvio.tv.core.stream.FailureSnapshot
import com.nuvio.tv.core.stream.StreamLimitInputs
import com.nuvio.tv.core.torrent.TorrentSettings
import com.nuvio.tv.data.local.PlayerSettings
import com.nuvio.tv.data.local.PlayerSettingsDataStore
import com.nuvio.tv.data.local.StreamAutoPlayMode
import com.nuvio.tv.domain.model.Addon
import com.nuvio.tv.domain.repository.AddonRepository
import com.nuvio.tv.domain.repository.MetaRepository
import com.nuvio.tv.domain.repository.StreamRepository
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf

/** The Stream screen's view model for an episode, over [streamRepository]; every other store is empty. */
internal fun testStreamScreenViewModel(
    streamRepository: StreamRepository,
    addons: List<Addon>,
    metaRepository: MetaRepository,
    videoId: String,
    contentId: String,
    autoPlay: Boolean,
    torrentSettings: TorrentSettings = mockk(relaxed = true) { every { settings } returns flowOf(mockk(relaxed = true)) },
    /** More of the route: `backdrop`, `poster`, `logo`. */
    artwork: Map<String, String> = emptyMap()
) = StreamScreenViewModel(
    context = mockk(relaxed = true) { every { getString(any()) } returns "Embedded" },
    streamRepository = streamRepository,
    addonRepository = mockk<AddonRepository>(relaxed = true) {
        every { getInstalledAddons() } returns flowOf(addons)
    },
    metaRepository = metaRepository,
    playerSettingsDataStore = mockk<PlayerSettingsDataStore>(relaxed = true) {
        every { playerSettings } returns flowOf(
            PlayerSettings(
                streamAutoPlayMode = if (autoPlay) StreamAutoPlayMode.FIRST_STREAM else StreamAutoPlayMode.MANUAL,
                streamReuseLastLinkEnabled = false
            )
        )
        every { streamLimitInputs } returns flowOf(StreamLimitInputs())
    },
    streamLinkCacheDataStore = mockk(relaxed = true) { coEvery { getValid(any(), any()) } returns null },
    streamBadgePresentation = mockk(relaxed = true),
    streamBadgeSettingsDataStore = mockk(relaxed = true),
    bingeGroupCacheDataStore = mockk(relaxed = true),
    savedStreamFiltersDataStore = mockk(relaxed = true),
    preferredSourceDataStore = mockk(relaxed = true) { coEvery { this@mockk.get(any()) } returns null },
    savedFiltersServerStarter = mockk(relaxed = true),
    failedReleases = mockk(relaxed = true) { every { snapshot() } returns FailureSnapshot.EMPTY },
    torrentSettings = torrentSettings,
    externalPlaybackTracker = mockk(relaxed = true),
    layoutPreferenceDataStore = mockk(relaxed = true),
    savedStateHandle = SavedStateHandle(
        mapOf(
            "videoId" to videoId, "contentId" to contentId, "contentType" to "series",
            "title" to "Show", "manualSelection" to "${!autoPlay}"
        ) + artwork
    )
)
