package com.nuvio.tv.ui.screens.player

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import com.nuvio.tv.R
import com.nuvio.tv.ui.theme.NuvioPrimitives
import com.nuvio.tv.ui.theme.NuvioTheme

private val KEY_CHIP_HEIGHT = 22.dp
private val KEY_CHIP_PADDING_HORIZONTAL = 8.dp
private const val KEY_CHIP_FILL_ALPHA = 0.90f
/** Above the hidden-controls mini seek (its scrim is 160 dp tall, its bar 42 dp up). */
private val EXIT_PILL_BOTTOM_CLEARANCE = 50.dp

/**
 * Display-only bottom-centre glass pill shown after a first Back press from plain playback
 * (Spec 173 D15, sandbox `spec-173-player-controls` stage `back-c`). Never takes focus.
 */
@Composable
internal fun ExitConfirmPill(
    visible: Boolean,
    modifier: Modifier = Modifier
) {
    val fadeMs = NuvioTheme.motion.durations.fast
    val osd = NuvioTheme.marquee.osd
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(tween(fadeMs)),
        exit = fadeOut(tween(fadeMs)),
        modifier = modifier.padding(
            start = NuvioTheme.layout.tvSafeHorizontal,
            end = NuvioTheme.layout.tvSafeHorizontal,
            bottom = osd.bottomInset + EXIT_PILL_BOTTOM_CLEARANCE
        )
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(osd.pillRowGap),
            modifier = Modifier
                .height(osd.pillHeight)
                .background(NuvioTheme.marquee.glassFill, CircleShape)
                .padding(horizontal = osd.pillPadding)
        ) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .height(KEY_CHIP_HEIGHT)
                    .background(NuvioPrimitives.white.copy(alpha = KEY_CHIP_FILL_ALPHA), CircleShape)
                    .padding(horizontal = KEY_CHIP_PADDING_HORIZONTAL)
            ) {
                Text(
                    text = stringResource(R.string.player_exit_confirm_key),
                    style = NuvioTheme.textStyles.caption.copy(
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 0.6.sp
                    ),
                    color = NuvioPrimitives.black,
                    maxLines = 1
                )
            }
            Text(
                text = stringResource(R.string.player_exit_confirm_message),
                style = NuvioTheme.textStyles.cardLabel,
                color = NuvioPrimitives.white,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}
