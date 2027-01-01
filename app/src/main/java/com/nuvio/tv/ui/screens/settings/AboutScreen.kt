package com.nuvio.tv.ui.screens.settings

import com.nuvio.tv.ui.theme.NuvioTheme

import android.text.format.DateFormat
import android.text.format.Formatter
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.Icon
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.nuvio.tv.BuildConfig
import com.nuvio.tv.R
import com.nuvio.tv.core.report.LastReport
import com.nuvio.tv.core.update.UpdateState
import com.nuvio.tv.core.update.toChangelogRelease
import com.nuvio.tv.core.update.noticeShown
import com.nuvio.tv.ui.components.BrandWordmark
import com.nuvio.tv.ui.components.marquee.MarqueeFormRow
import com.nuvio.tv.ui.components.marquee.MarqueeFormRowIcon
import com.nuvio.tv.ui.components.marquee.MarqueeFormRowValue
import com.nuvio.tv.ui.components.marquee.formRowSurface
import com.nuvio.tv.ui.screens.detail.formatDayMonth
import com.nuvio.tv.ui.screens.tip.TipEntryDialog
import com.nuvio.tv.ui.screens.tip.TipEntryState
import com.nuvio.tv.ui.screens.tip.TipViewModel
import com.nuvio.tv.ui.theme.NuvioPrimitives
import com.nuvio.tv.ui.util.requestFocusAfterFrames
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Date

/** Row key of About's first Updates row, which Settings' deep entry focuses ([SettingsEntry.UPDATE]). */
internal const val ABOUT_UPDATE_ROW_KEY = "about_update"

/**
 * About (Spec 31 mockup v6, stage 22): wordmark, edition, the fork credit, the upstream credit,
 * the TMDB attribution and version. The upstream line doubles as the GPL-3.0 section 5(a) notice
 * that this is a modified version. The TMDB row is what the TMDB API terms s3 ask for (Spec 52
 * D3): an approved logo, smaller than the app's wordmark, and the notice; private builds carry it
 * too.
 *
 * A build with the update check (Spec 52 T2, sandbox `spec-52-public-build-ui` stages t2-*) moves
 * the version into an Updates section under the credits: Check for updates (OK checks now; the
 * line under it says when the last check answered, or that it could not reach GitHub), which
 * turns into Update available while a newer release is known (OK opens [UpdateSidePanel]), and
 * Check automatically, then Get test releases (Spec 89, sandbox spec-89-test-releases v2, stages
 * t-off / t-on: off by default; an offered pre-release carries the Test tag after NEW).
 * [initialFocusRequester] goes on the first row; [openUpdatePanel]
 * (Settings' deep entry [SettingsEntry.UPDATE], once that row has focus) opens the panel, and
 * [onUpdatePanelOpened] clears it. Home (ON_STOP, SettingsScreen) closes the panel, which stops
 * a download; the panel's changelog row opens the update's page (Spec 80 B1) and the panel shows
 * again on Back. Spec 80: a Changelog row ends Updates (alone under it in a build without the
 * check, D13); OK swaps the pane to the changelog list ([ChangelogList]), Back returns to the row.
 * Spec 81 T3 (sandbox spec-81-donate v3, stage a-about): a Support section ends the pane, one Tip
 * the developer row that opens the tip card, while a tip link is set (D4; a locked profile never
 * reaches Settings). Spec 124 (sandbox spec-124-community-row v1): a Community section ends it in
 * every build, one row whose QR dialog ([CommunityDialog]) opens Nuvio KE's GitHub Discussions on a
 * phone (Spec 157; r/nuvioke before).
 * Spec 116 A1: a Help section with Send a report sits just above Support in a build with a report
 * address; its panel ([ReportPanelHost]) closes, stopping a send, on Home or when the pane leaves.
 * Spec 163 U1b (sandbox spec-163-licences): a Licences section ends the pane in every build, one Open-source licences
 * row; OK swaps the pane to the licences list ([LicencesList]), as Changelog does, and Back returns to the row.
 */
@Composable
fun AboutSettingsContent(
    initialFocusRequester: FocusRequester? = null,
    openUpdatePanel: Boolean = false,
    onUpdatePanelOpened: () -> Unit = {},
    viewModel: UpdateViewModel = hiltViewModel(),
    changelog: ChangelogViewModel = hiltViewModel(),
    tipViewModel: TipViewModel = hiltViewModel(),
    licences: LicencesViewModel = hiltViewModel()
) {
    val tipLink = tipViewModel.link.collectAsStateWithLifecycle().value
    val tip = remember { TipEntryState() }
    val community = remember { TipEntryState() }
    // Spec 116 D2: no report address, no Help row and no report view model.
    val report: ReportViewModel? = if (reportRowVisible()) hiltViewModel() else null
    val update = viewModel.state.collectAsStateWithLifecycle().value
    val panelRelease = viewModel.panelRelease.collectAsStateWithLifecycle().value
    val changelogOpen = changelog.listOpen.collectAsStateWithLifecycle().value
    val changelogList = changelog.list.collectAsStateWithLifecycle().value
    val changelogRow = rememberSettingsReturnTarget(ABOUT_CHANGELOG_ROW_KEY)
    var backToChangelogRow by remember { mutableStateOf(false) }
    LaunchedEffect(changelogOpen) {
        if (!changelogOpen && backToChangelogRow) {
            backToChangelogRow = false
            changelogRow.requester.requestFocusAfterFrames()
        }
    }
    val licencesOpen = licences.listOpen.collectAsStateWithLifecycle().value
    val licencesList = licences.list.collectAsStateWithLifecycle().value
    // Only Back from the list returns here (no sub-route or deep entry), so a plain requester.
    val licencesRow = remember { FocusRequester() }
    var backToLicencesRow by remember { mutableStateOf(false) }
    LaunchedEffect(licencesOpen) {
        if (!licencesOpen && backToLicencesRow) {
            backToLicencesRow = false
            licencesRow.requestFocusAfterFrames()
        }
    }

    LaunchedEffect(openUpdatePanel) {
        if (openUpdatePanel) {
            viewModel.openPanel()
            onUpdatePanelOpened()
        }
    }

    if (licencesOpen) {
        LicencesList(
            state = licencesList,
            focusOn = licences.lastOpened,
            initialFocusRequester = initialFocusRequester,
            onRetry = licences::retry,
            onOpen = licences::openPage,
            onBack = {
                backToLicencesRow = true
                licences.closeList()
            }
        )
    } else if (changelogOpen) {
        ChangelogList(
            state = changelogList,
            focusOn = changelog.lastOpened,
            initialFocusRequester = initialFocusRequester,
            onRetry = changelog::retry,
            onOpenRelease = changelog::openPage,
            onBack = {
                backToChangelogRow = true
                changelog.closeList()
            }
        )
    } else Column(modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
            SettingsPaneHeader(
                title = stringResource(R.string.about_title),
                subtitle = stringResource(
                    if (update.supported) R.string.about_version_updates_credits else R.string.about_version_credits
                )
            )
            AboutCredits(showVersion = !update.supported)
        }
        if (update.supported) {
            // `.l11ab.s52c` bottom padding; the section label adds its own 10 above.
            Spacer(modifier = Modifier.height(4.dp))
            AboutUpdates(
                state = update,
                initialFocusRequester = initialFocusRequester,
                onCheck = viewModel::checkNow,
                onOpenPanel = viewModel::openPanel,
                onAutoCheckChange = viewModel::setAutoCheck,
                onTestReleasesChange = viewModel::setTestReleases,
                changelogRow = changelogRow,
                onOpenChangelog = changelog::openList
            )
        } else {
            // Spec 80 D13: a build without the update check still has the changelog, alone under Updates.
            Spacer(modifier = Modifier.height(4.dp))
            Column(verticalArrangement = Arrangement.spacedBy(NuvioTheme.marquee.settings.rowGap)) {
                SettingsSectionLabel(text = stringResource(R.string.update_section))
                AboutChangelogRow(
                    onOpen = changelog::openList,
                    modifier = Modifier
                        .optionalFocusRequester(changelogRow.requester)
                        .optionalFocusRequester(initialFocusRequester)
                )
            }
        }
        if (report != null) {
            Spacer(modifier = Modifier.height(4.dp))
            Column(verticalArrangement = Arrangement.spacedBy(NuvioTheme.marquee.settings.rowGap)) {
                SettingsSectionLabel(text = stringResource(R.string.report_section))
                AboutReportRow(onOpen = report::open)
            }
        }
        if (tipLink != null) {
            Spacer(modifier = Modifier.height(4.dp))
            Column(verticalArrangement = Arrangement.spacedBy(NuvioTheme.marquee.settings.rowGap)) {
                SettingsSectionLabel(text = stringResource(R.string.tip_section))
                AboutTipRow(onOpen = { tip.open(tipLink) }, modifier = Modifier.focusRequester(tip.focus))
            }
        }
        Spacer(modifier = Modifier.height(4.dp))
        Column(verticalArrangement = Arrangement.spacedBy(NuvioTheme.marquee.settings.rowGap)) {
            SettingsSectionLabel(text = stringResource(R.string.community_section))
            AboutCommunityRow(
                onOpen = { community.open(COMMUNITY_URL) },
                modifier = Modifier.focusRequester(community.focus)
            )
        }
        Spacer(modifier = Modifier.height(4.dp))
        Column(verticalArrangement = Arrangement.spacedBy(NuvioTheme.marquee.settings.rowGap)) {
            SettingsSectionLabel(text = stringResource(R.string.licences_section))
            AboutLicencesRow(onOpen = licences::openList, modifier = Modifier.focusRequester(licencesRow))
        }
    }
    // The Community row, just below Support, is in every build's pane.
    TipEntryDialog(tip, fallback = community.focus)
    // Same open / close / refocus as the tip card; the row is in every build, so no fallback is needed.
    TipEntryDialog(community, fallback = null, card = { link, onDismiss -> CommunityDialog(link, onDismiss) })

    if (report != null) {
        val reportState = report.state.collectAsStateWithLifecycle().value
        if (reportState != ReportState.Closed) {
            ReportPanelHost(
                state = reportState,
                onSend = report::send,
                onCancelSend = report::cancelSend,
                onClose = report::close
            )
        }
        // C1: Home, or leaving the pane or Settings, stops a send and drops the report.
        LifecycleEventEffect(Lifecycle.Event.ON_STOP) { report.close() }
        DisposableEffect(report) { onDispose { report.close() } }
    }

    if (panelRelease != null) {
        UpdateSidePanel(
            release = panelRelease,
            download = update.download,
            onDownload = viewModel::download,
            onInstallReady = viewModel::installReady,
            onShown = viewModel::setPanelShown,
            onOpenChangelog = { changelog.openPage(panelRelease.toChangelogRelease(), forUpdate = true) },
            onCancel = viewModel::cancelDownload,
            onDismiss = viewModel::closePanel
        )
    }
}

/**
 * Spec 116 A1 `.l8r` (sandbox spec-116-report-sharing v6, stage a-about): Send a report and its
 * line, which reads the last code sent while the app runs (D8); the chevron at the end.
 */
@Composable
private fun AboutReportRow(onOpen: () -> Unit) {
    val last = LastReport.sent.collectAsStateWithLifecycle().value
    MarqueeFormRow(
        label = stringResource(R.string.report_row_title),
        helper = if (last != null) {
            stringResource(
                R.string.report_row_last,
                last.code,
                DateFormat.getTimeFormat(LocalContext.current).format(Date(last.sentAtMs))
            )
        } else {
            stringResource(R.string.report_row_subtitle)
        },
        onClick = onOpen,
        minHeight = NuvioTheme.marquee.settings.rowMinHeight
    ) { _ ->
        MarqueeFormRowIcon(Icons.AutoMirrored.Filled.KeyboardArrowRight)
    }
}

/**
 * `.l8r` + `.s81lead`: the heart before Tip the developer and its line (both, so not
 * [MarqueeFormRow]'s in-label icon), the chevron at the end; lit like any form row.
 */
@Composable
private fun AboutTipRow(onOpen: () -> Unit, modifier: Modifier = Modifier) {
    val marquee = NuvioTheme.marquee
    val row = marquee.formRow
    val tip = marquee.tip
    var lit by remember { mutableStateOf(false) }
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = marquee.settings.rowMinHeight)
            .onFocusChanged { lit = it.hasFocus }
            .formRowSurface(lit)
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onOpen)
            .padding(horizontal = row.paddingHorizontal, vertical = row.paddingVertical),
        horizontalArrangement = Arrangement.spacedBy(row.innerGap),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = Icons.Filled.Favorite,
            contentDescription = null,
            tint = if (lit) tip.heartOnFocus else tip.heart,
            modifier = Modifier.padding(end = tip.rowHeartEnd).size(tip.rowHeart)
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = stringResource(R.string.tip_row_title),
                style = NuvioTheme.textStyles.button,
                color = NuvioPrimitives.white,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = stringResource(R.string.tip_row_subtitle),
                style = NuvioTheme.textStyles.panelHelper,
                color = marquee.onImage3
            )
        }
        MarqueeFormRowIcon(Icons.AutoMirrored.Filled.KeyboardArrowRight)
    }
}

@Composable
private fun AboutCredits(showVersion: Boolean) {
    Column(
        modifier = Modifier.padding(start = 2.dp, top = NuvioTheme.spacing.xs),
        verticalArrangement = Arrangement.spacedBy(3.dp)
    ) {
        BrandWordmark(
            modifier = Modifier.height(30.dp),
            contentDescription = stringResource(R.string.cd_nuvio_logo)
        )
        Text(
            text = stringResource(R.string.about_edition),
            style = MaterialTheme.typography.labelSmall.copy(
                fontWeight = FontWeight.SemiBold,
                letterSpacing = 1.8.sp
            ),
            color = NuvioTheme.colors.TextTertiary
        )
        Spacer(modifier = Modifier.height(7.dp))
        Text(
            text = stringResource(R.string.about_fork_credit),
            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
            color = NuvioTheme.colors.TextPrimary
        )
        Text(
            text = stringResource(R.string.about_upstream_credit),
            style = MaterialTheme.typography.bodySmall,
            color = NuvioTheme.colors.TextSecondary,
            modifier = Modifier.widthIn(max = 520.dp)
        )
        // 11 dp above the TMDB row as drawn (mockup: 3 px gap + 8 px margin): 3 + 5 + 3.
        Spacer(modifier = Modifier.height(5.dp))
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Image(
                painter = painterResource(R.drawable.tmdb_alt_short_blue),
                contentDescription = stringResource(R.string.cd_tmdb_logo),
                modifier = Modifier.height(11.dp)
            )
            Text(
                text = stringResource(R.string.about_tmdb_notice),
                style = NuvioTheme.textStyles.profileLine,
                color = NuvioTheme.colors.TextTertiary
            )
        }
        if (showVersion) {
            Spacer(modifier = Modifier.height(7.dp))
            Text(
                text = installedVersion(),
                style = MaterialTheme.typography.bodySmall,
                color = NuvioTheme.colors.TextTertiary
            )
        }
    }
}

@Composable
private fun installedVersion(): String =
    stringResource(R.string.about_version_build, BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE)

/**
 * `.l11sec` Updates, then the first row, Check automatically and Get test releases. The first row is ONE row whose
 * content follows [state] (Check for updates / Update available), so focus stays on it when a
 * check finds a release.
 */
@Composable
private fun AboutUpdates(
    state: UpdateState,
    initialFocusRequester: FocusRequester?,
    onCheck: () -> Unit,
    onOpenPanel: () -> Unit,
    onAutoCheckChange: (Boolean) -> Unit,
    onTestReleasesChange: (Boolean) -> Unit,
    changelogRow: SettingsReturnRow,
    onOpenChangelog: () -> Unit
) {
    val tokens = NuvioTheme.marquee.settings
    val available = state.available
    val status = updateStatus(state)
    val statusLine = updateStatusLine(status, state)
    Column(verticalArrangement = Arrangement.spacedBy(tokens.rowGap)) {
        SettingsSectionLabel(text = stringResource(R.string.update_section))
        val returnRow = rememberSettingsReturnTarget(ABOUT_UPDATE_ROW_KEY)
        MarqueeFormRow(
            label = stringResource(if (available != null) R.string.update_available else R.string.update_check_title),
            modifier = Modifier
                .optionalFocusRequester(returnRow.requester)
                .optionalFocusRequester(initialFocusRequester),
            onClick = if (available != null) onOpenPanel else onCheck,
            minHeight = tokens.rowMinHeight,
            helperContent = {
                Text(
                    text = statusLine,
                    style = NuvioTheme.textStyles.panelHelper,
                    color = if (status.isFailure) NuvioPrimitives.errorOnImage else NuvioTheme.marquee.onImage3
                )
            },
            labelBadge = if (state.noticeShown || available?.prerelease == true) {
                {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (state.noticeShown) UpdateNewBadge()
                        if (available?.prerelease == true) TestReleaseChip()
                    }
                }
            } else {
                null
            }
        ) { lit ->
            MarqueeFormRowValue(
                text = if (available != null) {
                    stringResource(R.string.update_you_have, BuildConfig.VERSION_NAME)
                } else {
                    installedVersion()
                },
                dimmed = false,
                lit = lit
            )
            if (available != null) MarqueeFormRowIcon(Icons.AutoMirrored.Filled.KeyboardArrowRight)
        }
        SettingsSwitchRow(
            title = stringResource(R.string.update_auto_title),
            subtitle = stringResource(R.string.update_auto_subtitle, updateFeedAddress()),
            checked = state.autoCheck,
            onCheckedChange = onAutoCheckChange
        )
        SettingsSwitchRow(
            title = stringResource(R.string.update_test_title),
            subtitle = stringResource(R.string.update_test_subtitle),
            checked = state.testReleases,
            onCheckedChange = onTestReleasesChange
        )
        AboutChangelogRow(onOpen = onOpenChangelog, modifier = Modifier.optionalFocusRequester(changelogRow.requester))
    }
}

/** Which line the first Updates row shows, in this precedence (the line's text: [updateStatusLine]). */
internal enum class UpdateStatus {
    RELEASE, CHECKING, RATE_LIMITED_AFTER_OK, RATE_LIMITED, FAILED_AFTER_OK, FAILED, UP_TO_DATE, NEVER_CHECKED
}

internal fun updateStatus(state: UpdateState): UpdateStatus = when {
    state.available != null -> UpdateStatus.RELEASE
    state.checking -> UpdateStatus.CHECKING
    // Spec 128 D7 (a): GitHub's rate limit says so; no answer at all keeps "Couldn't reach GitHub".
    state.lastCheckFailed && state.rateLimited && state.lastOkCheckMs > 0L -> UpdateStatus.RATE_LIMITED_AFTER_OK
    state.lastCheckFailed && state.rateLimited -> UpdateStatus.RATE_LIMITED
    state.lastCheckFailed && state.lastOkCheckMs > 0L -> UpdateStatus.FAILED_AFTER_OK
    state.lastCheckFailed -> UpdateStatus.FAILED
    state.lastOkCheckMs > 0L -> UpdateStatus.UP_TO_DATE
    else -> UpdateStatus.NEVER_CHECKED
}

/** A failure line is red; the rate-limited lines stay the row's grey (Spec 128 D7 (a) mockup, approved as drawn). */
internal val UpdateStatus.isFailure: Boolean
    get() = this == UpdateStatus.FAILED || this == UpdateStatus.FAILED_AFTER_OK

/**
 * The first row's line for [status]: the known release ("Nuvio KE 0.9.0-ke51 (1392) · released 3 Nov ·
 * 41 MB"), Checking…, or the last check (failed: with when the last one answered).
 */
@Composable
private fun updateStatusLine(status: UpdateStatus, state: UpdateState): String = when (status) {
    UpdateStatus.RELEASE -> state.available?.let { available ->
        listOfNotNull(
            releaseName(available, withBuild = true),
            available.publishedDate()?.let { stringResource(R.string.update_released_on, formatDayMonth(it)) },
            Formatter.formatShortFileSize(LocalContext.current, available.sizeBytes)
        ).joinToString(" \u00b7 ")
    }.orEmpty()
    UpdateStatus.CHECKING -> stringResource(R.string.update_checking)
    UpdateStatus.RATE_LIMITED -> rateLimitedLine(state.retryAtMs)
    UpdateStatus.RATE_LIMITED_AFTER_OK -> stringResource(
        R.string.update_rate_limited_last, rateLimitedLine(state.retryAtMs), checkedWhen(state.lastOkCheckMs)
    )
    UpdateStatus.FAILED_AFTER_OK -> stringResource(R.string.update_check_failed_last, checkedWhen(state.lastOkCheckMs))
    UpdateStatus.FAILED -> stringResource(R.string.update_check_failed)
    UpdateStatus.UP_TO_DATE -> stringResource(R.string.update_up_to_date, checkedWhen(state.lastOkCheckMs))
    UpdateStatus.NEVER_CHECKED -> stringResource(R.string.update_never_checked)
}

/**
 * "Rate limited by GitHub · try again after 22:14" (the TV's clock format), or "… · try again later" with no time or
 * once that time has passed (the line lasts until the next check, which may be a day away).
 */
@Composable
private fun rateLimitedLine(retryAtMs: Long): String =
    if (retryAtMs > System.currentTimeMillis()) {
        stringResource(R.string.update_rate_limited, DateFormat.getTimeFormat(LocalContext.current).format(Date(retryAtMs)))
    } else {
        stringResource(R.string.update_rate_limited_later)
    }

internal enum class CheckedDay { TODAY, YESTERDAY, OTHER }

/** The day [epochMs] falls on in [zone], against [today] (a day after today, a clock set back, is OTHER). */
internal fun checkedDay(epochMs: Long, today: LocalDate, zone: ZoneId): CheckedDay =
    when (Instant.ofEpochMilli(epochMs).atZone(zone).toLocalDate()) {
        today -> CheckedDay.TODAY
        today.minusDays(1) -> CheckedDay.YESTERDAY
        else -> CheckedDay.OTHER
    }

/**
 * "today at 09:12", "yesterday at 09:12" or "31 Oct at 09:12": the device's zone, and its 12/24 h
 * setting as the top-bar clock reads it.
 */
@Composable
private fun checkedWhen(epochMs: Long): String {
    val zone = ZoneId.systemDefault()
    val time = DateFormat.getTimeFormat(LocalContext.current).format(Date(epochMs))
    return when (checkedDay(epochMs, LocalDate.now(zone), zone)) {
        CheckedDay.TODAY -> stringResource(R.string.update_when_today, time)
        CheckedDay.YESTERDAY -> stringResource(R.string.update_when_yesterday, time)
        CheckedDay.OTHER -> stringResource(
            R.string.update_when_date,
            formatDayMonth(Instant.ofEpochMilli(epochMs).atZone(zone).toLocalDate()),
            time
        )
    }
}

/** `.s52new`: NEW in black on amber, 8 dp after the label (also the changelog's rows). */
@Composable
internal fun UpdateNewBadge() {
    Text(
        text = stringResource(R.string.update_new_badge),
        style = NuvioTheme.textStyles.techBadge.copy(lineHeight = 14.sp, letterSpacing = 1.sp),
        color = NuvioPrimitives.black,
        modifier = Modifier
            .padding(start = 8.dp)
            .background(NuvioPrimitives.warning, RoundedCornerShape(4.dp))
            .padding(horizontal = 6.dp, vertical = 1.dp)
    )
}
