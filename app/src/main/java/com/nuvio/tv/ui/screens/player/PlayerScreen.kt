@file:OptIn(
    ExperimentalTvMaterial3Api::class,
    androidx.compose.ui.ExperimentalComposeUiApi::class
)

package com.nuvio.tv.ui.screens.player

import com.nuvio.tv.core.util.contextUiStrings
import com.nuvio.tv.ui.components.marquee.LocalMarqueeToast
import com.nuvio.tv.ui.components.marquee.MarqueeLoadingScreen
import com.nuvio.tv.ui.components.marquee.formatRatingScore
import com.nuvio.tv.ui.util.dpadEndKey
import com.nuvio.tv.ui.util.dpadStartKey
import com.nuvio.tv.ui.util.holdReleaseStep
import com.nuvio.tv.ui.util.isSelectKey
import com.nuvio.tv.ui.util.localizedGenreLabel
import com.nuvio.tv.ui.util.requestFocusAfterFrames
import com.nuvio.tv.ui.theme.NuvioMotion

import com.nuvio.tv.ui.theme.NuvioTheme

import android.view.KeyEvent
import android.view.View
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.produceState
import com.nuvio.tv.core.stream.RecentFailures
import com.nuvio.tv.domain.artwork.ArtworkType
import com.nuvio.tv.domain.model.Stream
import com.nuvio.tv.ui.artwork.LocalArtworkPicks
import com.nuvio.tv.ui.artwork.pickedAddress
import com.nuvio.tv.ui.components.sources.SourceFailureMark
import com.nuvio.tv.ui.components.sources.SourceFailureMarks
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.zIndex
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.media3.common.Tracks
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Icon
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import com.nuvio.tv.R
import com.nuvio.tv.data.local.InternalPlayerEngine
import com.nuvio.tv.core.assessment.NETWORK_TEST_STEPS
import com.nuvio.tv.core.assessment.networkTestDisplayStep
import com.nuvio.tv.core.assessment.networkTestMinutesLeft
import com.nuvio.tv.core.player.thumbnail.SeekThumbnailPreferences
import com.nuvio.tv.core.player.thumbnail.SeekThumbnails
import com.nuvio.tv.data.local.LibassRenderType
import com.nuvio.tv.data.local.OsdControlsLayout
import com.nuvio.tv.data.local.SubtitleStyleSettings
import com.nuvio.tv.domain.model.Subtitle
import com.nuvio.tv.domain.model.WatchProgress
import com.nuvio.tv.ui.components.LoadingIndicator
import com.nuvio.tv.ui.components.SleepTimerCardHost
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.media3.exoplayer.ExoPlayer
import io.github.peerless2012.ass.media.widget.AssSubtitleView
import androidx.compose.ui.graphics.graphicsLayer
import com.nuvio.tv.core.player.findCurrentStreamIndex
import com.nuvio.tv.ui.components.rememberAmbientAccentProvider
import com.nuvio.tv.ui.components.sources.SourceRowMarker
import com.nuvio.tv.ui.components.sources.SourcesPanelSheet
import com.nuvio.tv.ui.components.sources.StreamSourcesPanel
import com.nuvio.tv.ui.components.rememberRawSvgPainter
import com.nuvio.tv.core.player.AspectMode
import com.nuvio.tv.core.player.BarSample
import com.nuvio.tv.core.player.BlackBarTracker
import com.nuvio.tv.core.player.CustomStretchMemory
import com.nuvio.tv.core.player.VideoContentRect
import com.nuvio.tv.core.player.captureVideoLuma
import com.nuvio.tv.core.player.exoVideoSurfaceView
import com.nuvio.tv.core.player.setExoCustomStretchRect
import com.nuvio.tv.core.player.FailoverNotice
import com.nuvio.tv.core.player.triedFor
import com.nuvio.tv.core.player.NuvioMpvSurfaceView
import com.nuvio.tv.core.player.PlaybackTimelineState
import com.nuvio.tv.core.player.PlayerEvent
import com.nuvio.tv.core.player.PlayerExitReason
import com.nuvio.tv.core.player.PlayerRuntimeController
import com.nuvio.tv.core.player.PlayerScrubRates
import com.nuvio.tv.core.player.PlayerSubtitleUtils
import com.nuvio.tv.core.player.PostPlayMode
import com.nuvio.tv.core.player.SUBTITLE_DELAY_STEP_MS
import com.nuvio.tv.core.player.SubtitleBox
import com.nuvio.tv.core.player.SubtitleSyncCue
import com.nuvio.tv.core.player.addExoAspectLayoutChangeListener
import com.nuvio.tv.core.player.applyExoAspectMode
import com.nuvio.tv.core.player.bindExoSubtitleView
import com.nuvio.tv.core.player.canBeSecondSubtitle
import com.nuvio.tv.core.player.applySubtitleLook
import com.nuvio.tv.core.player.getAssHandlerCompat
import com.nuvio.tv.core.player.isSkipIntroCanFocus
import com.nuvio.tv.core.player.sleepHeldByPicker
import com.nuvio.tv.core.util.appDirectionParagraph

/** How long the network test's notice stays (Spec 33, approved stage t-notice: 4 s). */
private const val NETWORK_TEST_NOTICE_MS = 4_000L
/** Spec 173 D15: how long the first Back's "press again" window stays open. */
private const val EXIT_CONFIRM_WINDOW_MS = 3_000L

@Composable
fun PlayerScreen(
    viewModel: PlayerViewModel = hiltViewModel(),
    onBackPress: (currentVideoId: String?, currentSeason: Int?, currentEpisode: Int?, autoPlayEnabled: Boolean, playbackCompleted: Boolean) -> Unit,
    onPlaybackErrorBack: () -> Unit = { onBackPress(null, null, null, false, false) },
    onPlaybackEnded: ((nextVideoId: String?, nextSeason: Int?, nextEpisode: Int?, exitReason: PlayerExitReason?) -> Unit)? = null,
    /** Spec 33 D7: opens Settings › Buffer & network over the film; null = Settings is locked (no chip). */
    onOpenNetworkSettings: (() -> Unit)? = null,
    /**
     * Spec 164 P5 (Arshad 404603cb): the episode playing now, on start and after every in-player switch, so a
     * player restored after process death (Spec 113 D1: never started) leaves for Details on that episode.
     */
    onPlayingEpisodeChanged: (season: Int?, episode: Int?) -> Unit = { _, _ -> }
) {
    val uiState by viewModel.uiState.collectAsState()
    LaunchedEffect(uiState.currentSeason, uiState.currentEpisode) {
        onPlayingEpisodeChanged(uiState.currentSeason, uiState.currentEpisode)
    }
    // Spec 97 X6: hide addon and service names on this TV's player surfaces.
    val hideSourceNames by viewModel.hideSourceNames.collectAsState()
    val userSubtitleFonts by viewModel.userSubtitleFonts.collectAsState()
    val lifecycleOwner = LocalLifecycleOwner.current
    val context = LocalContext.current
    val isRtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    // Side panels (Episodes, Sources) dock at the end edge and slide in from and out to it: the left in RTL (Spec 192 D13).
    val sidePanelEnter = slideInHorizontally(animationSpec = tween(220), initialOffsetX = { if (isRtl) -it else it })
    val sidePanelExit = slideOutHorizontally(animationSpec = tween(220), targetOffsetX = { if (isRtl) -it else it })
    val containerFocusRequester = remember { FocusRequester() }
    val playPauseFocusRequester = remember { FocusRequester() }
    val progressBarFocusRequester = remember { FocusRequester() }
    // Spec 173 Minimal: its icon row's entry (Up from the bar; Down from the skip pill or card).
    val osdRowEntryFocusRequester = remember { FocusRequester() }
    val skipIntroFocusRequester = remember { FocusRequester() }
    val moreFocusRequester = remember { FocusRequester() }
    val episodesButtonFocusRequester = remember { FocusRequester() }
    val sourcesButtonFocusRequester = remember { FocusRequester() }
    val previousEpisodeButtonFocusRequester = remember { FocusRequester() }
    val nextEpisodeButtonFocusRequester = remember { FocusRequester() }
    // The OSD button that opened a panel: focus returns to it when the panel closes (Arshad
    // 2026-10-09, wave F), as the tray's Back returns to More. The episode-change confirm panel uses
    // it too, with the OSD's home button for its Play (Spec 177 D1).
    var panelOpenerFocusRequester by remember { mutableStateOf<FocusRequester?>(null) }
    // Spec 173 D1: where the OSD's focus starts: Play (Centred) or the seek bar (Minimal, no Play).
    val minimalOsd = uiState.osdControlsLayout == OsdControlsLayout.MINIMAL
    val osdHomeFocusRequester = if (minimalOsd) progressBarFocusRequester else playPauseFocusRequester
    // Down from the skip pill or the post-play card: the bar (Centred), Minimal's icon row (D9/D10:
    // both sit above it). Hidden controls: none.
    val overlayDownFocusRequester = when {
        !uiState.showControls -> null
        minimalOsd -> osdRowEntryFocusRequester
        else -> progressBarFocusRequester
    }
    var skipButtonActuallyVisible by remember { mutableStateOf(false) }
    var focusMoreAfterTrayClose by remember { mutableStateOf(false) }
    // Back from the Speed or Chapters panel reopens the tray on that pill (Spec 25 Q4); reset when it closes.
    var trayOpenOn by remember { mutableStateOf<TrayPill?>(null) }
    // Pause overlay cast (Spec 25 U6h): UI-local, never a PlayerEvent (every event cancels the
    // overlay, P-6). The chip holding focus, the chip whose person is open, and a chip to focus
    // once composed (Down; Back from the person). Reset each time the overlay shows.
    var pauseCastFocused by remember { mutableStateOf<Int?>(null) }
    var pauseCastDetail by remember { mutableStateOf<Int?>(null) }
    var pauseCastFocusRequest by remember { mutableStateOf<Int?>(null) }
    val pauseCast = remember(uiState.castMembers) { uiState.castMembers.take(PAUSE_CAST_MAX) }
    // Spec 33 D7: the pause screen's Network chip and the network test's notice.
    var pauseNetworkFocused by remember { mutableStateOf(false) }
    val networkChipFocusRequester = remember { FocusRequester() }
    // Saveable: the player's composition is gone while Settings is on top, and focus returns to
    // the chip when the film comes back.
    var focusNetworkChipOnReturn by rememberSaveable { mutableStateOf(false) }
    // Settings opened from the chip: leaving for it keeps the film's display mode (below).
    var leavingForSettings by remember { mutableStateOf(false) }
    var networkTestNotice: String? = null
    var networkChipText: String? = null
    uiState.networkTestResult?.let { result ->
        val connections = pluralStringResource(R.plurals.network_test_connections, result.connections, result.connections)
        networkTestNotice = if (hideSourceNames) {
            stringResource(R.string.network_test_notice_hidden, connections)
        } else {
            stringResource(R.string.network_test_notice, result.service, connections)
        }
        // Hidden on mpv: Buffer & network is an ExoPlayer chip, and the mpv view composed on the
        // way back would load the stream afresh.
        if (onOpenNetworkSettings != null && uiState.internalPlayerEngine != InternalPlayerEngine.MVP_PLAYER) {
            networkChipText = if (hideSourceNames) {
                stringResource(R.string.pause_network_chip_hidden, connections)
            } else {
                stringResource(R.string.pause_network_chip, result.service, connections)
            }
        }
    }
    val nextEpisodeFocusRequester = remember { FocusRequester() }
    var subtitleDelayFocusTarget by remember { mutableStateOf(SubtitleDelayFocusTarget.SLIDER) }
    val subtitleDelayResetFocusRequester = remember { FocusRequester() }
    val subtitleDelaySyncLineFocusRequester = remember { FocusRequester() }
    // The player surface acted on an OK press: its repeats and release are not for whatever takes
    // focus meanwhile (the Sync button, Play as the controls show). A fresh press clears it.
    var confirmPressSpent by remember { mutableStateOf(false) }
    var exitDispatched by remember { mutableStateOf(false) }
    var externalHandoffInProgress by remember { mutableStateOf(false) }
    // Spec 173 D15: Back with nothing open arms for 3 s; a second Back leaves, any other key disarms.
    var exitConfirmArmed by remember { mutableStateOf(false) }
    LaunchedEffect(exitConfirmArmed) {
        if (!exitConfirmArmed) return@LaunchedEffect
        delay(EXIT_CONFIRM_WINDOW_MS)
        exitConfirmArmed = false
    }

    val exitPlayer: () -> Unit = exitPlayer@{
        if (exitDispatched) return@exitPlayer
        exitDispatched = true
        val timeline = viewModel.playbackTimeline.value
        viewModel.stopAndRelease()
        val completed = timeline.isCompleted()
        onBackPress(uiState.currentVideoId, uiState.currentSeason, uiState.currentEpisode, uiState.backTreatsSwitchAsAutoPlay, completed)
    }
    val exitPlayerFromError: () -> Unit = exitPlayerFromError@{
        // The error box's Go Back during an external handoff (Spec 86 R3): the handoff leaves itself.
        if (exitDispatched || externalHandoffInProgress) return@exitPlayerFromError
        exitDispatched = true
        viewModel.stopAndRelease()
        onPlaybackErrorBack()
    }
    // Back or Down in the OSD's More tray: close it and return focus to More.
    val closeTray = {
        focusMoreAfterTrayClose = true
        viewModel.onEvent(PlayerEvent.OnDismissMoreDialog)
    }

    val currentOnPlaybackEnded by rememberUpdatedState(onPlaybackEnded)
    val currentOnBackPress by rememberUpdatedState(onBackPress)
    // The More tray's External player and the error box's (Spec 86 R3).
    val openExternalPlayer: () -> Unit = {
        if (!externalHandoffInProgress) {
            externalHandoffInProgress = true
            val timeline = viewModel.playbackTimeline.value
            val completed = timeline.isCompleted()
            viewModel.launchInExternalPlayer(context, timeline.currentPosition) { launched ->
                externalHandoffInProgress = false
                if (launched && !exitDispatched) {
                    exitDispatched = true
                    currentOnBackPress(
                        uiState.currentVideoId,
                        uiState.currentSeason,
                        uiState.currentEpisode,
                        uiState.backTreatsSwitchAsAutoPlay,
                        completed
                    )
                }
            }
        }
    }
    val endPromptEpisode = uiState.endPromptShown
    val shouldConfirmNextEpisodeOnEnd = endPromptEpisode != null
    val returnToDetailsFromEndPrompt = {
        viewModel.stopAndRelease()
        currentOnBackPress(
            uiState.currentVideoId,
            uiState.currentSeason,
            uiState.currentEpisode,
            true,
            true
        )
    }
    val continueToNextEpisodeFromEndPrompt = {
        val next = endPromptEpisode
        if (next != null) {
            viewModel.stopAndRelease()
            val cb = currentOnPlaybackEnded
            if (cb != null) {
                cb(next.videoId, next.season, next.episode, null)
            } else {
                currentOnBackPress(
                    uiState.currentVideoId,
                    uiState.currentSeason,
                    uiState.currentEpisode,
                    false,
                    true
                )
            }
        }
    }

    // Spec 173 S4: OSD Next / Previous opens a confirm panel before switching.
    var episodeChangeConfirmTarget by remember { mutableStateOf<EpisodeChangeConfirmTarget?>(null) }
    val episodeChangeConfirmEpisode = when (episodeChangeConfirmTarget) {
        EpisodeChangeConfirmTarget.NEXT -> uiState.nextEpisode?.takeIf { it.hasAired }
        EpisodeChangeConfirmTarget.PREVIOUS -> uiState.previousEpisode?.takeIf { it.hasAired }
        null -> null
    }?.takeIf { uiState.error == null && !shouldConfirmNextEpisodeOnEnd }
    val episodeChangeConfirmOpen = episodeChangeConfirmEpisode != null
    // The panel hands focus back to the OSD button that opened it (Spec 173 D17/D20) through the same
    // opener channel the Episodes and Sources panels use (Spec 177 D1): the refocus effect below
    // focuses it once the OSD is back, so nothing here has to remember a pending target.
    val closeEpisodeChangeConfirm = { focus: FocusRequester? ->
        episodeChangeConfirmTarget = null
        if (focus != null) {
            panelOpenerFocusRequester = focus
            // The buttons live in the OSD: bring it back if it auto-hid behind the panel meanwhile.
            // Not a toggle: a second dismiss must not hide what this one shows.
            viewModel.showControls()
        }
    }
    val cancelEpisodeChangeConfirm = {
        closeEpisodeChangeConfirm(
            when (episodeChangeConfirmTarget) {
                EpisodeChangeConfirmTarget.NEXT -> nextEpisodeButtonFocusRequester
                EpisodeChangeConfirmTarget.PREVIOUS -> previousEpisodeButtonFocusRequester
                null -> null
            }
        )
    }
    // Where Back would really leave the player: plain playback, nothing open. Written once and used
    // by both the arming branch of handleBackPress and the pill below, so a panel or an overlay that
    // appears on its own (the pause overlay's timer, the end prompt, an error) hides the prompt and
    // drops the window instead of leaving a prompt on screen for a Back that now does something else.
    val exitConfirmAvailable = !uiState.showControls &&
        !uiState.showLoadingOverlay &&
        uiState.networkTestHold == null &&
        !shouldConfirmNextEpisodeOnEnd &&
        uiState.error == null &&
        uiState.runtimeMismatch == null &&
        !episodeChangeConfirmOpen &&
        !uiState.showAudioOverlay &&
        !uiState.showSubtitleOverlay &&
        !uiState.showSpeedPanel &&
        !uiState.showSleepPanel &&
        !uiState.showChaptersPanel &&
        !uiState.showPauseOverlay &&
        !uiState.showMoreDialog &&
        !uiState.showSubtitleTimingDialog &&
        !uiState.showSubtitleDelayOverlay &&
        !uiState.showSourcesPanel &&
        !uiState.showEpisodesPanel &&
        uiState.postPlayMode == null &&
        !skipButtonActuallyVisible &&
        !uiState.showPlaybackStatsOverlay
    LaunchedEffect(exitConfirmAvailable) {
        if (!exitConfirmAvailable) exitConfirmArmed = false
    }

    // Spec 33 D6 (stage t-hold): the network test hold shows even with the loading overlay
    // or its status turned off, since the start waits on it for a minute or two.
    val networkTestHold = uiState.networkTestHold
    val loadingVisible = (uiState.showLoadingOverlay || networkTestHold != null) && uiState.error == null
    val panelOpen = uiState.panelOpen
    // The loading screen covers the controls, the tray and the subtitle strips, so a key must not
    // act on them unseen (Spec 215 L6-02). What draws over it, or asks a question, keeps its keys.
    val loadingOwnsKeys = loadingVisible && !panelOpen &&
        !shouldConfirmNextEpisodeOnEnd && !episodeChangeConfirmOpen && uiState.runtimeMismatch == null

    // The open sheet of each stream list (Sources; an episode's streams; Spec 65 P1): Back closes
    // it first, and it never outlives its panel. One state per panel, so a sheet left by one is
    // never drawn, even for a frame, by the other.
    val sourcesPanelShown = uiState.showSourcesPanel && uiState.error == null
    val episodeStreamsShown = uiState.showEpisodesPanel && uiState.showEpisodeStreams && uiState.error == null
    // Spec 75 S6: the Sources panels mark a source that failed in the last day; the store is read as
    // a panel opens and again when this session's dead set grows (each failover records first).
    val recentFailures by produceState(
        RecentFailures.EMPTY,
        sourcesPanelShown || episodeStreamsShown,
        uiState.deadSourceStreamUrls
    ) {
        if (sourcesPanelShown || episodeStreamsShown) {
            value = viewModel.recentFailures()
        }
    }
    val uiStrings = remember(context) { contextUiStrings(context) }
    val sourceMarkFor: (Stream) -> SourceFailureMark? = remember(recentFailures, uiState.deadSourceStreamUrls, uiStrings) {
        val dead = uiState.deadSourceStreamUrls
        { stream -> SourceFailureMarks.forRow(stream, recentFailures, dead, uiStrings) }
    }
    val episodeMarkFor: (Stream) -> SourceFailureMark? = remember(recentFailures, uiStrings) {
        { stream -> SourceFailureMarks.forRow(stream, recentFailures, emptySet(), uiStrings) }
    }
    var sourcesSheet by remember { mutableStateOf<SourcesPanelSheet?>(null) }
    var episodeSheet by remember { mutableStateOf<SourcesPanelSheet?>(null) }
    val savedStreamFilters by viewModel.savedStreamFilters.collectAsState(
        initial = com.nuvio.tv.core.stream.SavedStreamFilters.NONE
    )
    LaunchedEffect(sourcesPanelShown) { if (!sourcesPanelShown) sourcesSheet = null }
    // Spec 75 S5: each failover's toast names the reason; the only signal when the loading screen
    // is off. Existing Toast pattern (Arshad 2026-08-30: a silent swap confuses).
    LaunchedEffect(uiState.failoverNotice) {
        val notice = uiState.failoverNotice ?: return@LaunchedEffect
        android.widget.Toast.makeText(
            context,
            appDirectionParagraph(PlaybackFailureCopy.failoverToast(notice.mark, contextUiStrings(context))),
            android.widget.Toast.LENGTH_SHORT
        ).show()
    }
    LaunchedEffect(episodeStreamsShown) { if (!episodeStreamsShown) episodeSheet = null }
    val phonePage = viewModel.phoneSubtitlePage
    val handleBackPress = handleBackPress@{
        if (externalHandoffInProgress || exitDispatched) return@handleBackPress
        // Spec 173 D15: this press consumes the armed window; only the exit branch below may arm a
        // new one, so a Back that dismisses an overlay never leaves a stale window behind.
        val wasExitConfirmArmed = exitConfirmArmed
        exitConfirmArmed = false
        if (uiState.networkTestHold != null) {
            // Spec 33 D6: Back skips the network test this time; the film starts now.
            viewModel.onEvent(PlayerEvent.OnSkipNetworkTest)
        } else if (shouldConfirmNextEpisodeOnEnd) {
            returnToDetailsFromEndPrompt()
        } else if (uiState.error != null) {
            exitPlayerFromError()
        } else if (uiState.runtimeMismatch != null) {
            // Spec 35: Back on the runtime warning = Pick another stream.
            viewModel.onEvent(PlayerEvent.OnRuntimeMismatchChoice(playAnyway = false))
        } else if (episodeChangeConfirmOpen) {
            cancelEpisodeChangeConfirm()
        } else if (uiState.showSubtitleOverlay && phonePage.open.value) {
            phonePage.close() // back to the list
        } else if (uiState.showAudioOverlay || uiState.showSubtitleOverlay) {
            viewModel.onEvent(PlayerEvent.OnDismissTransientOverlay)
        } else if (uiState.showSpeedPanel || uiState.showSleepPanel || uiState.showChaptersPanel) {
            trayOpenOn = when {
                uiState.showSpeedPanel -> TrayPill.SPEED
                uiState.showSleepPanel -> TrayPill.SLEEP
                else -> TrayPill.CHAPTERS
            }
            viewModel.onEvent(PlayerEvent.OnShowMoreDialog)
        } else if (loadingOwnsKeys) {
            // Spec 173: Back during the loading screen leaves at once; only the stats panel draws over it.
            if (uiState.showPlaybackStatsOverlay) viewModel.onEvent(PlayerEvent.OnHidePlaybackStats) else exitPlayer()
        } else if (uiState.showPauseOverlay) {
            val detail = pauseCastDetail
            if (detail != null) {
                // Person view -> overview, that chip focused (stage 11c).
                pauseCastDetail = null
                pauseCastFocusRequest = detail
            } else {
                viewModel.onEvent(PlayerEvent.OnDismissPauseOverlay)
            }
        } else if (uiState.showMoreDialog) {
            closeTray()
        } else if (uiState.showSubtitleTimingDialog) {
            viewModel.onEvent(PlayerEvent.OnDismissSubtitleTimingDialog)
        } else if (uiState.showSubtitleDelayOverlay) {
            viewModel.onEvent(PlayerEvent.OnHideSubtitleDelayOverlay)
        } else if (uiState.showSourcesPanel) {
            if (sourcesSheet != null) {
                sourcesSheet = null
            } else if (uiState.currentStreamUrl.isNullOrBlank()) {
                exitPlayer()
            } else {
                viewModel.onEvent(PlayerEvent.OnDismissSourcesPanel)
            }
        } else if (uiState.showEpisodesPanel) {
            if (uiState.showEpisodeStreams && episodeSheet != null) {
                episodeSheet = null
            } else if (uiState.showEpisodeStreams) {
                viewModel.onEvent(PlayerEvent.OnBackFromEpisodeStreams)
            } else {
                viewModel.onEvent(PlayerEvent.OnDismissEpisodesPanel)
            }
        } else if (uiState.postPlayMode is PostPlayMode.AutoPlay) {
            viewModel.onEvent(PlayerEvent.OnDismissNextEpisodeCard)
            // Transfer focus to skip button if it's still visible; else back to the
            // player surface so the D-pad keeps working (Spec 36/S10, B7-17).
            if (skipButtonActuallyVisible) {
                runCatching { skipIntroFocusRequester.requestFocus() }
            } else {
                runCatching { containerFocusRequester.requestFocus() }
            }
        } else if (skipButtonActuallyVisible && !uiState.showControls) {
            viewModel.onEvent(PlayerEvent.OnDismissSkipIntro)
        } else if (uiState.postPlayMode is PostPlayMode.StillWatching) {
            viewModel.onEvent(PlayerEvent.OnDismissStillWatchingPrompt)
        } else if (uiState.showControls) {
            viewModel.hideControls()
        } else if (uiState.showPlaybackStatsOverlay) {
            viewModel.onEvent(PlayerEvent.OnHidePlaybackStats)
        } else if (uiState.confirmExitPlayer && exitConfirmAvailable && !wasExitConfirmArmed) {
            exitConfirmArmed = true
        } else {
            exitPlayer()
        }
    }

    BackHandler {
        handleBackPress()
    }

    LaunchedEffect(uiState.playbackEnded, uiState.error, uiState.pendingExitReason, shouldConfirmNextEpisodeOnEnd) {
        val explicitReason = uiState.pendingExitReason
        // A Previous press still finding a source (Spec 45) holds the end like a Next search does. Not
        // a key, as postPlayMode is not: a search ending in the sources panel must leave the ended
        // state held under it (a re-run would dispatch Next / exit over the panel).
        val shouldDispatchNatural = uiState.leavesAtEnd(heldForPick = viewModel.controller.sleepHeldByPicker())
        when {
            explicitReason != null -> {
                // As the natural end below: an external player being prepared goes first.
                snapshotFlow { externalHandoffInProgress }.first { !it }
                // Back pressed in the same moment already left.
                if (exitDispatched) return@LaunchedEffect
                exitDispatched = true
                viewModel.stopAndRelease()
                val cb = currentOnPlaybackEnded
                if (cb != null) {
                    cb(null, null, null, explicitReason)
                } else {
                    currentOnBackPress(
                        uiState.currentVideoId,
                        uiState.currentSeason,
                        uiState.currentEpisode,
                        uiState.backTreatsSwitchAsAutoPlay,
                        true
                    )
                }
                viewModel.consumePendingExitReason()
            }
            shouldDispatchNatural -> {
                // The film can end while an external player is prepared (Spec 215 L6-01): a handoff that
                // succeeds leaves itself, one that fails gives this end back. Awaited here rather than a
                // key, so a failed handoff never dispatches an end held for another reason.
                snapshotFlow { externalHandoffInProgress }.first { !it }
                if (exitDispatched) return@LaunchedEffect
                viewModel.stopAndRelease()
                val next = uiState.nextEpisode?.takeIf { it.hasAired }
                val cb = currentOnPlaybackEnded
                if (cb != null) {
                    cb(next?.videoId, next?.season, next?.episode, null)
                } else {
                    currentOnBackPress(
                        uiState.currentVideoId,
                        uiState.currentSeason,
                        uiState.currentEpisode,
                        uiState.backTreatsSwitchAsAutoPlay,
                        true
                    )
                }
            }
        }
    }

    // Spec 222 X3-01: the sleep timer acts on this player while its screen shows.
    LifecycleStartEffect(viewModel) {
        val target = viewModel.controller.sleepTarget
        viewModel.sleepTimer.attach(target)
        onStopOrDispose { viewModel.sleepTimer.detach(target) }
    }
    val sleepCard = viewModel.sleepTimer.card.collectAsState()
    val sleepCardShown by remember(viewModel) {
        derivedStateOf { sleepCard.value?.target === viewModel.controller.sleepTarget }
    }
    LaunchedEffect(sleepCardShown) {
        // The controller closes its own panels; these two are this screen's.
        if (sleepCardShown) {
            exitConfirmArmed = false
            episodeChangeConfirmTarget = null
        }
    }
    // The timer took the focused Next card away: focus goes back to the player.
    var postPlayCardFocused by remember { mutableStateOf(false) }
    val nextCardUp = uiState.postPlayMode is PostPlayMode.AutoPlay
    val nextCardFocusGone = remember(nextCardUp) { !nextCardUp && postPlayCardFocused }
    LaunchedEffect(nextCardUp) {
        if (nextCardFocusGone && !panelOpen) {
            runCatching { (if (uiState.showControls) osdHomeFocusRequester else containerFocusRequester).requestFocus() }
        }
    }

    // Handle lifecycle events
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_PAUSE -> {
                    viewModel.pauseForLifecycle()
                }
                Lifecycle.Event.ON_RESUME -> {
                    // Re-create the MediaSession so media controls work in foreground.
                    // Don't auto-resume playback — let the user press play.
                    viewModel.resumeForLifecycle()
                }
                else -> {}
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    // Bump UI thread priority to THREAD_PRIORITY_DISPLAY (-4) while the player is active.
    // The Linux scheduler favors the thread under CPU pressure (background addon prefetch,
    // Trakt sync, image decode), reducing dropped frames at scene cuts and during decoder
    // spin-up. Restored on dispose so non-player screens stay at default priority.
    DisposableEffect(Unit) {
        val tid = android.os.Process.myTid()
        val previousPriority = runCatching { android.os.Process.getThreadPriority(tid) }.getOrDefault(0)
        runCatching {
            android.os.Process.setThreadPriority(tid, android.os.Process.THREAD_PRIORITY_DISPLAY)
        }
        onDispose {
            runCatching {
                android.os.Process.setThreadPriority(tid, previousPriority)
            }
        }
    }

    // Frame rate matching lifecycle.
    // T-series Build 3 (seek-thumbnail): worker lifecycle. Toggle default OFF; P3 main-file
    // provider, <=1080p SDR only; gate + eligibility live in SeekThumbnails. Log tag ThumbWorker.
    val seekThumbsFlow = remember(context) { SeekThumbnailPreferences.enabledFlow(context) }
    val seekThumbsEnabled = seekThumbsFlow.collectAsState(initial = false)
    // A source switch can keep the URL and change only the headers.
    val seekThumbHeaders = viewModel.getCurrentHeaders()
    LaunchedEffect(seekThumbsEnabled.value, uiState.currentStreamUrl, seekThumbHeaders) {
        SeekThumbnails.stopSession()
        val thumbSourceUrl = uiState.currentStreamUrl
        if (!seekThumbsEnabled.value || thumbSourceUrl.isNullOrBlank()) return@LaunchedEffect
        SeekThumbnails.startWhenEligible(
            context = context.applicationContext,
            url = thumbSourceUrl,
            headers = seekThumbHeaders,
            titleKey = uiState.title,
            playerProvider = { viewModel.exoPlayer }
        )
    }
    DisposableEffect(Unit) { onDispose { SeekThumbnails.stopSession() } }
    val activity = LocalContext.current as? android.app.Activity
    LaunchedEffect(activity) {
        viewModel.attachHostActivity(activity)
        viewModel.startInitialPlaybackIfNeeded()
    }
    DisposableEffect(activity) {
        onDispose {
            viewModel.attachHostActivity(null)
        }
    }
    LaunchedEffect(uiState.frameRateMatchingMode) {
        if (activity != null &&
            uiState.frameRateMatchingMode == com.nuvio.tv.data.local.FrameRateMatchingMode.OFF
        ) {
            com.nuvio.tv.core.player.FrameRateUtils.restoreOriginalDisplayMode(activity)
        }
    }
    // Restore original display mode when leaving the player
    val currentFrameRateMatchingMode by rememberUpdatedState(uiState.frameRateMatchingMode)
    DisposableEffect(activity) {
        onDispose {
            // Spec 33 D7: Settings from the Network chip comes back to this film, so its display
            // mode stays; the restore runs when the player itself is left.
            if (activity != null && !leavingForSettings) {
                if (currentFrameRateMatchingMode == com.nuvio.tv.data.local.FrameRateMatchingMode.START_STOP) {
                    // Spec 93 P1: deferred so the HDR exit (player released by the exit path's
                    // stopAndRelease) settles before the refresh change.
                    com.nuvio.tv.core.player.FrameRateUtils.restoreOriginalDisplayModeAfterExit(activity)
                } else {
                    com.nuvio.tv.core.player.FrameRateUtils.clearOriginalDisplayMode()
                }
            }
        }
    }

    // Request focus for key events when controls visibility or panel state changes
    LaunchedEffect(
        uiState.showControls,
        uiState.showEpisodesPanel,
        uiState.showSourcesPanel,
        uiState.showSubtitleDelayOverlay,
        uiState.showSubtitleTimingDialog,
        uiState.showAudioOverlay,
        uiState.showSubtitleOverlay,
        uiState.showSpeedPanel,
        uiState.showSleepPanel,
        uiState.showChaptersPanel,
        shouldConfirmNextEpisodeOnEnd,
        uiState.runtimeMismatch,
        // A confirm-panel dismiss sets the opener without changing any other key, so the panel closing
        // must re-run this to hand focus back (Spec 177 D1).
        episodeChangeConfirmOpen,
        // Controls shown before a mid-play reload come back when it ends and need focus again.
        loadingOwnsKeys,
    ) {
        // The end prompt, the episode-change confirm and the runtime warning focus their own buttons.
        if (shouldConfirmNextEpisodeOnEnd || episodeChangeConfirmOpen || uiState.runtimeMismatch != null) {
            return@LaunchedEffect
        }
        if (loadingOwnsKeys) {
            runCatching { containerFocusRequester.requestFocus() }
            return@LaunchedEffect
        }
        if (uiState.showControls && !panelOpen &&
            !uiState.showSubtitleDelayOverlay &&
            !uiState.showSubtitleTimingDialog &&
            // Back from Speed / Chapters reopens the tray, which focuses its own pill.
            !uiState.showMoreDialog
        ) {
            // Wait for AnimatedVisibility to finish, then focus the button that opened the closed
            // panel, else Play/Pause or Minimal's bar (a requester not yet attached throws: runCatching).
            kotlinx.coroutines.delay(250)
            val opener = panelOpenerFocusRequester
            panelOpenerFocusRequester = null
            if (opener == null || !runCatching { opener.requestFocus() }.getOrDefault(false)) {
                // Read now, not at launch: the layout may change during the delay.
                val home = if (uiState.osdControlsLayout == OsdControlsLayout.MINIMAL) {
                    progressBarFocusRequester
                } else {
                    playPauseFocusRequester
                }
                runCatching { home.requestFocus() }
            }
        } else if (!uiState.showControls && !panelOpen) {
            // An open panel keeps its focus: a rebuild hides the controls behind it.
            panelOpenerFocusRequester = null
            // When controls are hidden, let skip intro button take focus if visible
            val skipVisible = uiState.activeSkipInterval != null && !uiState.skipIntervalDismissed
            val nextEpisodeVisible = uiState.postPlayMode is PostPlayMode.AutoPlay
            if (!skipVisible && !nextEpisodeVisible) {
                try {
                    containerFocusRequester.requestFocus()
                } catch (e: Exception) {
                    // Focus requester may not be ready yet
                }
            }
            // If skip or next episode card is visible, their own LaunchedEffect will request focus
        }
    }

    // Initial focus on container - the LaunchedEffect above will handle focusing controls
    LaunchedEffect(Unit) {
        containerFocusRequester.requestFocus()
    }
    LaunchedEffect(uiState.showSubtitleDelayOverlay) {
        subtitleDelayFocusTarget = SubtitleDelayFocusTarget.SLIDER
    }
    LaunchedEffect(uiState.showMoreDialog) {
        if (!uiState.showMoreDialog) trayOpenOn = null
    }
    // The pause overlay owns focus on the container until Down: the controls/panels refocus effect
    // skips the container while a Skip Intro interval is active, leaving focus to the pill this
    // overlay hides. Each show starts clean; the open person view stays through the exit fade (no
    // overview flash), but a pending chip request is dropped and a focused chip hands focus back
    // at once, since a resume without a key (MediaSession, engine) shows no controls to take it.
    LaunchedEffect(uiState.showPauseOverlay) {
        // Back from the Settings the Network chip opened: focus returns to the chip. One-shot,
        // whichever way the film comes back (the overlay may be off by then).
        val toChip = focusNetworkChipOnReturn && networkChipText != null
        focusNetworkChipOnReturn = false
        if (uiState.showPauseOverlay) {
            pauseCastFocused = null
            pauseCastDetail = null
            pauseCastFocusRequest = null
            pauseNetworkFocused = false
            if (!toChip || !runCatching { networkChipFocusRequester.requestFocus() }.getOrDefault(false)) {
                runCatching { containerFocusRequester.requestFocus() }
            }
        } else {
            pauseCastFocusRequest = null
            if (pauseCastFocused != null || pauseNetworkFocused) runCatching { containerFocusRequester.requestFocus() }
        }
    }
    // Spec 33 D7 (stage t-notice): the network test's result over the film, once, when it plays
    // (with the loading overlay setting off, that screen can be gone before any picture); the app
    // toast (MarqueeToastHost) at NETWORK_TEST_NOTICE_MS.
    val marqueeToast = LocalMarqueeToast.current
    val noticeDue = uiState.networkTestNoticePending && uiState.isPlaying &&
        !uiState.showLoadingOverlay && uiState.error == null
    LaunchedEffect(noticeDue, networkTestNotice) {
        val notice = networkTestNotice
        if (!noticeDue || notice == null) return@LaunchedEffect
        marqueeToast?.show(notice, NETWORK_TEST_NOTICE_MS)
        viewModel.consumeNetworkTestNotice()
    }
    // Spec 108 (D4 Q4): AutoSync's confirmed no fit, on the app toast for its usual time.
    val autoSyncNoFitMessage = stringResource(R.string.autosync_toast_no_fit)
    LaunchedEffect(uiState.autoSyncNoFitNoticePending) {
        if (!uiState.autoSyncNoFitNoticePending) return@LaunchedEffect
        marqueeToast?.show(autoSyncNoFitMessage)
        viewModel.onEvent(PlayerEvent.OnAutoSyncNoFitNoticeShown)
    }
    LaunchedEffect(episodeChangeConfirmTarget, episodeChangeConfirmEpisode) {
        if (episodeChangeConfirmTarget != null && episodeChangeConfirmEpisode == null) {
            episodeChangeConfirmTarget = null
        }
    }
    // Closing the More tray: focus sits on a tray pill as the tray fades out, and the
    // controls/panels refocus effect (keyed on showControls and the panel flags) does not key on
    // showMoreDialog (that would also take focus on open). Move it to More now and once more
    // after the exit animation (250 ms settle, as that effect).
    LaunchedEffect(focusMoreAfterTrayClose) {
        if (!focusMoreAfterTrayClose) return@LaunchedEffect
        runCatching { moreFocusRequester.requestFocus() }
        delay(250)
        if (!uiState.showMoreDialog && uiState.showControls && uiState.error == null) {
            runCatching { moreFocusRequester.requestFocus() }
        }
        focusMoreAfterTrayClose = false
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .focusRequester(containerFocusRequester)
            .focusable()
            .onPreviewKeyEvent { keyEvent ->
                // Preview is required: focus may have moved since the press (into the timing dialog,
                // onto Play), and then onKeyEvent on this container no longer sees the release,
                // which a tv-material button would take as its own click.
                val press = keyEvent.nativeKeyEvent.let {
                    holdReleaseStep(!confirmPressSpent, it.keyCode, it.action, it.repeatCount)
                }
                confirmPressSpent = !press.ready
                if (press.consume) return@onPreviewKeyEvent true

                if (keyEvent.nativeKeyEvent.keyCode == KeyEvent.KEYCODE_BACK ||
                    keyEvent.nativeKeyEvent.keyCode == KeyEvent.KEYCODE_ESCAPE
                ) {
                    return@onPreviewKeyEvent when (keyEvent.nativeKeyEvent.action) {
                        KeyEvent.ACTION_DOWN -> true
                        KeyEvent.ACTION_UP -> {
                            handleBackPress()
                            true
                        }
                        else -> true
                    }
                }

                // Spec 173 D15: any key other than Back / Escape (both returned above) disarms the
                // exit-confirm pill without consuming the key.
                if (exitConfirmArmed && keyEvent.nativeKeyEvent.action == KeyEvent.ACTION_DOWN) {
                    exitConfirmArmed = false
                }

                if (keyEvent.nativeKeyEvent.keyCode != KeyEvent.KEYCODE_CAPTIONS) {
                    return@onPreviewKeyEvent false
                }

                if (keyEvent.nativeKeyEvent.action != KeyEvent.ACTION_UP) {
                    return@onPreviewKeyEvent true
                }

                if (uiState.showSubtitleDelayOverlay) {
                    viewModel.onEvent(PlayerEvent.OnHideSubtitleDelayOverlay)
                } else if (
                    !uiState.showEpisodesPanel &&
                    !uiState.showSourcesPanel &&
                    !uiState.showAudioOverlay &&
                    !uiState.showSubtitleOverlay &&
                    !uiState.showSubtitleTimingDialog &&
                    !uiState.showSpeedPanel &&
                    !uiState.showSleepPanel &&
                    !uiState.showChaptersPanel &&
                    !episodeChangeConfirmOpen
                ) {
                    viewModel.onEvent(PlayerEvent.OnShowSubtitleOverlay)
                }
                true
            }
            .onKeyEvent { keyEvent ->
                if (loadingOwnsKeys && keyEvent.nativeKeyEvent.action == KeyEvent.ACTION_DOWN &&
                    loadingScreenEatsPress(keyEvent.nativeKeyEvent.keyCode)
                ) {
                    if (isSelectKey(keyEvent.nativeKeyEvent.keyCode)) confirmPressSpent = true
                    return@onKeyEvent true
                }
                if (uiState.showSubtitleDelayOverlay) {
                    if (keyEvent.nativeKeyEvent.action == KeyEvent.ACTION_DOWN) {
                        when (subtitleDelayFocusTarget) {
                            SubtitleDelayFocusTarget.SLIDER -> {
                                when (keyEvent.nativeKeyEvent.keyCode) {
                                    KeyEvent.KEYCODE_DPAD_LEFT -> {
                                        viewModel.onEvent(PlayerEvent.OnAdjustSubtitleDelay(-SUBTITLE_DELAY_STEP_MS))
                                        return@onKeyEvent true
                                    }
                                    KeyEvent.KEYCODE_DPAD_RIGHT -> {
                                        viewModel.onEvent(PlayerEvent.OnAdjustSubtitleDelay(SUBTITLE_DELAY_STEP_MS))
                                        return@onKeyEvent true
                                    }
                                    KeyEvent.KEYCODE_DPAD_DOWN -> {
                                        subtitleDelayFocusTarget = SubtitleDelayFocusTarget.SYNC_LINE
                                        return@onKeyEvent true
                                    }
                                    KeyEvent.KEYCODE_DPAD_CENTER,
                                    KeyEvent.KEYCODE_ENTER,
                                    KeyEvent.KEYCODE_NUMPAD_ENTER,
                                    KeyEvent.KEYCODE_DPAD_UP -> {
                                        return@onKeyEvent true
                                    }
                                }
                            }
                            SubtitleDelayFocusTarget.RESET -> {
                                val towardSyncLine = dpadEndKey(isRtl)
                                val awayFromSyncLine = dpadStartKey(isRtl)
                                when (keyEvent.nativeKeyEvent.keyCode) {
                                    KeyEvent.KEYCODE_DPAD_CENTER,
                                    KeyEvent.KEYCODE_ENTER,
                                    KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                                        viewModel.onEvent(PlayerEvent.OnResetSubtitleDelay())
                                        subtitleDelayFocusTarget = SubtitleDelayFocusTarget.SLIDER
                                        return@onKeyEvent true
                                    }
                                    KeyEvent.KEYCODE_DPAD_UP -> {
                                        subtitleDelayFocusTarget = SubtitleDelayFocusTarget.SLIDER
                                        return@onKeyEvent true
                                    }
                                    towardSyncLine -> {
                                        subtitleDelayFocusTarget = SubtitleDelayFocusTarget.SYNC_LINE
                                        return@onKeyEvent true
                                    }
                                    KeyEvent.KEYCODE_DPAD_DOWN,
                                    awayFromSyncLine -> {
                                        return@onKeyEvent true
                                    }
                                }
                            }
                            SubtitleDelayFocusTarget.SYNC_LINE -> {
                                val towardReset = dpadStartKey(isRtl)
                                val awayFromReset = dpadEndKey(isRtl)
                                when (keyEvent.nativeKeyEvent.keyCode) {
                                    KeyEvent.KEYCODE_DPAD_CENTER,
                                    KeyEvent.KEYCODE_ENTER,
                                    KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                                        subtitleDelayFocusTarget = SubtitleDelayFocusTarget.SLIDER
                                        confirmPressSpent = true
                                        viewModel.onEvent(PlayerEvent.OnShowSubtitleTimingDialog)
                                        return@onKeyEvent true
                                    }
                                    KeyEvent.KEYCODE_DPAD_UP -> {
                                        subtitleDelayFocusTarget = SubtitleDelayFocusTarget.SLIDER
                                        return@onKeyEvent true
                                    }
                                    towardReset -> {
                                        subtitleDelayFocusTarget = SubtitleDelayFocusTarget.RESET
                                        return@onKeyEvent true
                                    }
                                    KeyEvent.KEYCODE_DPAD_DOWN,
                                    awayFromReset -> {
                                        return@onKeyEvent true
                                    }
                                }
                            }
                        }
                    }
                    if (keyEvent.nativeKeyEvent.action == KeyEvent.ACTION_UP &&
                        (keyEvent.nativeKeyEvent.keyCode == KeyEvent.KEYCODE_DPAD_LEFT ||
                            keyEvent.nativeKeyEvent.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT)
                    ) {
                        return@onKeyEvent true
                    }
                    if (keyEvent.nativeKeyEvent.keyCode != KeyEvent.KEYCODE_BACK) {
                        // While open, consume all non-back keys to avoid accidental dismissal.
                        return@onKeyEvent true
                    }
                }

                // When a side panel or dialog is open, let it handle all keys
                val panelOrDialogOpen = panelOpen ||
                        uiState.showSubtitleDelayOverlay || uiState.showSubtitleTimingDialog ||
                        uiState.showMoreDialog ||
                        shouldConfirmNextEpisodeOnEnd ||
                        episodeChangeConfirmOpen ||
                        uiState.runtimeMismatch != null ||
                        // Spec 75 S4: the error box's two buttons take D-pad Left/Right (no seek).
                        uiState.error != null ||
                        uiState.postPlayMode is PostPlayMode.StillWatching
                if (panelOrDialogOpen) return@onKeyEvent false

                if (uiState.showPauseOverlay) {
                    val action = pauseOverlayKeyAction(
                        keyCode = keyEvent.nativeKeyEvent.keyCode,
                        isKeyDown = keyEvent.nativeKeyEvent.action == KeyEvent.ACTION_DOWN,
                        focusedChip = pauseCastFocused,
                        chipCount = pauseCast.size,
                        detailOpen = pauseCastDetail != null,
                        isRtl = isRtl,
                        hasNetworkChip = networkChipText != null,
                        networkChipFocused = pauseNetworkFocused
                    )
                    return@onKeyEvent when (action) {
                        PauseKeyAction.RESUME -> {
                            if (isSelectKey(keyEvent.nativeKeyEvent.keyCode)) confirmPressSpent = true
                            viewModel.onEvent(PlayerEvent.OnPlayPause)
                            true
                        }
                        PauseKeyAction.DISMISS -> {
                            viewModel.onEvent(PlayerEvent.OnDismissPauseOverlay)
                            true
                        }
                        PauseKeyAction.FOCUS_CAST -> {
                            pauseCastFocusRequest = 0
                            true
                        }
                        PauseKeyAction.FOCUS_NETWORK -> {
                            runCatching { networkChipFocusRequester.requestFocus() }
                            true
                        }
                        PauseKeyAction.LEAVE_CHIPS -> {
                            runCatching { containerFocusRequester.requestFocus() }
                            true
                        }
                        PauseKeyAction.CONSUME -> true
                        PauseKeyAction.PASS -> false
                    }
                }

                if (keyEvent.nativeKeyEvent.action == KeyEvent.ACTION_UP) {
                    when (keyEvent.nativeKeyEvent.keyCode) {
                        KeyEvent.KEYCODE_DPAD_LEFT,
                        KeyEvent.KEYCODE_DPAD_RIGHT -> {
                            if (!uiState.showControls) {
                                viewModel.onEvent(PlayerEvent.OnCommitPreviewSeek)
                                return@onKeyEvent true
                            }
                        }
                        // Seek review F2: media FF/RW commit on release, matching
                        // the DPAD preview/commit model.
                        KeyEvent.KEYCODE_MEDIA_FAST_FORWARD,
                        KeyEvent.KEYCODE_MEDIA_REWIND -> {
                            viewModel.onEvent(PlayerEvent.OnCommitPreviewSeek)
                            return@onKeyEvent true
                        }
                    }
                    return@onKeyEvent false
                }

                if (keyEvent.nativeKeyEvent.action == KeyEvent.ACTION_DOWN) {
                    when (keyEvent.nativeKeyEvent.keyCode) {
                        KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                            // A focused control takes its own OK before this. With the controls up
                            // and focus still here (they are fading in), the press only moves it to them.
                            confirmPressSpent = true
                            if (uiState.showControls) {
                                runCatching { osdHomeFocusRequester.requestFocus() }
                            } else {
                                viewModel.onEvent(PlayerEvent.OnPlayPause)
                            }
                            true
                        }
                        KeyEvent.KEYCODE_DPAD_LEFT,
                        KeyEvent.KEYCODE_DPAD_RIGHT -> {
                            val overlayButtonsCoexist = skipButtonActuallyVisible &&
                                uiState.postPlayMode is PostPlayMode.AutoPlay
                            if (!uiState.showControls && !overlayButtonsCoexist) {
                                val isLeft =
                                    keyEvent.nativeKeyEvent.keyCode == KeyEvent.KEYCODE_DPAD_LEFT
                                val deltaMs = PlayerScrubRates.deltaMsForHold(
                                    holdDurationMs = keyEvent.nativeKeyEvent.eventTime - keyEvent.nativeKeyEvent.downTime,
                                    forward = !isLeft
                                )
                                viewModel.onEvent(PlayerEvent.OnPreviewSeekBy(deltaMs))
                                true
                            } else {
                                // Let focus system handle navigation when controls are visible
                                // or both skip and next-episode buttons are on screen
                                false
                            }
                        }
                        KeyEvent.KEYCODE_DPAD_UP,
                        KeyEvent.KEYCODE_DPAD_DOWN -> {
                            val action = verticalKeyAction(
                                isUp = keyEvent.nativeKeyEvent.keyCode == KeyEvent.KEYCODE_DPAD_UP,
                                repeatCount = keyEvent.nativeKeyEvent.repeatCount,
                                controlsVisible = uiState.showControls
                            )
                            when (action) {
                                VerticalKeyAction.SHOW_CONTROLS -> viewModel.onEvent(PlayerEvent.OnToggleControls)
                                VerticalKeyAction.FOCUS_CONTROLS -> {
                                    try {
                                        progressBarFocusRequester.requestFocus()
                                    } catch (_: Exception) {
                                        val skipVisible = skipButtonActuallyVisible
                                        if (skipVisible) {
                                            try {
                                                skipIntroFocusRequester.requestFocus()
                                            } catch (_: Exception) {
                                            }
                                        } else if (uiState.postPlayMode is PostPlayMode.AutoPlay) {
                                            try {
                                                nextEpisodeFocusRequester.requestFocus()
                                            } catch (_: Exception) {
                                            }
                                        } else {
                                            viewModel.hideControls()
                                        }
                                    }
                                }
                                VerticalKeyAction.CONSUME, VerticalKeyAction.PASS -> Unit
                            }
                            action != VerticalKeyAction.PASS
                        }
                        KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
                        KeyEvent.KEYCODE_MEDIA_STOP -> {
                            // A held key repeats ACTION_DOWN: toggle once per press.
                            if (keyEvent.nativeKeyEvent.repeatCount == 0) viewModel.onEvent(PlayerEvent.OnPlayPause)
                            true
                        }
                        KeyEvent.KEYCODE_MEDIA_PLAY -> {
                            if (!uiState.isPlaying) {
                                viewModel.onEvent(PlayerEvent.OnPlayPause)
                            }
                            true
                        }
                        KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                            if (uiState.isPlaying) {
                                viewModel.onEvent(PlayerEvent.OnPlayPause)
                            }
                            true
                        }
                        // Seek review F2: these previously fired a *real* seek on
                        // every ACTION_DOWN including auto-repeats - holding FF was
                        // 10-20 discrete seeks in a couple of seconds, each
                        // reopening the datasource chain (a 429 generator against
                        // per-IP CDN limiters with parallel connections on). Route
                        // through the existing preview/commit machinery instead:
                        // accumulate on repeat, one network seek on key release.
                        KeyEvent.KEYCODE_MEDIA_FAST_FORWARD,
                        KeyEvent.KEYCODE_MEDIA_REWIND -> {
                            val isRewind =
                                keyEvent.nativeKeyEvent.keyCode == KeyEvent.KEYCODE_MEDIA_REWIND
                            val deltaMs = PlayerScrubRates.deltaMsForHold(
                                holdDurationMs = keyEvent.nativeKeyEvent.eventTime - keyEvent.nativeKeyEvent.downTime,
                                forward = !isRewind
                            )
                            viewModel.onEvent(PlayerEvent.OnPreviewSeekBy(deltaMs))
                            true
                        }
                        else -> false
                    }
                } else false
            }
    ) {
        val isSelectedSubtitleAss = PlayerSubtitleUtils.isSelectedSubtitleAssOrSsa(
            uiState.selectedAddonSubtitle,
            uiState.subtitleTracks.getOrNull(uiState.selectedSubtitleTrackIndex)
        )
        val osdTokens = NuvioTheme.marquee.osd
        // One provider for the OSD, the mini seek, the post-play card and the Sources / Episodes
        // panels, outside their visibility blocks: cached per backdrop URL, so a re-show never
        // re-animates or (unloadable art) re-fetches it.
        // Spec 224: the viewer's picks, looked up when drawing; the state keeps the title's own addresses.
        val picks = LocalArtworkPicks.current
        val pickedBackdrop = remember(viewModel, picks) { picks.pickedAddress(viewModel.titleKeys, ArtworkType.BACKDROP) }
        val pickedLogo = remember(viewModel, picks) { picks.pickedAddress(viewModel.titleKeys, ArtworkType.LOGO) }
        val osdAccent = rememberAmbientAccentProvider(uiState.backdrop, pickedBackdrop)
        val osdVisible = uiState.showControls && uiState.error == null &&
            !uiState.showLoadingOverlay && !uiState.showPauseOverlay &&
            uiState.runtimeMismatch == null &&
            !uiState.showSubtitleDelayOverlay &&
            !uiState.showEpisodesPanel &&
            !uiState.showSourcesPanel &&
            !uiState.showAudioOverlay &&
            !uiState.showSubtitleOverlay &&
            !uiState.showSpeedPanel &&
            !uiState.showSleepPanel &&
            !uiState.showChaptersPanel &&
            uiState.postPlayMode !is PostPlayMode.StillWatching
        // Spec 62 H2d (D7): with Dim player controls on, everything drawn over HDR video draws at the
        // HDR brightness. Opt-in per overlay: a new overlay over the picture adds `.then(controlsDim)`.
        // PlayerOsd dims itself (it reads uiState). Outside it: the video surfaces (and the cues they
        // draw), the loading and error screens (not over the picture) and the black scrims (no RGB).
        val controlsDim = rememberPlayerControlsDim(uiState.playerControlsBrightness)
        // The post-play cards slide in by half their width: their layer takes the slide overflow.
        val postPlayDim = rememberPlayerControlsDim(uiState.playerControlsBrightness, slideOverflow = true)
        var osdTopBandPx by remember { mutableIntStateOf(0) }
        // Video Player
        if (uiState.internalPlayerEngine == InternalPlayerEngine.MVP_PLAYER) {
            MpvPlayerSurface(
                viewModel = viewModel,
                isPlaying = uiState.isPlaying,
                isBuffering = uiState.isBuffering,
                aspectMode = uiState.aspectMode,
                subtitleStyle = uiState.effectiveSubtitleStyle,
                modifier = Modifier.fillMaxSize()
            )
        } else {
            viewModel.exoPlayer?.let { player ->
                ExoPlayerSurface(
                    player = player,
                    controller = viewModel.controller,
                    isPlaying = uiState.isPlaying,
                    isBuffering = uiState.isBuffering,
                    aspectMode = uiState.aspectMode,
                    useLibass = uiState.useLibass,
                    libassRenderType = uiState.libassRenderType,
                    subtitleStyle = uiState.effectiveSubtitleStyle,
                    // The phone's file never goes through libass.
                    ownSsaStyle = isSelectedSubtitleAss &&
                        (!uiState.useLibass || uiState.selectedAddonSubtitle?.isFromPhone == true),
                    onBindSubtitleView = viewModel::bindExoSubtitleView,
                    modifier = Modifier.fillMaxSize()
                )
                if (uiState.secondSubtitle != null) {
                    SecondSubtitleView(
                        controller = viewModel.controller,
                        style = uiState.effectiveSubtitleStyle,
                        controlsBandPx = if (osdVisible) osdTopBandPx else 0,
                        modifier = Modifier.fillMaxSize()
                    )
                }
            }
        }

        val isEpisode = uiState.currentSeason != null && uiState.currentEpisode != null
        // Title facts from the player's meta fetch (26/B5), shared by the loading screen and pause.
        val playerContext = LocalContext.current
        val titleGenres = remember(uiState.genres, playerContext) {
            uiState.genres.joinToString(", ") { localizedGenreLabel(playerContext, it) }.takeIf { it.isNotBlank() }
        }
        val titleImdb = formatRatingScore(uiState.imdbRating)
        val titleTmdb = formatRatingScore(uiState.tmdbRating)
        // Spec 75 S5: the notice clears at the first frame, as the screen starts fading out; the
        // fade keeps the last one drawn so the block does not jump.
        val liveNotice = uiState.failoverNotice.takeIf { networkTestHold == null }
        val heldNotice = remember { mutableStateOf<FailoverNotice?>(null) }
        if (loadingVisible) SideEffect { heldNotice.value = liveNotice }
        val failoverNotice = if (loadingVisible) liveNotice else heldNotice.value
        MarqueeLoadingScreen(
            visible = loadingVisible,
            backdropUrl = uiState.backdrop,
            pickedBackdrop = pickedBackdrop,
            pickedLogo = pickedLogo,
            // The series name over the episode, as the OSD title.
            title = uiState.contentName?.takeIf { isEpisode } ?: uiState.title,
            logo = uiState.logo,
            contentType = uiState.contentType,
            season = uiState.currentSeason,
            episode = uiState.currentEpisode,
            episodeName = uiState.currentEpisodeTitle,
            year = uiState.releaseYear,
            accent = osdAccent,
            runtimeMinutes = uiState.runtimeMinutes,
            genres = titleGenres,
            imdb = titleImdb,
            tmdb = titleTmdb,
            eyebrowStatus = stringResource(R.string.loading_eyebrow_starting),
            headline = networkTestHold?.let {
                if (hideSourceNames) stringResource(R.string.network_test_hold_checking_hidden)
                else stringResource(R.string.network_test_hold_checking, it.service)
            },
            progressLabel = networkTestHold?.let {
                stringResource(R.string.network_test_hold_step, networkTestDisplayStep(it.step), NETWORK_TEST_STEPS)
            },
            message = if (networkTestHold != null) {
                val minutes = networkTestMinutesLeft(networkTestHold.step)
                if (minutes == 0) stringResource(R.string.network_test_hold_under_a_minute)
                else pluralStringResource(R.plurals.network_test_hold_minutes_left, minutes, minutes)
            } else {
                uiState.loadingMessage.takeIf { uiState.showPlayerLoadingStatus || uiState.isTorrentStream }
            },
            // Spec 97 X6 H3: the addon · service line is left out while names are hidden.
            sourceLine = if (hideSourceNames) null else run {
                val provider = resolveStreamProvider(
                    streamName = uiState.currentStreamName,
                    streamDescription = null,
                    addonName = uiState.currentStreamAddonName,
                    host = null
                )
                listOfNotNull(uiState.currentStreamAddonName?.takeIf { it.isNotBlank() }, provider)
                    .distinct()
                    .joinToString(" \u00b7 ")
                    .takeIf { it.isNotBlank() }
            },
            filename = if (networkTestHold != null) stringResource(R.string.network_test_hold_note) else viewModel.currentFilename,
            progress = uiState.loadingProgress,
            reserveStatusLines = true,
            // Spec 75 S5: a failover names its reason whatever the Loading status setting says.
            notice = failoverNotice?.let { notice ->
                remember(notice, playerContext) { PlaybackFailureCopy.failoverLine(notice, contextUiStrings(playerContext)) }
            },
            footer = failoverNotice?.previousSteps?.let { steps -> @Composable { PreviousSourceStepLine(steps) } },
            modifier = Modifier
                .fillMaxSize()
                .zIndex(2f)
        )

        PauseOverlay(
            visible = uiState.showPauseOverlay && uiState.error == null && !uiState.showLoadingOverlay &&
                uiState.runtimeMismatch == null,
            title = uiState.title,
            logo = uiState.logo,
            pickedLogo = pickedLogo,
            episodeTitle = uiState.currentEpisodeTitle,
            season = uiState.currentSeason,
            episode = uiState.currentEpisode,
            year = uiState.releaseYear,
            runtimeMinutes = uiState.runtimeMinutes,
            genres = titleGenres,
            imdb = titleImdb,
            tmdb = titleTmdb,
            description = uiState.description,
            cast = pauseCast,
            castDetailIndex = pauseCastDetail,
            castFocusRequest = pauseCastFocusRequest,
            accent = osdAccent,
            onCastFocusChanged = { index, focused ->
                if (focused) {
                    pauseCastFocused = index
                } else if (pauseCastFocused == index) {
                    pauseCastFocused = null
                }
            },
            onCastFocusRequestHandled = { pauseCastFocusRequest = null },
            onCastClick = { index ->
                // Focus leaves the chip before it leaves composition with the overview.
                runCatching { containerFocusRequester.requestFocus() }
                pauseCastDetail = index
            },
            networkChipText = networkChipText,
            networkChipFocusRequester = networkChipFocusRequester,
            onNetworkChipFocusChanged = { pauseNetworkFocused = it },
            onNetworkChipClick = {
                onOpenNetworkSettings?.let { open ->
                    leavingForSettings = true
                    focusNetworkChipOnReturn = true
                    open()
                }
            },
            modifier = Modifier
                .fillMaxSize()
                .zIndex(2.5f)
                .then(controlsDim)
        ) {
            OsdClockHost(viewModel = viewModel, playbackSpeed = uiState.playbackSpeed)
        }

        // Live playback stats overlay (task 2.2 / nt26), sampled at ~1 Hz while
        // visible. The sample lives in local state so the 1 Hz tick recomposes
        // only this small subtree, not anything that reads uiState. Ping (a TCP
        // connect RTT on the IO dispatcher, up to 2 s) runs in its own 5 s loop so a
        // slow connect never stalls the 1 Hz sample (Register A2 P14); both loops
        // resume on the main thread, so lastPingMs needs no synchronisation.
        var playbackStatsSample by remember { mutableStateOf<PlaybackStatsSample?>(null) }
        val statsHostView = LocalView.current
        LaunchedEffect(uiState.showPlaybackStatsOverlay) {
            if (!uiState.showPlaybackStatsOverlay) {
                playbackStatsSample = null
                return@LaunchedEffect
            }
            var lastPingMs: Long? = null
            launch {
                while (true) {
                    lastPingMs = viewModel.samplePing()
                    delay(5_000L)
                }
            }
            // Spec 163 U5: the Usenet engine's counters (IO, at most 800 ms), only while a Usenet session plays.
            var lastUsenetStats: UsenetStatsSample? = null
            launch {
                while (true) {
                    lastUsenetStats = viewModel.sampleUsenetStats()
                    delay(1_000L)
                }
            }
            while (true) {
                val statsDisplay = statsHostView.display
                // Active Display.Mode, not DisplayMetrics/Configuration: on Amlogic-class
                // boxes the app framebuffer commonly renders at 1080p while HDMI outputs
                // 4K — the metrics APIs report the framebuffer; Display.getMode() reports
                // the negotiated output mode, the same object AFR switches through
                // preferredDisplayModeId, so the row stays self-consistent with its dot.
                val statsActiveMode = statsDisplay?.mode
                val refreshRateHz = statsActiveMode?.refreshRate
                // Modes on offer at the current resolution. When there is only one, no
                // app-side mechanism can change the display rate — preferredDisplayModeId
                // has nothing to switch to — so the HUD must not judge the rate as if the
                // app could have fixed it.
                val displayRateOptions = statsDisplay?.let { d ->
                    val active = d.mode
                    d.supportedModes.count {
                        it.physicalWidth == active.physicalWidth &&
                            it.physicalHeight == active.physicalHeight
                    }
                }
                playbackStatsSample = viewModel.samplePlaybackStats(
                    refreshRateHz,
                    displayRateOptions,
                    statsActiveMode?.physicalWidth,
                    statsActiveMode?.physicalHeight,
                    lastPingMs,
                    uiStrings,
                    lastUsenetStats
                )
                delay(1_000L)
            }
        }
        // Seek preview bubble (thumbnail + time over the playhead) during a preview seek.
        SeekPreviewBubbleHost(
            uiState = uiState,
            viewModel = viewModel,
            osdVisible = osdVisible,
            modifier = Modifier.zIndex(2.65f).then(controlsDim)
        )

        // While the OSD shows, the panel ends above its tray and seek bar (clipped; the full
        // panel returns when the controls hide). The OSD hides its title + badges meanwhile.
        PlaybackStatsOverlay(
            visible = uiState.showPlaybackStatsOverlay && uiState.error == null,
            sample = playbackStatsSample,
            modifier = Modifier
                .align(Alignment.TopStart)
                .padding(
                    start = osdTokens.statsInset,
                    top = osdTokens.statsInset,
                    bottom = if (osdVisible) osdTokens.statsBottomInset else osdTokens.statsInset
                )
                .clipToBounds()
                .zIndex(2.7f)
                .then(controlsDim)
        )

        // Buffering indicator — isolated in its own composable scope so that
        // isBuffering state changes only recompose this small subtree instead
        // of the entire PlayerScreen.
        PlayerBufferingIndicator(
            isBuffering = uiState.isBuffering,
            showLoadingOverlay = uiState.showLoadingOverlay,
            isTorrentStream = uiState.isTorrentStream,
            torrentBufferingMessage = uiState.torrentBufferingMessage,
            torrentBufferingProgress = uiState.torrentBufferingProgress,
            contentModifier = controlsDim
        )

        // Playback error (sandbox u6 stage 15, Spec 75 S4): the message block over the backdrop
        // and veil, the cause in plain words + step line; Spec 86 R3: the cause's fix buttons lead
        // the row, then Go Back (it exits as built; Back does the same, handleBackPress) and Details.
        uiState.error?.let { failure ->
            LaunchedEffect(failure) { viewModel.onFailureBoxShown() }
            // Re-read when the list lands or a source is marked dead (Next source), or the engine changes.
            val options = remember(failure, uiState.sourceAllStreams, uiState.deadSourceStreamUrls, uiState.internalPlayerEngine) {
                viewModel.failureBoxOptions()
            }
            PlaybackFailureBox(
                failure = failure,
                options = options,
                onAction = onAction@{ action ->
                    // The external handoff stops this player once the external one took the stream.
                    if (externalHandoffInProgress) return@onAction
                    when (action) {
                        FailureBoxAction.RETRY -> viewModel.retryFromFailureBox()
                        FailureBoxAction.SWITCH_ENGINE -> viewModel.switchEngineFromFailureBox()
                        FailureBoxAction.NEXT_SOURCE -> viewModel.playNextSourceFromFailureBox()
                        FailureBoxAction.EXTERNAL_PLAYER -> openExternalPlayer()
                    }
                },
                onGoBack = exitPlayerFromError,
                backdropUrl = uiState.backdrop,
                pickedBackdrop = pickedBackdrop,
                modifier = Modifier.zIndex(3f),
                tried = uiState.exhaustedFailover.triedFor(failure),
                hideSourceNames = hideSourceNames
            )
        }

        // Spec 35 runtime warning (sandbox spec-35-runtime-warning, shape A) over the paused first frame.
        val runtimeMismatch = uiState.runtimeMismatch
        if (runtimeMismatch != null && uiState.error == null) {
            RuntimeMismatchOverlay(
                mismatch = runtimeMismatch,
                title = uiState.contentName?.takeIf { isEpisode } ?: uiState.title,
                season = uiState.currentSeason,
                episode = uiState.currentEpisode,
                sourceLine = uiState.currentStreamAddonName?.takeIf { it.isNotBlank() && !hideSourceNames },
                filename = viewModel.currentFilename,
                accent = osdAccent,
                onPickAnother = { viewModel.onEvent(PlayerEvent.OnRuntimeMismatchChoice(playAnyway = false)) },
                onPlayAnyway = { viewModel.onEvent(PlayerEvent.OnRuntimeMismatchChoice(playAnyway = true)) },
                modifier = Modifier.zIndex(3f).then(controlsDim)
            )
        }

        if (endPromptEpisode != null) {
            NextEpisodeEndPromptOverlay(
                nextEpisode = endPromptEpisode,
                onContinue = continueToNextEpisodeFromEndPrompt,
                onReturnToDetails = returnToDetailsFromEndPrompt,
                modifier = controlsDim
            )
        }

        if (episodeChangeConfirmEpisode != null) {
            val isNext = episodeChangeConfirmTarget == EpisodeChangeConfirmTarget.NEXT
            EpisodeChangeConfirmOverlay(
                episode = episodeChangeConfirmEpisode,
                isNext = isNext,
                onPlay = {
                    val target = episodeChangeConfirmTarget
                    // Play keeps the OSD's focus on its own home button while the episode switch
                    // searches (Spec 173 D17); the refocus effect hands focus back via the opener.
                    closeEpisodeChangeConfirm(osdHomeFocusRequester)
                    when (target) {
                        EpisodeChangeConfirmTarget.NEXT -> viewModel.onEvent(PlayerEvent.OnPlayNextEpisode)
                        EpisodeChangeConfirmTarget.PREVIOUS -> viewModel.onEvent(PlayerEvent.OnPlayPreviousEpisode)
                        null -> Unit
                    }
                },
                onCancel = cancelEpisodeChangeConfirm,
                modifier = controlsDim
            )
        }

        // Skip pill bottom-left: above the OSD's seek bar with controls, lower without them. The
        // lift is read in the offset lambda (placement), so it never recomposes PlayerScreen.
        val skipLift by animateDpAsState(
            targetValue = if (uiState.showControls) {
                (if (minimalOsd) osdTokens.minimalSkipBottomControls else osdTokens.skipBottomControls) -
                    osdTokens.skipBottomHidden
            } else {
                0.dp
            },
            animationSpec = tween(durationMillis = NuvioMotion.tokens.durations.fast),
            label = "skipLift"
        )
        // The OSD's More tray spans that row: the pill steps aside (faded, unfocusable) while it is
        // open. Its countdown is already paused, since the tray implies visible controls.
        val skipStepsAside = osdVisible && uiState.showMoreDialog
        val skipAsideAlpha by animateFloatAsState(
            targetValue = if (skipStepsAside) 0f else 1f,
            animationSpec = tween(durationMillis = NuvioMotion.tokens.durations.fast),
            label = "skipAsideAlpha"
        )
        // An in-tree panel has no Dialog window's focus trap: Left from one of its rows must not land
        // on Skip Intro (Spec 215 L6-04); nor may the pill take focus from the pause
        // overlay's cast row while it fades out (U6h). Nor from the Manual sync panel (Spec 133).
        val skipIntroCanFocus = !skipStepsAside && !panelOpen &&
            !uiState.showSubtitleTimingDialog &&
            !episodeChangeConfirmOpen &&
            !uiState.showPauseOverlay && uiState.runtimeMismatch == null &&
            isSkipIntroCanFocus(subtitleOverlayVisible = uiState.showSubtitleOverlay)
        SkipIntroButton(
            interval = if (uiState.showPauseOverlay || uiState.showLoadingOverlay || uiState.runtimeMismatch != null) {
                null
            } else {
                uiState.activeSkipInterval
            },
            dismissed = uiState.skipIntervalDismissed,
            controlsVisible = uiState.showControls,
            // Autoplay next-episode card owns focus; subtitle menu must keep D-pad focus (#2874).
            suppressFocus = uiState.postPlayMode is PostPlayMode.AutoPlay || !skipIntroCanFocus,
            canFocus = skipIntroCanFocus,
            onSkip = {
                // Spec 36/S10 (B7-18): the skip button leaves; hand focus to Play/Pause (Minimal: the bar).
                if (uiState.showControls) {
                    runCatching { osdHomeFocusRequester.requestFocus() }
                }
                viewModel.onEvent(PlayerEvent.OnSkipIntro)
            },
            onVisibilityChanged = { skipButtonActuallyVisible = it },
            onFocused = { viewModel.scheduleHideControls() },
            focusRequester = skipIntroFocusRequester,
            downFocusRequester = overlayDownFocusRequester,
            upFocusRequester = if (uiState.showSubtitleDelayOverlay) {
                if (subtitleDelayFocusTarget == SubtitleDelayFocusTarget.RESET) {
                    subtitleDelayResetFocusRequester
                } else {
                    subtitleDelaySyncLineFocusRequester
                }
            } else {
                null
            },
            endFocusRequester = if (uiState.postPlayMode is PostPlayMode.AutoPlay) nextEpisodeFocusRequester else null,
            // Up: with controls visible the area above is display-only (stay); hidden, Up shows them.
            onUpKey = {
                if (!uiState.showControls) viewModel.onEvent(PlayerEvent.OnToggleControls)
            },
            modifier = Modifier
                .align(Alignment.BottomStart)
                .padding(start = NuvioTheme.layout.tvSafeHorizontal, bottom = osdTokens.skipBottomHidden)
                .offset { IntOffset(0, -skipLift.roundToPx()) }
                .graphicsLayer { alpha = skipAsideAlpha }
                .zIndex(2.1f)
                .then(controlsDim)
        )
        // The post-play card (Next, still watching, Spec 45's Previous search) yields to these.
        val postPlayCardAllowed = uiState.error == null &&
            !sleepCardShown &&
            !shouldConfirmNextEpisodeOnEnd &&
            !uiState.showLoadingOverlay &&
            !uiState.showPauseOverlay &&
            !uiState.showEpisodesPanel &&
            !uiState.showSourcesPanel &&
            !uiState.showAudioOverlay &&
            !uiState.showSubtitleOverlay &&
            !uiState.showSubtitleDelayOverlay &&
            !uiState.showSubtitleTimingDialog &&
            !uiState.showSpeedPanel &&
            !uiState.showSleepPanel &&
            !uiState.showChaptersPanel &&
            !uiState.showMoreDialog
        val postPlayCardModifier = Modifier
            .align(Alignment.BottomEnd)
            .padding(
                end = NuvioTheme.layout.tvSafeHorizontal,
                bottom = when {
                    !uiState.showControls -> 30.dp
                    minimalOsd -> osdTokens.minimalPostPlayBottomControls
                    else -> osdTokens.postPlayBottomControls
                }
            )
            .zIndex(2.1f)
            .onFocusChanged { postPlayCardFocused = it.hasFocus }
            .then(postPlayDim)
        PreviousEpisodeSearchCard(
            episode = uiState.previousEpisodeSearch.takeIf { postPlayCardAllowed },
            blurUnwatchedEpisodes = uiState.blurUnwatchedEpisodes,
            accent = osdAccent,
            modifier = postPlayCardModifier,
        )
        PostPlayOverlay(
            mode = uiState.postPlayMode.takeIf { postPlayCardAllowed },
            controlsVisible = uiState.showControls,
            blurUnwatchedEpisodes = uiState.blurUnwatchedEpisodes,
            accent = osdAccent,
            nextEpisodeFocusRequester = nextEpisodeFocusRequester,
            progressBarFocusRequester = overlayDownFocusRequester,
            startFocusRequester = if (skipButtonActuallyVisible) skipIntroFocusRequester else null,
            onPlayNext = { viewModel.onEvent(PlayerEvent.OnPlayNextEpisode) },
            onContinueStillWatching = { viewModel.onEvent(PlayerEvent.OnStillWatchingContinue) },
            onDismissStillWatching = { viewModel.onEvent(PlayerEvent.OnDismissStillWatchingPrompt) },
            modifier = postPlayCardModifier,
            hideSourceNames = hideSourceNames,
        )

        // Parental guide overlay (shows when video first starts playing)
        ParentalGuideOverlay(
            warnings = uiState.parentalWarnings,
            isVisible = uiState.showParentalGuide,
            onAnimationComplete = {
                viewModel.onEvent(PlayerEvent.OnParentalGuideHide)
            },
            modifier = Modifier.align(Alignment.TopStart).then(controlsDim)
        )

        DisplayModeOverlay(
            info = uiState.displayModeInfo,
            // nt5: gate on !showLoadingOverlay so the badge (and its 5 s timer)
            // only start once the picture is up. Preflight AFR sets
            // showDisplayModeInfo before playback begins; without this gate the
            // timer runs and expires over the loading screen on slow (e.g.
            // debrid) starts, so the badge is already gone by the time the
            // first frame renders.
            isVisible = uiState.showDisplayModeInfo && !uiState.showLoadingOverlay,
            onAnimationComplete = {
                viewModel.onEvent(PlayerEvent.OnHideDisplayModeInfo)
            },
            modifier = Modifier
                .align(Alignment.TopEnd)
                .zIndex(2.2f)
                .then(controlsDim)
        )

        // Degraded toast (data st8): once per playback, 6 s, once the picture is up (as above).
        DegradedNoticeToast(
            message = uiState.degradedNotice,
            visible = !uiState.showLoadingOverlay,
            onShown = { viewModel.onEvent(PlayerEvent.OnDegradedNoticeShown(it)) },
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(top = NuvioTheme.marquee.osd.toastTop)
                .zIndex(2.7f)
                .then(controlsDim)
        )

        // Player OSD (wave U3b, PlayerOsd.kt): top band (title, tech badges, clock) + seek bar,
        // times, transport row with Previous / Next at its ends (Spec 45), More tray.
        PlayerOsd(
            visible = osdVisible,
            uiState = uiState,
            viewModel = viewModel,
            accent = osdAccent,
            pickedLogo = pickedLogo,
            playPauseFocusRequester = playPauseFocusRequester,
            seekBarFocusRequester = progressBarFocusRequester,
            moreFocusRequester = moreFocusRequester,
            episodesButtonFocusRequester = episodesButtonFocusRequester,
            sourcesButtonFocusRequester = sourcesButtonFocusRequester,
            previousFocusRequester = previousEpisodeButtonFocusRequester,
            nextFocusRequester = nextEpisodeButtonFocusRequester,
            rowEntryFocusRequester = osdRowEntryFocusRequester,
            seekBarUpFocusRequester = when {
                skipButtonActuallyVisible -> skipIntroFocusRequester
                uiState.postPlayMode is PostPlayMode.AutoPlay -> nextEpisodeFocusRequester
                else -> null
            },
            trayOpenOn = trayOpenOn,
            onPlayPause = { viewModel.onEvent(PlayerEvent.OnPlayPause) },
            onSeekBack = { viewModel.onEvent(PlayerEvent.OnSeekBackward) },
            onSeekForward = { viewModel.onEvent(PlayerEvent.OnSeekForward) },
            onShowSubtitles = { viewModel.onEvent(PlayerEvent.OnShowSubtitleOverlay) },
            onHoldSubtitles = {
                confirmPressSpent = true // the panel may open and take focus while OK is still down
                viewModel.onEvent(PlayerEvent.OnHoldSubtitles)
            },
            onSubtitleHoldNoticeShown = { viewModel.onEvent(PlayerEvent.OnSubtitleHoldNoticeShown) },
            hideSourceNames = hideSourceNames,
            onShowAudio = { viewModel.onEvent(PlayerEvent.OnShowAudioOverlay) },
            onShowEpisodes = {
                panelOpenerFocusRequester = episodesButtonFocusRequester
                viewModel.onEvent(PlayerEvent.OnShowEpisodesPanel)
            },
            onShowSources = {
                panelOpenerFocusRequester = sourcesButtonFocusRequester
                viewModel.onEvent(PlayerEvent.OnShowSourcesPanel)
            },
            onToggleTray = {
                if (uiState.showMoreDialog) closeTray() else viewModel.onEvent(PlayerEvent.OnShowMoreDialog)
            },
            onCloseTray = closeTray,
            onStartOver = {
                viewModel.onEvent(PlayerEvent.OnSeekTo(0L))
                if (!uiState.isPlaying) viewModel.onEvent(PlayerEvent.OnPlayPause)
                closeTray()
            },
            onShowSpeed = { viewModel.onEvent(PlayerEvent.OnShowSpeedPanel) },
            onShowSleepTimer = { viewModel.onEvent(PlayerEvent.OnShowSleepPanel) },
            onShowChapters = { viewModel.onEvent(PlayerEvent.OnShowChaptersPanel) },
            onToggleAspect = { viewModel.onEvent(PlayerEvent.OnToggleAspectRatio) },
            onToggleStats = { viewModel.onEvent(PlayerEvent.OnTogglePlaybackStats) },
            onSwitchEngine = { viewModel.onEvent(PlayerEvent.OnSwitchInternalPlayerEngine) },
            onPlayNextEpisode = {
                if (uiState.nextEpisode?.hasAired == true) {
                    episodeChangeConfirmTarget = EpisodeChangeConfirmTarget.NEXT
                }
            },
            onPlayPreviousEpisode = {
                if (uiState.previousEpisode?.hasAired == true && uiState.previousEpisodeSearch == null) {
                    episodeChangeConfirmTarget = EpisodeChangeConfirmTarget.PREVIOUS
                }
            },
            onOpenExternalPlayer = openExternalPlayer,
            onInteraction = {
                viewModel.scheduleHideControls()
                viewModel.onUserInteraction()
            },
            onTopBandHeight = { osdTopBandPx = it },
            onHideControls = { viewModel.hideControls() }
        )

        // Aspect ratio indicator (floating pill)
        AnimatedVisibility(
            visible = uiState.showAspectRatioIndicator,
            enter = fadeIn(animationSpec = tween(200)),
            exit = fadeOut(animationSpec = tween(200)),
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(top = 80.dp)
                .then(controlsDim)
        ) {
            AspectRatioIndicator(text = uiState.aspectRatioIndicatorText)
        }

        AnimatedVisibility(
            // Spec 97 X6: "Source: <stream label>" names the addon, so it stays hidden.
            visible = uiState.showStreamSourceIndicator && !hideSourceNames,
            enter = fadeIn(animationSpec = tween(NuvioMotion.tokens.durations.fast)),
            exit = fadeOut(animationSpec = tween(NuvioMotion.tokens.durations.fast)),
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(top = 128.dp)
                .then(controlsDim)
        ) {
            StreamSourceIndicator(text = uiState.streamSourceIndicatorText)
        }

        AnimatedVisibility(
            visible = uiState.showPlayerEngineSwitchInfo && uiState.error == null,
            enter = fadeIn(animationSpec = tween(NuvioMotion.tokens.durations.fast)),
            exit = fadeOut(animationSpec = tween(NuvioMotion.tokens.durations.fast)),
            modifier = Modifier
                .align(Alignment.Center)
                .zIndex(2.35f)
                .then(controlsDim)
        ) {
            PlayerEngineSwitchIndicator(
                title = stringResource(R.string.player_engine_switching_title),
                message = uiState.playerEngineSwitchInfoText
            )
        }

        // Subtitle delay strip (Spec 25 stage 8), shown with the controls hidden
        AnimatedVisibility(
            visible = uiState.showSubtitleDelayOverlay &&
                !uiState.showControls &&
                uiState.error == null &&
                !uiState.showLoadingOverlay &&
                !uiState.showPauseOverlay &&
                !uiState.showEpisodesPanel &&
                !uiState.showSourcesPanel &&
                !uiState.showAudioOverlay &&
                !uiState.showSubtitleOverlay &&
                !uiState.showSubtitleTimingDialog &&
                !uiState.showSpeedPanel &&
                !uiState.showSleepPanel &&
                !uiState.showChaptersPanel,
            enter = fadeIn(animationSpec = tween(120)),
            exit = fadeOut(animationSpec = tween(120)),
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(top = NuvioTheme.marquee.playerPanel.stripTop)
                .zIndex(2.3f)
                .then(controlsDim)
        ) {
            SubtitleDelayStrip(
                subtitleDelayMs = uiState.subtitleDelayMs,
                glow = osdAccent,
                isResetButtonFocused = subtitleDelayFocusTarget == SubtitleDelayFocusTarget.RESET,
                isSyncLineButtonFocused = subtitleDelayFocusTarget == SubtitleDelayFocusTarget.SYNC_LINE,
                isSliderFocused = subtitleDelayFocusTarget == SubtitleDelayFocusTarget.SLIDER,
                resetFocusRequester = subtitleDelayResetFocusRequester,
                syncLineFocusRequester = subtitleDelaySyncLineFocusRequester,
                onResetFocused = { subtitleDelayFocusTarget = SubtitleDelayFocusTarget.RESET },
                onSyncLineFocused = { subtitleDelayFocusTarget = SubtitleDelayFocusTarget.SYNC_LINE },
                onResetDelay = {
                    viewModel.onEvent(PlayerEvent.OnResetSubtitleDelay())
                    subtitleDelayFocusTarget = SubtitleDelayFocusTarget.SLIDER
                },
                onOpenSyncByLine = {
                    subtitleDelayFocusTarget = SubtitleDelayFocusTarget.SLIDER
                    // The button's onClick already runs on confirm KEY_UP — no trailing release
                    // to swallow. KEY_DOWN open (SYNC_LINE branch above) spends the press.
                    viewModel.onEvent(PlayerEvent.OnShowSubtitleTimingDialog)
                }
            )
        }

        AnimatedVisibility(
            visible = uiState.showSeekOverlay && !uiState.showControls && uiState.error == null &&
                !uiState.showLoadingOverlay && !uiState.showPauseOverlay &&
                !uiState.showSubtitleDelayOverlay && !uiState.showSubtitleTimingDialog &&
                !uiState.showMoreDialog,
            enter = fadeIn(animationSpec = tween(150)),
            exit = fadeOut(animationSpec = tween(150)),
            modifier = Modifier.align(Alignment.BottomCenter).then(controlsDim)
        ) {
            OsdMiniSeek(viewModel = viewModel, chapters = uiState.chapters, glow = osdAccent)
        }

        ExitConfirmPill(
            visible = exitConfirmArmed && exitConfirmAvailable,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .zIndex(1.5f)
                .then(controlsDim)
        )

        // Episodes/streams side panel: the scrim behind it
        AnimatedVisibility(
            visible = uiState.showEpisodesPanel && uiState.error == null,
            enter = fadeIn(animationSpec = tween(120)),
            exit = fadeOut(animationSpec = tween(120))
        ) {
            // Scrim (fades in/out, no slide)
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.45f))
            )
        }

        // Panel itself (slides in from the end edge: sidePanelEnter)
        AnimatedVisibility(
            visible = uiState.showEpisodesPanel && uiState.error == null,
            enter = sidePanelEnter,
            exit = sidePanelExit,
            modifier = controlsDim
        ) {
            Box(modifier = Modifier.fillMaxSize()) {
                // Sandbox u6 stages 2-3: the episode list, or (OK on an episode) that episode's
                // sources in the shared panel, first result focused. Back steps sources -> list ->
                // closed (handleBackPress), so neither draws a Close or Back button.
                val panelModifier = Modifier
                    .align(Alignment.CenterEnd)
                    .padding(NuvioTheme.marquee.stream.panelInset)
                if (uiState.showEpisodeStreams) {
                    val season = uiState.episodeStreamsSeason
                    val episode = uiState.episodeStreamsEpisode
                    val episodeCode = if (season != null && episode != null) {
                        stringResource(R.string.season_episode_format, season, episode)
                    } else {
                        null
                    }
                    StreamSourcesPanel(
                        isLoading = uiState.isLoadingEpisodeStreams,
                        error = uiState.episodeStreamsError,
                        view = uiState.episodeListView,
                        availableAddons = uiState.episodeAvailableAddons,
                        sourceChips = uiState.episodeSourceChips,
                        showFileSizeBadges = uiState.showFileSizeBadges,
                        useAddonFormatting = uiState.useAddonFormatting,
                        failureMarkFor = episodeMarkFor,
                        accent = osdAccent,
                        sheet = episodeSheet,
                        onSheetChange = { episodeSheet = it },
                        returnFocusOnSheetClose = episodeStreamsShown,
                        onListSelected = { viewModel.onEvent(PlayerEvent.OnEpisodeListSelected(it)) },
                        onFilterChange = { viewModel.onEvent(PlayerEvent.OnEpisodeFilterChanged(it)) },
                        saved = savedStreamFilters,
                        onSaveFilter = viewModel::saveStreamFilter,
                        onTogglePin = viewModel::toggleStreamPin,
                        onRefresh = { viewModel.onEvent(PlayerEvent.OnReloadEpisodeStreams) },
                        onStreamSelected = { viewModel.onEvent(PlayerEvent.OnEpisodeStreamSelected(it)) },
                        onRetry = { viewModel.onEvent(PlayerEvent.OnReloadEpisodeStreams) },
                        // Episode rows: the preferred source's menu (Spec 65 P6).
                        onPreferSource = if (viewModel.canPreferSource) {
                            { viewModel.onEvent(PlayerEvent.OnPreferSource(it)) }
                        } else {
                            null
                        },
                        contextParts = listOfNotNull(episodeCode, uiState.episodeStreamsTitle?.takeIf { it.isNotBlank() }),
                        missingUpstreams = uiState.episodeMissingUpstreams,
                        hideSourceNames = hideSourceNames,
                        modifier = panelModifier
                    )
                } else {
                    EpisodesPanel(
                        uiState = uiState,
                        playingProgress = {
                            val timeline = viewModel.playbackTimeline.value
                            timeline.duration.takeIf { it > 0 }?.let { timeline.currentPosition.toFloat() / it }
                        },
                        accent = osdAccent,
                        onSeasonSelected = { viewModel.onEvent(PlayerEvent.OnEpisodeSeasonSelected(it)) },
                        onEpisodeSelected = { viewModel.onEvent(PlayerEvent.OnEpisodeSelected(it)) },
                        modifier = panelModifier
                    )
                }
            }
        }

        // Sources panel scrim
        AnimatedVisibility(
            visible = uiState.showSourcesPanel && uiState.error == null,
            enter = fadeIn(animationSpec = tween(120)),
            exit = fadeOut(animationSpec = tween(120))
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.45f))
            )
        }

        // Sources panel (slides in from the end edge: sidePanelEnter)
        AnimatedVisibility(
            visible = uiState.showSourcesPanel && uiState.error == null,
            enter = sidePanelEnter,
            exit = sidePanelExit,
            modifier = controlsDim
        ) {
            Box(modifier = Modifier.fillMaxSize()) {
                // Sandbox u6 stage 1: the U5 panel; the playing source carries "Playing" and takes
                // focus (N6); Back closes it (handleBackPress), so it draws no Close button.
                val playingRow = findCurrentStreamIndex(
                    streams = uiState.sourceListView.streams,
                    currentStreamInfoHash = uiState.currentStreamInfoHash,
                    currentStreamFileIdx = uiState.currentStreamFileIdx,
                    currentStreamAddonName = uiState.currentStreamAddonName,
                    currentStreamUrl = uiState.currentStreamUrl,
                    currentStreamUsenetHandle = uiState.currentStreamUsenetHandle
                )
                StreamSourcesPanel(
                    isLoading = uiState.isLoadingSourceStreams,
                    error = uiState.sourceStreamsError,
                    view = uiState.sourceListView,
                    availableAddons = uiState.sourceAvailableAddons,
                    sourceChips = uiState.sourceChips,
                    showFileSizeBadges = uiState.showFileSizeBadges,
                    useAddonFormatting = uiState.useAddonFormatting,
                    marker = SourceRowMarker.PLAYING,
                    markedIndex = playingRow,
                    focusMarkedRow = true,
                    accent = osdAccent,
                    sheet = sourcesSheet,
                    onSheetChange = { sourcesSheet = it },
                    // The panel slides out still composed: a sheet cleared then must not pull focus back in.
                    returnFocusOnSheetClose = sourcesPanelShown,
                    onListSelected = { viewModel.onEvent(PlayerEvent.OnSourceListSelected(it)) },
                    onFilterChange = { viewModel.onEvent(PlayerEvent.OnSourceFilterChanged(it)) },
                    saved = savedStreamFilters,
                    onSaveFilter = viewModel::saveStreamFilter,
                    onTogglePin = viewModel::toggleStreamPin,
                    onRefresh = { viewModel.onEvent(PlayerEvent.OnReloadSourceStreams) },
                    onStreamSelected = { viewModel.onEvent(PlayerEvent.OnSourceStreamSelected(it)) },
                    onRetry = { viewModel.onEvent(PlayerEvent.OnReloadSourceStreams) },
                    // Only while an episode plays: a film's rows get no menu (Spec 65 D16).
                    onPreferSource = if (viewModel.canPreferSource && uiState.currentSeason != null && uiState.currentEpisode != null) {
                        { viewModel.onEvent(PlayerEvent.OnPreferSource(it)) }
                    } else {
                        null
                    },
                    failureMarkFor = sourceMarkFor,
                    missingUpstreams = uiState.sourceMissingUpstreams,
                    hideSourceNames = hideSourceNames,
                    modifier = Modifier
                        .align(Alignment.CenterEnd)
                        .padding(NuvioTheme.marquee.stream.panelInset)
                )
            }
        }

        // Audio track dialog
        AudioSelectionOverlay(
            visible = uiState.showAudioOverlay,
            tracks = uiState.audioTracks,
            selectedIndex = uiState.selectedAudioTrackIndex,
            audioDelayMs = uiState.audioDelayMs,
            audioAmplificationDb = uiState.audioAmplificationDb,
            isAmplificationAvailable = uiState.isAudioAmplificationAvailable,
            persistAmplification = uiState.persistAudioAmplification,
            centerMixLevelDb = uiState.centerMixLevelDb,
            isCenterMixAvailable = uiState.isCenterMixAvailable,
            outputMode = uiState.audioOutputMode,
            accent = osdAccent,
            onTrackSelected = { viewModel.onEvent(PlayerEvent.OnSelectAudioTrack(it)) },
            onAudioDelayChange = { viewModel.onEvent(PlayerEvent.OnSetAudioDelayMs(it)) },
            onAudioDelayHoldStep = { viewModel.onEvent(PlayerEvent.OnStepAudioDelayHeld(it)) },
            onAudioDelayHoldEnd = { viewModel.onEvent(PlayerEvent.OnAudioDelayHoldReleased) },
            onAmplificationChange = { viewModel.onEvent(PlayerEvent.OnSetAudioAmplificationDb(it)) },
            onPersistAmplificationChange = {
                viewModel.onEvent(PlayerEvent.OnSetPersistAudioAmplification(it))
            },
            onCenterMixLevelChange = {
                viewModel.onEvent(PlayerEvent.OnSetCenterMixLevelDb(it))
            },
            modifier = Modifier
                .fillMaxSize()
                .zIndex(2.6f)
                .then(controlsDim)
        )

        PhoneSubtitlePageLifecycle(phonePage, panelShown = uiState.showSubtitleOverlay)
        val phonePageOpen by phonePage.open.collectAsState()
        val phonePageUrl by phonePage.url.collectAsState()
        SubtitleSelectionOverlay(
            visible = uiState.showSubtitleOverlay,
            internalTracks = uiState.subtitleTracks,
            selectedInternalIndex = uiState.selectedSubtitleTrackIndex,
            addonSubtitles = uiState.addonSubtitles,
            selectedAddonSubtitle = uiState.selectedAddonSubtitle,
            subtitleStyle = uiState.editableSubtitleStyle,
            isEditingHdrStyle = uiState.isEditingHdrSubtitleStyle,
            subtitleDelayMs = uiState.subtitleDelayMs,
            installedSubtitleAddonOrder = uiState.installedSubtitleAddonOrder,
            isLoadingAddons = uiState.isLoadingAddonSubtitles,
            useLibass = uiState.useLibass,
            isUsingMpv = uiState.internalPlayerEngine == InternalPlayerEngine.MVP_PLAYER,
            playingFileName = viewModel.currentFilename?.takeIf { it.isNotBlank() } ?: uiState.currentStreamName,
            accent = osdAccent,
            onInternalTrackSelected = { viewModel.onEvent(PlayerEvent.OnSelectSubtitleTrack(it)) },
            onAddonSubtitleSelected = { viewModel.onEvent(PlayerEvent.OnSelectAddonSubtitle(it)) },
            onDisableSubtitles = { viewModel.onEvent(PlayerEvent.OnDisableSubtitles) },
            onEvent = { viewModel.onEvent(it) },
            modifier = Modifier
                .fillMaxSize()
                .zIndex(2.6f)
                .then(controlsDim),
            hideSourceNames = hideSourceNames,
            autoSyncedSubtitleKey = uiState.autoSyncedSubtitleKey,
            userSubtitleFonts = userSubtitleFonts,
            secondSubtitle = uiState.secondSubtitle,
            canBeSecondSubtitle = viewModel.controller::canBeSecondSubtitle,
            phoneSubtitle = uiState.phoneSubtitle,
            phoneSubtitleArrivals = uiState.phoneSubtitleArrivals,
            phonePageOpen = phonePageOpen,
            phonePageUrl = phonePageUrl,
            onPhonePage = { open -> if (open) phonePage.open() else phonePage.close() },
            tracksListed = uiState.audioTracks.isNotEmpty() || uiState.subtitleTracks.isNotEmpty() ||
                viewModel.controller.hasRenderedFirstFrame // a silent film lists none
        )

        PlayerOverlayScaffold(
            visible = uiState.showSubtitleTimingDialog &&
                uiState.error == null &&
                !uiState.showLoadingOverlay &&
                !uiState.showPauseOverlay &&
                !uiState.showEpisodesPanel &&
                !uiState.showSourcesPanel &&
                !uiState.showAudioOverlay &&
                !uiState.showSubtitleOverlay &&
                !uiState.showSubtitleDelayOverlay &&
                !uiState.showSpeedPanel &&
                !uiState.showSleepPanel &&
                !uiState.showChaptersPanel &&
                !uiState.showMoreDialog,
            modifier = Modifier
                .fillMaxSize()
                .zIndex(2.35f)
                .then(controlsDim)
        ) {
            val panelTokens = NuvioTheme.marquee.playerPanel
            // No scrim (Spec 133): the subtitle under the panel must stay readable.
            SubtitleTimingDialogHost(
                viewModel = viewModel,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = panelTokens.syncTop),
                subtitleDelayMs = uiState.subtitleDelayMs,
                selectedAddonSubtitle = uiState.selectedAddonSubtitle,
                cues = uiState.subtitleManualSyncCues,
                statusMessage = uiState.subtitleManualSyncStatus,
                errorMessage = uiState.subtitleManualSyncError,
                isLoadingCues = uiState.subtitleManualSyncLoading,
                onCueSelected = { cue ->
                    viewModel.onEvent(PlayerEvent.OnApplySubtitleManualSyncCue(cue.startTimeMs))
                },
                // A rebuffer under the tool's own play reads isPlaying false on Exo: still playing to the panel.
                isPlaying = uiState.isPlaying ||
                    (uiState.isBuffering && uiState.subtitleManualSyncPlayIntent),
                glow = osdAccent,
                onTogglePlayback = { viewModel.onEvent(PlayerEvent.OnToggleManualSyncPlayback) },
                onReplay = { viewModel.onEvent(PlayerEvent.OnReplayManualSync) },
                // The panel's own Reset: no delay strip over it.
                onReset = { viewModel.onEvent(PlayerEvent.OnResetSubtitleDelay(showOverlay = false)) }
            )
        }

        ChaptersPanel(
            visible = uiState.showChaptersPanel,
            chapters = uiState.chapters,
            positionMs = { viewModel.playbackTimeline.value.currentPosition },
            onChapterSelected = { chapter ->
                viewModel.onEvent(PlayerEvent.OnSeekTo(chapter.startMs))
                viewModel.onEvent(PlayerEvent.OnDismissTransientOverlay)
            },
            modifier = Modifier
                .fillMaxSize()
                .zIndex(2.6f)
                .then(controlsDim)
        )

        SpeedSelectionPanel(
            visible = uiState.showSpeedPanel,
            currentSpeed = uiState.playbackSpeed,
            onSpeedSelected = { viewModel.onEvent(PlayerEvent.OnSetPlaybackSpeed(it)) },
            modifier = Modifier
                .fillMaxSize()
                .zIndex(2.6f)
                .then(controlsDim)
        )

        SleepTimerPanel(
            visible = uiState.showSleepPanel,
            timer = viewModel.sleepTimer,
            episode = isEpisode,
            timeline = viewModel.playbackTimeline,
            playbackSpeed = uiState.playbackSpeed,
            onPick = { choice ->
                viewModel.onEvent(PlayerEvent.OnSetSleepTimer(choice))
                // Back to the moon, which now says when it stops.
                trayOpenOn = TrayPill.SLEEP
                viewModel.onEvent(PlayerEvent.OnShowMoreDialog)
            },
            modifier = Modifier
                .fillMaxSize()
                .zIndex(2.6f)
                .then(controlsDim)
        )

        SleepTimerCardHost(
            timer = viewModel.sleepTimer,
            target = viewModel.controller.sleepTarget,
            accent = osdAccent,
            onKeyAnswer = viewModel::onSleepCardAnswered,
            dim = controlsDim
        )
    }
}

@Composable
private fun MpvPlayerSurface(
    viewModel: PlayerViewModel,
    isPlaying: Boolean,
    isBuffering: Boolean,
    aspectMode: AspectMode,
    subtitleStyle: SubtitleStyleSettings,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val latestAspectMode by rememberUpdatedState(aspectMode)
    val mpvView = remember(context) {
        NuvioMpvSurfaceView(context)
    }

    AndroidView(
        factory = { mpvView },
        modifier = modifier
    )

    DisposableEffect(viewModel, mpvView) {
        viewModel.attachMpvView(mpvView)
        onDispose {
            viewModel.attachMpvView(null)
        }
    }

    DisposableEffect(mpvView) {
        val listener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            mpvView.applyAspectMode(latestAspectMode)
        }
        mpvView.addOnLayoutChangeListener(listener)
        onDispose {
            mpvView.removeOnLayoutChangeListener(listener)
        }
    }

    LaunchedEffect(mpvView, isPlaying, isBuffering) {
        val shouldKeepScreenOn = isPlaying || isBuffering
        if (mpvView.keepScreenOn != shouldKeepScreenOn) {
            mpvView.keepScreenOn = shouldKeepScreenOn
        }
    }

    LaunchedEffect(mpvView, aspectMode) {
        mpvView.applyAspectMode(aspectMode)
    }

    // Custom Stretch: sample frames, find the black bars baked into the video and stretch only
    // the picture area (mpv does the crop+stretch itself, see NuvioMpvSurfaceView).
    LaunchedEffect(mpvView, aspectMode) {
        mpvView.setCustomStretchContent(null)
        if (aspectMode != AspectMode.CUSTOM_STRETCH) return@LaunchedEffect
        val tracker = BlackBarTracker()
        var generation = mpvView.mediaGeneration
        var memoryKey = mpvView.currentMediaUrl()
        CustomStretchMemory.get(memoryKey)?.let {
            tracker.seed(it)
            mpvView.setCustomStretchContent(it)
        }
        delay(BlackBarTracker.FIRST_SAMPLE_DELAY_MS)
        while (isActive) {
            if (mpvView.mediaGeneration != generation) {
                generation = mpvView.mediaGeneration
                tracker.reset()
                memoryKey = mpvView.currentMediaUrl()
                val remembered = CustomStretchMemory.get(memoryKey)
                remembered?.let(tracker::seed)
                mpvView.setCustomStretchContent(remembered)
            }
            // mpv crops to the picture, so a wider scene is invisible to the sampler: look at the
            // whole frame now and then.
            val peek = tracker.shouldPeek
            if (peek) {
                tracker.notePeek()
                mpvView.setCustomStretchContent(null)
                delay(BlackBarTracker.PEEK_SETTLE_MS)
            }
            val sample = suspendCancellableCoroutine<BarSample?> { continuation ->
                mpvView.sampleCustomStretchContent { if (continuation.isActive) continuation.resume(it) }
            }
            val changed = tracker.offer(sample)
            if (peek) mpvView.setCustomStretchContent(changed ?: tracker.current)
            else changed?.let(mpvView::setCustomStretchContent)
            if (changed != null) CustomStretchMemory.put(memoryKey, changed)
            delay(tracker.nextIntervalMs)
        }
    }

    LaunchedEffect(mpvView, subtitleStyle) {
        mpvView.applySubtitleStyle(subtitleStyle)
    }
}

@Composable
private fun ExoPlayerSurface(
    player: ExoPlayer,
    controller: PlayerRuntimeController,
    isPlaying: Boolean,
    isBuffering: Boolean,
    aspectMode: AspectMode,
    useLibass: Boolean,
    libassRenderType: LibassRenderType,
    subtitleStyle: SubtitleStyleSettings,
    ownSsaStyle: Boolean,
    onBindSubtitleView: (androidx.media3.ui.SubtitleView?) -> Unit = {},
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val latestAspectMode by rememberUpdatedState(aspectMode)
    val latestBindSubtitleView by rememberUpdatedState(onBindSubtitleView)
    val latestSubtitleStyle by rememberUpdatedState(subtitleStyle)
    val latestOwnSsaStyle by rememberUpdatedState(ownSsaStyle)
    val playerView = remember(context, player) {
        PlayerView(context).apply {
            useController = false
            keepScreenOn = false
            resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
            setShowBuffering(PlayerView.SHOW_BUFFERING_NEVER)
            enableComposeSurfaceSyncWorkaroundIfAvailable()
            this.player = player
        }
    }

    AndroidView(
        factory = { playerView },
        modifier = modifier,
        update = {
            it.syncLibassOverlay(
                player = player,
                enabled = useLibass,
                renderType = libassRenderType
            )
            latestBindSubtitleView(it.subtitleView)
        }
    )

    DisposableEffect(playerView, player) {
        if (playerView.player !== player) {
            playerView.player = player
        }
        latestBindSubtitleView(playerView.subtitleView)
        onDispose {
            latestBindSubtitleView(null)
            if (playerView.player === player) {
                playerView.player = null
            }
        }
    }

    DisposableEffect(playerView) {
        controller.exoPlayerView = playerView
        onDispose {
            if (controller.exoPlayerView === playerView) {
                controller.exoPlayerView = null
            }
        }
    }

    DisposableEffect(player, playerView) {
        val listener = object : androidx.media3.common.Player.Listener {
            override fun onVideoSizeChanged(videoSize: androidx.media3.common.VideoSize) {
                controller.videoAspectRatio = if (videoSize.width > 0 && videoSize.height > 0) {
                    videoSize.width.toFloat() * videoSize.pixelWidthHeightRatio / videoSize.height.toFloat()
                } else {
                    0f
                }
                playerView.post {
                    playerView.applyExoAspectMode(latestAspectMode)
                }
            }

            override fun onRenderedFirstFrame() {
                playerView.post {
                    playerView.applyExoAspectMode(latestAspectMode)
                }
            }

            override fun onTracksChanged(tracks: Tracks) {
                // Re-apply subtitle style when tracks change so style is applied
                // even when subtitles are enabled after initial player setup.
                playerView.post {
                    playerView.applySubtitleStyleIfNeeded(latestSubtitleStyle, latestOwnSsaStyle, controller.subtitleBox)
                }
            }
        }
        player.addListener(listener)
        playerView.post {
            playerView.applyExoAspectMode(latestAspectMode)
        }
        onDispose {
            player.removeListener(listener)
        }
    }

    DisposableEffect(playerView) {
        val listener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            playerView.post {
                playerView.applyExoAspectMode(latestAspectMode)
            }
        }
        val removeListener = addExoAspectLayoutChangeListener(playerView, listener)
        onDispose {
            removeListener()
        }
    }

    LaunchedEffect(playerView, isPlaying, isBuffering) {
        val shouldKeepScreenOn = isPlaying || isBuffering
        if (playerView.keepScreenOn != shouldKeepScreenOn) {
            playerView.keepScreenOn = shouldKeepScreenOn
        }
    }

    LaunchedEffect(playerView, aspectMode) {
        playerView.applyExoAspectMode(aspectMode)
    }

    // Custom Stretch: sample frames, find the black bars baked into the video and stretch only
    // the picture area over the whole screen.
    LaunchedEffect(playerView, player, aspectMode) {
        fun applyRect(rect: VideoContentRect?) {
            setExoCustomStretchRect(playerView, rect)
            playerView.post { playerView.applyExoAspectMode(aspectMode) }
        }
        applyRect(null)
        if (aspectMode != AspectMode.CUSTOM_STRETCH) return@LaunchedEffect
        val tracker = BlackBarTracker()
        var mediaItem = player.currentMediaItem
        var memoryKey = mediaItem?.localConfiguration?.uri?.toString()
        CustomStretchMemory.get(memoryKey)?.let {
            tracker.seed(it)
            applyRect(it)
        }
        delay(BlackBarTracker.FIRST_SAMPLE_DELAY_MS)
        while (isActive) {
            if (player.currentMediaItem !== mediaItem) {
                mediaItem = player.currentMediaItem
                tracker.reset()
                memoryKey = mediaItem?.localConfiguration?.uri?.toString()
                val remembered = CustomStretchMemory.get(memoryKey)
                remembered?.let(tracker::seed)
                applyRect(remembered)
            }
            val sample = exoVideoSurfaceView(playerView)?.captureVideoLuma()?.detectContent()
            tracker.offer(sample)?.let {
                applyRect(it)
                CustomStretchMemory.put(memoryKey, it)
            }
            delay(tracker.nextIntervalMs)
        }
    }

    LaunchedEffect(playerView, player, useLibass, libassRenderType) {
        playerView.syncLibassOverlay(
            player = player,
            enabled = useLibass,
            renderType = libassRenderType
        )
    }

    LaunchedEffect(playerView, subtitleStyle, ownSsaStyle) {
        playerView.applySubtitleStyleIfNeeded(subtitleStyle, ownSsaStyle, controller.subtitleBox)
    }
}

private fun PlayerView.enableComposeSurfaceSyncWorkaroundIfAvailable() {
    runCatching {
        javaClass
            .getMethod("setEnableComposeSurfaceSyncWorkaround", java.lang.Boolean.TYPE)
            .invoke(this, false)
    }
}

private fun PlayerView.applyExoAspectMode(mode: AspectMode) {
    setTag(R.id.player_view_aspect_mode_tag, mode)
    applyExoAspectMode(this, mode)
}

private data class SubtitleAppliedConfig(val style: SubtitleStyleSettings, val ownSsaStyle: Boolean)

private fun PlayerView.applySubtitleStyleIfNeeded(
    subtitleStyle: SubtitleStyleSettings,
    ownSsaStyle: Boolean,
    box: SubtitleBox
) {
    val config = SubtitleAppliedConfig(subtitleStyle, ownSsaStyle)
    if (getTag(R.id.player_view_subtitle_style_tag) == config) {
        return
    }
    val subView = subtitleView
    if (subView == null) {
        // SubtitleView not yet available (no track selected yet). Don't set the
        // tag so that when subtitles become active the style is re-applied.
        return
    }
    setTag(R.id.player_view_subtitle_style_tag, config)
    subView.applySubtitleLook(subtitleStyle, ownSsaStyle, box)
}

private fun PlayerView.syncLibassOverlay(
    player: ExoPlayer,
    enabled: Boolean,
    renderType: LibassRenderType
) {
    val containerId = if (renderType == LibassRenderType.OVERLAY_OPEN_GL) {
        R.id.libass_overlay_container_gl
    } else {
        R.id.libass_overlay_container
    }
    val overlayContainer = findViewById<android.widget.FrameLayout>(containerId) ?: return
    val needsOverlay = enabled && renderType.usesOverlaySubtitleView()
    val boundPlayer = getTag(R.id.libass_overlay_bound_player) as? ExoPlayer
    val hasOverlayChild = overlayContainer.hasAssOverlayChild()

    if (!needsOverlay) {
        if (hasOverlayChild) {
            overlayContainer.removeAssOverlayChildren()
        }
        if (boundPlayer != null) {
            setTag(R.id.libass_overlay_bound_player, null)
        }
        return
    }

    val assHandler = player.getAssHandlerCompat() ?: return
    if (boundPlayer === player && hasOverlayChild) {
        return
    }

    overlayContainer.removeAssOverlayChildren()
    val assSubtitleView = AssSubtitleView(overlayContainer.context, assHandler)
    overlayContainer.addView(
        assSubtitleView,
        android.widget.FrameLayout.LayoutParams(
            android.view.ViewGroup.LayoutParams.MATCH_PARENT,
            android.view.ViewGroup.LayoutParams.MATCH_PARENT
        )
    )
    setTag(R.id.libass_overlay_bound_player, player)
}

private fun LibassRenderType.usesOverlaySubtitleView(): Boolean {
    return this == LibassRenderType.OVERLAY_CANVAS || this == LibassRenderType.OVERLAY_OPEN_GL
}

private fun android.widget.FrameLayout.hasAssOverlayChild(): Boolean {
    for (index in 0 until childCount) {
        if (getChildAt(index) is AssSubtitleView) {
            return true
        }
    }
    return false
}

private fun android.widget.FrameLayout.removeAssOverlayChildren() {
    for (index in childCount - 1 downTo 0) {
        if (getChildAt(index) is AssSubtitleView) {
            removeViewAt(index)
        }
    }
}

@Composable
private fun SubtitleTimingDialogHost(
    viewModel: PlayerViewModel,
    modifier: Modifier = Modifier,
    subtitleDelayMs: Int,
    selectedAddonSubtitle: Subtitle?,
    cues: List<SubtitleSyncCue>,
    statusMessage: String?,
    errorMessage: String?,
    isLoadingCues: Boolean,
    onCueSelected: (SubtitleSyncCue) -> Unit,
    isPlaying: Boolean,
    glow: () -> Color,
    onTogglePlayback: () -> Unit,
    onReplay: () -> Unit,
    onReset: () -> Unit
) {
    val playbackTimeline by viewModel.playbackTimeline.collectAsState()

    SubtitleTimingDialog(
        modifier = modifier,
        currentPositionMs = playbackTimeline.currentPosition,
        subtitleDelayMs = subtitleDelayMs,
        selectedAddonSubtitle = selectedAddonSubtitle,
        cues = cues,
        statusMessage = statusMessage,
        errorMessage = errorMessage,
        isLoadingCues = isLoadingCues,
        onCueSelected = onCueSelected,
        isPlaying = isPlaying,
        glow = glow,
        onTogglePlayback = onTogglePlayback,
        onReplay = onReplay,
        onReset = onReset
    )
}

@Composable
private fun AspectRatioIndicator(text: String) {
    val customAspectPainter = rememberRawSvgPainter(R.raw.ic_player_aspect_ratio, NuvioTheme.spacing.xl)

    // Floating pill indicator for aspect ratio changes
    Row(
        modifier = Modifier
            .background(
                color = Color.Black.copy(alpha = 0.85f),
                shape = RoundedCornerShape(NuvioTheme.spacing.xl)
            )
            .padding(horizontal = 20.dp, vertical = NuvioTheme.spacing.md),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically
    ) {
        // Icon background circle
        Box(
            modifier = Modifier
                .size(36.dp)
                .background(
                    color = Color(0xFF3B3B3B),
                    shape = CircleShape
                ),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                painter = customAspectPainter,
                contentDescription = null,
                tint = Color.White,
                modifier = Modifier.size(20.dp)
            )
        }

        Spacer(modifier = Modifier.width(NuvioTheme.spacing.md))

        // Text
        Text(
            text = text,
            style = MaterialTheme.typography.titleMedium.copy(
                fontSize = 18.sp,
                fontWeight = FontWeight.SemiBold
            ),
            color = Color.White
        )
    }
}

@Composable
private fun StreamSourceIndicator(text: String) {
    Row(
        modifier = Modifier
            .background(
                color = Color.Black.copy(alpha = 0.82f),
                shape = RoundedCornerShape(20.dp)
            )
            .padding(horizontal = 14.dp, vertical = NuvioTheme.spacing.sm),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
            color = Color.White,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun PlayerEngineSwitchIndicator(
    title: String,
    message: String
) {
    Column(
        modifier = Modifier
            .clip(RoundedCornerShape(20.dp))
            .background(Color.Black.copy(alpha = 0.86f))
            .padding(horizontal = 22.dp, vertical = NuvioTheme.spacing.lg),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = Icons.Default.SwapHoriz,
                contentDescription = null,
                tint = Color.White,
                modifier = Modifier.size(22.dp)
            )
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                color = Color.White
            )
        }

        Spacer(modifier = Modifier.height(NuvioTheme.spacing.sm))

        Text(
            text = message,
            style = MaterialTheme.typography.bodyMedium,
            color = Color.White.copy(alpha = 0.92f),
            textAlign = TextAlign.Center
        )
    }
}

private enum class SubtitleDelayFocusTarget {
    SLIDER,
    RESET,
    SYNC_LINE
}

private enum class EpisodeChangeConfirmTarget {
    NEXT,
    PREVIOUS
}

/** Watched far enough to count as completed on exit or external hand-off. */
private fun PlaybackTimelineState.isCompleted(): Boolean =
    duration > 0L && (currentPosition.toFloat() / duration.toFloat()) >= WatchProgress.COMPLETED_THRESHOLD

/**
 * Buffering indicator extracted into its own composable to isolate
 * recomposition scope. When [isBuffering] toggles, only this subtree
 * is recomposed — the rest of [PlayerScreen] is skipped by Compose.
 */
@Composable
private fun PlayerBufferingIndicator(
    isBuffering: Boolean,
    showLoadingOverlay: Boolean,
    isTorrentStream: Boolean,
    torrentBufferingMessage: String?,
    torrentBufferingProgress: Float,
    /** On the spinner block only, so a layer (the HDR dim) never spans the screen while it animates. */
    contentModifier: Modifier = Modifier
) {
    if (!isBuffering || showLoadingOverlay) return

    Box(
        modifier = Modifier.fillMaxSize(),
        contentAlignment = Alignment.Center
    ) {
        Box(modifier = contentModifier) {
            if (isTorrentStream && torrentBufferingMessage != null) {
                // Torrent rebuffer: spinner + download stats + progress bar
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    LoadingIndicator()
                    Spacer(modifier = Modifier.height(NuvioTheme.spacing.md))
                    Text(
                        text = torrentBufferingMessage,
                        style = MaterialTheme.typography.labelMedium,
                        color = Color.White.copy(alpha = 0.8f)
                    )
                    if (torrentBufferingProgress > 0f) {
                        Spacer(modifier = Modifier.height(NuvioTheme.spacing.sm))
                        Box(
                            modifier = Modifier
                                .width(200.dp)
                                .height(3.dp)
                                .background(
                                    color = Color.White.copy(alpha = 0.2f),
                                    shape = RoundedCornerShape(NuvioTheme.radii.xxs)
                                )
                        ) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth(torrentBufferingProgress.coerceIn(0f, 1f))
                                    .height(3.dp)
                                    .background(
                                        color = Color.White.copy(alpha = 0.85f),
                                        shape = RoundedCornerShape(NuvioTheme.radii.xxs)
                                    )
                            )
                        }
                    }
                }
            } else {
                LoadingIndicator()
            }
        }
    }
}
