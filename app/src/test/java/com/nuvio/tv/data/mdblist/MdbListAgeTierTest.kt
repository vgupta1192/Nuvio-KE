package com.nuvio.tv.data.mdblist

import com.nuvio.tv.core.tracking.TrackingAccount
import com.nuvio.tv.core.tracking.TrackingAccountStore
import com.nuvio.tv.core.tracking.TrackingProviderId
import com.nuvio.tv.domain.model.ContentRatingCap
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.spyk
import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Spec 190: MDBList's age as the active profile's fallback tier (D3, D4); every failure is unknown. */
class MdbListAgeTierTest {
    @get:Rule val folder = TemporaryFolder()

    private val engine = FakeMdbListEngine().apply { watchlistDefault = null }
    private val clock = FakeClock()
    private val accounts = accountStore()
    private val session = MdbListSession(mdbListClient(engine, clock), accounts, MdbListQuota { clock.now })
    private var activeProfile = 1

    private suspend fun connected() =
        accounts.save(1, TrackingProviderId.MDBLIST, TrackingAccount(accessToken = "abc123def456ghi789", accountName = "arshadk"))

    @Test
    fun `an age maps by D3, a failure and a profile without a key are unknown`() = runTest {
        connected()
        val ratings = MdbListRatings(
            session, MdbListRatingsCache(File(folder.root, "ratings.json"), Dispatchers.Unconfined, backgroundScope) { clock.now }
        )
        val tier = MdbListAgeTiers(ratings, { activeProfile }, backgroundScope)
        engine.fail()
        assertNull(tier.of("tt0111161", "movie"))
        engine.reply(200, """{"age_rating":16,"ratings":[]}""")
        assertEquals(ContentRatingCap.MATURE, tier.of("tt0133093", "movie"))
        engine.reply(200, """{"age_rating":7,"ratings":[]}""")
        assertEquals(ContentRatingCap.TEENS, tier.of("tt0110357", "movie"))
        activeProfile = 2
        assertNull(tier.of("tt0133093", "movie"))
    }

    @Test
    fun `D5 known reads only the cache and fills it in the background for the next load`() = runTest {
        connected()
        val ratings = MdbListRatings(
            session, MdbListRatingsCache(File(folder.root, "ratings.json"), Dispatchers.Unconfined, backgroundScope) { clock.now }
        )
        val tier = MdbListAgeTiers(ratings, { activeProfile }, backgroundScope)
        engine.reply(200, """{"age_rating":12,"ratings":[]}""")
        assertNull(tier.known("tt0133093", "movie"))
        assertNull("queued once while waiting", tier.known("tt0133093", "movie"))
        runCurrent()
        assertEquals(1, engine.calls.size)
        assertEquals(ContentRatingCap.TEENS, tier.known("tt0133093", "movie"))
        activeProfile = 2
        assertNull("no own key, no cached age (D4)", tier.known("tt0133093", "movie"))
        runCurrent()
        assertEquals(1, engine.calls.size)
    }

    @Test
    fun `D5 the background queue is bounded and drops what does not fit`() = runTest {
        connected()
        val ratings = MdbListRatings(
            session, MdbListRatingsCache(File(folder.root, "ratings.json"), Dispatchers.Unconfined, backgroundScope) { clock.now }
        )
        val held = kotlinx.coroutines.CompletableDeferred<Unit>()
        engine.onCall = { held.await() }
        val tier = MdbListAgeTiers(ratings, { activeProfile }, backgroundScope)
        val total = MdbListAgeTiers.QUEUE_CAPACITY + MdbListAgeTiers.WORKERS + 50
        repeat(total) { i ->
            engine.reply(200, """{"age_rating":15}""")
            assertNull(tier.known("tt${1000000 + i}", "movie"))
            runCurrent()
        }
        assertEquals("only the worker is calling", MdbListAgeTiers.WORKERS, engine.calls.size)
        held.complete(Unit)
        runCurrent()
        assertEquals(MdbListAgeTiers.QUEUE_CAPACITY + MdbListAgeTiers.WORKERS, engine.calls.size)
    }

    @Test
    fun `an unreadable active profile is unknown and asks nothing`() = runTest {
        connected()
        val ratings = MdbListRatings(
            session, MdbListRatingsCache(File(folder.root, "ratings.json"), Dispatchers.Unconfined, backgroundScope) { clock.now }
        )
        val tier = MdbListAgeTiers(ratings, { null }, backgroundScope)
        assertNull(tier.of("tt0133093", "movie"))
        assertNull(tier.known("tt0133093", "movie"))
        runCurrent()
        assertEquals(0, engine.calls.size)
    }

    @Test
    fun `a whole row reads the profile and its key twice, not once per title`() = runTest {
        val accounts = spyk(accounts)
        connected()
        var profileReads = 0
        val tier = tiers(accounts) { profileReads++; 1 }
        tier.known(List(100) { "tt${1000000 + it}" to "movie" })
        assertEquals(2, profileReads)
        coVerify(exactly = 2) { accounts.get(1, TrackingProviderId.MDBLIST) }
    }

    @Test
    fun `a profile switch while a row is read places nothing and asks nothing`() = runTest {
        accounts.save(2, TrackingProviderId.MDBLIST, TrackingAccount(accessToken = "other-key"))
        connected()
        val tier = tiers(accounts) { activeProfile }
        cachedTeen(tier)
        var reads = 0
        val switching = tiers(accounts) { if (reads++ == 0) 1 else 2 }
        assertTrue(switching.known(listOf("tt0133093" to "movie", "tt0000009" to "movie")).isEmpty())
        runCurrent()
        assertEquals("only the first lookup", 1, engine.calls.size)
        assertEquals("settled on one profile it is placed", ContentRatingCap.TEENS, tier.known("tt0133093", "movie"))
    }

    @Test
    fun `a key changed or removed while a row is read places nothing`() = runTest {
        connected()
        cachedTeen(tiers(accounts) { 1 })
        val before = TrackingAccount(accessToken = "abc123def456ghi789")
        listOf(before.copy(accessToken = "new-key"), before.copy(revoked = true), null).forEach { after ->
            val changing = spyk(accounts)
            coEvery { changing.get(1, TrackingProviderId.MDBLIST) } returnsMany listOf(before, after)
            assertNull(tiers(changing) { 1 }.known("tt0133093", "movie"))
        }
    }

    @Test
    fun `an unreadable account store places nothing and does not fail the row`() = runTest {
        connected()
        cachedTeen(tiers(accounts) { 1 })
        val broken = spyk(accounts)
        coEvery { broken.get(any(), any()) } throws IOException("unreadable")
        assertNull(tiers(broken) { 1 }.known("tt0133093", "movie"))
        // The last read counts as much as the first.
        val breaking = spyk(accounts)
        coEvery { breaking.get(any(), any()) } returns TrackingAccount(accessToken = "abc123def456ghi789") andThenThrows IOException("unreadable")
        assertNull(tiers(breaking) { 1 }.known("tt0133093", "movie"))
    }

    private var sharedCache: MdbListRatingsCache? = null

    /** Tiers over [accounts]; all of one test share one ratings cache, as the app does. */
    private fun TestScope.tiers(accounts: TrackingAccountStore, activeProfileId: suspend () -> Int?): MdbListAgeTiers {
        val cache = sharedCache ?: MdbListRatingsCache(File(folder.root, "ratings.json"), Dispatchers.Unconfined, backgroundScope) { clock.now }
            .also { sharedCache = it }
        val session = MdbListSession(mdbListClient(engine, clock), accounts, MdbListQuota { clock.now })
        return MdbListAgeTiers(MdbListRatings(session, cache), activeProfileId, backgroundScope)
    }

    /** Puts tt0133093 in the cache as a Teens title. */
    private suspend fun cachedTeen(tier: MdbListAgeTiers) {
        engine.reply(200, """{"age_rating":12,"ratings":[]}""")
        assertEquals(ContentRatingCap.TEENS, tier.of("tt0133093", "movie"))
    }

    private suspend fun MdbListAgeTiers.known(itemId: String, itemType: String): ContentRatingCap? =
        known(listOf(itemId to itemType))[itemId to itemType]
}
