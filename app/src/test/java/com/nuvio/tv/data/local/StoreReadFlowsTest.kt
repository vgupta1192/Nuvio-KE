package com.nuvio.tv.data.local

import androidx.datastore.preferences.core.Preferences
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.domain.model.PosterShape
import com.nuvio.tv.domain.model.SavedLibraryItem
import com.nuvio.tv.domain.model.WatchProgress
import com.nuvio.tv.domain.model.WatchedItem
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/** Spec 180 S4 + S5: the library and watched read flows decode once per change, and logos save in one edit. */
class StoreReadFlowsTest {

    private class CountingStore : TestPreferencesDataStore() {
        val writes = AtomicInteger()
        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
            writes.incrementAndGet()
            return super.updateData(transform)
        }
    }

    private val stores = mutableMapOf<Pair<Int, String>, CountingStore>()
    private val factory = mockk<ProfileDataStoreFactory> {
        every { get(any(), any()) } answers { stores.getOrPut(firstArg<Int>() to secondArg()) { CountingStore() } }
    }
    private val profileManager = mockk<ProfileManager> { every { activeProfileId } returns MutableStateFlow(1) }

    private fun item(id: String, type: String = "movie") = SavedLibraryItem(
        id = id, type = type, name = "Name $id", poster = null, posterShape = PosterShape.POSTER, background = null,
        description = null, releaseInfo = null, imdbRating = null, genres = emptyList(), addonBaseUrl = null, addedAt = 1L
    )

    /** Collects [flow] in the background until [block] ends; returns every emission. */
    private suspend fun <T> kotlinx.coroutines.test.TestScope.emissionsOf(
        flow: kotlinx.coroutines.flow.Flow<T>,
        block: suspend () -> Unit
    ): List<T> {
        val seen = CopyOnWriteArrayList<T>()
        val job = launch { flow.collect { seen += it } }
        settle()
        block()
        settle()
        job.cancel()
        return seen
    }

    // The flows hop to Dispatchers.Default (flowOn): give them real time to deliver.
    private suspend fun settle() {
        repeat(5) {
            Thread.sleep(40)
            yield()
        }
    }

    @Test
    fun `library items re-emit on an item change, not on a sort or type edit`() = runTest {
        val library = LibraryPreferences(factory, profileManager)
        library.addItem(item("a"))
        val seen = emissionsOf(library.libraryItems) {
            library.setSortOption("name")
            library.setLastSelectedType("movie")
            library.addItem(item("b"))
        }
        assertEquals(listOf(listOf("a"), listOf("a", "b")), seen.map { list -> list.map { it.id }.sorted() })
    }

    @Test
    fun `isInLibrary follows adds and removes with the same answers`() = runTest {
        val library = LibraryPreferences(factory, profileManager)
        val seen = emissionsOf(library.isInLibrary("a", "MOVIE")) {
            library.addItem(item("a"))
            settle()
            library.setSortOption("name")
            settle()
            library.removeItem("a", "movie")
        }
        assertEquals(listOf(false, true, false), seen)
    }

    @Test
    fun `a removed item stays hidden while its delete is pending`() = runTest {
        val library = LibraryPreferences(factory, profileManager)
        library.addItem(item("a"))
        library.addItem(item("b"))
        library.removeItem("a", "movie")
        assertEquals(listOf("b"), library.libraryItems.first().map { it.id })
        assertEquals(library.getAllItems().map { it.id }, library.libraryItems.first().map { it.id })
    }

    @Test
    fun `updateLogos sets every logo in one edit, as one edit per logo would`() = runTest {
        val library = LibraryPreferences(factory, profileManager)
        listOf(item("a"), item("b", type = "series"), item("c")).forEach { library.addItem(it) }
        val store = stores.getValue(1 to "library_preferences")
        val before = store.writes.get()

        library.updateLogos(
            listOf(
                LibraryPreferences.LogoUpdate("a", "MOVIE", "logo-a"),
                LibraryPreferences.LogoUpdate("b", "series", "logo-b"),
                LibraryPreferences.LogoUpdate("a", "movie", "logo-a2"),
                LibraryPreferences.LogoUpdate("missing", "movie", "x")
            )
        )

        assertEquals(before + 1, store.writes.get())
        val logos = library.getAllItems().associate { it.id to it.logo }
        assertEquals(mapOf("a" to "logo-a2", "b" to "logo-b", "c" to null), logos)
        library.updateLogos(emptyList())
        assertEquals(before + 1, store.writes.get())
    }

    @Test
    fun `watched items re-emit on a watched change, not on a cursor edit`() = runTest {
        val watched = WatchedItemsPreferences(factory, profileManager)
        watched.markAsWatched(WatchedItem(contentId = "tt1", contentType = "movie", title = "One", watchedAt = 1L))
        val seen = emissionsOf(watched.allItems) {
            watched.setDeltaState(5L)
            watched.markSent(watched.unsentItems())
            watched.markAsWatched(WatchedItem(contentId = "tt2", contentType = "movie", title = "Two", watchedAt = 2L))
        }
        assertEquals(listOf(listOf("tt1"), listOf("tt1", "tt2")), seen.map { list -> list.map { it.contentId }.sorted() })
    }

    private fun progress(id: String, at: Long, season: Int? = null, episode: Int? = null) = WatchProgress(
        contentId = id, contentType = if (season == null) "movie" else "series", name = id, poster = null,
        backdrop = null, logo = null, videoId = "$id:$season:$episode", season = season, episode = episode,
        episodeTitle = null, position = 1_000L, duration = 10_000L, lastWatched = at
    )

    @Test
    fun `per-title progress reads answer as before and skip other titles' saves`() = runTest {
        val prefs = WatchProgressPreferences(factory, profileManager)
        prefs.saveProgress(progress("s", 5, 1, 1))
        prefs.saveProgress(progress("s", 9, 1, 2))
        prefs.saveProgress(progress("m", 3))
        // The hot snapshot may first replay an earlier state: wait for the one after all three saves.
        prefs.getProgress("m").first { it != null }
        assertEquals(9L, prefs.getProgress("s").first()?.lastWatched)
        assertEquals(
            mapOf((1 to 1) to 5L, (1 to 2) to 9L),
            prefs.getAllEpisodeProgress("s").first().mapValues { it.value.lastWatched }
        )
        val seen = emissionsOf(prefs.getProgress("s")) {
            prefs.saveProgress(progress("other", 20))
            settle()
            prefs.saveProgress(progress("s", 30, 1, 3))
        }
        assertEquals(listOf(9L, 30L), seen.map { it?.lastWatched })
    }

    @Test
    fun `LastDecoded decodes once per distinct raw value`() {
        val decodes = AtomicInteger()
        val decode = LastDecoded<Set<String>, Int> { decodes.incrementAndGet(); it.size }
        val raw = setOf("x", "y")
        assertEquals(2, decode(raw))
        assertEquals(2, decode(raw))
        assertEquals(2, decode(setOf("y", "x")))
        assertEquals(1, decodes.get())
        assertEquals(1, decode(setOf("z")))
        assertEquals(2, decodes.get())
    }

    @Test
    fun `merged progress order matches the merged map`() {
        fun p(id: String, at: Long, season: Int? = null, episode: Int? = null) = WatchProgress(
            contentId = id, contentType = "series", name = id, poster = null, backdrop = null, logo = null,
            videoId = "$id:$season:$episode", season = season, episode = episode, episodeTitle = null,
            position = 0L, duration = 1L, lastWatched = at
        )
        val archive = linkedMapOf("k1" to p("s", 5, 1, 1), "k2" to p("s", 5, 1, 2), "k3" to p("m", 1))
        val recent = linkedMapOf("k4" to p("s", 9, 1, 3), "k2" to p("s", 7, 1, 2), "k5" to p("s", 9, 1, 1))
        val walked = mutableListOf<WatchProgress>()
        forEachMergedProgress(recent, archive) { walked += it }
        assertEquals(mergeWatchProgressBuckets(recent, archive).values.toList(), walked)
    }
}
