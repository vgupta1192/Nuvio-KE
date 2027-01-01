package com.nuvio.tv.data.local

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.mutablePreferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import com.nuvio.tv.domain.contentfilter.ContentFilterSettings
import com.nuvio.tv.domain.contentfilter.HiddenTitle
import com.nuvio.tv.domain.contentfilter.OwnPack
import com.nuvio.tv.domain.contentfilter.OwnTag
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/** Spec 117 S2: per-profile content filters round-trip, clear, and read as Unreadable on junk or a bad file. */
class ProfileContentFilterStoreTest {

    private val stores = mutableMapOf<Int, DataStore<Preferences>>()
    private val factory = mockk<ProfileDataStoreFactory>().also { f ->
        every { f.get(any(), ProfileContentFilterStore.FEATURE) } answers { stores.getOrPut(firstArg()) { TestPreferencesDataStore() } }
    }
    private val store = ProfileContentFilterStore(factory)

    private val settings = ContentFilterSettings(
        enabledPacks = setOf("horror", "own:1"),
        myWords = listOf("dragon ball", "wwe"),
        ownPacks = listOf(OwnPack("own:1", "Grandma's list", listOf("kiss"), listOf(27), listOf("Horror"), listOf(OwnTag(1299, "monster"))))
    )

    @Test
    fun `settings round-trip per profile and other profiles read empty`() = runTest {
        assertEquals(empty, store.settingsFor(2).first())
        assertTrue(store.write(2, settings))
        assertEquals(ContentFilterRead.Stored(settings), store.settingsFor(2).first())
        assertEquals(empty, store.settingsFor(1).first())
    }

    @Test
    fun `writing empty settings removes the key`() = runTest {
        assertTrue(store.write(2, settings))
        assertTrue(store.write(2, ContentFilterSettings()))
        assertEquals(empty, store.settingsFor(2).first())
        assertEquals(0, (stores.getValue(2) as TestPreferencesDataStore).value.asMap().size)
    }

    @Test
    fun `unknown keys in the stored value are ignored`() {
        val prefs = mutablePreferencesOf(KEY to """{"enabledPacks":["horror"],"regex":"x+","future":{"a":1}}""")
        assertEquals(ContentFilterRead.Stored(ContentFilterSettings(enabledPacks = setOf("horror"))), ProfileContentFilterStore.decode(prefs))
    }

    @Test
    fun `an undecodable value reads as unreadable`() {
        listOf("not json", """{"enabledPacks":"horror"}""", """{"ownPacks":[{"name":"no id"}]}""").forEach { raw ->
            assertEquals(raw, ContentFilterRead.Unreadable, ProfileContentFilterStore.decode(mutablePreferencesOf(KEY to raw)))
        }
    }

    @Test
    fun `an oversized value reads as unreadable without decoding`() {
        val raw = """{"myWords":["${"a".repeat(ProfileContentFilterStore.MAX_STORED_CHARS)}"]}"""
        assertEquals(ContentFilterRead.Unreadable, ProfileContentFilterStore.decode(mutablePreferencesOf(KEY to raw)))
    }

    @Test
    fun `an unreadable file emits unreadable once and a failed write reports false`() = runTest {
        stores[4] = object : TestPreferencesDataStore() {
            override val data = flow<Preferences> { throw IOException("unreadable") }
            override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
                throw IOException("disk full")
        }
        assertEquals(listOf(ContentFilterRead.Unreadable), store.settingsFor(4).toList())
        assertFalse(store.write(4, settings))
    }

    @Test
    fun `clearPreviewOf clears only the primary's preview of that profile`() = runTest {
        assertTrue(store.write(1, ContentFilterSettings(enabledPacks = setOf("horror"), previewProfileId = 3)))
        assertTrue(store.clearPreviewOf(2))
        assertEquals(3, (store.settingsFor(1).first() as ContentFilterRead.Stored).settings.previewProfileId)
        assertTrue(store.clearPreviewOf(3))
        assertEquals(ContentFilterRead.Stored(ContentFilterSettings(enabledPacks = setOf("horror"))), store.settingsFor(1).first())
    }

    @Test
    fun `clearPreviewOf leaves an undecodable value alone and reports a failed write`() = runTest {
        val junk = TestPreferencesDataStore(mutablePreferencesOf(KEY to "not json"))
        stores[1] = junk
        assertTrue(store.clearPreviewOf(3))
        assertEquals("not json", junk.value[KEY])
        stores[1] = object : TestPreferencesDataStore() {
            override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
                throw IOException("disk full")
        }
        assertFalse(store.clearPreviewOf(3))
    }

    @Test
    fun `writeEdited keeps the stored preview, drops the edit's own, and writes over an undecodable value`() = runTest {
        assertTrue(store.write(1, ContentFilterSettings(enabledPacks = setOf("horror"), previewProfileId = 3)))
        // The editor opened before preview was turned off elsewhere: its stale value never comes back.
        assertTrue(store.writeEdited(1, settings.copy(previewProfileId = 2)))
        assertEquals(ContentFilterRead.Stored(settings.copy(previewProfileId = 3)), store.settingsFor(1).first())
        assertTrue(store.clearPreviewOf(3))
        assertTrue(store.writeEdited(1, settings.copy(previewProfileId = 3)))
        assertEquals(ContentFilterRead.Stored(settings), store.settingsFor(1).first())

        stores[2] = TestPreferencesDataStore(mutablePreferencesOf(KEY to "not json"))
        assertTrue(store.writeEdited(2, settings))
        assertEquals(ContentFilterRead.Stored(settings), store.settingsFor(2).first())
        stores[4] = object : TestPreferencesDataStore() {
            override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
                throw IOException("disk full")
        }
        assertFalse(store.writeEdited(4, settings))
    }

    @Test
    fun `setPreview changes only the primary's preview id and refuses an unreadable value`() = runTest {
        assertTrue(store.write(1, settings))
        assertTrue(store.setPreview(3))
        assertEquals(ContentFilterRead.Stored(settings.copy(previewProfileId = 3)), store.settingsFor(1).first())
        assertEquals("other profiles untouched", empty, store.settingsFor(3).first())
        assertTrue(store.setPreview(null))
        assertEquals(ContentFilterRead.Stored(settings), store.settingsFor(1).first())

        stores.remove(1)
        assertTrue(store.setPreview(1))
        assertTrue(store.setPreview(null))
        assertEquals("back to empty settings removes the key", 0, (stores.getValue(1) as TestPreferencesDataStore).value.asMap().size)

        val junk = TestPreferencesDataStore(mutablePreferencesOf(KEY to "not json"))
        stores[1] = junk
        assertFalse(store.setPreview(3))
        assertEquals("not json", junk.value[KEY])
        stores[1] = object : TestPreferencesDataStore() {
            override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
                throw IOException("disk full")
        }
        assertFalse(store.setPreview(3))
    }

    @Test
    fun `hideTitle adds a title once, merging the ids of an entry it shares one with, and keeps the rest`() = runTest {
        assertTrue(store.write(3, settings))
        assertTrue(store.hideTitle(3, HiddenTitle(listOf("tv:tt0121955"), "South Park", 1997)))
        assertTrue(store.hideTitle(3, HiddenTitle(listOf("movie:tt1"), "Cosmos Laundromat", 2015)))
        // The page knows the TMDB id now: one entry, both ids, moved last.
        assertTrue(store.hideTitle(3, HiddenTitle(listOf("tv:tmdb:2190", "tv:tt0121955"), "South Park", 1997)))
        val stored = (store.settingsFor(3).first() as ContentFilterRead.Stored).settings
        assertEquals(settings, stored.copy(hiddenTitles = emptyList()))
        assertEquals(
            listOf(
                HiddenTitle(listOf("movie:tt1"), "Cosmos Laundromat", 2015),
                HiddenTitle(listOf("tv:tmdb:2190", "tv:tt0121955"), "South Park", 1997)
            ),
            stored.hiddenTitles
        )
        assertEquals("other profiles untouched", empty, store.settingsFor(2).first())
    }

    @Test
    fun `unhideTitle drops every entry sharing an id and keeps the rest`() = runTest {
        assertTrue(store.hideTitle(3, HiddenTitle(listOf("tv:tt0121955", "tv:tmdb:2190"), "South Park")))
        assertTrue(store.hideTitle(3, HiddenTitle(listOf("movie:tt1"), "Cosmos Laundromat")))
        assertTrue(store.unhideTitle(3, setOf("tv:tmdb:2190")))
        assertEquals(listOf("Cosmos Laundromat"), hidden(3).map { it.name })
        assertTrue("nothing listed is a success", store.unhideTitle(3, setOf("tv:tt9")))
        assertTrue(store.unhideTitle(3, setOf("movie:tt1")))
        assertEquals("back to empty settings removes the key", 0, (stores.getValue(3) as TestPreferencesDataStore).value.asMap().size)
    }

    @Test
    fun `hide and unhide refuse an unreadable value and report a failed write`() = runTest {
        val junk = TestPreferencesDataStore(mutablePreferencesOf(KEY to "not json"))
        stores[3] = junk
        assertFalse(store.hideTitle(3, HiddenTitle(listOf("tv:tt1"), "A")))
        assertFalse(store.unhideTitle(3, setOf("tv:tt1")))
        assertEquals("not json", junk.value[KEY])
        stores[3] = object : TestPreferencesDataStore() {
            override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
                throw IOException("disk full")
        }
        assertFalse(store.hideTitle(3, HiddenTitle(listOf("tv:tt1"), "A")))
        assertFalse(store.unhideTitle(3, setOf("tv:tt1")))
    }

    @Test
    fun `an addon's long name and ids are cut, a title with no usable id is refused, and the list is capped`() = runTest {
        val long = "x".repeat(ProfileContentFilterStore.MAX_HIDDEN_FIELD_CHARS + 1)
        assertFalse(store.hideTitle(3, HiddenTitle(listOf("", long), "A")))
        assertTrue(store.hideTitle(3, HiddenTitle(listOf(long, "tv:tt1", "tv:tt1") + (2..9).map { "tv:tt$it" }, long)))
        val entry = hidden(3).single()
        assertEquals(ProfileContentFilterStore.MAX_HIDDEN_FIELD_CHARS, entry.name.length)
        assertEquals((1..ProfileContentFilterStore.MAX_HIDDEN_KEYS).map { "tv:tt$it" }, entry.keys)

        // Control characters, quotes and backslashes would escape past the size budget.
        assertTrue(store.hideTitle(3, HiddenTitle(listOf("tv:tt\u0001x", "tv:tt\"x", "tv:tt\\x", "tv:tt0"), "Bad\u0000\u001Fname")))
        val clean = hidden(3).last()
        assertEquals(listOf("tv:tt0"), clean.keys)
        assertEquals("Badname", clean.name)
        assertTrue(store.unhideTitle(3, setOf("tv:tt0")))

        repeat(ProfileContentFilterStore.MAX_HIDDEN_TITLES - 1) { assertTrue(store.hideTitle(3, HiddenTitle(listOf("movie:tt$it"), "T$it"))) }
        assertFalse("full", store.hideTitle(3, HiddenTitle(listOf("movie:tt9999"), "One more")))
        assertTrue("a title already listed still updates", store.hideTitle(3, HiddenTitle(listOf("movie:tt0", "movie:tmdb:7"), "T0")))
        assertEquals(ProfileContentFilterStore.MAX_HIDDEN_TITLES, hidden(3).size)
        val raw = (stores.getValue(3) as TestPreferencesDataStore).value[KEY]!!
        assertTrue("a full list stays readable", raw.length < ProfileContentFilterStore.MAX_STORED_CHARS)
    }

    @Test
    fun `writeEdited keeps the stored hidden titles, whatever the editor held`() = runTest {
        assertTrue(store.write(3, settings))
        assertTrue(store.hideTitle(3, HiddenTitle(listOf("tv:tt0121955"), "South Park")))
        // The editor opened before the hide, and holds a stale entry of its own.
        assertTrue(store.writeEdited(3, settings.copy(myWords = listOf("wwe"), hiddenTitles = listOf(HiddenTitle(listOf("tv:tt5"), "Old")))))
        val stored = (store.settingsFor(3).first() as ContentFilterRead.Stored).settings
        assertEquals(listOf("wwe"), stored.myWords)
        assertEquals(listOf(HiddenTitle(listOf("tv:tt0121955"), "South Park")), stored.hiddenTitles)
    }

    @Test
    fun `extendHiddenTitle adds ids only to a title already hidden, stored ids first (Spec 167 D15)`() = runTest {
        assertTrue(store.extendHiddenTitle(3, listOf("tv:tt1", "tv:tmdb:9")))
        assertEquals("nothing hidden: nothing added", empty, store.settingsFor(3).first())
        assertTrue(store.hideTitle(3, HiddenTitle(listOf("tv:tt1"), "A", 2001)))
        assertTrue(store.hideTitle(3, HiddenTitle(listOf("movie:tt2"), "B")))
        assertTrue(store.extendHiddenTitle(3, listOf("tv:tt1", "tv:tmdb:9", "tv:bad\"")))
        assertEquals(
            listOf(HiddenTitle(listOf("tv:tt1", "tv:tmdb:9"), "A", 2001), HiddenTitle(listOf("movie:tt2"), "B")),
            hidden(3)
        )
        assertTrue("unchanged when it already has them", store.extendHiddenTitle(3, listOf("tv:tmdb:9")))
        assertEquals(2, hidden(3).size)
        stores[4] = TestPreferencesDataStore(mutablePreferencesOf(KEY to "not json"))
        assertFalse(store.extendHiddenTitle(4, listOf("tv:tt1")))
    }

    @Test
    fun `extendHiddenTitle joins entries of one title hidden from its IMDb and its TMDB page (Spec 167 D16)`() = runTest {
        assertTrue(store.hideTitle(3, HiddenTitle(listOf("tv:tt1"), "A", 2001)))
        assertTrue(store.hideTitle(3, HiddenTitle(listOf("movie:tt2"), "B")))
        assertTrue(store.hideTitle(3, HiddenTitle(listOf("tv:tmdb:9", "tv:kitsu:4"), "A (TMDB)")))
        assertTrue(store.extendHiddenTitle(3, listOf("tv:tt1", "tv:tmdb:9")))
        assertEquals(
            "one entry, at the first one's place, with every key of both",
            listOf(
                HiddenTitle(listOf("tv:tt1", "tv:tmdb:9", "tv:kitsu:4"), "A", 2001),
                HiddenTitle(listOf("movie:tt2"), "B")
            ),
            hidden(3)
        )
    }

    private suspend fun hidden(profileId: Int) =
        (store.settingsFor(profileId).first() as ContentFilterRead.Stored).settings.hiddenTitles

    private companion object {
        val KEY = stringPreferencesKey("settings")
        val empty = ContentFilterRead.Stored(ContentFilterSettings())
    }
}
