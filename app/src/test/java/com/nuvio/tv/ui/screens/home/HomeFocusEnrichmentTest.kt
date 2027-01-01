package com.nuvio.tv.ui.screens.home

import androidx.lifecycle.viewModelScope
import com.nuvio.tv.core.network.NetworkResult
import com.nuvio.tv.core.tmdb.TmdbService
import com.nuvio.tv.domain.model.ContentType
import com.nuvio.tv.domain.model.Meta
import com.nuvio.tv.domain.model.MetaPreview
import com.nuvio.tv.domain.model.PosterShape
import com.nuvio.tv.domain.repository.MetaRepository
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Spec 217 L7-05, L7-06, X1-02: what focusing a Home card asks for and publishes. The pipelines run on real IO threads. */
@OptIn(ExperimentalCoroutinesApi::class)
class HomeFocusEnrichmentTest {
    /** One getMetaFromAllAddons call: the id asked for, and the source addon only the hero's lookup names. */
    private data class Ask(val id: String, val sourceUrl: String?)

    private val asks = CopyOnWriteArrayList<Ask>()
    private lateinit var viewModel: HomeViewModel

    @Before
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun tearDown() {
        viewModel.viewModelScope.cancel()
        Dispatchers.resetMain()
    }

    private fun start(tmdbService: TmdbService = mockk(), answer: suspend (Ask) -> NetworkResult<Meta>) {
        val repository = mockk<MetaRepository> {
            every { getMetaFromAllAddons(any(), any(), any(), any()) } answers {
                val ask = Ask(secondArg(), thirdArg())
                asks += ask
                flow {
                    emit(NetworkResult.Loading)
                    emit(answer(ask))
                }
            }
        }
        viewModel = testHomeViewModel(metaRepository = repository, tmdbService = tmdbService).apply {
            startupGracePeriodActive = false
            externalMetaPrefetchEnabled = true
        }
    }

    private fun heroAsks(id: String) = asks.count { it == Ask(id, SOURCE) }

    @Test
    fun `a failed lookup is asked again on the next focus, a missing title is not`() {
        start { ask -> NetworkResult.Error("no", if (ask.id == "missing") NetworkResult.META_NOT_FOUND_CODE else null) }
        for (id in listOf("failed", "missing")) {
            viewModel.onItemFocusPipeline(card(id))
            awaitUntil("$id settled") { id in viewModel._enrichedPreviews.value && viewModel.pendingFocusEnrichItemId == null }
        }
        assertFalse("failed" in viewModel.prefetchedExternalMetaIds)
        assertTrue("missing" in viewModel.prefetchedExternalMetaIds)

        viewModel.onItemFocusPipeline(card("missing"))
        Thread.sleep(400) // past the 220 ms focus debounce
        assertEquals(1, heroAsks("missing"))
        viewModel.onItemFocusPipeline(card("failed"))
        awaitUntil("the failed title asked again") { heroAsks("failed") == 2 }
    }

    @Test
    fun `after a reload a final answer replaces the old hero copy, a failed request keeps it`() {
        val code = java.util.concurrent.atomic.AtomicReference<Int?>(NetworkResult.SOURCE_SUFFICIENT_CODE)
        start { ask -> NetworkResult.Error("no", if (ask.sourceUrl == null) null else code.get()) }
        fun focus(name: String) {
            viewModel.prefetchedExternalMetaIds.clear() // what a catalog reload does
            val before = heroAsks("a")
            viewModel.onItemFocusPipeline(card("a", name))
            awaitUntil("$name settled") { heroAsks("a") > before && viewModel.pendingFocusEnrichItemId == null }
        }
        fun heroName() = viewModel._enrichedPreviews.value["a"]?.name

        focus("old")
        focus("new")
        assertEquals("new", heroName())

        code.set(null)
        focus("newer")
        assertEquals("new", heroName())
    }

    @Test
    fun `focusing a card whose neighbour lookup is still running waits for the answer`() {
        val gate = CompletableDeferred<Unit>()
        start {
            gate.await()
            NetworkResult.Error("no", NetworkResult.META_NOT_FOUND_CODE)
        }
        viewModel.preloadAdjacentItemPipeline(card("next"))
        awaitUntil("the neighbour lookup") { heroAsks("next") == 1 }

        viewModel.onItemFocusPipeline(card("next"))
        awaitUntil("the focus lookup") { heroAsks("next") == 2 }
        Thread.sleep(100)
        assertFalse("next" in viewModel._enrichedPreviews.value)
        assertEquals("next", viewModel._enrichingItemId.value)

        gate.complete(Unit)
        awaitUntil("published") { "next" in viewModel._enrichedPreviews.value }
    }

    @Test
    fun `a tmdb card warms Details under its IMDb id`() {
        val tmdb = mockk<TmdbService> { coEvery { tmdbToImdb(603, "movie") } returns "tt0133093" }
        start(tmdb) { NetworkResult.Error("no", NetworkResult.META_NOT_FOUND_CODE) }

        viewModel.onItemFocusPipeline(card("tmdb:603"))

        awaitUntil("the Details lookup") { Ask("tt0133093", null) in asks }
        assertFalse(Ask("tmdb:603", null) in asks)
    }

    private fun awaitUntil(what: String, condition: () -> Boolean) {
        repeat(250) {
            if (condition()) return
            Thread.sleep(20)
        }
        throw AssertionError("timed out: $what")
    }

    private fun card(id: String, name: String = id) = MetaPreview(
        id = id, type = ContentType.MOVIE, name = name, poster = null, posterShape = PosterShape.POSTER,
        background = null, logo = null, description = null, releaseInfo = null, imdbRating = null,
        genres = emptyList(), sourceAddonBaseUrl = SOURCE
    )

    private companion object {
        const val SOURCE = "https://source.example"
    }
}
