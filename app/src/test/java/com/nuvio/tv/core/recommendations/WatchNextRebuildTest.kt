package com.nuvio.tv.core.recommendations

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.pm.PackageManager
import androidx.tvprovider.media.tv.TvContractCompat
import com.nuvio.tv.LocaleCache
import com.nuvio.tv.core.artwork.ArtworkPicks
import com.nuvio.tv.domain.model.ContinueWatchingItem
import com.nuvio.tv.domain.model.NextUpInfo
import com.nuvio.tv.domain.model.WatchProgress
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Spec 160 D2: the Watch Next row is rebuilt from Home's Continue watching, writing only rows that
 * changed, once the list settles after a start or profile switch and when the app is backgrounded.
 */
class WatchNextRebuildTest {

    // --- pure planning ---

    @Test
    fun `targets are most recent first, one per title, capped`() {
        val items = buildList<ContinueWatchingItem> {
            add(ContinueWatchingItem.NextUp(nextUp("tt0", hasAired = false, sortTimestamp = 5_000L)))
            (2..20).forEach { add(ContinueWatchingItem.InProgress(progress("tt$it").copy(lastWatched = 100L + it))) }
            add(ContinueWatchingItem.InProgress(progress("tt1", season = 1, episode = 1).copy(lastWatched = 500L)))
            add(ContinueWatchingItem.InProgress(progress("tt1", season = 1, episode = 2).copy(lastWatched = 900L)))
        }

        val targets = watchNextTargets(items)

        assertEquals(WATCH_NEXT_MAX_ENTRIES, targets.size)
        assertEquals("tt1", targets[0].progress.contentId)
        assertEquals(2, targets[0].progress.episode)
        assertEquals("tt20", targets[1].progress.contentId)
        assertEquals("tt12", targets.last().progress.contentId)
        assertFalse(targets.any { it.progress.contentId == "tt0" })
    }

    @Test
    fun `aired next-up episodes become NEXT, release alerts NEW, unaired never`() {
        val items = listOf(
            ContinueWatchingItem.InProgress(progress("tt1").copy(lastWatched = 400L)),
            ContinueWatchingItem.NextUp(nextUp("tt2", sortTimestamp = 300L)),
            ContinueWatchingItem.NextUp(nextUp("tt3", sortTimestamp = 900L, isReleaseAlert = true)),
            ContinueWatchingItem.NextUp(nextUp("tt4", sortTimestamp = 999L, hasAired = false))
        )

        val targets = watchNextTargets(items)

        assertEquals(listOf("tt3", "tt1", "tt2"), targets.map { it.progress.contentId })
        assertEquals(
            listOf(
                TvContractCompat.WatchNextPrograms.WATCH_NEXT_TYPE_NEW,
                TvContractCompat.WatchNextPrograms.WATCH_NEXT_TYPE_CONTINUE,
                TvContractCompat.WatchNextPrograms.WATCH_NEXT_TYPE_NEXT
            ),
            targets.map { it.watchNextType }
        )
    }

    @Test
    fun `aired next-up with blank videoId (premiere) is dropped while ordinary aired next-up is kept`() {
        val airedPremiere = nextUp("tt_premiere", sortTimestamp = 900L, hasAired = true)
            .copy(videoId = "", isPremiere = false, season = 1, episode = 1)
        val ordinaryNextUp = nextUp("tt_ordinary", sortTimestamp = 500L, hasAired = true)

        val targets = watchNextTargets(
            listOf(
                ContinueWatchingItem.NextUp(airedPremiere),
                ContinueWatchingItem.NextUp(ordinaryNextUp)
            )
        )

        assertEquals(listOf("tt_ordinary"), targets.map { it.progress.contentId })
        assertEquals("tt_ordinary:1:2", targets.single().progress.videoId)
    }

    @Test
    fun `a next-up entry shows the show's art, not the episode still, and no progress`() {
        val target = watchNextTargets(listOf(ContinueWatchingItem.NextUp(nextUp("tt2", sortTimestamp = 300L)))).single()

        with(target.progress) {
            assertEquals("backdrop-tt2", backdrop)
            assertEquals("poster-tt2", poster)
            assertEquals("tt2:1:2", videoId)
            assertEquals(1, season)
            assertEquals(2, episode)
            assertEquals("Pilot II", episodeTitle)
            assertEquals(0L, position)
            assertEquals(0L, duration)
            assertEquals(300L, lastWatched)
        }
    }

    @Test
    fun `one entry per title across kinds, the most recent kept`() {
        val items = listOf(
            ContinueWatchingItem.NextUp(nextUp("tt1", sortTimestamp = 900L)),
            ContinueWatchingItem.InProgress(progress("tt1", season = 1, episode = 1).copy(lastWatched = 100L))
        )

        val target = watchNextTargets(items).single()

        assertEquals(TvContractCompat.WatchNextPrograms.WATCH_NEXT_TYPE_NEXT, target.watchNextType)
    }

    @Test
    fun `a type change rewrites the row`() {
        val episode = progress("tt1", season = 1, episode = 2)
        val existing = rows("wn_tt1_s1e2" to watchNextFingerprint(episode))
        val next = WatchNextTarget(episode, TvContractCompat.WatchNextPrograms.WATCH_NEXT_TYPE_NEXT)

        val plan = planWatchNextRebuild(listOf(next), existing, emptySet())

        assertEquals(listOf(next), plan.upserts)
    }

    @Test
    fun `plan deletes rows not targeted and writes only absent or changed rows`() {
        val same = progress("tt1")
        val changed = progress("tt2")
        val absent = progress("tt3")
        val unmarked = progress("tt4")
        val existing = rows(
            "wn_tt1" to watchNextFingerprint(same),
            "wn_tt2" to watchNextFingerprint(changed.copy(position = 90_000L)),
            "wn_tt4" to null,
            "wn_tt9_s1e1" to 1L,
            "wn_tt1_s1e1" to 2L
        )

        val plan = planWatchNextRebuild(
            listOf(same, changed, absent, unmarked).map { WatchNextTarget(it) }, existing, emptySet()
        )

        assertEquals(setOf("wn_tt9_s1e1", "wn_tt1_s1e1"), plan.deleteIds)
        assertEquals(listOf("tt2", "tt3", "tt4"), plan.upserts.map { it.progress.contentId })
    }

    @Test
    fun `a protected title is neither deleted nor rewritten`() {
        val existing = rows("wn_tt1_s1e3" to 1L, "wn_tt2" to 2L)

        val plan = planWatchNextRebuild(
            targets = listOf(WatchNextTarget(progress("tt1", season = 1, episode = 2))),
            existing = existing,
            protectedContentIds = setOf("tt1")
        )

        assertEquals(setOf("wn_tt2"), plan.deleteIds)
        assertTrue(plan.upserts.isEmpty())
    }

    @Test
    fun `a row the user removed from the launcher is neither deleted nor rewritten`() {
        val target = progress("tt1")
        val nextEpisode = progress("tt3", season = 1, episode = 2)
        val existing = mapOf(
            "wn_tt1" to WatchNextRowState(fingerprint = 1L, browsable = false),
            "wn_tt2" to WatchNextRowState(fingerprint = 2L, browsable = false),
            // The user removed episode 1; episode 2 is new: it gets its own row, episode 1 stays hidden.
            "wn_tt3_s1e1" to WatchNextRowState(fingerprint = 3L, browsable = false)
        )

        val plan = planWatchNextRebuild(listOf(target, nextEpisode).map { WatchNextTarget(it) }, existing, emptySet())

        assertTrue(plan.deleteIds.isEmpty())
        assertEquals(listOf(WatchNextTarget(nextEpisode)), plan.upserts)
    }

    @Test
    fun `fingerprint ignores sub-step position drift but not content changes`() {
        val base = progress("tt1", position = 10_000L)
        assertEquals(watchNextFingerprint(base), watchNextFingerprint(base.copy(position = 11_000L)))
        assertNotEquals(watchNextFingerprint(base), watchNextFingerprint(base.copy(position = 12_000L)))
        assertNotEquals(watchNextFingerprint(base), watchNextFingerprint(base.copy(name = "Other")))
        assertNotEquals(watchNextFingerprint(base), watchNextFingerprint(base.copy(lastWatched = 2_000L)))
    }

    @Test
    fun `fingerprint changes with the app language`() {
        val base = progress("tt1", position = 10_000L)
        val saved = LocaleCache.localeTag
        try {
            LocaleCache.localeTag = "en"
            val english = watchNextFingerprint(base)
            LocaleCache.localeTag = "de"
            assertNotEquals(english, watchNextFingerprint(base))
        } finally {
            LocaleCache.localeTag = saved
        }
    }

    // --- manager triggers ---

    private val context = mockk<Context> {
        every { packageManager } returns mockk {
            every { hasSystemFeature(PackageManager.FEATURE_LEANBACK) } returns true
        }
    }
    private var providerRows: Map<String, WatchNextRowState>? = emptyMap()
    private var reads = 0
    private val deletes = mutableListOf<(String) -> Boolean>()
    private val upserted = mutableListOf<String>()
    private var directSaves = 0
    private val programBuilder = mockk<ProgramBuilder> {
        every { readWatchNextRows() } answers { reads++; providerRows }
        every { removeWatchNextRows(capture(deletes)) } just Runs
        every { buildWatchNextProgram(any(), any(), any()) } returns mockk()
        every { upsertWatchNextProgram(any(), capture(upserted), restoreRemoved = false) } just Runs
        every { upsertWatchNextProgram(any(), capture(upserted), restoreRemoved = true) } answers { directSaves++ }
    }

    private fun TestScope.manager() = TvRecommendationManager(
        context, programBuilder, backgroundScope, StandardTestDispatcher(testScheduler), picksFor = { flowOf(ArtworkPicks.NotRead) }
    )

    /** Of no known profile, so no picks are asked for; `WatchNextPicksTest` holds those. */
    private fun TvRecommendationManager.publish(items: List<ContinueWatchingItem>) = publishContinueWatching(items, profileId = null)

    /** A manager whose settled list is [items], with nothing written since. */
    private fun TestScope.settledOn(vararg items: ContinueWatchingItem): TvRecommendationManager {
        val manager = manager()
        manager.publish(items.toList())
        advanceTimeBy(WATCH_NEXT_SETTLE_MS + 1)
        runCurrent()
        upserted.clear()
        deletes.clear()
        return manager
    }

    private fun cw(vararg ids: String) = ids.map { ContinueWatchingItem.InProgress(progress(it)) }

    @Test
    fun `the first list rebuilds once it has settled, from the latest publish`() = runTest {
        val manager = manager()
        providerRows = rows("wn_old" to 1L)

        manager.publish(cw("tt1"))
        advanceTimeBy(WATCH_NEXT_SETTLE_MS - 1)
        manager.publish(cw("tt2"))
        advanceTimeBy(WATCH_NEXT_SETTLE_MS - 1)
        runCurrent()
        assertTrue(upserted.isEmpty())

        advanceTimeBy(2)
        runCurrent()
        assertEquals("a rebuild never brings back a removed row", 0, directSaves)
        assertEquals(listOf("wn_tt2"), upserted)
        assertTrue(deletes.single()("wn_old"))
        assertFalse(deletes.single()("wn_tt2"))
    }

    @Test
    fun `once settled, later lists wait for the background`() = runTest {
        val manager = manager()
        manager.publish(cw("tt1"))
        advanceTimeBy(WATCH_NEXT_SETTLE_MS + 1)
        runCurrent()
        upserted.clear()

        manager.publish(cw("tt2"))
        advanceTimeBy(WATCH_NEXT_SETTLE_MS * 3)
        runCurrent()
        assertTrue(upserted.isEmpty())

        manager.onAppBackgrounded()
        runCurrent()
        assertEquals(listOf("wn_tt2"), upserted)
    }

    @Test
    fun `a reset clears the settled snapshot and owes a settled rebuild again`() = runTest {
        val manager = manager()
        manager.publish(cw("tt1"))
        advanceTimeBy(WATCH_NEXT_SETTLE_MS + 1)
        runCurrent()
        upserted.clear()

        manager.publish(cw("tt2"))
        manager.onContinueWatchingReset()
        manager.onAppBackgrounded() // nothing to rebuild from while the list is replaced
        runCurrent()
        assertTrue(upserted.isEmpty())

        manager.publish(cw("tt3"))
        advanceTimeBy(WATCH_NEXT_SETTLE_MS + 1)
        runCurrent()
        assertEquals(listOf("wn_tt3"), upserted)
    }

    @Test
    fun `a reset during the settle wait cancels that rebuild`() = runTest {
        val manager = manager()
        manager.publish(cw("tt1"))
        advanceTimeBy(WATCH_NEXT_SETTLE_MS - 1)
        manager.onContinueWatchingReset()
        advanceTimeBy(WATCH_NEXT_SETTLE_MS * 2)
        runCurrent()

        verify(exactly = 0) { programBuilder.readWatchNextRows() }
    }

    @Test
    fun `a title the player wrote after the snapshot is left to the player`() = runTest {
        val manager = manager()
        manager.publish(cw("tt1"))
        advanceTimeBy(WATCH_NEXT_SETTLE_MS + 1)
        runCurrent()
        upserted.clear()
        deletes.clear()

        // The snapshot lacks tt5; the player has just written its row.
        manager.updateSingleWatchNextProgram(progress("tt5"))
        upserted.clear()
        deletes.clear()
        providerRows = rows("wn_tt1" to watchNextFingerprint(progress("tt1")), "wn_tt5" to 7L)
        manager.onAppBackgrounded()
        runCurrent()

        assertTrue(deletes.isEmpty())
        assertTrue(upserted.isEmpty())

        // A newer publish without it makes it fair game again.
        manager.publish(cw("tt1"))
        manager.onAppBackgrounded()
        runCurrent()
        assertTrue(deletes.single()("wn_tt5"))
    }

    @Test
    fun `a rebuild writes each entry with its Watch Next type`() = runTest {
        val manager = manager()
        manager.publish(
            listOf(
                ContinueWatchingItem.InProgress(progress("tt1").copy(lastWatched = 900L)),
                ContinueWatchingItem.NextUp(nextUp("tt2", sortTimestamp = 800L)),
                ContinueWatchingItem.NextUp(nextUp("tt3", sortTimestamp = 700L, isReleaseAlert = true))
            )
        )
        advanceTimeBy(WATCH_NEXT_SETTLE_MS + 1)
        runCurrent()

        verify {
            programBuilder.buildWatchNextProgram(
                match { it.contentId == "tt1" }, TvContractCompat.WatchNextPrograms.WATCH_NEXT_TYPE_CONTINUE
            )
            programBuilder.buildWatchNextProgram(
                match { it.contentId == "tt2" }, TvContractCompat.WatchNextPrograms.WATCH_NEXT_TYPE_NEXT
            )
            programBuilder.buildWatchNextProgram(
                match { it.contentId == "tt3" }, TvContractCompat.WatchNextPrograms.WATCH_NEXT_TYPE_NEW
            )
        }
        assertEquals(listOf("wn_tt1", "wn_tt2_s1e2", "wn_tt3_s1e2"), upserted)
    }

    @Test
    fun `a list emptied for a refill is never written`() = runTest {
        val manager = manager()
        manager.publish(cw("tt1"))
        advanceTimeBy(WATCH_NEXT_SETTLE_MS + 1)
        runCurrent()
        reads = 0

        // A sort change: Home resets, shows an empty list, then refills within the settle time.
        manager.onContinueWatchingReset()
        manager.publish(emptyList())
        manager.onAppBackgrounded()
        runCurrent()
        assertEquals(0, reads)

        providerRows = rows("wn_tt1" to watchNextFingerprint(progress("tt1")))
        advanceTimeBy(WATCH_NEXT_SETTLE_MS - 1)
        manager.publish(cw("tt1"))
        advanceTimeBy(WATCH_NEXT_SETTLE_MS + 1)
        runCurrent()

        assertEquals(1, reads)
        assertTrue(deletes.isEmpty())
    }

    @Test
    fun `a rebuild write does not let the per-play skip hide the next save`() = runTest {
        val manager = manager()
        val played = progress("tt1", position = 10_000L)
        manager.updateSingleWatchNextProgram(played)
        // Home's copy differs (say, enriched art), so the rebuild rewrites the row.
        manager.publish(listOf(ContinueWatchingItem.InProgress(played.copy(backdrop = "b"))))
        advanceTimeBy(WATCH_NEXT_SETTLE_MS + 1)
        runCurrent()

        // The player saves the same values again: it must write them back.
        manager.updateSingleWatchNextProgram(played)

        assertEquals(listOf("wn_tt1", "wn_tt1", "wn_tt1"), upserted)
    }

    @Test
    fun `a title removed after the snapshot is not written back`() = runTest {
        val manager = manager()
        manager.publish(cw("tt1", "tt2"))
        advanceTimeBy(WATCH_NEXT_SETTLE_MS + 1)
        runCurrent()
        upserted.clear()

        // The snapshot still holds tt2; the user has just removed it.
        manager.onProgressRemoved("tt2")
        providerRows = rows("wn_tt1" to watchNextFingerprint(progress("tt1")))
        manager.onAppBackgrounded()
        runCurrent()

        assertTrue(upserted.isEmpty())
    }

    @Test
    fun `a late re-prune of a finished episode does not hold back the next one`() = runTest {
        val manager = manager()
        manager.updateSingleWatchNextProgram(progress("tt2", season = 1, episode = 1))
        manager.onProgressRemoved("tt2", season = 1, episode = 1)
        manager.publish(listOf(ContinueWatchingItem.NextUp(nextUp("tt2"))))
        advanceTimeBy(WATCH_NEXT_SETTLE_MS + 1)
        // The player's save on exit, after Home has published the next episode.
        manager.onProgressRemoved("tt2", season = 1, episode = 1)
        upserted.clear()

        manager.onAppBackgrounded()
        runCurrent()

        assertEquals(listOf("wn_tt2_s1e2"), upserted)
    }

    @Test
    fun `a finished episode the list still holds is not written back`() = runTest {
        val manager = settledOn(ContinueWatchingItem.InProgress(progress("tt2", season = 1, episode = 1)))

        manager.onProgressRemoved("tt2", season = 1, episode = 1)
        providerRows = rows("wn_tt2_s1e1" to 1L)
        manager.onAppBackgrounded()
        runCurrent()

        assertTrue(upserted.isEmpty())
        assertTrue(deletes.last()("wn_tt2_s1e1"))
    }

    @Test
    fun `every episode finished since the list was made stays gone`() = runTest {
        val manager = settledOn(ContinueWatchingItem.NextUp(nextUp("tt2")))

        manager.onProgressRemoved("tt2", season = 1, episode = 2)
        manager.onProgressRemoved("tt2", season = 1, episode = 3)
        manager.onAppBackgrounded()
        runCurrent()

        assertTrue(upserted.isEmpty())
    }

    @Test
    fun `a removed episode in a newer list is written again`() = runTest {
        val nextEpisode = ContinueWatchingItem.NextUp(nextUp("tt2"))
        val manager = settledOn(nextEpisode)

        // Marked watched, then unmarked: Home lists it again.
        manager.onProgressRemoved("tt2", season = 1, episode = 2)
        manager.publish(listOf(nextEpisode))
        manager.onAppBackgrounded()
        runCurrent()

        assertEquals(listOf("wn_tt2_s1e2"), upserted)
    }

    @Test
    fun `finishing the episode a late save wrote frees the title for the next one`() = runTest {
        val manager = settledOn(ContinueWatchingItem.NextUp(nextUp("tt2")))

        manager.updateSingleWatchNextProgram(progress("tt2", season = 1, episode = 1))
        manager.onProgressRemoved("tt2", season = 1, episode = 1)
        upserted.clear()
        manager.onAppBackgrounded()
        runCurrent()

        assertEquals(listOf("wn_tt2_s1e2"), upserted)
    }

    @Test
    fun `finishing one episode leaves the row of the one now playing to the player`() = runTest {
        val manager = settledOn(ContinueWatchingItem.NextUp(nextUp("tt2")))

        manager.updateSingleWatchNextProgram(progress("tt2", season = 1, episode = 3))
        manager.onProgressRemoved("tt2", season = 1, episode = 2)
        upserted.clear()
        deletes.clear()
        providerRows = rows("wn_tt2_s1e3" to 1L)
        manager.onAppBackgrounded()
        runCurrent()

        assertTrue(upserted.isEmpty())
        assertTrue(deletes.isEmpty())
    }

    @Test
    fun `background is the last started activity stopping, config changes aside`() = runTest {
        val app = mockk<Application>(relaxed = true) {
            every { packageManager } returns context.packageManager
        }
        val callbacks = slot<Application.ActivityLifecycleCallbacks>()
        every { app.registerActivityLifecycleCallbacks(capture(callbacks)) } just Runs
        val manager = TvRecommendationManager(
            app, programBuilder, backgroundScope, StandardTestDispatcher(testScheduler), picksFor = { flowOf(ArtworkPicks.NotRead) }
        )
        manager.publish(cw("tt1"))
        advanceTimeBy(WATCH_NEXT_SETTLE_MS + 1)
        runCurrent()
        reads = 0
        val main = mockk<Activity> { every { isChangingConfigurations } returns false }
        val player = mockk<Activity> { every { isChangingConfigurations } returns false }
        val rotating = mockk<Activity> { every { isChangingConfigurations } returns true }
        val watcher = callbacks.captured
        fun backgrounds(): Int {
            runCurrent()
            return reads
        }

        // Main started before the manager registered; the player opens over it: still foreground.
        watcher.onActivityStarted(player)
        watcher.onActivityStopped(main)
        assertEquals(0, backgrounds())

        // Back to main, then the player closes: still foreground.
        watcher.onActivityStarted(main)
        watcher.onActivityStopped(player)
        assertEquals(0, backgrounds())

        // An instance stopped for a configuration change is not a background.
        watcher.onActivityStarted(rotating)
        watcher.onActivityStopped(main)
        watcher.onActivityStopped(rotating)
        assertEquals(0, backgrounds())

        // The last started activity stops: background, one rebuild.
        watcher.onActivityStarted(main)
        watcher.onActivityStopped(main)
        assertEquals(1, backgrounds())
    }

    @Test
    fun `an unreadable provider deletes nothing`() = runTest {
        val manager = manager()
        providerRows = null
        manager.publish(cw("tt1"))
        advanceTimeBy(WATCH_NEXT_SETTLE_MS + 1)
        runCurrent()
        manager.onAppBackgrounded()
        runCurrent()

        assertEquals(2, reads)

        verify(exactly = 0) { programBuilder.removeWatchNextRows(any()) }
        verify(exactly = 0) { programBuilder.upsertWatchNextProgram(any(), any(), any()) }
    }

    private fun rows(vararg rows: Pair<String, Long?>) =
        rows.associate { (id, fingerprint) -> id to WatchNextRowState(fingerprint) }

    private fun progress(
        contentId: String,
        season: Int? = null,
        episode: Int? = null,
        position: Long = 10_000L
    ) = WatchProgress(
        contentId = contentId,
        contentType = if (season == null) "movie" else "series",
        name = "Title $contentId",
        poster = null,
        backdrop = null,
        logo = null,
        videoId = "$contentId:$season:$episode",
        season = season,
        episode = episode,
        episodeTitle = null,
        position = position,
        duration = 60_000L,
        lastWatched = 1_000L
    )

    private fun nextUp(
        contentId: String,
        sortTimestamp: Long = 1_000L,
        hasAired: Boolean = true,
        isReleaseAlert: Boolean = false
    ) = NextUpInfo(
        contentId = contentId,
        contentType = "series",
        name = "Show",
        poster = "poster-$contentId",
        backdrop = "backdrop-$contentId",
        logo = null,
        videoId = "$contentId:1:2",
        season = 1,
        episode = 2,
        episodeTitle = "Pilot II",
        thumbnail = "still-$contentId",
        hasAired = hasAired,
        lastWatched = 1_000L,
        sortTimestamp = sortTimestamp,
        isReleaseAlert = isReleaseAlert
    )
}
