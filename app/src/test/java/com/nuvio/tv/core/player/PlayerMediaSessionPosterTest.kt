package com.nuvio.tv.core.player

import android.app.Application
import android.net.Uri
import android.util.Log
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.exoplayer.ExoPlayer
import com.nuvio.tv.core.artwork.addressForOtherApps
import com.nuvio.tv.domain.artwork.ArtworkType
import com.nuvio.tv.domain.artwork.PosterImage
import com.nuvio.tv.ui.artwork.picksOf
import com.nuvio.tv.ui.artwork.tmdbPick
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Spec 224 S1: the poster the viewer picked in the media session. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PlayerMediaSessionPosterTest {

    private val state = MutableStateFlow(PlayerUiState(title = "Sintel", contentType = "movie"))
    private var playing = MediaItem.Builder().setUri("https://video.example/sintel.mkv").setMediaId("sintel.mkv").build()
    private val replaced = mutableListOf<MediaItem>()
    private val logged = mutableListOf<String>()
    private val player = mockk<ExoPlayer>(relaxed = true) {
        every { currentMediaItem } answers { replaced.lastOrNull() ?: playing }
        every { replaceMediaItem(any(), capture(replaced)) } returns Unit
    }
    private var ownPoster: String? = OWN
    private val controller = mockk<PlayerRuntimeController>(relaxed = true) {
        every { _uiState } returns state
        every { _exoPlayer } returns player
        every { contentType } returns "movie"
        every { poster } answers { ownPoster }
        every { backdrop } returns BACKDROP
        every { currentFilename } returns "sintel.mkv"
    }

    @Before
    fun setUp() {
        mockkStatic(Log::class)
        every { Log.d(any(), capture(logged)) } returns 0
    }

    @After
    fun tearDown() {
        clearMocks(player, controller)
        unmockkStatic(Log::class)
    }

    private fun artwork() = controller.buildMediaSessionMetadata().artworkUri?.toString()

    @Test
    fun `the picked poster comes before the title's own, which returns when the pick goes`() {
        assertEquals(OWN, artwork())
        controller.showPickedPoster(PICK)
        assertEquals(PICK, artwork())
        controller.showPickedPoster(null)
        assertEquals(OWN, artwork())
        ownPoster = null
        assertEquals(BACKDROP, artwork())
    }

    @Test
    fun `a pick that arrives during play reaches the session once and leaves the video alone`() {
        controller.showPickedPoster(PICK)
        controller.showPickedPoster(PICK)
        assertEquals(PICK, replaced.single().mediaMetadata.artworkUri.toString())
    }

    @Test
    fun `every kind of source the player builds takes the picked poster in place`() {
        // Media3 swaps the item inside the playing source only when the source says it can; else it would load again.
        val context = RuntimeEnvironment.getApplication()
        val subtitle = MediaItem.SubtitleConfiguration.Builder(Uri.parse("https://subs.example/a.srt"))
            .setMimeType(MimeTypes.APPLICATION_SUBRIP).build()
        for (url in listOf("https://video.example/sintel.mkv", "https://video.example/live/master.m3u8", "https://video.example/a.mpd")) {
            for (subtitles in listOf(emptyList(), listOf(subtitle))) {
                val source = PlayerMediaSourceFactory(context)
                    .createMediaSource(context, url, emptyMap(), subtitles, audioDelayUsProvider = { 0L })
                replaced.clear()
                playing = source.mediaItem
                state.value = state.value.copy(pickedPoster = null)
                controller.showPickedPoster(PICK)
                val updated = replaced.single()
                assertEquals(PICK, updated.mediaMetadata.artworkUri.toString())
                assertTrue("$url, ${subtitles.size} subtitles", source.canUpdateMediaItem(updated))
            }
        }
    }

    @Test
    fun `nothing of a made poster reaches the session`() {
        val keys = setOf("tt1")
        val photo = mapOf(ArtworkType.POSTER to PosterImage.photo(PHOTO)!!)
        controller.showPickedPoster(picksOf("tt1", emptyMap(), photo).addressForOtherApps(keys, listOf(ArtworkType.POSTER)))
        assertEquals(OWN, artwork())
        val over = picksOf("tt1", mapOf(ArtworkType.POSTER to tmdbPick("pickedposter")), photo)
        controller.showPickedPoster(over.addressForOtherApps(keys, listOf(ArtworkType.POSTER)))
        assertEquals(PICK, artwork())
        assertNull(controller.buildMediaSessionMetadata().artworkData)
    }

    @Test
    fun `no pick leaves the playing item untouched`() {
        controller.showPickedPoster(null)
        verify(exactly = 0) { player.replaceMediaItem(any(), any()) }
        assertNull(state.value.pickedPoster)
    }

    @Test
    fun `the log has no artwork address`() {
        controller.showPickedPoster(PICK)
        controller.showPickedPoster(null)
        assertEquals(2, logged.size)
        assertFalse(logged.any { "http" in it })
    }

    private companion object {
        const val PHOTO = "poster-1-0123abcd-0123-0123-0123-0123456789ab"
        const val PICK = "https://image.tmdb.org/t/p/w500/pickedposter.jpg"
        const val OWN = "https://addon.example/key123/poster.jpg"
        const val BACKDROP = "https://addon.example/key123/backdrop.jpg"
    }
}
