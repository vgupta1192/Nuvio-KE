package com.nuvio.tv.data.wetrakr

import com.nuvio.tv.core.tracking.TrackingAccount
import com.nuvio.tv.core.tracking.TrackingEpisode
import com.nuvio.tv.core.tracking.TrackingExternalIds
import com.nuvio.tv.core.tracking.TrackingHistoryItem
import com.nuvio.tv.core.tracking.TrackingMediaKind
import com.nuvio.tv.core.tracking.TrackingMediaReference
import com.nuvio.tv.core.tracking.TrackingProviderId
import com.nuvio.tv.core.tracking.TrackingScrobbleAction
import com.nuvio.tv.core.tracking.TrackingScrobbleEvent
import com.nuvio.tv.data.simkl.FakeClock
import com.nuvio.tv.data.simkl.accountStore
import com.nuvio.tv.data.simkl.assertFailsSuspend
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Spec 166 W1d: watched marks, scrobbles and Continue Watching removals as WeTrakr is sent them. */
class WeTrakrWritesTest {
    @get:Rule val folder = TemporaryFolder()

    private val engine = FakeWeTrakrEngine()
    private val clock = FakeClock()
    private val client = weTrakrClient(engine, clock)
    private val accounts = accountStore()
    private val quota = WeTrakrQuota { clock.now }
    private val session = WeTrakrSession(client, WeTrakrTokens(client, accounts, quota) { clock.now }, quota)
    private val refused = mutableListOf<Int>()
    private val pending by lazy { WeTrakrPendingMarks(folder.root.resolve("wetrakr_sync"), Dispatchers.Unconfined) }
    private val writer by lazy { WeTrakrHistoryWriter(session, pending, nowEpochMs = { clock.now }, logRefused = { refused += it }) }
    private val scrobbler by lazy { WeTrakrScrobbler(session, writer, "1.3.0-ke100") }

    private val matrix = TrackingMediaReference(TrackingMediaKind.MOVIE, "The Matrix", 1999, TrackingExternalIds(imdb = "tt0133093", tmdb = 603))
    private fun got(season: Int?, number: Int) = TrackingMediaReference(
        TrackingMediaKind.SHOW, "Game of Thrones", 2011, TrackingExternalIds(imdb = "tt0944947"), TrackingEpisode(season, number)
    )

    private suspend fun signedIn() =
        accounts.save(1, TrackingProviderId.WETRAKR, TrackingAccount("at", "rt", clock.now + 7 * DAY_MS, "arshad"))

    private fun json(text: String?): JsonElement = Json.parseToJsonElement(checkNotNull(text))

    @Test
    fun `a mark goes to sync tracking as watched, nested by show and season, with its date and no rewatch`() = runTest {
        signedIn()
        engine.reply(201, """{"added":{"total":3}}""")

        val result = writer.addToHistory(
            1,
            listOf(TrackingHistoryItem(matrix, WATCHED_AT), TrackingHistoryItem(got(1, 2), WATCHED_AT), TrackingHistoryItem(got(1, 3), null))
        )

        val sent = engine.calls.single()
        assertEquals("/sync/tracking", sent.path)
        assertTrue(sent.headers.containsKey("Idempotency-Key"))
        assertEquals(
            json(
                """{"movies":[{"ids":{"imdb":"tt0133093","tmdb":603},"status":"watched","tracked_at":"2025-11-17T05:21:03Z"}],
                "shows":[{"ids":{"imdb":"tt0944947"},"status":"watched","seasons":[{"number":1,"episodes":[
                {"number":2,"tracked_at":"2025-11-17T05:21:03Z"},{"number":3}]}]}],"allow_rewatch":false}"""
            ),
            json(sent.body)
        )
        assertEquals(3, result.attemptedCount)
        assertEquals(0, result.notFoundCount)
    }

    @Test
    fun `an unmark removes every play with remove all, without dates`() = runTest {
        signedIn()
        engine.reply(200, "{}")

        writer.removeFromHistory(1, listOf(got(2, 5)))

        val sent = engine.calls.single()
        assertEquals("/sync/tracking/remove/all", sent.path)
        assertEquals(
            json("""{"shows":[{"ids":{"imdb":"tt0944947"},"status":"watched","seasons":[{"number":2,"episodes":[{"number":5}]}]}]}"""),
            json(sent.body)
        )
    }

    @Test
    fun `titles WeTrakr cannot be sent and titles it did not find count as not found`() = runTest {
        signedIn()
        engine.reply(201, """{"notFound":{"shows":[{"ids":{"imdb":"tt0944947"},"seasons":[{"number":1,"episodes":[{"number":2},{"number":3}]}]}]}}""")
        val kitsuOnly = TrackingMediaReference(TrackingMediaKind.ANIME, ids = TrackingExternalIds(kitsu = 1376), episode = TrackingEpisode(1, 1))
        val noSeason = got(null, 4)

        val result = writer.addToHistory(1, listOf(got(1, 2), got(1, 3), kitsuOnly, noSeason).map { TrackingHistoryItem(it) })

        assertEquals(4, result.attemptedCount)
        assertEquals(4, result.notFoundCount)
        assertEquals(1, engine.calls.size)
    }

    @Test
    fun `nothing WeTrakr can take sends nothing`() = runTest {
        signedIn()
        val result = writer.removeFromHistory(1, listOf(TrackingMediaReference(TrackingMediaKind.SHOW, ids = TrackingExternalIds(imdb = "tt0944947"))))
        assertTrue(engine.calls.isEmpty())
        assertEquals(1, result.notFoundCount)
    }

    @Test
    fun `a scrobble carries the title, the episode, the progress and min_progress 90`() = runTest {
        signedIn()
        engine.reply(201, "{}")

        scrobbler.scrobble(1, TrackingScrobbleAction.STOP, TrackingScrobbleEvent(got(1, 2), 91.256))

        val sent = engine.calls.single()
        assertEquals("/scrobble/stop", sent.path)
        assertEquals("90", sent.query("min_progress"))
        assertEquals(
            json(
                """{"show":{"ids":{"imdb":"tt0944947"},"title":"Game of Thrones","year":2011},"episode":{"season":1,"number":2},
                "progress":91.26,"app_version":"1.3.0-ke100"}"""
            ),
            json(sent.body)
        )
    }

    @Test
    fun `a title WeTrakr cannot resolve is not a failure, any other refusal is`() = runTest {
        signedIn()
        engine.reply(404, """{"error":"NOT_FOUND"}""")
        scrobbler.scrobble(1, TrackingScrobbleAction.START, TrackingScrobbleEvent(matrix, 0.0))

        engine.reply(400, """{"error":"BAD_REQUEST"}""")
        assertFailsSuspend<WeTrakrApiException> { scrobbler.scrobble(1, TrackingScrobbleAction.PAUSE, TrackingScrobbleEvent(matrix, 12.0)) }
        assertEquals(listOf("/scrobble/start", "/scrobble/pause"), engine.calls.map { it.path })
    }

    @Test
    fun `a whole series or an unsendable title is never scrobbled`() = runTest {
        signedIn()
        scrobbler.scrobble(1, TrackingScrobbleAction.START, TrackingScrobbleEvent(TrackingMediaReference(TrackingMediaKind.SHOW, ids = TrackingExternalIds(imdb = "tt0944947")), 1.0))
        scrobbler.scrobble(1, TrackingScrobbleAction.START, TrackingScrobbleEvent(matrix.copy(ids = TrackingExternalIds(kitsu = 1)), 1.0))
        assertTrue(engine.calls.isEmpty())
    }

    @Test
    fun `continue watching remove cancels the title's sessions read fresh, always with a body, then drops them`() = runTest {
        signedIn()
        val store = WeTrakrSyncStore(folder.root, Dispatchers.Unconfined)
        val sync = WeTrakrSync(session, store, accounts) { clock.now }
        val held = WeTrakrPlaying(
            ids = WeTrakrIds(wetrakr = 901), show = WeTrakrShowRef(WeTrakrIds(wetrakr = 22, imdb = "tt0944947")), season = 1, number = 2, progressPercent = 30.0
        )
        val other = WeTrakrPlaying(ids = WeTrakrIds(wetrakr = 11, imdb = "tt0133093"), progressPercent = 20.0)
        store.saveIf(1, store.generation(1), WeTrakrSnapshot(journalMark = "2026-11-01T00:00:00Z", playing = listOf(held, other)))
        engine.reply(
            200,
            """[{"id":901,"season_number":1,"number":2,"show":{"id":22,"title":"Game of Thrones","ids":{"imdb":"tt0944947"}},
            "playback":{"status":"paused","progress_percent":30}},
            {"id":902,"season_number":1,"number":3,"show":{"id":22,"ids":{"imdb":"tt0944947"}},"playback":{"progress_percent":10}}]"""
        )
        engine.reply(200, """{"action":"cancel"}""")
        engine.reply(404, """{"error":"NOT_FOUND"}""")

        sync.removePlayback(1, "tt0944947", null, null)

        assertEquals(
            // The snapshot knows the title is a show: the films list is not read.
            listOf("/sync/tracking/playing/episodes", "/scrobble/playing", "/scrobble/playing"),
            engine.calls.map { it.path }
        )
        val cancels = engine.calls.filter { it.method == WeTrakrHttpMethod.DELETE }
        assertEquals(
            json("""{"show":{"ids":{"imdb":"tt0944947"}},"episode":{"season":1,"number":2}}"""),
            json(cancels.first().body)
        )
        assertEquals(listOf(other), store.get(1)?.playing)
    }

    @Test
    fun `removing one episode reads only the episodes list and touches no other episode`() = runTest {
        signedIn()
        val sync = WeTrakrSync(session, WeTrakrSyncStore(folder.root, Dispatchers.Unconfined), accounts) { clock.now }
        engine.reply(
            200,
            """[{"id":902,"season_number":1,"number":3,"show":{"id":22,"ids":{"imdb":"tt0944947"}},"playback":{"progress_percent":10}}]"""
        )

        sync.removePlayback(1, "tt0944947", 1, 2)

        assertEquals(listOf("/sync/tracking/playing/episodes"), engine.calls.map { it.path })
    }

    @Test
    fun `a TMDB-named film's removal reads only the films list and matches a fresh row by its WeTrakr id`() = runTest {
        signedIn()
        val store = WeTrakrSyncStore(folder.root, Dispatchers.Unconfined)
        val sync = WeTrakrSync(session, store, accounts) { clock.now }
        // The list row gave the film its TMDB id; the fresh playing row carries only IMDb.
        val film = WeTrakrIds(wetrakr = 11, tmdb = 550)
        store.saveIf(
            1, store.generation(1),
            WeTrakrSnapshot(
                journalMark = "2026-11-01T00:00:00Z",
                lists = mapOf(WeTrakrStatus.PLANNING to listOf(WeTrakrListEntry(WeTrakrMediaType.MOVIE, film, "Fight Club"))),
                playing = listOf(WeTrakrPlaying(ids = WeTrakrIds(wetrakr = 11), progressPercent = 20.0))
            )
        )
        engine.reply(200, """[{"id":11,"ids":{"imdb":"tt0137523"},"playback":{"progress_percent":20}}]""")
        engine.reply(200, """{"action":"cancel"}""")

        sync.removePlayback(1, "tmdb:550", null, null)

        assertEquals(listOf("/sync/tracking/playing/movies", "/scrobble/playing"), engine.calls.map { it.path })
        assertEquals(json("""{"movie":{"ids":{"imdb":"tt0137523"}}}"""), json(engine.calls.last().body))
        assertTrue(store.get(1)?.playing.orEmpty().isEmpty())
    }

    @Test
    fun `a session without external ids is never cancelled bodiless`() {
        assertNull(weTrakrCancelBody(WeTrakrPlaying(ids = WeTrakrIds(wetrakr = 5), progressPercent = 10.0)))
    }

    @Test
    fun `a mark refused for a spent day is kept and replayed later with the time of the mark`() = runTest {
        signedIn()
        engine.reply(429, """{"error":"QUOTA_EXCEEDED"}""", mapOf("X-Quota-Reset" to "60"))

        val result = writer.addToHistory(1, listOf(TrackingHistoryItem(matrix, WATCHED_AT)))

        assertEquals(0, result.notFoundCount)
        val kept = pending.get(1).single()
        assertEquals(WeTrakrPendingOp.ADD, kept.op)
        assertEquals(WATCHED_AT, kept.watchedAtEpochMs)

        // While paused the replay sends nothing and keeps the mark.
        assertFailsSuspend<WeTrakrPausedException> { writer.replayPending(1) }
        assertEquals(1, engine.calls.size)

        clock.now += 61_000L
        engine.reply(201, "{}")
        writer.replayPending(1)
        assertEquals("/sync/tracking", engine.calls.last().path)
        assertEquals(
            json("""{"movies":[{"ids":{"imdb":"tt0133093","tmdb":603},"status":"watched","tracked_at":"2025-11-17T05:21:03Z"}],"allow_rewatch":false}"""),
            json(engine.calls.last().body)
        )
        assertTrue(pending.get(1).isEmpty())
    }

    @Test
    fun `a later unmark of the same title replaces the kept mark, so only the last word is sent`() = runTest {
        signedIn()
        engine.reply(423, """{"error":"KEY_SUSPENDED"}""")
        writer.addToHistory(1, listOf(TrackingHistoryItem(got(1, 2))))
        // The key stays off: the unmark is kept too, without a call.
        writer.removeFromHistory(1, listOf(got(1, 2)))

        assertEquals(listOf(WeTrakrPendingOp.REMOVE), pending.get(1).map { it.op })
        assertEquals(1, engine.calls.size)
    }

    @Test
    fun `a live write drops the opposite kept mark before it goes`() = runTest {
        signedIn()
        pending.add(1, listOf(WeTrakrTarget(WeTrakrIds(imdb = "tt0944947"), null, null, 1, 2).toPendingMark(WeTrakrPendingOp.ADD, WATCHED_AT, false)))
        engine.reply(200, "{}")

        writer.removeFromHistory(1, listOf(got(1, 2)))

        assertTrue(pending.get(1).isEmpty())
        assertEquals("/sync/tracking/remove/all", engine.calls.single().path)
    }

    private fun anime(ids: TrackingExternalIds, season: Int?, number: Int, videoId: String? = null) = TrackingMediaReference(
        TrackingMediaKind.ANIME, "Attack on Titan", 2017, ids, TrackingEpisode(season, number),
        videoId?.let { com.nuvio.tv.core.tracking.TrackingCatalogReference("kitsu:8671", "series", it) }
    )

    @Test
    fun `an anime-only episode's finished play is scrobbled with only its entry id and the entry's own number (D10, D11)`() = runTest {
        signedIn()
        engine.reply(201, "{}")
        engine.reply(201, "{}")
        val entry = anime(TrackingExternalIds(mal = 25777, kitsu = 8671), 2, 3, "mal:25777:3")

        // A start, a pause or an unfinished stop sends nothing: its resume point stays local.
        scrobbler.scrobble(1, TrackingScrobbleAction.START, TrackingScrobbleEvent(entry, 0.0))
        scrobbler.scrobble(1, TrackingScrobbleAction.PAUSE, TrackingScrobbleEvent(entry, 40.0))
        scrobbler.scrobble(1, TrackingScrobbleAction.STOP, TrackingScrobbleEvent(entry, 89.0))
        assertTrue(engine.calls.isEmpty())

        // Per-entry video id: that entry and its number, whatever the reference's season says. Counted as a send: a Library
        // write deciding meanwhile decides again (W2a).
        val sends = writer.sendCount()
        scrobbler.scrobble(1, TrackingScrobbleAction.STOP, TrackingScrobbleEvent(entry, 95.0))
        assertEquals(sends + 1, writer.sendCount())
        // Named only by a Kitsu id: its own episode number.
        scrobbler.scrobble(1, TrackingScrobbleAction.STOP, TrackingScrobbleEvent(anime(TrackingExternalIds(kitsu = 8671), 1, 5), 90.0))

        assertEquals(
            json("""{"show":{"ids":{"myanimelist":25777},"title":"Attack on Titan","year":2017},"episode":{"number":3},
                "progress":95.0,"app_version":"1.3.0-ke100"}"""),
            json(engine.calls[0].body)
        )
        assertEquals(
            json("""{"show":{"ids":{"kitsu":8671},"title":"Attack on Titan","year":2017},"episode":{"number":5},
                "progress":90.0,"app_version":"1.3.0-ke100"}"""),
            json(engine.calls[1].body)
        )
        assertEquals(listOf("/scrobble/stop", "/scrobble/stop"), engine.calls.map { it.path })
        assertEquals("90", engine.calls[0].query("min_progress"))
    }

    @Test
    fun `an anime episode with a show-wide id keeps the show's numbering, others with no entry are never scrobbled`() = runTest {
        signedIn()
        engine.reply(201, "{}")
        scrobbler.scrobble(1, TrackingScrobbleAction.START, TrackingScrobbleEvent(anime(TrackingExternalIds(tvdb = "267440", mal = 25777), 2, 3), 0.0))
        assertEquals(json("""{"ids":{"tvdb":267440},"title":"Attack on Titan","year":2017}"""), (json(engine.calls.single().body) as kotlinx.serialization.json.JsonObject)["show"])

        // An IMDb parent with a per-entry video id: WeTrakr resolves by the show-wide id first, so the show's numbering
        // goes (Simkl deliberately sends the entry here; the two trackers differ on purpose).
        engine.reply(201, "{}")
        scrobbler.scrobble(1, TrackingScrobbleAction.START, TrackingScrobbleEvent(anime(TrackingExternalIds(imdb = "tt2560140", mal = 25777), 2, 3, "mal:25777:3"), 0.0))
        val sent = json(engine.calls.last().body) as kotlinx.serialization.json.JsonObject
        assertEquals(json("""{"ids":{"imdb":"tt2560140"},"title":"Attack on Titan","year":2017}"""), sent["show"])
        assertEquals(json("""{"season":2,"number":3}"""), sent["episode"])

        // AniList entry, a special with no per-entry video id, episode 0 of an entry: nothing sent, even finished.
        scrobbler.scrobble(1, TrackingScrobbleAction.STOP, TrackingScrobbleEvent(anime(TrackingExternalIds(anilist = 20958), 1, 3), 95.0))
        scrobbler.scrobble(1, TrackingScrobbleAction.STOP, TrackingScrobbleEvent(anime(TrackingExternalIds(mal = 25777), 0, 1), 95.0))
        scrobbler.scrobble(1, TrackingScrobbleAction.STOP, TrackingScrobbleEvent(anime(TrackingExternalIds(mal = 25777), 1, 0, "mal:25777:0"), 95.0))
        assertEquals(2, engine.calls.size)
    }

    @Test
    fun `an anime episode's watching stop is sent, dropped while paused and never kept, and its marks stay unsent`() = runTest {
        signedIn()
        val episode = anime(TrackingExternalIds(mal = 25777), 1, 3, "mal:25777:3")
        engine.reply(201, "{}")
        scrobbler.scrobble(1, TrackingScrobbleAction.STOP, TrackingScrobbleEvent(episode, 95.0))
        assertEquals("/scrobble/stop", engine.calls.single().path)

        engine.reply(429, """{"error":"APP_USER_QUOTA_EXCEEDED"}""", mapOf("X-Quota-Reset" to "60"))
        scrobbler.scrobble(1, TrackingScrobbleAction.STOP, TrackingScrobbleEvent(episode, 95.0))
        assertTrue(pending.get(1).isEmpty())

        // Paused now: marks of the title are counted not found, never kept, never sent.
        val calls = engine.calls.size
        assertEquals(1, writer.addToHistory(1, listOf(TrackingHistoryItem(episode, clock.now))).notFoundCount)
        assertEquals(1, writer.removeFromHistory(1, listOf(episode)).notFoundCount)
        assertTrue(pending.get(1).isEmpty())
        assertEquals(calls, engine.calls.size)
    }

    @Test
    fun `a watching stop while paused becomes a kept real play, replayed with allow_rewatch true`() = runTest {
        signedIn()
        engine.reply(429, """{"error":"APP_USER_QUOTA_EXCEEDED"}""", mapOf("X-Quota-Reset" to "60"))
        scrobbler.scrobble(1, TrackingScrobbleAction.STOP, TrackingScrobbleEvent(matrix, 95.0))

        val kept = pending.get(1).single()
        assertTrue(kept.allowRewatch)
        assertEquals(clock.now, kept.watchedAtEpochMs)

        // A start or pause while paused is dropped, never kept or thrown.
        scrobbler.scrobble(1, TrackingScrobbleAction.START, TrackingScrobbleEvent(got(1, 3), 0.0))
        assertEquals(1, pending.get(1).size)

        clock.now += 61_000L
        engine.reply(201, "{}")
        writer.replayPending(1)
        assertEquals(true, (json(engine.calls.last().body) as kotlinx.serialization.json.JsonObject)["allow_rewatch"].toString().toBoolean())
    }

    @Test
    fun `a mark kept by TMDB and an unmark by IMDb of the same film meet, so the stale mark is never replayed`() = runTest {
        signedIn()
        pending.add(1, listOf(WeTrakrTarget(WeTrakrIds(tmdb = 603), null, null, null, null).toPendingMark(WeTrakrPendingOp.ADD, WATCHED_AT, false)))
        engine.reply(200, "{}")

        writer.removeFromHistory(1, listOf(matrix))

        assertTrue(pending.get(1).isEmpty())
    }

    @Test
    fun `a mark by hand never replaces a kept real play of the same episode`() = runTest {
        signedIn()
        val episode = WeTrakrTarget(WeTrakrIds(imdb = "tt0944947"), null, null, 1, 2)
        pending.add(1, listOf(episode.toPendingMark(WeTrakrPendingOp.ADD, WATCHED_AT, allowRewatch = true)))

        // Kept beside it while paused: the hand mark is dropped, the real play stays.
        pending.add(1, listOf(episode.toPendingMark(WeTrakrPendingOp.ADD, WATCHED_AT + 1, allowRewatch = false)))
        assertEquals(listOf(true), pending.get(1).map { it.allowRewatch })

        // Sent live: the real play stays kept to be replayed.
        engine.reply(201, "{}")
        writer.addToHistory(1, listOf(TrackingHistoryItem(got(1, 2))))
        assertEquals(listOf(true), pending.get(1).map { it.allowRewatch })
    }

    @Test
    fun `a pause on a later chunk keeps only the unsent chunk`() = runTest {
        signedIn()
        val films = (1..1_001).map { n ->
            TrackingHistoryItem(TrackingMediaReference(TrackingMediaKind.MOVIE, ids = TrackingExternalIds(tmdb = n.toLong())), WATCHED_AT)
        }
        engine.reply(201, "{}")
        engine.reply(429, """{"error":"QUOTA_EXCEEDED"}""", mapOf("X-Quota-Reset" to "60"))

        writer.addToHistory(1, films)

        assertEquals(listOf(1_001L), pending.get(1).map { it.ids.tmdb })
        assertEquals(2, engine.calls.size)
    }

    @Test
    fun `a batch refused for good is dropped and logged, a failing one is kept and thrown`() = runTest {
        signedIn()
        pending.add(1, listOf(WeTrakrTarget(WeTrakrIds(imdb = "tt0133093"), null, null, null, null).toPendingMark(WeTrakrPendingOp.ADD, WATCHED_AT, false)))
        repeat(3) { engine.reply(503, "{}") }
        assertFailsSuspend<WeTrakrApiException> { writer.replayPending(1) }
        assertEquals(1, pending.get(1).size)

        engine.reply(400, """{"error":"VALIDATION_ERROR"}""")
        writer.replayPending(1)
        assertTrue(pending.get(1).isEmpty())
        assertEquals(listOf(1), refused)
    }

    @Test
    fun `kept marks survive a restart, the last of a key wins and the cap drops the oldest`() = runTest {
        val dir = folder.root.resolve("caps")
        val dropped = mutableListOf<Int>()
        val first = WeTrakrPendingMarks(dir, Dispatchers.Unconfined) { dropped += it }
        val marks = (1..WeTrakrPendingMarks.CAP + 2).map { n ->
            WeTrakrTarget(WeTrakrIds(tmdb = n.toLong()), null, null, null, null).toPendingMark(WeTrakrPendingOp.ADD, WATCHED_AT, false)
        }
        first.add(1, marks)
        first.add(1, listOf(marks.last().copy(op = WeTrakrPendingOp.REMOVE, watchedAtEpochMs = null)))

        val reread = WeTrakrPendingMarks(dir, Dispatchers.Unconfined).get(1)
        assertEquals(WeTrakrPendingMarks.CAP, reread.size)
        assertEquals(listOf(2), dropped)
        assertEquals(WeTrakrPendingOp.REMOVE, reread.last().op)
        assertEquals(3L, reread.first().ids.tmdb)
    }

    @Test
    fun `not found counts read either spelling and a broken reply as none`() {
        assertEquals(2, weTrakrNotFoundCount("""{"not_found":{"movies":[{"ids":{"imdb":"tt1"}},{"ids":{"tmdb":2}}]}}"""))
        assertEquals(0, weTrakrNotFoundCount("not json"))
        assertEquals(0, weTrakrNotFoundCount("""{"added":{"total":1}}"""))
    }

    private companion object {
        const val DAY_MS = 24L * 60 * 60_000L
        const val WATCHED_AT = 1_763_356_863_000L
    }
}
