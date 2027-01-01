package com.nuvio.tv.ui.screens.detail.artwork

import com.nuvio.tv.core.artwork.ArtworkAnswer
import com.nuvio.tv.core.artwork.ArtworkFilters
import com.nuvio.tv.core.artwork.ArtworkImage
import com.nuvio.tv.core.artwork.ArtworkPickIndex
import com.nuvio.tv.core.artwork.ArtworkPickState
import com.nuvio.tv.core.artwork.ArtworkPicks
import com.nuvio.tv.core.artwork.ArtworkRequest
import com.nuvio.tv.core.artwork.ArtworkSourceList
import com.nuvio.tv.core.artwork.ArtworkSources
import com.nuvio.tv.core.artwork.artworkPickFailures
import com.nuvio.tv.core.contentfilter.TitleKind
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.core.tmdb.TmdbService
import com.nuvio.tv.data.local.ArtworkPickStore
import com.nuvio.tv.data.local.ArtworkSaveResult
import com.nuvio.tv.domain.artwork.ArtworkLanguage
import com.nuvio.tv.domain.artwork.ArtworkPick
import com.nuvio.tv.domain.artwork.ArtworkSize
import com.nuvio.tv.domain.artwork.ArtworkSource
import com.nuvio.tv.domain.artwork.ArtworkType
import com.nuvio.tv.domain.artwork.MadeArtwork
import com.nuvio.tv.domain.artwork.PickedArtwork
import com.nuvio.tv.domain.artwork.PickedTitle
import com.nuvio.tv.domain.artwork.PosterImage
import com.nuvio.tv.domain.artwork.PosterTitle
import com.nuvio.tv.domain.artwork.address
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class ArtworkPanelViewModelTest {

    private val dispatcher = StandardTestDispatcher()
    private val sources = mockk<ArtworkSources>()
    private val store = mockk<ArtworkPickStore>()
    private val tmdb = mockk<TmdbService> { coEvery { ensureTmdbId(any(), any()) } returns "5" }
    private val profiles = mockk<ProfileManager> {
        every { profiles } returns MutableStateFlow(emptyList())
        every { activeProfileId } returns MutableStateFlow(1)
    }

    private val first = image("/firstpicture.jpg")
    private val second = image("/secondpicture.jpg", "en")
    private val both = ArtworkAnswer(mapOf(ArtworkType.BACKDROP to listOf(first, second)))
    private val nothing = ArtworkAnswer(emptyMap())
    private val noAnswer = ArtworkAnswer(emptyMap(), ArtworkType.entries.toSet())

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        coEvery { sources.sourcesFor(any()) } returns ArtworkSourceList(listOf(ArtworkSource.TMDB, ArtworkSource.METAHUB), needsTmdbKey = false)
        coEvery { sources.ask(ArtworkSource.TMDB, any()) } returns both
        coEvery { sources.ask(ArtworkSource.METAHUB, any()) } returns nothing
        coEvery { store.set(any(), any(), any(), any()) } returns ArtworkSaveResult.SAVED
    }

    @After
    fun tearDown() = Dispatchers.resetMain()

    private fun image(path: String, language: String? = null) = ArtworkImage(
        ArtworkPick.tmdb(path, language)!!, language?.let(ArtworkLanguage::Tagged) ?: ArtworkLanguage.NoText, 3840, 2160
    )

    private fun title(ownId: String = "tt1", imdbId: String? = "tt1", automatic: String = "https://a/1.jpg") = ArtworkPanelTitle(
        "movie", ownId, imdbId, null,
        ArtworkRequest(TitleKind.MOVIE, imdbId, null, mapOf(ArtworkType.BACKDROP to automatic), emptyMap(), "en")
    )

    private val noPicks = ArtworkPicks(1, ArtworkPickState.NoPicks, allowed = true)
    private fun picked(image: ArtworkImage) = noPicks.copy(
        state = ArtworkPickState.On(ArtworkPickIndex(listOf(PickedTitle(setOf("tt1"), mapOf(ArtworkType.BACKDROP to PickedArtwork(image.pick, 1))))))
    )

    private fun viewModel() = ArtworkPanelViewModel(sources, store, tmdb, profiles)
    private val ArtworkPanelViewModel.now get() = state.value!!

    private fun TestScope.opened(picks: ArtworkPicks = noPicks) = viewModel().also {
        it.open(title(), picks)
        advanceUntilIdle()
    }

    @Test
    fun `it opens on the backdrop with the saved pick first and the rest behind it as sources answer`() = runTest(dispatcher) {
        val tmdbAnswer = CompletableDeferred<ArtworkAnswer>()
        coEvery { sources.ask(ArtworkSource.TMDB, any()) } coAnswers { tmdbAnswer.await() }
        val viewModel = opened(picked(second))
        assertEquals(ArtworkType.BACKDROP, viewModel.now.type)
        assertTrue(viewModel.now.loading)
        assertEquals(ArtworkStatus.Asking(1), panelStatus(viewModel.now, second.pick.imageKey, listOpen = false))
        assertEquals(listOf(second.pick), viewModel.now.shelf.tiles.map { it.pick })
        tmdbAnswer.complete(both)
        advanceUntilIdle()
        assertFalse(viewModel.now.loading)
        assertEquals(listOf(second, first), viewModel.now.shelf.tiles)
    }

    @Test
    fun `it does not open for a profile that may not pick, or a title without a usable id`() = runTest(dispatcher) {
        val viewModel = viewModel()
        viewModel.open(title(), noPicks.copy(allowed = false))
        viewModel.open(title(), ArtworkPicks.NotRead)
        viewModel.open(title(ownId = "https://x/y", imdbId = null), noPicks)
        advanceUntilIdle()
        assertNull(viewModel.state.value)
    }

    @Test
    fun `an answer that is back at once leaves nothing pending`() = runTest(dispatcher) {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        coEvery { sources.ask(ArtworkSource.METAHUB, any()) } returns noAnswer
        val viewModel = opened()
        viewModel.retry()
        viewModel.close()
        viewModel.open(title(), noPicks)
        assertEquals(emptySet<ArtworkSource>(), viewModel.now.pending)
        coVerify(exactly = 3) { sources.ask(ArtworkSource.METAHUB, any()) }
    }

    @Test
    fun `a broken mark goes when the picture loads after all, and never spreads to another tab`() = runTest(dispatcher) {
        val viewModel = opened()
        viewModel.onTileBroken(first.pick.imageKey)
        viewModel.onTileLoaded(first.pick.imageKey)
        assertEquals(emptySet<String>(), viewModel.now.broken)
        viewModel.onTileBroken(first.pick.imageKey)
        viewModel.showType(ArtworkType.LANDSCAPE)
        assertEquals(emptySet<String>(), viewModel.now.broken)
    }

    @Test
    fun `opening again asks only who did not answer, and another request asks all`() = runTest(dispatcher) {
        coEvery { sources.ask(ArtworkSource.METAHUB, any()) } returns noAnswer
        val viewModel = opened()
        viewModel.close()
        viewModel.open(title(), noPicks)
        advanceUntilIdle()
        coVerify(exactly = 1) { sources.ask(ArtworkSource.TMDB, any()) }
        coVerify(exactly = 2) { sources.ask(ArtworkSource.METAHUB, any()) }
        assertEquals(listOf(first, second), viewModel.now.shelf.tiles)
        viewModel.open(title(automatic = "https://a/2.jpg"), noPicks)
        advanceUntilIdle()
        coVerify(exactly = 2) { sources.ask(ArtworkSource.TMDB, any()) }
    }

    @Test
    fun `the page follows a tile the focus rests on, and shows what is saved once the focus leaves`() = runTest(dispatcher) {
        val viewModel = opened()
        viewModel.onTileFocused(first)
        advanceTimeBy(200)
        viewModel.onTileFocused(second)
        advanceTimeBy(249)
        assertNull(viewModel.preview.value)
        advanceTimeBy(2)
        assertEquals(ArtworkTile(ArtworkType.BACKDROP, second), viewModel.preview.value)
        // The next tile: the last picture stays until that one's turn.
        viewModel.onTileFocused(null)
        runCurrent()
        assertEquals(second, viewModel.preview.value?.image)
        viewModel.onTilesLeft()
        advanceUntilIdle()
        assertNull(viewModel.preview.value)
        viewModel.onTileFocused(first)
        viewModel.close()
        advanceUntilIdle()
        assertNull(viewModel.preview.value)
    }

    @Test
    fun `OK saves under every id known, for the profile the panel was opened for, and says so until the focus moves`() = runTest(dispatcher) {
        val viewModel = opened()
        viewModel.onTileFocused(first)
        viewModel.save(first)
        advanceUntilIdle()
        coVerify { store.set(1, setOf("tt1", "movie:tmdb:5"), ArtworkType.BACKDROP, first.pick) }
        assertEquals(ArtworkHint.SAVED, panelHint(viewModel.now, first.pick.imageKey))
        viewModel.onTileFocused(second)
        assertEquals(ArtworkHint.SAVES, panelHint(viewModel.now, first.pick.imageKey))
        viewModel.onTileFocused(null)
        assertEquals(ArtworkHint.CLEARS, panelHint(viewModel.now, first.pick.imageKey))
        viewModel.save(null)
        advanceUntilIdle()
        coVerify { store.set(1, any(), ArtworkType.BACKDROP, null) }
        assertEquals(ArtworkHint.CLOSES, panelHint(viewModel.now, ArtworkTile.AUTOMATIC))
    }

    @Test
    fun `a save that is refused or fails says so`() = runTest(dispatcher) {
        val viewModel = opened()
        viewModel.onTileFocused(first)
        for ((result, hint) in listOf(ArtworkSaveResult.FULL to ArtworkHint.FULL, ArtworkSaveResult.FAILED to ArtworkHint.FAILED)) {
            coEvery { store.set(any(), any(), any(), any()) } returns result
            viewModel.save(first)
            advanceUntilIdle()
            assertEquals(hint, panelHint(viewModel.now, ArtworkTile.AUTOMATIC))
        }
    }

    @Test
    fun `a source without an answer is asked again and its row stays, whatever it then has`() = runTest(dispatcher) {
        coEvery { sources.ask(ArtworkSource.METAHUB, any()) } returns noAnswer
        val viewModel = opened()
        assertEquals(ArtworkStatus.NoAnswer(listOf(ArtworkSource.METAHUB)), panelStatus(viewModel.now, ArtworkTile.AUTOMATIC, listOpen = false))
        assertEquals(ArtworkStatus.None, panelStatus(viewModel.now, ArtworkTile.AUTOMATIC, listOpen = true))
        // MetaHub has no landscape pictures, so nothing is missing there.
        viewModel.showType(ArtworkType.LANDSCAPE)
        assertEquals(emptyList<ArtworkSource>(), viewModel.now.failed)
        viewModel.showType(ArtworkType.BACKDROP)
        coEvery { sources.ask(ArtworkSource.METAHUB, any()) } returns nothing
        viewModel.retry(ArtworkSource.METAHUB)
        advanceUntilIdle()
        assertEquals(setOf(ArtworkSource.METAHUB), viewModel.now.retried)
        assertEquals(ArtworkStatus.Count(2), panelStatus(viewModel.now, ArtworkTile.AUTOMATIC, listOpen = false))
    }

    @Test
    fun `the place counts the saved pick only when it fits the filters`() = runTest(dispatcher) {
        val viewModel = opened(picked(second))
        viewModel.onTileFocused(second)
        assertEquals(ArtworkStatus.Place(3840 to 2160, 1, 2), panelStatus(viewModel.now, second.pick.imageKey, listOpen = false))
        viewModel.setFilters(ArtworkFilters(language = ArtworkLanguage.NoText))
        assertEquals(ArtworkStatus.Place(3840 to 2160, null, 1), panelStatus(viewModel.now, second.pick.imageKey, listOpen = false))
        viewModel.onTileFocused(first)
        assertEquals(ArtworkStatus.Place(3840 to 2160, 1, 1), panelStatus(viewModel.now, second.pick.imageKey, listOpen = false))
    }

    @Test
    fun `OK on a pick that does not load tries it again, saves nothing, and shows it once it loads`() = runTest(dispatcher) {
        val large = first.pick.address(ArtworkType.BACKDROP, ArtworkSize.PREVIEW)!!
        artworkPickFailures.record(large, IOException())
        val viewModel = opened(picked(first))
        viewModel.onTileFocused(first)
        viewModel.onTileBroken(first.pick.imageKey)
        assertEquals(ArtworkHint.TRIES_AGAIN, panelHint(viewModel.now, first.pick.imageKey))
        // The small one loading does not hide that the page cannot draw the large one.
        assertEquals(setOf(first.pick.imageKey), viewModel.now.copy(broken = emptySet()).withFailedLargeOnes(artworkPickFailures).broken)
        assertEquals(ArtworkStatus.PickBroken, panelStatus(viewModel.now, first.pick.imageKey, listOpen = false))
        viewModel.tryAgain(first)
        assertFalse(large in artworkPickFailures)
        assertNull(viewModel.preview.value?.image)
        assertEquals(1, viewModel.now.tries[first.pick.imageKey])
        viewModel.onTileLoaded(first.pick.imageKey)
        assertEquals(first, viewModel.preview.value?.image)
        coVerify(exactly = 0) { store.set(any(), any(), any(), any()) }
    }

    @Test
    fun `OK on Yours draws it again, and the notice after the maker waits for the focus`() = runTest(dispatcher) {
        coEvery { store.useMade(any(), any(), any()) } returns ArtworkSaveResult.SAVED
        val viewModel = opened()
        viewModel.showType(ArtworkType.POSTER)
        viewModel.onTileFocused(null, isYours = true)
        viewModel.useMade()
        advanceUntilIdle()
        coVerify { store.useMade(1, setOf("tt1", "movie:tmdb:5"), ArtworkType.POSTER) }
        assertEquals(ArtworkNotice.SAVED, viewModel.now.notice)
        viewModel.onTilesLeft()
        viewModel.returnFromMaker(ArtworkReturn.YOURS)
        assertNull(viewModel.now.notice)
        viewModel.onTileFocused(null, isYours = true)
        viewModel.onReturned()
        assertNull(viewModel.now.returnTo)
        assertEquals(ArtworkNotice.SAVED, viewModel.now.notice)
        viewModel.returnFromMaker(ArtworkReturn.YOURS)
        viewModel.close()
        viewModel.open(title(), noPicks)
        assertNull(viewModel.now.returnTo)
    }

    @Test
    fun `a pick saved under the TMDB number alone comes first once that number is known`() = runTest(dispatcher) {
        val viewModel = opened()
        viewModel.close()
        val byNumber = PickedTitle(setOf("movie:tmdb:5"), mapOf(ArtworkType.BACKDROP to PickedArtwork(second.pick, 1)))
        viewModel.open(title(), noPicks.copy(state = ArtworkPickState.On(ArtworkPickIndex(listOf(byNumber)))))
        advanceUntilIdle()
        assertEquals(listOf(second, first), viewModel.now.shelf.tiles)
    }

    @Test
    fun `the current tile is the made poster in use, else the pick, else Automatic, and none before the picks are read`() {
        val poster = openingPoster(ArtworkType.POSTER, PosterImage.colour(0)!!, PosterTitle.Text)
        fun picks(inUse: Boolean, vararg pick: Pair<ArtworkType, PickedArtwork>) = noPicks.copy(
            state = ArtworkPickState.On(
                ArtworkPickIndex(listOf(PickedTitle(setOf("tt1"), mapOf(*pick), mapOf(ArtworkType.POSTER to MadeArtwork(poster, inUse, 2)))))
            )
        )
        val picked = ArtworkType.POSTER to PickedArtwork(first.pick, 1)
        assertEquals(ArtworkTile.YOURS, picks(true, picked).currentTileKey(setOf("tt1"), ArtworkType.POSTER))
        assertEquals(first.pick.imageKey, picks(false, picked).currentTileKey(setOf("tt1"), ArtworkType.POSTER))
        assertEquals(ArtworkTile.AUTOMATIC, picks(false).currentTileKey(setOf("tt1"), ArtworkType.POSTER))
        assertEquals(poster, picks(false).madeToEdit(setOf("tt1"), ArtworkType.POSTER)?.poster)
        assertEquals(ArtworkTile.AUTOMATIC, noPicks.currentTileKey(setOf("tt1"), ArtworkType.POSTER))
        assertNull(ArtworkPicks.NotRead.currentTileKey(setOf("tt1"), ArtworkType.POSTER))
    }

    @Test
    fun `a full store refuses only a title without an entry`() {
        val full = noPicks.copy(
            state = ArtworkPickState.On(
                ArtworkPickIndex(List(ArtworkPickStore.MAX_TITLES) { PickedTitle(setOf("tt$it"), mapOf(ArtworkType.LOGO to PickedArtwork(first.pick, 1))) })
            )
        )
        assertFalse(full.isFullFor(setOf("tt1")))
        assertTrue(full.isFullFor(setOf("tt9999")))
        assertFalse(noPicks.isFullFor(setOf("tt9999")))
    }
}
