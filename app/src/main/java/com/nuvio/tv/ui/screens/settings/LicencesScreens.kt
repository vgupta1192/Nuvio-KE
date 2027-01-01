package com.nuvio.tv.ui.screens.settings

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Text
import com.nuvio.tv.R
import com.nuvio.tv.ui.components.marquee.MarqueeFormRow
import com.nuvio.tv.ui.components.marquee.MarqueeFormRowIcon
import com.nuvio.tv.ui.components.marquee.MarqueeGlassTextButton
import com.nuvio.tv.ui.theme.NuvioPrimitives
import com.nuvio.tv.ui.theme.NuvioTheme
import com.nuvio.tv.ui.util.requestFocusAfterFrames

/** A licence page's notice column at reading width (as a changelog page without a video). */
private val LICENCE_PAGE_MAX = 860.dp

/** "4.001 · SIL Open Font License 1.1": what the row and the page show under the name. */
internal fun LicenceEntry.line(): String = listOf(version, licence).filter { it.isNotEmpty() }.joinToString(" \u00b7 ")

/** Spec 163 U1b L1 (sandbox `spec-163-licences`): About › Licences › Open-source licences. */
@Composable
internal fun AboutLicencesRow(onOpen: () -> Unit, modifier: Modifier = Modifier) {
    MarqueeFormRow(
        label = stringResource(R.string.licences_row_title),
        helper = stringResource(R.string.licences_row_subtitle),
        onClick = onOpen,
        minHeight = NuvioTheme.marquee.settings.rowMinHeight,
        modifier = modifier
    ) { _ ->
        MarqueeFormRowIcon(Icons.AutoMirrored.Filled.KeyboardArrowRight)
    }
}

/**
 * L2 in About's pane: the header, then one row per component grouped as THIRD_PARTY_NOTICES.md groups them, in its
 * order (name; version and licence). [focusOn] (the entry whose page was open) takes focus, else the first row;
 * [initialFocusRequester] rides on it. A failed read shows a line and Try again. Back, while focus is in the list,
 * calls [onBack].
 */
@Composable
internal fun LicencesList(
    state: LicencesState,
    focusOn: LicenceEntry?,
    initialFocusRequester: FocusRequester?,
    onRetry: () -> Unit,
    onOpen: (LicenceEntry) -> Unit,
    onBack: () -> Unit,
) {
    val tokens = NuvioTheme.marquee.settings
    val first = remember { FocusRequester() }
    val holder = remember { FocusRequester() }
    var hasFocus by remember { mutableStateOf(false) }
    // Only from inside the list: with focus on the rail or the top bar, Back is theirs (as ChangelogList).
    BackHandler(enabled = hasFocus, onBack = onBack)
    Column(
        modifier = Modifier.fillMaxSize().onFocusChanged { hasFocus = it.hasFocus }.verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(tokens.rowGap)
    ) {
        SettingsPaneHeader(
            title = stringResource(R.string.licences_section),
            subtitle = stringResource(R.string.licences_list_subtitle)
        )
        when (state) {
            LicencesState.Loading -> {
                // Holds focus in the pane while the file is read (a few ms), so Back still works.
                Spacer(
                    modifier = Modifier.size(1.dp).focusRequester(holder).optionalFocusRequester(initialFocusRequester).focusable()
                )
                LaunchedEffect(Unit) { holder.requestFocusAfterFrames() }
            }
            LicencesState.Failed -> {
                LaunchedEffect(Unit) { first.requestFocusAfterFrames() }
                SettingsPanelErrorLine(stringResource(R.string.licences_failed))
                MarqueeGlassTextButton(
                    label = stringResource(R.string.update_try_again),
                    onClick = onRetry,
                    modifier = Modifier.focusRequester(first).optionalFocusRequester(initialFocusRequester)
                )
            }
            is LicencesState.Loaded -> {
                val target = state.groups.flatMap { it.entries }.let { all -> focusOn?.takeIf { it in all } ?: all.first() }
                LaunchedEffect(state) { first.requestFocusAfterFrames() }
                state.groups.forEach { group ->
                    SettingsSectionLabel(text = group.title)
                    group.entries.forEach { entry ->
                        MarqueeFormRow(
                            label = entry.name,
                            helper = entry.line().takeIf { it.isNotEmpty() },
                            onClick = { onOpen(entry) },
                            minHeight = tokens.rowMinHeight,
                            modifier = if (entry == target) {
                                Modifier.focusRequester(first).optionalFocusRequester(initialFocusRequester)
                            } else {
                                Modifier
                            }
                        ) { _ ->
                            MarqueeFormRowIcon(Icons.AutoMirrored.Filled.KeyboardArrowRight)
                        }
                    }
                }
            }
        }
    }
}

/**
 * L3: one entry over the whole Settings screen (the changelog page's frame and reading box): the breadcrumb, its
 * name, its version and licence, then NOTICE: the entry as written, the licence files it names, and each file's
 * text one after another. Up / Down scroll; Back calls [onBack]. [anchor] (the top bar's Down target) is on the box.
 */
@Composable
internal fun LicencePageScreen(page: LicencePage, onBack: () -> Unit, anchor: FocusRequester) {
    val marquee = NuvioTheme.marquee
    val tokens = marquee.settings
    val focus = remember { FocusRequester() }
    BackHandler(onBack = onBack)
    LaunchedEffect(page.entry) { focus.requestFocusAfterFrames() }
    val textsTitle = stringResource(R.string.licences_texts)
    val body = remember(page) { licenceBody(page, textsTitle) }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(
                start = NuvioTheme.layout.tvSafeHorizontal,
                end = NuvioTheme.layout.tvSafeHorizontal,
                top = marquee.topBar.contentTop + tokens.topInset
            ),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(
                text = stringResource(R.string.licences_breadcrumb).uppercase(),
                style = NuvioTheme.textStyles.eyebrow,
                color = marquee.onImage3
            )
            SettingsPaneHeader(title = page.entry.name, subtitle = page.entry.line().takeIf { it.isNotEmpty() })
        }
        Column(
            modifier = Modifier.weight(1f).widthIn(max = LICENCE_PAGE_MAX),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            SettingsSectionLabel(text = stringResource(R.string.licences_notice))
            ReadingNotes(
                text = body,
                modifier = Modifier.weight(1f).focusRequester(focus).focusRequester(anchor)
            )
            Text(
                text = stringResource(R.string.licences_hint),
                style = NuvioTheme.textStyles.caption,
                color = marquee.onImage3,
                modifier = Modifier.padding(start = 2.dp, top = 4.dp, bottom = 18.dp)
            )
        }
    }
}

/** The notice (its name in bold), the list of licence files, then each file under its name in bold. */
internal fun licenceBody(page: LicencePage, textsTitle: String): AnnotatedString = buildAnnotatedString {
    val bold = SpanStyle(fontWeight = FontWeight.SemiBold, color = NuvioPrimitives.white)
    val notice = page.entry.notice
    val name = page.entry.name.substringBefore(" and ")
    if (notice.startsWith(name)) {
        withStyle(bold) { append(name) }
        append(notice.removePrefix(name))
    } else {
        append(notice)
    }
    if (page.entry.files.isEmpty()) return@buildAnnotatedString
    append("\n\n")
    withStyle(bold) { append(textsTitle) }
    append("\n")
    append(page.entry.files.joinToString(" \u00b7 "))
    page.texts?.forEach { (file, text) ->
        append("\n\n")
        withStyle(bold) { append(file) }
        append("\n\n")
        append(text.trimEnd())
    }
}
