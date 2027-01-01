package com.nuvio.tv.ui.screens.detail.artwork

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BrokenImage
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Icon
import coil3.imageLoader
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.request.allowHardware
import coil3.size.Precision
import coil3.size.Scale
import coil3.toBitmap
import com.nuvio.tv.core.artwork.MadePosterDrawing
import com.nuvio.tv.core.artwork.MadePosterParts
import com.nuvio.tv.core.artwork.PosterText
import com.nuvio.tv.core.artwork.address
import com.nuvio.tv.core.artwork.drawMadePoster
import com.nuvio.tv.domain.artwork.MadePoster
import com.nuvio.tv.domain.artwork.PosterImage
import com.nuvio.tv.domain.artwork.PosterTitle
import com.nuvio.tv.ui.theme.NuvioPrimitives

/** A [poster] with its own [parts], loaded; a part that does not load is missing. */
internal class DrawnPoster(val poster: MadePoster, val parts: MadePosterParts) {
    val isImageBroken: Boolean get() = poster.image !is PosterImage.Colour && parts.image == null
}

/**
 * [poster] ready to draw (Spec 212 C14). Its parts are loaded once, large enough for [width] x [height] at the most zoom,
 * so a step only draws again. While one loads, what was last whole stays: an old picture is never drawn with a new crop.
 * [isImageGone]: its photo was removed, so what is loaded of it goes too. [attempt] growing asks again for a part that did not load.
 */
@Composable
internal fun rememberDrawnPoster(
    poster: MadePoster?,
    name: String,
    ownPoster: String?,
    isImageGone: Boolean,
    width: Dp,
    height: Dp,
    attempt: Int,
    onPartLoaded: (address: String, loaded: Boolean) -> Unit
): DrawnPoster? {
    val context = LocalContext.current
    val (widthPx, heightPx) = with(LocalDensity.current) { width.roundToPx() to height.roundToPx() }
    val zoom = MadePoster.ZOOM.last / 100
    val imageUrl = poster?.image?.takeUnless { isImageGone }?.address(ownPoster)
    val logoUrl = poster?.title?.address()
    val image = rememberPart(imageUrl, widthPx * zoom, heightPx * zoom, Scale.FILL, attempt, onPartLoaded)
    val logo = rememberPart(logoUrl, widthPx, heightPx, Scale.FIT, attempt, onPartLoaded)
    val isText = poster?.title == PosterTitle.Text
    val text = remember(name, isText) {
        if (isText) MadePosterDrawing.titleText(name)?.let { PosterText.of(it, PosterText.typeface(context)) } else null
    }
    val last = remember { LastDrawn() }
    if (poster == null) return null
    val isWhole = (imageUrl == null || image != null) && (logoUrl == null || logo != null)
    val drawn = remember(poster, image, logo, text) {
        if (isWhole) DrawnPoster(poster, MadePosterParts(image?.bitmap, logo?.bitmap, text)) else null
    }
    val isGood = drawn != null && !drawn.isImageBroken && (logoUrl == null || logo?.bitmap != null)
    SideEffect { if (isGood) last.drawn = drawn }
    return drawn ?: last.drawn
}

private class LastDrawn {
    var drawn: DrawnPoster? = null
}

/** [bitmap] null = [address] does not load. */
private class LoadedPart(val address: String, val bitmap: Bitmap?)

@Composable
private fun rememberPart(
    address: String?,
    width: Int,
    height: Int,
    scale: Scale,
    attempt: Int,
    onLoaded: (address: String, loaded: Boolean) -> Unit
): LoadedPart? {
    val context = LocalContext.current
    val latestOnLoaded by rememberUpdatedState(onLoaded)
    var part by remember { mutableStateOf<LoadedPart?>(null) }
    LaunchedEffect(address, width, height, attempt) {
        if (address == null || part.let { it?.address == address && it.bitmap != null }) return@LaunchedEffect
        // Asked for again, an earlier failure is no longer what the poster shows.
        part = null
        val request = ImageRequest.Builder(context)
            .data(address)
            .size(width, height)
            .scale(scale)
            // Never larger than the file: a backdrop filling a portrait card at the most zoom would take 20 MB.
            .precision(Precision.INEXACT)
            // The painter also draws on software canvases (the cards'), and must draw the same here.
            .allowHardware(false)
            // Trying out forty backdrops would push Home's cards out.
            .memoryCachePolicy(CachePolicy.DISABLED)
            .build()
        val bitmap = (context.imageLoader.execute(request) as? SuccessResult)?.image?.toBitmap()
        part = LoadedPart(address, bitmap)
        latestOnLoaded(address, bitmap != null)
    }
    return part?.takeIf { it.address == address }
}

/** [drawn] as a card of [width] x [height]. */
@Composable
internal fun PosterCard(drawn: DrawnPoster, width: Dp, height: Dp, modifier: Modifier = Modifier) {
    Box(modifier = modifier.size(width, height).clip(CARD_SHAPE)) {
        Canvas(Modifier.fillMaxSize()) {
            drawIntoCanvas { it.nativeCanvas.drawMadePoster(drawn.poster, drawn.parts, size.width.toInt(), size.height.toInt()) }
        }
        if (drawn.isImageBroken) {
            Icon(
                imageVector = Icons.Filled.BrokenImage,
                contentDescription = null,
                tint = NuvioPrimitives.white.copy(alpha = 0.5f),
                modifier = Modifier.align(Alignment.TopCenter).offset(y = height * BROKEN_ICON_DOWN).size(BROKEN_ICON)
            )
        }
    }
}

/** A card's size for the steps, which only need its shape. */
internal fun cardSize(width: Dp, height: Dp): Size = Size(width.value, height.value)

internal val CARD_SHAPE = RoundedCornerShape(12.dp)
private val BROKEN_ICON = 34.dp
private const val BROKEN_ICON_DOWN = 0.38f
