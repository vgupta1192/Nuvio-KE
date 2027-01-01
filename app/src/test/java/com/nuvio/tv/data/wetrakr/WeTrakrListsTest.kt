package com.nuvio.tv.data.wetrakr

import com.nuvio.tv.core.tracking.TrackingAccount
import com.nuvio.tv.core.tracking.TrackingProviderId
import com.nuvio.tv.data.simkl.FakeClock
import com.nuvio.tv.data.simkl.accountStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Spec 166 W3d: the detail Lists panel's WeTrakr side (mockup F4/F5). */
class WeTrakrListsTest {
    @get:Rule val folder = TemporaryFolder()

    private val engine = FakeWeTrakrEngine()
    private val clock = FakeClock()
    private val client = weTrakrClient(engine, clock)
    private val accounts = accountStore()
    private val quota = WeTrakrQuota { clock.now }
    private val session = WeTrakrSession(client, WeTrakrTokens(client, accounts, quota) { clock.now }, quota)
    private val store by lazy { WeTrakrSyncStore(folder.root, Dispatchers.Unconfined) }
    private val lists by lazy { WeTrakrLists(session, store) }

    private suspend fun signedIn() {
        accounts.save(1, TrackingProviderId.WETRAKR, TrackingAccount("at", "rt", clock.now + 7 * DAY_MS, "arshad"))
    }

    private val picker = """[
        {"id":7,"name":"Sunday night films","kind":"static","items_count":41,"included":true,
         "owner":{"plan":"free"},"permissions":{"is_owner":true}},
        {"id":8,"name":"Blender shorts","kind":"static","total_items":12,"included":false,"permissions":{"is_owner":true}},
        {"id":9,"name":"Shared with me","kind":"static","items_count":3,"included":true,"permissions":{"is_owner":false,"is_collaborator":true}},
        {"id":10,"name":"Auto","kind":"dynamic","items_count":80,"included":false},
        {"id":11,"name":"Over quota","kind":"static","items_count":5,"locked":true,"included":false},
        {"id":12,"name":"VIP list","items_count":900,"included":false,"owner":{"plan":"vip"}},
        {"name":"no id"}
    ]"""

    @Test
    fun `a title the snapshot knows is read by its WeTrakr id in one call, own unlocked static lists only`() = runTest {
        signedIn()
        store.saveIf(
            1, store.generation(1),
            WeTrakrSnapshot(lists = mapOf(WeTrakrStatus.PLANNING to listOf(WeTrakrListEntry(WeTrakrMediaType.MOVIE, WeTrakrIds(126, "tt0133093")))))
        )
        engine.reply(200, picker)

        val read = lists.read(1, "tt0133093", "movie")

        assertEquals(listOf("/sync/lists/item/movie/126"), engine.calls.map { it.path })
        assertEquals(126L, read.wetrakrId)
        assertTrue(read.movie)
        assertEquals(
            listOf(
                WeTrakrOwnList(7, "Sunday night films", 41, 250),
                WeTrakrOwnList(8, "Blender shorts", 12, 250),
                WeTrakrOwnList(12, "VIP list", 900, null)
            ),
            read.lists
        )
        assertEquals(setOf(7L), read.membership)
    }

    @Test
    fun `an unknown title is looked up first, as a show`() = runTest {
        signedIn()
        engine.reply(200, """{"id":900,"title":"Silo"}""")
        engine.reply(200, "[]")

        val read = lists.read(1, "tmdb:125988", "series")

        assertEquals(listOf("/media/external/tmdb/125988", "/sync/lists/item/show/900"), engine.calls.map { it.path })
        assertEquals("show", engine.calls.first().query("type"))
        assertEquals(900L, read.wetrakrId)
        assertTrue(read.lists.isEmpty())
    }

    @Test
    fun `a title WeTrakr does not know is unmatchable and nothing more is asked`() = runTest {
        signedIn()
        engine.reply(404, """{"error":"NOT_FOUND"}""")

        try {
            lists.read(1, "tt0000001", "movie")
            fail("expected unmatchable")
        } catch (_: WeTrakrUnmatchableException) {
        }
        assertEquals(1, engine.calls.size)
    }

    @Test
    fun `a write adds or removes the title by its WeTrakr id under its type`() = runTest {
        signedIn()
        engine.reply(200, """{"added":{"movies":1,"total":1}}""")
        engine.reply(200, """{"removed":{"shows":1}}""")

        lists.setOnList(1, 7, 126, movie = true, on = true)
        lists.setOnList(1, 8, 900, movie = false, on = false)

        assertEquals(listOf("/sync/lists/7/items", "/sync/lists/8/items/remove"), engine.calls.map { it.path })
        assertEquals(Json.parseToJsonElement("""{"movies":[{"id":126}]}"""), Json.parseToJsonElement(engine.calls[0].body!!))
        assertEquals(Json.parseToJsonElement("""{"shows":[{"id":900}]}"""), Json.parseToJsonElement(engine.calls[1].body!!))
    }

    @Test
    fun `a full list refuses with 420 and pauses nothing`() = runTest {
        signedIn()
        engine.reply(420, """{"success":false,"error":{"code":"PLAN_LIMIT_REACHED","message":"full"}}""")

        val failure = try {
            lists.setOnList(1, 7, 126, movie = true, on = true)
            null
        } catch (error: WeTrakrApiException) {
            error
        }

        assertEquals(420, failure?.status)
        assertNull(quota.user(1).pausedUntilEpochMs)
        assertNull(quota.app.value.pausedUntilEpochMs)
    }

    @Test
    fun `a write WeTrakr could not match fails`() = runTest {
        signedIn()
        engine.reply(200, """{"added":{"total":0},"notFound":{"movies":[{"id":126}]}}""")

        try {
            lists.setOnList(1, 7, 126, movie = true, on = true)
            fail("expected unmatchable")
        } catch (_: WeTrakrUnmatchableException) {
        }
    }

    @Test
    fun `a VIP-only refusal is 426 and pauses nothing`() = runTest {
        signedIn()
        engine.reply(426, """{"error":"VIP_REQUIRED"}""")

        val failure = try {
            lists.setOnList(1, 7, 126, movie = true, on = true)
            null
        } catch (error: WeTrakrApiException) {
            error
        }

        assertEquals(426, failure?.status)
        assertNull(quota.user(1).pausedUntilEpochMs)
    }

    @Test
    fun `a write reply that is no object is not a confirmation`() = runTest {
        signedIn()
        engine.reply(200, "[]")
        engine.reply(200, "not json")

        repeat(2) {
            try {
                lists.setOnList(1, 7, 126, movie = true, on = true)
                fail("expected a failure")
            } catch (error: WeTrakrException) {
                assertTrue(error !is WeTrakrUnmatchableException)
            }
        }
    }

    @Test
    fun `the picker reads ids and counts sent as strings, a missing owner as the free plan`() {
        val rows = weTrakrPickerLists("""[{"id":"7","name":" Mine ","items_count":"3","included":true}]""")

        assertEquals(listOf(WeTrakrPickerList(WeTrakrOwnList(7, "Mine", 3, 250), included = true)), rows)
    }

    @Test
    fun `a picker reply that is no array fails`() {
        try {
            weTrakrPickerLists("""{"lists":[]}""")
            fail("expected a failure")
        } catch (_: WeTrakrException) {
        }
    }

    private companion object {
        const val DAY_MS = 24L * 60 * 60_000L
    }
}
