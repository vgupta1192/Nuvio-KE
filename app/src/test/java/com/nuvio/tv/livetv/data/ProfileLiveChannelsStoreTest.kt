package com.nuvio.tv.livetv.data

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.preferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import com.nuvio.tv.data.local.ProfileDataStoreFactory
import com.nuvio.tv.data.local.TestPreferencesDataStore
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/** Spec 220 D10: a profile's channel limit fails closed whichever of its two files is lost, damaged or unreadable. */
@OptIn(ExperimentalCoroutinesApi::class)
class ProfileLiveChannelsStoreTest {

    private val choiceKey = stringPreferencesKey("choice")
    private val markerKey = booleanPreferencesKey("live_channels_limited")

    /** Reads throw; writes throw too. */
    private object Broken : DataStore<Preferences> {
        override val data: Flow<Preferences> = flow { throw IOException("read") }
        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences = throw IOException("write")
    }

    private val files = HashMap<Pair<Int, String>, DataStore<Preferences>>()
    private val factory = mockk<ProfileDataStoreFactory>().also { f ->
        every { f.get(any(), any()) } answers { files.getOrPut(firstArg<Int>() to secondArg<String>()) { TestPreferencesDataStore() } }
    }
    private val store = ProfileLiveChannelsStore(factory)

    private fun choiceFile(prefs: Preferences) { files[2 to "profile_live_channels"] = TestPreferencesDataStore(prefs) }
    private fun markerFile(prefs: Preferences) { files[2 to "live_tv"] = TestPreferencesDataStore(prefs) }
    private suspend fun limit(profileId: Int = 2) = store.limitFor(profileId).first()

    private val kids = LiveChannelChoice(limited = true, categories = setOf("kids"), channels = setOf("s#id:nasa.us"))

    @Test
    fun `a limit round trips, is per profile, and lifting it keeps the picks`() = runTest {
        assertEquals(LiveChannelLimit.None, limit())
        assertTrue(store.write(2, kids))
        assertEquals(LiveChannelLimit.Stored(kids), limit())
        assertEquals(LiveChannelLimit.None, limit(3))
        assertTrue(store.write(2, kids.copy(limited = false)))
        assertEquals(LiveChannelLimit.Stored(kids.copy(limited = false)), limit())
        assertFalse(limit().limited)
    }

    @Test
    fun `a tick keeps its channel's name, never one with an address, and a value saved without names loads (D15)`() = runTest {
        val named = kids.copy(
            channels = setOf("s#id:nasa.us", "s#uh:1", "s#id:toon"),
            names = mapOf("s#id:nasa.us" to "NASA TV", "s#uh:1" to "http://host/user/pass/1.ts", "s#id:gone" to "Unticked")
        )
        assertTrue(store.write(2, named))
        assertEquals(LiveChannelLimit.Stored(named.copy(names = mapOf("s#id:nasa.us" to "NASA TV"))), limit())
        assertFalse("://" in (files[2 to "profile_live_channels"] as TestPreferencesDataStore).value.toString())

        choiceFile(preferencesOf(choiceKey to """{"limited":true,"channels":["s#id:nasa.us"]}"""))
        assertEquals(LiveChannelLimit.Stored(LiveChannelChoice(true, channels = setOf("s#id:nasa.us"))), limit())
    }

    @Test
    fun `the rule admits a ticked category or channel, and unknown categories by single tick only`() {
        val limit = LiveChannelLimit.Stored(kids)
        assertTrue(limit.allows("a", setOf("animation", "kids")))
        assertFalse(limit.allows("a", setOf("news")))
        assertTrue(limit.allows("s#id:nasa.us", setOf("news")))
        assertFalse(limit.allows("a", null))
        assertTrue(limit.allows("s#id:nasa.us", null))
        assertTrue(LiveChannelLimit.None.allows("a", null))
        assertFalse(LiveChannelLimit.Unreadable.allows("s#id:nasa.us", setOf("kids")))
        assertFalse(LiveChannelLimit.Stored(LiveChannelChoice(limited = true)).allows("a", setOf("kids")))
    }

    @Test
    fun `either file alone keeps the limit, and a marker without a limiting value allows nothing`() = runTest {
        store.write(2, kids)
        markerFile(emptyPreferences()) // live_tv reset: the choice still says so
        assertEquals(LiveChannelLimit.Stored(kids), limit())

        store.write(2, kids)
        choiceFile(emptyPreferences()) // the choice reset: the marker says a limit existed
        assertEquals(LiveChannelLimit.Unreadable, limit())
        choiceFile(preferencesOf(choiceKey to """{"limited":false}"""))
        assertEquals(LiveChannelLimit.Unreadable, limit())
    }

    @Test
    fun `an unreadable, damaged, oversized or mistyped value allows nothing`() = runTest {
        val bad = listOf(
            preferencesOf(choiceKey to "{"),
            preferencesOf(choiceKey to "{}"), // no "limited": damage, not "off"
            preferencesOf(choiceKey to """{"limited":false,"x":"${"a".repeat(ProfileLiveChannelsStore.MAX_STORED_CHARS)}"}"""),
            preferencesOf(intPreferencesKey("choice") to 1),
        )
        for (prefs in bad) {
            choiceFile(prefs)
            assertEquals(LiveChannelLimit.Unreadable, limit())
        }
        files[2 to "profile_live_channels"] = Broken
        assertEquals(LiveChannelLimit.Unreadable, limit())
    }

    @Test
    fun `an unreadable or mistyped marker limits, but a readable limit still wins`() = runTest {
        markerFile(preferencesOf(intPreferencesKey("live_channels_limited") to 0))
        assertEquals(LiveChannelLimit.Unreadable, limit())
        files[2 to "live_tv"] = Broken
        assertEquals(LiveChannelLimit.Unreadable, limit())
        choiceFile(preferencesOf(choiceKey to """{"limited":true,"categories":["kids"]}"""))
        assertEquals(LiveChannelLimit.Stored(LiveChannelChoice(true, setOf("kids"))), limit())
    }

    @Test
    fun `the primary is never limited, whatever its files hold`() = runTest {
        files[1 to "profile_live_channels"] = Broken
        files[1 to "live_tv"] = Broken
        assertEquals(LiveChannelLimit.None, limit(1))
    }

    @Test
    fun `a write cut between the files leaves the profile limited, in both directions`() = runTest {
        // Turning on: the marker is first, so a failed choice write still closes.
        files[2 to "profile_live_channels"] = Broken
        assertFalse(store.write(2, kids))
        assertEquals(true, (files[2 to "live_tv"] as TestPreferencesDataStore).value[markerKey])
        choiceFile(emptyPreferences())
        assertEquals(LiveChannelLimit.Unreadable, limit())

        // Lifting: the choice is first, so a marker that could not be cleared keeps it closed.
        store.write(2, kids)
        val marker = object : TestPreferencesDataStore(preferencesOf(markerKey to true)) {
            override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences = throw IOException("full")
        }
        files[2 to "live_tv"] = marker
        assertFalse(store.write(2, kids.copy(limited = false)))
        assertEquals(LiveChannelLimit.Unreadable, limit())
    }

    @Test
    fun `a limit saved after a failed read shows to a collector that saw the failure`() = runTest {
        var broken = true
        val inner = TestPreferencesDataStore()
        files[2 to "profile_live_channels"] = object : DataStore<Preferences> {
            override val data: Flow<Preferences> = flow { if (broken) throw IOException("read") else emitAll(inner.data) }
            override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences = inner.updateData(transform)
        }
        val seen = ArrayList<LiveChannelLimit>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { store.limitFor(2).collect { seen += it } }
        assertEquals(listOf<LiveChannelLimit>(LiveChannelLimit.Unreadable), seen)
        broken = false
        assertTrue(store.write(2, kids))
        assertEquals(LiveChannelLimit.Stored(kids), seen.last())
    }

    @Test
    fun `an oversized choice is refused before anything is written`() = runTest {
        store.write(2, kids)
        val huge = LiveChannelChoice(limited = false, channels = (1..20_000).mapTo(HashSet()) { "source#id:channel$it" })
        assertFalse(store.write(2, huge))
        assertEquals(LiveChannelLimit.Stored(kids), limit())
    }

    @Test
    fun `the marker shares live_tv without touching the profile's other values`() = runTest {
        val favorites = stringPreferencesKey("favorites")
        markerFile(preferencesOf(favorites to "[\"a\"]"))
        store.write(2, kids)
        factory.get(2, "live_tv").edit { it[favorites] = "[]" }
        assertEquals(LiveChannelLimit.Stored(kids), limit())
        store.write(2, kids.copy(limited = false))
        assertEquals("[]", (files[2 to "live_tv"] as TestPreferencesDataStore).value[favorites])
    }
}
