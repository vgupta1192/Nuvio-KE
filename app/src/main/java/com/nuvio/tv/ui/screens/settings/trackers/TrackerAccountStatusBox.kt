package com.nuvio.tv.ui.screens.settings.trackers

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import com.nuvio.tv.R
import com.nuvio.tv.core.tracking.TrackingAccountStatus
import com.nuvio.tv.core.tracking.TrackingSecondAllowance
import com.nuvio.tv.ui.theme.NuvioPrimitives
import com.nuvio.tv.ui.theme.NuvioTheme
import kotlin.math.ceil

/**
 * E2/E5 `.s106q`: "<tracker> requests left today" with "368 of 500" (amber while paused), a bar of what is left, then
 * when it resets and who shares it (or, paused, that plays reach the tracker after the reset), and the service's usage
 * page. With a [TrackingAccountStatus.plan] a Plan line comes first (Spec 105 A2: "Plan  Free"). With a
 * [TrackingAccountStatus.second] allowance (Spec 166 A2/A3) its row follows the bar, the reset line says both reset,
 * and a pause reads 0 in amber on the allowance it spent only.
 */
@Composable
internal fun TrackerAccountStatusBox(name: String, status: TrackingAccountStatus, nowEpochMs: Long) {
    val marquee = NuvioTheme.marquee
    val paused = status.isPaused(nowEpochMs)
    val second = status.second
    val secondSpent = paused && second?.spent == true
    val remaining = if (paused && !secondSpent) 0 else status.remaining
    val count = when {
        remaining != null && status.limit != null -> stringResource(R.string.trackers_quota_of, "%,d".format(remaining), "%,d".format(status.limit))
        remaining != null -> "%,d".format(remaining)
        else -> null
    }
    val lines = buildList {
        status.resetsAtEpochMs?.let { it - nowEpochMs }?.takeIf { it > 0 }?.let { left ->
            val resets = if (second != null) R.string.trackers_quota_both_reset else R.string.trackers_quota_resets
            add(stringResource(resets, timeLeftLabel(left)))
        }
        when {
            paused -> add(stringResource(R.string.trackers_quota_paused, name))
            second != null -> add(stringResource(second.sharedNote))
            else -> add(stringResource(R.string.trackers_quota_shared, name))
        }
        status.usagePage?.let { add(stringResource(R.string.trackers_quota_usage, it)) }
    }
    Column(
        modifier = Modifier
            .padding(start = 6.dp, end = 6.dp, top = 6.dp)
            .fillMaxWidth()
            .background(NuvioPrimitives.white.copy(alpha = 0.06f), RoundedCornerShape(12.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp)
    ) {
        status.plan?.let { plan ->
            Row(modifier = Modifier.padding(bottom = 6.dp), verticalAlignment = Alignment.Bottom) {
                Text(
                    text = stringResource(R.string.trackers_quota_plan),
                    style = NuvioTheme.textStyles.caption.copy(fontWeight = FontWeight.Medium),
                    color = marquee.onImage2,
                    modifier = Modifier.weight(1f)
                )
                Text(
                    text = planLabel(plan),
                    style = NuvioTheme.textStyles.meta.copy(fontWeight = FontWeight.SemiBold),
                    color = NuvioPrimitives.white,
                    maxLines = 1
                )
            }
        }
        Row(verticalAlignment = Alignment.Bottom) {
            Text(
                text = stringResource(R.string.trackers_quota_title, name),
                style = NuvioTheme.textStyles.caption.copy(fontWeight = FontWeight.Medium),
                color = marquee.onImage2,
                modifier = Modifier.weight(1f)
            )
            count?.let {
                Text(
                    text = it,
                    style = NuvioTheme.textStyles.meta.copy(fontSize = 15.sp, fontWeight = FontWeight.SemiBold),
                    color = if ((paused && !secondSpent) || remaining == 0) NuvioPrimitives.warning else NuvioPrimitives.white
                )
            }
        }
        val fraction = remaining?.let { left -> status.limit?.takeIf { it > 0 }?.let { left.toFloat() / it } }
        if (fraction != null) {
            Box(
                modifier = Modifier
                    .padding(top = 8.dp, bottom = 6.dp)
                    .fillMaxWidth()
                    .height(4.dp)
                    .background(NuvioPrimitives.white.copy(alpha = 0.18f), RoundedCornerShape(2.dp))
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxHeight()
                        .fillMaxWidth(fraction.coerceIn(0f, 1f))
                        .background(NuvioPrimitives.successOnImage, RoundedCornerShape(2.dp))
                )
            }
        }
        if (second != null) SecondAllowanceRow(second, spent = secondSpent, afterBar = fraction != null)
        Text(
            text = lines.joinToString(" "),
            style = NuvioTheme.textStyles.caption,
            color = marquee.onImage3
        )
    }
}

/** A3's "Your app key  0 of 2,000": the count white, its remaining amber at 0 (the pause spent it). */
@Composable
private fun SecondAllowanceRow(second: TrackingSecondAllowance, spent: Boolean, afterBar: Boolean) {
    val remaining = if (spent) 0 else second.remaining
    // The whole "%1$s of %2$s" sentence with a mark in the count's slot, split there so a translation places the count.
    val sentence = second.limit?.let { stringResource(R.string.trackers_quota_of, COUNT_MARK, "%,d".format(it)) }
    val count = remaining?.let { left ->
        buildAnnotatedString {
            val parts = sentence?.split(COUNT_MARK, limit = 2).orEmpty()
            append(parts.getOrElse(0) { "" })
            withStyle(SpanStyle(color = if (left == 0) NuvioPrimitives.warning else NuvioPrimitives.white)) {
                append("%,d".format(left))
            }
            append(parts.getOrElse(1) { "" })
        }
    }
    // The bar keeps 6 dp below it; the mockup's 8 dp gap collapses into it.
    Row(modifier = Modifier.padding(top = if (afterBar) 2.dp else 8.dp), verticalAlignment = Alignment.Bottom) {
        Text(
            text = stringResource(second.label),
            style = NuvioTheme.textStyles.caption.copy(fontWeight = FontWeight.Medium),
            color = NuvioTheme.marquee.onImage2,
            modifier = Modifier.weight(1f)
        )
        count?.let {
            Text(
                text = it,
                style = NuvioTheme.textStyles.meta.copy(fontSize = 13.sp, fontWeight = FontWeight.SemiBold),
                color = NuvioPrimitives.white
            )
        }
    }
}

/** The service's plan name as shown: its own word, first letter up ("free" -> "Free"). */
internal fun planLabel(plan: String): String = plan.trim().replaceFirstChar { it.uppercaseChar() }

/** A time left as the panel says it: whole hours, rounded up, from one hour; minutes below that (at least 1). */
internal enum class TimeUnitShown { HOURS, MINUTES }

internal data class TrackerTimeLeft(val unit: TimeUnitShown, val count: Int)

internal fun trackerTimeLeft(ms: Long): TrackerTimeLeft {
    val minutes = ceil(ms.coerceAtLeast(0) / 60_000.0).toInt().coerceAtLeast(1)
    return if (minutes >= 60) {
        TrackerTimeLeft(TimeUnitShown.HOURS, ceil(minutes / 60.0).toInt())
    } else {
        TrackerTimeLeft(TimeUnitShown.MINUTES, minutes)
    }
}

@Composable
internal fun timeLeftLabel(ms: Long): String {
    val left = trackerTimeLeft(ms)
    val res = when (left.unit) {
        TimeUnitShown.HOURS -> R.string.trackers_time_hours
        TimeUnitShown.MINUTES -> R.string.trackers_time_minutes
    }
    return stringResource(res, left.count)
}

/** Stands in for the styled count inside the formatted quota sentence (a private-use character no translation holds). */
private const val COUNT_MARK = "\uE000"
