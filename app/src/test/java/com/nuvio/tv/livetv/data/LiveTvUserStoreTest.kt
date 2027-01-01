package com.nuvio.tv.livetv.data

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.mutablePreferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.data.local.ProfileDataStoreFactory
import com.nuvio.tv.data.local.TestPreferencesDataStore
import com.nuvio.tv.data.local.encodeStringList
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/** Spec 34 L8-D1/D2: per-profile favorites, recents, last filter and last view (Spec 67 D7); caps, junk, profile switch. */
class LiveTvUserStoreTest {

    private val activeProfile = MutableStateFlow(1)
    private val stores = mutableMapOf<Int, DataStore<Preferences>>()
    private val factory = mockk<ProfileDataStoreFactory>().also { f ->
        every { f.get(any(), "live_tv") } answers { stores.getOrPut(firstArg()) { TestPreferencesDataStore() } }
    }
    private val profiles = mockk<ProfileManager>().also { every { it.activeProfileId } returns activeProfile }
    private val store = LiveTvUserStore(factory, profiles)

    @Test
    fun `favorites, recents and the last filter round trip`() = runTest {
        assertEquals(LiveTvUserState(), store.state.first())
        assertTrue(store.toggleFavorite("a", null))
        store.toggleFavorite("b", null)
        store.toggleFavorite("b", null) // a second toggle removes it
        store.recordWatched("x", 1)
        store.recordWatched("y", 2)
        store.recordWatched("x", 3)
        store.setLastFilter("sports")
        assertTrue(store.setLastView("guide"))
        val state = store.state.first()
        assertEquals(listOf("a"), state.favorites)
        assertEquals(listOf(RecentChannel("x", 3), RecentChannel("y", 2)), state.recents)
        assertEquals("sports", state.lastFilter)
        assertEquals("guide", state.lastView)
    }

    @Test
    fun `Preview on focus is on until turned off, per profile`() = runTest {
        assertTrue(store.state.first().previewOnFocus)
        assertTrue(store.setPreviewOnFocus(false))
        assertFalse(store.state.first().previewOnFocus)
        activeProfile.value = 2
        assertTrue(store.state.first().previewOnFocus)
        activeProfile.value = 1
        assertFalse(store.state.first().previewOnFocus) // kept across the switch
        store.setPreviewOnFocus(true)
        assertTrue(store.state.first().previewOnFocus)
    }

    @Test
    fun `two quick Preview on focus toggles flip it twice, each decided inside its edit`() = runTest {
        assertTrue(store.togglePreviewOnFocus())
        assertFalse(store.state.first().previewOnFocus)
        coroutineScope {
            launch { store.togglePreviewOnFocus() }
            launch { store.togglePreviewOnFocus() }
        }
        assertFalse(store.state.first().previewOnFocus) // off -> on -> off, never off twice
        store.togglePreviewOnFocus()
        assertTrue(store.state.first().previewOnFocus)
    }

    @Test
    fun `each profile has its own state`() = runTest {
        store.toggleFavorite("a", null)
        activeProfile.value = 2
        assertEquals(emptyList<String>(), store.state.first().favorites)
        store.toggleFavorite("b", null)
        activeProfile.value = 1
        assertEquals(listOf("a"), store.state.first().favorites)
    }

    @Test
    fun `a favorite past the cap takes the last place, a recent past it drops the oldest`() {
        val full = (1..LiveTvUserStore.MAX_FAVORITES).map { "k$it" }
        assertEquals(full.dropLast(1) + "new", LiveTvUserStore.withFavorite(full, "new"))
        assertEquals(full, LiveTvUserStore.decodeFavorites(encodeStringList(full + "over")))

        var recents = emptyList<RecentChannel>()
        (1..LiveTvUserStore.MAX_RECENTS + 5).forEach { recents = LiveTvUserStore.withRecent(recents, "r$it", it.toLong()) }
        assertEquals(LiveTvUserStore.MAX_RECENTS, recents.size)
        assertEquals("r25", recents.first().key)
    }

    @Test
    fun `junk, repeats and blanks read as clean lists`() {
        val prefs = mutablePreferencesOf(
            stringPreferencesKey("favorites") to """["a","","a","b"]""",
            stringPreferencesKey("recents") to "{not json"
        )
        val state = LiveTvUserStore.decode(prefs)
        assertEquals(listOf("a", "b"), state.favorites)
        assertEquals(emptyList<RecentChannel>(), state.recents)
        assertNull(state.lastFilter)
        assertEquals(
            listOf(RecentChannel("a", 2)),
            LiveTvUserStore.decodeRecents("""[{"key":"a","atMs":2},{"key":"a","atMs":1},{"key":" ","atMs":3}]""")
        )
        assertEquals(emptyList<String>(), LiveTvUserStore.decodeFavorites("""{"a":1}"""))
    }

    @Test
    fun `a failed write reports false instead of throwing`() = runTest {
        val broken = mockk<DataStore<Preferences>>()
        coEvery { broken.updateData(any()) } throws IOException("disk full")
        stores[1] = broken
        assertFalse(store.toggleFavorite("a", null))
    }

    @Test
    fun `an unreadable file reads as empty state`() = runTest {
        val broken = mockk<DataStore<Preferences>>()
        every { broken.data } returns flow { throw IOException("unreadable") }
        stores[1] = broken
        assertEquals(LiveTvUserState(), store.state.first())
    }

    @Test
    fun `live tv switch defaults on, is per profile, and the active flow follows a switch (D17)`() = runTest {
        assertTrue(store.enabledFor(3).first())
        assertTrue(store.setEnabled(3, false))
        assertFalse(store.enabledFor(3).first())
        assertTrue(store.enabledFor(1).first())
        assertTrue(store.activeEnabled.first())
        activeProfile.value = 3
        assertFalse(store.activeEnabled.first())
        assertTrue(store.setEnabled(3, true))
        assertTrue(store.activeEnabled.first())
    }

    @Test
    fun `live tv switch write failure reports false, an unreadable file reads as on`() = runTest {
        val broken = mockk<DataStore<Preferences>>()
        coEvery { broken.updateData(any()) } throws IOException("disk full")
        every { broken.data } returns flow { throw IOException("unreadable") }
        stores[2] = broken
        assertFalse(store.setEnabled(2, false))
        assertTrue(store.enabledFor(2).first())
    }

    @Test
    fun `adding an existing favorite changes nothing`() {
        assertEquals(listOf("a", "b"), LiveTvUserStore.withFavorite(listOf("a", "b"), "a"))
    }

    /** Favorites `c, a, h, b` saved by 1.4.0 (add order); `h` is not in the list the viewer sees. */
    private fun savedBefore() {
        stores[1] = TestPreferencesDataStore(mutablePreferencesOf(stringPreferencesKey("favorites") to """["c","a","h","b"]"""))
    }

    private suspend fun favorites() = store.state.first().let { it.favoritesOrdered to it.favorites }

    @Test
    fun `the first added favorite keeps the list as seen and goes last (Spec 225 D2)`() = runTest {
        savedBefore()
        assertEquals(false to listOf("c", "a", "h", "b"), favorites())
        store.toggleFavorite("n", shown = listOf("a", "b", "c"))
        assertEquals(true to listOf("a", "b", "c", "h", "n"), favorites())
        // Ordered from here: what is shown no longer matters, and one added again goes last.
        store.toggleFavorite("a", shown = listOf("c", "b", "a"))
        store.toggleFavorite("a", shown = listOf("c", "b"))
        assertEquals(true to listOf("b", "c", "h", "n", "a"), favorites())
    }

    @Test
    fun `removing a favorite, or adding one before the list is known, starts no order`() = runTest {
        savedBefore()
        store.toggleFavorite("a", shown = listOf("a", "b", "c"))
        store.toggleFavorite("n", shown = null)
        assertEquals(false to listOf("c", "h", "b", "n"), favorites())
    }

    @Test
    fun `a move orders the favorites seen, the others keep their places`() = runTest {
        savedBefore()
        assertTrue(store.setFavoritesOrder(listOf("b", "a", "c")))
        assertEquals(true to listOf("b", "a", "c", "h"), favorites())
        // `a` is the one not seen now; `gone` is no favorite any more.
        store.setFavoritesOrder(listOf("h", "gone", "c", "b"))
        assertEquals(true to listOf("h", "a", "c", "b"), favorites())
        // Each profile has its own order.
        activeProfile.value = 2
        assertEquals(false to emptyList<String>(), favorites())
    }

    @Test
    fun `an order saved from old keys holds no address`() = runTest {
        val url = "http://tv.example.net/live/user/pass/101.ts"
        val key = ChannelIdentity.m3uKey("s", null, url)
        stores[1] = TestPreferencesDataStore(mutablePreferencesOf(stringPreferencesKey("favorites") to """["s#url:$url","s#id:a"]"""))
        store.setFavoritesOrder(listOf("s#id:a", key))
        assertEquals(true to listOf("s#id:a", key), favorites())
        assertTrue(stores.getValue(1).data.first().asMap().values.none { "://" in it.toString() })
    }

    @Test
    fun `favorites and recents saved with addresses keep their channels and lose the addresses (Spec 220 D11)`() = runTest {
        val url = "http://tv.example.net/live/user/pass/101.ts"
        val key = ChannelIdentity.m3uKey("s", null, url)
        stores[1] = TestPreferencesDataStore(
            mutablePreferencesOf(
                stringPreferencesKey("favorites") to """["s#url:$url","s#id:a","$key"]""",
                stringPreferencesKey("recents") to """[{"key":"$key","atMs":5},{"key":"s#url:$url","atMs":4}]"""
            )
        )
        val state = store.state.first()
        assertEquals(listOf(key, "s#id:a"), state.favorites)
        assertEquals(listOf(RecentChannel(key, 5)), state.recents)
        store.toggleFavorite(key, null) // the old entry goes with its new key
        store.recordWatched("s#id:b", 6)
        assertEquals(listOf("s#id:a"), store.state.first().favorites)
        assertTrue(stores.getValue(1).data.first().asMap().values.none { "://" in it.toString() })
    }
}
