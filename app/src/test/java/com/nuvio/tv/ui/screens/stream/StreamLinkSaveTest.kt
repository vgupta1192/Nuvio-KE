package com.nuvio.tv.ui.screens.stream

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import com.nuvio.tv.MainDispatcherRule
import com.nuvio.tv.data.local.StreamLinkCacheDataStore
import com.nuvio.tv.domain.model.Stream
import com.nuvio.tv.domain.model.UsenetRow
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test

/** Spec 204 X1-04: auto-play opens the player without waiting for the saved link, which must survive the screen. */
@OptIn(ExperimentalCoroutinesApi::class)
class StreamLinkSaveTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val links = mockk<StreamLinkCacheDataStore>(relaxed = true)

    /** Picks [stream], then the screen goes away before the write has begun. */
    private fun pickAndLeave(stream: Stream) {
        val viewModel = StreamScreenViewModel(
            context = mockk(relaxed = true),
            streamRepository = mockk(relaxed = true),
            addonRepository = mockk(relaxed = true),
            metaRepository = mockk(relaxed = true),
            playerSettingsDataStore = mockk(relaxed = true),
            streamLinkCacheDataStore = links,
            streamBadgePresentation = mockk(relaxed = true),
            streamBadgeSettingsDataStore = mockk(relaxed = true),
            bingeGroupCacheDataStore = mockk(relaxed = true),
            savedStreamFiltersDataStore = mockk(relaxed = true),
            preferredSourceDataStore = mockk(relaxed = true),
            savedFiltersServerStarter = mockk(relaxed = true),
            failedReleases = mockk(relaxed = true),
            torrentSettings = mockk(relaxed = true),
            externalPlaybackTracker = mockk(relaxed = true),
            layoutPreferenceDataStore = mockk(relaxed = true),
            savedStateHandle = SavedStateHandle(mapOf("videoId" to "tt1", "contentType" to "movie", "title" to "Film"))
        )
        viewModel.playbackInfoFor(stream)
        ViewModelStore().apply { put("stream", viewModel) }.clear()
    }

    @Test
    fun `the picked link is saved although the screen has gone`() = runTest(mainDispatcherRule.dispatcher) {
        pickAndLeave(stream(url = "http://cdn.example/film.mkv"))
        runCurrent()
        coVerify(exactly = 1) {
            links.save(
                contentKey = any(), url = "http://cdn.example/film.mkv", streamName = "Row", headers = any(),
                filename = any(), videoHash = any(), videoSize = any(), infoHash = any(), fileIdx = any(),
                sources = any(), bingeGroup = any(), contentLanguage = any(), year = any()
            )
        }
    }

    @Test
    fun `a Usenet pick still clears the title's saved link`() = runTest(mainDispatcherRule.dispatcher) {
        pickAndLeave(stream(url = null, usenet = mockk<UsenetRow>(relaxed = true)))
        runCurrent()
        coVerify(exactly = 1) { links.evict(any()) }
    }

    private fun stream(url: String?, usenet: UsenetRow? = null) = Stream(
        name = "Row", title = null, description = null, url = url, ytId = null, infoHash = null, fileIdx = null,
        externalUrl = null, behaviorHints = null, addonName = "Addon", addonLogo = null, usenet = usenet
    )
}
