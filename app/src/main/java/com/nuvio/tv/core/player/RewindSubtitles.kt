package com.nuvio.tv.core.player

import android.os.SystemClock
import androidx.media3.common.C
import kotlinx.coroutines.flow.update

/**
 * Whether a rewind with subtitles off shows them until playback is back where it was (Spec 222 X3-06). Positions and
 * times only, no player. Lives in [TrackSelectionState].
 */
internal class RewindSubtitles {

    enum class Change { NONE, SHOW, END }

    private enum class Phase {
        IDLE,
        SHOWING,

        /** Went back more than [MAX_BACK_MS]: looking for a scene, nothing shows. */
        SEARCHING
    }

    private var phase = Phase.IDLE
    private var originMs = 0L
    private var lastSeekAtMs = 0L

    /** A position before the origin was seen: until then mpv can still report the one from before the seek. */
    private var wentBack = false

    /** The subtitle this turned on, as [selectedSubtitleKey] names it. */
    var shownKey: String? = null

    val showing: Boolean get() = phase == Phase.SHOWING

    /** The viewer seeks. [mayStart]: this seek may show subtitles; any other only moves or ends what is running. */
    fun seek(fromMs: Long, targetMs: Long, nowMs: Long, mayStart: Boolean): Change {
        if (phase == Phase.SEARCHING && nowMs - lastSeekAtMs > SAME_SEARCH_MS) reset()
        lastSeekAtMs = nowMs
        val idle = phase == Phase.IDLE
        if (idle) {
            if (!mayStart || targetMs >= fromMs) return Change.NONE
            originMs = fromMs
            wentBack = false
        }
        val wasShowing = showing
        phase = when {
            targetMs >= originMs -> Phase.IDLE
            originMs - targetMs > MAX_BACK_MS -> Phase.SEARCHING
            idle -> Phase.SHOWING
            else -> phase
        }
        return when {
            wasShowing && !showing -> Change.END
            showing && !wasShowing -> Change.SHOW
            else -> Change.NONE
        }
    }

    /** Playback is at [positionMs]. */
    fun position(positionMs: Long): Change {
        if (!showing) return Change.NONE
        if (positionMs < originMs) {
            wentBack = true
            return Change.NONE
        }
        if (!wentBack && positionMs < originMs + WELL_PAST_MS) return Change.NONE
        phase = Phase.IDLE
        return Change.END
    }

    fun reset() {
        phase = Phase.IDLE
        shownKey = null
    }

    private companion object {
        const val MAX_BACK_MS = 30_000L

        /** Another seek this soon after the last one still belongs to the same search. */
        const val SAME_SEARCH_MS = 5_000L
        const val WELL_PAST_MS = 10_000L
    }
}

/** Before a seek by the viewer, so ExoPlayer loads the subtitle with the seek. [mayStart]: a rewind without the controls. */
internal fun PlayerRuntimeController.updateRewindSubtitles(fromMs: Long, targetMs: Long, mayStart: Boolean) {
    val rewind = trackSelection.rewindSubtitles
    val change = rewind.seek(
        fromMs = fromMs,
        targetMs = targetMs,
        nowMs = SystemClock.elapsedRealtime(),
        mayStart = mayStart && canShowSubtitlesForRewind()
    )
    when (change) {
        RewindSubtitles.Change.NONE -> Unit
        RewindSubtitles.Change.SHOW -> if (showSubtitleForRewind()) rewind.shownKey = selectedSubtitleKey() else rewind.reset()
        RewindSubtitles.Change.END -> finishRewindSubtitles()
    }
}

/** The progress tick: off again once playback is back where the rewind began. */
internal fun PlayerRuntimeController.updateRewindSubtitlesAt(positionMs: Long) {
    if (trackSelection.rewindSubtitles.position(positionMs) == RewindSubtitles.Change.END) finishRewindSubtitles()
}

/** Its end by a seek or the tick. A search for a scene goes on: the next press must not show it again. */
private fun PlayerRuntimeController.finishRewindSubtitles() {
    hideRewindSubtitle()
    tryAutoSelectPreferredSubtitleFromAvailableTracks() // held back while it showed
}

/** Turns off the subtitle a rewind shows, if that is still the one on, and forgets the rewind: before a carry is read. */
internal fun PlayerRuntimeController.endRewindSubtitles() {
    hideRewindSubtitle()
    trackSelection.rewindSubtitles.reset()
}

private fun PlayerRuntimeController.hideRewindSubtitle() {
    val shown = rewindSubtitleSelected()
    trackSelection.rewindSubtitles.shownKey = null
    if (!shown) return
    disableSubtitles()
    // Or the track would come back with whatever next enables text tracks.
    _exoPlayer?.let { player ->
        player.trackSelectionParameters =
            player.trackSelectionParameters.buildUpon().clearOverridesOfType(C.TRACK_TYPE_TEXT).build()
    }
}

/** The subtitle on now was turned on by a rewind, not chosen. */
internal fun PlayerRuntimeController.rewindSubtitleSelected(): Boolean =
    trackSelection.rewindSubtitles.shownKey.let { it != null && it == selectedSubtitleKey() }

private fun PlayerRuntimeController.selectedSubtitleKey(): String? {
    val state = _uiState.value
    return state.selectedAddonSubtitle?.let(::addonSubtitleKey)
        ?: state.selectedSubtitleTrackIndex.takeIf { it >= 0 }?.toString()
}

/** Subtitles are off for good: none on, and none still to be restored or loaded. */
private fun PlayerRuntimeController.canShowSubtitlesForRewind(): Boolean =
    currentPlayerSettings.subtitlesAfterRewind &&
        hasRenderedFirstFrame &&
        !subtitleSelected() &&
        !_uiState.value.isLoadingAddonSubtitles &&
        deferredAutoAddonSubtitle == null &&
        !trackSelection.subtitleRestorePending()

/**
 * Shows a full (not forced) subtitle in the wanted language: the one the viewer turned off, else the best built-in one.
 * False when there is none; nothing is downloaded for it (222/D6). Not a choice: nothing is remembered.
 */
private fun PlayerRuntimeController.showSubtitleForRewind(): Boolean {
    val state = _uiState.value
    val language = rewindSubtitleLanguage(state) ?: return false
    val kept = trackSelection.keptSubtitle
    if (kept is KeptSubtitle.Addon &&
        !addonSubtitleIsForced(kept.subtitle) &&
        PlayerSubtitleUtils.matchesLanguageCode(kept.subtitle.lang, language) &&
        showKeptAddonSubtitle(kept)
    ) {
        return true
    }
    val tracks = state.subtitleTracks
    fun best(among: List<TrackInfo>) = among.getOrNull(
        findBestInternalSubtitleTrackIndex(subtitleTracks = among, targets = listOf(language), normalOnly = true)
    )
    val keptTrack = (kept as? KeptSubtitle.BuiltIn)?.let { tracks.getOrNull(findMatchingTrackIndex(tracks, it.track)) }
    val track = keptTrack?.let { best(listOf(it)) } ?: best(tracks) ?: return false
    val index = tracks.indexOf(track)
    selectSubtitleTrack(index)
    // mpv reports it only with its next track list.
    _uiState.update { it.copy(selectedSubtitleTrackIndex = index, selectedAddonSubtitle = null) }
    return true
}

/** The Preferred Language; with None, the language being spoken. Null when that is not known. */
private fun rewindSubtitleLanguage(state: PlayerUiState): String? {
    val preferred = state.subtitleStyle.preferredLanguage.lowercase()
    // "forced": an old stored value, no language.
    if (preferred != "none" && preferred != "forced") return preferred
    return selectedAudioTrackForSubtitleMatching(state)?.let(::selectedAudioLanguageTarget)
}
