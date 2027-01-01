package com.nuvio.tv.ui.screens.detail.artwork

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Icon
import androidx.tv.material3.Text
import com.nuvio.tv.R
import com.nuvio.tv.core.artwork.address
import com.nuvio.tv.data.local.MyPhoto
import com.nuvio.tv.data.local.MyPhotosStore
import com.nuvio.tv.domain.artwork.ArtworkSize
import com.nuvio.tv.domain.artwork.ArtworkType
import com.nuvio.tv.domain.artwork.PosterImage
import com.nuvio.tv.ui.screens.profile.PhotoUploadHost
import com.nuvio.tv.ui.screens.profile.PhotoUploadWords
import com.nuvio.tv.ui.screens.profile.formatPhotoDate
import com.nuvio.tv.ui.theme.NuvioPrimitives
import com.nuvio.tv.ui.theme.NuvioTheme
import com.nuvio.tv.ui.util.requestFocusAfterFrames
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** [photo] null = Add from phone. */
private class PhotoTile(val photo: MyPhoto?) : GridTile {
    override val key: String get() = photo?.id ?: "add"
}

private val POSTER_PHOTO_WORDS = PhotoUploadWords(
    stepConfirm = R.string.poster_maker_photo_step_confirm,
    confirmBody = R.string.poster_maker_photo_confirm_body,
    confirm = R.string.poster_maker_photo_use,
    failed = R.string.poster_maker_photo_save_failed,
    picture = R.string.my_photo_panel_title
)

/**
 * The Image page's Photos tab (Spec 212 H1, sandbox part 6): Add from phone, then every poster photo of this TV, upright
 * and wide alike, each covering the shape being made. OK held on one asks to remove it. [entry] and [up] are the page's.
 */
@Composable
internal fun ColumnScope.PosterPhotos(
    maker: PosterMakerViewModel,
    state: PosterMakerState,
    photos: List<MyPhoto>,
    chosen: PosterImage.Photo?,
    keys: Set<String>,
    entry: FocusRequester,
    up: FocusRequester,
    accent: () -> Color
) {
    val landscape = state.target.type == ArtworkType.LANDSCAPE
    val columns = if (landscape) 2 else 3
    val height = if (landscape) BACKDROP_HEIGHT else POSTER_HEIGHT
    val tiles = remember(photos) { listOf(PhotoTile(null)) + photos.map(::PhotoTile) }
    val chosenIndex = tiles.indexOfFirst { it.photo != null && it.photo.id == chosen?.id }
    val grid = rememberGridAt(chosenIndex, columns)
    // The tile held last: once it is gone, the one in its place takes the focus.
    var entryAt by remember { mutableIntStateOf(chosenIndex.coerceAtLeast(0)) }
    val entryIndex = entryAt.coerceAtMost(tiles.lastIndex)

    Box {
        PhotosLine(state.photoNotice, photos.size)
        // Takes the focus from a tile that goes.
        FocusPark(photos)
    }
    var opened by remember { mutableStateOf(false) }
    LaunchedEffect(photos) {
        if (!opened) {
            opened = true
            return@LaunchedEffect
        }
        if (entry.requestFocusAfterFrames()) return@LaunchedEffect
        // It is on the line above, scrolled out.
        grid.scrollToItem(entryIndex)
        entry.requestFocusAfterFrames()
    }
    Spacer(Modifier.height(8.dp))
    TileGrid(
        tiles = tiles,
        chosen = chosenIndex,
        columns = columns,
        entry = entry,
        up = up,
        onLeft = { maker.tryOut(null) },
        entryIndex = entryIndex,
        grid = grid
    ) { tile, isChosen, width, modifier ->
        if (tile.photo == null) {
            AddTile(width, height, accent, onFocused = { maker.tryOut(null) }, onClick = maker::addFromPhone, modifier)
        } else {
            PhotoTileCard(maker, state, tile.photo, isChosen, width, height, accent, modifier) {
                entryAt = tiles.indexOf(tile)
                maker.askToRemove(tile.photo, keys)
            }
        }
    }
    // What came of a photo once the card is gone is in the line above.
    PhotoUploadHost(maker.uploads, POSTER_PHOTO_WORDS, onClosedNotice = {})
}

/** `.ln`: how many there are, or what happened last. */
@Composable
private fun PhotosLine(notice: PosterPhotoNotice?, count: Int) {
    val text = when (notice) {
        null ->
            if (count == 0) stringResource(R.string.poster_maker_photos_note)
            else stringResource(R.string.poster_maker_photos_count, count, MyPhotosStore.CAP)
        PosterPhotoNotice.FULL -> stringResource(R.string.poster_maker_photos_full, count, MyPhotosStore.CAP)
        PosterPhotoNotice.NO_NETWORK -> stringResource(R.string.error_network_required)
        PosterPhotoNotice.NO_PORT -> stringResource(R.string.error_server_ports_unavailable)
        PosterPhotoNotice.CLOSED -> stringResource(R.string.poster_maker_photos_closed)
        PosterPhotoNotice.NOT_SAVED -> stringResource(R.string.photo_upload_failed)
        PosterPhotoNotice.NOT_REMOVED -> stringResource(R.string.my_photo_remove_failed)
    }
    Text(
        text = text,
        style = NuvioTheme.textStyles.caption,
        color = if (notice == null) NuvioTheme.marquee.onImage2 else NuvioPrimitives.warningOnTint,
        // To the panel's edge: the longest line needs it to stay one.
        modifier = Modifier.padding(start = TEXT_INSET, top = 10.dp)
    )
}

// Opaque, or the focused tile's glow would show through it.
private val ADD_FILL = NuvioPrimitives.white.copy(alpha = 0.16f).compositeOver(NuvioPrimitives.black)

/** `.u44add`, in a poster's shape. */
@Composable
private fun AddTile(width: Dp, height: Dp, accent: () -> Color, onFocused: () -> Unit, onClick: () -> Unit, modifier: Modifier) {
    ArtworkTileCard(
        width = width,
        height = height,
        captions = listOf(stringResource(R.string.profile_add_from_phone)),
        isPick = false,
        broken = false,
        accent = accent,
        onFocused = onFocused,
        onClick = onClick,
        modifier = modifier,
        fill = ADD_FILL,
        captionLines = 2
    ) {
        Box(Modifier.fillMaxSize().border(1.5.dp, NuvioPrimitives.white.copy(alpha = 0.32f), CARD_SHAPE))
        Icon(
            painter = painterResource(R.drawable.ic_add_from_phone),
            contentDescription = null,
            tint = NuvioPrimitives.white,
            modifier = Modifier.align(Alignment.Center).size(30.dp)
        )
    }
}

@Composable
private fun PhotoTileCard(
    maker: PosterMakerViewModel,
    state: PosterMakerState,
    photo: MyPhoto,
    isChosen: Boolean,
    width: Dp,
    height: Dp,
    accent: () -> Color,
    modifier: Modifier,
    onHeld: () -> Unit
) {
    // The store lists only names a photo's image can have.
    val image = remember(photo) { PosterImage.photo(photo.id) } ?: return
    var doesNotLoad by remember { mutableStateOf(false) }
    ArtworkTileCard(
        width = width,
        height = height,
        captions = listOf(if (photo.isFromToday()) stringResource(R.string.library_history_today) else photoDate(photo)),
        isPick = isChosen,
        broken = doesNotLoad || state.isBroken(image),
        accent = accent,
        onFocused = { maker.tryOut(PosterPart.Image(image)) },
        onClick = { maker.take(PosterPart.Image(image)) },
        modifier = modifier,
        onLongPress = onHeld
    ) {
        image.address(state.target.ownPoster, ArtworkSize.TILE)?.let {
            TilePicture(it, ArtworkType.BACKDROP, width, height, onLoaded = { doesNotLoad = false }, onBroken = { doesNotLoad = true })
        }
    }
}

private fun MyPhoto.isFromToday(): Boolean {
    val zone = ZoneId.systemDefault()
    return Instant.ofEpochMilli(addedAt.toEpochMilliseconds()).atZone(zone).toLocalDate() == LocalDate.now(zone)
}

@Composable
private fun photoDate(photo: MyPhoto): String = formatPhotoDate(photo.addedAt, LocalConfiguration.current.locales[0])

/** When it came, whose posters lose it, any doubt about that, and that it is for good (H5). */
@Composable
internal fun removalBody(removal: PhotoRemoval, landscape: Boolean): String {
    val names = joined(removal.users)
    return listOfNotNull(
        if (removal.photo.isFromToday()) stringResource(R.string.poster_maker_photo_added_today)
        else stringResource(R.string.poster_maker_photo_added, photoDate(removal.photo)),
        when {
            removal.isInDraft && removal.users.isEmpty() ->
                stringResource(if (landscape) R.string.poster_maker_photo_used_landscape else R.string.poster_maker_photo_used_poster)
            removal.isInDraft ->
                stringResource(if (landscape) R.string.poster_maker_photo_used_landscape_and_by else R.string.poster_maker_photo_used_poster_and_by, names)
            removal.users.isNotEmpty() -> stringResource(R.string.poster_maker_photo_used_by, names)
            // Nobody known: the doubt below says it.
            removal.isUnsure -> null
            else -> stringResource(R.string.poster_maker_photo_unused)
        },
        if (removal.isUnsure) stringResource(R.string.poster_maker_photo_unchecked) else null,
        stringResource(R.string.poster_maker_delete_body)
    ).joinToString(" ")
}
