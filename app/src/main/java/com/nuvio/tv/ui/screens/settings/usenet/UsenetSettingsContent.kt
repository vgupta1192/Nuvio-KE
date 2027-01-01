package com.nuvio.tv.ui.screens.settings.usenet

import android.text.format.DateFormat
import android.text.format.DateUtils
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.Text
import com.nuvio.tv.R
import com.nuvio.tv.core.builtinsources.usenet.ServerTestResult
import com.nuvio.tv.core.server.UsenetSetupProblem
import com.nuvio.tv.ui.components.CompactPanel
import com.nuvio.tv.ui.components.PanelEyebrow
import com.nuvio.tv.ui.components.PanelEyebrowText
import com.nuvio.tv.ui.components.PlayerPanelRow
import com.nuvio.tv.ui.components.marquee.MarqueeGlassTextButton
import com.nuvio.tv.ui.components.marquee.MarqueePanelActions
import com.nuvio.tv.ui.components.marquee.MarqueePrimaryButton
import com.nuvio.tv.ui.components.marquee.MarqueeSidePanelDialog
import com.nuvio.tv.ui.components.marquee.MarqueeSwitch
import com.nuvio.tv.ui.components.marquee.MarqueeToastHost
import com.nuvio.tv.ui.components.marquee.MarqueeValueRow
import com.nuvio.tv.ui.components.marquee.MarqueeVeilDialog
import com.nuvio.tv.ui.components.marquee.rememberMarqueeToastState
import com.nuvio.tv.ui.components.marquee.formRowSurface
import com.nuvio.tv.ui.screens.settings.SettingsNote
import com.nuvio.tv.ui.screens.settings.SettingsPane
import com.nuvio.tv.ui.screens.settings.SettingsPanelCaption
import com.nuvio.tv.ui.screens.settings.SettingsPhoneQrBlock
import com.nuvio.tv.ui.screens.settings.SettingsSectionLabel
import com.nuvio.tv.ui.screens.settings.SettingsValueRow
import com.nuvio.tv.ui.screens.settings.optionalFocusRequester
import com.nuvio.tv.ui.theme.NuvioPrimitives
import com.nuvio.tv.ui.theme.NuvioTheme
import com.nuvio.tv.ui.util.requestFocusAfterFrames
import java.util.Date

/**
 * Spec 163 U4: Settings > Usenet (approved sandbox `spec-163-built-in-sources` v5 + v6): u1 off (one switch), u2 on (the
 * switch, News servers and indexers), u3 the first turn-on's dialog, u4 the servers-and-indexers panel with the phone
 * QR, and in it a server's (u8) or indexer's (u9) page with Remove asked first (u10) and the phone-save toast (u12); an
 * unreadable set-up's way out (u13) and Sign in again (u14). The panel closes with the pane (leaving Settings, ON_STOP),
 * and its phone page with it.
 */
@Composable
internal fun UsenetSettingsContent(
    viewModel: UsenetSettingsViewModel = hiltViewModel(),
    initialFocusRequester: FocusRequester? = null,
) {
    val state = viewModel.state.collectAsStateWithLifecycle().value
    val askTurnOn = viewModel.askTurnOn.collectAsStateWithLifecycle().value
    val panelOpen = viewModel.panelOpen.collectAsStateWithLifecycle().value
    val phoneUrl = viewModel.phoneUrl.collectAsStateWithLifecycle().value
    val page = viewModel.page.collectAsStateWithLifecycle().value
    val serverChecks = viewModel.serverChecks.collectAsStateWithLifecycle().value
    val indexerChecks = viewModel.indexerChecks.collectAsStateWithLifecycle().value
    val fix = viewModel.fix.collectAsStateWithLifecycle().value
    val notice = viewModel.notice.collectAsStateWithLifecycle().value

    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { viewModel.closePanel() }
    // Back from the background (or another app's change): read the flag and set-up again.
    LifecycleEventEffect(Lifecycle.Event.ON_START) { viewModel.refresh() }
    DisposableEffect(viewModel) { onDispose { viewModel.closePanel() } }

    SettingsPane(
        title = stringResource(R.string.settings_usenet),
        subtitle = stringResource(R.string.usenet_pane_subtitle),
    ) {
        if (state == null) return@SettingsPane
        item(key = "usenet_section") { SettingsSectionLabel(text = stringResource(R.string.usenet_section)) }
        item(key = "usenet_switch") {
            UsenetSwitchRow(
                checked = state.enabled,
                subtitle = stringResource(
                    if (state.enabled && viewModel.lowMemory) R.string.usenet_switch_low_memory else R.string.usenet_switch_subtitle
                ),
                onCheckedChange = viewModel::setEnabled,
                modifier = Modifier.optionalFocusRequester(initialFocusRequester),
            )
        }
        val setup = state.setup
        if (state.enabled && setup != null) {
            item(key = "usenet_servers") {
                when (setup) {
                    is UsenetSetupView.Ready -> SettingsValueRow(
                        title = stringResource(R.string.usenet_servers_title),
                        subtitle = setupSummary(setup),
                        value = if (setup.servers.isEmpty() && setup.indexers.isEmpty()) null
                        else stringResource(R.string.usenet_servers_count, setup.servers.size, setup.indexers.size),
                        onClick = viewModel::openPanel,
                    )
                    // u13/u14: the amber line, and OK opens the way out.
                    is UsenetSetupView.Unreadable -> {
                        val line = stringResource(
                            if (setup.keyMissing) R.string.usenet_servers_signed_out else R.string.usenet_servers_unreadable
                        )
                        MarqueeValueRow(
                            label = stringResource(R.string.usenet_servers_title),
                            value = null,
                            onClick = viewModel::openFix,
                            minHeight = NuvioTheme.marquee.settings.rowMinHeight,
                            helperContent = {
                                Text(text = line, style = NuvioTheme.textStyles.panelHelper, color = NuvioPrimitives.warning)
                            },
                        )
                    }
                }
            }
        }
        item(key = "usenet_note") { SettingsNote(text = stringResource(R.string.usenet_pane_note)) }
    }

    if (askTurnOn) {
        UsenetTurnOnPanel(
            lowMemory = viewModel.lowMemory,
            onTurnOn = viewModel::confirmTurnOn,
            onCancel = viewModel::cancelTurnOn,
        )
    }
    val setup = state?.setup
    if (panelOpen && setup is UsenetSetupView.Ready) {
        UsenetDialog(focusKey = page, onBack = viewModel::back, notice = notice, onNoticeShown = viewModel::noticeShown) { focus ->
            when (page) {
                is UsenetPanelPage.List -> UsenetListPage(
                    setup = setup,
                    focusRef = page.focusRef,
                    phoneUrl = phoneUrl,
                    focus = focus,
                    onServer = viewModel::openServer,
                    onIndexer = viewModel::openIndexer,
                    onDone = viewModel::closePanel,
                )
                is UsenetPanelPage.Server -> setup.servers.firstOrNull { it.ref == page.ref }?.let { server ->
                    UsenetServerPage(
                        server = server,
                        check = serverChecks[server.ref],
                        focus = focus,
                        onTest = { viewModel.testServer(server.ref) },
                        onRole = { viewModel.setBackup(server.ref, !server.backup) },
                        onRemove = viewModel::askRemove,
                    )
                }
                is UsenetPanelPage.Indexer -> setup.indexers.firstOrNull { it.ref == page.ref }?.let { indexer ->
                    UsenetIndexerPage(
                        indexer = indexer,
                        check = indexerChecks[indexer.ref],
                        focus = focus,
                        onCheck = { viewModel.checkIndexer(indexer.ref) },
                        onRemove = viewModel::askRemove,
                    )
                }
                is UsenetPanelPage.Remove -> {
                    val name = if (page.server) setup.servers.firstOrNull { it.ref == page.ref }?.name
                    else setup.indexers.firstOrNull { it.ref == page.ref }?.name
                    UsenetConfirmPage(
                        eyebrow = stringResource(R.string.usenet_remove),
                        title = stringResource(R.string.usenet_remove_title, name.orEmpty()),
                        body = stringResource(
                            if (page.server) R.string.usenet_remove_server_body else R.string.usenet_remove_indexer_body,
                            name.orEmpty(),
                        ),
                        confirm = stringResource(R.string.usenet_remove),
                        focus = focus,
                        onCancel = viewModel::back,
                        onConfirm = viewModel::confirmRemove,
                    )
                }
            }
        }
    }
    if (fix != null && setup is UsenetSetupView.Unreadable) {
        UsenetDialog(focusKey = fix, onBack = viewModel::fixBack, notice = notice, onNoticeShown = viewModel::noticeShown) { focus ->
            when (fix) {
                UsenetFixPanel.UNREADABLE -> UsenetUnreadablePage(
                    focus = focus,
                    onTryAgain = viewModel::tryAgain,
                    onRemove = viewModel::askForget,
                )
                UsenetFixPanel.CONFIRM_REMOVE -> UsenetConfirmPage(
                    eyebrow = stringResource(R.string.usenet_remove),
                    title = stringResource(R.string.usenet_forget_title),
                    body = stringResource(R.string.usenet_forget_body),
                    confirm = stringResource(R.string.usenet_remove),
                    focus = focus,
                    onCancel = viewModel::fixBack,
                    onConfirm = viewModel::confirmForget,
                )
                UsenetFixPanel.SIGN_IN_AGAIN -> UsenetConfirmPage(
                    eyebrow = stringResource(R.string.usenet_sign_in_again),
                    title = stringResource(R.string.usenet_sign_in_again_title),
                    body = stringResource(R.string.usenet_sign_in_again_body),
                    note = stringResource(R.string.usenet_sign_in_again_note),
                    confirm = stringResource(R.string.usenet_sign_in_again),
                    focus = focus,
                    onCancel = viewModel::fixBack,
                    onConfirm = viewModel::confirmSignInAgain,
                )
            }
        }
    }
}

/** u2's subtitle: "Newshosting, Eweka (backup) · NZBGeek, NZBFinder"; none saved yet, what to add. */
@Composable
private fun setupSummary(setup: UsenetSetupView.Ready): String {
    if (setup.servers.isEmpty() && setup.indexers.isEmpty()) return stringResource(R.string.usenet_servers_none)
    val backup = stringResource(R.string.usenet_backup_suffix)
    val servers = setup.servers.joinToString(", ") { if (it.backup) "${it.name} $backup" else it.name }
    val indexers = setup.indexers.joinToString(", ") { it.name }
    return listOf(servers, indexers).filter { it.isNotEmpty() }.joinToString(" · ")
}

/** The NZB mark (`.s163g.g-un`), the switch's label and the switch; OK flips it. */
@Composable
private fun UsenetSwitchRow(
    checked: Boolean,
    subtitle: String,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val marquee = NuvioTheme.marquee
    val tokens = marquee.formRow
    var lit by remember { mutableStateOf(false) }
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = marquee.settings.rowMinHeight)
            .onFocusChanged { lit = it.hasFocus }
            .formRowSurface(lit)
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {
                onCheckedChange(!checked)
            }
            .padding(horizontal = tokens.paddingHorizontal, vertical = tokens.paddingVertical),
        horizontalArrangement = Arrangement.spacedBy(tokens.innerGap),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        UsenetMark(size = 26.dp, fontSize = 9.sp)
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = stringResource(R.string.usenet_switch_title),
                style = NuvioTheme.textStyles.button,
                color = NuvioPrimitives.white,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = subtitle,
                style = NuvioTheme.textStyles.panelHelper,
                color = marquee.onImage3,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        MarqueeSwitch(checked = checked)
    }
}

/** `.s163g.g-un`: the NZB mark (the switch row's 26 dp, a page head's 40 dp). */
@Composable
private fun UsenetMark(size: Dp, fontSize: TextUnit) {
    Box(
        modifier = Modifier.size(size).background(NuvioPrimitives.torrent, RoundedCornerShape(size * 0.27f)),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = stringResource(R.string.usenet_mark),
            style = NuvioTheme.textStyles.button.copy(fontSize = fontSize, lineHeight = fontSize),
            color = NuvioPrimitives.white,
        )
    }
}

/** u3: asked on a profile's first turn-on. Cancel is focused; the memory line only on a low-memory TV. */
@Composable
private fun UsenetTurnOnPanel(lowMemory: Boolean, onTurnOn: () -> Unit, onCancel: () -> Unit) {
    val marquee = NuvioTheme.marquee
    val cancelFocus = remember { FocusRequester() }
    MarqueeSidePanelDialog(
        onDismissRequest = onCancel,
        width = marquee.collections.sidePanelWidth,
        insetVertical = marquee.collections.sidePanelInset,
        initialFocus = cancelFocus,
        fillHeight = false,
        alignment = Alignment.TopEnd,
    ) {
        PanelEyebrow(text = stringResource(R.string.usenet_section))
        Text(
            text = stringResource(R.string.usenet_turn_on_title),
            style = NuvioTheme.textStyles.panelHeadName,
            color = NuvioPrimitives.white,
            modifier = Modifier.padding(horizontal = marquee.settings.panelTextInset),
        )
        UsenetPanelBody(stringResource(R.string.usenet_turn_on_body))
        if (lowMemory) UsenetPanelBody(stringResource(R.string.usenet_turn_on_low_memory))
        SettingsPanelCaption(stringResource(R.string.usenet_turn_on_needs))
        MarqueePanelActions {
            MarqueePrimaryButton(
                label = stringResource(R.string.action_cancel),
                icon = null,
                onClick = onCancel,
                focusRequester = cancelFocus,
                compact = true,
            )
            MarqueeGlassTextButton(
                label = stringResource(R.string.usenet_turn_on),
                onClick = onTurnOn,
                height = marquee.primaryButton.compactHeight,
                horizontalPadding = marquee.collections.headerButtonPaddingHorizontal,
                textStyle = NuvioTheme.textStyles.panelButtonSmall,
            )
        }
    }
}

@Composable
private fun UsenetPanelBody(text: String) {
    Text(
        text = text,
        style = NuvioTheme.textStyles.panelBody,
        color = NuvioTheme.marquee.onImage2,
        modifier = Modifier.padding(horizontal = NuvioTheme.marquee.settings.panelTextInset),
    )
}

/**
 * The panel's dialog ([MarqueeSidePanelDialog]'s shape, at the top) with its own toast (u12): the app's toast sits under
 * a dialog window. [focusKey] changes with the page, so the page's [content] gets a fresh focus requester and takes focus.
 */
@Composable
private fun UsenetDialog(
    focusKey: Any,
    onBack: () -> Unit,
    notice: UsenetNotice?,
    onNoticeShown: (Int) -> Unit,
    content: @Composable ColumnScope.(focus: FocusRequester) -> Unit,
) {
    val tokens = NuvioTheme.marquee.collections
    val focus = remember(focusKey) { FocusRequester() }
    val toast = rememberMarqueeToastState()
    val text = notice?.let { noticeText(it) }
    LaunchedEffect(notice?.seq) {
        if (notice != null && text != null) {
            toast.show(text)
            onNoticeShown(notice.seq)
        }
    }
    MarqueeVeilDialog(onDismissRequest = onBack, veil = tokens.panelVeil, initialFocus = focus) {
        CompactPanel(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(end = tokens.sidePanelInset, top = tokens.sidePanelInset, bottom = tokens.sidePanelInset)
                .width(tokens.sidePanelWidth),
        ) {
            content(focus)
        }
        MarqueeToastHost(state = toast, modifier = Modifier.align(Alignment.BottomCenter))
    }
}

@Composable
private fun noticeText(notice: UsenetNotice): String = when (notice) {
    is UsenetNotice.PhoneSaved -> stringResource(
        if (notice.saved.updated) R.string.usenet_phone_updated else R.string.usenet_phone_added,
        notice.saved.name,
    )
    is UsenetNotice.Failed -> stringResource(R.string.usenet_action_failed)
}

/** "just now" under a minute, else "N min ago" and on. */
private fun relativeTime(context: android.content.Context, at: Long, now: Long): String =
    if (now - at < DateUtils.MINUTE_IN_MILLIS) {
        context.getString(R.string.usenet_just_now)
    } else {
        DateUtils.getRelativeTimeSpanString(at, now, DateUtils.MINUTE_IN_MILLIS, DateUtils.FORMAT_ABBREV_RELATIVE).toString()
    }

/**
 * u4/u12: the saved servers (host, port, connections; Main or Backup only) and indexers (host and last check, or the
 * indexer's pause in amber), then the phone QR. OK opens a row's page (u8, u9). The row [focusRef] names (coming back
 * from its page) takes focus, else the first; with nothing saved, Done holds it. Rows are keyed by ref, so a phone save
 * redraws the list without moving focus. The rows scroll; the QR and Done keep their place under them.
 */
@Composable
private fun ColumnScope.UsenetListPage(
    setup: UsenetSetupView.Ready,
    focusRef: String?,
    phoneUrl: String?,
    focus: FocusRequester,
    onServer: (String) -> Unit,
    onIndexer: (String) -> Unit,
    onDone: () -> Unit,
) {
    val context = LocalContext.current
    val now = System.currentTimeMillis()
    val empty = setup.servers.isEmpty() && setup.indexers.isEmpty()
    val focusedRef = focusRef?.takeIf { ref -> setup.servers.any { it.ref == ref } || setup.indexers.any { it.ref == ref } }
        ?: setup.servers.firstOrNull()?.ref ?: setup.indexers.firstOrNull()?.ref
    // The dialog asks once per page; ask again when the row holding focus goes (a Remove landing after the list showed,
    // a phone edit moving it) or the first phone save swaps the focused Done for a row.
    LaunchedEffect(focusedRef, empty) { focus.requestFocusAfterFrames() }
    PanelEyebrow(text = stringResource(R.string.usenet_servers_title))
    Column(modifier = Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
        UsenetPanelSection(stringResource(R.string.usenet_servers_section))
        if (setup.servers.isEmpty()) SettingsPanelCaption(stringResource(R.string.usenet_servers_empty))
        setup.servers.forEach { server ->
            key(server.ref) {
                PlayerPanelRow(
                    title = server.name,
                    selected = false,
                    onClick = { onServer(server.ref) },
                    subtitle = stringResource(R.string.usenet_server_line, server.host, server.port, server.connections),
                    titleEnd = stringResource(if (server.backup) R.string.usenet_role_backup else R.string.usenet_role_main),
                    focusRequester = focus.takeIf { server.ref == focusedRef },
                )
            }
        }
        UsenetPanelSection(stringResource(R.string.usenet_indexers_section))
        if (setup.indexers.isEmpty()) SettingsPanelCaption(stringResource(R.string.usenet_indexers_empty))
        setup.indexers.forEach { indexer ->
            key(indexer.ref) {
                val paused = indexer.status.pausedUntil > now
                val line = when {
                    paused -> stringResource(
                        R.string.usenet_indexer_paused,
                        DateFormat.getTimeFormat(context).format(Date(indexer.status.pausedUntil)),
                    )
                    indexer.status.checkedAt > 0 -> stringResource(
                        R.string.usenet_indexer_checked,
                        indexer.host,
                        relativeTime(context, indexer.status.checkedAt, now),
                    )
                    else -> indexer.host
                }
                PlayerPanelRow(
                    title = indexer.name,
                    selected = false,
                    onClick = { onIndexer(indexer.ref) },
                    subtitle = if (paused) null else line,
                    subtitleMark = if (paused) line else null,
                    markColor = { NuvioPrimitives.warning },
                    markLeading = true,
                    focusRequester = focus.takeIf { indexer.ref == focusedRef },
                )
            }
        }
    }
    if (phoneUrl != null) {
        SettingsPhoneQrBlock(
            url = phoneUrl,
            divider = stringResource(R.string.usenet_phone_divider),
            title = stringResource(R.string.usenet_phone_title),
            note = stringResource(R.string.usenet_phone_note),
        )
    }
    if (empty) {
        MarqueePanelActions {
            MarqueePrimaryButton(
                label = stringResource(R.string.usenet_done),
                icon = null,
                onClick = onDone,
                focusRequester = focus,
                compact = true,
            )
        }
    }
}

/** u8: a server's head line (its last test, if any, then host, port, TLS, connections) and its actions. */
@Composable
private fun UsenetServerPage(
    server: UsenetServerRow,
    check: ServerCheck?,
    focus: FocusRequester,
    onTest: () -> Unit,
    onRole: () -> Unit,
    onRemove: () -> Unit,
) {
    val context = LocalContext.current
    val details = listOfNotNull(
        server.host,
        server.port.toString(),
        stringResource(R.string.web_usenet_tls).takeIf { server.tls },
        stringResource(R.string.usenet_connections, server.connections),
    ).joinToString(" · ")
    val status: Pair<String, Color>? = when (check) {
        null -> null
        ServerCheck.Running -> stringResource(R.string.web_usenet_testing) to NuvioTheme.marquee.onImage3
        is ServerCheck.Done -> if (check.result == ServerTestResult.SUCCESS) {
            stringResource(R.string.web_usenet_signed_in) + " · " + relativeTime(context, check.at, System.currentTimeMillis()) to
                NuvioPrimitives.successOnImage
        } else {
            stringResource(serverProblemText(check.result)) to NuvioPrimitives.warning
        }
    }
    PanelEyebrow(text = stringResource(R.string.usenet_server_eyebrow))
    UsenetPanelHead(server.name, headLine(status, details))
    PlayerPanelRow(
        title = stringResource(R.string.usenet_test_sign_in),
        selected = false,
        onClick = onTest,
        subtitle = stringResource(R.string.usenet_test_sign_in_sub),
        subtitleMaxLines = 2,
        focusRequester = focus,
    )
    PlayerPanelRow(
        title = stringResource(if (server.backup) R.string.usenet_use_main else R.string.usenet_use_backup),
        selected = false,
        onClick = onRole,
        subtitle = stringResource(if (server.backup) R.string.usenet_use_main_sub else R.string.usenet_use_backup_sub),
        subtitleMaxLines = 2,
    )
    PlayerPanelRow(
        title = stringResource(R.string.usenet_remove),
        selected = false,
        onClick = onRemove,
        subtitle = stringResource(R.string.usenet_remove_server_sub),
        destructive = true,
    )
    SettingsPanelCaption(stringResource(R.string.usenet_server_note), modifier = Modifier.padding(top = 12.dp))
}

/** u9: an indexer's head line (a failed check, or its pause, in amber; else its last check) and its actions. */
@Composable
private fun UsenetIndexerPage(
    indexer: UsenetIndexerRow,
    check: IndexerCheck?,
    focus: FocusRequester,
    onCheck: () -> Unit,
    onRemove: () -> Unit,
) {
    val context = LocalContext.current
    val now = System.currentTimeMillis()
    val paused = indexer.status.pausedUntil > now
    val status: Pair<String, Color>? = when {
        check == IndexerCheck.Running -> stringResource(R.string.usenet_checking) to NuvioTheme.marquee.onImage3
        paused -> stringResource(
            R.string.usenet_indexer_paused,
            DateFormat.getTimeFormat(context).format(Date(indexer.status.pausedUntil)),
        ) to NuvioPrimitives.warning
        check is IndexerCheck.Failed -> stringResource(indexerProblemText(check.problem)) to NuvioPrimitives.warning
        else -> null
    }
    val details = if (indexer.status.checkedAt > 0 && status == null) {
        stringResource(R.string.usenet_indexer_checked, indexer.host, relativeTime(context, indexer.status.checkedAt, now))
    } else {
        indexer.host
    }
    PanelEyebrow(text = stringResource(R.string.usenet_indexer_eyebrow))
    UsenetPanelHead(indexer.name, headLine(status, details))
    PlayerPanelRow(
        title = stringResource(R.string.usenet_check_now),
        selected = false,
        onClick = onCheck,
        subtitle = stringResource(R.string.usenet_check_now_sub),
        focusRequester = focus,
    )
    PlayerPanelRow(
        title = stringResource(R.string.usenet_remove),
        selected = false,
        onClick = onRemove,
        subtitle = stringResource(R.string.usenet_remove_indexer_sub),
        destructive = true,
    )
    SettingsPanelCaption(
        stringResource(if (paused) R.string.usenet_indexer_paused_note else R.string.usenet_indexer_note),
        modifier = Modifier.padding(top = 12.dp),
    )
}

/** The head's line: [status] in its colour (a short one inline, a sentence on its own line), then [details]. */
private fun headLine(status: Pair<String, Color>?, details: String): AnnotatedString = buildAnnotatedString {
    if (status != null) {
        withStyle(SpanStyle(color = status.second)) { append(status.first) }
        append(if (status.first.endsWith('.')) "\n" else " · ")
    }
    append(details)
}

private fun serverProblemText(result: ServerTestResult): Int = when (result) {
    ServerTestResult.SUCCESS -> R.string.web_usenet_signed_in
    ServerTestResult.UNREACHABLE -> R.string.web_usenet_error_unreachable
    ServerTestResult.TLS -> R.string.web_usenet_error_tls
    ServerTestResult.AUTH -> R.string.web_usenet_error_auth_server
    ServerTestResult.REFUSED -> R.string.web_usenet_error_refused
    ServerTestResult.PRIVATE_NETWORK -> R.string.web_usenet_error_private
}

private fun indexerProblemText(problem: UsenetSetupProblem): Int = when (problem) {
    UsenetSetupProblem.AUTH -> R.string.web_usenet_error_auth_indexer
    UsenetSetupProblem.LIMIT -> R.string.web_usenet_error_limit
    UsenetSetupProblem.UNREACHABLE -> R.string.web_usenet_error_unreachable
    UsenetSetupProblem.INVALID -> R.string.web_usenet_error_invalid_indexer
    else -> R.string.web_usenet_error_response
}

/** `.s104hd`: the NZB mark, the name and its line. */
@Composable
private fun UsenetPanelHead(name: String, line: AnnotatedString) {
    val inset = NuvioTheme.marquee.settings.panelTextInset
    Row(
        modifier = Modifier.padding(start = inset, end = inset, top = 12.dp, bottom = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        UsenetMark(size = 40.dp, fontSize = 12.sp)
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = name,
                style = NuvioTheme.textStyles.panelHeadName,
                color = NuvioPrimitives.white,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(text = line, style = NuvioTheme.textStyles.caption, color = NuvioTheme.marquee.onImage2)
        }
    }
}

/** u13: the set-up exists but won't open. Try again holds focus. */
@Composable
private fun UsenetUnreadablePage(focus: FocusRequester, onTryAgain: () -> Unit, onRemove: () -> Unit) {
    PanelEyebrow(text = stringResource(R.string.usenet_servers_title))
    UsenetPanelTitle(stringResource(R.string.usenet_unreadable_title))
    UsenetPanelBody(stringResource(R.string.usenet_unreadable_body))
    PlayerPanelRow(
        title = stringResource(R.string.usenet_try_again),
        selected = false,
        onClick = onTryAgain,
        subtitle = stringResource(R.string.usenet_try_again_sub),
        focusRequester = focus,
    )
    PlayerPanelRow(
        title = stringResource(R.string.usenet_forget),
        selected = false,
        onClick = onRemove,
        subtitle = stringResource(R.string.usenet_forget_sub),
        destructive = true,
    )
}

/** u10/u14 (and u13's ask): a question with Cancel focused and the action beside it. */
@Composable
private fun UsenetConfirmPage(
    eyebrow: String,
    title: String,
    body: String,
    confirm: String,
    focus: FocusRequester,
    onCancel: () -> Unit,
    onConfirm: () -> Unit,
    note: String? = null,
) {
    val marquee = NuvioTheme.marquee
    PanelEyebrow(text = eyebrow)
    UsenetPanelTitle(title)
    UsenetPanelBody(body)
    if (note != null) SettingsPanelCaption(note)
    MarqueePanelActions {
        MarqueePrimaryButton(
            label = stringResource(R.string.action_cancel),
            icon = null,
            onClick = onCancel,
            focusRequester = focus,
            compact = true,
        )
        MarqueeGlassTextButton(
            label = confirm,
            onClick = onConfirm,
            height = marquee.primaryButton.compactHeight,
            horizontalPadding = marquee.collections.headerButtonPaddingHorizontal,
            textStyle = NuvioTheme.textStyles.panelButtonSmall,
        )
    }
}

@Composable
private fun UsenetPanelTitle(text: String) {
    Text(
        text = text,
        style = NuvioTheme.textStyles.panelHeadName,
        color = NuvioPrimitives.white,
        modifier = Modifier.padding(horizontal = NuvioTheme.marquee.settings.panelTextInset),
    )
}

/** `.s163sec`: a list's label inside the panel. */
@Composable
private fun UsenetPanelSection(text: String) {
    PanelEyebrowText(text = text, modifier = Modifier.padding(start = 10.dp, top = 6.dp))
}
