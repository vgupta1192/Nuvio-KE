package com.nuvio.tv.data.local

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.domain.model.WatchProgress
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException

class WatchProgressPreferencesStorageTest {
    // Authors the LEGACY persisted shape: the old Gson writer emitted every
    // non-null field; encodeDefaults + omitted nulls reproduces it.
    private val legacyShapeJson = Json { encodeDefaults = true; explicitNulls = false }

    @Test
    fun `empty legacy storage initializes without writing bucket files`() = runTest {
        val harness = harness(emptyMap())

        val result = harness.preferences.getAllRawEntries()

        assertTrue(result.isEmpty())
        assertEquals(0, harness.recent.updateCount)
        assertEquals(0, harness.archive.updateCount)
        assertEquals(1, harness.metadata.updateCount)
    }

    @Test
    fun `first save writes only the recent store`() = runTest {
        val harness = harness(emptyMap())
        harness.preferences.getAllRawEntries()
        harness.resetUpdateCounts()

        harness.preferences.saveProgress(progress("item", lastWatched = 1L))

        assertEquals(setOf("item"), harness.recent.keys())
        assertTrue(harness.archive.keys().isEmpty())
        assertEquals(1, harness.recent.updateCount)
        assertEquals(0, harness.archive.updateCount)
    }

    @Test
    fun `legacy snapshot migrates into recent and archive stores`() = runTest {
        val harness = harness(legacyEntries())

        val result = harness.preferences.getAllRawEntries()

        assertEquals(250, result.size)
        assertEquals(200, harness.recent.keys().size)
        assertEquals(50, harness.archive.keys().size)
        assertNull(harness.metadata.value[watchProgressEntriesKey])
        assertEquals(
            WATCH_PROGRESS_STORAGE_VERSION,
            harness.metadata.value[watchProgressStorageVersionKey]
        )
        assertEquals(1, harness.recent.updateCount)
        assertEquals(1, harness.archive.updateCount)
        assertEquals(1, harness.metadata.updateCount)
    }

    @Test
    fun `migration preserves a fifteen thousand item library`() = runTest {
        val entries = (0 until 15_000).associate { index ->
            "large$index" to progress("large$index", lastWatched = index.toLong())
        }
        val harness = harness(entries)

        val result = harness.preferences.getAllRawEntries()

        assertEquals(15_000, result.size)
        assertEquals(WATCH_PROGRESS_RECENT_LIMIT, harness.recent.keys().size)
        assertEquals(14_800, harness.archive.keys().size)
        assertTrue("large14999" in harness.recent.keys())
        assertTrue("large0" in harness.archive.keys())
        harness.resetUpdateCounts()

        harness.preferences.saveProgress(
            entries.getValue("large14999").copy(position = 5_000L, lastWatched = 20_000L)
        )

        assertEquals(1, harness.recent.updateCount)
        assertEquals(0, harness.archive.updateCount)
    }

    @Test
    fun `migration is idempotent after storage version is recorded`() = runTest {
        val harness = harness(legacyEntries())
        harness.preferences.getAllRawEntries()
        harness.resetUpdateCounts()
        val second = WatchProgressPreferences(harness.factory, harness.profileManager)

        val result = second.getAllRawEntries()

        assertEquals(250, result.size)
        assertEquals(0, harness.recent.updateCount)
        assertEquals(0, harness.archive.updateCount)
        assertEquals(0, harness.metadata.updateCount)
    }

    @Test
    fun `saving an existing recent item writes only the recent store`() = runTest {
        val entries = legacyEntries()
        val harness = harness(entries)
        harness.preferences.getAllRawEntries()
        harness.resetUpdateCounts()

        harness.preferences.saveProgress(
            entries.getValue("item249").copy(position = 5_000L, lastWatched = 1_000L)
        )

        assertEquals(1, harness.recent.updateCount)
        assertEquals(0, harness.archive.updateCount)
        assertEquals(0, harness.metadata.updateCount)
        assertEquals(5_000L, harness.preferences.getAllRawEntries().getValue("item249").position)
    }

    @Test
    fun `saving an archived item promotes it and evicts the oldest recent item`() = runTest {
        val entries = legacyEntries()
        val harness = harness(entries)
        harness.preferences.getAllRawEntries()
        harness.resetUpdateCounts()

        harness.preferences.saveProgress(
            entries.getValue("item0").copy(position = 5_000L, lastWatched = 1_000L)
        )

        val recentKeys = harness.recent.keys()
        val archiveKeys = harness.archive.keys()
        assertEquals(200, recentKeys.size)
        assertEquals(50, archiveKeys.size)
        assertTrue("item0" in recentKeys)
        assertTrue("item50" in archiveKeys)
        assertFalse("item0" in archiveKeys)
        assertEquals(1, harness.recent.updateCount)
        assertEquals(1, harness.archive.updateCount)
    }

    @Test
    fun `removing an archived item writes the unsent list once, then only the archive`() = runTest {
        val harness = harness(legacyEntries())
        harness.preferences.getAllRawEntries()
        harness.resetUpdateCounts()

        harness.preferences.removeProgress("item0", recordDeletes = false)
        assertEquals(1, harness.recent.updateCount)
        harness.resetUpdateCounts()
        harness.preferences.markSent(harness.preferences.unsentEntries())
        harness.resetUpdateCounts()
        harness.preferences.removeProgress("item1", recordDeletes = false)

        assertEquals(0, harness.recent.updateCount)
        assertEquals(1, harness.archive.updateCount)
        assertFalse("item0" in harness.preferences.getAllRawEntries())
    }

    @Test
    fun `batch saves preserve the recent limit and merged reads`() = runTest {
        val entries = legacyEntries()
        val harness = harness(entries)
        harness.preferences.getAllRawEntries()
        harness.preferences.markSent(harness.preferences.unsentEntries())
        harness.resetUpdateCounts()
        val updates = (0 until 5).map { index ->
            entries.getValue("item$index").copy(lastWatched = 2_000L + index)
        }

        harness.preferences.saveProgressBatch(updates)

        assertEquals(WATCH_PROGRESS_RECENT_LIMIT, harness.recent.keys().size)
        assertEquals(250, harness.preferences.getAllRawEntries().size)
        updates.forEach { update ->
            assertTrue(update.contentId in harness.recent.keys())
        }
        assertTrue(harness.preferences.unsentEntries().keys.containsAll(updates.map { it.contentId }))
        assertEquals(1, harness.recent.updateCount)
        assertEquals(1, harness.archive.updateCount)
    }

    @Test
    fun `remote merge rebalances new entries across both buckets`() = runTest {
        val harness = harness(legacyEntries())
        harness.preferences.getAllRawEntries()
        harness.resetUpdateCounts()
        val remote = progress("remote", lastWatched = 2_000L)

        harness.preferences.mergeRemoteEntries(
            // item0 (time 0) is the one legacy entry the first unsent list leaves out: the server has it.
            remoteEntries = mapOf("remote" to remote, "item0" to progress("item0", lastWatched = 0L))
        )

        val result = harness.preferences.getAllRawEntries()
        assertEquals(251, result.size)
        assertEquals(remote, result["remote"])
        assertTrue("remote" in harness.recent.keys())
        assertEquals(WATCH_PROGRESS_RECENT_LIMIT, harness.recent.keys().size)
        assertEquals(51, harness.archive.keys().size)
        assertEquals(1, harness.recent.updateCount)
        assertEquals(1, harness.archive.updateCount)
    }

    @Test
    fun `a snapshot removes missing entries the server had and keeps unsent ones`() = runTest {
        val harness = harness(emptyMap())
        harness.preferences.saveProgress(progress("sent", lastWatched = 300L))
        harness.preferences.markSent(harness.preferences.unsentEntries())
        harness.preferences.saveProgress(progress("unsent", lastWatched = 100L))

        harness.preferences.mergeRemoteEntries(mapOf("remote" to progress("remote", lastWatched = 200L)))

        assertEquals(setOf("unsent", "remote"), harness.preferences.getAllRawEntries().keys)
        assertEquals(setOf("unsent"), harness.preferences.unsentEntries().keys)
    }

    @Test
    fun `a pulled entry another device removes later goes at the next snapshot`() = runTest {
        val harness = harness(emptyMap())
        harness.preferences.mergeRemoteEntries(mapOf("a" to progress("a", 1L), "b" to progress("b", 900L)))
        // A new process: the list is stored, empty, not rebuilt from the watermark.
        val next = WatchProgressPreferences(harness.factory, harness.profileManager)

        next.mergeRemoteEntries(mapOf("a" to progress("a", 1L)))

        assertEquals(setOf("a"), next.getAllRawEntries().keys)
    }

    @Test
    fun `an unsent entry leaves the list when the server has it as new, and yields to a newer one`() = runTest {
        val harness = harness(emptyMap())
        listOf("same", "newer", "older").forEach { harness.preferences.saveProgress(progress(it, lastWatched = 100L)) }

        harness.preferences.mergeRemoteEntries(
            mapOf(
                "same" to progress("same", 100L),
                "newer" to progress("newer", 200L).copy(position = 7_000L),
                "older" to progress("older", 50L).copy(position = 7_000L)
            )
        )

        assertEquals(setOf("older"), harness.preferences.unsentEntries().keys)
        val stored = harness.preferences.getAllRawEntries()
        assertEquals(7_000L, stored.getValue("newer").position)
        assertEquals(1_000L, stored.getValue("older").position)
    }

    @Test
    fun `a delete event removes a sent entry and keeps an unsent later play`() = runTest {
        val harness = harness(emptyMap())
        harness.preferences.saveProgress(progress("sent", lastWatched = 100L))
        harness.preferences.markSent(harness.preferences.unsentEntries())
        harness.preferences.saveProgress(progress("played-again", lastWatched = 100L))

        harness.preferences.applyRemoteChanges(emptyMap(), deletes = listOf("sent", "played-again"))

        assertEquals(setOf("played-again"), harness.preferences.unsentEntries().keys)
        assertEquals(setOf("played-again"), harness.preferences.getAllRawEntries().keys)
    }

    @Test
    fun `a delete event wins when the same page shows the entry had been uploaded`() = runTest {
        val harness = harness(emptyMap())
        harness.preferences.saveProgress(progress("a", lastWatched = 100L))

        harness.preferences.applyRemoteChanges(emptyMap(), deletes = listOf("a"), uploadedAt = mapOf("a" to 100L))

        assertTrue(harness.preferences.getAllRawEntries().isEmpty())
    }

    @Test
    fun `a mirror row follows the server and goes with its deleted episode`() = runTest {
        val harness = harness(emptyMap())
        val first = episode(1, lastWatched = 10L)
        val second = episode(2, lastWatched = 20L)
        harness.preferences.mergeRemoteEntries(mapOf("show_s1e1" to first, "show_s1e2" to second, "show" to second))

        harness.preferences.mergeRemoteEntries(mapOf("show_s1e1" to first, "show" to first))
        assertEquals(1, harness.preferences.getAllRawEntries().getValue("show").episode)
        assertEquals(1, harness.preferences.allProgress.first().single().episode)

        harness.preferences.applyRemoteChanges(emptyMap(), deletes = listOf("show_s1e1"))
        assertTrue(harness.preferences.getAllRawEntries().isEmpty())
    }

    @Test
    fun `an entry saved again while it was being sent stays unsent`() = runTest {
        val harness = harness(emptyMap())
        harness.preferences.saveProgress(progress("a", lastWatched = 100L))
        val read = harness.preferences.unsentEntries()
        harness.preferences.saveProgress(progress("a", lastWatched = 200L))

        harness.preferences.markSent(read)
        assertEquals(200L, harness.preferences.unsentEntries().getValue("a").lastWatched)

        harness.preferences.markSent(harness.preferences.unsentEntries())
        assertTrue(harness.preferences.unsentEntries().isEmpty())
    }

    @Test
    fun `a removed entry and a placeholder mark are not unsent`() = runTest {
        val harness = harness(emptyMap())
        harness.preferences.saveProgress(progress("removed", lastWatched = 1L))
        harness.preferences.removeProgress("removed", recordDeletes = false)
        assertEquals(emptySet<String>(), harness.recent.value[stringSetPreferencesKey("watch_progress_unsent")])
        harness.preferences.saveProgress(progress("mark", lastWatched = 2L).copy(position = 1_000L, duration = 0L))
        assertEquals(setOf("mark"), harness.preferences.unsentEntries().keys)

        harness.preferences.saveProgress(progress("mark", lastWatched = 3L).copy(position = 1L, duration = 1L))

        assertTrue(harness.preferences.unsentEntries().isEmpty())
    }

    @Test
    fun `the first run after the update lists what is newer than the old watermark`() = runTest {
        val latest = episode(1, lastWatched = 300L)
        val harness = harness(
            legacyEntries() + mapOf(
                "show_s1e1" to latest,
                "show" to latest, // its mirror
                "mark" to progress("mark", lastWatched = 301L).copy(position = 1L, duration = 1L)
            )
        )
        harness.preferences.getAllRawEntries()
        harness.metadata.updateData { current ->
            current.toMutablePreferences().apply { this[longPreferencesKey("last_successful_push_ms")] = 247L }
        }

        assertEquals(setOf("item248", "item249", "show_s1e1"), harness.preferences.unsentEntries().keys)
        // The first snapshot stores the list: what the server lacks and was sent goes, the rest stays.
        harness.preferences.mergeRemoteEntries(mapOf("item248" to progress("item248", 248L)))
        assertEquals(setOf("item248", "item249", "show_s1e1"), harness.preferences.getAllRawEntries().keys)
        assertEquals(setOf("item249", "show_s1e1"), harness.preferences.unsentEntries().keys)
    }

    @Test
    fun `a removed entry is skipped until another device plays it later`() = runTest {
        val harness = harness(emptyMap())
        harness.preferences.saveProgress(progress("a", lastWatched = 100L))
        harness.preferences.removeProgress("a", recordDeletes = true)
        val removedAt = harness.preferences.pendingDeletes().getValue("a")

        harness.preferences.applyRemoteChanges(mapOf("a" to progress("a", removedAt)), deletes = emptyList())
        assertTrue(harness.preferences.getAllRawEntries().isEmpty())
        assertEquals(setOf("a"), harness.preferences.pendingDeletes().keys)

        harness.preferences.applyRemoteChanges(mapOf("a" to progress("a", removedAt + 1)), deletes = emptyList())
        assertEquals(setOf("a"), harness.preferences.getAllRawEntries().keys)
        assertTrue(harness.preferences.pendingDeletes().isEmpty())
        assertTrue(harness.preferences.unsentEntries().isEmpty())
    }

    @Test
    fun `a removal takes the time of a row from a clock that runs ahead`() = runTest {
        val harness = harness(emptyMap())
        val ahead = System.currentTimeMillis() + 3_600_000L
        harness.preferences.saveProgress(progress("a", lastWatched = ahead))

        harness.preferences.removeProgress("a", recordDeletes = true)
        harness.preferences.mergeRemoteEntries(mapOf("a" to progress("a", ahead)))

        assertEquals(mapOf("a" to ahead), harness.preferences.pendingDeletes())
        assertTrue(harness.preferences.getAllRawEntries().isEmpty())
    }

    @Test
    fun `one episode from a clock that runs ahead does not stretch the removal of the others`() = runTest {
        val harness = harness(emptyMap())
        val ahead = System.currentTimeMillis() + 3_600_000L
        harness.preferences.saveProgressBatch(listOf(episode(1, ahead), episode(2, 10L)))
        harness.preferences.removeProgress("show", recordDeletes = true)
        val later = ahead - 1_000L

        // Another device plays episode 2 and a new one after the removal; the old mirror row of episode 1 comes along.
        harness.preferences.mergeRemoteEntries(
            mapOf("show_s1e1" to episode(1, ahead), "show_s1e2" to episode(2, later), "show_s1e3" to episode(3, later), "show" to episode(1, ahead))
        )

        assertEquals(setOf("show_s1e2", "show_s1e3"), harness.preferences.getAllRawEntries().keys)
        assertEquals(setOf("show_s1e1", "show"), harness.preferences.pendingDeletes().keys)
    }

    @Test
    fun `a batch removal queues its episodes and the title row, not the whole title`() = runTest {
        val harness = harness(emptyMap())
        harness.preferences.saveProgressBatch(listOf(episode(1, 10L), episode(2, 20L), episode(3, 30L)))

        val keys = harness.preferences.removeProgressBatch("show", listOf(1 to 1, 1 to 2), recordDeletes = true)

        assertEquals(setOf("show_s1e1", "show_s1e2", "show"), keys)
        assertEquals(keys, harness.preferences.pendingDeletes().keys)
        assertTrue(harness.preferences.titleRemovals().isEmpty())
        assertEquals(setOf("show_s1e3"), harness.preferences.getAllRawEntries().keys)
    }

    @Test
    fun `a play cancels its queued delete, a placeholder mark does not and stays`() = runTest {
        val harness = harness(emptyMap())
        listOf("played", "marked").forEach {
            harness.preferences.saveProgress(progress(it, lastWatched = 100L))
            harness.preferences.removeProgress(it, recordDeletes = true)
        }
        val now = System.currentTimeMillis() + 1_000L
        val mark = progress("marked", now).copy(position = 1L, duration = 1L)
        harness.preferences.saveProgress(progress("played", now))
        harness.preferences.saveProgress(mark)

        assertEquals(setOf("marked"), harness.preferences.pendingDeletes().keys)
        assertEquals(setOf("played"), harness.preferences.unsentEntries().keys)
        harness.preferences.mergeRemoteEntries(mapOf("marked" to progress("marked", 100L), "played" to progress("played", 100L)))
        val stored = harness.preferences.getAllRawEntries()
        assertEquals(1L, stored.getValue("marked").duration)
        assertEquals(now, stored.getValue("played").lastWatched)
        assertEquals(setOf("played"), harness.preferences.unsentEntries().keys)
    }

    @Test
    fun `removing a title queues its own rows only, and later removals of it count`() = runTest {
        val harness = harness(emptyMap())
        val other = progress("show_special", lastWatched = 10L).copy(season = 1, episode = 1)
        harness.preferences.saveProgressBatch(listOf(episode(1, 10L), episode(2, 20L), other))
        harness.preferences.removeProgress("show", season = 1, episode = 1, recordDeletes = true)
        val firstRemoval = harness.preferences.pendingDeletes().getValue("show_s1e1")
        Thread.sleep(5)

        val keys = harness.preferences.removeProgress("show", recordDeletes = true)

        assertEquals(setOf("show", "show_s1e2"), keys)
        assertEquals(setOf("show_special_s1e1"), harness.preferences.getAllRawEntries().keys)
        val titleRemoval = harness.preferences.titleRemovals().values.single()
        // Played elsewhere between the two removals: the second one covers it.
        harness.preferences.applyRemoteChanges(mapOf("show_s1e1" to episode(1, firstRemoval + 1)), deletes = emptyList())
        assertEquals(setOf("show_special_s1e1"), harness.preferences.getAllRawEntries().keys)
        assertEquals(titleRemoval, harness.preferences.pendingDeletes().getValue("show_s1e1"))
    }

    @Test
    fun `a title removal covers unknown episodes, never one played here or elsewhere since`() = runTest {
        val harness = harness(emptyMap())
        harness.preferences.saveProgress(episode(1, lastWatched = 10L))
        harness.preferences.removeProgress("show", recordDeletes = true)
        val removedAt = harness.preferences.titleRemovals().values.single()
        // Played here again, with a clock set back since.
        harness.preferences.saveProgress(episode(1, lastWatched = 50L))

        harness.preferences.applyRemoteChanges(
            mapOf("show_s1e1" to episode(1, 40L), "show_s1e2" to episode(2, removedAt), "show_s1e3" to episode(3, removedAt + 1)),
            deletes = emptyList()
        )
        harness.preferences.applyRemoteChanges(mapOf("show_s1e4" to episode(4, removedAt - 1)), deletes = emptyList())

        assertEquals(setOf("show_s1e1", "show_s1e3"), harness.preferences.getAllRawEntries().keys)
        assertEquals(50L, harness.preferences.unsentEntries().getValue("show_s1e1").lastWatched)
        assertEquals(setOf("show", "show_s1e2", "show_s1e4"), harness.preferences.pendingDeletes().keys)
    }

    @Test
    fun `a removed series does not come back through its mirror row`() = runTest {
        val harness = harness(emptyMap())
        val latest = episode(2, lastWatched = 20L)
        harness.preferences.mergeRemoteEntries(mapOf("show_s1e2" to latest, "show" to latest))
        harness.preferences.removeProgress("show", recordDeletes = true)

        val unknown = episode(3, lastWatched = 30L)
        harness.preferences.mergeRemoteEntries(mapOf("show_s1e3" to unknown, "show_s1e2" to latest, "show" to unknown, "x" to progress("x", 1L)))

        assertEquals(setOf("x"), harness.preferences.getAllRawEntries().keys)
    }

    @Test
    fun `a settled delete leaves the queue unless removed again since`() = runTest {
        val harness = harness(emptyMap())
        harness.preferences.removeProgress("a", recordDeletes = true)
        val sent = harness.preferences.pendingDeletes()
        Thread.sleep(5)
        harness.preferences.removeProgress("a", recordDeletes = true)

        harness.preferences.settleDeletes(sent)
        assertEquals(setOf("a"), harness.preferences.pendingDeletes().keys)
        harness.preferences.settleDeletes(harness.preferences.pendingDeletes())
        assertTrue(harness.preferences.pendingDeletes().isEmpty())
        assertEquals(1, harness.preferences.titleRemovals().size)
    }

    @Test
    fun `a removal is on disk before its archived row goes, and is finished by the next process`() = runTest {
        val harness = harness(legacyEntries())
        harness.preferences.getAllRawEntries()
        harness.archive.failWrites = true
        try {
            harness.preferences.removeProgress("item0", recordDeletes = true)
            fail("the archive write must fail")
        } catch (_: IOException) {
        }
        assertTrue("item0" in harness.archive.keys())

        // Still failing: the store can be read all the same.
        assertEquals(250, WatchProgressPreferences(harness.factory, harness.profileManager).getAllRawEntries().size)
        harness.archive.failWrites = false
        val next = WatchProgressPreferences(harness.factory, harness.profileManager)

        assertFalse("item0" in next.getAllRawEntries())
        assertEquals(49, harness.archive.keys().size)
        assertEquals(setOf("item0"), next.pendingDeletes().keys)
    }

    @Test
    fun `a removal of an entry without a local row is queued`() = runTest {
        val harness = harness(emptyMap())

        assertEquals(setOf("unknown"), harness.preferences.removeProgress("unknown", recordDeletes = true))
        assertEquals(setOf("unknown"), harness.preferences.pendingDeletes().keys)
    }

    @Test
    fun `an unreadable queued delete is skipped, and a wipe drops the queue`() = runTest {
        val harness = harness(emptyMap())
        val key = stringSetPreferencesKey("watch_progress_pending_deletes")
        harness.recent.updateData { it.toMutablePreferences().apply { this[key] = setOf("garbage", "x|b", "7|a") } }

        assertEquals(mapOf("a" to 7L), harness.preferences.pendingDeletes())
        harness.preferences.clearAll()
        assertNull(harness.recent.value[key])
    }

    @Test
    fun `an empty reply changes nothing while local entries exist`() = runTest {
        val harness = harness(emptyMap())
        assertTrue(harness.preferences.mergeRemoteEntries(emptyMap()))
        harness.preferences.saveProgress(progress("a", lastWatched = 1L))

        assertFalse(harness.preferences.mergeRemoteEntries(emptyMap()))
        assertEquals(setOf("a"), harness.preferences.getAllRawEntries().keys)
    }

    @Test
    fun `hydrated artwork merge keeps a position saved after the snapshot`() = runTest {
        val harness = harness(emptyMap())
        val snapshot = progress("item", lastWatched = 1L)
        harness.preferences.saveProgress(snapshot)
        // Playback saves a newer position while the artwork fetch is in flight.
        harness.preferences.saveProgress(snapshot.copy(position = 5_000L, lastWatched = 2L))

        val merged = harness.preferences.mergeHydratedArtwork(
            snapshot = snapshot,
            poster = "poster",
            backdrop = "backdrop",
            logo = "logo",
            name = "Hydrated Name",
            durationMs = 0L
        )

        val stored = harness.preferences.getAllRawEntries().getValue("item")
        assertTrue(merged)
        assertEquals(5_000L, stored.position)
        assertEquals(2L, stored.lastWatched)
        assertEquals(10_000L, stored.duration)
        assertEquals("poster", stored.poster)
        assertEquals("backdrop", stored.backdrop)
        assertEquals("logo", stored.logo)
        assertEquals("Hydrated Name", stored.name)
    }

    @Test
    fun `hydrated artwork merge keeps artwork already on the stored entry`() = runTest {
        val harness = harness(emptyMap())
        val snapshot = progress("item", lastWatched = 1L)
        harness.preferences.saveProgress(snapshot.copy(poster = "own-poster", lastWatched = 2L))

        harness.preferences.mergeHydratedArtwork(
            snapshot = snapshot,
            poster = "hydrated-poster",
            backdrop = "backdrop",
            logo = null,
            name = null,
            durationMs = 0L
        )

        val stored = harness.preferences.getAllRawEntries().getValue("item")
        assertEquals("own-poster", stored.poster)
        assertEquals("backdrop", stored.backdrop)
    }

    @Test
    fun `hydrated artwork merge does not resurrect a removed entry`() = runTest {
        val harness = harness(emptyMap())
        val snapshot = progress("item", lastWatched = 1L)
        harness.preferences.saveProgress(snapshot)
        harness.preferences.removeProgress("item", recordDeletes = false)

        val merged = harness.preferences.mergeHydratedArtwork(
            snapshot = snapshot,
            poster = "poster",
            backdrop = null,
            logo = null,
            name = null,
            durationMs = 0L
        )

        assertFalse(merged)
        assertFalse("item" in harness.preferences.getAllRawEntries())
    }

    @Test
    fun `hydrated artwork merge updates an archived entry in place`() = runTest {
        val entries = legacyEntries()
        val harness = harness(entries)
        harness.preferences.getAllRawEntries()
        assertTrue("item0" in harness.archive.keys())
        harness.resetUpdateCounts()

        val merged = harness.preferences.mergeHydratedArtwork(
            snapshot = entries.getValue("item0"),
            poster = "poster",
            backdrop = "backdrop",
            logo = "logo",
            name = "Hydrated Name",
            durationMs = 0L
        )

        val result = harness.preferences.getAllRawEntries()
        val stored = result.getValue("item0")
        assertTrue(merged)
        assertEquals("poster", stored.poster)
        assertEquals("backdrop", stored.backdrop)
        assertEquals("logo", stored.logo)
        assertEquals("Hydrated Name", stored.name)
        assertEquals(1_000L, stored.position)
        assertEquals(0L, stored.lastWatched)
        assertTrue("item0" in harness.archive.keys())
        assertFalse("item0" in harness.recent.keys())
        assertEquals(1, harness.archive.updateCount)
        assertEquals(0, harness.recent.updateCount)
        assertEquals(250, result.size)
    }

    @Test
    fun `hydrated artwork merge fills only a missing duration`() = runTest {
        val harness = harness(emptyMap())
        val unknown = progress("unknown", lastWatched = 1L).copy(duration = 0L)
        val known = progress("known", lastWatched = 2L)
        harness.preferences.saveProgress(unknown)
        harness.preferences.saveProgress(known)

        val filled = harness.preferences.mergeHydratedArtwork(
            snapshot = unknown,
            poster = null,
            backdrop = null,
            logo = null,
            name = null,
            durationMs = 7_200_000L
        )
        // Stored duration is non-zero, so the hydrated one is ignored and nothing changes.
        val overwritten = harness.preferences.mergeHydratedArtwork(
            snapshot = known,
            poster = null,
            backdrop = null,
            logo = null,
            name = null,
            durationMs = 7_200_000L
        )

        val result = harness.preferences.getAllRawEntries()
        assertTrue(filled)
        assertEquals(7_200_000L, result.getValue("unknown").duration)
        assertFalse(overwritten)
        assertEquals(10_000L, result.getValue("known").duration)
    }

    @Test
    fun `remote delta deletes archived entries and promotes new progress`() = runTest {
        val harness = harness(legacyEntries())
        harness.preferences.getAllRawEntries()
        harness.resetUpdateCounts()
        val remote = progress("remote", lastWatched = 2_000L)

        harness.preferences.applyRemoteChanges(
            upserts = mapOf("remote" to remote),
            deletes = listOf("item0")
        )

        val result = harness.preferences.getAllRawEntries()
        assertEquals(250, result.size)
        assertFalse("item0" in result)
        assertEquals(remote, result["remote"])
        assertTrue("remote" in harness.recent.keys())
        assertEquals(WATCH_PROGRESS_RECENT_LIMIT, harness.recent.keys().size)
    }

    @Test
    fun `progress flow merges both stores after migration`() = runTest {
        val harness = harness(legacyEntries())

        val result = harness.preferences.allProgress.first()

        assertEquals(250, result.size)
        assertEquals("item249", result.first().contentId)
        assertEquals("item0", result.last().contentId)
    }

    @Test
    fun `progress flow does not expose an intermediate bucket write`() = runTest {
        val entries = legacyEntries()
        val harness = harness(entries)
        harness.preferences.allProgress.first()
        val initialEmission = CompletableDeferred<Unit>()
        val nextEmission = async {
            var initialSeen = false
            harness.preferences.allProgress.first {
                if (!initialSeen) {
                    initialSeen = true
                    initialEmission.complete(Unit)
                    false
                } else {
                    true
                }
            }
        }
        initialEmission.await()

        harness.preferences.saveProgress(
            entries.getValue("item0").copy(position = 5_000L, lastWatched = 1_000L)
        )
        val result = nextEmission.await()

        assertEquals(250, result.size)
        assertEquals(5_000L, result.first { it.contentId == "item0" }.position)
    }

    @Test
    fun `read modify write preserves playback and tracking ids`() = runTest {
        val harness = harness(emptyMap())
        harness.preferences.getAllRawEntries()
        val tracked = progress("tracked", lastWatched = 1L).copy(
            source = WatchProgress.SOURCE_SIMKL_PLAYBACK,
            traktPlaybackId = 11L,
            traktMovieId = 12,
            traktShowId = 13,
            traktEpisodeId = 14,
            simklPlaybackId = 21L,
            mdbListPlaybackId = 22L,
            trackingProviderId = "simkl",
            trackingProviderItemId = "simkl:33",
            trackingSourceUrl = "https://simkl.com/tv/33"
        )
        // A sibling entry whose ids are never re-supplied by an incoming save:
        // every saveProgress re-reads the whole bucket through the lenient
        // per-entry reader and rewrites it, which is how a dropping reader
        // erased attribution on entries nobody was updating.
        val sibling = tracked.copy(
            contentId = "sibling",
            videoId = "sibling",
            simklPlaybackId = 31L,
            trackingProviderId = "mdblist",
            trackingProviderItemId = "mdblist:44",
            trackingSourceUrl = "https://mdblist.com/44",
            lastWatched = 2L
        )

        harness.preferences.saveProgress(tracked)
        harness.preferences.saveProgress(sibling)
        harness.preferences.saveProgress(tracked.copy(position = 5_000L, lastWatched = 3L))

        val stored = harness.preferences.getAllRawEntries()
        val updated = stored.getValue("tracked")
        assertEquals(11L, updated.traktPlaybackId)
        assertEquals(12, updated.traktMovieId)
        assertEquals(13, updated.traktShowId)
        assertEquals(14, updated.traktEpisodeId)
        assertEquals(21L, updated.simklPlaybackId)
        assertEquals(22L, updated.mdbListPlaybackId)
        assertEquals("simkl", updated.trackingProviderId)
        assertEquals("simkl:33", updated.trackingProviderItemId)
        assertEquals("https://simkl.com/tv/33", updated.trackingSourceUrl)
        assertEquals(5_000L, updated.position)
        // The untouched sibling keeps its attribution through the rewrite.
        val bystander = stored.getValue("sibling")
        assertEquals(31L, bystander.simklPlaybackId)
        assertEquals("mdblist", bystander.trackingProviderId)
        assertEquals("mdblist:44", bystander.trackingProviderItemId)
        assertEquals("https://mdblist.com/44", bystander.trackingSourceUrl)
    }

    @Test
    fun `cw metadata merge keeps a position saved after the snapshot`() = runTest {
        val harness = harness(emptyMap())
        val snapshot = progress("item", lastWatched = 1L)
        harness.preferences.saveProgress(snapshot)
        // The player saves a newer position while CW enrichment is in flight.
        harness.preferences.saveProgress(snapshot.copy(position = 5_000L, lastWatched = 2L))

        val updated = harness.preferences.mergeContinueWatchingMetadata(
            listOf(
                snapshot.copy(
                    name = "Enriched Name",
                    poster = "poster",
                    backdrop = "backdrop",
                    logo = "logo",
                    episodeTitle = "Episode"
                )
            )
        )

        val stored = harness.preferences.getAllRawEntries().getValue("item")
        assertEquals(1, updated)
        assertEquals(5_000L, stored.position)
        assertEquals(2L, stored.lastWatched)
        assertEquals(10_000L, stored.duration)
        assertEquals("Enriched Name", stored.name)
        assertEquals("poster", stored.poster)
        assertEquals("backdrop", stored.backdrop)
        assertEquals("logo", stored.logo)
        assertEquals("Episode", stored.episodeTitle)
    }

    @Test
    fun `cw metadata merge keeps stored values the enrichment lacks`() = runTest {
        val harness = harness(emptyMap())
        val snapshot = progress("item", lastWatched = 1L)
        harness.preferences.saveProgress(snapshot.copy(name = "Stored Name", poster = "own-poster"))

        harness.preferences.mergeContinueWatchingMetadata(
            listOf(snapshot.copy(name = " ", poster = null, backdrop = "backdrop"))
        )

        val stored = harness.preferences.getAllRawEntries().getValue("item")
        assertEquals("Stored Name", stored.name)
        assertEquals("own-poster", stored.poster)
        assertEquals("backdrop", stored.backdrop)
    }

    @Test
    fun `cw metadata merge does not resurrect a removed entry`() = runTest {
        val harness = harness(emptyMap())
        val snapshot = progress("item", lastWatched = 1L)
        harness.preferences.saveProgress(snapshot)
        harness.preferences.removeProgress("item", recordDeletes = false)

        val updated = harness.preferences.mergeContinueWatchingMetadata(
            listOf(snapshot.copy(poster = "poster"))
        )

        assertEquals(0, updated)
        assertFalse("item" in harness.preferences.getAllRawEntries())
    }

    @Test
    fun `cw metadata merge updates an archived entry in place`() = runTest {
        val entries = legacyEntries()
        val harness = harness(entries)
        harness.preferences.getAllRawEntries()
        assertTrue("item0" in harness.archive.keys())
        harness.preferences.markSent(emptyMap()) // stores the first unsent list
        harness.resetUpdateCounts()

        harness.preferences.mergeContinueWatchingMetadata(
            listOf(entries.getValue("item0").copy(poster = "poster"))
        )

        val stored = harness.preferences.getAllRawEntries().getValue("item0")
        assertEquals("poster", stored.poster)
        assertTrue("item0" in harness.archive.keys())
        assertFalse("item0" in harness.recent.keys())
        assertEquals(1, harness.archive.updateCount)
        assertEquals(0, harness.recent.updateCount)
    }

    private fun harness(entries: Map<String, WatchProgress>): Harness {
        val metadata = CountingPreferencesDataStore(preferences(entries = entries))
        val recent = CountingPreferencesDataStore()
        val archive = CountingPreferencesDataStore()
        val stores = mapOf(
            WATCH_PROGRESS_METADATA_FEATURE to metadata,
            WATCH_PROGRESS_RECENT_FEATURE to recent,
            WATCH_PROGRESS_ARCHIVE_FEATURE to archive
        )
        val factory = mockk<ProfileDataStoreFactory>()
        every { factory.get(any(), any()) } answers {
            stores.getValue(secondArg<String>())
        }
        val profileManager = mockk<ProfileManager>()
        every { profileManager.activeProfileId } returns MutableStateFlow(1)
        return Harness(
            preferences = WatchProgressPreferences(factory, profileManager),
            factory = factory,
            profileManager = profileManager,
            metadata = metadata,
            recent = recent,
            archive = archive
        )
    }

    private fun legacyEntries(): Map<String, WatchProgress> {
        return (0 until 250).associate { index ->
            "item$index" to progress("item$index", lastWatched = index.toLong())
        }
    }

    private class CountingPreferencesDataStore(
        initial: Preferences = androidx.datastore.preferences.core.emptyPreferences()
    ) : TestPreferencesDataStore(initial) {
        var updateCount: Int = 0
            private set
        var failWrites = false

        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
            if (failWrites) throw IOException("disk full")
            val next = super.updateData(transform)
            updateCount += 1
            return next
        }

        fun resetUpdateCount() {
            updateCount = 0
        }
    }

    private fun progress(contentId: String, lastWatched: Long) = WatchProgress(
        contentId = contentId,
        contentType = "movie",
        name = contentId,
        poster = null,
        backdrop = null,
        logo = null,
        videoId = contentId,
        season = null,
        episode = null,
        episodeTitle = null,
        position = 1_000L,
        duration = 10_000L,
        lastWatched = lastWatched
    )

    private fun episode(number: Int, lastWatched: Long) = progress("show", lastWatched)
        .copy(contentType = "series", videoId = "show:1:$number", season = 1, episode = number)

    private fun preferences(entries: Map<String, WatchProgress>): Preferences {
        return emptyPreferences().toMutablePreferences().apply {
            this[watchProgressEntriesKey] = legacyShapeJson.encodeToString(
                MapSerializer(String.serializer(), WatchProgress.serializer()),
                entries
            )
        }.toPreferences()
    }

    private fun TestPreferencesDataStore.keys(): Set<String> {
        val json = value[watchProgressEntriesKey] ?: "{}"
        return legacyShapeJson.parseToJsonElement(json).jsonObject.keys
    }

    private data class Harness(
        val preferences: WatchProgressPreferences,
        val factory: ProfileDataStoreFactory,
        val profileManager: ProfileManager,
        val metadata: CountingPreferencesDataStore,
        val recent: CountingPreferencesDataStore,
        val archive: CountingPreferencesDataStore
    ) {
        fun resetUpdateCounts() {
            metadata.resetUpdateCount()
            recent.resetUpdateCount()
            archive.resetUpdateCount()
        }
    }

}
