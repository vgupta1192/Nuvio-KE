package com.nuvio.tv.ui.screens.detail.artwork

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.OpenWith
import androidx.compose.material.icons.filled.Warning
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Icon
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import coil3.compose.AsyncImage
import com.nuvio.tv.R
import com.nuvio.tv.core.artwork.address
import com.nuvio.tv.core.artwork.titleBox
import com.nuvio.tv.data.local.MyPhotoKind
import com.nuvio.tv.domain.artwork.ArtworkPick
import com.nuvio.tv.domain.artwork.ArtworkSize
import com.nuvio.tv.domain.artwork.ArtworkType
import com.nuvio.tv.domain.artwork.MadePoster
import com.nuvio.tv.domain.artwork.PosterImage
import com.nuvio.tv.domain.artwork.PosterShade
import com.nuvio.tv.domain.artwork.PosterTitle
import com.nuvio.tv.ui.components.CompactPanel
import com.nuvio.tv.ui.components.PanelEyebrowText
import com.nuvio.tv.ui.components.PanelRule
import com.nuvio.tv.ui.components.PanelStepperRow
import com.nuvio.tv.ui.components.PlayerPanelRow
import com.nuvio.tv.ui.components.marquee.MarqueeConfirmPanel
import com.nuvio.tv.ui.components.marquee.MarqueeGlassTextButton
import com.nuvio.tv.ui.components.marquee.MarqueeSpinner
import com.nuvio.tv.ui.theme.NuvioPrimitives
import com.nuvio.tv.ui.theme.NuvioTheme
import com.nuvio.tv.ui.theme.forContent
import com.nuvio.tv.ui.util.requestFocusAfterFrames

/** What the maker needs to know of the title's saved pictures, read when OK is pressed. */
internal class PosterMakerTitle(
    /** The title's keys now, its TMDB number among them once that is found. */
    val keys: Set<String>,
    /** The title has a made poster the maker was not opened on. */
    val hasUnseen: Boolean,
    /** The made poster is what the cards draw, and nothing was picked under it. */
    val deleteShowsAutomatic: Boolean
)

/**
 * The poster maker (Spec 212 C15, sandbox `spec-212-poster-maker` v10 direction A), full screen in place of the artwork
 * panel: the poster large, beside it a Home card at its real size, and one list at the end with a page for the image and
 * one for the logo. The focus cannot leave. [backdrop] is the page's, dark behind it all.
 */
@Composable
internal fun PosterMaker(
    maker: PosterMakerViewModel,
    state: PosterMakerState,
    title: PosterMakerTitle,
    addonName: String?,
    backdrop: String?,
    accent: () -> Color
) {
    val landscape = state.target.type == ArtworkType.LANDSCAPE
    val width = if (landscape) 464.dp else 296.dp
    val height = if (landscape) 261.dp else 444.dp
    val drawn = rememberDrawnPoster(
        state.shown, state.target.name, state.target.ownPoster, state.shown?.image?.let(state::isGone) == true, width, height, state.attempt, maker::onPartLoaded
    )
    val steps = PosterSteps(state, drawn, cardSize(width, height))
    val lastRow = remember { LastRow() }

    BackHandler(onBack = maker::back)
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(NuvioPrimitives.black)
            .focusProperties { onExit = { cancelFocusChange() } }
            .focusGroup()
    ) {
        FocusPark(state.page)
        if (backdrop != null) {
            AsyncImage(model = backdrop, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
        }
        Box(Modifier.fillMaxSize().background(NuvioPrimitives.black.copy(alpha = VEIL_ALPHA)))
        Preview(drawn, landscape, width, height, movesImage = state.page == PosterMakerPage.MOVING_IMAGE, accent)
        CompactPanel(
            modifier = Modifier
                .align(Alignment.CenterEnd)
                .padding(PANEL_INSET)
                .width(PANEL_WIDTH)
                .fillMaxHeight()
                .alpha(if (state.isMoving) OFF_ALPHA else 1f),
            contentPadding = PaddingValues(start = PANEL_PADDING, top = PANEL_PADDING, end = PANEL_PADDING)
        ) {
            when (state.page) {
                PosterMakerPage.IMAGE -> {
                    PanelHeader(state, stringResource(R.string.poster_maker_image), below = 19.dp)
                    PosterImagePage(maker, state, title.keys, addonName, accent)
                }
                PosterMakerPage.LOGO -> {
                    PanelHeader(state, stringResource(R.string.playback_osd_title_logo), below = 17.dp)
                    PosterLogoPage(maker, state, addonName, accent)
                }
                else -> {
                    PanelHeader(state, state.target.name, below = 0.dp)
                    PartsList(maker, state, steps, title, lastRow, isOpen = !state.isMoving)
                }
            }
        }
        if (state.isMoving) MoveLayer(maker, state, steps, landscape, width, height)
    }
    state.question?.let { Question(it, maker, state, title) }
}

/** What each step of the list would do to the poster as it is drawn now. */
private class PosterSteps(state: PosterMakerState, drawn: DrawnPoster?, val card: Size) {
    val draft: MadePoster? = state.draft

    /** Null while the image is a colour, loads, or does not load. */
    val picture: Size? = draft?.let { poster -> drawn?.takeIf { it.poster.image.isSameAs(poster.image) }?.parts?.imageSize }

    /** The title as large as it is drawn; null while there is none. */
    val drawnTitle: Size? = draft?.let { poster -> drawn?.takeIf { it.poster.title.isSameAs(poster.title) }?.parts?.titleSize(poster, card) }

    val zooms: Boolean = draft != null && draft.image !is PosterImage.Colour && !state.isImageBroken

    fun canChange(step: MadePoster.() -> MadePoster): Boolean = draft != null && draft.step() != draft

    fun zoom(steps: Int): MadePoster.() -> MadePoster = { zoomed(steps) }
    fun size(steps: Int): MadePoster.() -> MadePoster = { drawnTitle?.let { resized(steps, it, card) } ?: this }
    fun shade(steps: Int): MadePoster.() -> MadePoster = { shaded(steps) }
    fun moveImage(right: Int, down: Int): MadePoster.() -> MadePoster = { picture?.let { imageMoved(right, down, it, card) } ?: this }
    fun moveTitle(right: Int, down: Int): MadePoster.() -> MadePoster = { drawnTitle?.let { titleMoved(right, down, it, card) } ?: this }

    /** The image is larger than the card somewhere. */
    val slides: Boolean = zooms && ARROWS.any { canChange(moveImage(it.right, it.down)) }
}

// --- The poster ---

@Composable
private fun BoxScope.Preview(
    drawn: DrawnPoster?,
    landscape: Boolean,
    width: Dp,
    height: Dp,
    movesImage: Boolean,
    accent: () -> Color
) {
    val place = Modifier.offset(PREVIEW_START, PREVIEW_TOP)
    if (drawn == null) {
        Column(
            modifier = place.size(width, height).background(NuvioTheme.marquee.artwork.skeletonFill, CARD_SHAPE),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically)
        ) {
            MarqueeSpinner(size = 20.dp)
            Text(
                text = stringResource(R.string.poster_maker_looking),
                style = NuvioTheme.textStyles.meta,
                color = NuvioTheme.marquee.onImage2
            )
        }
        return
    }
    val glow = if (movesImage) accent() else NuvioPrimitives.black
    PosterCard(
        drawn, width, height,
        modifier = place
            .shadow(CARD_SHADOW, CARD_SHAPE, clip = false, ambientColor = glow, spotColor = glow)
            .border(CARD_EDGE_WIDTH, CARD_EDGE, CARD_SHAPE)
    )
    if (movesImage) {
        val ring = NuvioTheme.marquee.ringWidth
        Box(
            Modifier
                .offset(PREVIEW_START - ring, PREVIEW_TOP - ring)
                .size(width + ring * 2, height + ring * 2)
                .border(ring, NuvioTheme.marquee.ring, RoundedCornerShape(NuvioTheme.marquee.cardRadius + ring))
        )
    }
    // Home then shows what was there before, never half a poster.
    if (drawn.isImageBroken) return
    val home = NuvioTheme.marquee.home
    val start = if (landscape) PREVIEW_START else SMALL_CARD_START
    val top = if (landscape) 364.dp else 324.dp
    Text(
        text = stringResource(R.string.artwork_on_home),
        style = NuvioTheme.textStyles.caption,
        color = NuvioTheme.marquee.onImage2,
        maxLines = 1,
        modifier = Modifier.offset(start, top - 22.dp)
    )
    PosterCard(
        drawn,
        if (landscape) home.landscapeCardWidth else home.portraitCardWidth,
        if (landscape) home.landscapeCardHeight else home.portraitCardHeight,
        modifier = Modifier
            .offset(start, top)
            .shadow(CARD_SHADOW, CARD_SHAPE, clip = false)
            .border(CARD_EDGE_WIDTH, CARD_EDGE, CARD_SHAPE)
    )
}

/** One arrow of the remote: how it moves things, and how far the up arrow is turned to point there. */
private class Arrow(val key: Key, val right: Int, val down: Int, val turn: Float)

private val ARROWS = listOf(
    Arrow(Key.DirectionUp, 0, -1, 0f),
    Arrow(Key.DirectionRight, 1, 0, 90f),
    Arrow(Key.DirectionDown, 0, 1, 180f),
    Arrow(Key.DirectionLeft, -1, 0, 270f)
)

/** The remote's arrows move the image or the title. They are the screen's own directions, in a right-to-left language too. */
@Composable
private fun BoxScope.MoveLayer(
    maker: PosterMakerViewModel,
    state: PosterMakerState,
    steps: PosterSteps,
    landscape: Boolean,
    width: Dp,
    height: Dp
) {
    val movesTitle = state.page == PosterMakerPage.MOVING_TITLE
    fun step(arrow: Arrow) = if (movesTitle) steps.moveTitle(arrow.right, arrow.down) else steps.moveImage(arrow.right, arrow.down)
    val draft = steps.draft
    val title = steps.drawnTitle
    val box = if (movesTitle && draft != null && title != null) {
        draft.titleBox(steps.card, title).let { Rect(it.left - 15f, it.top - 10f, it.right + 15f, it.bottom + 10f) }
    } else {
        Rect(0f, 0f, width.value, height.value)
    }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocusAfterFrames() }
    Box(
        contentAlignment = AbsoluteAlignment.TopLeft,
        modifier = Modifier.offset(PREVIEW_START, PREVIEW_TOP).size(width, height)
    ) {
        if (movesTitle && draft?.isTitleCentred == true) {
            Box(Modifier.absoluteOffset(x = width / 2).size(1.dp, height).background(NuvioPrimitives.white.copy(alpha = 0.75f)))
        }
        Box(
            Modifier
                .absoluteOffset(box.left.dp, box.top.dp)
                .size(box.width.dp, box.height.dp)
                .then(if (movesTitle) Modifier.border(2.dp, NuvioPrimitives.white, RoundedCornerShape(6.dp)) else Modifier)
                .focusRequester(focus)
                .onPreviewKeyEvent { event ->
                    val arrow = ARROWS.find { it.key == event.key } ?: return@onPreviewKeyEvent false
                    if (event.type == KeyEventType.KeyDown) maker.change(step(arrow))
                    true
                }
                .clickable(interactionSource = null, indication = null, onClick = maker::endMove)
        )
        ARROWS.forEach { arrow ->
            MoveArrow(
                turn = arrow.turn,
                moves = steps.canChange(step(arrow)),
                modifier = Modifier.absoluteOffset(
                    x = (box.center.x + arrow.right * box.width / 2).dp - ARROW_SIZE / 2,
                    y = (box.center.y + arrow.down * box.height / 2).dp - ARROW_SIZE / 2
                )
            )
        }
    }
    MoveHint(
        title = stringResource(if (movesTitle) R.string.poster_maker_moving_title else R.string.poster_maker_moving_image),
        modifier = if (landscape) Modifier.offset(300.dp, 364.dp) else Modifier.offset(SMALL_CARD_START, PREVIEW_TOP)
    )
}

@Composable
private fun MoveArrow(turn: Float, moves: Boolean, modifier: Modifier) {
    Box(
        modifier = modifier
            .shadow(5.dp, CircleShape)
            .size(ARROW_SIZE)
            .background(if (moves) NuvioPrimitives.white else ARROW_OFF_FILL, CircleShape),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = Icons.Filled.KeyboardArrowUp,
            contentDescription = null,
            tint = if (moves) NuvioPrimitives.black else ARROW_OFF_ICON,
            modifier = Modifier.size(20.dp).rotate(turn)
        )
    }
}

@Composable
private fun MoveHint(title: String, modifier: Modifier) {
    val style = NuvioTheme.textStyles.caption
    Column(
        verticalArrangement = Arrangement.spacedBy(2.dp),
        modifier = modifier
            .width(148.dp)
            .background(NuvioPrimitives.black.copy(alpha = 0.85f), RoundedCornerShape(12.dp))
            .padding(horizontal = 12.dp, vertical = 9.dp)
    ) {
        Text(text = title, style = style.copy(fontWeight = FontWeight.SemiBold), color = NuvioPrimitives.white)
        Text(text = stringResource(R.string.poster_maker_moving_ok), style = style, color = NuvioTheme.marquee.onImage2)
        Text(text = stringResource(R.string.poster_maker_moving_back), style = style, color = NuvioTheme.marquee.onImage2)
    }
}

// --- The list ---

@Composable
private fun PanelHeader(state: PosterMakerState, name: String, below: Dp) {
    val landscape = state.target.type == ArtworkType.LANDSCAPE
    val isNew = state.target.saved == null
    PanelEyebrowText(
        text = stringResource(
            when {
                isNew && landscape -> R.string.poster_maker_new_landscape
                isNew -> R.string.poster_maker_new_poster
                landscape -> R.string.poster_maker_edit_landscape
                else -> R.string.poster_maker_edit_poster
            }
        ),
        modifier = Modifier.padding(start = TEXT_INSET, top = 2.dp, end = TEXT_INSET, bottom = 2.dp)
    )
    Text(
        text = name,
        style = NuvioTheme.textStyles.osdTitle.forContent(),
        color = NuvioPrimitives.white,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.padding(start = TEXT_INSET, end = TEXT_INSET, bottom = 10.dp)
    )
    PanelRule(below)
}

private enum class PartRow { IMAGE, ZOOM, MOVE_IMAGE, LOGO, SIZE, MOVE_TITLE, SHADE, SAVE, DELETE }

/** The row that had the focus last: a page, a move and a question all lead back to it. */
private class LastRow {
    var row = PartRow.IMAGE
}

private class Stepper(val canDecrease: Boolean, val canIncrease: Boolean) {
    val isOn: Boolean get() = canDecrease || canIncrease
}

/**
 * The maker's rows and buttons. A row that has nothing to act on is dimmed and skipped. [isOpen] false: shown behind a
 * move, out of the focus's reach. A row that goes off, or whose button reaches its limit, hands the focus on in the
 * same frame.
 */
@Composable
private fun ColumnScope.PartsList(
    maker: PosterMakerViewModel,
    state: PosterMakerState,
    steps: PosterSteps,
    title: PosterMakerTitle,
    lastRow: LastRow,
    isOpen: Boolean
) {
    val draft = state.draft
    val hasTitle = steps.drawnTitle != null && !state.isTitleBroken
    val zoom = Stepper(steps.zooms && steps.canChange(steps.zoom(-1)), steps.zooms && steps.canChange(steps.zoom(1)))
    val size = Stepper(hasTitle && steps.canChange(steps.size(-1)), hasTitle && steps.canChange(steps.size(1)))
    val shade = Stepper(hasTitle && steps.canChange(steps.shade(-1)), hasTitle && steps.canChange(steps.shade(1)))
    val steppers = mapOf(PartRow.ZOOM to zoom, PartRow.SIZE to size, PartRow.SHADE to shade)
    val on = PartRow.entries.filter { row ->
        when (row) {
            PartRow.IMAGE, PartRow.LOGO -> true
            PartRow.ZOOM -> zoom.isOn
            PartRow.MOVE_IMAGE -> steps.slides
            PartRow.SIZE -> size.isOn
            PartRow.MOVE_TITLE -> hasTitle
            PartRow.SHADE -> shade.isOn
            PartRow.SAVE -> state.canSave
            PartRow.DELETE -> state.target.saved != null
        }
    }
    val first = remember { PartRow.entries.associateWith { FocusRequester() } }
    val increase = remember { PartRow.entries.associateWith { FocusRequester() } }
    fun entry(row: PartRow): FocusRequester =
        if (steppers[row]?.canIncrease == true) increase.getValue(row) else first.getValue(row)

    val rows = on.filter { it < PartRow.SAVE }
    val button = on.firstOrNull { it >= PartRow.SAVE }
    fun above(row: PartRow): FocusRequester = when {
        row >= PartRow.SAVE -> entry(rows.last())
        row != rows.first() -> entry(rows.getOrElse(rows.indexOf(row) - 1) { PartRow.IMAGE })
        PartRow.SAVE in on -> entry(PartRow.SAVE)
        else -> FocusRequester.Cancel
    }
    fun below(row: PartRow): FocusRequester = when {
        row >= PartRow.SAVE -> entry(PartRow.IMAGE)
        row != rows.last() -> entry(rows.getOrElse(rows.indexOf(row) + 1) { PartRow.IMAGE })
        else -> entry(button ?: PartRow.IMAGE)
    }
    fun Modifier.part(row: PartRow): Modifier = this
        .alpha(if (row in on) 1f else OFF_ALPHA)
        .focusProperties {
            if (!isOpen || row !in on) canFocus = false
            up = above(row)
            down = below(row)
        }
        .onFocusChanged { if (it.hasFocus) lastRow.row = row }

    val hasFocus = remember { HasFocus() }
    // Read before this composition is applied: there Compose takes the focus off a control that goes off and may give it
    // to the first row, before the effect below. That is not where the viewer was.
    val heldRow = lastRow.row
    DisposableEffect(isOpen, on, zoom.canIncrease, zoom.canDecrease, size.canIncrease, size.canDecrease, shade.canIncrease, shade.canDecrease) {
        val strayed = lastRow.row != heldRow
        // Behind a move a row that is off for a moment is still the one to come back to.
        lastRow.row = if (isOpen && heldRow !in on) PartRow.IMAGE else heldRow
        if (isOpen && (strayed || !hasFocus.value)) entry(lastRow.row).requestFocus()
        onDispose {}
    }
    if (isOpen && state.question == null) {
        // A question's window is gone only after it.
        LaunchedEffect(Unit) {
            withFrameNanos {}
            if (!hasFocus.value) entry(lastRow.row.takeIf { it in on } ?: PartRow.IMAGE).requestFocusAfterFrames()
        }
    }

    @Composable
    fun StepperRow(row: PartRow, label: String, value: String, step: (Int) -> MadePoster.() -> MadePoster) {
        // A row that is off is dimmed as a whole, with its buttons as they usually are.
        val stepper = if (row in on) steppers.getValue(row) else Stepper(canDecrease = row != PartRow.ZOOM, canIncrease = true)
        PanelStepperRow(
            label = label,
            value = value,
            canDecrease = stepper.canDecrease,
            canIncrease = stepper.canIncrease,
            minusFocusRequester = first.getValue(row),
            plusFocusRequester = increase.getValue(row),
            onDecrease = { maker.change(step(-1)) },
            onIncrease = { maker.change(step(1)) },
            modifier = Modifier.part(row),
            minusStart = FocusRequester.Cancel,
            plusStart = if (stepper.canDecrease) first.getValue(row) else FocusRequester.Cancel,
            onDecreaseHold = { maker.change(step(-1)) },
            onIncreaseHold = { maker.change(step(1)) },
            valueMaxWidth = 120.dp,
            labelColor = NuvioPrimitives.white,
            labelStyle = MaterialTheme.typography.bodyMedium,
            padding = PaddingValues(horizontal = TEXT_INSET, vertical = 4.dp)
        )
    }

    @Composable
    fun PageRow(row: PartRow, label: String, page: PosterMakerPage, end: @Composable (focused: Boolean) -> Unit) = PlayerPanelRow(
        title = label,
        selected = false,
        onClick = { maker.showPage(page) },
        modifier = Modifier.height(ROW_HEIGHT).part(row),
        focusRequester = first.getValue(row),
        trailing = end
    )

    Column(modifier = Modifier.weight(1f).onFocusChanged { hasFocus.value = it.hasFocus }) {
        SectionLabel(stringResource(R.string.profile_editor_tab_background))
        PageRow(PartRow.IMAGE, stringResource(R.string.poster_maker_image), PosterMakerPage.IMAGE) { focused ->
            val image = draft?.image ?: state.chosenImage
            RowEnd(
                text = image?.let { if (state.isImageBroken) stringResource(R.string.poster_maker_pick_another) else imageLabel(it) },
                focused = focused,
                isLoading = image == null
            ) { if (image != null && !state.isImageBroken) ImageThumb(image, state) }
        }
        StepperRow(PartRow.ZOOM, stringResource(R.string.poster_maker_zoom), percent(draft?.zoom ?: MadePoster.ZOOM.first), steps::zoom)
        PageRow(PartRow.MOVE_IMAGE, stringResource(R.string.poster_maker_move_image), PosterMakerPage.MOVING_IMAGE) { MoveIcon(it) }
        SectionLabel(stringResource(R.string.collections_editor_sort_title))
        PageRow(PartRow.LOGO, stringResource(R.string.playback_osd_title_logo), PosterMakerPage.LOGO) { focused ->
            val shownTitle = draft?.title ?: state.chosenTitle
            RowEnd(
                text = shownTitle?.let { if (state.isTitleBroken) stringResource(R.string.poster_maker_pick_another) else titleLabel(it) },
                focused = focused,
                isLoading = shownTitle == null
            ) { if (shownTitle is PosterTitle.Logo && !state.isTitleBroken) LogoThumb(shownTitle) }
        }
        StepperRow(PartRow.SIZE, stringResource(R.string.sub_size), percent(draft?.titleSize ?: openingTitleSize(state.target.type)), steps::size)
        PageRow(PartRow.MOVE_TITLE, stringResource(R.string.poster_maker_move_title), PosterMakerPage.MOVING_TITLE) { MoveIcon(it) }
        StepperRow(PartRow.SHADE, stringResource(R.string.poster_maker_shade), shadeLabel(draft?.shade ?: PosterShade.MEDIUM), steps::shade)
        Spacer(Modifier.weight(1f))
        note(state)?.let { PanelNote(it) }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.padding(bottom = PANEL_PADDING)) {
            MarqueeGlassTextButton(
                label = stringResource(R.string.action_save),
                onClick = { maker.save(title.keys, title.hasUnseen) },
                height = BUTTON_HEIGHT,
                horizontalPadding = BUTTON_PADDING,
                modifier = Modifier.part(PartRow.SAVE).focusRequester(first.getValue(PartRow.SAVE))
            )
            if (state.target.saved != null) {
                MarqueeGlassTextButton(
                    label = stringResource(R.string.action_delete),
                    onClick = { maker.ask(PosterMakerQuestion.DELETE) },
                    height = BUTTON_HEIGHT,
                    horizontalPadding = BUTTON_PADDING,
                    restingLabelColor = NuvioPrimitives.errorOnImage,
                    modifier = Modifier.part(PartRow.DELETE).focusRequester(first.getValue(PartRow.DELETE))
                )
            }
        }
    }
}

/** Not state: only effects and key handlers read it. */
private class HasFocus {
    var value = false
}

@Composable
private fun SectionLabel(text: String) {
    Text(
        text = text,
        style = NuvioTheme.textStyles.caption.copy(fontWeight = FontWeight.SemiBold),
        color = NuvioTheme.marquee.onImage2,
        maxLines = 1,
        modifier = Modifier.padding(start = TEXT_INSET, top = 10.dp, end = TEXT_INSET, bottom = 2.dp)
    )
}

/** A row's value: a small picture, its name and the chevron; a spinner while there is none yet. */
@Composable
private fun RowEnd(text: String?, focused: Boolean, isLoading: Boolean, thumb: @Composable () -> Unit) {
    val color = rowEndColor(focused)
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (isLoading) {
            if (focused) {
                MarqueeSpinner(
                    size = 12.dp,
                    trackColor = NuvioPrimitives.black.copy(alpha = 0.18f),
                    arcColor = NuvioPrimitives.black.copy(alpha = 0.7f)
                )
            } else {
                MarqueeSpinner(size = 12.dp)
            }
            return@Row
        }
        thumb()
        if (text != null) {
            Text(
                text = text,
                style = NuvioTheme.textStyles.panelBody,
                color = color,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.widthIn(max = 150.dp)
            )
        }
        Icon(
            imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
            contentDescription = null,
            tint = color,
            modifier = Modifier.size(ROW_ICON)
        )
    }
}

@Composable
private fun MoveIcon(focused: Boolean) {
    Icon(imageVector = Icons.Filled.OpenWith, contentDescription = null, tint = rowEndColor(focused), modifier = Modifier.size(ROW_ICON))
}

@Composable
private fun rowEndColor(focused: Boolean): Color =
    if (focused) NuvioPrimitives.black.copy(alpha = 0.7f) else NuvioTheme.marquee.onImage2

@Composable
private fun ImageThumb(image: PosterImage, state: PosterMakerState) {
    val isPoster = image is PosterImage.OwnPoster || (image as? PosterImage.Picture)?.from == ArtworkType.POSTER
    val isUprightPhoto = image is PosterImage.Photo && state.photos.orEmpty().any { it.id == image.id && it.kind == MyPhotoKind.Poster }
    val width = if (isUprightPhoto) 22.dp else if (isPoster) 15.dp else THUMB_WIDTH
    val height = if (isUprightPhoto) 30.dp else THUMB_HEIGHT
    Box(Modifier.size(width, height).clip(RoundedCornerShape(4.dp)).background(NuvioTheme.marquee.artwork.tileFill)) {
        if (image is PosterImage.Colour) {
            ColourPicture(image)
        } else {
            image.address(state.target.ownPoster, ArtworkSize.TILE)?.let { TilePicture(it, ArtworkType.BACKDROP, width, height) }
        }
    }
}

@Composable
private fun LogoThumb(title: PosterTitle.Logo) {
    Box(Modifier.size(THUMB_WIDTH, THUMB_HEIGHT).clip(RoundedCornerShape(4.dp)).background(NuvioTheme.marquee.artwork.logoFill)) {
        title.address(ArtworkSize.TILE)?.let { TilePicture(it, ArtworkType.LOGO, THUMB_WIDTH, THUMB_HEIGHT) }
    }
}

@Composable
private fun imageLabel(image: PosterImage): String = when (image) {
    is PosterImage.Colour -> stringResource(POSTER_COLOUR_NAMES[image.index])
    is PosterImage.OwnPoster -> stringResource(R.string.collections_editor_shape_poster)
    is PosterImage.Photo -> stringResource(R.string.my_photo_panel_title)
    is PosterImage.Picture ->
        stringResource(if (image.from == ArtworkType.POSTER) R.string.collections_editor_shape_poster else R.string.collections_editor_backdrop)
}

/** A logo by its language, or its source when that says none. */
@Composable
private fun titleLabel(title: PosterTitle): String = when (title) {
    PosterTitle.Text -> stringResource(R.string.poster_maker_plain_text)
    PosterTitle.None -> stringResource(R.string.poster_maker_no_title)
    is PosterTitle.Logo ->
        (title.pick as? ArtworkPick.Tmdb)?.language?.let { displayLanguage(it, LocalConfiguration.current.locales[0]) }
            ?: sourceName(title.pick.source, null)
}

@Composable
private fun shadeLabel(shade: PosterShade): String = stringResource(
    when (shade) {
        PosterShade.OFF -> R.string.subtitle_style_off
        PosterShade.LIGHT -> R.string.poster_maker_shade_light
        PosterShade.MEDIUM -> R.string.poster_maker_shade_medium
        PosterShade.STRONG -> R.string.poster_maker_shade_strong
    }
)

@Composable
private fun percent(value: Int): String = stringResource(R.string.playback_value_percent, value.toString())

/** Why Save waits, or what went wrong. */
@Composable
private fun note(state: PosterMakerState): String? = when {
    state.notice == PosterMakerNotice.FULL -> stringResource(R.string.artwork_save_full)
    state.notice == PosterMakerNotice.DELETE_FAILED -> stringResource(R.string.poster_maker_delete_failed)
    state.notice == PosterMakerNotice.SAVE_FAILED ->
        stringResource(if (state.target.type == ArtworkType.LANDSCAPE) R.string.artwork_save_failed else R.string.poster_maker_save_failed)
    state.isImageBroken -> stringResource(
        if ((state.draft?.image ?: state.chosenImage)?.let(state::isGone) == true) R.string.poster_maker_photo_gone else R.string.poster_maker_image_broken
    )
    state.isTitleBroken -> stringResource(R.string.poster_maker_logo_broken)
    else -> null
}

@Composable
private fun PanelNote(text: String) {
    val color = NuvioPrimitives.warningOnTint
    Row(
        horizontalArrangement = Arrangement.spacedBy(7.dp),
        modifier = Modifier.padding(start = TEXT_INSET, end = TEXT_INSET, bottom = 8.dp)
    ) {
        Icon(imageVector = Icons.Filled.Warning, contentDescription = null, tint = color, modifier = Modifier.size(15.dp))
        Text(text = text, style = NuvioTheme.textStyles.caption, color = color)
    }
}

// --- The questions ---

@Composable
private fun Question(question: PosterMakerQuestion, maker: PosterMakerViewModel, state: PosterMakerState, title: PosterMakerTitle) {
    val landscape = state.target.type == ArtworkType.LANDSCAPE
    when (question) {
        PosterMakerQuestion.DISCARD -> MarqueeConfirmPanel(
            eyebrow = stringResource(R.string.collections_discard_eyebrow),
            body = stringResource(if (landscape) R.string.poster_maker_discard_landscape_body else R.string.poster_maker_discard_poster_body),
            confirmLabel = stringResource(R.string.collections_discard_confirm),
            cancelLabel = stringResource(R.string.collections_discard_keep),
            onConfirm = maker::discard,
            onDismiss = maker::dropQuestion,
            destructive = true
        )
        PosterMakerQuestion.DELETE -> MarqueeConfirmPanel(
            eyebrow = stringResource(if (landscape) R.string.poster_maker_delete_landscape else R.string.poster_maker_delete_poster),
            body = listOfNotNull(
                if (title.deleteShowsAutomatic) stringResource(R.string.poster_maker_delete_body_automatic, state.target.name)
                else stringResource(R.string.poster_maker_delete_body),
                if (state.target.saved?.image.let { it is PosterImage.Photo && !state.isGone(it) }) stringResource(R.string.poster_maker_delete_body_photo)
                else null
            ).joinToString(" "),
            confirmLabel = stringResource(R.string.action_delete),
            cancelLabel = stringResource(R.string.action_cancel),
            onConfirm = { maker.delete(title.keys) },
            onDismiss = maker::dropQuestion,
            destructive = true
        )
        PosterMakerQuestion.REPLACE -> MarqueeConfirmPanel(
            eyebrow = stringResource(if (landscape) R.string.poster_maker_replace_landscape else R.string.poster_maker_replace_poster),
            body = stringResource(R.string.poster_maker_replace_body, state.target.name),
            confirmLabel = stringResource(R.string.poster_maker_replace_confirm),
            cancelLabel = stringResource(R.string.action_cancel),
            onConfirm = { maker.save(title.keys, replacesUnseen = false) },
            onDismiss = maker::dropQuestion
        )
        PosterMakerQuestion.REMOVE_PHOTO -> state.removal?.let { removal ->
            MarqueeConfirmPanel(
                eyebrow = stringResource(R.string.poster_maker_photo_remove),
                body = removalBody(removal, landscape),
                confirmLabel = stringResource(R.string.sub_font_remove),
                cancelLabel = stringResource(R.string.action_cancel),
                onConfirm = maker::removePhoto,
                onDismiss = maker::dropQuestion,
                destructive = true,
                openedByHold = true
            )
        }
    }
}

// Sizes of the approved mockup (960 x 540 dp).
private const val VEIL_ALPHA = 0.84f
private const val OFF_ALPHA = 0.35f
private val PREVIEW_START = 48.dp
private val PREVIEW_TOP = 48.dp
private val SMALL_CARD_START = 372.dp
private val CARD_SHADOW = 16.dp
private val CARD_EDGE_WIDTH = 1.dp
private val CARD_EDGE = NuvioPrimitives.white.copy(alpha = 0.10f)
private val ARROW_SIZE = 30.dp
private val ARROW_OFF_FILL = Color(0xFF2B2B2B)
private val ARROW_OFF_ICON = Color(0xFF7A7A7A)
private val PANEL_INSET = 28.dp
private val PANEL_WIDTH = 400.dp
internal val PANEL_PADDING = 16.dp
/** As [PlayerPanelRow]'s own. */
internal val TEXT_INSET = 12.dp
private val ROW_HEIGHT = 36.dp
private val ROW_ICON = 16.dp
private val THUMB_WIDTH = 36.dp
private val THUMB_HEIGHT = 22.dp
private val BUTTON_HEIGHT = 40.dp
private val BUTTON_PADDING = 18.dp
