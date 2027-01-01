package com.nuvio.tv.ui.screens.home

import com.nuvio.tv.domain.model.ContinueWatchingItem
import com.nuvio.tv.domain.model.NextUpInfo
import com.nuvio.tv.domain.model.WatchProgress
import com.nuvio.tv.ui.components.ExpiringUrlBlacklist
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ContinueWatchingNextUpReconciliationTest {
    @Test
    fun `transient resolution failure retains the existing next up`() {
        val existing = nextUp("series", season = 1, episode = 2, seedSeason = 1, seedEpisode = 1)

        val result = reconcileConclusiveNextUpItems(
            currentItems = listOf(existing),
            resolvedItems = emptyList(),
            conclusivelyProcessedContentIds = emptySet(),
            dismissedNextUpKeys = emptySet()
        )

        assertEquals(listOf(existing), result)
    }

    @Test
    fun `conclusive completion removes stale next up and preserves unrelated items`() {
        val stale = nextUp("completed", season = 3, episode = 2, seedSeason = 3, seedEpisode = 1)
        val unrelated = nextUp("watching", season = 2, episode = 4, seedSeason = 2, seedEpisode = 3)
        val inProgress = inProgress("movie")

        val result = reconcileConclusiveNextUpItems(
            currentItems = listOf(stale, unrelated, inProgress),
            resolvedItems = emptyList(),
            conclusivelyProcessedContentIds = setOf("completed"),
            dismissedNextUpKeys = emptySet()
        )

        assertFalse(result.contains(stale))
        assertTrue(result.contains(unrelated))
        assertTrue(result.contains(inProgress))
    }

    @Test
    fun `conclusive resolution replaces stale episode for the same series`() {
        val stale = nextUp("series", season = 1, episode = 2, seedSeason = 1, seedEpisode = 1)
        val resolved = nextUp("series", season = 5, episode = 17, seedSeason = 5, seedEpisode = 16)

        val result = reconcileConclusiveNextUpItems(
            currentItems = listOf(stale),
            resolvedItems = listOf(resolved),
            conclusivelyProcessedContentIds = setOf("series"),
            dismissedNextUpKeys = emptySet()
        )

        assertEquals(listOf(resolved), result)
    }

    @Test
    fun `in progress episode continues to suppress resolved next up`() {
        val inProgress = inProgress("series")
        val resolved = nextUp("series", season = 2, episode = 4, seedSeason = 2, seedEpisode = 3)

        val result = reconcileConclusiveNextUpItems(
            currentItems = listOf(inProgress),
            resolvedItems = listOf(resolved),
            conclusivelyProcessedContentIds = setOf("series"),
            dismissedNextUpKeys = emptySet()
        )

        assertEquals(listOf(inProgress), result)
    }

    @Test
    fun `dismissed resolved next up removes the existing card without adding another`() {
        val stale = nextUp("series", season = 1, episode = 2, seedSeason = 1, seedEpisode = 1)
        val resolved = nextUp("series", season = 1, episode = 3, seedSeason = 1, seedEpisode = 2)

        val result = reconcileConclusiveNextUpItems(
            currentItems = listOf(stale),
            resolvedItems = listOf(resolved),
            conclusivelyProcessedContentIds = setOf("series"),
            dismissedNextUpKeys = setOf(nextUpDismissKey("series", 1, 2))
        )

        assertTrue(result.isEmpty())
    }

    @Test
    fun `late enrichment does not resurrect a removed stale card`() {
        val stale = nextUp("series", season = 1, episode = 2, seedSeason = 1, seedEpisode = 1)
        val enrichedStale = stale.copy(info = stale.info.copy(name = "Enriched stale"))
        val unrelated = nextUp("other", season = 1, episode = 3, seedSeason = 1, seedEpisode = 2)

        val result = mergeConcurrentContinueWatchingEnrichment(
            currentItems = listOf(unrelated),
            originalItems = listOf(stale),
            enrichedItems = listOf(enrichedStale)
        )

        assertEquals(listOf(unrelated), result)
    }

    @Test
    fun `late enrichment preserves a newer replacement for the same series`() {
        val stale = nextUp("series", season = 1, episode = 2, seedSeason = 1, seedEpisode = 1)
        val enrichedStale = stale.copy(info = stale.info.copy(name = "Enriched stale"))
        val replacement = nextUp("series", season = 8, episode = 7, seedSeason = 8, seedEpisode = 6)

        val result = mergeConcurrentContinueWatchingEnrichment(
            currentItems = listOf(replacement),
            originalItems = listOf(stale),
            enrichedItems = listOf(enrichedStale)
        )

        assertEquals(listOf(replacement), result)
    }

    @Test
    fun `dismiss key is per seed episode, not per series (G4-2)`() {
        // Dismissing the card seeded from S2E3 must not kill the S2E5 card
        // that appears after the user watches on.
        assertTrue(nextUpDismissKey("tt1", 2, 3) != nextUpDismissKey("tt1", 2, 4))
        assertEquals(nextUpDismissKey("tt1", 2, 3), nextUpDismissKey(" tt1 ", 2, 3))
        // Season 0 (specials) is a real season, not an unknown seed.
        assertEquals("tt1:s0:e1", nextUpDismissKey("tt1", 0, 1))
    }

    @Test
    fun `unknown seed keeps the legacy contentId-level dismiss key (G4-2)`() {
        // Movies and legacy cache entries have no seed episode: the key stays
        // the bare contentId so dismissals written before the change keep
        // matching. A null episode alone must not form a partial key.
        assertEquals("tt1", nextUpDismissKey("tt1", null, null))
        assertEquals("tt1", nextUpDismissKey("tt1", 2, null))
        assertEquals("tt1", nextUpDismissKey("tt1", null, 5))
        // A seeded series key must never collide with the bare form.
        assertTrue(nextUpDismissKey("tt1", 2, 3) != "tt1")
    }

    @Test
    fun `dismissing one seed episode does not suppress the next seed (G4-2)`() {
        val resolvedSeed3 = nextUp("series", season = 1, episode = 4, seedSeason = 1, seedEpisode = 3)
        val result = reconcileConclusiveNextUpItems(
            currentItems = emptyList(),
            resolvedItems = listOf(resolvedSeed3),
            conclusivelyProcessedContentIds = setOf("series"),
            dismissedNextUpKeys = setOf(nextUpDismissKey("series", 1, 2))
        )
        // The S1E3-seeded card survives a dismissal recorded for the S1E2 seed —
        // the exact behavior one-dismiss-kills-the-series removed.
        assertEquals(listOf(resolvedSeed3), result)
    }

    @Test
    fun `persisted snapshot excludes rejected items and broken thumbnails`() {
        val stale = nextUp("completed", season = 3, episode = 2, seedSeason = 3, seedEpisode = 1)
        val retained = nextUp(
            contentId = "watching",
            season = 2,
            episode = 4,
            seedSeason = 2,
            seedEpisode = 3,
            thumbnail = "broken"
        )
        val reconciled = reconcileConclusiveNextUpItems(
            currentItems = listOf(stale, retained, inProgress("movie")),
            resolvedItems = emptyList(),
            conclusivelyProcessedContentIds = setOf("completed"),
            dismissedNextUpKeys = emptySet()
        )

        val broken = ExpiringUrlBlacklist(ttlMs = 60_000L, maxEntries = 10)
        broken.add("broken")
        val snapshot = reconciled.toCachedNextUpSnapshot(broken)

        assertEquals(listOf("watching"), snapshot.map { item -> item.contentId })
        assertEquals(null, snapshot.single().thumbnail)
    }

    @Test
    fun `metadata changes pair enriched rows with their originals by identity, not position`() {
        // FR-11: the enriched list arrives re-sorted. Paired by index, the unchanged row "b"
        // would be compared with "a" and reported as changed.
        val a = inProgress("a")
        val b = inProgress("b")
        val enrichedA = a.copy(progress = a.progress.copy(name = "A enriched", poster = "https://img/a.jpg"))

        val changed = changedInProgressMetadata(
            originalItems = listOf(a, b),
            enrichedItems = listOf(b, enrichedA)
        )

        assertEquals(listOf(enrichedA.progress), changed)
    }

    @Test
    fun `metadata changes skip next up rows and rows with no original`() {
        val a = inProgress("a")
        val stray = inProgress("stray")
        val enrichedStray = stray.copy(progress = stray.progress.copy(name = "Stray enriched"))
        val nextUpRow = nextUp("series", season = 1, episode = 2, seedSeason = 1, seedEpisode = 1)

        val changed = changedInProgressMetadata(
            originalItems = listOf(a, nextUpRow),
            enrichedItems = listOf(nextUpRow.copy(info = nextUpRow.info.copy(name = "x")), enrichedStray, a)
        )

        assertTrue(changed.isEmpty())
    }

    @Test
    fun `stale resume is dropped in first build when a later episode was completed after it`() {
        val staleResume = inProgress("series", season = 1, episode = 2, lastWatched = 100L).progress
        val completedSeeds = mapOf(
            "series" to listOf(CompletedEpisodeSeed(season = 1, episode = 3, completedAt = 200L))
        )

        val furthestResult = filterActiveInProgressForContinueWatching(
            recentItems = listOf(staleResume),
            completedSeedsByContent = completedSeeds,
            nextUpFromFurthestEpisode = true
        )
        val recentResult = filterActiveInProgressForContinueWatching(
            recentItems = listOf(staleResume),
            completedSeedsByContent = completedSeeds,
            nextUpFromFurthestEpisode = false
        )

        assertTrue(furthestResult.isEmpty())
        assertTrue(recentResult.isEmpty())
    }

    @Test
    fun `stale resume is dropped in merge so next up is shown`() {
        val staleResume = inProgress("series", season = 1, episode = 2, lastWatched = 100L)
        val nextUpItem = nextUp(
            contentId = "series",
            season = 1,
            episode = 4,
            seedSeason = 1,
            seedEpisode = 3,
            lastWatched = 200L
        )

        val furthestResult = mergeContinueWatchingItems(
            inProgressItems = listOf(staleResume),
            nextUpItems = listOf(nextUpItem),
            nextUpFromFurthestEpisode = true
        )
        val recentResult = mergeContinueWatchingItems(
            inProgressItems = listOf(staleResume),
            nextUpItems = listOf(nextUpItem),
            nextUpFromFurthestEpisode = false
        )

        assertEquals(listOf(nextUpItem), furthestResult)
        assertEquals(listOf(nextUpItem), recentResult)
    }

    @Test
    fun `stale resume is dropped in deferred reconciliation so resolved next up appears`() {
        val staleResume = inProgress("series", season = 1, episode = 2, lastWatched = 100L)
        val resolved = nextUp(
            contentId = "series",
            season = 1,
            episode = 4,
            seedSeason = 1,
            seedEpisode = 3,
            lastWatched = 200L
        )
        val completedSeeds = mapOf(
            "series" to listOf(CompletedEpisodeSeed(season = 1, episode = 3, completedAt = 200L))
        )

        val result = reconcileConclusiveNextUpItems(
            currentItems = listOf(staleResume),
            resolvedItems = listOf(resolved),
            conclusivelyProcessedContentIds = setOf("series"),
            dismissedNextUpKeys = emptySet(),
            completedSeedsByContent = completedSeeds,
            nextUpFromFurthestEpisode = true
        )

        assertEquals(listOf(resolved), result)
    }

    @Test
    fun `furthest mode keeps a further resume when an earlier episode was completed later`() {
        val furthestResume = inProgress("series", season = 2, episode = 5, lastWatched = 100L)
        val earlierNextUp = nextUp(
            contentId = "series",
            season = 1,
            episode = 3,
            seedSeason = 1,
            seedEpisode = 2,
            lastWatched = 200L
        )
        val completedSeeds = mapOf(
            "series" to listOf(CompletedEpisodeSeed(season = 1, episode = 2, completedAt = 200L))
        )

        val firstBuildFurthest = filterActiveInProgressForContinueWatching(
            recentItems = listOf(furthestResume.progress),
            completedSeedsByContent = completedSeeds,
            nextUpFromFurthestEpisode = true
        )
        val firstBuildRecent = filterActiveInProgressForContinueWatching(
            recentItems = listOf(furthestResume.progress),
            completedSeedsByContent = completedSeeds,
            nextUpFromFurthestEpisode = false
        )
        val mergedFurthest = mergeContinueWatchingItems(
            inProgressItems = listOf(furthestResume),
            nextUpItems = listOf(earlierNextUp),
            nextUpFromFurthestEpisode = true
        )
        val mergedRecent = mergeContinueWatchingItems(
            inProgressItems = listOf(furthestResume),
            nextUpItems = listOf(earlierNextUp),
            nextUpFromFurthestEpisode = false
        )
        val reconciledFurthest = reconcileConclusiveNextUpItems(
            currentItems = listOf(furthestResume),
            resolvedItems = listOf(earlierNextUp),
            conclusivelyProcessedContentIds = setOf("series"),
            dismissedNextUpKeys = emptySet(),
            completedSeedsByContent = completedSeeds,
            nextUpFromFurthestEpisode = true
        )
        val reconciledRecent = reconcileConclusiveNextUpItems(
            currentItems = listOf(furthestResume),
            resolvedItems = listOf(earlierNextUp),
            conclusivelyProcessedContentIds = setOf("series"),
            dismissedNextUpKeys = emptySet(),
            completedSeedsByContent = completedSeeds,
            nextUpFromFurthestEpisode = false
        )

        assertEquals(listOf(furthestResume.progress), firstBuildFurthest)
        assertTrue(firstBuildRecent.isEmpty())
        assertEquals(listOf(furthestResume), mergedFurthest)
        assertEquals(listOf(earlierNextUp), mergedRecent)
        assertEquals(listOf(furthestResume), reconciledFurthest)
        assertEquals(listOf(earlierNextUp), reconciledRecent)
    }

    @Test
    fun `resume with no later completion is kept in both modes`() {
        val activeResume = inProgress("series", season = 1, episode = 2, lastWatched = 200L)
        val olderNextUp = nextUp(
            contentId = "series",
            season = 1,
            episode = 4,
            seedSeason = 1,
            seedEpisode = 3,
            lastWatched = 100L
        )
        val earlierSeeds = listOf(
            CompletedEpisodeSeed(season = 1, episode = 2, completedAt = 100L),
            CompletedEpisodeSeed(season = 1, episode = 3, completedAt = 150L)
        )

        assertTrue(
            shouldTreatAsActiveInProgressForNextUpSuppression(
                progress = activeResume.progress,
                completedSeeds = emptyList(),
                nextUpFromFurthestEpisode = true
            )
        )
        assertTrue(
            shouldTreatAsActiveInProgressForNextUpSuppression(
                progress = activeResume.progress,
                completedSeeds = earlierSeeds,
                nextUpFromFurthestEpisode = true
            )
        )
        assertTrue(
            shouldTreatAsActiveInProgressForNextUpSuppression(
                progress = activeResume.progress,
                completedSeeds = earlierSeeds,
                nextUpFromFurthestEpisode = false
            )
        )
        assertEquals(
            listOf(activeResume),
            mergeContinueWatchingItems(
                inProgressItems = listOf(activeResume),
                nextUpItems = listOf(olderNextUp),
                nextUpFromFurthestEpisode = true
            )
        )
        assertEquals(
            listOf(activeResume),
            mergeContinueWatchingItems(
                inProgressItems = listOf(activeResume),
                nextUpItems = listOf(olderNextUp),
                nextUpFromFurthestEpisode = false
            )
        )
    }

    @Test
    fun `later completion of the same episode drops its older in-progress resume`() {
        val staleSameEpisode = inProgress("series", season = 1, episode = 2, lastWatched = 100L)
        val sameEpisodeCompleted = listOf(
            CompletedEpisodeSeed(season = 1, episode = 2, completedAt = 200L)
        )

        assertFalse(
            shouldTreatAsActiveInProgressForNextUpSuppression(
                progress = staleSameEpisode.progress,
                completedSeeds = sameEpisodeCompleted,
                nextUpFromFurthestEpisode = true
            )
        )
        assertFalse(
            shouldTreatAsActiveInProgressForNextUpSuppression(
                progress = staleSameEpisode.progress,
                completedSeeds = sameEpisodeCompleted,
                nextUpFromFurthestEpisode = false
            )
        )
    }

    @Test
    fun `first build filters before deduplicating so a further resume survives a retired newer resume`() {
        val retiredNewer = inProgress("series", season = 1, episode = 2, lastWatched = 200L).progress
        val preservedFurther = inProgress("series", season = 1, episode = 5, lastWatched = 100L).progress
        val completedSeeds = mapOf(
            "series" to listOf(CompletedEpisodeSeed(season = 1, episode = 3, completedAt = 300L))
        )

        val result = filterActiveInProgressForContinueWatching(
            recentItems = listOf(retiredNewer, preservedFurther),
            completedSeedsByContent = completedSeeds,
            nextUpFromFurthestEpisode = true
        )

        assertEquals(listOf(preservedFurther), result)
    }

    @Test
    fun `unified completed seeds retire a stale rewatch resume across first build and merge`() {
        val furthestSeed = completedEpisode("series", season = 2, episode = 10, lastWatched = 100L)
        val staleRewatch = inProgress("series", season = 1, episode = 1, lastWatched = 200L)
        val newerRewatchCompletion = completedEpisode("series", season = 1, episode = 2, lastWatched = 300L)
        val nextUpFromFurthest = nextUp(
            contentId = "series",
            season = 2,
            episode = 11,
            seedSeason = 2,
            seedEpisode = 10,
            lastWatched = 100L
        )
        val completedSeeds = buildCompletedSeedsByContent(
            listOf(furthestSeed, staleRewatch.progress, newerRewatchCompletion)
        )

        val firstBuild = filterActiveInProgressForContinueWatching(
            recentItems = listOf(staleRewatch.progress, newerRewatchCompletion),
            completedSeedsByContent = completedSeeds,
            nextUpFromFurthestEpisode = true
        )
        val merged = mergeContinueWatchingItems(
            inProgressItems = listOf(staleRewatch),
            nextUpItems = listOf(nextUpFromFurthest),
            nextUpFromFurthestEpisode = true,
            completedSeedsByContent = completedSeeds
        )

        assertTrue(firstBuild.isEmpty())
        assertEquals(listOf(nextUpFromFurthest), merged)
    }

    @Test
    fun `cross-season completion retires an older episode from the previous season in both modes`() {
        val season1Resume = inProgress("series", season = 1, episode = 10, lastWatched = 100L).progress
        val season2Completed = listOf(
            CompletedEpisodeSeed(season = 2, episode = 1, completedAt = 200L)
        )

        assertFalse(
            shouldTreatAsActiveInProgressForNextUpSuppression(
                progress = season1Resume,
                completedSeeds = season2Completed,
                nextUpFromFurthestEpisode = true
            )
        )
        assertFalse(
            shouldTreatAsActiveInProgressForNextUpSuppression(
                progress = season1Resume,
                completedSeeds = season2Completed,
                nextUpFromFurthestEpisode = false
            )
        )
    }

    @Test
    fun `resume with null season or episode is kept in furthest mode and dropped in recent mode`() {
        val unnumberedResume = inProgress("series", season = null, episode = null, lastWatched = 100L).progress
        val newerCompleted = listOf(
            CompletedEpisodeSeed(season = 1, episode = 2, completedAt = 200L)
        )

        assertTrue(
            shouldTreatAsActiveInProgressForNextUpSuppression(
                progress = unnumberedResume,
                completedSeeds = newerCompleted,
                nextUpFromFurthestEpisode = true
            )
        )
        assertFalse(
            shouldTreatAsActiveInProgressForNextUpSuppression(
                progress = unnumberedResume,
                completedSeeds = newerCompleted,
                nextUpFromFurthestEpisode = false
            )
        )
    }

    @Test
    fun `non-series in-progress row is preserved across first build, merge and deferred reconciliation`() {
        val movieResume = inProgress(
            contentId = "movie-1",
            contentType = "movie",
            season = null,
            episode = null,
            lastWatched = 100L
        )
        val collidingSeeds = mapOf(
            "movie-1" to listOf(CompletedEpisodeSeed(season = 1, episode = 1, completedAt = 200L))
        )

        val firstBuild = filterActiveInProgressForContinueWatching(
            recentItems = listOf(movieResume.progress),
            completedSeedsByContent = collidingSeeds,
            nextUpFromFurthestEpisode = false
        )
        val merged = mergeContinueWatchingItems(
            inProgressItems = listOf(movieResume),
            nextUpItems = emptyList(),
            nextUpFromFurthestEpisode = false,
            completedSeedsByContent = collidingSeeds
        )
        val reconciled = reconcileConclusiveNextUpItems(
            currentItems = listOf(movieResume),
            resolvedItems = emptyList(),
            conclusivelyProcessedContentIds = setOf("movie-1"),
            dismissedNextUpKeys = emptySet(),
            completedSeedsByContent = collidingSeeds,
            nextUpFromFurthestEpisode = false
        )

        assertEquals(listOf(movieResume.progress), firstBuild)
        assertEquals(listOf(movieResume), merged)
        assertEquals(listOf(movieResume), reconciled)
    }

    @Test
    fun `equal completion timestamp keeps the in-progress resume in both modes`() {
        val resume = inProgress("series", season = 1, episode = 2, lastWatched = 200L).progress
        val sameTimestampSeed = listOf(
            CompletedEpisodeSeed(season = 1, episode = 3, completedAt = 200L)
        )

        assertTrue(
            shouldTreatAsActiveInProgressForNextUpSuppression(
                progress = resume,
                completedSeeds = sameTimestampSeed,
                nextUpFromFurthestEpisode = true
            )
        )
        assertTrue(
            shouldTreatAsActiveInProgressForNextUpSuppression(
                progress = resume,
                completedSeeds = sameTimestampSeed,
                nextUpFromFurthestEpisode = false
            )
        )
    }

    @Test
    fun `deferred reconciliation keeps an in-progress row whose contentId was not conclusively processed`() {
        val unprocessedResume = inProgress("other", season = 1, episode = 2, lastWatched = 100L)
        val completedSeeds = mapOf(
            "other" to listOf(CompletedEpisodeSeed(season = 1, episode = 3, completedAt = 200L))
        )

        val result = reconcileConclusiveNextUpItems(
            currentItems = listOf(unprocessedResume),
            resolvedItems = emptyList(),
            conclusivelyProcessedContentIds = setOf("series"),
            dismissedNextUpKeys = emptySet(),
            completedSeedsByContent = completedSeeds,
            nextUpFromFurthestEpisode = true
        )

        assertEquals(listOf(unprocessedResume), result)
    }

    private fun completedEpisode(
        contentId: String,
        season: Int,
        episode: Int,
        lastWatched: Long
    ) = WatchProgress(
        contentId = contentId,
        contentType = "series",
        name = contentId,
        poster = null,
        backdrop = null,
        logo = null,
        videoId = "$contentId:$season:$episode",
        season = season,
        episode = episode,
        episodeTitle = null,
        position = 100L,
        duration = 100L,
        lastWatched = lastWatched,
        progressPercent = 100f
    )

    private fun nextUp(
        contentId: String,
        season: Int,
        episode: Int,
        seedSeason: Int,
        seedEpisode: Int,
        thumbnail: String? = null,
        lastWatched: Long = 100L
    ) = ContinueWatchingItem.NextUp(
        NextUpInfo(
            contentId = contentId,
            contentType = "series",
            name = contentId,
            poster = null,
            backdrop = null,
            logo = null,
            videoId = "$contentId:$season:$episode",
            season = season,
            episode = episode,
            episodeTitle = null,
            thumbnail = thumbnail,
            lastWatched = lastWatched,
            sortTimestamp = lastWatched,
            seedSeason = seedSeason,
            seedEpisode = seedEpisode
        )
    )

    private fun inProgress(
        contentId: String,
        contentType: String = "series",
        season: Int? = 1,
        episode: Int? = 1,
        lastWatched: Long = 100L
    ) = ContinueWatchingItem.InProgress(
        WatchProgress(
            contentId = contentId,
            contentType = contentType,
            name = contentId,
            poster = null,
            backdrop = null,
            logo = null,
            videoId = if (season != null && episode != null) "$contentId:$season:$episode" else contentId,
            season = season,
            episode = episode,
            episodeTitle = null,
            position = 40L,
            duration = 100L,
            lastWatched = lastWatched
        )
    )
}
