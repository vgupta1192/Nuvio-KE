package com.nuvio.tv.core.player

import android.content.Context
import android.content.SharedPreferences
import com.nuvio.tv.MainDispatcherRule
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.data.local.PlayerSettings
import com.nuvio.tv.data.local.PlayerSettingsDataStore
import com.nuvio.tv.data.repository.SkipIntroRepository
import com.nuvio.tv.domain.repository.MetaRepository
import com.nuvio.tv.domain.repository.WatchProgressRepository
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

/**
 * Spec 158 D1 (E3): the external auto-play-next event names the profile that started the finished
 * episode, read at the start, so a profile picked since cannot pass as the one that started it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ExternalPlaybackTrackerStartedProfileTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule(UnconfinedTestDispatcher())

    private val pickedProfileId = MutableStateFlow<Int?>(2)
    private val watchProgressRepository = mockk<WatchProgressRepository>()
    private val metaRepository = mockk<MetaRepository>(relaxed = true)
    private val playerSettingsDataStore = mockk<PlayerSettingsDataStore>()
    private val prefs = MapPrefs()
    private val context = mockk<Context>(relaxed = true) {
        every { getSharedPreferences(any(), any()) } returns prefs
    }

    /** A tracker over the same saved prefs; a second one stands in for the process after a restart. */
    private fun newTracker() = ExternalPlaybackTracker(
        appContext = context,
        watchProgressRepository = watchProgressRepository,
        metaRepository = metaRepository,
        playerSettingsDataStore = playerSettingsDataStore,
        skipIntroRepository = mockk<SkipIntroRepository>(),
        torrentService = mockk(relaxed = true),
        watchCountDataStore = mockk(relaxed = true),
        profileManager = mockk<ProfileManager> { every { storedActiveProfileId } returns pickedProfileId }
    )

    private val tracker = newTracker()
    private val completed = ExternalPlayerResult(positionMs = 2_700_000L, durationMs = 2_700_000L, endedByUser = false)

    private val episode = ExternalPlaybackMetadata(
        contentId = "tt0000001", contentType = "series", contentName = "Series",
        poster = null, backdrop = null, logo = null, videoId = "tt0000001:1:1",
        season = 1, episode = 1, episodeTitle = null, year = null
    )

    init {
        every { watchProgressRepository.getProgress(any()) } returns flowOf(null)
        coEvery { watchProgressRepository.saveProgress(any(), any()) } just Runs
        every { playerSettingsDataStore.playerSettings } returns flowOf(mockk<PlayerSettings>(relaxed = true))
        // The background next-episode refresh never answers; the snapshot passed at start is used.
        every { metaRepository.getMetaFromAllAddons(any(), any(), any()) } returns flow { awaitCancellation() }
    }

    private fun start() = tracker.startTracking(
        episode,
        nextEpisodeSnapshot = ExternalNextEpisodeSnapshot(true, "tt0000001:1:2", 1, 2),
        autoNextEnabled = true
    )

    private fun finish(on: ExternalPlaybackTracker): ExternalAutoNextEpisode = runBlocking {
        on.onActivityResult(completed)
        withTimeout(5_000L) { on.autoPlayNext.first() }
    }

    private fun startAndFinish(): ExternalAutoNextEpisode {
        start()
        pickedProfileId.value = 3 // the picker chose another profile before the episode ended
        return finish(tracker)
    }

    @Test
    fun `event names the profile active when the episode started`() {
        val event = startAndFinish()
        assertEquals("tt0000001:1:2", event.nextVideoId)
        assertEquals(2, event.startedProfileId)
    }

    @Test
    fun `no profile loaded at start leaves the id unknown`() {
        pickedProfileId.value = null
        assertEquals(null, startAndFinish().startedProfileId)
    }

    @Test
    fun `a restart replay carries the saved starting profile`() {
        start()
        pickedProfileId.value = 3
        assertEquals(2, finish(newTracker()).startedProfileId)
    }

    @Test
    fun `saved data from before Spec 158 reads as unknown`() {
        start()
        prefs.edit().remove("startedProfileId").apply()
        assertEquals(null, finish(newTracker()).startedProfileId)
    }
}

/** Map-backed [SharedPreferences]; edits apply at once. */
private class MapPrefs : SharedPreferences {
    private val values = mutableMapOf<String, Any?>()

    override fun getAll(): MutableMap<String, *> = values.toMutableMap()
    override fun getString(key: String, defValue: String?) = if (key in values) values[key] as String? else defValue
    override fun getStringSet(key: String, defValues: MutableSet<String>?) = defValues
    override fun getInt(key: String, defValue: Int) = values[key] as Int? ?: defValue
    override fun getLong(key: String, defValue: Long) = values[key] as Long? ?: defValue
    override fun getFloat(key: String, defValue: Float) = values[key] as Float? ?: defValue
    override fun getBoolean(key: String, defValue: Boolean) = values[key] as Boolean? ?: defValue
    override fun contains(key: String) = key in values
    override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener) = Unit
    override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener) = Unit

    override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
        override fun putString(key: String, value: String?) = apply { values[key] = value }
        override fun putStringSet(key: String, values: MutableSet<String>?) = this
        override fun putInt(key: String, value: Int) = apply { values[key] = value }
        override fun putLong(key: String, value: Long) = apply { values[key] = value }
        override fun putFloat(key: String, value: Float) = apply { values[key] = value }
        override fun putBoolean(key: String, value: Boolean) = apply { values[key] = value }
        override fun remove(key: String) = apply { values.remove(key) }
        override fun clear() = apply { values.clear() }
        override fun commit() = true
        override fun apply() = Unit
    }
}
