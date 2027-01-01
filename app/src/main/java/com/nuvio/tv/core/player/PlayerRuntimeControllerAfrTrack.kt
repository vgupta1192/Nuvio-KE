@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.nuvio.tv.core.player

import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.Format
import com.nuvio.tv.data.local.AFR_SETTLE_HOLD_MAX_SECONDS
import com.nuvio.tv.data.local.AFR_SETTLE_HOLD_MIN_SECONDS
import com.nuvio.tv.data.local.FrameRateMatchingMode
import com.nuvio.tv.data.local.InternalPlayerEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

// The track-AFR step's absolute ceiling is the settle hold plus this budget.
// Timer-released, never event-gated — cannot deadlock startup. P-F4: the
// budget covers the ~4 s mode-switch wait with margin (the old fixed 8 s
// ceiling = this + the old fixed 2 s hold); less could clip a slow HDMI mode
// change mid-settle. Spec 62 D6: the ceiling grows with the hold, or a long
// hold would be clipped.
private const val TRACK_AFR_SWITCH_BUDGET_MS = 6_000L

/**
 * Settle hold after a real display-mode switch (AFR review R5 / community
 * 0.7.14 QMS stutter report: don't start the A/V pipeline inside the mode
 * transition). Spec 62 H1: the "Wait after display switch" setting, shared by
 * the track path here, the preflight path (startPlaybackThroughAfrGates) and
 * mpv's start (D9).
 */
internal fun afrSettleHoldMs(holdSeconds: Int): Long =
    holdSeconds.coerceIn(AFR_SETTLE_HOLD_MIN_SECONDS, AFR_SETTLE_HOLD_MAX_SECONDS) * 1_000L

/**
 * The part of [holdMs] still to wait at [nowElapsedMs] after the last real display-mode switch at
 * [lastSwitchElapsedMs] (0 = none yet). The hold belongs to the switch, not to the engine that made
 * it (Spec 85: ExoPlayer's pre-start switch before a hop to mpv, whose preflight then finds the
 * panel already in mode).
 */
internal fun afrSettleHoldRemainingMs(holdMs: Long, lastSwitchElapsedMs: Long, nowElapsedMs: Long): Long {
    if (holdMs <= 0L || lastSwitchElapsedMs <= 0L) return 0L
    return (holdMs - (nowElapsedMs - lastSwitchElapsedMs)).coerceIn(0L, holdMs)
}

/** Absolute ceiling on the whole track-AFR step (mode switch wait + [holdMs]). */
internal fun trackAfrDeadlineMs(holdMs: Long): Long = holdMs + TRACK_AFR_SWITCH_BUDGET_MS

/**
 * nt6 AFR option 1: frame-rate matching driven by ExoPlayer's reported track
 * format instead of a MediaExtractor/NextLib network probe.
 *
 * Called from the tracks-changed handler the moment the selected video
 * format's frameRate is known — which is during preparation, before the first
 * frame renders. ExoPlayer has already parsed the container (including
 * moov-at-end MP4s, which its range-seeking handles and the blocking
 * MediaExtractor probe did not), so the value is free and always available at
 * exactly the right moment.
 *
 * Start gating: initializePlayer holds playWhenReady false through prepare()
 * and the first STATE_READY (or first frame) start site sets it true, so a
 * start may already have fired when the track format arrives. Arming the gate
 * therefore also pauses the player for the switch window — a paused ExoPlayer
 * still renders the first frame and still reaches STATE_READY.
 * While a track-driven switch is in flight the start sites stand down
 * (afrTrackSwitchInFlight); when the switch settles,
 * resumePlaybackAfterTrackAfrIfHeld() starts playback if the first frame
 * arrived during the hold, otherwise the normal onRenderedFirstFrame /
 * tunneled READY path starts it with the gate now open. If the deadline
 * expires the finally block releases the gate regardless. The 12 s
 * first-frame watchdog (armed at READY) waits while this gate or the preflight
 * settle hold is in flight, so the hold (up to 10 s + the 6 s budget) is never
 * force-started; both gates are timer-bounded, so that wait ends.
 *
 * When the display already shows the mode the switch would pick, nothing is held or quiesced
 * (upstream ysosrs d14c13cbc, A8 Y1-8): the hold and the audio disable would only reopen a
 * passthrough output for no switch. The rate is still cached and the mode still published.
 */
internal fun PlayerRuntimeController.maybeRunTrackFormatAfr(rawFps: Float, format: Format) {
    if (currentInternalPlayerEngine != InternalPlayerEngine.EXOPLAYER) return
    if (trackAfrAttemptedForCurrentStream) return
    if (afrModeAppliedPreStart) {
        // C-2 validate-and-correct: if the applied mode came from a provisional
        // head seed or a saved rate (A8 Y2-3: the filename-keyed cache can hold
        // another file's rate), check ExoPlayer's real reported rate against it. Match ->
        // promote the seed to the persistent cache so the next play is a real
        // hit even unwarmed. Mismatch -> clear the pre-start flags and fall
        // through into the switch body below to correct the panel (the clean
        // pre-prepare switch to the wrong rate is discarded; the correction is
        // today's miss-path switch). rawFps <= 0 / < 20 is unvalidatable: keep
        // the seed rather than tear down a plausibly-correct mode.
        val seeded = afrSeededRateRaw
        if (seeded <= 0f) return
        if (rawFps < 20f) {
            Log.w(PlayerRuntimeController.TAG, "AFR seed: cannot validate (track rawFps=$rawFps); keeping seeded mode")
            return
        }
        val snappedSeed = FrameRateUtils.snapToStandardRate(seeded)
        val snappedTrack = FrameRateUtils.snapToStandardRate(rawFps)
        if (snappedSeed == snappedTrack) {
            Log.i(PlayerRuntimeController.TAG, "AFR seed validated: seeded=$seeded track=$rawFps (promoting to cache)")
            AfrFpsCache.cacheFrameRate(
                currentStreamUrl,
                currentHeaders,
                FrameRateUtils.FrameRateDetection(
                    raw = rawFps,
                    snapped = snappedTrack,
                    videoWidth = format.width.takeIf { it > 0 },
                    videoHeight = format.height.takeIf { it > 0 }
                ),
                currentFilename
            )
            return
        }
        Log.w(
            PlayerRuntimeController.TAG,
            "AFR seed MISMATCH: seeded=$seeded ($snappedSeed) track=$rawFps ($snappedTrack); correcting via track-format switch"
        )
        afrModeAppliedPreStart = false
        afrSeededRateRaw = 0f
    }
    if (rawFps <= 0f) return
    // Mirror of the FrameRateUtils floor, applied before the cache write below so a
    // bogus rate from a broken source is never persisted for the next play.
    if (rawFps < 20f) {
        Log.w(PlayerRuntimeController.TAG, "Track AFR: ignoring implausible frame rate ${rawFps}fps")
        trackAfrAttemptedForCurrentStream = true
        return
    }
    if (_uiState.value.frameRateMatchingMode == FrameRateMatchingMode.OFF) return
    if (_uiState.value.afrProbeRunning) return
    // Too late: playback is already running. A mid-playback mode switch is the
    // known black-screen/stutter risk this design avoids; skip rather than
    // switch under a live pipeline.
    if (hasRenderedFirstFrame && _exoPlayer?.isPlaying == true) {
        Log.d(
            PlayerRuntimeController.TAG,
            "Track AFR: playback already running, skipping display-mode switch (fps=$rawFps)"
        )
        trackAfrAttemptedForCurrentStream = true
        return
    }
    val activity = currentHostActivity()
    if (activity == null) {
        Log.w(PlayerRuntimeController.TAG, "Track AFR skipped: host activity unavailable")
        return
    }

    // The decision and the switch share their inputs: the target rate, size and resolution-matching
    // setting are read once, and a "no switch" decision skips the switch (it never runs unheld).
    val snapped = FrameRateUtils.snapToStandardRate(rawFps)
    val targetFrameRate = FrameRateUtils.refineFrameRateForDisplay(
        activity = activity,
        detectedFps = snapped,
        prefer23976Near24 = FrameRateUtils.prefers23976(rawFps)
    )
    val videoWidth = format.width.takeIf { it > 0 }
    val videoHeight = format.height.takeIf { it > 0 }
    val resolutionMatching = currentPlayerSettings.resolutionMatchingEnabled
    val needsSwitch = trackAfrHolds(
        FrameRateUtils.wouldSwitchDisplayMode(activity, targetFrameRate, videoWidth, videoHeight, resolutionMatching)
    )
    // Kept now, in the same Main step as the decision: recording the original cancels a previous player's pending
    // exit restore before it can fire under this unheld start (review e33b4d3e).
    val keptMode = if (needsSwitch) null else FrameRateUtils.keepCurrentDisplayMode(activity)

    trackAfrAttemptedForCurrentStream = true
    afrTrackSwitchInFlight = needsSwitch
    // Engage the gate for real: the start sites stand down from here on, but
    // one may already have set playWhenReady true (the first STATE_READY), and
    // without this the player would keep starting under the switch. The guards
    // above ensure playback is not already running; setting an already-false
    // value is a no-op when no start has fired yet or on the startPaused flow.
    if (needsSwitch) _exoPlayer?.playWhenReady = false
    // P-F3: stamp this attempt with the current stream's generation; the
    // finally block stands down if a per-stream reset happened meanwhile.
    val startGeneration = afrTrackGeneration
    // Fix 1: set true only if we actually disable audio for the switch, so
    // the finally re-enables exactly what was disabled and can never latch a
    // muted state on an unrelated exit path.
    var audioQuiesced = false
    var switchStartElapsedMs = 0L
    // Spec 50 I6 review 740b6c39: AfrNoisyPolicy's window opens only on a real mode change (not on audio quiescing).
    var displayModeSwitched = false

    // One read of the live settings, so the deadline and the hold below agree.
    val settleHoldMs = afrSettleHoldMs(currentPlayerSettings.afrSettleHoldSeconds)
    val deadlineMs = trackAfrDeadlineMs(settleHoldMs)
    // The cache key of the stream these tracks belong to: a switch to another stream can land
    // while the coroutine below suspends.
    val streamUrl = currentStreamUrl
    val streamHeaders = currentHeaders
    val streamFilename = currentFilename

    scope.launch {
        try {
            withTimeoutOrNull(deadlineMs) {
                val playerSettings = sessionPlayerSettings.first()
                val initialDisplayModeId = withContext(Dispatchers.Main) {
                    activity.window?.decorView?.display?.mode?.modeId
                }

                Log.d(
                    PlayerRuntimeController.TAG,
                    "Track AFR: raw=$rawFps snapped=$snapped target=$targetFrameRate " +
                        "size=${format.width}x${format.height}"
                )

                // The cache had exactly one writer in the whole app, and it sat
                // inside the MPV-only probing preflight. The ExoPlayer branch
                // calls the read-only variant, so on the default engine the
                // cache could never be populated: every playback logged
                // "AFR cache preflight: miss" and paid the full post-prepare
                // mode switch and settle. Eight for eight on 21 Jul 2026, which
                // was the steady state rather than eight cold starts.
                //
                // Writing here costs nothing on this play and lets the NEXT
                // play of the same title take the preflight's hit path, where
                // the switch happens before prepare and the settle overlaps
                // loading instead of following it. Dimensions come from the
                // same format used for the switch below, so a later hit
                // preflights with the size that actually applied.
                // Spec 131 D10: not for a stream rejected as a placeholder meanwhile (the clip's rate
                // under the film's filename would switch every later play of the release), nor once a
                // new stream started (the failover's switch resets the reject flag before this resumes;
                // a torrent switch changes the URL at once but bumps the generation only at its init).
                if (trackAfrMayCache(
                        startGeneration, afrTrackGeneration, placeholderRejectedForStream,
                        sameStreamUrl = streamUrl == currentStreamUrl
                    )
                ) {
                    AfrFpsCache.cacheFrameRate(
                        streamUrl,
                        streamHeaders,
                        FrameRateUtils.FrameRateDetection(
                            raw = rawFps,
                            snapped = snapped,
                            videoWidth = videoWidth,
                            videoHeight = videoHeight
                        ),
                        streamFilename
                    )
                }

                // A rebuild since the launch (a recovery rung, the Spec 85 mpv hop) started a new
                // stream generation: its own start owns the display switch and the settle hold.
                if (afrTrackGeneration != startGeneration) return@withTimeoutOrNull

                // Fix 1: quiesce audio across the HDMI mode switch. On the
                // Shield, switching display mode tears the audio output down
                // under a live AudioTrack, producing AudioSink write failures
                // (-6) that media3 recovers from but which are the fragile
                // window for passthrough corruption. Releasing the AudioTrack
                // before the switch removes the live-track teardown entirely
                // (skip rules: trackAfrQuiescesAudio).
                if (trackAfrQuiescesAudio(needsSwitch, isAudioDisabledForCurrentPlayback, tunnelsCurrentPlayback(playerSettings))) {
                    withContext(Dispatchers.Main) {
                        _exoPlayer?.let { p ->
                            p.trackSelectionParameters = p.trackSelectionParameters
                                .buildUpon()
                                .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true)
                                .build()
                        }
                    }
                    audioQuiesced = true
                    switchStartElapsedMs = android.os.SystemClock.elapsedRealtime()
                }

                // No switch ahead: publish the mode the display already shows, never switch under the
                // unheld start.
                val result = if (needsSwitch) {
                    FrameRateUtils.matchFrameRateAndWait(
                        activity = activity,
                        frameRate = targetFrameRate,
                        videoWidth = videoWidth,
                        videoHeight = videoHeight,
                        resolutionMatchingEnabled = resolutionMatching
                    )
                } else {
                    keptMode
                }

                if (result != null) {
                    val switchedDisplayMode = initialDisplayModeId != null &&
                        initialDisplayModeId != result.appliedMode.modeId
                    _uiState.update {
                        it.copy(
                            displayModeInfo = DisplayModeInfo(
                                width = result.appliedMode.physicalWidth,
                                height = result.appliedMode.physicalHeight,
                                refreshRate = result.appliedMode.refreshRate
                            ),
                            showDisplayModeInfo = true
                        )
                    }
                    refreshOsdTechBadges()
                    if (switchedDisplayMode) {
                        displayModeSwitched = true
                        lastAfrModeSwitchElapsedMs = android.os.SystemClock.elapsedRealtime()
                        Log.d(
                            PlayerRuntimeController.TAG,
                            "Track AFR: display mode switched; holding playback start ${settleHoldMs}ms"
                        )
                        delay(settleHoldMs)
                        val sinceSwitchMs = if (switchStartElapsedMs > 0L) {
                            android.os.SystemClock.elapsedRealtime() - switchStartElapsedMs
                        } else {
                            -1L
                        }
                        Log.d(
                            PlayerRuntimeController.TAG,
                            "Track AFR settle complete: elapsedSinceSwitchMs=" + sinceSwitchMs +
                                " audioQuiesced=" + audioQuiesced +
                                " firstFrame=" + hasRenderedFirstFrame
                        )
                    }
                }
            } ?: Log.w(
                PlayerRuntimeController.TAG,
                "Track AFR exceeded absolute deadline (${deadlineMs}ms); releasing start gate"
            )
        } finally {
            // P-F3: act only if this coroutine still belongs to the current
            // stream — an old stream's finally otherwise collapses the new
            // stream's start-hold (and could start held playback early).
            if (afrTrackGeneration == startGeneration) {
                afrTrackSwitchInFlight = false
                if (displayModeSwitched) {
                    lastAfrModeSwitchElapsedMs = android.os.SystemClock.elapsedRealtime()
                }
                // The frame-rate badge and toast were held while the mode switched.
                refreshOsdTechBadges()
                // Fix 1: symmetric re-enable. Only touch audio if we disabled
                // it above; runs on every exit path (success, deadline, reset,
                // cancellation). Deliberately non-suspending: `scope` is
                // Main-dispatched so this already runs on Main, and a suspend
                // point here would throw on entry when the job is cancelled
                // and skip the re-enable and the held-playback resume.
                if (audioQuiesced) {
                    _exoPlayer?.let { p ->
                        p.trackSelectionParameters = p.trackSelectionParameters
                            .buildUpon()
                            .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, false)
                            .build()
                    }
                }
                // Nothing was held when no switch was ahead; the start sites ran with the gate open.
                if (needsSwitch) resumePlaybackAfterTrackAfrIfHeld()
            }
        }
    }
}

/**
 * Spec 164 S5 (A8 Y1-8): whether track AFR holds the start, given [FrameRateUtils.wouldSwitchDisplayMode]'s answer.
 * An unreadable display (null) holds as before the port.
 */
internal fun trackAfrHolds(wouldSwitch: Boolean?): Boolean = wouldSwitch ?: true

/**
 * Fix 1 / A8 Y1-8: whether track AFR disables audio across the switch. Only for a switch ahead, never under an
 * already-audio-disabled stream (don't fight that state machine) or under tunneling (the tunnel clock is the audio
 * track).
 */
internal fun trackAfrQuiescesAudio(needsSwitch: Boolean, audioDisabled: Boolean, tunneling: Boolean): Boolean =
    needsSwitch && !audioDisabled && !tunneling

/**
 * If the first frame rendered (or tunneled READY fired) while the track-AFR
 * gate held playback paused, start playback now with the same guards the
 * normal start sites use. If the frame hasn't arrived yet, do nothing — the
 * normal onRenderedFirstFrame / tunneled READY path starts playback, its gate
 * now open.
 */
internal fun PlayerRuntimeController.resumePlaybackAfterTrackAfrIfHeld() {
    val player = _exoPlayer ?: return
    if (!hasRenderedFirstFrame) return
    if (userPausedManually) return
    if (player.playWhenReady) return
    // Spec 62 H1: a preflight settle hold still running starts playback from its own timer.
    if (afrSettleHoldInFlight) return
    Log.d(PlayerRuntimeController.TAG, "Track AFR: settle complete; starting held playback")
    // One play call (Spec 142 D2, F14): from this coroutine Media3 reports onIsPlayingChanged(true)
    // synchronously, the progress job's first tick runs inside it (Main.immediate) and the runtime
    // check may pause on its warning; a second play call here would undo that pause.
    player.play()
}

/**
 * Spec 131 D10: whether the track-format AFR coroutine started at [startGeneration] may still cache its
 * detection: the same stream (its URL unchanged, [sameStreamUrl], and [currentGeneration], bumped by every
 * new stream's init) and not rejected as a placeholder. A rebuild of the same stream also bumps the
 * generation; its own track AFR caches then.
 */
internal fun trackAfrMayCache(
    startGeneration: Int,
    currentGeneration: Int,
    placeholderRejected: Boolean,
    sameStreamUrl: Boolean
): Boolean = sameStreamUrl && startGeneration == currentGeneration && !placeholderRejected
