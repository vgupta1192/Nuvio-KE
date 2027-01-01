package com.nuvio.tv.core.player

import android.text.SpannableStringBuilder
import androidx.media3.common.text.Cue
import com.nuvio.tv.domain.model.Subtitle
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * The title's choice of a second subtitle, the small one at the top (Spec 222 X3-11). Without its address: another
 * episode or source has its own files.
 */
internal data class RememberedSecondSubtitle(
    val language: String,
    val addonId: String,
    val addonName: String,
    /** The phone's file (X3-09): for this video only, never saved ([PlayerRuntimeController.persistTrackPreference]). */
    val phone: Boolean = false
) {

    /** The language too: some addons number their files anew per title. */
    fun names(subtitle: Subtitle): Boolean = when {
        phone || subtitle.isFromPhone -> phone && subtitle.isFromPhone
        else -> subtitle.id == addonId && subtitle.addonName == addonName &&
            PlayerSubtitleUtils.matchesLanguageCode(subtitle.lang, language)
    }
}

/** The second subtitle from when subtitles were turned off. [shown]: null when the choice had nothing on screen here. */
internal class KeptSecondSubtitle(val choice: RememberedSecondSubtitle, val shown: KeptSubtitle.Addon?)

/** [subtitle] can show at the top beside the main one: ExoPlayer, a text file the app draws itself, not the main one. */
internal fun PlayerRuntimeController.canBeSecondSubtitle(subtitle: Subtitle): Boolean =
    !isUsingMpvEngine() &&
        canAttachAddonSubtitleViaSidecar(subtitle) &&
        _uiState.value.selectedAddonSubtitle?.let(::addonSubtitleKey) != addonSubtitleKey(subtitle)

/** The viewer picked [subtitle] as the second one, or Off (null). */
internal fun PlayerRuntimeController.pickSecondSubtitle(subtitle: Subtitle?) {
    if (subtitle != null && !canBeSecondSubtitle(subtitle)) return
    chooseSecondSubtitle(
        subtitle?.let {
            RememberedSecondSubtitle(PlayerSubtitleUtils.normalizeLanguageCode(it.lang), it.id, it.addonName, it.isFromPhone)
        }
    )
    // OK again on the one that shows: nothing to load. A failed download has no key left, so it tries again.
    if (subtitle != null && secondSidecar.key == addonSubtitleKey(subtitle)) return
    showSecondSubtitle(subtitle)
}

private fun PlayerRuntimeController.chooseSecondSubtitle(choice: RememberedSecondSubtitle?) {
    // A record not read yet may hold one: Off must outrank it.
    val known = contentId?.let(trackSelection::isPreferenceLoaded) ?: true
    if (trackSelection.secondSubtitle == null && choice == null && known) return
    trackSelection.secondSubtitlePicked(choice)
    persistTrackPreference()
}

/** Follows what decides which file the second one is: the addon list, the phone's file, the main subtitle and the engine. */
internal fun PlayerRuntimeController.observeSecondSubtitle() {
    scope.launch {
        _uiState.distinctUntilChanged { old, new ->
            old.selectedAddonSubtitle == new.selectedAddonSubtitle &&
                old.addonSubtitles == new.addonSubtitles &&
                old.phoneSubtitle == new.phoneSubtitle &&
                old.isLoadingAddonSubtitles == new.isLoadingAddonSubtitles &&
                old.internalPlayerEngine == new.internalPlayerEngine
        }.collect { updateSecondSubtitle() }
    }
}

/** Shows what the title's choice names here, or nothing; what already shows stays while it can. */
internal fun PlayerRuntimeController.updateSecondSubtitle() {
    val current = _uiState.value.secondSubtitle
    val choice = trackSelection.secondSubtitle
    val wanted = when {
        choice == null || isUsingMpvEngine() -> null
        current != null && canBeSecondSubtitle(current) -> current
        else -> secondSubtitleFor(choice)
    }
    if (wanted != current) showSecondSubtitle(wanted)
}

/** [subtitle] is the second one: the file on screen, or where none shows (mpv) the one the choice names. */
internal fun PlayerRuntimeController.isSecondSubtitle(subtitle: Subtitle): Boolean {
    val shown = _uiState.value.secondSubtitle ?: return trackSelection.secondSubtitle?.names(subtitle) == true
    return addonSubtitleKey(shown) == addonSubtitleKey(subtitle)
}

/** The same file, else, once the whole list is here, another in its language. */
private fun PlayerRuntimeController.secondSubtitleFor(choice: RememberedSecondSubtitle): Subtitle? {
    val state = _uiState.value
    if (choice.phone) return state.phoneSubtitle?.takeIf(::canBeSecondSubtitle)
    val eligible = state.addonSubtitles.filter(::canBeSecondSubtitle)
    val same = eligible.firstOrNull(choice::names)
    if (same != null || state.isLoadingAddonSubtitles) return same
    val playingFileName = currentFilename?.takeIf { it.isNotBlank() } ?: state.currentStreamName
    return pickAddonSubtitleForLanguage(eligible, choice.language, playingFileName) { true }
}

/** [kept]: its cues from before, shown without a download. */
private fun PlayerRuntimeController.showSecondSubtitle(subtitle: Subtitle?, kept: KeptSubtitle.Addon? = null) {
    if (subtitle == null) {
        stopSidecarAddonSubtitle(sidecar = secondSidecar)
    } else {
        startSidecarAddonSubtitle(subtitle, kept = kept, sidecar = secondSidecar)
    }
    _uiState.update { it.copy(secondSubtitle = subtitle) }
}

/** Nothing on screen any more on this stream; the choice stays. */
internal fun PlayerRuntimeController.stopSecondSubtitle() = showSecondSubtitle(null)

/** The second one goes off with the main one; [secondSubtitleToKeep] has it for the hold that brings both back. */
internal fun PlayerRuntimeController.turnSecondSubtitleOff() {
    chooseSecondSubtitle(null)
    showSecondSubtitle(null)
}

internal fun PlayerRuntimeController.secondSubtitleToKeep(): KeptSecondSubtitle? {
    val choice = trackSelection.secondSubtitle ?: return null
    val shown = _uiState.value.secondSubtitle?.let { subtitle ->
        KeptSubtitle.Addon(
            subtitle = subtitle,
            streamUrl = currentStreamUrl,
            autoSynced = false,
            cues = if (secondSidecar.key == addonSubtitleKey(subtitle)) secondSidecar.timedCues else emptyList()
        )
    }
    return KeptSecondSubtitle(choice, shown)
}

/** After the main one is back on. */
internal fun PlayerRuntimeController.restoreKeptSecondSubtitle() {
    val kept = trackSelection.keptSecondSubtitle ?: return
    chooseSecondSubtitle(kept.choice)
    val shown = kept.shown?.takeIf { it.streamUrl == currentStreamUrl && canBeSecondSubtitle(it.subtitle) }
    if (shown == null) {
        updateSecondSubtitle()
    } else {
        showSecondSubtitle(shown.subtitle, shown.takeIf { it.cues.isNotEmpty() })
    }
}

/** Only ever beside a main subtitle, and one a rewind shows for a moment comes alone (its own language is what helps). */
internal fun PlayerRuntimeController.secondSubtitleMayDraw(): Boolean = subtitleSelected() && !rewindSubtitleSelected()

/** These cues as one centred block from the top edge of their view, wherever the file places them. */
internal fun List<Cue>.asTopBlock(): List<Cue> {
    val texts = mapNotNull { it.text }.filter { it.isNotBlank() }
    if (texts.isEmpty()) return emptyList()
    val text = texts.singleOrNull() ?: SpannableStringBuilder().apply {
        texts.forEachIndexed { index, line ->
            if (index > 0) append('\n')
            append(line)
        }
    }
    return listOf(
        Cue.Builder()
            .setText(text)
            .setLine(0f, Cue.LINE_TYPE_FRACTION)
            .setLineAnchor(Cue.ANCHOR_TYPE_START)
            .build()
    )
}
