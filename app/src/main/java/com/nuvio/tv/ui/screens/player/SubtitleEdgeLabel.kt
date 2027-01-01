package com.nuvio.tv.ui.screens.player

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.nuvio.tv.R
import com.nuvio.tv.data.local.SubtitleBoxCorners
import com.nuvio.tv.data.local.SubtitleEdgeStyle
import com.nuvio.tv.data.local.SubtitleStylePreset

@Composable
internal fun subtitleEdgeLabel(edge: SubtitleEdgeStyle): String = when (edge) {
    SubtitleEdgeStyle.NONE -> stringResource(R.string.subtitle_none)
    SubtitleEdgeStyle.OUTLINE -> stringResource(R.string.subtitle_style_outline)
    SubtitleEdgeStyle.DROP_SHADOW -> stringResource(R.string.subtitle_edge_drop_shadow)
}

/** Spec 213: a background corners choice, shared by Settings and the player's Style view. */
@Composable
internal fun subtitleCornersLabel(corners: SubtitleBoxCorners): String = when (corners) {
    SubtitleBoxCorners.SHARP -> stringResource(R.string.sub_corners_sharp)
    SubtitleBoxCorners.SLIGHT -> stringResource(R.string.sub_corners_slight)
    SubtitleBoxCorners.ROUND -> stringResource(R.string.sub_corners_round)
}

/** Spec 172 S2: a preset's chip label, shared by Settings and the player's Style view. */
@Composable
internal fun subtitlePresetLabel(preset: SubtitleStylePreset): String = when (preset) {
    SubtitleStylePreset.STANDARD -> stringResource(R.string.sub_preset_standard)
    SubtitleStylePreset.LARGE -> stringResource(R.string.sub_preset_large)
    SubtitleStylePreset.HIGH_CONTRAST -> stringResource(R.string.sub_preset_high_contrast)
    SubtitleStylePreset.SOFT -> stringResource(R.string.sub_preset_soft)
}
