package com.nuvio.tv.ui.components

import com.nuvio.tv.ui.theme.NuvioPrimitives

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import com.nuvio.tv.R

/** [message] as the error-state text: known addon/metadata failures get an issue + "Possible fix". */
@Composable
fun errorStateText(message: String): AnnotatedString =
    buildErrorStatePresentation(message = message, strings = rememberErrorStateStrings()).annotated

private data class ErrorStatePresentation(
    val text: String,
    val boldRanges: List<IntRange>
) {
    val annotated: AnnotatedString
        get() = buildAnnotatedString {
            append(text)
            boldRanges.forEach { range ->
                addStyle(
                    style = SpanStyle(
                        fontWeight = FontWeight.Bold,
                        color = NuvioPrimitives.white
                    ),
                    start = range.first,
                    end = range.last + 1
                )
            }
        }
}

private data class ErrorStateStrings(
    val genericIssue: String,
    val possibleFixFormat: String,
    val retrySoonFix: String,
    val noMetadataAnyAddonIssue: String,
    val noMetadataAnyAddonFix: String,
    val noSupportedMetadataPrefix: String,
    val noAddonForIdPrefix: String,
    val noSupportedMetadataFix: String,
    val triedMetaAddonsPrefix: String,
    val triedMetaAddonsFix: String,
    val missingMetadataForIdIssue: String,
    val missingMetadataForIdFix: String,
    val addonUnreachableIssue: String,
    val addonUnreachableFix: String,
    val addonConnectionFailedIssue: String,
    val addonConnectionFailedFix: String,
    val addonTimeoutIssue: String,
    val addonTimeoutFix: String,
    val addonCleartextIssue: String,
    val addonCleartextFix: String,
    val addonGenericFix: String,
    val addonIssueTemplate: String,
    val metaNotFound: String,
    // The repositories' own reasons (MetaRepositoryImpl, StreamRepositoryImpl, safeAddonApiCall), resolved in the
    // app language like this composition (Spec 192 D10), so they match under any language.
    val reasonNoMetadata: String,
    val reasonUnreachable: String,
    val reasonConnectionFailed: String,
    val reasonTimeouts: List<String>,
    val reasonCleartext: String
)

@Composable
private fun rememberErrorStateStrings(): ErrorStateStrings {
    return ErrorStateStrings(
        genericIssue = stringResource(R.string.error_state_generic_issue),
        possibleFixFormat = stringResource(R.string.error_state_possible_fix, "%1\$s"),
        retrySoonFix = stringResource(R.string.error_state_fix_retry_soon),
        noMetadataAnyAddonIssue = stringResource(R.string.error_state_issue_no_metadata_any_addon),
        noMetadataAnyAddonFix = stringResource(R.string.error_state_fix_no_metadata_any_addon),
        noSupportedMetadataPrefix = stringResource(R.string.error_state_prefix_no_supported_metadata),
        noAddonForIdPrefix = stringResource(R.string.error_state_prefix_no_addon_for_id),
        noSupportedMetadataFix = stringResource(R.string.error_state_fix_no_supported_metadata),
        triedMetaAddonsPrefix = stringResource(R.string.error_state_prefix_tried_meta_addons),
        triedMetaAddonsFix = stringResource(R.string.error_state_fix_tried_meta_addons),
        missingMetadataForIdIssue = stringResource(R.string.error_state_issue_missing_metadata_for_id),
        missingMetadataForIdFix = stringResource(R.string.error_state_fix_missing_metadata_for_id),
        addonUnreachableIssue = stringResource(R.string.error_state_issue_addon_unreachable),
        addonUnreachableFix = stringResource(R.string.error_state_fix_addon_unreachable),
        addonConnectionFailedIssue = stringResource(R.string.error_state_issue_addon_connection_failed),
        addonConnectionFailedFix = stringResource(R.string.error_state_fix_addon_connection_failed),
        addonTimeoutIssue = stringResource(R.string.error_state_issue_addon_timeout),
        addonTimeoutFix = stringResource(R.string.error_state_fix_addon_timeout),
        addonCleartextIssue = stringResource(R.string.error_state_issue_addon_cleartext),
        addonCleartextFix = stringResource(R.string.error_state_fix_addon_cleartext),
        addonGenericFix = stringResource(R.string.error_state_fix_addon_generic),
        addonIssueTemplate = stringResource(R.string.error_state_addon_issue_template, "%1\$s", "%2\$s"),
        metaNotFound = stringResource(R.string.error_meta_not_found),
        reasonNoMetadata = stringResource(R.string.meta_error_detail_no_metadata_for_id),
        reasonUnreachable = stringResource(R.string.stream_error_detail_addon_unreachable),
        reasonConnectionFailed = stringResource(R.string.stream_error_detail_addon_connection_failed),
        reasonTimeouts = listOf(
            stringResource(R.string.stream_error_detail_addon_timeout),
            stringResource(R.string.network_error_addon_timeout)
        ),
        reasonCleartext = stringResource(R.string.stream_error_detail_addon_cleartext_blocked)
    )
}

private fun buildErrorStatePresentation(
    message: String,
    strings: ErrorStateStrings
): ErrorStatePresentation {
    val trimmed = message.trim()
    if (trimmed.isBlank()) {
        return ErrorStatePresentation(
            text = withPossibleFix(strings.genericIssue, strings.retrySoonFix, strings),
            boldRanges = emptyList()
        )
    }

    val addonName = trimmed.substringBefore(':', missingDelimiterValue = "").trim()
        .takeIf { it.isNotBlank() && it.length < trimmed.length }
    val reason = trimmed.substringAfter(':', missingDelimiterValue = trimmed).trim()

    fun messageWithFix(issue: String, fix: String): String {
        return withPossibleFix(issue, fix, strings)
    }

    val displayMessage = when {
        trimmed.equals(strings.metaNotFound, ignoreCase = true) ||
            trimmed.startsWith(strings.noAddonForIdPrefix, ignoreCase = true) -> {
            messageWithFix(
                issue = strings.noMetadataAnyAddonIssue,
                fix = strings.noMetadataAnyAddonFix
            )
        }

        trimmed.startsWith(strings.noSupportedMetadataPrefix, ignoreCase = true) -> {
            messageWithFix(
                issue = trimmed,
                fix = strings.noSupportedMetadataFix
            )
        }

        trimmed.startsWith(strings.triedMetaAddonsPrefix, ignoreCase = true) -> {
            messageWithFix(
                issue = trimmed,
                fix = strings.triedMetaAddonsFix
            )
        }

        reason.equals(strings.reasonNoMetadata, ignoreCase = true) -> {
            messageWithFix(
                issue = buildAddonIssue(addonName, strings.missingMetadataForIdIssue, strings),
                fix = strings.missingMetadataForIdFix
            )
        }

        // The English literals below match Java/OkHttp exception text, which is English on every device.
        reason.contains(strings.reasonUnreachable, ignoreCase = true) ||
            trimmed.contains("Unable to resolve host", ignoreCase = true) -> {
            messageWithFix(
                issue = buildAddonIssue(addonName, strings.addonUnreachableIssue, strings),
                fix = strings.addonUnreachableFix
            )
        }

        reason.contains(strings.reasonConnectionFailed, ignoreCase = true) ||
            trimmed.contains("Failed to connect", ignoreCase = true) -> {
            messageWithFix(
                issue = buildAddonIssue(addonName, strings.addonConnectionFailedIssue, strings),
                fix = strings.addonConnectionFailedFix
            )
        }

        strings.reasonTimeouts.any { reason.contains(it, ignoreCase = true) } ||
            reason.contains("timed out", ignoreCase = true) -> {
            messageWithFix(
                issue = buildAddonIssue(addonName, strings.addonTimeoutIssue, strings),
                fix = strings.addonTimeoutFix
            )
        }

        reason.contains(strings.reasonCleartext, ignoreCase = true) ||
            trimmed.contains("CLEARTEXT communication", ignoreCase = true) -> {
            messageWithFix(
                issue = buildAddonIssue(addonName, strings.addonCleartextIssue, strings),
                fix = strings.addonCleartextFix
            )
        }

        addonName != null -> {
            messageWithFix(
                issue = buildAddonIssue(addonName, reason, strings),
                fix = strings.addonGenericFix
            )
        }

        else -> trimmed
    }

    val boldRanges = linkedSetOf<IntRange>()

    val aggregatePrefix = "${strings.triedMetaAddonsPrefix} "
    if (displayMessage.startsWith(aggregatePrefix)) {
        val listStart = aggregatePrefix.length
        displayMessage.indexOf('.', startIndex = listStart)
            .takeIf { it > listStart }
            ?.let { boldRanges += listStart until it }
    }

    displayMessage.indexOf(':')
        .takeIf {
            it > 0 &&
                !displayMessage.startsWith(strings.triedMetaAddonsPrefix, ignoreCase = true) &&
                !displayMessage.startsWith(strings.noSupportedMetadataPrefix, ignoreCase = true)
        }
        ?.let { boldRanges += 0 until it }

    Regex("""id=[^\s.,)]+""").findAll(displayMessage).forEach { match ->
        boldRanges += match.range.first..match.range.last
    }

    return ErrorStatePresentation(
        text = displayMessage,
        boldRanges = boldRanges.toList()
    )
}

private fun withPossibleFix(issue: String, fix: String, strings: ErrorStateStrings): String {
    return issue + "\n\n" + strings.possibleFixFormat.format(fix)
}

private fun buildAddonIssue(addonName: String?, issue: String, strings: ErrorStateStrings): String {
    val normalizedIssue = issue.replaceFirstChar { char ->
        if (char.isLowerCase()) char.titlecase() else char.toString()
    }
    return if (addonName.isNullOrBlank()) {
        normalizedIssue
    } else {
        strings.addonIssueTemplate.format(addonName, normalizedIssue)
    }
}
