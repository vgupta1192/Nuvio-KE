package com.nuvio.tv.ui.screens.detail.artwork

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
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
import androidx.compose.material.icons.filled.BrokenImage
import androidx.compose.material.icons.filled.Check
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.tv.material3.Icon
import androidx.tv.material3.Text
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import coil3.request.crossfade
import coil3.size.Scale
import com.nuvio.tv.R
import com.nuvio.tv.domain.artwork.ArtworkType
import com.nuvio.tv.ui.components.marquee.MarqueeCard
import com.nuvio.tv.ui.components.marquee.MarqueeCardTitle
import com.nuvio.tv.ui.screens.home.MarqueeImageSpec
import com.nuvio.tv.ui.theme.NuvioPrimitives
import com.nuvio.tv.ui.theme.NuvioTheme
import com.nuvio.tv.ui.theme.forContent

/** `.t`: a picture with its caption (one line, or two under a poster) and the tick on the viewer's pick. [onLongPress]: OK held, or MENU. */
@Composable
internal fun ArtworkTileCard(
    width: Dp,
    height: Dp,
    captions: List<String>,
    isPick: Boolean,
    broken: Boolean,
    accent: () -> Color,
    onFocused: () -> Unit,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    fill: Color = NuvioTheme.marquee.artwork.tileFill,
    onLongPress: (() -> Unit)? = null,
    captionLines: Int = 1,
    picture: @Composable BoxScope.() -> Unit
) {
    val marquee = NuvioTheme.marquee
    val tokens = marquee.artwork
    var focused by remember { mutableStateOf(false) }
    val description = captions.joinToString(", ")
    // Raised as a whole, so the ring and the glow lie over the next tiles.
    Column(modifier = Modifier.zIndex(if (focused) 1f else 0f)) {
        MarqueeCard(
            onClick = onClick,
            width = width,
            height = height,
            onLongPress = onLongPress,
            containerColor = if (broken) tokens.brokenFill else fill,
            glowColor = if (focused) accent().copy(alpha = marquee.glowCardAlpha) else Color.Transparent,
            modifier = modifier
                .semantics { contentDescription = description }
                .onFocusChanged {
                    if (focused != it.isFocused) {
                        focused = it.isFocused
                        if (it.isFocused) onFocused()
                    }
                }
        ) {
            // Still there while broken: a second try loads in it.
            Box(modifier = Modifier.fillMaxSize().alpha(if (broken) 0f else 1f), content = picture)
            if (broken) {
                Icon(
                    imageVector = Icons.Filled.BrokenImage,
                    contentDescription = null,
                    tint = marquee.onImage2,
                    modifier = Modifier.align(Alignment.Center).size(tokens.brokenIcon)
                )
            }
            if (isPick) PickTick(warning = broken, modifier = Modifier.align(Alignment.TopEnd))
        }
        Column(modifier = Modifier.width(width).padding(top = tokens.captionGap).offset(y = if (focused) tokens.captionFocusShift else 0.dp)) {
            captions.forEachIndexed { index, caption ->
                Text(
                    text = caption,
                    style = NuvioTheme.textStyles.caption.forContent(),
                    color = if (focused && index == 0) NuvioPrimitives.white else marquee.onImage2,
                    maxLines = captionLines,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
private fun PickTick(warning: Boolean, modifier: Modifier) {
    val tokens = NuvioTheme.marquee.artwork
    Box(
        modifier = modifier
            .padding(tokens.tickInset)
            .shadow(3.dp, CircleShape)
            .size(tokens.tickSize)
            .background(if (warning) NuvioPrimitives.warning else NuvioPrimitives.white, CircleShape),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = Icons.Filled.Check,
            contentDescription = stringResource(R.string.artwork_cd_your_pick),
            tint = NuvioPrimitives.black,
            modifier = Modifier.size(tokens.tickIcon)
        )
    }
}

/** `.t.sk`: a place a source may still fill. */
@Composable
internal fun ArtworkSkeletonTile(height: Dp) {
    val tokens = NuvioTheme.marquee.artwork
    val fill = tokens.skeletonFill
    Column {
        Box(Modifier.fillMaxWidth().height(height).background(fill, RoundedCornerShape(NuvioTheme.marquee.cardRadius)))
        Box(
            Modifier
                .padding(top = SKELETON_CAPTION_GAP)
                .fillMaxWidth(SKELETON_CAPTION_WIDTH)
                .height(SKELETON_CAPTION_HEIGHT)
                .background(fill, RoundedCornerShape(SKELETON_CAPTION_HEIGHT / 2))
        )
    }
}

/**
 * [address] in a [width] x [height] tile, filling it, or fitted inside for a logo. No fade: a fast scroll would show
 * nothing else. [attempt] changes to load it again.
 */
@Composable
internal fun BoxScope.TilePicture(
    address: String,
    type: ArtworkType,
    width: Dp,
    height: Dp,
    attempt: Int = 0,
    onLoaded: () -> Unit = {},
    onBroken: () -> Unit = {}
) {
    val tokens = NuvioTheme.marquee.artwork
    val logo = type == ArtworkType.LOGO
    val boxWidth = if (logo) width * tokens.logoWidthFraction else width
    val boxHeight = if (logo) height * tokens.logoHeightFraction else height
    val context = LocalContext.current
    val density = LocalDensity.current
    val request = remember(context, address, boxWidth, boxHeight, density) {
        with(density) {
            ImageRequest.Builder(context)
                .data(address)
                .size(boxWidth.roundToPx(), boxHeight.roundToPx())
                .scale(if (logo) Scale.FIT else Scale.FILL)
                .crossfade(false)
                .build()
        }
    }
    key(attempt) {
        AsyncImage(
            model = request,
            contentDescription = null,
            onSuccess = { onLoaded() },
            onError = { onBroken() },
            contentScale = if (logo) ContentScale.Fit else ContentScale.Crop,
            modifier = Modifier.align(Alignment.Center).size(boxWidth, boxHeight)
        )
    }
}

/** A Home card's own picture: a rating poster, or a pick with what follows it. */
@Composable
internal fun SpecPicture(spec: MarqueeImageSpec, onLoaded: () -> Unit = {}, onBroken: () -> Unit = {}) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val request = remember(context, spec, density) {
        with(density) { spec.request(context, spec.width.roundToPx(), spec.height.roundToPx()).crossfade(false).build() }
    }
    AsyncImage(
        model = request,
        contentDescription = null,
        onSuccess = { onLoaded() },
        onError = { onBroken() },
        contentScale = ContentScale.Crop,
        modifier = Modifier.fillMaxSize()
    )
}

/** The Automatic logo tile of a title without a logo: its name, as the page writes it. */
@Composable
internal fun BoxScope.NameInTile(name: String) {
    Text(
        text = name,
        style = NuvioTheme.textStyles.panelStateTitle.forContent(),
        color = NuvioPrimitives.white,
        textAlign = TextAlign.Center,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.align(Alignment.Center).padding(horizontal = NAME_PADDING)
    )
}

/** `.pv`: a poster or landscape card at its Home size, as Details shows neither. [title] null = drawn on the picture. */
@Composable
internal fun OnHomeCard(spec: MarqueeImageSpec?, width: Dp, height: Dp, title: String?, modifier: Modifier = Modifier) {
    val marquee = NuvioTheme.marquee
    val shape = RoundedCornerShape(marquee.cardRadius)
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(marquee.artwork.homeLabelGap)) {
        Text(
            text = stringResource(R.string.artwork_on_home),
            style = NuvioTheme.textStyles.caption,
            color = NuvioPrimitives.white,
            maxLines = 1,
            modifier = Modifier
                .background(NuvioPrimitives.black.copy(alpha = 0.72f), RoundedCornerShape(10.dp))
                .padding(horizontal = 9.dp, vertical = 2.dp)
        )
        Box(
            modifier = Modifier
                .shadow(HOME_CARD_SHADOW, shape)
                .size(width, height)
                .clip(shape)
                .background(marquee.artwork.tileFill)
        ) {
            if (spec != null) SpecPicture(spec)
            if (title != null) MarqueeCardTitle(text = title)
        }
    }
}

private val SKELETON_CAPTION_GAP = 10.dp
private val SKELETON_CAPTION_HEIGHT = 8.dp
private const val SKELETON_CAPTION_WIDTH = 0.6f
private val NAME_PADDING = 10.dp
private val HOME_CARD_SHADOW = 12.dp
