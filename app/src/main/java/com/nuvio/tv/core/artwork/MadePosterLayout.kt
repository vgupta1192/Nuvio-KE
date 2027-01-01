package com.nuvio.tv.core.artwork

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import com.nuvio.tv.domain.artwork.MadePoster
import com.nuvio.tv.domain.artwork.PosterShade

// Spec 212 C8: where each part of a made poster goes, for the cards and the maker's preview alike.

/** Where a picture of size [picture] is drawn: always over the whole [card]. */
internal fun MadePoster.imageBox(card: Size, picture: Size): Rect {
    val scale = maxOf(card.width / picture.width, card.height / picture.height) * zoom / 100f
    val size = Size(picture.width * scale, picture.height * scale)
    return Rect(Offset((card.width - size.width) * imageX.share, (card.height - size.height) * imageY.share), size)
}

/** The size of a logo of shape [logo]: [MadePoster.titleSize] wide, less when it would be taller than the [card]. */
internal fun MadePoster.logoSize(card: Size, logo: Size): Size {
    val scale = minOf(card.width * titleSize / 100f / logo.width, card.height / logo.height)
    return Size(logo.width * scale, logo.height * scale)
}

/** Where a title of size [title] is drawn: around its chosen middle, moved as far as it takes to be whole on the [card]. */
internal fun MadePoster.titleBox(card: Size, title: Size): Rect {
    fun start(middle: Float, length: Float, room: Float) = (middle - length / 2).coerceIn(0f, maxOf(0f, room - length))
    return Rect(
        Offset(start(card.width * titleX.share, title.width, card.width), start(card.height * titleY.share, title.height, card.height)),
        title
    )
}

/**
 * The darkening behind a title: clear at [clear], half way there at [half], darkest at [dark], all shares of the card's
 * height. It ends at the card's nearer edge, the lower one from the middle on.
 */
internal data class ShadeRamp(val clear: Float, val half: Float, val dark: Float, val halfAlpha: Float, val darkAlpha: Float)

/** Null = none. [titleMiddle] is a share of the card's height. */
internal fun shadeRamp(shade: PosterShade, titleMiddle: Float): ShadeRamp? {
    val alpha = when (shade) {
        PosterShade.OFF -> return null
        PosterShade.LIGHT -> 0.45f
        PosterShade.MEDIUM -> 0.68f
        PosterShade.STRONG -> 0.90f
    }
    val down = titleMiddle >= 0.5f
    // As if the title were in the lower half; mirrored back below.
    val middle = if (down) titleMiddle else 1f - titleMiddle
    val clear = middle - CLEAR_ABOVE
    val half = middle - HALF_ABOVE
    return if (down) ShadeRamp(clear, half, 1f, alpha * HALF_ALPHA, alpha)
    else ShadeRamp(1f - clear, 1f - half, 0f, alpha * HALF_ALPHA, alpha)
}

private const val CLEAR_ABOVE = 0.44f
private const val HALF_ABOVE = 0.10f
private const val HALF_ALPHA = 0.75f

private val Int.share: Float get() = this / MadePoster.SHARE.toFloat()

/**
 * [text] on [count] lines, the longest as short as can be. [breaks] are the places a line may start or end, 0 and the
 * text's length included; [advances] each character's width. Null when there are too few places.
 */
internal fun balancedLines(text: String, breaks: List<Int>, advances: FloatArray, count: Int): List<String>? {
    val last = breaks.lastIndex
    if (count > last) return null
    val upTo = FloatArray(text.length + 1).also { sums -> advances.forEachIndexed { i, width -> sums[i + 1] = sums[i] + width } }
    // The space a line ends with takes no room.
    val ends = breaks.map { end -> text.substring(0, end).trimEnd().length }
    fun width(from: Int, to: Int) = upTo[ends[to]] - upTo[breaks[from]]

    // longest[line][to]: the least longest line when [line] + 1 lines end at break [to]; start says where the last begins.
    val longest = Array(count) { FloatArray(last + 1) { Float.POSITIVE_INFINITY } }
    val start = Array(count) { IntArray(last + 1) }
    for (to in 1..last) longest[0][to] = width(0, to)
    for (line in 1..<count) {
        for (to in line + 1..last) {
            for (from in line..<to) {
                val widest = maxOf(longest[line - 1][from], width(from, to))
                if (widest < longest[line][to]) {
                    longest[line][to] = widest
                    start[line][to] = from
                }
            }
        }
    }
    var to = last
    return (count - 1 downTo 0).map { line ->
        val from = start[line][to]
        text.substring(breaks[from], ends[to]).also { to = from }
    }.asReversed()
}
