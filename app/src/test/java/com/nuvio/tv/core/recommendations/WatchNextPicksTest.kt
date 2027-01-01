package com.nuvio.tv.core.recommendations

import android.app.Application
import android.content.Intent
import android.content.pm.PackageManager
import androidx.tvprovider.media.tv.WatchNextProgram
import com.nuvio.tv.core.artwork.ArtworkPickState
import com.nuvio.tv.core.artwork.ArtworkPicks
import com.nuvio.tv.domain.artwork.ArtworkType.BACKDROP
import com.nuvio.tv.domain.artwork.ArtworkType.LANDSCAPE
import com.nuvio.tv.domain.artwork.ArtworkType.POSTER
import com.nuvio.tv.domain.artwork.PosterImage
import com.nuvio.tv.domain.model.ContinueWatchingItem
import com.nuvio.tv.domain.model.WatchProgress
import com.nuvio.tv.ui.artwork.picksOf
import com.nuvio.tv.ui.artwork.tmdbPick
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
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
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Spec 224 S2: the viewer's picked picture in the launcher's row, the real program over a row kept in memory. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class WatchNextPicksTest {

    private val real = ProgramBuilder(RuntimeEnvironment.getApplication())

    /** The launcher's rows: what each shows, and its fingerprint. */
    private val pictures = mutableMapOf<String, String?>()
    private val links = mutableMapOf<String, Intent>()
    private val fingerprints = mutableMapOf<String, Long>()
    private var writes = 0
    private val programBuilder = mockk<ProgramBuilder> {
        every { buildWatchNextProgram(any(), any(), any()) } answers { real.buildWatchNextProgram(firstArg(), secondArg(), thirdArg()) }
        every { readWatchNextRows() } answers { fingerprints.mapValues { WatchNextRowState(it.value) } }
        every { removeWatchNextRows(any()) } answers {
            val matches = firstArg<(String) -> Boolean>()
            listOf(pictures, links, fingerprints).forEach { it.keys.removeAll(matches) }
        }
        every { upsertWatchNextProgram(any(), any(), any()) } answers {
            val program = firstArg<WatchNextProgram>()
            val id = secondArg<String>()
            writes++
            pictures[id] = program.posterArtUri?.buildUpon()?.clearQuery()?.build()?.toString()
            links[id] = Intent.parseUri(program.intentUri.toString(), Intent.URI_INTENT_SCHEME)
            fingerprints[id] = program.internalProviderFlag1
        }
    }
    private val profiles = (1..2).associateWith { MutableStateFlow(NONE.copy(profileId = it)) }
    private val asked = mutableListOf<Int>()

    private fun TestScope.manager(picksFor: (Int) -> Flow<ArtworkPicks> = { asked += it; profiles.getValue(it) }) = TvRecommendationManager(
        mockk { every { packageManager } returns mockk { every { hasSystemFeature(PackageManager.FEATURE_LEANBACK) } returns true } },
        programBuilder, backgroundScope, StandardTestDispatcher(testScheduler), picksFor
    )

    private fun TestScope.settle(manager: TvRecommendationManager, profileId: Int?, items: List<WatchProgress> = listOf(film)) {
        manager.publishContinueWatching(items.map { ContinueWatchingItem.InProgress(it) }, profileId)
        advanceTimeBy(WATCH_NEXT_SETTLE_MS + PICKS_WAIT_MS + 1)
        runCurrent()
    }

    private fun TestScope.leaveApp(manager: TvRecommendationManager) {
        manager.onAppBackgrounded()
        advanceTimeBy(PICKS_WAIT_MS + 1)
        runCurrent()
    }

    @Test
    fun `the landscape pick is shown, then the backdrop pick, then the title's own`() = runTest {
        val manager = manager()
        profiles.getValue(1).value = picksOf("tt1", mapOf(LANDSCAPE to tmdbPick("landscape1"), BACKDROP to tmdbPick("backdrop1"), POSTER to tmdbPick("poster12")))
        settle(manager, 1)
        assertEquals("https://image.tmdb.org/t/p/w1280/landscape1.jpg", pictures["wn_tt1"])
        profiles.getValue(1).value = picksOf("tt1", mapOf(BACKDROP to tmdbPick("backdrop1")))
        leaveApp(manager)
        assertEquals(PICK, pictures["wn_tt1"])
        profiles.getValue(1).value = NONE
        leaveApp(manager)
        assertEquals(OWN, pictures["wn_tt1"])
        assertEquals(3, writes)
        leaveApp(manager)
        assertEquals("an unchanged pick writes nothing", 3, writes)
    }

    @Test
    fun `the tap's link keeps the title's own addresses`() = runTest {
        profiles.getValue(1).value = picksOf("tt1", mapOf(BACKDROP to tmdbPick("backdrop1"), POSTER to tmdbPick("poster12")))
        settle(manager(), 1)
        val link = links.getValue("wn_tt1")
        assertEquals(PICK, pictures["wn_tt1"])
        assertEquals(OWN, link.getStringExtra("backdrop"))
        assertEquals(OWN_POSTER, link.getStringExtra("poster"))
        assertEquals(OWN_LOGO, link.getStringExtra("logo"))
        assertFalse("tmdb" in link.toUri(Intent.URI_INTENT_SCHEME))
    }

    @Test
    fun `nothing of a made landscape reaches the launcher`() = runTest {
        val manager = manager()
        val photo = PosterImage.photo("landscape-1-0123abcd-0123-0123-0123-0123456789ab")!!
        for (image in listOf(photo, PosterImage.ownPoster(OWN_POSTER))) {
            val made = mapOf(LANDSCAPE to image, POSTER to image)
            profiles.getValue(1).value = picksOf("tt1", mapOf(BACKDROP to tmdbPick("backdrop1")), made)
            settle(manager, 1)
            assertEquals(PICK, pictures["wn_tt1"])
            profiles.getValue(1).value = picksOf("tt1", emptyMap(), made)
            leaveApp(manager)
            assertEquals(OWN, pictures["wn_tt1"])
            assertFalse("nuvio-" in links.getValue("wn_tt1").toUri(Intent.URI_INTENT_SCHEME))
            manager.onContinueWatchingReset()
        }
    }

    @Test
    fun `one profile's list never shows another's picks`() = runTest {
        val manager = manager()
        profiles.getValue(1).value = picksOf("tt1", mapOf(BACKDROP to tmdbPick("backdrop1")))
        settle(manager, 1)
        assertEquals(PICK, pictures["wn_tt1"])
        manager.onContinueWatchingReset()
        settle(manager, 2)
        assertEquals(OWN, pictures["wn_tt1"])
        assertEquals(listOf(1, 2), asked)
        // A list whose profile is not known asks for nobody's.
        manager.onContinueWatchingReset()
        settle(manager, null)
        assertEquals(listOf(1, 2), asked)
    }

    @Test
    fun `a limit switched on takes the picked picture out`() = runTest {
        val manager = manager()
        profiles.getValue(1).value = picksOf("tt1", mapOf(BACKDROP to tmdbPick("backdrop1")))
        settle(manager, 1)
        profiles.getValue(1).value = ArtworkPicks(1, ArtworkPickState.Off, allowed = false)
        leaveApp(manager)
        assertEquals(OWN, pictures["wn_tt1"])
    }

    /** How a hidden title goes: Home's gate leaves it out of the list (`ContinueWatchingContentFilterGateTest`). */
    @Test
    fun `a title gone from Home's list leaves the launcher with its picked picture`() = runTest {
        val manager = manager()
        profiles.getValue(1).value = picksOf("tt1", mapOf(BACKDROP to tmdbPick("backdrop1")))
        val other = film.copy(contentId = "tt2", videoId = "tt2", name = "Tears of Steel")
        settle(manager, 1, listOf(film, other))
        assertEquals(mapOf("wn_tt1" to PICK, "wn_tt2" to OWN), pictures)
        settle(manager, 1, listOf(other))
        leaveApp(manager)
        assertEquals(mapOf<String, String?>("wn_tt2" to OWN), pictures)
    }

    @Test
    fun `picks read late are waited for, picks never read are not`() = runTest {
        val picks = picksOf("tt1", mapOf(BACKDROP to tmdbPick("backdrop1")))
        settle(manager { flow { emit(NONE.copy(state = ArtworkPickState.Waiting)); delay(PICKS_WAIT_MS / 2); emit(picks) } }, 1)
        assertEquals(PICK, pictures["wn_tt1"])
        settle(manager { MutableStateFlow(ArtworkPicks.NotRead) }, 1)
        assertEquals(OWN, pictures["wn_tt1"])
    }

    @Test
    fun `a profile switched while the picks are read writes nothing of the old list`() = runTest {
        val manager = manager { flow { delay(PICKS_WAIT_MS / 2); emit(NONE) } }
        manager.publishContinueWatching(listOf(ContinueWatchingItem.InProgress(film)), 1)
        advanceTimeBy(WATCH_NEXT_SETTLE_MS + PICKS_WAIT_MS / 4)
        manager.onContinueWatchingReset()
        advanceTimeBy(PICKS_WAIT_MS * 2)
        runCurrent()
        assertTrue(pictures.isEmpty())
    }

    @Test
    fun `another profile's list published while the picks are read is not written with them`() = runTest {
        val late = picksOf("tt1", mapOf(BACKDROP to tmdbPick("backdrop1")))
        val manager = manager { flow { delay(PICKS_WAIT_MS / 2); emit(late) } }
        manager.publishContinueWatching(listOf(ContinueWatchingItem.InProgress(film)), 1)
        advanceTimeBy(WATCH_NEXT_SETTLE_MS + PICKS_WAIT_MS / 4)
        manager.publishContinueWatching(listOf(ContinueWatchingItem.InProgress(film)), 2)
        advanceTimeBy(PICKS_WAIT_MS * 2)
        runCurrent()
        assertTrue(pictures.isEmpty())
    }

    @Test
    fun `a play's own write shows the picks of the profile the player opened under`() = runTest {
        val manager = manager()
        profiles.getValue(1).value = picksOf("tt1", mapOf(BACKDROP to tmdbPick("backdrop1")))
        manager.updateSingleWatchNextProgram(film)
        assertEquals("no player told whose", OWN, pictures["wn_tt1"])
        manager.onPlayerOpened(1)
        manager.updateSingleWatchNextProgram(film)
        assertEquals("the same place in the film, another picture", PICK, pictures["wn_tt1"])
        manager.updateSingleWatchNextProgram(film)
        assertEquals(2, writes)
        assertEquals(OWN, links.getValue("wn_tt1").getStringExtra("backdrop"))
        manager.onPlayerOpened(2)
        manager.updateSingleWatchNextProgram(film)
        assertEquals(OWN, pictures["wn_tt1"])
    }

    @Test
    fun `an episode shows its show's pick`() = runTest {
        profiles.getValue(1).value = picksOf("tt1", mapOf(BACKDROP to tmdbPick("backdrop1")))
        settle(manager(), 1, listOf(film.copy(contentType = "series", videoId = "tt1:1:2", season = 1, episode = 2)))
        assertEquals(PICK, pictures["wn_tt1_s1e2"])
    }

    @Test
    fun `the fingerprint counts the picked picture`() {
        assertNotEquals(watchNextFingerprint(film), watchNextFingerprint(film, pickedArt = PICK))
    }

    private companion object {
        val NONE = ArtworkPicks(1, ArtworkPickState.NoPicks, allowed = true)
        const val OWN = "https://addon.example/b.jpg"
        const val OWN_POSTER = "https://addon.example/p.jpg"
        const val OWN_LOGO = "https://addon.example/l.png"
        const val PICK = "https://image.tmdb.org/t/p/w1280/backdrop1.jpg"
        val film = WatchProgress(
            contentId = "tt1", contentType = "movie", name = "Sintel", poster = OWN_POSTER, backdrop = OWN, logo = OWN_LOGO,
            videoId = "tt1", season = null, episode = null, episodeTitle = null, position = 10_000L, duration = 60_000L, lastWatched = 1_000L
        )
    }
}
