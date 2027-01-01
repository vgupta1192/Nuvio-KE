package com.nuvio.tv.core.player

import com.nuvio.tv.core.player.PlayerRuntimeController.ExplicitSubtitleSelectionForEngineSwitch
import com.nuvio.tv.core.player.PlayerRuntimeController.PendingEngineSwitchTrackPreference
import com.nuvio.tv.core.player.PlayerRuntimeController.RememberedSubtitleSelection
import com.nuvio.tv.core.player.PlayerRuntimeController.RememberedTrackSelection
import com.nuvio.tv.core.player.PlayerRuntimeController.TrackPreference
import com.nuvio.tv.data.local.InternalPlayerEngine
import com.nuvio.tv.domain.model.Subtitle
import kotlinx.coroutines.Job

/**
 * The player's track-selection state (Spec 21 P6 / 11/S1b): the preference channels the restore
 * reads ([TrackSelectionResolver]) and the latches that gate the restore, the lossless audio
 * default and the auto subtitle pick. Writes that move several fields together go through the
 * named transitions below, with two direct exceptions: single-latch writes on the auto-pick paths,
 * and the per-step latches the restore executor (`applyPersistedTrackPreference`) sets for each
 * [TrackSelectionResolver] step. Main thread only, like the controller that owns it.
 */
internal class TrackSelectionState {

    // Preference channels.
    /** This session's explicit pick (audio and/or subtitle); saved for the title. */
    var rememberedTrackPreference: TrackPreference? = null
    /** The title's choice still to be restored: every player start fills it ([playerStarting]), the restore trims it. */
    var persistedTrackPreference: TrackPreference? = null
    /** The saved choice as read for a content id, empty when nothing is saved; null until a read has succeeded. */
    var loadedTrackPreference: Pair<String, TrackPreference>? = null
    /** Engine-switch / same-stream-rebuild carry; outranks [persistedTrackPreference] for its URL. */
    var pendingEngineSwitchTrackPreference: PendingEngineSwitchTrackPreference? = null
    var explicitSubtitleSelectionForEngineSwitch: ExplicitSubtitleSelectionForEngineSwitch? = null
    var effectiveSubtitleSelectionForEngineSwitch: ExplicitSubtitleSelectionForEngineSwitch? = null

    /** What was on when the viewer turned subtitles off in this title; memory only (Spec 222 X3-08). */
    var keptSubtitle: KeptSubtitle? = null

    /** The second subtitle that was on with [keptSubtitle] (Spec 222 X3-11). */
    var keptSecondSubtitle: KeptSecondSubtitle? = null

    /** The title's second subtitle, null for none: this session's pick, else the saved one (Spec 222 X3-11). */
    var secondSubtitle: RememberedSecondSubtitle? = null
        private set
    private var secondSubtitlePicked = false

    /** A phone file exists for the video that plays: without one, a remembered [RememberedSubtitleSelection.Phone] is no choice. */
    var phoneSubtitleHere = false

    /** The subtitle a rewind shows for a moment; never a choice (Spec 222 X3-06). */
    val rewindSubtitles = RewindSubtitles()

    // Latches.
    var autoSubtitleSelected: Boolean = false
    var isUserExplicitSubtitleSelection: Boolean = false
    var subtitleDisabledByPersistedPreference: Boolean = false
    var subtitleAddonRestoredByPersistedPreference: Boolean = false
    var pendingRestoredAddonSubtitle: Subtitle? = null
    /**
     * A restore put the title's chosen subtitle (or off) back, or is waiting for its addon list: the auto pick
     * must not swap it for the preferred language (216/L4-01). False for a carry of an automatic pick.
     */
    var subtitleChoiceRestored: Boolean = false
    /** The subtitle delay not saved yet: a held key is still stepping it (216/L4-12). */
    var unsavedSubtitleDelay: UnsavedSubtitleDelay? = null
    /** The wait on [unsavedSubtitleDelay], then its save; a load of the saved delay joins it first. */
    var subtitleDelaySaveJob: Job? = null
    /** The video whose saved subtitle delay has been read. */
    var subtitleDelayLoadedFor: String? = null
    /** From a player start until its first non-empty track list: nothing has been restored on this player yet. */
    var awaitingTracks: Boolean = false
    /**
     * Task 3.9: the lossless audio default runs at most once per stream, and only when
     * no remembered/persisted/carry-over audio preference was seen for it.
     */
    var losslessAudioDefaultAppliedForStream: Boolean = false
    /** Content-scoped despite the name: a source switch keeps it, an episode switch resets it. */
    var persistedAudioPreferenceSeenForStream: Boolean = false

    /** The saved choice was read for [contentId]. Only a player start makes it pending ([playerStarting]). */
    fun preferenceLoaded(contentId: String, loaded: TrackPreference?, second: RememberedSecondSubtitle? = null) {
        loadedTrackPreference = contentId to (loaded ?: TrackPreference())
        if (!secondSubtitlePicked) secondSubtitle = second
    }

    /** The viewer picked the second subtitle, or turned it off (null). */
    fun secondSubtitlePicked(choice: RememberedSecondSubtitle?) {
        secondSubtitlePicked = true
        secondSubtitle = choice
    }

    fun isPreferenceLoaded(contentId: String): Boolean = loadedTrackPreference?.first == contentId

    /**
     * Every player start, on [streamUrl]: the title's choice is pending again, whatever the last player had applied, and
     * the carry (what that player played) belongs to this start, also when the stream reopened under a new URL. A
     * superseded start runs it again, with the same result.
     */
    fun playerStarting(streamUrl: String, contentId: String?) {
        val chosen = preferenceForPersistence(contentId).let { it.copy(subtitle = it.subtitle.takeIf(::existsHere)) }
        val carry = pendingEngineSwitchTrackPreference
        if (carry == null) {
            persistedTrackPreference = chosen.orNullIfEmpty()
        } else {
            // The restore reads the audio from the carry only, so a choice not applied yet moves into it.
            val audio = persistedTrackPreference?.audio ?: carry.preference.audio ?: chosen.audio
            pendingEngineSwitchTrackPreference =
                carry.copy(streamUrl = streamUrl, preference = carry.preference.copy(audio = audio))
            persistedTrackPreference =
                TrackPreference(subtitle = chosen.subtitle.takeIf { carry.preference.subtitle == null }).orNullIfEmpty()
        }
        awaitingTracks = true
        rewindSubtitles.reset()
        // A new mpv core numbers its tracks anew.
        keptSubtitle = (keptSubtitle as? KeptSubtitle.Addon)?.copy(mpvTrackId = null) ?: keptSubtitle
    }

    /** What gets saved for the title (see [trackPreferenceForPersistence]). */
    fun preferenceForPersistence(contentId: String?): TrackPreference = trackPreferenceForPersistence(
        remembered = rememberedTrackPreference,
        pending = persistedTrackPreference,
        loaded = loadedTrackPreference?.takeIf { it.first == contentId }?.second
    )

    /**
     * The user picked an audio track: it becomes the remembered pick and outranks both channels. A player that has not
     * listed its tracks cannot take it yet: it then replaces the audio still to be restored.
     */
    fun explicitAudioPicked(audio: RememberedTrackSelection, contentId: String?) {
        val base = preferenceForPersistence(contentId)
        rememberedTrackPreference = base.copy(audio = audio)
        if (awaitingTracks) {
            val carry = pendingEngineSwitchTrackPreference
            if (carry != null) {
                pendingEngineSwitchTrackPreference = carry.copy(preference = carry.preference.copy(audio = audio))
            } else {
                persistedTrackPreference = (persistedTrackPreference ?: TrackPreference()).copy(audio = audio)
            }
            return
        }
        // An addon subtitle still waiting for its list goes on waiting (216/O1).
        val stillWaiting = base.subtitle.takeIf { waitingAddonSubtitle() != null && it is RememberedSubtitleSelection.Addon }
        pendingEngineSwitchTrackPreference = null
        persistedTrackPreference = stillWaiting?.let { TrackPreference(subtitle = it) }
    }

    /**
     * The user picked a subtitle (or turned them off): clears the persisted/restored latches, pins
     * it across an engine switch on [streamUrl] and remembers it. The base preference is read
     * before the persisted one is cleared. Before the player lists its tracks the pick also stays
     * pending, and the audio still to be restored is left alone.
     */
    fun explicitSubtitlePicked(selection: RememberedSubtitleSelection, streamUrl: String, contentId: String?) {
        val base = preferenceForPersistence(contentId)
        rewindSubtitles.reset()
        isUserExplicitSubtitleSelection = true
        if (awaitingTracks) {
            pendingEngineSwitchTrackPreference = pendingEngineSwitchTrackPreference?.withoutSubtitle()
            persistedTrackPreference = (persistedTrackPreference ?: TrackPreference()).copy(subtitle = selection)
        } else {
            pendingEngineSwitchTrackPreference = null
            persistedTrackPreference = null
        }
        clearRestoreLatches()
        val pinned = ExplicitSubtitleSelectionForEngineSwitch(streamUrl = streamUrl, selection = selection)
        explicitSubtitleSelectionForEngineSwitch = pinned
        effectiveSubtitleSelectionForEngineSwitch = pinned
        rememberedTrackPreference = base.copy(subtitle = selection)
    }

    /** A manual or startup engine switch captured the effective selections ([carry] null: nothing to carry). */
    fun engineSwitchCaptured(carry: PendingEngineSwitchTrackPreference?) {
        carrySeeded(carry)
        clearRestoreLatches()
    }

    /**
     * AutoSync put [swap] in place of the addon subtitle that was playing. True when it may be remembered as the title's
     * choice: nothing is chosen, or an addon subtitle in the same language is. Any other choice stands, and false says
     * the swap only ended what was still to be restored, so no restore undoes it on this source.
     */
    fun autoSyncSwapBecomesChoice(swap: RememberedSubtitleSelection.Addon): Boolean {
        val inChosenLanguage = isChosenSubtitle(swap)
        val becomesChoice = when (storedSubtitle()) {
            null -> loadedTrackPreference != null // before the record is read, "nothing chosen" is not known
            is RememberedSubtitleSelection.Addon -> inChosenLanguage
            is RememberedSubtitleSelection.Internal,
            RememberedSubtitleSelection.Disabled,
            RememberedSubtitleSelection.Phone -> false // also without a file here: another episode has one
        }
        if (becomesChoice) return true
        dropPendingSubtitle()
        clearRestoreLatches()
        // It stands in for a built-in choice of its language: the auto pick must not trade it for the preferred one.
        subtitleChoiceRestored = inChosenLanguage
        return false
    }

    /**
     * Fills the carry channel with [capture] (what plays now), but what the channel still holds was not applied yet and
     * wins, and the title's own subtitle choice wins over both (216/D10): what plays can be a track nobody chose, and an
     * engine capture can name one that is not even playing. Off or an addon subtitle is restored itself; for a built-in
     * choice the track playing is kept only in the same language. Without a choice, what plays is carried.
     */
    fun carrySeeded(capture: PendingEngineSwitchTrackPreference?) {
        val held = pendingEngineSwitchTrackPreference
        // Before the first restore the player shows only its own picks.
        val playing = capture.takeUnless { awaitingTracks }
        val carry = if (held == null || playing == null) {
            held ?: playing
        } else {
            playing.copy(
                preference = TrackPreference(
                    audio = held.preference.audio ?: playing.preference.audio,
                    subtitle = held.preference.subtitle ?: playing.preference.subtitle
                ),
                // The subtitle's index hints count in the engine that captured it.
                sourceEngine = if (held.preference.subtitle != null) held.sourceEngine else playing.sourceEngine
            )
        }
        val chosen = chosenSubtitle()
        val carried = carry?.preference?.subtitle
        val playingStands = chosen == null ||
            (chosen is RememberedSubtitleSelection.Internal && carried != null && isChosenSubtitle(carried))
        val waitsForList = persistedTrackPreference?.subtitle is RememberedSubtitleSelection.Addon
        when {
            playingStands -> pendingEngineSwitchTrackPreference = carry
            // An addon subtitle already in place is carried, so AutoSync only checks it (Spec 108).
            (chosen is RememberedSubtitleSelection.Addon || chosen == RememberedSubtitleSelection.Phone) &&
                carry != null && !waitsForList ->
                pendingEngineSwitchTrackPreference = carry.copy(preference = carry.preference.copy(subtitle = chosen))
            else -> {
                pendingEngineSwitchTrackPreference = carry?.withoutSubtitle()
                persistedTrackPreference = (persistedTrackPreference ?: TrackPreference()).copy(subtitle = chosen)
            }
        }
    }

    /** The title's own subtitle choice for this video: this session's pick, else the saved one. */
    private fun chosenSubtitle(): RememberedSubtitleSelection? = storedSubtitle().takeIf(::existsHere)

    private fun storedSubtitle(): RememberedSubtitleSelection? = trackPreferenceForPersistence(
        remembered = rememberedTrackPreference,
        pending = persistedTrackPreference,
        loaded = loadedTrackPreference?.second
    ).subtitle

    private fun existsHere(subtitle: RememberedSubtitleSelection?): Boolean =
        subtitle != RememberedSubtitleSelection.Phone || phoneSubtitleHere

    /** [selection] is the title's own choice: both off, both the phone's file, or the same language (216/O1). */
    fun isChosenSubtitle(selection: RememberedSubtitleSelection): Boolean {
        val chosen = chosenSubtitle() ?: return false
        if (listOf(chosen, selection).any { it == RememberedSubtitleSelection.Disabled || it == RememberedSubtitleSelection.Phone }) {
            return chosen == selection
        }
        return subtitleLanguageOf(chosen) == subtitleLanguageOf(selection)
    }

    /** The addon subtitle a restore still has to put back, waiting for its list. */
    private fun waitingAddonSubtitle(): RememberedSubtitleSelection.Addon? =
        (pendingEngineSwitchTrackPreference?.preference?.subtitle ?: persistedTrackPreference?.subtitle)
            as? RememberedSubtitleSelection.Addon

    /** The player has not listed its tracks yet, or the title's addon subtitle still waits for its list. */
    fun subtitleRestorePending(): Boolean = awaitingTracks || waitingAddonSubtitle() != null

    /**
     * The addon list finished loading and is empty: a remembered addon subtitle stops waiting for it and the auto pick
     * runs, as when the list holds no match. The saved choice stays saved ([loadedTrackPreference]). [pickLoading]: mpv
     * still loads the one picked by hand, so the auto pick stays off.
     */
    fun addonListEmpty(pickLoading: Boolean = false) {
        if (waitingAddonSubtitle() == null) return
        dropPendingSubtitle()
        autoSubtitleSelected = false
        if (!pickLoading) isUserExplicitSubtitleSelection = false
        clearRestoreLatches()
    }

    private fun dropPendingSubtitle() {
        pendingEngineSwitchTrackPreference = pendingEngineSwitchTrackPreference?.withoutSubtitle()
        persistedTrackPreference = persistedTrackPreference?.copy(subtitle = null)?.orNullIfEmpty()
    }

    /**
     * Start of a restore pass on [streamUrl]: drops a carry captured for another URL and returns the
     * channel to restore from, or null when there is nothing to restore.
     */
    fun beginRestore(streamUrl: String): TrackSelectionResolver.Source? {
        val resolution = TrackSelectionResolver.resolveSource(
            carry = pendingEngineSwitchTrackPreference,
            persisted = persistedTrackPreference,
            currentStreamUrl = streamUrl
        )
        if (resolution.dropStaleCarry) {
            pendingEngineSwitchTrackPreference = null
        }
        return resolution.source
    }

    /** After a carry that holds no subtitle: the title's choice still pending behind it, restored in the same pass. */
    fun subtitleBehindCarry(source: TrackSelectionResolver.Source): TrackSelectionResolver.Source? {
        if (source.channel != TrackSelectionResolver.Channel.ENGINE_SWITCH_CARRY || source.preference.subtitle != null) return null
        val subtitle = persistedTrackPreference?.subtitle ?: return null
        return TrackSelectionResolver.Source(
            channel = TrackSelectionResolver.Channel.PERSISTED,
            preference = TrackPreference(subtitle = subtitle),
            carrySourceEngine = null
        )
    }

    /** End of a restore pass: what stays pending goes back to the channel it came from. */
    fun finishRestore(
        source: TrackSelectionResolver.Source,
        remaining: TrackPreference?,
        streamUrl: String,
        currentEngine: InternalPlayerEngine
    ) {
        when (source.channel) {
            TrackSelectionResolver.Channel.ENGINE_SWITCH_CARRY ->
                pendingEngineSwitchTrackPreference = remaining?.let { preference ->
                    PendingEngineSwitchTrackPreference(
                        streamUrl = streamUrl,
                        preference = preference,
                        sourceEngine = source.carrySourceEngine ?: currentEngine
                    )
                }
            TrackSelectionResolver.Channel.PERSISTED -> {
                // The pass behind a carry held only the subtitle: a saved audio choice still pending stays.
                val audio = if (source.preference.audio == null) persistedTrackPreference?.audio else remaining?.audio
                persistedTrackPreference = TrackPreference(audio = audio, subtitle = remaining?.subtitle).orNullIfEmpty()
            }
        }
    }

    /** Whether the lossless audio default must stay off (see [TrackSelectionResolver.defaultAudioBlocked]). */
    fun defaultAudioBlocked(): Boolean = TrackSelectionResolver.defaultAudioBlocked(
        rememberedAudio = rememberedTrackPreference?.audio,
        persistedAudio = persistedTrackPreference?.audio,
        persistedAudioSeenForContent = persistedAudioPreferenceSeenForStream,
        carryAudio = pendingEngineSwitchTrackPreference?.preference?.audio
    )

    /**
     * Any in-player switch to a new stream (source or episode): the lossless default may run again
     * on the new file. [persistedAudioPreferenceSeenForStream] is content-scoped and kept: on a
     * same-content switch a persisted audio pick consumed on the old file still outranks the default.
     * The carry goes with the old stream, so one alive at a start always belongs to it ([playerStarting]).
     */
    fun newStream() {
        rewindSubtitles.reset()
        pendingEngineSwitchTrackPreference = null
        losslessAudioDefaultAppliedForStream = false
        clearRestoreLatches()
    }

    /** New content (episode switch): the persisted choice and the persisted-audio-seen latch reset. */
    fun newContent() {
        persistedTrackPreference = null
        persistedAudioPreferenceSeenForStream = false
        keptSubtitle = null
        keptSecondSubtitle = null
        phoneSubtitleHere = false
        // A phone file is this video's alone: the next episode has no second one then (Spec 222).
        if (secondSubtitle?.phone == true) secondSubtitle = null
    }

    /** The latches an Off holds the automatic pick back with; [releaseAutomaticPick] clears them. */
    class AutomaticPickLatches(
        val autoSelected: Boolean,
        val explicit: Boolean,
        val disabledByChoice: Boolean,
        val choiceRestored: Boolean
    )

    /** Lets the automatic pick run over an Off; [restoreLatches] puts the Off back when it takes nothing. */
    fun releaseAutomaticPick(): AutomaticPickLatches {
        val held = AutomaticPickLatches(
            autoSelected = autoSubtitleSelected,
            explicit = isUserExplicitSubtitleSelection,
            disabledByChoice = subtitleDisabledByPersistedPreference,
            choiceRestored = subtitleChoiceRestored
        )
        autoSubtitleSelected = false
        isUserExplicitSubtitleSelection = false
        subtitleDisabledByPersistedPreference = false
        subtitleChoiceRestored = false
        return held
    }

    fun restoreLatches(held: AutomaticPickLatches) {
        autoSubtitleSelected = held.autoSelected
        isUserExplicitSubtitleSelection = held.explicit
        subtitleDisabledByPersistedPreference = held.disabledByChoice
        subtitleChoiceRestored = held.choiceRestored
    }

    /**
     * Subtitles came back by the automatic pick: Off is no longer the title's choice, on any channel, and the next
     * episode picks for itself. True when it was one, so the caller saves the change.
     */
    fun offNoLongerChosen(): Boolean {
        val off = RememberedSubtitleSelection.Disabled
        val wasChosen = chosenSubtitle() == off
        fun TrackPreference.withoutOff() = if (subtitle == off) copy(subtitle = null) else this
        rememberedTrackPreference = rememberedTrackPreference?.withoutOff()?.orNullIfEmpty()
        persistedTrackPreference = persistedTrackPreference?.withoutOff()?.orNullIfEmpty()
        loadedTrackPreference = loadedTrackPreference?.let { (id, loaded) -> id to loaded.withoutOff() }
        if (pendingEngineSwitchTrackPreference?.preference?.subtitle == off) {
            pendingEngineSwitchTrackPreference = pendingEngineSwitchTrackPreference?.withoutSubtitle()
        }
        if (explicitSubtitleSelectionForEngineSwitch?.selection == off) explicitSubtitleSelectionForEngineSwitch = null
        if (effectiveSubtitleSelectionForEngineSwitch?.selection == off) effectiveSubtitleSelectionForEngineSwitch = null
        return wasChosen
    }

    /**
     * Subtitle latches for an episode switch: subtitles stay off when the user turned them off;
     * the remembered subtitle carries unchanged (Spec 21 P4).
     */
    fun episodeSwitchSubtitlesReset() {
        val keepDisabled = rememberedTrackPreference?.subtitle == RememberedSubtitleSelection.Disabled
        autoSubtitleSelected = keepDisabled
        isUserExplicitSubtitleSelection = false
        subtitleDisabledByPersistedPreference = keepDisabled
        subtitleChoiceRestored = keepDisabled
        subtitleAddonRestoredByPersistedPreference = false
        pendingRestoredAddonSubtitle = null
    }

    /**
     * Each player start (initializePlayer's stream-start subtitle prep): the auto pick stays held
     * off only by a persisted off or addon restore; explicit picks and their engine-switch pins drop.
     */
    fun streamStartSubtitlesReset() {
        autoSubtitleSelected = subtitleDisabledByPersistedPreference || subtitleAddonRestoredByPersistedPreference
        subtitleChoiceRestored = subtitleChoiceRestored && autoSubtitleSelected
        isUserExplicitSubtitleSelection = false
        explicitSubtitleSelectionForEngineSwitch = null
        effectiveSubtitleSelectionForEngineSwitch = null
    }

    private fun clearRestoreLatches() {
        subtitleDisabledByPersistedPreference = false
        subtitleAddonRestoredByPersistedPreference = false
        subtitleChoiceRestored = false
        pendingRestoredAddonSubtitle = null
    }
}

private fun TrackPreference.orNullIfEmpty(): TrackPreference? = takeUnless { it.audio == null && it.subtitle == null }

private fun PendingEngineSwitchTrackPreference.withoutSubtitle(): PendingEngineSwitchTrackPreference? =
    copy(preference = preference.copy(subtitle = null)).takeUnless { it.preference.audio == null }

/** The language of [selection], regional variant included; blank when it names none. */
private fun subtitleLanguageOf(selection: RememberedSubtitleSelection): String = when (selection) {
    RememberedSubtitleSelection.Disabled, RememberedSubtitleSelection.Phone -> ""
    is RememberedSubtitleSelection.Addon -> PlayerSubtitleUtils.normalizeLanguageCode(selection.language)
    is RememberedSubtitleSelection.Internal -> PlayerSubtitleUtils.detectTrackLanguageVariant(
        language = selection.track.language,
        name = selection.track.name,
        trackId = selection.track.trackId
    )
}.let { if (it == "und" || it == "unk") "" else it }

/** A subtitle delay and the video it was set on. */
internal data class UnsavedSubtitleDelay(val videoId: String, val delayMs: Int)
