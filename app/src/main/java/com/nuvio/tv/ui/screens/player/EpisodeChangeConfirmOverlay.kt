package com.nuvio.tv.ui.screens.player

import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.zIndex
import com.nuvio.tv.R
import com.nuvio.tv.core.player.NextEpisodeInfo
import com.nuvio.tv.ui.components.CompactPanel
import com.nuvio.tv.ui.components.PanelEyebrow
import com.nuvio.tv.ui.components.marquee.MarqueeGlassTextButton
import com.nuvio.tv.ui.theme.NuvioTheme
import com.nuvio.tv.ui.util.requestFocusAfterFrames

/**
 * Confirm panel for the OSD's Next / Previous episode buttons (Spec 173 S4, sandbox
 * `spec-173-player-controls` v5 stages `cf-next` / `cf-prev`): same centred shell as
 * [NextEpisodeEndPromptOverlay] over the dimmed playing video and OSD. No timeout; Back cancels
 * in `PlayerScreen.handleBackPress`.
 */
@Composable
fun EpisodeChangeConfirmOverlay(
    episode: NextEpisodeInfo,
    isNext: Boolean,
    onPlay: () -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier
) {
    val tokens = NuvioTheme.marquee.playerPanel
    val playFocusRequester = remember { FocusRequester() }
    val cancelFocusRequester = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current

    LaunchedEffect(episode.videoId, isNext) {
        focusManager.clearFocus(force = true)
        playFocusRequester.requestFocusAfterFrames(frames = 3)
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(tokens.endPromptDim)
            .zIndex(3f),
        contentAlignment = Alignment.Center
    ) {
        CompactPanel(
            modifier = Modifier
                .width(tokens.endPromptWidth)
                .focusGroup(),
            contentPadding = PaddingValues(
                horizontal = tokens.centredPaddingHorizontal,
                vertical = tokens.centredPaddingVertical
            )
        ) {
            val inset = tokens.contentInset
            PanelEyebrow(
                text = stringResource(
                    if (isNext) {
                        R.string.player_episode_confirm_next_title
                    } else {
                        R.string.player_episode_confirm_previous_title
                    }
                )
            )
            NextEpisodeRow(
                nextEpisode = episode,
                labelRes = if (isNext) R.string.next_episode_label else R.string.previous_episode_label,
                modifier = Modifier.padding(
                    start = tokens.endPromptRowMargin,
                    end = tokens.endPromptRowMargin,
                    bottom = tokens.endPromptRowBottom
                )
            )
            Row(
                modifier = Modifier.padding(horizontal = inset),
                horizontalArrangement = Arrangement.spacedBy(tokens.smallButtonGap)
            ) {
                // Keep D-pad focus inside the panel while the OSD stays composed behind the dim.
                MarqueeGlassTextButton(
                    label = stringResource(R.string.player_episode_confirm_play),
                    onClick = onPlay,
                    height = tokens.smallButtonHeight,
                    horizontalPadding = tokens.smallButtonPadding,
                    textStyle = NuvioTheme.textStyles.panelButtonSmall,
                    modifier = Modifier
                        .focusRequester(playFocusRequester)
                        .focusProperties {
                            start = FocusRequester.Cancel
                            end = cancelFocusRequester
                            up = FocusRequester.Cancel
                            down = FocusRequester.Cancel
                        }
                )
                MarqueeGlassTextButton(
                    label = stringResource(R.string.player_episode_confirm_cancel),
                    onClick = onCancel,
                    height = tokens.smallButtonHeight,
                    horizontalPadding = tokens.smallButtonPadding,
                    textStyle = NuvioTheme.textStyles.panelButtonSmall,
                    modifier = Modifier
                        .focusRequester(cancelFocusRequester)
                        .focusProperties {
                            start = playFocusRequester
                            end = FocusRequester.Cancel
                            up = FocusRequester.Cancel
                            down = FocusRequester.Cancel
                        }
                )
            }
        }
    }
}
