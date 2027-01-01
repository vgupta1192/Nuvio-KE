package com.nuvio.tv.core.artwork

import coil3.network.HttpException
import coil3.network.NetworkResponse
import com.nuvio.tv.domain.artwork.ArtworkPick
import com.nuvio.tv.domain.artwork.ArtworkType
import com.nuvio.tv.domain.artwork.ArtworkType.BACKDROP
import com.nuvio.tv.domain.artwork.ArtworkType.LANDSCAPE
import com.nuvio.tv.domain.artwork.ArtworkType.POSTER
import com.nuvio.tv.domain.artwork.PosterImage
import com.nuvio.tv.ui.artwork.picksOf
import com.nuvio.tv.ui.artwork.tmdbPick
import java.io.IOException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/** Spec 224 D3, D4: what the launcher and remotes are given, and that nothing of a made poster is. */
@OptIn(ExperimentalCoroutinesApi::class)
class OutsideArtworkTest {

    private val failures = ArtworkPickFailureMemory()
    private val wide = listOf(LANDSCAPE, BACKDROP)

    private fun ArtworkPicks.address(vararg types: ArtworkType) =
        addressForOtherApps(setOf(ID), types.toList(), failures)

    @Test
    fun `the first type with a pick wins`() {
        val picks = picksOf(ID, mapOf(LANDSCAPE to tmdbPick("landscape1"), BACKDROP to tmdbPick("backdrop1")))
        assertEquals("https://image.tmdb.org/t/p/w1280/landscape1.jpg", picks.address(LANDSCAPE, BACKDROP))
        assertEquals("https://image.tmdb.org/t/p/w1280/backdrop1.jpg", picks.address(BACKDROP))
        assertNull(picks.address(POSTER))
        assertNull(picks.addressForOtherApps(setOf("tt2"), wide, failures))
    }

    @Test
    fun `a made poster leaves the turn to the pick under it, else to Automatic`() {
        val photo = PosterImage.photo(PHOTO)!!
        val own = PosterImage.ownPoster("https://addon.example/SECRET/p.jpg")
        for (image in listOf(photo, own, PosterImage.colour(1)!!)) {
            val made = mapOf(POSTER to image, LANDSCAPE to image)
            val alone = picksOf(ID, emptyMap(), made)
            assertNotNull(alone.madeFor(setOf(ID), LANDSCAPE))
            assertNull(alone.address(LANDSCAPE, BACKDROP))
            assertNull(alone.address(POSTER))
            val over = picksOf(ID, mapOf(POSTER to tmdbPick("poster12"), BACKDROP to tmdbPick("backdrop1")), made)
            assertEquals("https://image.tmdb.org/t/p/w500/poster12.jpg", over.address(POSTER))
            assertEquals("https://image.tmdb.org/t/p/w1280/backdrop1.jpg", over.address(LANDSCAPE, BACKDROP))
        }
    }

    @Test
    fun `the title's own image and a dead pick leave the turn to the next`() {
        val picks = picksOf(ID, mapOf(LANDSCAPE to ArtworkPick.Own, BACKDROP to tmdbPick("backdrop1")))
        assertEquals("https://image.tmdb.org/t/p/w1280/backdrop1.jpg", picks.address(LANDSCAPE, BACKDROP))
        val address = "https://image.tmdb.org/t/p/w1280/backdrop1.jpg"
        failures.record(address, IOException())
        assertEquals("a failure of the moment is no reason", address, picks.address(LANDSCAPE, BACKDROP))
        failures.record(address, HttpException(NetworkResponse(code = 404)))
        assertNull(picks.address(LANDSCAPE, BACKDROP))
    }

    @Test
    fun `a limited profile, or one not read, gives nothing`() {
        for (state in listOf(ArtworkPickState.Off, ArtworkPickState.NotRead, ArtworkPickState.Waiting, ArtworkPickState.NoPicks)) {
            assertNull(ArtworkPicks(1, state, allowed = false).addressForOtherApps(setOf(ID), wide, failures))
        }
    }

    @Test
    fun `the session follows the picks of the profile playback began under, and drops them under a limit`() = runTest {
        val profiles = mapOf(
            1 to MutableStateFlow(picksOf(ID, mapOf(POSTER to tmdbPick("poster12"), BACKDROP to tmdbPick("backdrop1")))),
            2 to MutableStateFlow(picksOf(ID, mapOf(POSTER to tmdbPick("otherone")), profileId = 2))
        )
        val shown = mutableListOf<String?>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            sessionPosterOf(1, setOf(ID), profiles::getValue, failures).collect(shown::add)
        }
        profiles.getValue(2).value = picksOf(ID, mapOf(POSTER to tmdbPick("another1")), profileId = 2)
        profiles.getValue(1).value = ArtworkPicks(1, ArtworkPickState.Off, allowed = false)
        assertEquals(listOf("https://image.tmdb.org/t/p/w500/poster12.jpg", null), shown)
        assertEquals(listOf(null), sessionPosterOf(null, setOf(ID), { error("no profile is known") }, failures).toList())
    }

    private companion object {
        const val ID = "tt1"
        const val PHOTO = "poster-1-0123abcd-0123-0123-0123-0123456789ab"
    }
}
