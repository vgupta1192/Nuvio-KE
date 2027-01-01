package com.nuvio.tv.core.player

import kotlinx.coroutines.flow.update

/** A row of the player's sleep timer panel. */
sealed interface SleepChoice {
    data object Off : SleepChoice
    data class Minutes(val minutes: Int) : SleepChoice
    data object EndOfEpisode : SleepChoice
}

internal fun PlayerRuntimeController.setSleepTimer(choice: SleepChoice) {
    when (choice) {
        SleepChoice.Off -> sleepTimer.turnOff()
        is SleepChoice.Minutes -> {
            // OK keeps the time the running choice shows.
            val running = (sleepTimer.state.value as? SleepTimerState.At)?.minutes
            if (running != choice.minutes) sleepTimer.setMinutes(choice.minutes)
        }
        SleepChoice.EndOfEpisode -> {
            sleepTimer.setEndOfTitle(sleepTarget)
            dropAutoPlayForSleep()
        }
    }
}

/** The viewer pressed Next or Previous and its episode is on its way: the sleep timer leaves that alone. */
internal fun PlayerRuntimeController.viewerSwitchUnderWay(): Boolean =
    _uiState.value.previousEpisodeSearch != null || (nextEpisodeByViewer && nextEpisodeAutoPlayJob?.isActive == true)

/** What the sleep timer finds here ([SleepTarget.sleepPlay]). */
internal fun PlayerRuntimeController.sleepPlay(): SleepPlay {
    val state = _uiState.value
    if (state.error != null) return SleepPlay.Nothing
    val durationMs = currentPlaybackDurationMs()
    // Its own next episode does not count as a switch: it is dropped once the last minute begins. Play intent, not
    // isPlaying: a rebuffer must not bring the card up and take it away again.
    if (viewerSwitchUnderWay() || state.playbackEnded || !hasRenderedFirstFrame || durationMs <= 0L || !hasActivePlayIntent()) {
        return SleepPlay.MustStop
    }
    val leftMs = (durationMs - (currentPlaybackPositionMs() ?: 0L)).coerceAtLeast(0L)
    return SleepPlay.EndsIn(playingTimeMs(leftMs, state.playbackSpeed))
}

/** How long [mediaMs] of film takes at [speed]. */
internal fun playingTimeMs(mediaMs: Long, speed: Float): Long =
    kotlin.math.ceil(mediaMs / (speed.takeIf { it > 0f } ?: 1f).toDouble()).toLong()

/**
 * Nothing follows this title: its resting Next card, or a next episode on its way by itself, goes. The viewer's own
 * Next goes on, and so does a switch that began after the end: nothing would be left to play.
 */
internal fun PlayerRuntimeController.dropAutoPlayForSleep() {
    val state = _uiState.value
    if (state.postPlayMode !is PostPlayMode.AutoPlay || state.playbackEnded) return
    if (viewerSwitchUnderWay()) return
    resetPostPlayOverlayState(clearEpisode = false)
}

/** The card takes the screen: what was open closes, and "Are you still watching?" waits under it. */
internal fun PlayerRuntimeController.onSleepCard(shown: Boolean) {
    if (!shown) {
        if (_uiState.value.postPlayMode is PostPlayMode.StillWatching) startStillWatchingCountdown()
        return
    }
    stillWatchingPromptJob?.cancel()
    stillWatchingPromptJob = null
    val state = _uiState.value
    if (state.showSubtitleTimingDialog) dismissSubtitleTimingDialog()
    if (state.showSubtitleDelayOverlay) hideSubtitleDelayOverlay()
    if (state.showEpisodesPanel) dismissEpisodesPanel()
    // Without a stream the Sources panel is all there is.
    if (state.showSourcesPanel && !state.currentStreamUrl.isNullOrBlank()) dismissSourcesPanel()
    _uiState.update {
        it.copy(
            showAudioOverlay = false,
            showSubtitleOverlay = false,
            showSpeedPanel = false,
            showSleepPanel = false,
            showChaptersPanel = false
        )
    }
    hideControls()
}

/**
 * End of this episode waits while the panel the viewer's own Next or Previous opened is open (Spec 232 F51). A timer still
 * counting its minutes does not: its card is due by then and closes the panel.
 */
internal fun PlayerRuntimeController.sleepHeldByPicker(): Boolean =
    _uiState.value.viewerSwitchPickerOpen && sleepTimer.waitsForEndOf(sleepTarget)

/** This title is over and nothing may follow it: leaves, unless the viewer's own switch is on its way or being picked. True when it left. */
internal fun PlayerRuntimeController.stopAtEndForSleep(): Boolean {
    if (!sleepTimer.endsWithThisTitle(sleepTarget) || viewerSwitchUnderWay() || sleepHeldByPicker()) return false
    sleepTimer.turnOff()
    stopForSleep()
    return true
}

/**
 * The viewer's own switch held the end ([stopAtEndForSleep]) and came to nothing: its search was cancelled, or the panel
 * it opened was left without a pick. Without this the player would stay on the ended picture with the timer still set.
 */
internal fun PlayerRuntimeController.leaveHeldEndForSleep() {
    val state = _uiState.value
    // playbackEnded outlives a source switch until the new source plays; the first frame does not.
    if (!state.playbackEnded || !hasRenderedFirstFrame || state.showEpisodesPanel || state.showSourcesPanel) return
    if (usenetResolveJob?.isActive == true) return // a pick still opening; its refusal asks again
    stopAtEndForSleep()
}

/** The timer ran out, or what it let play to its end is over: the player leaves for the title's page. */
internal fun PlayerRuntimeController.stopForSleep() {
    consecutiveAutoPlayCount = 0
    resetPostPlayOverlayState(clearEpisode = true)
    _uiState.update { it.copy(pendingExitReason = PlayerExitReason.SleepTimer) }
}
