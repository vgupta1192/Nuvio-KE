package com.nuvio.tv.ui.screens.player

import android.text.format.DateFormat
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.nuvio.tv.R
import com.nuvio.tv.core.player.PlaybackTimelineState
import com.nuvio.tv.core.player.SleepChoice
import com.nuvio.tv.core.player.SleepTimer
import com.nuvio.tv.core.player.SleepTimerState
import com.nuvio.tv.core.player.playingTimeMs
import com.nuvio.tv.ui.components.PlayerPanelRow
import com.nuvio.tv.ui.components.minutesIndex
import com.nuvio.tv.ui.components.rememberWallNowMs
import java.util.Date
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow

/**
 * The sleep timer's times (Spec 222 X3-01; stage `sleep-choose`, opened from the More tray's moon), as the Speed panel:
 * it opens on the current choice, each row says when it would stop, and OK sets it ([onPick] goes back to the moon).
 * "End of this episode" only while an [episode] plays: a film stops at its end anyway.
 */
@Composable
internal fun SleepTimerPanel(
    visible: Boolean,
    timer: SleepTimer,
    episode: Boolean,
    timeline: StateFlow<PlaybackTimelineState>,
    playbackSpeed: Float,
    onPick: (SleepChoice) -> Unit,
    modifier: Modifier = Modifier
) {
    PlayerCompactPanel(visible = visible, title = stringResource(R.string.sleep_timer), modifier = modifier) {
        val state by timer.state.collectAsState()
        val context = LocalContext.current
        val times = remember(context) { DateFormat.getTimeFormat(context) }
        val nowMs = rememberWallNowMs()
        val position by timeline.collectAsState()
        val choices = remember(episode) {
            listOf(SleepChoice.Off) + SleepTimer.MINUTES.map { SleepChoice.Minutes(it) } +
                listOfNotNull(SleepChoice.EndOfEpisode.takeIf { episode })
        }
        val selected = when (state) {
            SleepTimerState.Off -> 0
            is SleepTimerState.At -> state.minutesIndex() + 1
            is SleepTimerState.EndOfTitle -> choices.indexOf(SleepChoice.EndOfEpisode)
        }
        val focus = remember { FocusRequester() }
        val opensOn = remember { selected.coerceAtLeast(0) }
        LaunchedEffect(visible) {
            if (!visible) return@LaunchedEffect
            delay(120)
            runCatching { focus.requestFocus() }
        }
        Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            choices.forEachIndexed { index, choice ->
                val stopsAt = when (choice) {
                    SleepChoice.Off -> null
                    is SleepChoice.Minutes ->
                        if (index == selected) timer.stopsAtMs(nowMs) else nowMs + choice.minutes * 60_000L
                    SleepChoice.EndOfEpisode -> endsAtMs(position, playbackSpeed, nowMs)
                }
                PlayerPanelRow(
                    title = when (choice) {
                        SleepChoice.Off -> stringResource(R.string.sleep_timer_off)
                        is SleepChoice.Minutes ->
                            pluralStringResource(R.plurals.sleep_timer_minutes, choice.minutes, choice.minutes)
                        SleepChoice.EndOfEpisode -> stringResource(R.string.sleep_timer_end_of_episode)
                    },
                    titleEnd = stopsAt?.let { times.format(Date(it)) },
                    selected = index == selected,
                    onClick = { onPick(choice) },
                    focusRequester = focus.takeIf { index == opensOn }
                )
            }
        }
    }
}

/** When what plays is over on the wall clock, at [speed]; null while its length is unknown. */
internal fun endsAtMs(timeline: PlaybackTimelineState, speed: Float, nowMs: Long): Long? {
    if (timeline.duration <= 0L) return null
    return nowMs + playingTimeMs((timeline.duration - timeline.currentPosition).coerceAtLeast(0L), speed)
}
