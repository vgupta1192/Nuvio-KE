@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.nuvio.tv.ui.screens.player

import androidx.compose.animation.core.animateIntAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.offset
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.ui.SubtitleView
import com.nuvio.tv.core.player.PlayerRuntimeController
import com.nuvio.tv.core.player.applySubtitleLook
import com.nuvio.tv.core.player.bindExoSubtitleView
import com.nuvio.tv.data.local.SubtitleStyleSettings
import com.nuvio.tv.ui.theme.NuvioTheme

private const val SECOND_SUBTITLE_SCALE = 0.75f

/**
 * The second subtitle over ExoPlayer's picture (Spec 222 X3-11, stages two-watching and two-controls): at the top in the
 * main one's look at three quarters of its size, lower while the controls show their top band, [controlsBandPx] tall
 * from the top of the screen (0: no controls).
 */
@Composable
internal fun SecondSubtitleView(
    controller: PlayerRuntimeController,
    style: SubtitleStyleSettings,
    controlsBandPx: Int,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val osd = NuvioTheme.marquee.osd
    val view = remember(context) { SubtitleView(context) }
    val top = with(LocalDensity.current) {
        val rest = osd.secondSubtitleTop.roundToPx()
        if (controlsBandPx > 0) maxOf(rest, controlsBandPx + osd.secondSubtitleGap.roundToPx()) else rest
    }
    val animatedTop by animateIntAsState(top, tween(OSD_FADE_MS), label = "secondSubtitleTop")

    AndroidView(factory = { view }, modifier = modifier.offset { IntOffset(0, animatedTop) })

    LaunchedEffect(view, style) {
        view.applySubtitleLook(
            style,
            ownSsaStyle = false,
            box = controller.secondSidecar.box,
            textScale = SECOND_SUBTITLE_SCALE
        )
    }
    DisposableEffect(view) {
        controller.bindExoSubtitleView(view, controller.secondSidecar)
        onDispose { controller.bindExoSubtitleView(null, controller.secondSidecar) }
    }
}
