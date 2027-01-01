package com.nuvio.tv.core.player

import android.os.SystemClock
import android.util.Log
import com.nuvio.tv.R
import com.nuvio.tv.core.player.UsenetSessionException.Reason
import com.nuvio.tv.core.stream.FailureCause
import com.nuvio.tv.core.stream.FailureReason
import com.nuvio.tv.domain.model.Stream
import com.nuvio.tv.domain.model.Subtitle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import com.nuvio.tv.core.util.appDirectionParagraph

/*
 * Spec 163 U3c: built-in Usenet in the player. A row's `usenet://<handle>` target is opened in the engine
 * ([UsenetPlayback.open]) and its loopback URL played like any HTTP link. Two kinds of pick (D29-D31). A pick in the
 * Sources or Episodes panel while a source plays opens first and only then switches, so a release that fails to open
 * leaves the old source playing ([openUsenetForPanelPick]; NM `resolveUsenetForSwitch`). Every other start (the route,
 * failover, next or previous episode, the box's Next source, a Retry) commits the switch as a torrent does and opens
 * through [launchUsenetStream] (as a torrent waits for TorrServer): its failure is the new stream's, failed over like any
 * start that never played. The engine stops when the app leaves the foreground (F5), so a return opens the release again
 * and rebuilds paused where it was. The session URL is a capability: never logged, never
 * saved for reuse (D26), and the playing stream keeps the listed row, not the URL. (Diagnostics' last playback keeps it,
 * as it keeps TorrServer's local URL: dead once the session ends.)
 */

private const val TAG = "PlayerUsenet"

/** A built-in Usenet row not opened yet: its target only, no URL. */
internal fun Stream.isUnopenedUsenet(): Boolean = usenet != null && getStreamUrl() == null

/**
 * A start of `usenet://<handle>` for the current episode: the route's target, a committed switch
 * (PlayerRuntimeControllerStreams), or a start again from the box's Retry or [reopenUsenetAfterBackground]. Opens the
 * release, then prepares its URL. A failure is this stream's start failure ([onUsenetStartFailure]).
 */
internal fun PlayerRuntimeController.launchUsenetStream(handle: String, loadSavedProgress: Boolean) {
    usenetStreamJob?.cancel()
    currentUsenetHandle = handle
    // No link until the engine answers: a failure before then is not the previous source's (as the torrent launch).
    currentStreamUrl = ""
    currentHeaders = emptyMap()
    forgetStreamEngineForNewStream()
    // Lazy, so usenetStreamJob holds this job before its body runs: a refusal before the first suspension can fail over
    // and start the next one, which must not be overwritten by this assignment.
    val job = scope.launch(start = CoroutineStart.LAZY) {
        stepClock.start(SystemClock.elapsedRealtime(), stepSourcesFoundMs, url = null)
        setLoadingStatus(
            phase = "usenet_opening",
            message = textContext.getString(R.string.player_usenet_opening),
            showOverlay = true
        )
        val session = openUsenetOrNull(handle, currentSeason, currentEpisode) { reason ->
            // The session a committed switch kept (takeUsenetSessionFor) ends now: the engine kept it through the open.
            usenetSessionUrl?.let(usenetPlayback::release)
            usenetSessionUrl = null
            onUsenetStartFailure(reason)
        } ?: return@launch
        // The open replaced the kept session in the engine; releasing its URL is a no-op then, and safe if not.
        usenetSessionUrl?.takeIf { it != session.url }?.let(usenetPlayback::release)
        adoptUsenetSession(session)
        preparePlaybackBeforeStart(url = session.url, headers = emptyMap(), loadSavedProgress = loadSavedProgress)
    }
    usenetStreamJob = job
    job.start()
}

/**
 * A Sources or Episodes panel pick ([fromEpisodePanel]) of a Usenet row that is not open yet, while a source plays: opens
 * it for [season]/[episode], then hands the opened copy to [switchTo] (the same switch an HTTP row takes). True when it
 * took the pick. A refusal never touches the panel's list nor the old source, which plays on: its reason shows as a
 * toast (BACKGROUND drops the pick silently). Any newer pick cancels this one ([cancelUsenetResolve]). False while
 * nothing has played yet (a start still opening or preparing): opening first protects nothing then, and that start's
 * own failover would cancel the pick, so the pick commits like any other.
 */
internal fun PlayerRuntimeController.openUsenetForPanelPick(
    stream: Stream,
    season: Int?,
    episode: Int?,
    fromEpisodePanel: Boolean,
    switchTo: (Stream) -> Unit
): Boolean {
    val row = stream.usenet ?: return false
    if (!stream.isUnopenedUsenet()) return false
    // Something on screen: it played, no box, no committed start (currentStreamUrl is "" until a torrent or Usenet start
    // answers) and no recovery about to switch (errorRetryJob), any of which would cancel this pick.
    val playing = hasRenderedFirstFrame && _uiState.value.error == null && currentStreamUrl.isNotEmpty() &&
        usenetStreamJob?.isActive != true && errorRetryJob?.isActive != true
    if (!playing) return false
    cancelUsenetResolve()
    usenetResolveFromEpisodePanel = fromEpisodePanel
    setUsenetPanelLoading(fromEpisodePanel, loading = true)
    // Lazy, so usenetResolveJob holds this job before its body runs (a refusal before the first suspension).
    val job = scope.launch(start = CoroutineStart.LAZY) {
        val session = openUsenetOrNull(row.handle, season, episode) { reason ->
            usenetResolveJob = null
            setUsenetPanelLoading(fromEpisodePanel, loading = false)
            // The reason as a toast (the P2P refusal's pattern): the panel keeps its list, the old source plays on.
            usenetFailureMessage(reason)?.let(::showUsenetToast)
            leaveHeldEndForSleep()
        } ?: return@launch
        // Cleared first: the switch cancels a running resolve, and this one is done.
        usenetResolveJob = null
        setUsenetPanelLoading(fromEpisodePanel, loading = false)
        resolvedUsenetSession = session
        switchTo(
            stream.copy(
                url = session.url,
                subtitles = stream.subtitles + session.subtitles.toStreamSubtitles(stream)
            )
        )
    }
    usenetResolveJob = job
    job.start()
    return true
}

/** The panel's own loading flag for a panel open (the other panel's fetch keeps its own). */
private fun PlayerRuntimeController.setUsenetPanelLoading(fromEpisodePanel: Boolean, loading: Boolean) {
    _uiState.update {
        when {
            fromEpisodePanel && loading -> it.copy(isLoadingEpisodeStreams = true, episodeStreamsError = null)
            fromEpisodePanel -> it.copy(isLoadingEpisodeStreams = false)
            loading -> it.copy(isLoadingSourceStreams = true, sourceStreamsError = null)
            else -> it.copy(isLoadingSourceStreams = false)
        }
    }
}

private fun PlayerRuntimeController.showUsenetToast(message: String) {
    scope.launch { android.widget.Toast.makeText(context, appDirectionParagraph(message), android.widget.Toast.LENGTH_LONG).show() }
}

/** A newer pick (any row) wins over a Usenet open still running for an older one. */
internal fun PlayerRuntimeController.cancelUsenetResolve() {
    // The resolve's own switch finds the job already cleared, so its opened session stays for takeUsenetSessionFor.
    val job = usenetResolveJob ?: return
    job.cancel()
    usenetResolveJob = null
    resolvedUsenetSession = null
    // Still set means still opening (its end clears it): the panel it set loading must not keep spinning.
    setUsenetPanelLoading(usenetResolveFromEpisodePanel, loading = false)
}

/**
 * Every in-player switch, once the new stream's state is applied: [stream] is the opened copy of a panel pick
 * ([openUsenetForPanelPick]), an unopened Usenet row (a committed switch; [launchUsenetStream] opens it next) or any
 * other row. The previous session is released (a no-op when the panel's open replaced it) and the row's handle becomes
 * the playing one; for an opened copy the engine's file facts replace the row's (the file name keys AFR, mime and
 * subtitle hashing) while the playing stream stays the listed row, without its URL.
 */
internal fun PlayerRuntimeController.takeUsenetSessionFor(stream: Stream) {
    val session = resolvedUsenetSession?.takeIf { stream.usenet != null && stream.url == it.url }
    resolvedUsenetSession = null
    usenetStreamJob?.cancel()
    usenetStreamJob = null
    // A committed Usenet switch keeps the playing session until its own open answers ([launchUsenetStream]): released
    // now, the engine could stop between the two and start cold for the next episode.
    if (!stream.isUnopenedUsenet()) {
        usenetSessionUrl?.takeIf { it != session?.url }?.let(usenetPlayback::release)
        usenetSessionUrl = null
    }
    currentUsenetHandle = stream.usenet?.handle
    _uiState.update { it.copy(currentStreamUsenetHandle = currentUsenetHandle) }
    if (session == null) return
    currentPlayingStream = stream.copy(url = null)
    adoptUsenetSession(session)
}

/** Releases this player's session (exit, or a switch to a source that is not a Usenet one). */
internal fun PlayerRuntimeController.releaseUsenetSession() {
    usenetStreamJob?.cancel()
    usenetStreamJob = null
    cancelUsenetResolve()
    usenetSessionUrl?.let(usenetPlayback::release)
    usenetSessionUrl = null
    currentUsenetHandle = null
}

/**
 * The return to the app (ON_RESUME): leaving the app stopped the engine with the session playing (F5), so the release
 * opens again and the player rebuilds paused where it was, on the engine it used. True when it took over the resume,
 * which [resumeForLifecycle] then must not run: like its own background-failure branch, the rebuild is the resume (the
 * old player is released first, so it can't fail over on the dead URL meanwhile). A failure the player deferred while
 * away ([pendingBackgroundCrashRecovery]) is taken over, its position kept. False when no Usenet release plays, an open
 * still runs, or the session lived through the trip (a brief one).
 */
internal fun PlayerRuntimeController.reopenUsenetAfterBackground(): Boolean {
    val handle = currentUsenetHandle ?: return false
    // errorRetryJob: a start failure's failover still loading the list owns what plays next.
    if (usenetStreamJob?.isActive == true || usenetResolveJob?.isActive == true || errorRetryJob?.isActive == true) {
        return false
    }
    // A box up stays up: its Retry opens the release again (retryUsenetFromFailureBox).
    if (_uiState.value.error != null) return false
    val url = usenetSessionUrl
    if (url == null) {
        // The start never opened (it was refused in the background): start again.
        if (currentStreamUrl.isNotEmpty()) return false
        isInBackground = false
        launchUsenetStream(handle, loadSavedProgress = !startFromBeginningPending)
        return true
    }
    if (usenetPlayback.isLive(url)) return false
    val positionMs = if (pendingBackgroundCrashRecovery) {
        backgroundCrashSavedPositionMs
    } else {
        currentPlaybackPositionMs()?.takeIf { it > 0L } ?: _uiState.value.pendingSeekPosition ?: 0L
    }
    pendingBackgroundCrashRecovery = false
    backgroundCrashSavedPositionMs = 0L
    isInBackground = false
    Log.i(TAG, "Return to the app: opening the release again (positionMs=$positionMs)")
    reopenUsenet(handle, positionMs, startPaused = true)
    return true
}

/**
 * The error box's Retry while a Usenet release is the stream (Spec 163 U3c): the engine URL can't be replayed once its
 * session is gone, so the release opens again: from the start when it never opened, else at the playhead. False (the
 * usual Retry) when no Usenet release plays or its session is still live (a playback error on a working session).
 */
internal fun PlayerRuntimeController.retryUsenetFromFailureBox(): Boolean {
    val handle = currentUsenetHandle ?: return false
    val url = usenetSessionUrl
    if (url != null && usenetPlayback.isLive(url)) return false
    if (usenetStreamJob?.isActive == true) return true
    _uiState.update { it.copy(error = null, showPauseOverlay = false, showLoadingOverlay = it.loadingOverlayEnabled) }
    if (url == null) {
        launchUsenetStream(handle, loadSavedProgress = !startFromBeginningPending)
    } else {
        val positionMs = currentPlaybackPositionMs()?.takeIf { it > 0L } ?: _uiState.value.pendingSeekPosition ?: 0L
        reopenUsenet(handle, positionMs, startPaused = false)
    }
    return true
}

/**
 * Opens [handle] again for a player whose session is gone and rebuilds at [positionMs] on the engine it used. The old
 * player is released first, so it can't run its recovery ladder (or fail over) on the dead URL meanwhile.
 */
private fun PlayerRuntimeController.reopenUsenet(handle: String, positionMs: Long, startPaused: Boolean) {
    seedTrackPreferenceCarryForPlayerRebuild()
    releasePlayer(flushPlaybackState = false)
    if (positionMs > 0L) _uiState.update { it.copy(pendingSeekPosition = positionMs) }
    usenetStreamJob?.cancel()
    val job = scope.launch(start = CoroutineStart.LAZY) {
        setLoadingStatus(
            phase = "usenet_reopening",
            message = textContext.getString(R.string.player_usenet_opening),
            showOverlay = true
        )
        val session = openUsenetOrNull(handle, currentSeason, currentEpisode) { reason -> showUsenetFailure(reason) }
            ?: return@launch
        val engine = currentStreamEngineForRestart()
        adoptUsenetSession(session)
        currentStreamUrl = session.url
        currentHeaders = emptyMap()
        _uiState.update { it.copy(currentStreamUrl = session.url, error = null) }
        initializePlayer(session.url, emptyMap(), overrideInternalPlayerEngine = engine, startPaused = startPaused)
    }
    usenetStreamJob = job
    job.start()
}

/** The release's own subtitle files as the stream's subtitles, under the row's source name. */
internal fun List<UsenetSubtitle>.toStreamSubtitles(stream: Stream): List<Subtitle> = mapIndexed { index, subtitle ->
    Subtitle(
        id = "usenet:$index:${subtitle.filename}",
        url = subtitle.url,
        lang = subtitle.lang,
        addonName = stream.addonName,
        addonLogo = stream.addonLogo,
        releaseName = subtitle.filename
    )
}

/** The error box's words for [reason]; null for BACKGROUND (the return opens it again, no box). */
internal fun PlayerRuntimeController.usenetFailureMessage(reason: Reason): String? = when (reason) {
    Reason.BACKGROUND -> null
    Reason.NOT_FOUND -> textContext.getString(R.string.player_usenet_error_not_found)
    Reason.DISABLED -> textContext.getString(R.string.player_usenet_error_disabled)
    Reason.SETUP -> textContext.getString(R.string.player_usenet_error_setup)
    Reason.PRIVATE_NETWORK -> textContext.getString(R.string.player_usenet_error_private_network)
    Reason.ENGINE_MISSING -> textContext.getString(R.string.player_usenet_error_engine_missing)
    Reason.ENGINE_FAILED -> textContext.getString(R.string.player_usenet_error_engine_failed)
    Reason.PROVIDER -> textContext.getString(R.string.player_usenet_error_provider)
    Reason.UNPLAYABLE -> textContext.getString(R.string.player_usenet_error_unplayable)
    Reason.BUSY -> textContext.getString(R.string.player_usenet_error_busy)
}

/** The failure store's cause (the Sources marking) for [reason]. */
internal fun usenetFailureCause(reason: Reason): FailureCause = when (reason) {
    Reason.NOT_FOUND -> FailureCause.LINK_EXPIRED
    Reason.DISABLED, Reason.SETUP, Reason.PROVIDER -> FailureCause.LOGIN
    Reason.PRIVATE_NETWORK -> FailureCause.BLOCKED
    Reason.UNPLAYABLE -> FailureCause.REMOVED
    Reason.ENGINE_MISSING, Reason.ENGINE_FAILED, Reason.BUSY, Reason.BACKGROUND -> FailureCause.SERVER_DOWN
}

/**
 * A start that did not open ([launchUsenetStream]): nothing played yet, so it is this stream's start failure, as an HTTP
 * start's: an automatic pick fails over ([advanceToNextLiveSource]: the row marked dead, the list walked, budgeted), a
 * hand pick or a spent failover shows the box (its Retry starts it again). BACKGROUND: no box, the return starts it again.
 */
private fun PlayerRuntimeController.onUsenetStartFailure(reason: Reason) {
    val failure = usenetFailure(reason) ?: return hideUsenetOpening()
    if (advanceToNextLiveSource(failure, FailureReason.NO_START)) return
    showUsenetBox(failure)
}

/** A session that died after it played ([reopenUsenet]): the box, its Retry opens it again. BACKGROUND: no box. */
private fun PlayerRuntimeController.showUsenetFailure(reason: Reason) {
    usenetFailure(reason)?.let { showUsenetBox(it) } ?: hideUsenetOpening()
}

/** The box's failure for [reason]: the reason's words and Sources marking; null for BACKGROUND. */
private fun PlayerRuntimeController.usenetFailure(reason: Reason): PlaybackFailure? =
    usenetFailureMessage(reason)?.let { playbackFailure(usenetFailureCause(reason), it) }

private fun PlayerRuntimeController.showUsenetBox(failure: PlaybackFailure) {
    _uiState.update { it.copy(error = failure, showLoadingOverlay = false, loadingProgress = null) }
}

/** Out of the foreground: no box, the return opens it again ([reopenUsenetAfterBackground]). */
private fun PlayerRuntimeController.hideUsenetOpening() {
    _uiState.update { it.copy(showLoadingOverlay = false, loadingProgress = null) }
}

/** Opens [handle]; on a refusal calls [onFailure] with its reason and returns null. Cancellation passes through. */
private suspend fun PlayerRuntimeController.openUsenetOrNull(
    handle: String,
    season: Int?,
    episode: Int?,
    onFailure: (Reason) -> Unit
): UsenetSession? = try {
    usenetPlayback.open(handle, season, episode)
} catch (e: CancellationException) {
    throw e
} catch (e: UsenetSessionException) {
    // A superseded open (cancelled while the engine unwound) reports nothing: a newer pick owns the player.
    currentCoroutineContext().ensureActive()
    Log.w(TAG, "Release did not open: ${e.reason}")
    // Leaving the app kills the engine mid-open: whatever that looks like, it is the background refusal (no box; the
    // return opens it again).
    onFailure(if (isInBackground) Reason.BACKGROUND else e.reason)
    null
} catch (e: Exception) {
    currentCoroutineContext().ensureActive()
    Log.w(TAG, "Release did not open: ${e.javaClass.simpleName}")
    onFailure(if (isInBackground) Reason.BACKGROUND else Reason.ENGINE_FAILED)
    null
}

/** The opened file's facts: its name (AFR, mime, subtitle hashing), exact size and own subtitles. */
private fun PlayerRuntimeController.adoptUsenetSession(session: UsenetSession) {
    usenetSessionUrl = session.url
    currentFilename = session.filename
    if (session.size > 0L) currentVideoSize = session.size
    currentStreamResponseHeaders = emptyMap()
    currentStreamMimeType = PlayerMediaSourceFactory.inferMimeType(
        url = session.url,
        filename = session.filename,
        responseHeaders = emptyMap()
    )
    // A switch already carries them on its stream; a start or a reopen adds this session's (a reopen's are new URLs).
    val own = session.subtitles.toStreamSubtitles(currentPlayingStream)
    val ownUrls = own.mapTo(HashSet()) { it.url }
    if (currentStreamSubtitles.none { it.url in ownUrls }) {
        currentStreamSubtitles = currentStreamSubtitles.filterNot { it.id.startsWith("usenet:") } + own
    }
}
