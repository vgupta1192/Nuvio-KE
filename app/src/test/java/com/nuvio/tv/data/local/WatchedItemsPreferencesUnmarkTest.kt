package com.nuvio.tv.data.local

import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.domain.model.WatchedItem
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Pins the null season/episode semantics of [WatchedItemsPreferences.unmarkAsWatched]:
 * a whole-content removal must sweep per-episode entries too (mirroring
 * WatchProgressPreferences.removeProgress), not just the series-level key.
 */
class WatchedItemsPreferencesUnmarkTest {

    private val store = TestPreferencesDataStore()
    private val preferences: WatchedItemsPreferences

    init {
        val factory = mockk<ProfileDataStoreFactory>()
        every { factory.get(any(), any()) } returns store
        val profileManager = mockk<ProfileManager>()
        every { profileManager.activeProfileId } returns MutableStateFlow(1)
        preferences = WatchedItemsPreferences(factory, profileManager)
    }

    @Test
    fun `unmark with null season and episode removes series-level and episode entries`() = runTest {
        seedItems(
            seriesLevel("tt1"),
            episode("tt1", 1, 1),
            episode("tt1", 1, 2),
            episode("tt2", 1, 1)
        )

        preferences.unmarkAsWatched("tt1", season = null, episode = null, recordDeletes = false)

        val remaining = preferences.allItems.first()
        assertEquals(listOf("tt2" to (1 to 1)), remaining.map { it.contentId to (it.season!! to it.episode!!) })
    }

    @Test
    fun `unmark with explicit episode removes only that episode`() = runTest {
        seedItems(
            seriesLevel("tt1"),
            episode("tt1", 1, 1),
            episode("tt1", 1, 2)
        )

        preferences.unmarkAsWatched("tt1", season = 1, episode = 1, recordDeletes = false)

        val remaining = preferences.allItems.first().map { it.season to it.episode }
        assertEquals(listOf(null to null, 1 to 2), remaining)
    }

    @Test
    fun `an unmarked item leaves the unsent list, a marked one joins it`() = runTest {
        seedItems(episode("tt1", 1, 1), episode("tt1", 1, 2), episode("tt2", 1, 1))
        assertEquals(3, preferences.unsentItems().size)

        preferences.unmarkAsWatched("tt1", recordDeletes = false)
        assertEquals(setOf(watchedItemKey("tt2", 1, 1)), storedUnsent())
        preferences.unmarkAsWatchedBatch("tt2", listOf(1 to 1), recordDeletes = false)
        assertEquals(emptySet<String>(), storedUnsent())

        preferences.markAsWatched(episode("tt3", 1, 1), profileId = 1)
        assertEquals(setOf(watchedItemKey("tt3", 1, 1)), storedUnsent())
    }

    @Test
    fun `an item marked again while it was being sent stays unsent`() = runTest {
        seedItems(episode("tt1", 1, 1))
        val read = preferences.unsentItems()
        seedItems(episode("tt1", 1, 1).copy(watchedAt = 5L))

        preferences.markSent(read)
        assertEquals(listOf(5L), preferences.unsentItems().map { it.watchedAt })
        preferences.markSent(preferences.unsentItems())
        assertEquals(emptyList<WatchedItem>(), preferences.unsentItems())
    }

    @Test
    fun `the first run after the update lists what is newer than the old watermark`() = runTest {
        seedItems(episode("tt1", 1, 1).copy(watchedAt = 10L), episode("tt1", 1, 2).copy(watchedAt = 30L))
        store.updateData { current ->
            current.toMutablePreferences().apply {
                remove(stringSetPreferencesKey("watched_items_unsent"))
                this[longPreferencesKey("last_successful_watched_push_ms")] = 20L
            }
        }

        assertEquals(listOf(30L), preferences.unsentItems().map { it.watchedAt })
        preferences.replaceWithRemoteItems(listOf(episode("tt9", 1, 1)))
        assertEquals(setOf("tt1" to 2, "tt9" to 1), preferences.getAllItems().map { it.contentId to it.episode }.toSet())
    }

    @Test
    fun `a snapshot removes sent items the server lacks and keeps a newer unsent mark`() = runTest {
        seedItems(episode("sent", 1, 1), episode("again", 1, 1))
        preferences.markSent(preferences.unsentItems())
        seedItems(episode("again", 1, 1).copy(watchedAt = 50L), episode("new", 1, 1).copy(watchedAt = 5L))

        preferences.replaceWithRemoteItems(listOf(episode("again", 1, 1).copy(watchedAt = 40L)))

        assertEquals(setOf("again" to 50L, "new" to 5L), preferences.getAllItems().map { it.contentId to it.watchedAt }.toSet())
        assertEquals(setOf("again", "new"), preferences.unsentItems().map { it.contentId }.toSet())
        assertEquals(false, preferences.replaceWithRemoteItems(emptyList()))
        assertEquals(2, preferences.getAllItems().size)
    }

    @Test
    fun `a delete event keeps an unsent later mark unless the page shows it was uploaded`() = runTest {
        seedItems(episode("tt1", 1, 1).copy(watchedAt = 50L))
        val key = watchedItemKey("tt1", 1, 1)

        preferences.applyRemoteChanges(emptyList(), listOf(key), uploadedAt = mapOf(key to 40L))
        assertEquals(1, preferences.getAllItems().size)

        preferences.applyRemoteChanges(emptyList(), listOf(key), uploadedAt = mapOf(key to 50L))
        assertEquals(emptyList<WatchedItem>(), preferences.getAllItems())
        assertEquals(emptyList<WatchedItem>(), preferences.unsentItems())
    }

    @Test
    fun `a whole-title unmark queues every stored item and the title, a mark cancels its own`() = runTest {
        seedItems(episode("tt1", 1, 1), episode("tt1", 1, 2), episode("tt2", 1, 1))

        val keys = preferences.unmarkAsWatched("tt1", recordDeletes = true)

        assertEquals(setOf(watchedItemKey("tt1", 1, 1), watchedItemKey("tt1", 1, 2), watchedItemKey("tt1", null, null)), keys)
        assertEquals(keys, preferences.pendingDeletes().keys)
        preferences.markAsWatched(episode("tt1", 1, 2), profileId = 1)
        assertEquals(keys - watchedItemKey("tt1", 1, 2), preferences.pendingDeletes().keys)
        assertEquals(setOf(watchedItemKey("tt2", 1, 1), watchedItemKey("tt1", 1, 2)), storedUnsent())
    }

    @Test
    fun `an unmarked item stays unmarked at a snapshot unless marked elsewhere later`() = runTest {
        seedItems(episode("tt1", 1, 1), episode("tt1", 1, 2))
        preferences.unmarkAsWatchedBatch("tt1", listOf(1 to 1, 1 to 2), recordDeletes = true)
        val removedAt = preferences.pendingDeletes().values.first()

        preferences.replaceWithRemoteItems(
            listOf(episode("tt1", 1, 1).copy(watchedAt = removedAt), episode("tt1", 1, 2).copy(watchedAt = removedAt + 1))
        )

        assertEquals(listOf(1 to 2), preferences.getAllItems().map { it.season to it.episode })
        assertEquals(setOf(watchedItemKey("tt1", 1, 1)), preferences.pendingDeletes().keys)
    }

    @Test
    fun `a title unmark covers an unknown episode, not one marked here since and already sent`() = runTest {
        seedItems(episode("tt1", 1, 1))
        preferences.unmarkAsWatched("tt1", recordDeletes = true)
        // Marked again with a clock set back since the removal.
        seedItems(episode("tt1", 1, 1).copy(watchedAt = 50L))
        preferences.markSent(preferences.unsentItems())

        preferences.replaceWithRemoteItems(listOf(episode("tt1", 1, 1).copy(watchedAt = 50L), episode("tt1", 1, 3)))

        assertEquals(listOf(1), preferences.getAllItems().map { it.episode })
        assertEquals(setOf(watchedItemKey("tt1", null, null), watchedItemKey("tt1", 1, 3)), preferences.pendingDeletes().keys)
        assertEquals(1, preferences.titleRemovals().size)
    }

    @Test
    fun `a watched key gives back its parts`() {
        assertEquals(Triple("tt1", 1, 2), parseWatchedItemKey(watchedItemKey("tt1", 1, 2)))
        assertEquals(Triple("a|b", null, null), parseWatchedItemKey(watchedItemKey("a|b", null, null)))
    }

    private fun storedUnsent(): Set<String>? = store.value[stringSetPreferencesKey("watched_items_unsent")]

    private suspend fun seedItems(vararg items: WatchedItem) {
        preferences.markAsWatchedBatch(items.toList(), profileId = 1)
    }

    private fun seriesLevel(contentId: String) = WatchedItem(
        contentId = contentId,
        contentType = "series",
        title = contentId,
        season = null,
        episode = null,
        watchedAt = 0L
    )

    private fun episode(contentId: String, season: Int, episode: Int) = WatchedItem(
        contentId = contentId,
        contentType = "series",
        title = "$contentId s$season e$episode",
        season = season,
        episode = episode,
        watchedAt = 0L
    )

}
