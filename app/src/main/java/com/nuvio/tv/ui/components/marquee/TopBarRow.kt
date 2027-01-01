package com.nuvio.tv.ui.components.marquee

import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.FileDownload
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.unit.Constraints
import androidx.tv.material3.Icon
import androidx.tv.material3.Text
import com.nuvio.tv.ui.theme.NuvioTheme

/** What the top bar gives up to fit (Spec 205 D7), px. */
internal data class TopBarFit(val updateWidth: Int, val itemGap: Int)

/**
 * Everything at its full width when it fits; else the Update pill at [updateCompact] (its icon), and if that is still
 * too wide, the item gap shrinks just enough. [fixed] is the width of all but the pill and the item gaps.
 */
internal fun topBarFit(width: Int, fixed: Int, updateFull: Int, updateCompact: Int, gaps: Int, gap: Int): TopBarFit {
    if (fixed + updateFull + gaps * gap <= width) return TopBarFit(updateFull, gap)
    val room = width - fixed - updateCompact
    return TopBarFit(updateCompact, (room / gaps).coerceIn(0, gap))
}

/**
 * The top bar's row: [lead] (the wordmark and the tabs, `itemGap` apart) from the start, then at the end the optional
 * [preview] chip, the optional [update] pill, and [end] (the clock and the profile picture), `trailingGap` apart.
 * Too wide, it gives up the pill's word, then shortens the preview chip, then closes the item gaps ([topBarFit]).
 * Two item gaps stay between the tabs and the end group.
 */
@Composable
internal fun TopBarRow(
    lead: @Composable () -> Unit,
    preview: @Composable () -> Unit,
    update: @Composable () -> Unit,
    end: @Composable () -> Unit,
    modifier: Modifier = Modifier
) {
    val bar = NuvioTheme.marquee.topBar
    Layout(contents = listOf(lead, preview, update, end), modifier = modifier) { (leadItems, previewItems, updateItems, endItems), constraints ->
        val loose = Constraints(maxHeight = constraints.maxHeight)
        val leading = leadItems.map { it.measure(loose) }
        val ending = endItems.map { it.measure(loose) }
        val trailingGap = bar.trailingGap.roundToPx()
        val trailingCount = previewItems.size + updateItems.size + endItems.size
        val gaps = leading.size + 1
        val fixed = leading.sumOf { it.width } + ending.sumOf { it.width } + trailingGap * (trailingCount - 1).coerceAtLeast(0)
        val height = constraints.maxHeight
        val previewMin = previewItems.sumOf { it.minIntrinsicWidth(height) }
        val previewFull = previewItems.sumOf { it.maxIntrinsicWidth(height) }
        val updateFull = updateItems.sumOf { it.maxIntrinsicWidth(height) }
        val updateCompact = if (updateItems.isEmpty()) 0 else bar.updatePillHeight.roundToPx()
        val gap = bar.itemGap.roundToPx()
        val whole = topBarFit(constraints.maxWidth, fixed + previewFull, updateFull, updateCompact, gaps, gap)
        // The word goes before a preview chip is shortened, the chip before the tabs move.
        val fit = if (whole.updateWidth == updateFull && whole.itemGap == gap) whole
        else topBarFit(constraints.maxWidth, fixed + previewMin, updateCompact, updateCompact, gaps, gap)
        val pills = updateItems.map { it.measure(loose.copy(maxWidth = fit.updateWidth)) }
        val previewRoom = (constraints.maxWidth - fixed - fit.updateWidth - gaps * fit.itemGap).coerceAtLeast(0)
        val chips = previewItems.map { it.measure(loose.copy(maxWidth = previewRoom)) }
        layout(constraints.maxWidth, constraints.maxHeight) {
            var x = 0
            leading.forEach {
                it.placeRelative(x, (constraints.maxHeight - it.height) / 2)
                x += it.width + fit.itemGap
            }
            x = constraints.maxWidth
            (chips + pills + ending).asReversed().forEach {
                x -= it.width
                it.placeRelative(x, (constraints.maxHeight - it.height) / 2)
                x -= trailingGap
            }
        }
    }
}

/**
 * The Update pill's icon and [label]; given less width than both need, the icon alone, centred in a circle
 * `updatePillHeight` across. The pill itself says the label (the word is not always there to read).
 */
@Composable
internal fun UpdatePillContent(label: String, modifier: Modifier = Modifier) {
    val bar = NuvioTheme.marquee.topBar
    Layout(
        content = {
            Icon(imageVector = Icons.Filled.FileDownload, contentDescription = null, modifier = Modifier.size(bar.updatePillIconSize))
            Text(
                text = label,
                style = NuvioTheme.textStyles.panelButtonSmall,
                maxLines = 1,
                modifier = Modifier.padding(start = bar.updatePillIconGap, end = bar.updatePillPaddingEnd)
            )
        },
        modifier = modifier
    ) { (icon, word), constraints ->
        val height = bar.updatePillHeight.roundToPx()
        val start = bar.updatePillPaddingStart.roundToPx()
        val iconPlaceable = icon.measure(Constraints())
        val wordPlaceable = word.measure(Constraints())
        val full = start + iconPlaceable.width + wordPlaceable.width
        val showWord = full <= constraints.maxWidth
        layout(if (showWord) full else height, height) {
            val iconX = if (showWord) start else (height - iconPlaceable.width) / 2
            iconPlaceable.placeRelative(iconX, (height - iconPlaceable.height) / 2)
            if (showWord) wordPlaceable.placeRelative(start + iconPlaceable.width, (height - wordPlaceable.height) / 2)
        }
    }
}
