package com.nuvio.tv.ui.screens.detail.artwork

import androidx.compose.ui.geometry.Size
import com.nuvio.tv.core.artwork.imageBox
import com.nuvio.tv.core.artwork.titleBox
import com.nuvio.tv.domain.artwork.ArtworkType
import com.nuvio.tv.domain.artwork.MadePoster
import com.nuvio.tv.domain.artwork.PosterImage
import com.nuvio.tv.domain.artwork.PosterShade
import com.nuvio.tv.domain.artwork.PosterTitle
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

// Spec 212 C11: the steps of the poster maker. A step that cannot go further gives the poster back unchanged.

private const val ZOOM_STEP = 10
private const val SIZE_STEP = 2

/** 2% of the card, as a share of it. */
private const val MOVE_STEP = 20
private const val MIDDLE = MadePoster.SHARE / 2

/** Less than this share of the card hidden is rounding, not a picture that can slide. */
private const val HIDDEN_AT_LEAST = 0.005f

/** What the maker opens on: the whole of [image], centred, with [title] low on it, at the left of a landscape one. */
internal fun openingPoster(type: ArtworkType, image: PosterImage, title: PosterTitle): MadePoster {
    val landscape = type == ArtworkType.LANDSCAPE
    return checkNotNull(
        MadePoster.of(
            image = image,
            zoom = MadePoster.ZOOM.first,
            imageX = MIDDLE,
            imageY = MIDDLE,
            title = title,
            titleSize = openingTitleSize(type),
            titleX = if (landscape) 270 else MIDDLE,
            titleY = if (landscape) 820 else 850,
            shade = PosterShade.MEDIUM
        )
    )
}

internal fun openingTitleSize(type: ArtworkType): Int = if (type == ArtworkType.LANDSCAPE) 44 else 78

/** Another picture starts whole and centred: a crop belongs to the picture it was made on. */
internal fun MadePoster.withImage(image: PosterImage): MadePoster =
    if (image.isSameAs(this.image)) this
    else changed(image = image, zoom = MadePoster.ZOOM.first, imageX = MIDDLE, imageY = MIDDLE)

/** The title keeps its size and its place. */
internal fun MadePoster.withTitle(title: PosterTitle): MadePoster = changed(title = title)

internal fun MadePoster.zoomed(steps: Int): MadePoster =
    changed(zoom = (zoom + steps * ZOOM_STEP).coerceIn(MadePoster.ZOOM))

/** [drawn] is the title as it is on the [card]: a tall one is drawn smaller than asked, and going smaller starts there. */
internal fun MadePoster.resized(steps: Int, drawn: Size, card: Size): MadePoster {
    val from = if (steps < 0) min(titleSize, ceil(drawn.width * 100 / card.width).toInt()) else titleSize
    return changed(titleSize = (from + steps * SIZE_STEP).coerceIn(MadePoster.TITLE_SIZE))
}

internal fun MadePoster.shaded(steps: Int): MadePoster =
    changed(shade = PosterShade.entries[(shade.ordinal + steps).coerceIn(PosterShade.entries.indices)])

/** Slides the [picture] on the [card] by [right] and [down] presses, the way the arrow points; it always covers the card. */
internal fun MadePoster.imageMoved(right: Int, down: Int, picture: Size, card: Size): MadePoster {
    val box = imageBox(card, picture)
    return changed(
        imageX = slid(imageX, right, box.width, card.width),
        imageY = slid(imageY, down, box.height, card.height)
    )
}

/** The share is that of the hidden rest, and moving the picture right shows what is hidden at its left. */
private fun slid(share: Int, steps: Int, picture: Float, card: Float): Int {
    val hidden = picture - card
    if (hidden < card * HIDDEN_AT_LEAST) return share
    val step = max(1, (MOVE_STEP * card / hidden).roundToInt())
    return (share - steps * step).coerceIn(0, MadePoster.SHARE)
}

/** Moves the title, drawn at the size [title], from where it is drawn: all of it stays on the [card]. It stops once in the middle. */
internal fun MadePoster.titleMoved(right: Int, down: Int, title: Size, card: Size): MadePoster {
    val middle = titleBox(card, title).center
    val fromX = (middle.x / card.width * MadePoster.SHARE).roundToInt()
    val fromY = (middle.y / card.height * MadePoster.SHARE).roundToInt()
    val across = moved(fromX, right, title.width / card.width)
    val along = moved(fromY, down, title.height / card.height)
    val passesMiddle = (fromX - MIDDLE) * (across - MIDDLE) < 0
    // Against the edge nothing is seen to move, so nothing changes, also where the saved place lies past what is drawn.
    return changed(
        titleX = if (right == 0 || across == fromX) titleX else if (passesMiddle) MIDDLE else across,
        titleY = if (down == 0 || along == fromY) titleY else along
    )
}

/** [length] is the title's, as a share of the card's. */
private fun moved(middle: Int, steps: Int, length: Float): Int {
    // Rounded as [middle] is, so the edge is where the title is drawn against it.
    val first = (length / 2 * MadePoster.SHARE).roundToInt()
    val last = MadePoster.SHARE - first
    return if (first > last) MIDDLE else (middle + steps * MOVE_STEP).coerceIn(first, last)
}

/** Whether the title stands in the middle across, where the guide shows. */
internal val MadePoster.isTitleCentred: Boolean get() = titleX == MIDDLE

/** The same picture, whatever its source says about its language today. */
internal fun PosterImage.isSameAs(other: PosterImage): Boolean =
    if (this is PosterImage.Picture && other is PosterImage.Picture) from == other.from && pick.imageKey == other.pick.imageKey
    else this == other

/** The same title, whatever its source says about a logo's language today. */
internal fun PosterTitle.isSameAs(other: PosterTitle): Boolean =
    if (this is PosterTitle.Logo && other is PosterTitle.Logo) pick.imageKey == other.pick.imageKey else this == other

private fun MadePoster.changed(
    image: PosterImage = this.image,
    zoom: Int = this.zoom,
    imageX: Int = this.imageX,
    imageY: Int = this.imageY,
    title: PosterTitle = this.title,
    titleSize: Int = this.titleSize,
    titleX: Int = this.titleX,
    titleY: Int = this.titleY,
    shade: PosterShade = this.shade
): MadePoster = checkNotNull(MadePoster.of(image, zoom, imageX, imageY, title, titleSize, titleX, titleY, shade))
