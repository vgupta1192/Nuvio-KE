package com.nuvio.tv.core.scout

import com.nuvio.tv.core.tracking.TrackingExternalIds
import com.nuvio.tv.core.tracking.TrackingProviderId
import com.nuvio.tv.core.tracking.TrackingSource
import com.nuvio.tv.core.tracking.TrackingSourceController
import com.nuvio.tv.data.wetrakr.WeTrakrRatingChange
import com.nuvio.tv.data.wetrakr.WeTrakrRatingOutcome
import com.nuvio.tv.data.wetrakr.WeTrakrRatings
import com.nuvio.tv.data.simkl.SimklRatingChange
import com.nuvio.tv.data.simkl.SimklRatingOutcome
import com.nuvio.tv.data.simkl.SimklRatings
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Test

class ScoutRatingSenderTest {

    @Test
    fun `Rate sends 3, 7 and 10`() {
        assertEquals(listOf(3, 7, 10), ScoutRating.entries.map { it.trackerValue })
    }

    @Test
    fun `Nuvio replaces or removes only a rating it sent itself`() {
        val set = { v: Int -> ScoutPushStep.Send(v) }
        // wanted, remote, lastSent -> step
        listOf(
            Triple(7, null, null) to set(7),            // nothing there: rate
            Triple(7, 7.0, null) to ScoutPushStep.Done,  // already that value
            Triple(10, 7.0, 7) to set(10),               // Nuvio's own 7: replace
            Triple(10, 8.0, 7) to ScoutPushStep.Keep,    // changed on the tracker since: keep
            Triple(10, 8.0, null) to ScoutPushStep.Keep, // the user's own: keep
            Triple(10, 7.5, 7) to ScoutPushStep.Keep,    // a decimal is never Nuvio's (WeTrakr, D12)
            Triple(null, 7.0, 7) to ScoutPushStep.Send(null),
            Triple(null, 8.0, 7) to ScoutPushStep.Keep,
            Triple(null, null, 7) to ScoutPushStep.Done
        ).forEach { (input, want) ->
            val (wanted, remote, lastSent) = input
            assertEquals("$input", want, scoutPushStep(wanted, remote, lastSent))
        }
    }

    @Test
    fun `a sent rating is recorded as Nuvio's and named in the message`() = runTest {
        val (sender, repository) = sender(remote = null, lastSent = null)

        assertEquals(ScoutRateMessage.Rated(7, TrackingProviderId.SIMKL), sender.send(1, "tt1", "tt1", 45745, false, ScoutRating.LIKE).await())
        coVerify { repository.setSimklSent(1, SIMKL_ID, 7) }
    }

    @Test
    fun `the user's own rating stays, is named, and Nuvio stops owning one`() = runTest {
        val (sender, repository) = sender(remote = 8, lastSent = 7)

        assertEquals(ScoutRateMessage.Kept(8.0, TrackingProviderId.SIMKL), sender.send(1, "tt1", "tt1", 45745, false, ScoutRating.LOVE).await())
        coVerify { repository.setSimklSent(1, SIMKL_ID, null) }
    }

    @Test
    fun `a clear removes Nuvio's own rating and says nothing about one it keeps, which Nuvio stops owning`() = runTest {
        val (own, ownRepository) = sender(remote = 7, lastSent = 7)
        assertEquals(ScoutRateMessage.Removed(TrackingProviderId.SIMKL), own.send(1, "tt1", null, null, false, null).await())
        coVerify { ownRepository.setSimklSent(1, SIMKL_ID, null) }

        val (kept, keptRepository) = sender(remote = 8, lastSent = 7)
        assertNull(kept.send(1, "tt1", null, null, false, null).await())
        coVerify { keptRepository.setSimklSent(1, SIMKL_ID, null) }
    }

    @Test
    fun `a value Simkl no longer holds stops being Nuvio's when nothing is sent`() = runTest {
        // Nuvio sent 7, the user removed it on Simkl, then cleared here: nothing to send, and 7 is not Nuvio's any more.
        val (sender, repository) = sender(remote = null, lastSent = 7)

        assertNull(sender.send(1, "tt1", null, null, false, null).await())
        coVerify { repository.setSimklSent(1, SIMKL_ID, null) }
    }

    @Test
    fun `Nuvio's own value already there stays Nuvio's`() = runTest {
        val (sender, repository) = sender(remote = 7, lastSent = 7)

        assertNull(sender.send(1, "tt1", null, null, false, ScoutRating.LIKE).await())
        coVerify(exactly = 0) { repository.setSimklSent(any(), any(), any()) }
    }

    @Test
    fun `the Simkl work never runs on the caller's thread`() = runTest {
        val caller = Thread.currentThread()
        var ranOn: Thread? = null
        val simkl = mockk<SimklRatings> {
            coEvery { update(any(), any(), any(), any()) } coAnswers {
                ranOn = Thread.currentThread()
                SimklRatingOutcome.NotWatched
            }
        }

        ScoutRatingSender(simkl, mockk(), source(TrackingSource.SIMKL), mockk(relaxUnitFun = true)).send(1, "tt1", null, 1, false, ScoutRating.LIKE).await()

        assertNotSame(caller, ranOn)
    }

    @Test
    fun `nothing is said when Simkl already holds the value, is not connected or never saw the title watched`() = runTest {
        assertNull(sender(remote = 7, lastSent = null).first.send(1, "tt1", null, 1, false, ScoutRating.LIKE).await())
        listOf(SimklRatingOutcome.NotConnected, SimklRatingOutcome.NotWatched).forEach { outcome ->
            assertNull(sender(outcome = outcome).first.send(1, "tt1", null, 1, false, ScoutRating.LIKE).await())
        }
        assertEquals(
            ScoutRateMessage.Failed(TrackingProviderId.SIMKL),
            sender(outcome = SimklRatingOutcome.Failed).first.send(1, "tt1", null, 1, false, ScoutRating.LIKE).await()
        )
    }

    @Test
    fun `the title is matched by its page id, IMDb id and TMDB id`() {
        assertEquals(TrackingExternalIds(imdb = "tt1", tmdb = 45745), scoutTrackerIds("tt1", "tt1", 45745))
        assertEquals(TrackingExternalIds(kitsu = 5, imdb = "tt9"), scoutTrackerIds("kitsu:5", "tt9", null))
    }

    /** A sender over a Simkl entry [SIMKL_ID] holding [remote], or one whose update ends in [outcome]. */
    private fun sender(
        remote: Int? = null,
        lastSent: Int? = null,
        outcome: SimklRatingOutcome? = null
    ): Pair<ScoutRatingSender, ScoutPicksRepository> {
        val repository = mockk<ScoutPicksRepository>(relaxUnitFun = true) {
            coEvery { simklSent(any(), SIMKL_ID) } returns lastSent
        }
        val simkl = mockk<SimklRatings> {
            coEvery { update(any(), any(), any(), any()) } coAnswers {
                outcome ?: run {
                    val decide = arg<suspend (Long, Int?) -> SimklRatingChange?>(3)
                    SimklRatingOutcome.Done(SIMKL_ID, remote, decide(SIMKL_ID, remote))
                }
            }
        }
        return ScoutRatingSender(simkl, mockk(), source(TrackingSource.SIMKL), repository) to repository
    }

    private fun source(source: TrackingSource) = mockk<TrackingSourceController> {
        every { effectiveProgressSource } returns flowOf(source)
    }

    @Test
    fun `with WeTrakr the Continue Watching source, Rate goes to WeTrakr only and keeps the user's decimal rating`() = runTest {
        val repository = mockk<ScoutPicksRepository>(relaxUnitFun = true) {
            coEvery { weTrakrSent(any(), WETRAKR_ID) } returns null
        }
        var remote: Double? = 7.5
        val wetrakr = mockk<WeTrakrRatings> {
            coEvery { update(any(), any(), any(), any()) } coAnswers {
                val decide = arg<suspend (Long, Double?) -> WeTrakrRatingChange?>(3)
                WeTrakrRatingOutcome.Done(WETRAKR_ID, remote, decide(WETRAKR_ID, remote))
            }
        }
        val simkl = mockk<SimklRatings>()
        val sender = ScoutRatingSender(simkl, wetrakr, source(TrackingSource.WETRAKR), repository)

        assertEquals(ScoutRateMessage.Kept(7.5, TrackingProviderId.WETRAKR), sender.send(1, "tt1", "tt1", 1, false, ScoutRating.LOVE).await())
        coVerify { repository.setWeTrakrSent(1, WETRAKR_ID, null) }

        remote = null
        assertEquals(ScoutRateMessage.Rated(10, TrackingProviderId.WETRAKR), sender.send(1, "tt1", "tt1", 1, false, ScoutRating.LOVE).await())
        coVerify { repository.setWeTrakrSent(1, WETRAKR_ID, 10) }
        coVerify(exactly = 0) { simkl.update(any(), any(), any(), any()) }
        assertEquals(TrackingProviderId.WETRAKR, sender.tracker())
    }

    @Test
    fun `a send that throws is said as failed for the tracker it went to`() = runTest {
        val simkl = mockk<SimklRatings> { coEvery { update(any(), any(), any(), any()) } throws IllegalStateException("boom") }
        val sender = ScoutRatingSender(simkl, mockk(), source(TrackingSource.SIMKL), mockk(relaxUnitFun = true))
        assertEquals(ScoutRateMessage.Failed(TrackingProviderId.SIMKL), sender.send(1, "tt1", null, 1, false, ScoutRating.LIKE).await())
    }

    @Test
    fun `a WeTrakr failure is named for WeTrakr, and any other source keeps Rate on Simkl`() = runTest {
        val wetrakr = mockk<WeTrakrRatings> { coEvery { update(any(), any(), any(), any()) } returns WeTrakrRatingOutcome.Failed }
        val sender = ScoutRatingSender(mockk(), wetrakr, source(TrackingSource.WETRAKR), mockk(relaxUnitFun = true))
        assertEquals(ScoutRateMessage.Failed(TrackingProviderId.WETRAKR), sender.send(1, "tt1", null, 1, false, ScoutRating.LIKE).await())
        listOf(TrackingSource.NUVIO, TrackingSource.SIMKL, TrackingSource.MDBLIST).forEach {
            assertEquals(TrackingProviderId.SIMKL, scoutRateTracker(it))
        }
    }

    private companion object {
        const val SIMKL_ID = 63926L
        const val WETRAKR_ID = 881L
    }
}
