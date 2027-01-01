package com.nuvio.tv.core.player

import android.util.Log
import androidx.media3.extractor.text.CuesWithTiming
import com.nuvio.tv.core.player.PlayerRuntimeController.RememberedTrackSelection
import com.nuvio.tv.domain.model.Subtitle
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.update

/** The subtitle that was on when the viewer turned subtitles off, for the hold that brings it back (Spec 222 X3-08). */
internal sealed interface KeptSubtitle {

    data class BuiltIn(val track: RememberedTrackSelection) : KeptSubtitle

    /**
     * An addon subtitle with what is left of it in memory on [streamUrl]: the sidecar's [cues] and [rawBody]
     * (ExoPlayer), the loaded track's id (mpv; a copy AutoSync fitted has the plain file's title, only the id tells
     * them apart). [autoSynced]: AutoSync had fitted it.
     */
    data class Addon(
        val subtitle: Subtitle,
        val streamUrl: String,
        val autoSynced: Boolean,
        val cues: List<CuesWithTiming> = emptyList(),
        val rawBody: CompletableDeferred<String?>? = null,
        val mpvTrackId: Int? = null
    ) : KeptSubtitle
}

/** The player's message after a hold of the Subtitles button (Spec 222 X3-08). */
sealed interface SubtitleHoldNotice {
    data object Off : SubtitleHoldNotice

    /** Exactly one of [track] (built in) and [addon] is set. */
    data class On(val track: TrackInfo? = null, val addon: Subtitle? = null) : SubtitleHoldNotice
}

/** The viewer turned subtitles off: None in the panel, or a hold of the Subtitles button. The delay stays as it is. */
internal fun PlayerRuntimeController.turnSubtitlesOff() {
    // Before AutoSync's cancel, which forgets that the subtitle was fitted.
    subtitleToKeep()?.let {
        trackSelection.keptSubtitle = it
        trackSelection.keptSecondSubtitle = secondSubtitleToKeep()
    }
    turnSecondSubtitleOff()
    trackSelection.autoSubtitleSelected = true
    deferredAutoAddonSubtitle = null
    pendingAddonSubtitleLanguage = null
    pendingAddonSubtitleTrackId = null
    pendingAudioSelectionAfterSubtitleRefresh = null
    resetSubtitleManualSyncState()
    cancelAutomaticSubtitleSync() // Spec 108
    rememberSubtitleDisabled()
    disableSubtitles()
}

/** The viewer picked the built-in subtitle at [trackIndex]. */
internal fun PlayerRuntimeController.pickInternalSubtitle(trackIndex: Int) {
    trackSelection.autoSubtitleSelected = true
    pendingAddonSubtitleLanguage = null
    pendingAddonSubtitleTrackId = null
    pendingAudioSelectionAfterSubtitleRefresh = null
    resetSubtitleManualSyncState()
    cancelAutomaticSubtitleSync() // Spec 108
    rememberInternalSubtitleSelection(trackIndex)
    selectSubtitleTrack(trackIndex)
    _uiState.update { it.copy(selectedAddonSubtitle = null) }
}

/** The viewer picked [subtitle]; [kept]: the same one from before, shown again without a download where it can be. */
internal fun PlayerRuntimeController.pickAddonSubtitle(subtitle: Subtitle, kept: KeptSubtitle.Addon? = null) {
    // mpv keeps the one on screen until the new one has loaded, or for good when it cannot.
    if (rewindSubtitleSelected() && _uiState.value.selectedAddonSubtitle?.let(::addonSubtitleKey) != addonSubtitleKey(subtitle)) {
        endRewindSubtitles()
    }
    if (isSecondSubtitle(subtitle)) turnSecondSubtitleOff()
    trackSelection.autoSubtitleSelected = true
    rememberAddonSubtitleSelection(subtitle)
    if (kept == null || !showKeptAddonSubtitle(kept)) selectAddonSubtitle(subtitle)
    runSelectedAutomaticSubtitleSync(subtitle) // Spec 108: returns at once for a fitted one already on screen
}

/** A hold of the player's Subtitles button: off, or back to what was on, else the automatic pick, else the panel. */
internal fun PlayerRuntimeController.toggleSubtitlesByHold() {
    val notice = if (subtitleSelected()) {
        turnSubtitlesOff()
        SubtitleHoldNotice.Off
    } else {
        (restoreKeptSubtitle() ?: pickSubtitleAutomatically())?.also { restoreKeptSecondSubtitle() }
    }
    if (notice == null) {
        onEvent(PlayerEvent.OnShowSubtitleOverlay)
        return
    }
    _uiState.update { it.copy(subtitleHoldNotice = notice) }
    scheduleHideControls()
}

/** One mpv still downloads counts: [toggleSubtitlesByHold] has just called it on, or the viewer has just picked it. */
internal fun PlayerRuntimeController.subtitleSelected(): Boolean =
    _uiState.value.let { it.selectedSubtitleTrackIndex >= 0 || it.selectedAddonSubtitle != null } ||
        mpvAddonSubtitleKeyInFlight() != null

private fun PlayerRuntimeController.addonSubtitleInFlight(): Subtitle? {
    val key = mpvAddonSubtitleKeyInFlight() ?: return null
    val kept = (trackSelection.keptSubtitle as? KeptSubtitle.Addon)?.subtitle
    val state = _uiState.value
    return (state.addonSubtitles + listOfNotNull(state.phoneSubtitle, kept)).firstOrNull { addonSubtitleKey(it) == key }
}

/** What is on now, or null when nothing is, or only for a rewind: the one kept before then stays. */
private fun PlayerRuntimeController.subtitleToKeep(): KeptSubtitle? {
    if (rewindSubtitleSelected()) return null
    addonSubtitleInFlight()?.let { return KeptSubtitle.Addon(it, currentStreamUrl, autoSynced = false) }
    val state = _uiState.value
    val addon = state.selectedAddonSubtitle
        ?: return state.subtitleTracks.getOrNull(state.selectedSubtitleTrackIndex)?.let { track ->
            KeptSubtitle.BuiltIn(
                RememberedTrackSelection(
                    language = track.language,
                    name = track.name,
                    trackId = track.trackId,
                    isForcedHint = track.isForced
                )
            )
        }
    val key = addonSubtitleKey(addon)
    val mpv = isUsingMpvEngine()
    val onSidecar = !mpv && activeSidecarSubtitleKey == key
    return KeptSubtitle.Addon(
        subtitle = addon,
        streamUrl = currentStreamUrl,
        autoSynced = state.autoSyncedSubtitleKey == key,
        cues = if (onSidecar) sidecarTimedCues else emptyList(),
        rawBody = if (onSidecar) currentSidecarRawBodyFor(key) else null,
        mpvTrackId = if (mpv) {
            mpvView?.readTrackSnapshot()?.subtitleTracks?.firstOrNull { it.isExternal && it.isSelected }?.id
        } else {
            null
        }
    )
}

private fun PlayerRuntimeController.restoreKeptSubtitle(): SubtitleHoldNotice? = when (val kept = trackSelection.keptSubtitle) {
    null -> null
    is KeptSubtitle.BuiltIn -> {
        val tracks = _uiState.value.subtitleTracks
        // By its name or language on another source or engine.
        val index = findMatchingTrackIndex(tracks, kept.track)
        tracks.getOrNull(index)?.let { track ->
            pickInternalSubtitle(index)
            SubtitleHoldNotice.On(track = track)
        }
    }
    is KeptSubtitle.Addon -> if (isUsingMpvEngine() && mpvTooLargeAddonSubtitleKey == addonSubtitleKey(kept.subtitle)) {
        null // over the size cap: mpv never shows it
    } else {
        pickAddonSubtitle(kept.subtitle, kept)
        SubtitleHoldNotice.On(addon = kept.subtitle)
    }
}

/** Nothing was on in this title: what the automatic pick would take, though Off is chosen. Null when that is nothing. */
private fun PlayerRuntimeController.pickSubtitleAutomatically(): SubtitleHoldNotice? {
    val selection = trackSelection
    val latches = selection.releaseAutomaticPick()
    tryAutoSelectPreferredSubtitleFromAvailableTracks()
    val state = _uiState.value
    val addon = state.selectedAddonSubtitle ?: addonSubtitleInFlight()
    val notice = when {
        addon != null -> SubtitleHoldNotice.On(addon = addon)
        else -> state.subtitleTracks.getOrNull(state.selectedSubtitleTrackIndex)?.let { SubtitleHoldNotice.On(track = it) }
    }
    if (notice == null) {
        selection.restoreLatches(latches)
    } else if (selection.offNoLongerChosen()) {
        persistTrackPreference()
    }
    return notice
}

/**
 * Shows [kept] from what is still in memory, on this stream and engine. False when nothing of it is left: the caller
 * then picks it the normal way, or not at all.
 */
internal fun PlayerRuntimeController.showKeptAddonSubtitle(kept: KeptSubtitle.Addon): Boolean {
    if (!canShowKeptAddonSubtitle(kept)) return false
    val key = addonSubtitleKey(kept.subtitle)
    if (isUsingMpvEngine()) {
        val trackId = kept.mpvTrackId ?: return false
        if (mpvView?.selectSubtitleTrackById(trackId) != true) return false
        val shouldKeepPlaying = !userPausedManually && !_uiState.value.playbackEnded
        mpvAddonSubtitleSelectJob?.cancel() // an addon still loading must not land over this one
        _uiState.update { it.copy(selectedAddonSubtitle = kept.subtitle, selectedSubtitleTrackIndex = -1) }
        updateMpvAvailableTracks()
        keepMpvPlayingIfNeeded(shouldKeepPlaying)
    } else {
        selectAddonSubtitle(kept.subtitle, kept)
    }
    Log.d(PlayerRuntimeController.TAG, "Showing kept ADDON subtitle id=${kept.subtitle.id} autoSynced=${kept.autoSynced}")
    _uiState.update { it.copy(autoSyncedSubtitleKey = key.takeIf { kept.autoSynced }) }
    return true
}

private fun PlayerRuntimeController.canShowKeptAddonSubtitle(kept: KeptSubtitle.Addon): Boolean = when {
    kept.streamUrl != currentStreamUrl -> false
    isUsingMpvEngine() -> kept.mpvTrackId != null &&
        mpvView?.readTrackSnapshot()?.subtitleTracks?.any { it.isExternal && it.id == kept.mpvTrackId } == true
    else -> kept.cues.isNotEmpty() && _exoPlayer != null && canAttachAddonSubtitleViaSidecar(kept.subtitle)
}
