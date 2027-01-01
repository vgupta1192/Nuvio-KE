package com.nuvio.tv.ui.screens.player

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Subtitles
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Border
import androidx.tv.material3.Card
import androidx.tv.material3.CardDefaults
import androidx.tv.material3.Icon
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.nuvio.tv.R
import com.nuvio.tv.ui.theme.NuvioTheme

private const val DIMMED_ALPHA = 0.55f
private const val VALUE_ALPHA = 0.6f

/**
 * "Second subtitle" in the Subtitles panel (Spec 222 X3-11, stages two-start, two-mpv, two-no-main): PanelActionRow's
 * pill with [value] at its end. [unavailable]: dimmed, this reason under the label, OK does nothing; still focusable,
 * so the reason can be read.
 */
@Composable
internal fun SecondSubtitleButton(value: String, unavailable: String?, onClick: () -> Unit) {
    val content = Color.White.copy(alpha = if (unavailable == null) 1f else DIMMED_ALPHA)
    val shape = RoundedCornerShape(if (unavailable == null) 999.dp else 20.dp)
    val fill = Color.White.copy(alpha = 0.08f)
    Card(
        onClick = { if (unavailable == null) onClick() },
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.colors(containerColor = fill, focusedContainerColor = fill),
        shape = CardDefaults.shape(shape),
        border = CardDefaults.border(
            border = Border(BorderStroke(1.dp, Color.Transparent), shape = shape),
            focusedBorder = Border(BorderStroke(2.dp, Color.White), shape = shape)
        ),
        scale = CardDefaults.scale(focusedScale = 1f, pressedScale = 1f)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(9.dp)
        ) {
            Icon(
                imageVector = Icons.Default.Subtitles,
                contentDescription = null,
                tint = content,
                modifier = Modifier.size(16.dp)
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.subtitle_second),
                    style = MaterialTheme.typography.bodyMedium,
                    color = content,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (unavailable != null) {
                    Text(
                        text = unavailable,
                        style = MaterialTheme.typography.bodySmall,
                        color = NuvioTheme.marquee.onImage2
                    )
                }
            }
            if (unavailable == null) {
                Text(
                    text = value,
                    style = MaterialTheme.typography.bodySmall,
                    color = Color.White.copy(alpha = VALUE_ALPHA),
                    maxLines = 1
                )
            }
        }
    }
}
