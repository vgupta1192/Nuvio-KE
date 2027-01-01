package com.nuvio.tv.ui.components

import android.view.KeyEvent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bedtime
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import com.nuvio.tv.R
import com.nuvio.tv.core.player.SleepTarget
import com.nuvio.tv.core.player.SleepTimer
import com.nuvio.tv.core.player.SleepTimerState
import com.nuvio.tv.ui.components.marquee.MarqueeEyebrow
import com.nuvio.tv.ui.components.marquee.MarqueeGlassTextButton
import com.nuvio.tv.ui.components.marquee.MarqueeVeilDialog
import com.nuvio.tv.ui.theme.NuvioPrimitives
import com.nuvio.tv.ui.theme.NuvioTheme
import com.nuvio.tv.ui.util.dpadEndKey
import com.nuvio.tv.ui.util.dpadStartKey
import com.nuvio.tv.ui.util.isSelectKey
import kotlinx.coroutines.delay

// The sleep timer's shared pieces (Spec 222 X3-01; sandbox spec-222-player-extras v5, stages sleep-*).

/** The timer's icon, in the player and Live TV. */
internal val SleepTimerIcon: ImageVector get() = Icons.Filled.Bedtime

/** The choice's row among [SleepTimer.MINUTES], -1 when none of them is set. */
internal fun SleepTimerState.minutesIndex(): Int =
    (this as? SleepTimerState.At)?.let { SleepTimer.MINUTES.indexOf(it.minutes) } ?: -1

/** The wall clock, read again every second: the times beside the choices count from now. */
@Composable
internal fun rememberWallNowMs(): Long {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            now = System.currentTimeMillis()
            delay(1_000L - now % 1_000L)
        }
    }
    return now
}

/**
 * [timer]'s last minute over [target]'s screen (stage `sleep-warning`), in its own window: it takes every key, over
 * any panel or dialog. [onKeyAnswer]: a key answered it, which the activity never sees. [dim] = the player's HDR dim.
 */
@Composable
internal fun SleepTimerCardHost(
    timer: SleepTimer,
    target: SleepTarget,
    accent: () -> Color,
    onKeyAnswer: () -> Unit,
    dim: Modifier = Modifier
) {
    val card by timer.card.collectAsState()
    val shown = card?.takeIf { it.target === target } ?: return
    SleepTimerCardView(
        secondsLeft = shown.secondsLeft,
        accent = accent,
        onMore = {
            onKeyAnswer()
            timer.setMinutes(SleepTimer.MORE_MINUTES)
        },
        onTurnOff = {
            onKeyAnswer()
            timer.turnOff()
        },
        dim = dim
    )
}

@Composable
private fun SleepTimerCardView(
    secondsLeft: Int,
    accent: () -> Color,
    onMore: () -> Unit,
    onTurnOff: () -> Unit,
    dim: Modifier
) {
    val marquee = NuvioTheme.marquee
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val more = remember { FocusRequester() }
    val turnOff = remember { FocusRequester() }
    val keys = remember { SleepCardKeys() }
    MarqueeVeilDialog(onDismissRequest = onMore, veil = Color.Transparent, initialFocus = more) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .cornerShade(rtl)
                .onPreviewKeyEvent { event ->
                    val key = event.nativeKeyEvent
                    val dpad = when (key.keyCode) {
                        dpadStartKey(rtl) -> SleepCardKeys.Dpad.START
                        dpadEndKey(rtl) -> SleepCardKeys.Dpad.END
                        else -> null
                    }
                    when (keys.handle(key.keyCode, key.action, key.repeatCount, dpad)) {
                        SleepCardKeys.Answer.PASS -> return@onPreviewKeyEvent false
                        SleepCardKeys.Answer.NONE -> Unit
                        SleepCardKeys.Answer.FOCUS_MORE -> runCatching { more.requestFocus() }
                        SleepCardKeys.Answer.FOCUS_OFF -> runCatching { turnOff.requestFocus() }
                        SleepCardKeys.Answer.MORE -> onMore()
                        SleepCardKeys.Answer.OFF -> onTurnOff()
                    }
                    true
                }
        ) {
            val shape = RoundedCornerShape(12.dp)
            Column(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(end = NuvioTheme.layout.tvSafeHorizontal, bottom = 48.dp)
                    .then(dim)
                    .width(360.dp)
                    .background(CARD_FILL, shape)
                    .border(1.dp, NuvioPrimitives.white.copy(alpha = 0.14f), shape)
                    .padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 16.dp)
            ) {
                MarqueeEyebrow(text = stringResource(R.string.sleep_timer), accent = accent)
                Text(
                    text = pluralStringResource(R.plurals.sleep_timer_stopping_in, secondsLeft, secondsLeft),
                    style = NuvioTheme.textStyles.osdTitle.copy(
                        fontSize = 16.sp, lineHeight = 24.sp, fontWeight = FontWeight.SemiBold, fontFeatureSettings = "tnum"
                    ),
                    color = NuvioPrimitives.white,
                    maxLines = 2,
                    modifier = Modifier.padding(top = 4.dp, bottom = 12.dp)
                )
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    MarqueeGlassTextButton(
                        label = pluralStringResource(
                            R.plurals.sleep_timer_more_minutes, SleepTimer.MORE_MINUTES, SleepTimer.MORE_MINUTES
                        ),
                        onClick = onMore,
                        modifier = Modifier.weight(1f, fill = false).focusRequester(more),
                        height = 36.dp,
                        horizontalPadding = 16.dp,
                        textStyle = NuvioTheme.textStyles.panelButtonSmall
                    )
                    MarqueeGlassTextButton(
                        label = stringResource(R.string.sleep_timer_turn_off),
                        onClick = onTurnOff,
                        modifier = Modifier.weight(1f, fill = false).focusRequester(turnOff),
                        height = 36.dp,
                        horizontalPadding = 16.dp,
                        textStyle = NuvioTheme.textStyles.panelButtonSmall
                    )
                }
            }
        }
    }
}

/** `.xshade`: black at the card's bottom corner, gone at 45% of the way to the opposite one. */
private fun Modifier.cornerShade(rtl: Boolean): Modifier = drawBehind {
    val reach = (size.width + size.height) / 4
    val toward = if (rtl) -1f else 1f
    val start = Offset(size.width / 2 + toward * reach, size.height / 2 + reach)
    val end = Offset(start.x - toward * reach * 0.9f, start.y - reach * 0.9f)
    drawRect(Brush.linearGradient(0f to Color.Black.copy(alpha = 0.55f), 1f to Color.Transparent, start = start, end = end))
}

/**
 * What a key does on the card: OK the focused choice, a move between the two moves, volume is let through, and any
 * other key gives more time. A key answers on its release, and only when it was pressed here: one already held as the
 * card came up was meant for the film, and one let go after the card has gone would reach it.
 */
internal class SleepCardKeys {
    enum class Dpad { START, END }
    enum class Answer { PASS, NONE, FOCUS_MORE, FOCUS_OFF, MORE, OFF }

    private var pressed: Int? = null
    private var onOff = false

    fun handle(keyCode: Int, action: Int, repeatCount: Int, dpad: Dpad?): Answer {
        when (keyCode) {
            KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_VOLUME_MUTE -> return Answer.PASS
        }
        if (action == KeyEvent.ACTION_DOWN) {
            if (repeatCount > 0) return Answer.NONE
            pressed = keyCode
            // A move needs no release: it changes nothing but the focus.
            if (dpad == Dpad.END) {
                pressed = null
                onOff = true
                return Answer.FOCUS_OFF
            }
            if (dpad == Dpad.START && onOff) {
                pressed = null
                onOff = false
                return Answer.FOCUS_MORE
            }
            return Answer.NONE
        }
        if (action != KeyEvent.ACTION_UP || pressed != keyCode) return Answer.NONE
        pressed = null
        return if (isSelectKey(keyCode) && onOff) Answer.OFF else Answer.MORE
    }
}

private val CARD_FILL = Color(0xEB121212)
