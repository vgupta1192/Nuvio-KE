package com.nuvio.tv.core.sync

import com.nuvio.tv.core.auth.AuthManager
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.data.local.ProfileDataStoreFactory
import com.nuvio.tv.data.local.TestPreferencesDataStore
import com.nuvio.tv.data.local.WatchProgressPreferences
import com.nuvio.tv.domain.model.WatchProgress
import io.github.jan.supabase.postgrest.Postgrest
import io.github.jan.supabase.postgrest.result.PostgrestResult
import io.github.jan.supabase.serializer.KotlinXSerializer
import io.ktor.http.Headers
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Spec 201 D7/D8: only entries the server has not got are sent, the named ones right after a change and all of them
 * after a pull; one mutex keeps a push from landing between a snapshot's fetch and its merge.
 */
class WatchProgressSyncServiceTest {
    private val activeProfileId = MutableStateFlow(1)
    private val stores = mutableMapOf<Pair<Int, String>, TestPreferencesDataStore>()
    @Volatile private var liveSession = true
    private val postgrest = mockk<Postgrest>()
    private val rpcCalls = mutableListOf<Pair<String, JsonObject>>()
    private val rpcBodies = mutableMapOf<String, String>()
    private var onRpc: suspend (String) -> Unit = {}

    private val pushHealth = SyncPushHealth()
    private val newPreferences: () -> WatchProgressPreferences
    private val newService: (WatchProgressPreferences) -> WatchProgressSyncService
    private val preferences: WatchProgressPreferences
    private val service: WatchProgressSyncService

    init {
        val factory = mockk<ProfileDataStoreFactory>()
        every { factory.get(any(), any()) } answers {
            synchronized(stores) {
                stores.getOrPut(firstArg<Int>() to secondArg<String>()) { TestPreferencesDataStore() }
            }
        }
        val profileManager = mockk<ProfileManager>()
        every { profileManager.activeProfileId } returns activeProfileId

        every { postgrest.serializer } returns KotlinXSerializer()
        coEvery { postgrest.rpc(any<String>(), any<JsonObject>(), any()) } coAnswers {
            val function = firstArg<String>()
            val params = secondArg<JsonObject>()
            onRpc(function)
            synchronized(rpcCalls) { rpcCalls += function to params }
            PostgrestResult(rpcBodies[function] ?: "", Headers.Empty, postgrest)
        }
        val identity = mockk<SyncClientIdentity>()
        every { identity.currentClientId() } returns "nuvio-tv-test-client-id"
        newService = { store -> WatchProgressSyncService(
            authManager = mockk<AuthManager>(relaxed = true).also {
                every { it.hasLiveSession() } answers { liveSession }
            },
            postgrest = postgrest,
            watchProgressPreferences = store,
            profileManager = profileManager,
            syncClientIdentity = identity,
            pushHealth = pushHealth
        ) }
        newPreferences = { WatchProgressPreferences(factory, profileManager) }
        preferences = newPreferences()
        service = newService(preferences)
    }

    @Test
    fun `without a live session push and pulls send nothing and leave local progress alone`() = runTest {
        val entry = progress("tt1", lastWatched = 500L)
        preferences.saveProgress(entry, profileId = 1)
        liveSession = false

        assertTrue(service.pushUnsentToRemote(setOf("tt1"), profileId = 1).isFailure)
        assertTrue(service.syncSnapshotFromRemote(profileId = 1).isFailure)
        assertTrue(service.syncDeltaFromRemote(profileId = 1).isFailure)

        coVerify(exactly = 0) { postgrest.rpc(any<String>(), any<JsonObject>(), any()) }
        assertEquals(setOf("tt1"), preferences.unsentEntries(profileId = 1).keys)
        assertEquals(listOf("tt1"), preferences.getAllRawEntries(profileId = 1).values.map { it.contentId })
    }

    @Test
    fun `a push sends only the named entry, once, for its own profile`() = runTest {
        preferences.saveProgress(progress("older", lastWatched = 100L), profileId = 2)
        preferences.saveProgress(progress("tt1", lastWatched = 500L), profileId = 2)

        service.pushUnsentToRemote(setOf("tt1"), profileId = 2).getOrThrow()
        service.pushUnsentToRemote(setOf("tt1"), profileId = 2).getOrThrow()

        assertEquals(listOf(setOf("tt1")), pushes())
        assertEquals(setOf("older"), preferences.unsentEntries(profileId = 2).keys)
    }

    @Test
    fun `a failed push is sent again after the next pull, a pulled entry never is`() = runTest {
        preferences.saveProgress(progress("tt1", lastWatched = 500L), profileId = 2)
        onRpc = { throw IllegalStateException("offline") }
        assertTrue(service.pushUnsentToRemote(setOf("tt1"), profileId = 2).isFailure)
        onRpc = {}
        rpcBodies["sync_get_watch_progress_delta_cursor"] = "7"
        rpcBodies["sync_pull_watch_progress"] = "[${remote("tt2", 400L)}]"

        service.syncSnapshotFromRemote(profileId = 2).getOrThrow()

        assertEquals(listOf(setOf("tt1")), pushes())
        assertEquals(setOf("tt1", "tt2"), preferences.getAllRawEntries(profileId = 2).keys)
        assertEquals(7L, preferences.getDeltaCursor(profileId = 2))

        // The phone removes both: nothing here is unsent any more, so the next snapshot applies it.
        rpcBodies["sync_pull_watch_progress"] = "[${remote("tt3", 600L)}]"
        service.syncSnapshotFromRemote(profileId = 2).getOrThrow()
        assertEquals(setOf("tt3"), preferences.getAllRawEntries(profileId = 2).keys)
        assertEquals(1, pushes().size)
    }

    @Test
    fun `a delete event does not take a later play whose push failed`() = runTest {
        preferences.setDeltaState(cursor = 5L, initialized = true, profileId = 2)
        preferences.saveProgress(progress("tt1", lastWatched = 500L), profileId = 2)
        rpcBodies["sync_pull_watch_progress_delta"] = "[${event(6, "delete", "tt1", 100L)}]"

        service.syncDeltaFromRemote(profileId = 2).getOrThrow()

        assertEquals(500L, preferences.getAllRawEntries(profileId = 2).getValue("tt1").lastWatched)
        assertEquals(listOf(setOf("tt1")), pushes())
    }

    @Test
    fun `an entry saved and pushed during a snapshot fetch survives the merge`() = runTest {
        rpcBodies["sync_get_watch_progress_delta_cursor"] = "7"
        rpcBodies["sync_pull_watch_progress"] = "[${remote("tt2", 400L)}]"
        val push = CompletableDeferred<Unit>()
        onRpc = { function ->
            if (function == "sync_pull_watch_progress") {
                preferences.saveProgress(progress("tt1", lastWatched = 500L), profileId = 2)
                launch(start = CoroutineStart.UNDISPATCHED) {
                    service.pushUnsentToRemote(setOf("tt1"), profileId = 2)
                    push.complete(Unit)
                }
                Thread.sleep(50)
            }
        }

        service.syncSnapshotFromRemote(profileId = 2).getOrThrow()
        push.await()

        assertEquals(setOf("tt1", "tt2"), preferences.getAllRawEntries(profileId = 2).keys)
        assertEquals(listOf(setOf("tt1")), pushes())
    }

    @Test
    fun `a removal is sent at once, without what was played again since`() = runTest {
        listOf("again", "gone").forEach { preferences.saveProgress(progress(it, lastWatched = 100L), profileId = 2) }
        val keys = listOf("again", "gone").flatMap { preferences.removeProgress(it, recordDeletes = true, profileId = 2) }.toSet()
        preferences.saveProgress(progress("again", lastWatched = 100L), profileId = 2)

        service.sendDeletesToRemote(keys, profileId = 2).getOrThrow()
        service.sendDeletesToRemote(keys, profileId = 2).getOrThrow()

        assertEquals(listOf(setOf("gone")), deletes())
        assertEquals(setOf("again"), preferences.unsentEntries(profileId = 2).keys)
    }

    @Test
    fun `a removal made offline survives a restart, is not undone by the pull and is sent after it`() = runTest {
        preferences.saveProgress(progress("tt1", lastWatched = 100L), profileId = 2)
        val keys = preferences.removeProgress("tt1", recordDeletes = true, profileId = 2)
        onRpc = { throw IllegalStateException("offline") }
        assertTrue(service.sendDeletesToRemote(keys, profileId = 2).isFailure)
        assertEquals(setOf(FailedPush(SyncDomain.WATCH_PROGRESS, 2)), pushHealth.state.value.failed)
        onRpc = {}
        rpcBodies["sync_get_watch_progress_delta_cursor"] = "7"
        rpcBodies["sync_pull_watch_progress"] = "[${remote("tt1", 100L)},${remote("tt2", 400L)}]"
        val restarted = newPreferences()

        newService(restarted).syncSnapshotFromRemote(profileId = 2).getOrThrow()

        assertTrue(pushHealth.state.value.failed.isEmpty())
        assertEquals(setOf("tt2"), restarted.getAllRawEntries(profileId = 2).keys)
        assertEquals(listOf("sync_get_watch_progress_delta_cursor", "sync_pull_watch_progress", "sync_delete_watch_progress"), rpcCalls.map { it.first })
        assertEquals(listOf(setOf("tt1")), deletes())
        assertTrue(preferences.pendingDeletes(profileId = 2).isEmpty())
        assertTrue(preferences.titleRemovals(profileId = 2).isEmpty())
    }

    @Test
    fun `a play on another device after the removal is kept and nothing is deleted`() = runTest {
        preferences.setDeltaState(cursor = 5L, initialized = true, profileId = 2)
        preferences.saveProgress(progress("tt1", lastWatched = 100L), profileId = 2)
        preferences.removeProgress("tt1", recordDeletes = true, profileId = 2)
        val later = System.currentTimeMillis() + 60_000L
        rpcBodies["sync_pull_watch_progress_delta"] = "[${event(6, "upsert", "tt1", later)}]"

        service.syncDeltaFromRemote(profileId = 2).getOrThrow()

        assertEquals(later, preferences.getAllRawEntries(profileId = 2).getValue("tt1").lastWatched)
        assertTrue(deletes().isEmpty())
        assertTrue(pushes().isEmpty())
    }

    @Test
    fun `a failed pull sends no delete`() = runTest {
        preferences.saveProgress(progress("tt1", lastWatched = 100L), profileId = 2)
        preferences.removeProgress("tt1", recordDeletes = true, profileId = 2)
        onRpc = { if (it == "sync_pull_watch_progress") throw IllegalStateException("offline") }

        assertTrue(service.syncSnapshotFromRemote(profileId = 2).isFailure)

        assertTrue(deletes().isEmpty())
        assertEquals(setOf("tt1"), preferences.pendingDeletes(profileId = 2).keys)
        assertEquals(1, preferences.titleRemovals(profileId = 2).size)
    }

    @Test
    fun `a reply of a round hundred rows does not remove what is older than it, any other reply does`() = runTest {
        val old = listOf("old" to 5L, "same" to 1_000L, "removed-elsewhere" to 1_050L).map { (id, at) -> progress(id, at) }
        preferences.saveProgressBatch(old, profileId = 2)
        preferences.markSent(preferences.unsentEntries(profileId = 2), profileId = 2)
        // An episode gets a mirror row on top, so the raw count (100, then 99) differs from the merged one.
        val rows = (0 until 99).map { remote("r$it", 1_000L + it) } + EPISODE_ROW
        val served = (0 until 99).map { "r$it" }.toSet() + setOf("show", "show_s1e1")

        rpcBodies["sync_pull_watch_progress"] = rows.joinToString(prefix = "[", postfix = "]")
        service.syncSnapshotFromRemote(profileId = 2).getOrThrow()
        assertEquals(served + setOf("old", "same"), preferences.getAllRawEntries(profileId = 2).keys)

        rpcBodies["sync_pull_watch_progress"] = rows.drop(1).joinToString(prefix = "[", postfix = "]")
        service.syncSnapshotFromRemote(profileId = 2).getOrThrow()
        assertEquals(served - "r0", preferences.getAllRawEntries(profileId = 2).keys)
        assertTrue(pushes().isEmpty())
    }

    @Test
    fun `a cut-off reply keeps the delta cursor and the queued deletes for the next delta`() = runTest {
        preferences.setDeltaState(cursor = 5L, initialized = true, profileId = 2)
        preferences.saveProgressBatch(listOf(progress("mine", 5L), progress("theirs", 6L)), profileId = 2)
        preferences.markSent(preferences.unsentEntries(profileId = 2), profileId = 2)
        preferences.removeProgress("mine", recordDeletes = true, profileId = 2)
        rpcBodies["sync_get_watch_progress_delta_cursor"] = "9"
        rpcBodies["sync_pull_watch_progress"] = (0 until 100).joinToString(prefix = "[", postfix = "]") { remote("r$it", 1_000L + it) }
        service.syncSnapshotFromRemote(profileId = 2).getOrThrow()

        assertEquals(5L, preferences.getDeltaCursor(profileId = 2))
        assertTrue(deletes().isEmpty())
        assertEquals(1, preferences.titleRemovals(profileId = 2).size)
        assertTrue("theirs" in preferences.getAllRawEntries(profileId = 2))

        rpcBodies["sync_pull_watch_progress_delta"] = "[${event(6, "delete", "theirs", 6L)}]"
        service.syncDeltaFromRemote(profileId = 2).getOrThrow()

        assertFalse("theirs" in preferences.getAllRawEntries(profileId = 2))
        assertEquals(listOf(setOf("mine")), deletes())
        assertTrue(preferences.titleRemovals(profileId = 2).isEmpty())
    }

    @Test
    fun `an empty snapshot sends no queued delete, it cannot show a later play`() = runTest {
        preferences.saveProgress(progress("tt1", lastWatched = 100L), profileId = 2)
        preferences.removeProgress("tt1", recordDeletes = true, profileId = 2)
        rpcBodies["sync_pull_watch_progress"] = "[]"

        service.syncSnapshotFromRemote(profileId = 2).getOrThrow()

        assertTrue(deletes().isEmpty())
        assertEquals(setOf("tt1"), preferences.pendingDeletes(profileId = 2).keys)
    }

    @Test
    fun `a title removed while a snapshot is fetched stays removed, its title-wide entry waits for the next pull`() = runTest {
        preferences.saveProgress(progress("tt1", lastWatched = 100L), profileId = 2)
        rpcBodies["sync_get_watch_progress_delta_cursor"] = "7"
        rpcBodies["sync_pull_watch_progress"] = "[${remote("tt1", 100L)},${remote("tt2", 400L)}]"
        onRpc = { if (it == "sync_pull_watch_progress") preferences.removeProgress("tt1", recordDeletes = true, profileId = 2) }

        service.syncSnapshotFromRemote(profileId = 2).getOrThrow()

        assertEquals(setOf("tt2"), preferences.getAllRawEntries(profileId = 2).keys)
        assertEquals(listOf(setOf("tt1")), deletes())
        assertEquals(1, preferences.titleRemovals(profileId = 2).size)
    }

    @Test
    fun `a page that shows the upload arrived lets its delete win`() = runTest {
        preferences.setDeltaState(cursor = 5L, initialized = true, profileId = 2)
        preferences.saveProgress(progress("tt1", lastWatched = 500L), profileId = 2)
        rpcBodies["sync_pull_watch_progress_delta"] = "[${event(6, "upsert", "tt1", 500L)},${event(7, "delete", "tt1", 500L)}]"

        service.syncDeltaFromRemote(profileId = 2).getOrThrow()

        assertTrue(preferences.getAllRawEntries(profileId = 2).isEmpty())
        assertTrue(pushes().isEmpty())
    }

    @Test
    fun `an ignored empty snapshot keeps the delta cursor, with or without a new one`() = runTest {
        preferences.setDeltaState(cursor = 5L, initialized = true, profileId = 2)
        preferences.saveProgress(progress("tt1", lastWatched = 500L), profileId = 2)
        rpcBodies["sync_pull_watch_progress"] = "[]"
        service.syncSnapshotFromRemote(profileId = 2).getOrThrow() // the cursor call answers nothing readable
        rpcBodies["sync_get_watch_progress_delta_cursor"] = "9"
        service.syncSnapshotFromRemote(profileId = 2).getOrThrow()

        assertEquals(5L, preferences.getDeltaCursor(profileId = 2))
        assertTrue(preferences.isDeltaInitialized(profileId = 2))
    }

    private companion object {
        const val EPISODE_ROW = """{"user_id":"u","progress_key":"show_s1e1","content_id":"show","content_type":"series","video_id":"show:1:1",""" +
            """"season":1,"episode":1,"position":10000,"duration":100000,"last_watched":2000}"""
    }

    private fun pushes(): List<Set<String>> = rpcCalls.filter { it.first == "sync_push_watch_progress" }.map { (_, params) ->
        params.getValue("p_entries").jsonArray.map { it.jsonObject.getValue("progress_key").jsonPrimitive.content }.toSet()
    }

    private fun deletes(): List<Set<String>> = rpcCalls.filter { it.first == "sync_delete_watch_progress" }.map { (_, params) ->
        params.getValue("p_keys").jsonArray.map { it.jsonPrimitive.content }.toSet()
    }

    private fun remote(id: String, lastWatched: Long) = """{"user_id":"u",${fields(id, lastWatched)}}"""

    private fun fields(id: String, lastWatched: Long) =
        """"progress_key":"$id","content_id":"$id","content_type":"movie","video_id":"$id","position":10000,"duration":100000,"last_watched":$lastWatched"""

    private fun event(eventId: Long, operation: String, id: String, lastWatched: Long) =
        """{"event_id":$eventId,"operation":"$operation",${fields(id, lastWatched)}}"""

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
        position = 10_000L,
        duration = 100_000L,
        lastWatched = lastWatched
    )
}
