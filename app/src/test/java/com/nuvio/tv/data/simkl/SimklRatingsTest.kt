package com.nuvio.tv.data.simkl

import com.nuvio.tv.core.tracking.TrackingAccount
import com.nuvio.tv.core.tracking.TrackingAccountStore
import com.nuvio.tv.core.tracking.TrackingExternalIds
import com.nuvio.tv.core.tracking.TrackingProviderId
import com.nuvio.tv.core.tracking.TrackingRefreshIntent
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SimklRatingsTest {

    private val bunny = entry(63926, SimklMediaType.MOVIES, SimklListStatus.COMPLETED, "imdb" to "tt1254207", "tmdb" to "10378")

    @Test
    fun `the one watched entry of the title is found by any id it shares, of the same kind`() {
        val snapshot = SimklSnapshot(entries = listOf(bunny))

        assertEquals(bunny, simklRatingEntry(snapshot, TrackingExternalIds(imdb = "tt1254207"), movie = true))
        assertEquals(bunny, simklRatingEntry(snapshot, TrackingExternalIds(tmdb = 10378), movie = true))
        // A show with the same TMDB number is another title.
        assertNull(simklRatingEntry(snapshot, TrackingExternalIds(tmdb = 10378), movie = false))
    }

    @Test
    fun `an unwatched title, two matching entries or no snapshot rate nothing`() {
        val planned = entry(1, SimklMediaType.MOVIES, SimklListStatus.PLAN_TO_WATCH, "imdb" to "tt1")
        val twin = entry(2, SimklMediaType.MOVIES, SimklListStatus.COMPLETED, "imdb" to "tt1254207")

        assertNull(simklRatingEntry(SimklSnapshot(entries = listOf(planned)), TrackingExternalIds(imdb = "tt1"), movie = true))
        assertNull(simklRatingEntry(SimklSnapshot(entries = listOf(bunny, twin)), TrackingExternalIds(imdb = "tt1254207"), movie = true))
        assertNull(simklRatingEntry(null, TrackingExternalIds(imdb = "tt1254207"), movie = true))
    }

    @Test
    fun `a show counts as watched with any watched episode, whatever its list`() {
        val watching = entry(3, SimklMediaType.ANIME, SimklListStatus.WATCHING, "kitsu" to "41").copy(watchedEpisodesCount = 2)
        val untouched = entry(4, SimklMediaType.SHOWS, SimklListStatus.WATCHING, "imdb" to "tt4")

        assertEquals(watching, simklRatingEntry(SimklSnapshot(entries = listOf(watching)), TrackingExternalIds(kitsu = 41), movie = false))
        assertNull(simklRatingEntry(SimklSnapshot(entries = listOf(untouched)), TrackingExternalIds(imdb = "tt4"), movie = false))
    }

    @Test
    fun `requests go by Simkl id, films under movies and everything else under shows`() {
        val rate = simklRatingRequest(63926, movie = true, SimklRatingChange.Set(7))
        val remove = simklRatingRequest(9, movie = false, SimklRatingChange.Remove)

        assertEquals("/sync/ratings", rate.path)
        assertEquals(Json.parseToJsonElement("""{"movies":[{"ids":{"simkl":63926},"rating":7}]}"""), Json.parseToJsonElement(rate.jsonBody!!))
        assertEquals("/sync/ratings/remove", remove.path)
        assertEquals(Json.parseToJsonElement("""{"shows":[{"ids":{"simkl":9}}]}""").jsonObject, Json.parseToJsonElement(remove.jsonBody!!).jsonObject)
    }

    private var account: TrackingAccount? = TrackingAccount(accessToken = "t")
    private var synced = true
    private var pulled = true
    private var stale = false
    private var reply = """{"added":{"movies":1,"shows":0},"not_found":{"movies":[],"shows":[]}}"""
    private val sent = ArrayList<SimklRequest>()
    private var stored = SimklSnapshot(entries = listOf(bunny))
    private fun ratings(): SimklRatings {
        val accounts = mockk<TrackingAccountStore> { coEvery { get(1, TrackingProviderId.SIMKL) } answers { account } }
        val sync = mockk<SimklSync> {
            coEvery { refresh(1, TrackingRefreshIntent.USER_INITIATED) } answers { synced }
            coEvery { pullNow(1) } answers { pulled }
            coEvery { editSnapshot(1, 0, any()) } answers { stored = thirdArg<(SimklSnapshot) -> SimklSnapshot>()(stored) }
        }
        val store = mockk<SimklSyncStore> {
            coEvery { get(1) } answers { stored }
            coEvery { generation(1) } returns 0
        }
        val writer = mockk<SimklHistoryWriter> {
            coEvery { sendCount() } returns 0
            coEvery { listWrite(1, 0, any()) } coAnswers {
                val decide = arg<suspend (Boolean) -> SimklRequest?>(2)
                decide(stale)?.let { request -> sent += request; SimklResponse(201, reply, emptyMap()) }
            }
        }
        return SimklRatings(accounts, sync, store, writer)
    }
    private val ids = TrackingExternalIds(imdb = "tt1254207")
    private suspend fun rate(change: SimklRatingChange? = SimklRatingChange.Set(7)) =
        ratings().update(1, ids, movie = true) { _, _ -> change }

    @Test
    fun `an update syncs, decides from the synced entry and sends by its Simkl id`() = runTest {
        var seen: Pair<Long, Int?>? = null
        val outcome = ratings().update(1, ids, movie = true) { id, before -> seen = id to before; SimklRatingChange.Set(7) }

        assertEquals(SimklRatingOutcome.Done(63926, null, SimklRatingChange.Set(7)), outcome)
        assertEquals(63926L to null, seen)
        assertEquals(listOf("/sync/ratings"), sent.map { it.path })
    }

    @Test
    fun `what was sent is kept in the stored snapshot, so the next choice decides from it`() = runTest {
        val update = ratings()
        update.update(1, ids, movie = true) { _, _ -> SimklRatingChange.Set(7) }
        var seen: Int? = null
        update.update(1, ids, movie = true) { _, before -> seen = before; SimklRatingChange.Remove }

        assertEquals(7, seen)
        assertEquals(null, stored.entries.single().userRating)
    }

    @Test
    fun `Simkl's rating reaches the decision, and a stale write re-pulls first`() = runTest {
        stored = SimklSnapshot(entries = listOf(bunny.copy(userRating = 8.0)))
        stale = true
        var seen: Int? = null

        ratings().update(1, ids, movie = true) { _, before -> seen = before; null }

        assertEquals(8, seen)
        assertTrue(sent.isEmpty())
    }

    @Test
    fun `signed out or revoked asks nothing`() = runTest {
        account = null
        assertEquals(SimklRatingOutcome.NotConnected, rate())
        account = TrackingAccount(accessToken = "t", revoked = true)
        assertEquals(SimklRatingOutcome.NotConnected, rate())
        assertTrue(sent.isEmpty())
    }

    @Test
    fun `a sync that does not settle, a failed re-pull or a not_found reply fails`() = runTest {
        synced = false
        assertEquals(SimklRatingOutcome.Failed, rate())
        synced = true
        stale = true
        pulled = false
        assertEquals(SimklRatingOutcome.Failed, rate())
        assertTrue(sent.isEmpty())
        stale = false
        reply = """{"added":{"movies":0},"not_found":{"movies":[{"ids":{"simkl":63926}}]}}"""
        assertEquals(SimklRatingOutcome.Failed, rate())
    }

    @Test
    fun `nothing decided sends nothing, and a title Simkl has not seen watched is NotWatched`() = runTest {
        assertEquals(SimklRatingOutcome.Done(63926, null, null), rate(change = null))
        assertTrue(sent.isEmpty())
        assertEquals(SimklRatingOutcome.NotWatched, ratings().update(1, TrackingExternalIds(imdb = "tt9"), movie = true) { _, _ -> null })
    }

    @Test
    fun `a Simkl error or a sign-out mid-way ends the update without throwing`() = runTest {
        val writer = mockk<SimklHistoryWriter> {
            coEvery { sendCount() } returns 0
            coEvery { listWrite(any(), any(), any()) } throws SimklQuotaExceededException(0)
        }
        val accounts = mockk<TrackingAccountStore> { coEvery { get(1, TrackingProviderId.SIMKL) } returns TrackingAccount(accessToken = "t") }
        val sync = mockk<SimklSync> { coEvery { refresh(1, any()) } returns true }
        val store = mockk<SimklSyncStore> { coEvery { generation(1) } returns 0 }
        val quota = SimklRatings(accounts, sync, store, writer)
        assertEquals(SimklRatingOutcome.Failed, quota.update(1, ids, true) { _, _ -> null })

        coEvery { writer.listWrite(any(), any(), any()) } throws SimklSignedOutException()
        assertEquals(SimklRatingOutcome.NotConnected, quota.update(1, ids, true) { _, _ -> null })
        coVerify(exactly = 2) { writer.listWrite(any(), any(), any()) }
    }

    private fun entry(simkl: Long, type: SimklMediaType, status: SimklListStatus, vararg ids: Pair<String, String>): SimklEntry {
        val media = SimklMedia("Big Buck Bunny", ids = (ids.toList() + ("simkl" to simkl.toString())).associate { (k, v) -> k to JsonPrimitive(v) })
        return if (type == SimklMediaType.MOVIES) SimklEntry(type = type, status = status, movie = media)
        else SimklEntry(type = type, status = status, show = media)
    }
}
