package com.nuvio.tv.ui.screens.detail

import com.nuvio.tv.MainDispatcherRule
import com.nuvio.tv.core.contentfilter.ActiveContentFilter
import com.nuvio.tv.core.contentfilter.HiddenTitleIdResolver
import com.nuvio.tv.core.contentfilter.TitleTagLookup
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.core.tmdb.TmdbService
import com.nuvio.tv.data.local.ContentFilterRead
import com.nuvio.tv.data.local.MyPhotosStore
import com.nuvio.tv.data.local.ProfileContentFilterStore
import com.nuvio.tv.data.local.ProfileDataStoreFactory
import com.nuvio.tv.data.local.ProfileLookStore
import com.nuvio.tv.data.local.ProfileRatingCapStore
import com.nuvio.tv.data.local.TestPreferencesDataStore
import com.nuvio.tv.data.remote.supabase.AvatarRepository
import com.nuvio.tv.domain.contentfilter.HiddenTitle
import com.nuvio.tv.domain.model.ContentType
import com.nuvio.tv.domain.model.Meta
import com.nuvio.tv.domain.model.PosterShape
import com.nuvio.tv.domain.model.UserProfile
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.lifecycle.viewModelScope
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** Spec 167 C (D7, D9, D16; red team 23d4bf20, 4374d68d, dbc54420): what Detail's Hide stores, with and without TMDB. */
@OptIn(ExperimentalCoroutinesApi::class)
class DetailHideViewModelTest {

    @get:Rule
    val main = MainDispatcherRule()

    private val activeProfileId = MutableStateFlow(1)
    private val profileManager = mockk<ProfileManager> {
        every { activeProfileId } returns this@DetailHideViewModelTest.activeProfileId
        every { profiles } returns MutableStateFlow(listOf(profile(1, "Arshad"), profile(2, "Zayn")))
        every { storedProfiles } returns MutableStateFlow(listOf(profile(1, "Arshad"), profile(2, "Zayn")))
    }
    private val stores = mutableMapOf<Int, DataStore<Preferences>>()
    private val factory = mockk<ProfileDataStoreFactory> {
        every { get(any(), ProfileContentFilterStore.FEATURE) } answers { stores.getOrPut(firstArg()) { TestPreferencesDataStore() } }
    }
    private val store = ProfileContentFilterStore(factory)

    // What TMDB answers: a value, null (no key), a failure, or never (a hung call).
    private var findTmdb: suspend () -> String? = { "45745" }
    private var findImdb: suspend () -> String? = { "tt1" }
    private val tmdb = mockk<TmdbService> {
        coEvery { apiKey() } returns "k"
        coEvery { ensureTmdbId(any(), any()) } coAnswers { findTmdb() }
        coEvery { tmdbToImdb(any(), any()) } coAnswers { findImdb() }
    }

    private fun viewModel() = DetailHideViewModel(
        profileManager = profileManager,
        store = store,
        ratingCaps = mockk<ProfileRatingCapStore> { every { capFor(any()) } returns flowOf(null) },
        looks = mockk<ProfileLookStore> { every { entryFor(any()) } returns flowOf(null) },
        myPhotos = mockk<MyPhotosStore> { every { photos } returns MutableStateFlow(emptyList()) },
        avatars = mockk<AvatarRepository>(relaxed = true),
        activeContentFilter = mockk<ActiveContentFilter> { coEvery { builtInPacks() } returns emptyList() },
        lookup = mockk<TitleTagLookup> { every { tmdbKey(any()) } returns null },
        idResolver = resolver
    )

    // The app-wide resolver (D16), on the test dispatcher.
    private val resolver = HiddenTitleIdResolver(profileManager, store, tmdb, main.dispatcher)

    private val zayn = HideRow(profile(2, "Zayn"), avatarArt = null, cap = null, packsOn = 0, hidden = false)

    private suspend fun hiddenOn(profileId: Int): List<HiddenTitle> =
        (store.settingsFor(profileId).first() as ContentFilterRead.Stored).settings.hiddenTitles

    @Test
    fun `Hide shows only on the primary profile`() = runTest(main.dispatcher) {
        val vm = viewModel()
        advanceUntilIdle()
        assertTrue(vm.visible.value)
        activeProfileId.value = 2
        advanceUntilIdle()
        assertFalse(vm.visible.value)
    }

    @Test
    fun `an IMDb page's hide stores its TMDB id too, and its name and year`() = runTest(main.dispatcher) {
        val vm = viewModel()
        vm.bind(meta(id = "tt1", releaseInfo = "2015"))
        vm.toggle(zayn)
        advanceUntilIdle()
        assertEquals(listOf(HiddenTitle(listOf("movie:tt1", "movie:tmdb:45745"), "Cosmos Laundromat", 2015)), hiddenOn(2))
        assertEquals("other profiles untouched", emptyList<HiddenTitle>(), hiddenOn(1))
    }

    @Test
    fun `a tmdb page without an IMDb id stores the IMDb id TMDB gives without a tag-cache alias`() = runTest(main.dispatcher) {
        val vm = viewModel()
        vm.bind(meta(id = "tmdb:45745"))
        vm.toggle(zayn)
        advanceUntilIdle()
        assertEquals(setOf("movie:tmdb:45745", "movie:tt1"), hiddenOn(2).single().keys.toSet())
    }

    @Test
    fun `no TMDB key or a failed lookup still hides by the page's own ids`() = runTest(main.dispatcher) {
        findTmdb = { null } // a household build without a key: ensureTmdbId finds nothing
        val vm = viewModel()
        vm.bind(meta(id = "tt1"))
        vm.toggle(zayn)
        advanceUntilIdle()
        assertEquals(listOf("movie:tt1"), hiddenOn(2).single().keys)

        findImdb = { throw IllegalStateException("offline") }
        vm.bind(meta(id = "tmdb:9"))
        vm.toggle(zayn)
        advanceUntilIdle()
        assertEquals(listOf("movie:tt1", "movie:tmdb:9"), hiddenOn(2).flatMap { it.keys })
    }

    @Test
    fun `a hide is written at once while TMDB hangs, and the late answer is merged in after leaving the page (D16)`() = runTest(main.dispatcher) {
        val late = CompletableDeferred<String?>()
        findTmdb = { late.await() }
        val vm = viewModel()
        vm.bind(meta(id = "tt1"))
        vm.toggle(zayn)
        main.dispatcher.scheduler.runCurrent()
        assertEquals("no wait for TMDB", listOf("movie:tt1"), hiddenOn(2).single().keys)
        vm.viewModelScope.cancel() // Detail closed
        late.complete("45745")
        advanceUntilIdle()
        assertEquals(listOf("movie:tt1", "movie:tmdb:45745"), hiddenOn(2).single().keys)
        assertEquals("a profile it isn't hidden on stays so", emptyList<HiddenTitle>(), hiddenOn(1))
    }

    @Test
    fun `leaving the page while the hide is written still stores it and completes it`() = runTest(main.dispatcher) {
        val gate = CompletableDeferred<Unit>()
        stores[2] = object : TestPreferencesDataStore() {
            override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
                gate.await()
                return super.updateData(transform)
            }
        }
        val vm = viewModel()
        vm.bind(meta(id = "tt1"))
        vm.toggle(zayn)
        main.dispatcher.scheduler.runCurrent()
        vm.viewModelScope.cancel() // Detail closed mid-write
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(listOf("movie:tt1", "movie:tmdb:45745"), hiddenOn(2).single().keys)
    }

    @Test
    fun `leaving the page while an unhide is written still shows the title again`() = runTest(main.dispatcher) {
        val gate = CompletableDeferred<Unit>()
        var gated = false
        stores[2] = object : TestPreferencesDataStore() {
            override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
                if (gated) gate.await()
                return super.updateData(transform)
            }
        }
        store.hideTitle(2, HiddenTitle(listOf("movie:tt1"), "Cosmos Laundromat"))
        gated = true
        val vm = viewModel()
        vm.bind(meta(id = "tt1"))
        vm.toggle(zayn.copy(hidden = true))
        main.dispatcher.scheduler.runCurrent()
        vm.viewModelScope.cancel()
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(emptyList<HiddenTitle>(), hiddenOn(2))
    }

    @Test
    fun `a late answer never undoes an unhide made while it was on its way`() = runTest(main.dispatcher) {
        val late = CompletableDeferred<String?>()
        findTmdb = { late.await() }
        val vm = viewModel()
        vm.bind(meta(id = "tt1"))
        vm.toggle(zayn)
        advanceUntilIdle()
        vm.toggle(zayn.copy(hidden = true))
        advanceUntilIdle()
        late.complete("45745")
        advanceUntilIdle()
        assertEquals(emptyList<HiddenTitle>(), hiddenOn(2))
    }

    @Test
    fun `a failed lookup is asked again by the next hide, whose answer completes the hide already stored`() = runTest(main.dispatcher) {
        var calls = 0
        findTmdb = { calls++; if (calls == 1) null else "45745" }
        val vm = viewModel()
        vm.bind(meta(id = "tt1"))
        vm.toggle(zayn)
        advanceUntilIdle()
        assertEquals(listOf("movie:tt1"), hiddenOn(2).single().keys)
        vm.toggle(HideRow(profile(1, "Arshad"), avatarArt = null, cap = null, packsOn = 0, hidden = false))
        advanceUntilIdle()
        assertEquals(2, calls)
        assertEquals(listOf("movie:tt1", "movie:tmdb:45745"), hiddenOn(2).single().keys)
        assertEquals(listOf("movie:tt1", "movie:tmdb:45745"), hiddenOn(1).single().keys)
    }

    @Test
    fun `an empty or junk IMDb id from the addon is no IMDb id, TMDB's answer is stored (D15)`() = runTest(main.dispatcher) {
        listOf("", "ttx", "tt").forEach { junk ->
            stores.clear()
            val vm = viewModel()
            vm.bind(meta(id = "tmdb:45745", imdbId = junk))
            vm.toggle(zayn)
            advanceUntilIdle()
            assertEquals(junk, setOf("movie:tmdb:45745", "movie:tt1"), hiddenOn(2).single().keys.toSet())
        }
        findImdb = { "not-imdb" }
        stores.clear()
        val vm = viewModel()
        vm.bind(meta(id = "tmdb:45745"))
        vm.toggle(zayn)
        advanceUntilIdle()
        assertEquals("a junk answer from TMDB is dropped too", listOf("movie:tmdb:45745"), hiddenOn(2).single().keys)
    }

    @Test
    fun `the hide uses the newest name the page loaded`() = runTest(main.dispatcher) {
        val vm = viewModel()
        vm.bind(meta(id = "tt1"))
        vm.bind(meta(id = "tt1", name = "Cosmos Laundromat: First Cycle"))
        vm.toggle(zayn)
        advanceUntilIdle()
        assertEquals(
            listOf(HiddenTitle(listOf("movie:tt1", "movie:tmdb:45745"), "Cosmos Laundromat: First Cycle")),
            hiddenOn(2)
        )
    }

    @Test
    fun `OK on a hidden profile shows the title again, by any of its ids`() = runTest(main.dispatcher) {
        // Hidden from its TMDB page, completed with its IMDb id (D16).
        store.hideTitle(2, HiddenTitle(listOf("movie:tmdb:45745", "movie:kitsu:1", "movie:tt1"), "Cosmos Laundromat"))
        val vm = viewModel()
        vm.bind(meta(id = "tt1"))
        vm.toggle(zayn.copy(hidden = true))
        advanceUntilIdle()
        assertEquals(emptyList<HiddenTitle>(), hiddenOn(2))
    }

    @Test
    fun `a profile whose filters can't be read is never written`() = runTest(main.dispatcher) {
        val vm = viewModel()
        vm.bind(meta(id = "tt1"))
        vm.toggle(zayn.copy(hidden = null))
        advanceUntilIdle()
        assertEquals(emptyList<HiddenTitle>(), hiddenOn(2))
    }

    private companion object {
        fun profile(id: Int, name: String) = UserProfile(id = id, name = name, avatarColorHex = "#1E88E5")

        fun meta(id: String, name: String = "Cosmos Laundromat", releaseInfo: String? = null, imdbId: String? = null) = Meta(
            id = id, type = ContentType.MOVIE, name = name, poster = null, posterShape = PosterShape.POSTER,
            background = null, logo = null, description = null, releaseInfo = releaseInfo, imdbRating = null,
            genres = emptyList(), runtime = null, director = emptyList(), writer = emptyList(), cast = emptyList(),
            castMembers = emptyList(), videos = emptyList(), country = null, awards = null, language = null,
            links = emptyList(), imdbId = imdbId
        )
    }
}
