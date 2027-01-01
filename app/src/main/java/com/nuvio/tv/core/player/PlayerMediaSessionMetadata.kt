package com.nuvio.tv.core.player

import android.net.Uri
import android.util.Log
import androidx.media3.common.MediaMetadata
import com.nuvio.tv.R
import com.nuvio.tv.ui.util.localizeEpisodeTitle
import kotlinx.coroutines.flow.update

/**
 * Builds a [MediaMetadata] from the current playback information so that
 * external controllers (Google Home, Wear OS, system media controls) can
 * display rich "Now Playing" information such as title, subtitle and artwork.
 */
internal fun PlayerRuntimeController.buildMediaSessionMetadata(): MediaMetadata {
    val state = _uiState.value
    val isSeries = contentType?.lowercase() in listOf("series", "tv")

    // Title: for series use the show name, for movies use the main title.
    val displayTitle = state.contentName?.takeIf { it.isNotBlank() } ?: state.title

    // Subtitle / artist: for series show "S1 E2 – Episode Title", for movies show the year. Both parts in the
    // app language (Spec 192 D9): the app's season/episode label, a stored English "Episode N" localized.
    val displaySubtitle = if (isSeries) {
        buildString {
            val s = state.currentSeason
            val e = state.currentEpisode
            val episodeTitle = state.currentEpisodeTitle?.takeIf { it.isNotBlank() }?.localizeEpisodeTitle(textContext)
            if (s != null && e != null) {
                append(textContext.getString(R.string.season_episode_format, s, e))
                episodeTitle?.let { append(" – $it") }
            } else {
                episodeTitle?.let { append(it) }
            }
        }.takeIf { it.isNotBlank() }
    } else {
        state.releaseYear
    }

    // Artwork: the picked poster, else the title's own, else its backdrop.
    val artworkUri = (state.pickedPoster ?: poster?.takeIf { it.isNotBlank() }
        ?: backdrop?.takeIf { it.isNotBlank() })
        ?.let { runCatching { Uri.parse(it) }.getOrNull() }

    return MediaMetadata.Builder()
        .setTitle(displayTitle)
        .setArtist(displaySubtitle)
        .setArtworkUri(artworkUri)
        .setMediaType(
            if (isSeries) MediaMetadata.MEDIA_TYPE_TV_SHOW
            else MediaMetadata.MEDIA_TYPE_MOVIE
        )
        .build()
}

/**
 * Shows [url], the poster the viewer picked, in the media session; null = the title's own. While a video plays this
 * changes the item's metadata only: Media3 updates a source in place when its address stays the same.
 */
internal fun PlayerRuntimeController.showPickedPoster(url: String?) {
    if (_uiState.value.pickedPoster == url) return
    _uiState.update { it.copy(pickedPoster = url) }
    updateMediaSessionMetadata()
}

/**
 * Pushes the current media metadata into the active [MediaSession] so that
 * Google Home and other system surfaces display up-to-date information.
 *
 * This should be called:
 * - Right after the MediaSession is created
 * - When switching episodes
 */
internal fun PlayerRuntimeController.updateMediaSessionMetadata() {
    if (currentMediaSession == null) return
    val metadata = buildMediaSessionMetadata()
    val mediaId = currentFilename?.takeIf { it.isNotBlank() }
    try {
        // Media3 MediaSession reads metadata from the player's current MediaItem.
        // Setting mediaMetadata on the player propagates to the session automatically.
        val player = _exoPlayer
        if (player != null) {
            val current = player.currentMediaItem
            if (current != null) {
                val updated = current.buildUpon()
                    .apply {
                        mediaId?.let(::setMediaId)
                    }
                    .setMediaMetadata(metadata)
                    .build()
                player.replaceMediaItem(player.currentMediaItemIndex, updated)
            }
            // T9 (0.9.0 relay): no current MediaItem yet (player just built, source not set)
            // means there is nothing to attach metadata to. Setting a placeholder item was
            // tried here and can never work: a MediaItem carrying only metadata has no
            // localConfiguration, and DefaultMediaSourceFactory.createMediaSource requires
            // one, so setMediaItem threw every time. The metadata is applied on the next
            // call, once the real item exists.
        }
        Log.d(
            PlayerRuntimeController.TAG,
            // No artwork address: an addon's can hold a key.
            "MediaSession metadata updated: title=${metadata.title}, " +
                "artist=${metadata.artist}, mediaId=$mediaId, artwork=${metadata.artworkUri != null}"
        )
    } catch (e: Exception) {
        Log.w(PlayerRuntimeController.TAG, "Failed to update MediaSession metadata", e)
    }
}
