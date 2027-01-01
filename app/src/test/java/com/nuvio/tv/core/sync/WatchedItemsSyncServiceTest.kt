package com.nuvio.tv.core.sync

import com.nuvio.tv.core.auth.AuthManager
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.data.local.ProfileDataStoreFactory
import com.nuvio.tv.data.local.TestPreferencesDataStore
import com.nuvio.tv.data.local.WatchedItemsPreferences
import com.nuvio.tv.data.local.watchedItemKey
import com.nuvio.tv.data.repository.WatchedArtworkHydrator
import com.nuvio.tv.domain.model.WatchedItem
import io.github.jan.supabase.postgrest.Postgrest
import io.github.jan.supabase.postgrest.result.PostgrestResult
import io.github.jan.supabase.serializer.KotlinXSerializer
import io.ktor.http.Headers
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * L9-01: a push for a captured profile must read THAT profile's watched items, not the
 * active profile's (startup pull racing the profile picker).
 * Spec 201 D7: the server's delete applies unless the item was never sent; unsent items go out after a pull.
 */
class WatchedItemsSyncServiceTest {
    private val activeProfileId = MutableStateFlow(1)
    private val stores = mutableMapOf<Int, TestPreferencesDataStore>()
    private val rpcCalls = mutableListOf<Pair<String, JsonObject>>()
    @Volatile private var rpcFails = false
    private var failingFunction: String? = null
    @Volatile private var rpcCancels = false
    // Non-null: rpc returns a real result with this body, so pulls can decode and succeed.
    @Volatile private var rpcBody: String? = null
    // As rpcBody, for one function.
    private val rpcBodies = mutableMapOf<String, String>()
    @Volatile private var liveSession = true

    private val pushHealth = SyncPushHealth()
    private val preferences: WatchedItemsPreferences
    private val service: WatchedItemsSyncService
    private val hydrator = mockk<WatchedArtworkHydrator>(relaxed = true)

    init {
        val factory = mockk<ProfileDataStoreFactory>()
        every { factory.get(any(), any()) } answers {
            synchronized(stores) { stores.getOrPut(firstArg()) { TestPreferencesDataStore() } }
        }
        val profileManager = mockk<ProfileManager>()
        every { profileManager.activeProfileId } returns activeProfileId
        preferences = WatchedItemsPreferences(factory, profileManager)

        val postgrest = mockk<Postgrest>()
        every { postgrest.serializer } returns KotlinXSerializer()
        coEvery { postgrest.rpc(any<String>(), any<JsonObject>(), any()) } answers {
            if (rpcFails || firstArg<String>() == failingFunction) throw IllegalStateException("rpc failed")
            if (rpcCancels) throw CancellationException("scope cancelled")
            synchronized(rpcCalls) { rpcCalls += firstArg<String>() to secondArg<JsonObject>() }
            (rpcBodies[firstArg<String>()] ?: rpcBody)?.let { PostgrestResult(it, Headers.Empty, postgrest) } ?: mockk<PostgrestResult>(relaxed = true)
        }
        val identity = mockk<SyncClientIdentity>()
        every { identity.currentClientId() } returns "nuvio-tv-test-client-id"
        service = WatchedItemsSyncService(
            authManager = mockk<AuthManager>(relaxed = true).also {
                every { it.hasLiveSession() } answers { liveSession }
            },
            postgrest = postgrest,
            watchedItemsPreferences = preferences,
            profileManager = profileManager,
            syncClientIdentity = identity,
            pushHealth = pushHealth,
            artworkHydrator = hydrator
        )
    }

    @Test
    fun `without a live session push and pulls send nothing and leave local ticks alone`() = runTest {
        preferences.markAsWatched(item("local"), profileId = 1)
        liveSession = false

        assertTrue(service.pushUnsentToRemote(setOf(LOCAL_KEY), profileId = 1).isFailure)
        assertTrue(service.syncSnapshotFromRemote(profileId = 1).isFailure)
        assertTrue(service.syncDeltaFromRemote(profileId = 1).isFailure)

        assertTrue(rpcCalls.isEmpty())
        assertEquals(listOf("local"), preferences.getAllItems(profileId = 1).map { it.contentId })
        assertEquals(listOf("local"), preferences.unsentItems(profileId = 1).map { it.contentId })
    }

    @Test
    fun `a push sends only the named unsent items of the captured profile`() = runTest {
        preferences.markAsWatched(item("active-only"), profileId = 1)
        preferences.markAsWatched(item("older-unsent"), profileId = 2)
        preferences.markAsWatched(item("captured"), profileId = 2)
        activeProfileId.value = 1

        service.pushUnsentToRemote(setOf(watchedItemKey("captured", null, null)), profileId = 2).getOrThrow()

        val (function, params) = rpcCalls.single()
        assertEquals("sync_push_watched_items", function)
        assertEquals(2, params.getValue("p_profile_id").jsonPrimitive.int)
        assertEquals(setOf("captured"), pushedIds(params))
        assertEquals(listOf("older-unsent"), preferences.unsentItems(profileId = 2).map { it.contentId })
        assertEquals(listOf("active-only"), preferences.unsentItems(profileId = 1).map { it.contentId })
    }

    @Test
    fun `a failed or cancelled push keeps its items for the next pull`() = runTest {
        preferences.markAsWatched(item("a"), profileId = 2)
        val keys = setOf(watchedItemKey("a", null, null))
        rpcFails = true
        assertTrue(service.pushUnsentToRemote(keys, profileId = 2).isFailure)
        rpcFails = false
        rpcCancels = true
        try {
            service.pushUnsentToRemote(keys, profileId = 2)
            fail("cancellation must propagate")
        } catch (_: CancellationException) {
        }
        rpcCancels = false
        assertEquals(1, preferences.unsentItems(profileId = 2).size)

        rpcBody = "[]"
        service.syncSnapshotFromRemote(profileId = 2).getOrThrow()

        val (function, params) = rpcCalls.last()
        assertEquals("sync_push_watched_items", function)
        assertEquals(setOf("a"), pushedIds(params))
        assertTrue(preferences.unsentItems(profileId = 2).isEmpty())
    }

    @Test
    fun `an unmarked item is not sent`() = runTest {
        preferences.markAsWatched(item("a"), profileId = 2)
        preferences.unmarkAsWatched("a", recordDeletes = false, profileId = 2)

        service.pushUnsentToRemote(setOf(watchedItemKey("a", null, null)), profileId = 2).getOrThrow()

        assertTrue(rpcCalls.isEmpty())
    }

    @Test
    fun `a whole-title unmark deletes every episode and the title, and leaves out what was marked again`() = runTest {
        preferences.markAsWatchedBatch(listOf(episode("a", 1), episode("a", 2), episode("b", 1)), profileId = 2)
        val keys = preferences.unmarkAsWatched("a", recordDeletes = true, profileId = 2)
        preferences.markAsWatched(episode("a", 1), profileId = 2)

        service.sendDeletesToRemote(keys, profileId = 2).getOrThrow()

        assertEquals(listOf(setOf(Triple("a", 1, 2), Triple("a", null, null))), deletes())
        assertTrue(preferences.pendingDeletes(profileId = 2).isEmpty())
    }

    @Test
    fun `an unmark the server did not get is not undone by a pull and is sent after it`() = runTest {
        preferences.markAsWatched(episode("a", 1), profileId = 2)
        val keys = preferences.unmarkAsWatched("a", season = 1, episode = 1, recordDeletes = true, profileId = 2)
        rpcFails = true
        assertTrue(service.sendDeletesToRemote(keys, profileId = 2).isFailure)
        assertEquals(setOf(FailedPush(SyncDomain.WATCHED_ITEMS, 2)), pushHealth.state.value.failed)
        rpcFails = false
        rpcBodies["sync_get_watched_items_delta_cursor"] = "9"
        rpcBodies["sync_pull_watched_items"] = "[${remote("a", 1, 100L)},${remote("b", 1, 100L)}]"

        service.syncSnapshotFromRemote(profileId = 2).getOrThrow()

        assertEquals(listOf("b"), preferences.getAllItems(profileId = 2).map { it.contentId })
        assertEquals(listOf(setOf(Triple("a", 1, 1))), deletes())
        assertEquals("sync_delete_watched_items", rpcCalls.last().first)
        assertTrue(preferences.pendingDeletes(profileId = 2).isEmpty())
        assertTrue(pushHealth.state.value.failed.isEmpty())
    }

    @Test
    fun `a title unmark also takes an episode this TV had not pulled, and an empty snapshot does not end that`() = runTest {
        preferences.markAsWatchedBatch(listOf(episode("a", 1), episode("b", 1)), profileId = 2)
        preferences.unmarkAsWatched("a", recordDeletes = true, profileId = 2)
        rpcBodies["sync_pull_watched_items"] = "[]"
        service.syncSnapshotFromRemote(profileId = 2).getOrThrow()
        assertTrue(deletes().isEmpty())
        rpcCalls.clear()
        rpcBodies["sync_pull_watched_items"] = "[${remote("a", 2, 100L)},${remote("b", 1, 100L)}]"

        service.syncSnapshotFromRemote(profileId = 2).getOrThrow()

        assertEquals(listOf("b"), preferences.getAllItems(profileId = 2).map { it.contentId })
        assertEquals(listOf(setOf(Triple("a", 1, 1), Triple("a", null, null), Triple("a", 1, 2))), deletes())
        assertTrue(preferences.titleRemovals(profileId = 2).isEmpty())
    }

    @Test
    fun `a failed delete stays queued, the unsent items still go, and the failure is reported`() = runTest {
        preferences.markAsWatchedBatch(listOf(episode("a", 1), episode("b", 1)), profileId = 2)
        preferences.unmarkAsWatched("a", recordDeletes = true, profileId = 2)
        rpcBodies["sync_pull_watched_items"] = "[${remote("c", 1, 100L)}]"
        failingFunction = "sync_delete_watched_items"

        assertTrue(service.syncSnapshotFromRemote(profileId = 2).isSuccess)

        assertEquals(setOf("b"), pushedIds(rpcCalls.single { it.first == "sync_push_watched_items" }.second))
        assertEquals(2, preferences.pendingDeletes(profileId = 2).size)
        assertEquals(setOf(FailedPush(SyncDomain.WATCHED_ITEMS, 2)), pushHealth.state.value.failed)
    }

    @Test
    fun `an ignored empty snapshot keeps the delta cursor`() = runTest {
        preferences.markAsWatched(item("a"), profileId = 2)
        preferences.setDeltaState(cursor = 5L, initialized = true, profileId = 2)
        rpcBodies["sync_get_watched_items_delta_cursor"] = "9"
        rpcBody = "[]"

        service.syncSnapshotFromRemote(profileId = 2).getOrThrow()

        assertEquals(5L, preferences.getDeltaCursor(profileId = 2))
        assertEquals(1, preferences.getAllItems(profileId = 2).size)
    }

    @Test
    fun `pushes never carry the locally hydrated art`() = runTest {
        preferences.markAsWatched(item("art").copy(poster = "p", backdrop = "b"), profileId = 2)

        service.pushUnsentToRemote(setOf(watchedItemKey("art", null, null)), profileId = 2).getOrThrow()

        val pushed = rpcCalls.single().second.getValue("p_items").jsonArray.single().jsonObject
        assertEquals(setOf("content_id", "content_type", "title", "season", "episode", "watched_at"), pushed.keys)
    }

    @Test
    fun `a failed pull requests no artwork hydration`() = runTest {
        rpcFails = true

        assertTrue(service.syncDeltaFromRemote(profileId = 2).isFailure)
        assertTrue(service.syncSnapshotFromRemote(profileId = 2).isFailure)

        verify(exactly = 0) { hydrator.request(any()) }
        assertFalse(preferences.isDeltaInitialized(profileId = 2))
    }

    @Test
    fun `a successful snapshot or delta pull requests hydration for its profile`() = runTest {
        // "[]": an empty remote page; the cursor rpc cannot decode it, so both take the snapshot path.
        rpcBody = "[]"

        assertTrue(service.syncSnapshotFromRemote(profileId = 2).isSuccess)
        assertTrue(service.syncDeltaFromRemote(profileId = 3).isSuccess)

        verify(exactly = 1) { hydrator.request(2) }
        verify(exactly = 1) { hydrator.request(3) }
    }

    @Test
    fun `a delta page applies the last event of each item, in event order`() = runTest {
        preferences.setDeltaState(cursor = 5L, initialized = true, profileId = 2)
        preferences.markAsWatched(item("remarked"), profileId = 2)
        preferences.markSent(preferences.unsentItems(profileId = 2), profileId = 2)
        preferences.markAsWatched(item("uploaded"), profileId = 2)
        preferences.markAsWatched(item("not-uploaded", watchedAt = 400L), profileId = 2)
        // Listed out of order: the event id decides, not the position in the page.
        rpcBody = listOf(
            event(11, "delete", "undone"),
            event(10, "upsert", "undone"),
            event(12, "delete", "remarked"),
            event(13, "upsert", "remarked", watchedAt = 300L),
            event(14, "upsert", "show", season = 1, episode = 1),
            event(15, "delete", "show", season = 1, episode = 2),
            event(16, "upsert", "uploaded"),
            event(17, "delete", "uploaded")
        ).joinToString(prefix = "[", postfix = "]")

        val result = service.syncDeltaFromRemote(profileId = 2).getOrThrow()

        val stored = preferences.getAllItems(profileId = 2).associate { Triple(it.contentId, it.season, it.episode) to it.watchedAt }
        assertEquals(
            mapOf(Triple("remarked", null, null) to 300L, Triple("show", 1, 1) to 100L, Triple("not-uploaded", null, null) to 400L),
            stored
        )
        // Sent after the page was applied; the uploaded item its page then deleted is not.
        assertEquals(setOf("not-uploaded"), pushedIds(rpcCalls.single { it.first == "sync_push_watched_items" }.second))
        assertFalse(result.usedSnapshot)
        assertEquals(2, result.upsertedItems)
        assertEquals(3, result.deletedItems)
        assertEquals(17L, preferences.getDeltaCursor(profileId = 2))
    }

    private fun deletes(): List<Set<Triple<String, Int?, Int?>>> =
        rpcCalls.filter { it.first == "sync_delete_watched_items" }.map { (_, params) ->
            params.getValue("p_keys").jsonArray.map { key ->
                val fields = key.jsonObject
                Triple(fields.getValue("content_id").jsonPrimitive.content, fields["season"]?.jsonPrimitive?.int, fields["episode"]?.jsonPrimitive?.int)
            }.toSet()
        }

    private fun remote(contentId: String, episode: Int, watchedAt: Long) =
        """{"user_id":"u","content_id":"$contentId","content_type":"series","title":"$contentId","season":1,"episode":$episode,"watched_at":$watchedAt}"""

    private fun episode(contentId: String, episode: Int) = item(contentId).copy(contentType = "series", season = 1, episode = episode)

    private fun pushedIds(params: JsonObject): Set<String> = params.getValue("p_items").jsonArray
        .map { it.jsonObject.getValue("content_id").jsonPrimitive.content }
        .toSet()

    private fun event(
        id: Long,
        operation: String,
        contentId: String,
        season: Int? = null,
        episode: Int? = null,
        watchedAt: Long = 100L
    ) = """{"event_id":$id,"operation":"$operation","content_id":"$contentId","content_type":"movie","title":"$contentId","season":$season,"episode":$episode,"watched_at":$watchedAt}"""

    private fun item(contentId: String, watchedAt: Long = 100L) = WatchedItem(
        contentId = contentId,
        contentType = "movie",
        title = contentId,
        season = null,
        episode = null,
        watchedAt = watchedAt
    )

    private companion object {
        val LOCAL_KEY = watchedItemKey("local", null, null)
    }
}
