package com.nuvio.tv.data.local

import com.nuvio.tv.core.profile.ProfileManager
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T1a pins for the BoundedPrefs store adapters in this file: '|'-key entry
 * grouping, type-sensitive group removal on eviction (string track fields and
 * the int delay key share a group), and the all-null save leaving no ts
 * sidecar behind (the 98fed26eb review-gate behavior). The eviction POLICY is
 * pinned separately in BoundedPrefsTest; these tests pin the plumbing.
 */
class TrackPreferenceDataStoreTest {

    @Test
    fun `save and load round-trips tracks and per-video delay`() = runTest {
        val harness = harness()
        val pref = PersistedTrackPreference(
            subtitleType = "INTERNAL",
            subtitleLanguage = "eng",
            subtitleName = "English",
            subtitleTrackId = "3",
            subtitleIsForced = true,
            addonSubtitleId = null,
            addonSubtitleUrl = null,
            addonSubtitleAddonName = null,
            audioLanguage = "eng",
            audioName = "Surround",
            audioTrackId = "1"
        )

        harness.store.save("tt1", pref)
        harness.store.saveSubtitleDelayMs("tt1:vid", -250)

        assertEquals(pref, harness.store.load("tt1"))
        assertEquals(-250, harness.store.loadSubtitleDelayMs("tt1:vid"))
    }

    @Test
    fun `load returns null when no gating field is stored`() = runTest {
        val harness = harness()

        assertNull(harness.store.load("tt1"))

        // subtitleName alone is not a gate field: nothing meaningful to restore.
        harness.store.save("tt2", allNull().copy(subtitleName = "English"))
        assertNull(harness.store.load("tt2"))

        harness.store.save("tt3", allNull().copy(subtitleType = "INTERNAL"))
        assertEquals("INTERNAL", harness.store.load("tt3")?.subtitleType)
    }

    @Test
    fun `all-null save leaves no entry keys and no ts sidecar`() = runTest {
        val harness = harness()
        harness.store.save("tt1", allNull().copy(subtitleType = "INTERNAL"))
        assertTrue(harness.entryKeyNames("tt1").isNotEmpty())

        harness.store.save("tt1", allNull())

        assertTrue(
            "expected no keys left for tt1, had ${harness.allKeyNames()}",
            harness.entryKeyNames("tt1").isEmpty()
        )
    }

    @Test
    fun `cleared delay keeps the sidecar while fields remain and drops it when alone`() = runTest {
        val harness = harness()
        harness.store.save("tt1", allNull().copy(subtitleType = "INTERNAL"))
        harness.store.saveSubtitleDelayMs("tt1", 250)

        harness.store.saveSubtitleDelayMs("tt1", 0)

        // The sidecar belongs to the id's group: it survives a cleared delay
        // while track fields remain (still needed for eviction ordering)…
        assertTrue(harness.entryKeyNames("tt1").none { it.startsWith("sub_delay_ms|") })
        assertTrue(harness.entryKeyNames("tt1").any { it.startsWith("ts|") })
        assertTrue(harness.entryKeyNames("tt1").any { it.startsWith("sub_type|") })

        // …and a cleared delay on an otherwise-empty id leaves no orphan timestamp.
        harness.store.saveSubtitleDelayMs("tt2", 250)
        harness.store.saveSubtitleDelayMs("tt2", 0)
        assertTrue(harness.entryKeyNames("tt2").isEmpty())
    }

    @Test
    fun `over-cap write evicts the oldest group whole across key types`() = runTest {
        val harness = harness()
        // One group mixing string keys (track fields) and an int key (delay),
        // saved strictly before everything else so eviction must pick it.
        harness.store.save("zz-old", allNull().copy(subtitleType = "INTERNAL"))
        harness.store.saveSubtitleDelayMs("zz-old", 250)
        advanceWallClockDistinctly()
        repeat(500) { index ->
            harness.store.save("filler$index", allNull().copy(subtitleType = "INTERNAL"))
        }

        val evicted = harness.entryKeyNames("zz-old")
        assertTrue("expected the whole group evicted, still present: $evicted", evicted.isEmpty())
        assertEquals(500, harness.entryGroupIds().size)
        // No half-evicted group: every surviving id keeps at least one non-sidecar key.
        harness.entryGroupIds().forEach { id ->
            assertTrue(
                "group $id survived with only a ts sidecar",
                harness.entryKeyNames(id).any { !it.startsWith("ts|") }
            )
        }
    }

    @Test
    fun `an addon subtitle label round-trips and an entry stored before the field loads without one`() = runTest {
        val harness = harness()
        val pref = allNull().copy(
            subtitleType = "ADDON",
            subtitleLanguage = "en",
            addonSubtitleId = "os-1",
            addonSubtitleUrl = "https://subs.example/os-1.srt",
            addonSubtitleAddonName = "OpenSubtitles",
            addonSubtitleLabel = "English (Forced)"
        )
        harness.store.save("tt1", pref)
        assertEquals(pref, harness.store.load("tt1"))
        val restored = harness.store.load("tt1")?.toTrackPreference()?.subtitle
        assertEquals(
            "English (Forced)",
            (restored as com.nuvio.tv.core.player.PlayerRuntimeController.RememberedSubtitleSelection.Addon).label
        )

        // An entry written before the field existed carries no label key: it must still load, with
        // no label, rather than dropping the remembered choice.
        harness.backing.updateData { prefs ->
            val mutable = prefs.toMutablePreferences()
            mutable.remove(androidx.datastore.preferences.core.stringPreferencesKey("sub_addon_label|tt1"))
            mutable
        }
        val old = harness.store.load("tt1")
        assertNull(old?.addonSubtitleLabel)
        val oldRestored = old?.toTrackPreference()?.subtitle
        assertEquals(
            null,
            (oldRestored as com.nuvio.tv.core.player.PlayerRuntimeController.RememberedSubtitleSelection.Addon).label
        )
    }

    /** Spec 222 X3-11. */
    @Test
    fun `a second subtitle round-trips, alone too, and an entry stored before it loads without one`() = runTest {
        val harness = harness()
        val pref = allNull().copy(
            secondSubtitleLanguage = "ur", secondSubtitleAddonId = "os-2", secondSubtitleAddonName = "OpenSubtitles"
        )
        harness.store.save("tt1", pref)
        assertEquals(pref, harness.store.load("tt1"))
        assertEquals(
            com.nuvio.tv.core.player.RememberedSecondSubtitle("ur", "os-2", "OpenSubtitles"),
            harness.store.load("tt1")?.toSecondSubtitle()
        )
        assertNull("nothing chosen for the main one", harness.store.load("tt1")?.toTrackPreference())

        harness.store.save("tt2", allNull().copy(subtitleType = "INTERNAL"))
        assertNull(harness.store.load("tt2")?.toSecondSubtitle())

        // Off: gone whole, the timestamp too.
        harness.store.save("tt1", allNull())
        assertTrue(harness.entryKeyNames("tt1").isEmpty())
    }

    @Test
    fun `eviction takes a second subtitle's keys with their entry`() = runTest {
        val harness = harness()
        harness.store.save("zz-old", allNull().copy(subtitleType = "INTERNAL", secondSubtitleLanguage = "ur", secondSubtitleAddonId = "x"))
        advanceWallClockDistinctly()
        repeat(500) { harness.store.save("filler$it", allNull().copy(secondSubtitleLanguage = "ur")) }
        assertTrue(harness.entryKeyNames("zz-old").isEmpty())
        assertEquals(500, harness.entryGroupIds().size)
    }

    private fun allNull() = PersistedTrackPreference(
        subtitleType = null,
        subtitleLanguage = null,
        subtitleName = null,
        subtitleTrackId = null,
        subtitleIsForced = null,
        addonSubtitleId = null,
        addonSubtitleUrl = null,
        addonSubtitleAddonName = null,
        audioLanguage = null,
        audioName = null,
        audioTrackId = null
    )

    /** Saves stamp System.currentTimeMillis(); make the next save's timestamp distinct. */
    private fun advanceWallClockDistinctly() {
        val start = System.currentTimeMillis()
        while (System.currentTimeMillis() == start) Thread.sleep(1)
    }

    @Test
    fun `a delay set by hand since the fit is known for its own profile and video only`() {
        val profile = MutableStateFlow(1)
        val store = harness(profile).store
        store.subtitleDelaySetByViewer("tt1:1:1")
        assertTrue(store.isSubtitleDelaySetSinceFit("tt1:1:1"))
        assertFalse("another episode", store.isSubtitleDelaySetSinceFit("tt1:1:2"))
        profile.value = 2
        assertFalse("another profile", store.isSubtitleDelaySetSinceFit("tt1:1:1"))
        store.subtitleDelaySetByViewer("tt1:1:2")

        store.subtitleFitted("tt1:1:1")
        assertTrue("another episode's fit", store.isSubtitleDelaySetSinceFit("tt1:1:2"))
        profile.value = 1
        assertTrue("another profile's fit", store.isSubtitleDelaySetSinceFit("tt1:1:1"))
        store.subtitleFitted("tt1:1:1")
        assertFalse("a new fit outdates it", store.isSubtitleDelaySetSinceFit("tt1:1:1"))
    }

    private fun harness(profile: MutableStateFlow<Int> = MutableStateFlow(1)): Harness {
        val store = TestPreferencesDataStore()
        val factory = mockk<ProfileDataStoreFactory>()
        every { factory.get(any(), any()) } returns store
        val profileManager = mockk<ProfileManager>()
        every { profileManager.activeProfileId } returns profile
        return Harness(TrackPreferenceDataStore(factory, profileManager), store)
    }

    private class Harness(val store: TrackPreferenceDataStore, val backing: TestPreferencesDataStore) {
        fun allKeyNames(): List<String> = backing.value.asMap().keys.map { it.name }

        fun entryKeyNames(id: String): List<String> =
            allKeyNames().filter { '|' in it && it.substringAfter('|') == id }

        fun entryGroupIds(): Set<String> =
            allKeyNames().filter { '|' in it }.map { it.substringAfter('|') }.toSet()
    }
}
