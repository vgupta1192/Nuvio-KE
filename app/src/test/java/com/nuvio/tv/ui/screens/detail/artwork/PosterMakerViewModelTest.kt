package com.nuvio.tv.ui.screens.detail.artwork

import com.nuvio.tv.core.artwork.ArtworkAnswer
import com.nuvio.tv.core.artwork.ArtworkImage
import com.nuvio.tv.core.artwork.ArtworkRequest
import com.nuvio.tv.core.artwork.ArtworkSourceList
import com.nuvio.tv.core.artwork.ArtworkSources
import com.nuvio.tv.core.artwork.address
import com.nuvio.tv.core.contentfilter.TitleKind
import com.nuvio.tv.data.local.ArtworkPickStore
import com.nuvio.tv.data.local.ArtworkSaveResult
import com.nuvio.tv.data.local.MyPhotosStore
import com.nuvio.tv.domain.artwork.ArtworkLanguage
import com.nuvio.tv.domain.artwork.ArtworkPick
import com.nuvio.tv.domain.artwork.ArtworkSource
import com.nuvio.tv.domain.artwork.ArtworkType
import com.nuvio.tv.domain.artwork.MadePoster
import com.nuvio.tv.domain.artwork.PosterImage
import com.nuvio.tv.domain.artwork.PosterTitle
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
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
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Spec 212 C13. */
@OptIn(ExperimentalCoroutinesApi::class)
class PosterMakerViewModelTest {

    private val dispatcher = StandardTestDispatcher()
    private val sources = mockk<ArtworkSources>()
    private val store = mockk<ArtworkPickStore>()
    private val photoStore = mockk<MyPhotosStore> { every { posterPhotos } returns MutableStateFlow(emptyList()) }

    private val clean = image("/cleanbackdrop.jpg")
    private val worded = image("/wordedbackdrop.jpg", "en")
    private val logo = image("/englishlogo.png", "en")
    private val metaHub = ArtworkImage(ArtworkPick.metaHub("tt1234567")!!, ArtworkLanguage.Unknown)
    private val tmdbAnswer = ArtworkAnswer(mapOf(ArtworkType.BACKDROP to listOf(worded, clean), ArtworkType.LOGO to listOf(logo)))
    private val metaHubAnswer = ArtworkAnswer(mapOf(ArtworkType.BACKDROP to listOf(metaHub), ArtworkType.LOGO to listOf(metaHub)))
    private val noAnswer = ArtworkAnswer(emptyMap(), ArtworkType.entries.toSet())
    private val colour = PosterPart.Image(PosterImage.colour(3)!!)
    private val keys = setOf("tt1")

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        coEvery { sources.sourcesFor(any()) } returns ArtworkSourceList(listOf(ArtworkSource.TMDB, ArtworkSource.METAHUB), needsTmdbKey = false)
        coEvery { sources.ask(ArtworkSource.TMDB, any()) } returns tmdbAnswer
        coEvery { sources.ask(ArtworkSource.METAHUB, any()) } returns metaHubAnswer
        coEvery { store.saveMade(any(), any(), any(), any()) } returns ArtworkSaveResult.SAVED
        coEvery { store.deleteMade(any(), any(), any()) } returns ArtworkSaveResult.SAVED
    }

    @After
    fun tearDown() = Dispatchers.resetMain()

    private fun image(path: String, language: String? = null) = ArtworkImage(
        ArtworkPick.tmdb(path, language)!!, language?.let(ArtworkLanguage::Tagged) ?: ArtworkLanguage.NoText, 3840, 2160
    )

    private fun backdrop(image: ArtworkImage) = image.posterImage(ArtworkType.BACKDROP)!!

    private fun target(saved: MadePoster? = null, imdbId: String = "tt1", ownPoster: String? = null) = PosterMakerTarget(
        type = ArtworkType.POSTER,
        name = "Sintel",
        profileId = 1,
        request = ArtworkRequest(TitleKind.MOVIE, imdbId, null, mapOf(ArtworkType.BACKDROP to "https://a/1.jpg"), mapOf(ArtworkType.POSTER to "https://a/2.jpg"), "en"),
        page = PagePictures(emptyMap(), emptyMap(), backdropFromAddon = true),
        ownPoster = ownPoster,
        saved = saved
    )

    private val PosterMakerViewModel.now get() = state.value!!

    private fun TestScope.opened(target: PosterMakerTarget = target()) = PosterMakerViewModel(sources, store, photoStore, mockk(), mockk()).also {
        it.open(target)
        advanceUntilIdle()
    }

    private val opening = openingPoster(ArtworkType.POSTER, backdrop(clean), PosterTitle.logo(logo.pick)!!)

    @Test
    fun `it asks for everything, the pictures Automatic and the addon show included`() = runTest(dispatcher) {
        val asked = slot<ArtworkRequest>()
        coEvery { sources.ask(ArtworkSource.TMDB, capture(asked)) } returns tmdbAnswer
        opened()
        assertEquals(emptyMap<ArtworkType, String>(), asked.captured.automatic)
        assertEquals(emptyMap<ArtworkType, String>(), asked.captured.own)
    }

    @Test
    fun `it opens once TMDB brought a backdrop without text, and a later answer changes nothing`() = runTest(dispatcher) {
        val late = CompletableDeferred<ArtworkAnswer>()
        coEvery { sources.ask(ArtworkSource.METAHUB, any()) } coAnswers { late.await() }
        val maker = opened()
        assertEquals(opening, maker.now.draft)
        assertFalse(maker.now.isChanged)
        late.complete(metaHubAnswer)
        advanceUntilIdle()
        assertEquals(opening, maker.now.draft)
        assertEquals(3, maker.now.pictures(ArtworkType.BACKDROP).all)
    }

    @Test
    fun `without such a backdrop it waits for every source, a failed one too`() = runTest(dispatcher) {
        val late = CompletableDeferred<ArtworkAnswer>()
        coEvery { sources.ask(ArtworkSource.TMDB, any()) } returns noAnswer
        coEvery { sources.ask(ArtworkSource.METAHUB, any()) } coAnswers { late.await() }
        val maker = opened()
        assertNull(maker.now.draft)
        assertNull(maker.now.shown)
        assertFalse(maker.now.canSave)
        late.complete(metaHubAnswer)
        advanceUntilIdle()
        assertEquals(backdrop(metaHub), maker.now.draft?.image)
        assertEquals(PosterTitle.logo(metaHub.pick), maker.now.draft?.title)
        assertEquals(listOf(ArtworkSource.TMDB), maker.now.failed(ArtworkType.BACKDROP))
        // TMDB answers after all: it is offered, and the poster stays.
        coEvery { sources.ask(ArtworkSource.TMDB, any()) } returns tmdbAnswer
        maker.retry(ArtworkType.BACKDROP)
        assertTrue(maker.now.isWaiting)
        advanceUntilIdle()
        assertEquals(backdrop(metaHub), maker.now.draft?.image)
        assertEquals(emptyList<ArtworkSource>(), maker.now.failed(ArtworkType.BACKDROP))
    }

    @Test
    fun `answers that are back at once, and no source at all, open on a poster too`() = runTest(dispatcher) {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        val maker = opened()
        assertEquals(opening, maker.now.draft)
        assertEquals(emptySet<ArtworkSource>(), maker.now.pending)
        coEvery { sources.sourcesFor(any()) } returns ArtworkSourceList(emptyList(), needsTmdbKey = true)
        val bare = opened()
        assertEquals(PosterImage.colour(0), bare.now.draft?.image)
        assertEquals(PosterTitle.Text, bare.now.draft?.title)
    }

    @Test
    fun `what is chosen before the poster is known stays, and counts as a change`() = runTest(dispatcher) {
        val late = CompletableDeferred<ArtworkAnswer>()
        coEvery { sources.ask(ArtworkSource.TMDB, any()) } coAnswers { late.await() }
        val maker = opened()
        maker.showPage(PosterMakerPage.IMAGE)
        maker.take(colour)
        assertEquals(PosterMakerPage.LIST, maker.now.page)
        assertNull(maker.now.draft)
        assertEquals(colour.image, maker.now.shown?.image)
        assertTrue(maker.now.isChanged)
        late.complete(tmdbAnswer)
        advanceUntilIdle()
        assertEquals(colour.image, maker.now.draft?.image)
        assertEquals(PosterTitle.logo(logo.pick), maker.now.draft?.title)
        assertTrue(maker.now.isChanged)
    }

    @Test
    fun `a saved poster is there at once, and Back closes without a question until something changed`() = runTest(dispatcher) {
        val saved = opening.zoomed(3)
        val maker = PosterMakerViewModel(sources, store, photoStore, mockk(), mockk())
        maker.open(target(saved))
        assertEquals(saved, maker.now.draft)
        advanceUntilIdle()
        assertEquals(saved, maker.now.draft)
        maker.change { it.zoomed(1) }
        maker.change { it.zoomed(1) }
        assertEquals(150, maker.now.draft?.zoom)
        maker.back()
        assertEquals(PosterMakerQuestion.DISCARD, maker.now.question)
        maker.dropQuestion()
        maker.change { it.zoomed(-2) }
        maker.back()
        assertEquals(PosterMakerEnd.Left, maker.now.end)
        // It is about to go: nothing moves it any more.
        maker.change { it.zoomed(1) }
        assertEquals(saved, maker.now.draft)
    }

    @Test
    fun `the poster follows a tile the focus rests on, and Back leaves the page with what was there`() = runTest(dispatcher) {
        val maker = opened()
        maker.showPage(PosterMakerPage.IMAGE)
        assertEquals(PosterImageTab.BACKDROPS, maker.now.tab)
        maker.tryOut(PosterPart.Image(backdrop(worded)))
        advanceTimeBy(249)
        assertEquals(opening, maker.now.shown)
        advanceTimeBy(2)
        assertEquals(backdrop(worded), maker.now.shown?.image)
        maker.tryOut(colour)
        maker.back()
        advanceUntilIdle()
        assertEquals(PosterMakerPage.LIST, maker.now.page)
        assertEquals(opening, maker.now.shown)
        maker.showPage(PosterMakerPage.IMAGE)
        maker.take(colour)
        maker.showPage(PosterMakerPage.IMAGE)
        assertEquals(PosterImageTab.COLOURS, maker.now.tab)
    }

    @Test
    fun `Back undoes a move and OK keeps it`() = runTest(dispatcher) {
        val maker = opened()
        maker.showPage(PosterMakerPage.MOVING_TITLE)
        maker.change { it.zoomed(1) }
        maker.back()
        assertEquals(opening, maker.now.draft)
        assertEquals(PosterMakerPage.LIST, maker.now.page)
        maker.showPage(PosterMakerPage.MOVING_TITLE)
        maker.change { it.zoomed(1) }
        maker.endMove()
        assertEquals(110, maker.now.draft?.zoom)
        assertEquals(PosterMakerPage.LIST, maker.now.page)
    }

    @Test
    fun `pictures open on those without text, and on all where no source says`() = runTest(dispatcher) {
        val maker = opened()
        assertEquals(listOf(clean), maker.now.pictures(ArtworkType.BACKDROP).tiles)
        assertEquals(ArtworkLanguage.NoText, maker.now.pictures(ArtworkType.BACKDROP).language)
        assertNull(maker.now.pictures(ArtworkType.LOGO).language)
        maker.showLanguage(ArtworkType.BACKDROP, null)
        assertEquals(3, maker.now.pictures(ArtworkType.BACKDROP).tiles.size)
        // All of them have text: none is listed, and the count says how many there are.
        coEvery { sources.ask(ArtworkSource.TMDB, any()) } returns ArtworkAnswer(mapOf(ArtworkType.BACKDROP to listOf(worded)))
        val texts = opened().now.pictures(ArtworkType.BACKDROP)
        assertEquals(emptyList<ArtworkImage>(), texts.tiles)
        assertEquals(2, texts.all)
        coEvery { sources.ask(ArtworkSource.TMDB, any()) } returns ArtworkAnswer(emptyMap())
        assertEquals(listOf(metaHub), opened().now.pictures(ArtworkType.BACKDROP).tiles)
    }

    @Test
    fun `a part that does not load holds the save until it loads or another is taken`() = runTest(dispatcher) {
        val maker = opened()
        val address = backdrop(clean).address(null)!!
        maker.onPartLoaded(address, false)
        assertTrue(maker.now.isImageBroken)
        maker.save(keys, replacesUnseen = false)
        advanceUntilIdle()
        coVerify(exactly = 0) { store.saveMade(any(), any(), any(), any()) }
        // Taken again, it is asked for again.
        maker.take(PosterPart.Image(backdrop(clean)))
        assertEquals(1, maker.now.attempt)
        assertTrue(maker.now.canSave)
        maker.onPartLoaded(address, false)
        maker.take(colour)
        assertEquals(1, maker.now.attempt)
        assertTrue(maker.now.canSave)
        // The addon has another poster now than the one the recipe was made on.
        val own = openingPoster(ArtworkType.POSTER, PosterImage.ownPoster("https://a/old.jpg"), PosterTitle.None)
        assertTrue(opened(target(own, ownPoster = "https://a/new.jpg")).now.isImageBroken)
        assertFalse(opened(target(own, ownPoster = "https://a/old.jpg")).now.isImageBroken)
    }

    @Test
    fun `it saves once, for the profile it was opened for, and Back waits for it`() = runTest(dispatcher) {
        val writing = CompletableDeferred<ArtworkSaveResult>()
        coEvery { store.saveMade(any(), any(), any(), any()) } coAnswers { writing.await() }
        val maker = opened()
        maker.save(keys, replacesUnseen = false)
        maker.save(keys, replacesUnseen = false)
        maker.back()
        advanceUntilIdle()
        assertTrue(maker.now.saving)
        assertNull(maker.now.end)
        writing.complete(ArtworkSaveResult.SAVED)
        advanceUntilIdle()
        assertEquals(PosterMakerEnd.Saved(opening), maker.now.end)
        coVerify(exactly = 1) { store.saveMade(1, keys, ArtworkType.POSTER, opening) }
    }

    @Test
    fun `a write that is refused says so and keeps the work`() = runTest(dispatcher) {
        val maker = opened(target(opening))
        for ((result, notice) in listOf(ArtworkSaveResult.FULL to PosterMakerNotice.FULL, ArtworkSaveResult.FAILED to PosterMakerNotice.SAVE_FAILED)) {
            coEvery { store.saveMade(any(), any(), any(), any()) } returns result
            maker.save(keys, replacesUnseen = false)
            advanceUntilIdle()
            assertEquals(notice, maker.now.notice)
            assertFalse(maker.now.isBusy)
        }
        coEvery { store.deleteMade(any(), any(), any()) } returns ArtworkSaveResult.FAILED
        maker.ask(PosterMakerQuestion.DELETE)
        maker.delete(keys)
        advanceUntilIdle()
        assertEquals(PosterMakerNotice.DELETE_FAILED, maker.now.notice)
        assertNull(maker.now.question)
        coEvery { store.deleteMade(any(), any(), any()) } returns ArtworkSaveResult.SAVED
        maker.delete(keys)
        advanceUntilIdle()
        assertEquals(PosterMakerEnd.Deleted, maker.now.end)
    }

    @Test
    fun `a made poster it was not opened on is not replaced unasked`() = runTest(dispatcher) {
        val maker = opened()
        maker.save(keys, replacesUnseen = true)
        advanceUntilIdle()
        assertEquals(PosterMakerQuestion.REPLACE, maker.now.question)
        coVerify(exactly = 0) { store.saveMade(any(), any(), any(), any()) }
        maker.save(keys, replacesUnseen = false)
        advanceUntilIdle()
        assertNotNull(maker.now.end)
    }

    @Test
    fun `a save that ends after its maker closed is kept, and does not touch the next one`() = runTest(dispatcher) {
        val writing = CompletableDeferred<ArtworkSaveResult>()
        var written = false
        coEvery { store.saveMade(any(), any(), any(), any()) } coAnswers { writing.await().also { written = true } }
        val maker = opened()
        maker.save(keys, replacesUnseen = false)
        maker.close()
        maker.open(target())
        advanceUntilIdle()
        writing.complete(ArtworkSaveResult.FAILED)
        advanceUntilIdle()
        assertTrue(written)
        assertNull(maker.now.notice)
        assertFalse(maker.now.isBusy)
    }

    @Test
    fun `opening again asks only who did not answer, and another title asks all`() = runTest(dispatcher) {
        coEvery { sources.ask(ArtworkSource.METAHUB, any()) } returns noAnswer
        val maker = opened()
        maker.close()
        maker.open(target())
        advanceUntilIdle()
        assertEquals(opening, maker.now.draft)
        coVerify(exactly = 1) { sources.ask(ArtworkSource.TMDB, any()) }
        coVerify(exactly = 2) { sources.ask(ArtworkSource.METAHUB, any()) }
        maker.open(target(imdbId = "tt2"))
        advanceUntilIdle()
        coVerify(exactly = 2) { sources.ask(ArtworkSource.TMDB, any()) }
    }
}
