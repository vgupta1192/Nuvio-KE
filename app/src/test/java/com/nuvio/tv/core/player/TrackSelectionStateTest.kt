package com.nuvio.tv.core.player

import com.nuvio.tv.core.player.PlayerRuntimeController.PendingEngineSwitchTrackPreference
import com.nuvio.tv.core.player.PlayerRuntimeController.RememberedSubtitleSelection
import com.nuvio.tv.core.player.PlayerRuntimeController.RememberedTrackSelection
import com.nuvio.tv.core.player.PlayerRuntimeController.TrackPreference
import com.nuvio.tv.data.local.InternalPlayerEngine
import com.nuvio.tv.domain.model.Subtitle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Spec 21 P6: the track-selection holder's named transitions and restore begin/finish. */
class TrackSelectionStateTest {

    private val url = "https://cdn.example/title.mkv"
    private val content = "tt0000001"
    private val english = RememberedTrackSelection(language = "eng", name = "TrueHD 7.1", trackId = "1:1")
    private val french = RememberedTrackSelection(language = "fre", name = "AC3 5.1", trackId = "1:2")
    private val subtitle = RememberedSubtitleSelection.Internal(RememberedTrackSelection(language = "eng", name = "English"))
    private val addon = Subtitle(id = "os-1", url = "https://subs.example/1.srt", lang = "en", addonName = "OpenSubtitles", addonLogo = null)

    private fun carry(streamUrl: String = url, preference: TrackPreference = TrackPreference(audio = french)) =
        PendingEngineSwitchTrackPreference(streamUrl, preference, InternalPlayerEngine.EXOPLAYER)

    private fun TrackSelectionState.withRestoreLatches() = apply {
        subtitleDisabledByPersistedPreference = true
        subtitleAddonRestoredByPersistedPreference = true
        pendingRestoredAddonSubtitle = addon
    }

    private fun TrackSelectionState.assertRestoreLatchesCleared() {
        assertFalse(subtitleDisabledByPersistedPreference)
        assertFalse(subtitleAddonRestoredByPersistedPreference)
        assertNull(pendingRestoredAddonSubtitle)
    }

    @Test
    fun `a loaded preference is kept by content and only a start makes it pending`() {
        val state = TrackSelectionState()
        val loaded = TrackPreference(audio = english, subtitle = subtitle)
        assertFalse(state.isPreferenceLoaded(content))
        state.preferenceLoaded(content, loaded)
        assertNull(state.persistedTrackPreference)
        assertEquals(content to loaded, state.loadedTrackPreference)

        state.playerStarting(url, content)
        assertEquals(loaded, state.persistedTrackPreference)

        val empty = TrackSelectionState()
        empty.preferenceLoaded(content, null)
        empty.playerStarting(url, content)
        assertTrue("an empty record counts as read", empty.isPreferenceLoaded(content))
        assertNull(empty.persistedTrackPreference)
    }

    @Test
    fun `a start takes the carry along under its new url and gives it the choice not applied yet`() {
        val state = TrackSelectionState()
        state.preferenceLoaded(content, TrackPreference(audio = english, subtitle = subtitle))
        state.pendingEngineSwitchTrackPreference = carry(preference = TrackPreference(audio = french, subtitle = subtitle))
        repeat(2) {
            state.playerStarting("https://other/x.mkv", content)
            assertEquals(
                "what played stands over the saved audio it could not match",
                carry("https://other/x.mkv", TrackPreference(audio = french, subtitle = subtitle)),
                state.pendingEngineSwitchTrackPreference
            )
            assertNull(state.persistedTrackPreference)
        }

        state.pendingEngineSwitchTrackPreference = carry()
        state.persistedTrackPreference = TrackPreference(audio = english)
        repeat(2) {
            state.playerStarting(url, content)
            assertEquals(carry(preference = TrackPreference(audio = english)), state.pendingEngineSwitchTrackPreference)
            assertEquals(TrackPreference(subtitle = subtitle), state.persistedTrackPreference)
        }
    }

    @Test
    fun `a pick before the tracks are listed stays pending and leaves the other half`() {
        val off = RememberedSubtitleSelection.Disabled
        for (carried in listOf(false, true)) {
            val state = TrackSelectionState()
            state.preferenceLoaded(content, TrackPreference(audio = english, subtitle = subtitle))
            if (carried) state.pendingEngineSwitchTrackPreference = carry(preference = TrackPreference(english, subtitle))
            state.playerStarting(url, content)

            state.explicitSubtitlePicked(off, url, content)
            state.explicitAudioPicked(french, content)

            val source = state.beginRestore(url)!!
            assertEquals("carried=$carried", french, source.preference.audio)
            val pendingSubtitle = (state.subtitleBehindCarry(source) ?: source).preference.subtitle
            assertEquals("carried=$carried", off, pendingSubtitle)
            assertEquals(TrackPreference(french, off), state.preferenceForPersistence(content))
        }
    }

    @Test
    fun `a second capture completes the carry and never replaces what it still holds`() {
        val state = TrackSelectionState()
        state.pendingEngineSwitchTrackPreference = carry(preference = TrackPreference(subtitle = subtitle))
        val played = TrackPreference(french, RememberedSubtitleSelection.Internal(RememberedTrackSelection("spa", "Spanish")))
        state.carrySeeded(carry(preference = played))
        assertEquals(TrackPreference(french, subtitle), state.pendingEngineSwitchTrackPreference?.preference)

        // The next player has not listed its tracks: what it reports is its own pick.
        state.playerStarting(url, content)
        state.pendingEngineSwitchTrackPreference = carry(preference = TrackPreference(subtitle = subtitle))
        state.carrySeeded(carry(preference = played))
        assertEquals(TrackPreference(subtitle = subtitle), state.pendingEngineSwitchTrackPreference?.preference)
    }

    @Test
    fun `an AutoSync swap becomes the choice only over none or an addon one in its language`() {
        val swap = RememberedSubtitleSelection.Addon(addon.id, addon.url, "en", addon.addonName)
        fun after(chosen: RememberedSubtitleSelection?): Pair<Boolean, TrackSelectionState> {
            val state = TrackSelectionState()
            state.preferenceLoaded(content, TrackPreference(subtitle = chosen))
            state.playerStarting(url, content)
            return state.autoSyncSwapBecomesChoice(swap) to state
        }
        assertTrue(after(null).first)
        assertTrue(after(swap.copy(id = "os-2")).first)
        assertFalse("record not read", TrackSelectionState().autoSyncSwapBecomesChoice(swap))

        val (arabicReplaced, arabic) = after(swap.copy(language = "ar"))
        assertFalse(arabicReplaced)
        assertNull("nothing left to undo the swap", arabic.persistedTrackPreference)
        assertFalse(arabic.subtitleChoiceRestored)

        val (builtInReplaced, builtIn) = after(subtitle)
        assertFalse(builtInReplaced)
        assertTrue("stands in for the built-in choice", builtIn.subtitleChoiceRestored)
        assertEquals(subtitle, builtIn.preferenceForPersistence(content).subtitle)
    }

    @Test
    fun `explicit audio pick keeps the subtitle base and clears carry and persisted`() {
        val state = TrackSelectionState()
        state.preferenceLoaded(content, TrackPreference(audio = english, subtitle = subtitle))
        state.persistedTrackPreference = TrackPreference(audio = null, subtitle = null) // trimmed by a restore
        state.pendingEngineSwitchTrackPreference = carry()

        state.explicitAudioPicked(french, content)

        assertEquals(TrackPreference(audio = french, subtitle = subtitle), state.rememberedTrackPreference)
        assertNull(state.persistedTrackPreference)
        assertNull(state.pendingEngineSwitchTrackPreference)
        // The base is read before persisted is cleared: a subtitle held only by persisted survives.
        val untrimmed = TrackSelectionState()
        untrimmed.persistedTrackPreference = TrackPreference(audio = english, subtitle = subtitle)
        untrimmed.explicitAudioPicked(french, content)
        assertEquals(TrackPreference(audio = french, subtitle = subtitle), untrimmed.rememberedTrackPreference)
        // Another title's loaded copy is not a base.
        val other = TrackSelectionState()
        other.preferenceLoaded("tt999", TrackPreference(subtitle = subtitle))
        other.persistedTrackPreference = null
        other.explicitAudioPicked(french, content)
        assertEquals(TrackPreference(audio = french), other.rememberedTrackPreference)
    }

    @Test
    fun `explicit subtitle pick pins it for an engine switch and clears the restore latches`() {
        val state = TrackSelectionState().withRestoreLatches()
        state.persistedTrackPreference = TrackPreference(audio = english)
        state.pendingEngineSwitchTrackPreference = carry()

        state.explicitSubtitlePicked(RememberedSubtitleSelection.Disabled, url, content)

        assertTrue(state.isUserExplicitSubtitleSelection)
        assertNull(state.persistedTrackPreference)
        assertNull(state.pendingEngineSwitchTrackPreference)
        state.assertRestoreLatchesCleared()
        assertEquals(url, state.explicitSubtitleSelectionForEngineSwitch?.streamUrl)
        assertEquals(RememberedSubtitleSelection.Disabled, state.explicitSubtitleSelectionForEngineSwitch?.selection)
        assertEquals(state.explicitSubtitleSelectionForEngineSwitch, state.effectiveSubtitleSelectionForEngineSwitch)
        // Base read before persisted was cleared: the audio survives.
        assertEquals(TrackPreference(audio = english, subtitle = RememberedSubtitleSelection.Disabled), state.rememberedTrackPreference)
    }

    @Test
    fun `engine switch capture sets the carry and clears the restore latches`() {
        val state = TrackSelectionState().withRestoreLatches()
        state.engineSwitchCaptured(carry())
        assertEquals(carry(), state.pendingEngineSwitchTrackPreference)
        state.assertRestoreLatchesCleared()

        state.engineSwitchCaptured(null)
        assertEquals("an empty capture keeps what was not applied yet", carry(), state.pendingEngineSwitchTrackPreference)
    }

    @Test
    fun `restore drops a stale carry and writes what is left back to its channel`() {
        val state = TrackSelectionState()
        state.persistedTrackPreference = TrackPreference(audio = english, subtitle = subtitle)
        state.pendingEngineSwitchTrackPreference = carry(streamUrl = "https://other/x.mkv")

        val persistedSource = state.beginRestore(url)!!
        assertNull("stale carry dropped", state.pendingEngineSwitchTrackPreference)
        assertEquals(TrackSelectionResolver.Channel.PERSISTED, persistedSource.channel)
        state.finishRestore(persistedSource, TrackPreference(subtitle = subtitle), url, InternalPlayerEngine.MVP_PLAYER)
        assertEquals(TrackPreference(subtitle = subtitle), state.persistedTrackPreference)
        assertNull(state.pendingEngineSwitchTrackPreference)

        state.pendingEngineSwitchTrackPreference = carry()
        val carrySource = state.beginRestore(url)!!
        assertEquals("a carry for this URL is kept", carry(), state.pendingEngineSwitchTrackPreference)
        assertEquals(TrackSelectionResolver.Channel.ENGINE_SWITCH_CARRY, carrySource.channel)
        state.finishRestore(carrySource, TrackPreference(audio = french), url, InternalPlayerEngine.MVP_PLAYER)
        assertEquals(
            "carry keeps its source engine",
            PendingEngineSwitchTrackPreference(url, TrackPreference(audio = french), InternalPlayerEngine.EXOPLAYER),
            state.pendingEngineSwitchTrackPreference
        )
        assertEquals("persisted untouched by a carry restore", TrackPreference(subtitle = subtitle), state.persistedTrackPreference)

        state.finishRestore(carrySource, null, url, InternalPlayerEngine.MVP_PLAYER)
        assertNull(state.pendingEngineSwitchTrackPreference)

        val empty = TrackSelectionState()
        assertNull(empty.beginRestore(url))
    }

    @Test
    fun `the subtitle restored behind a carry leaves a saved audio choice pending`() {
        val off = RememberedSubtitleSelection.Disabled
        for (remaining in listOf(null, TrackPreference(subtitle = off))) {
            val state = TrackSelectionState()
            state.persistedTrackPreference = TrackPreference(audio = english, subtitle = off)
            state.carrySeeded(carry()) // captured before the player reported the saved audio
            val source = state.beginRestore(url)!!
            val behind = state.subtitleBehindCarry(source)!!

            state.finishRestore(source, null, url, InternalPlayerEngine.MVP_PLAYER)
            state.finishRestore(behind, remaining, url, InternalPlayerEngine.MVP_PLAYER)

            assertEquals(TrackPreference(audio = english, subtitle = remaining?.subtitle), state.persistedTrackPreference)
            val next = state.beginRestore(url)!!
            assertEquals(TrackSelectionResolver.Channel.PERSISTED, next.channel)
            state.finishRestore(next, null, url, InternalPlayerEngine.MVP_PLAYER)
            assertNull("applied audio does not come back", state.persistedTrackPreference)
        }
    }

    @Test
    fun `new stream re-arms the lossless default and keeps the content-scoped audio latch`() {
        val state = TrackSelectionState().withRestoreLatches()
        state.losslessAudioDefaultAppliedForStream = true
        state.persistedAudioPreferenceSeenForStream = true
        state.persistedTrackPreference = TrackPreference(audio = english)
        state.pendingEngineSwitchTrackPreference = carry()

        state.newStream()

        assertNull("the carry goes with the old stream", state.pendingEngineSwitchTrackPreference)

        assertFalse(state.losslessAudioDefaultAppliedForStream)
        assertTrue(state.persistedAudioPreferenceSeenForStream)
        assertEquals(TrackPreference(audio = english), state.persistedTrackPreference)
        state.assertRestoreLatchesCleared()
    }

    @Test
    fun `new content drops the persisted choice and the audio-seen latch only`() {
        val state = TrackSelectionState()
        state.persistedTrackPreference = TrackPreference(audio = english)
        state.persistedAudioPreferenceSeenForStream = true
        state.rememberedTrackPreference = TrackPreference(subtitle = subtitle)

        state.newContent()

        assertNull(state.persistedTrackPreference)
        assertFalse(state.persistedAudioPreferenceSeenForStream)
        assertEquals(TrackPreference(subtitle = subtitle), state.rememberedTrackPreference)
    }

    @Test
    fun `episode switch keeps subtitles off only when the remembered pick is off`() {
        for (remembered in listOf(RememberedSubtitleSelection.Disabled, subtitle, null)) {
            val state = TrackSelectionState().withRestoreLatches()
            state.isUserExplicitSubtitleSelection = true
            state.autoSubtitleSelected = !(remembered == RememberedSubtitleSelection.Disabled)
            state.rememberedTrackPreference = TrackPreference(subtitle = remembered)

            state.episodeSwitchSubtitlesReset()

            val off = remembered == RememberedSubtitleSelection.Disabled
            assertEquals("$remembered", off, state.autoSubtitleSelected)
            assertEquals("$remembered", off, state.subtitleDisabledByPersistedPreference)
            assertFalse(state.isUserExplicitSubtitleSelection)
            assertFalse(state.subtitleAddonRestoredByPersistedPreference)
            assertNull(state.pendingRestoredAddonSubtitle)
            assertEquals("remembered carries unchanged", TrackPreference(subtitle = remembered), state.rememberedTrackPreference)
        }
    }

    @Test
    fun `stream start holds the auto pick off only for a persisted off or addon restore`() {
        fun after(disabled: Boolean, restored: Boolean): TrackSelectionState = TrackSelectionState().apply {
            subtitleDisabledByPersistedPreference = disabled
            subtitleAddonRestoredByPersistedPreference = restored
            autoSubtitleSelected = !(disabled || restored)
            isUserExplicitSubtitleSelection = true
            explicitSubtitleSelectionForEngineSwitch =
                PlayerRuntimeController.ExplicitSubtitleSelectionForEngineSwitch(url, subtitle)
            effectiveSubtitleSelectionForEngineSwitch = explicitSubtitleSelectionForEngineSwitch
            streamStartSubtitlesReset()
        }
        assertFalse(after(disabled = false, restored = false).autoSubtitleSelected)
        assertTrue(after(disabled = true, restored = false).autoSubtitleSelected)
        assertTrue(after(disabled = false, restored = true).autoSubtitleSelected)
        val reset = after(disabled = true, restored = true)
        assertFalse(reset.isUserExplicitSubtitleSelection)
        assertNull(reset.explicitSubtitleSelectionForEngineSwitch)
        assertNull(reset.effectiveSubtitleSelectionForEngineSwitch)
    }

    @Test
    fun `default audio blocked reads all four channels`() {
        val state = TrackSelectionState()
        assertFalse(state.defaultAudioBlocked())
        state.pendingEngineSwitchTrackPreference = carry(preference = TrackPreference(subtitle = subtitle))
        assertFalse("subtitle-only carry protects nothing", state.defaultAudioBlocked())
        state.pendingEngineSwitchTrackPreference = carry()
        assertTrue(state.defaultAudioBlocked())
        state.pendingEngineSwitchTrackPreference = null
        state.persistedAudioPreferenceSeenForStream = true
        assertTrue(state.defaultAudioBlocked())
        state.persistedAudioPreferenceSeenForStream = false
        state.rememberedTrackPreference = TrackPreference(audio = english)
        assertTrue(state.defaultAudioBlocked())
        state.rememberedTrackPreference = null
        state.persistedTrackPreference = TrackPreference(audio = english)
        assertTrue(state.defaultAudioBlocked())
    }
}
