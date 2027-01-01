package com.nuvio.tv.data.local

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.mutablePreferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import com.nuvio.tv.core.artwork.ArtworkPickIndex
import com.nuvio.tv.data.local.ArtworkSaveResult.FAILED
import com.nuvio.tv.data.local.ArtworkSaveResult.FULL
import com.nuvio.tv.data.local.ArtworkSaveResult.SAVED
import com.nuvio.tv.domain.artwork.ArtworkPick
import com.nuvio.tv.domain.artwork.ArtworkType
import com.nuvio.tv.domain.artwork.ArtworkType.BACKDROP
import com.nuvio.tv.domain.artwork.ArtworkType.LANDSCAPE
import com.nuvio.tv.domain.artwork.ArtworkType.LOGO
import com.nuvio.tv.domain.artwork.ArtworkType.POSTER
import com.nuvio.tv.domain.artwork.MadePoster
import com.nuvio.tv.domain.artwork.PosterImage
import com.nuvio.tv.domain.artwork.PosterShade
import com.nuvio.tv.domain.artwork.PosterTitle
import com.nuvio.tv.domain.artwork.artworkTitleKeys
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class ArtworkPickStoreTest {

    private val stores = mutableMapOf<Int, DataStore<Preferences>>()
    private val factory = mockk<ProfileDataStoreFactory>().also { f ->
        every { f.get(any(), ArtworkPickStore.FEATURE) } answers { stores.getOrPut(firstArg()) { TestPreferencesDataStore() } }
    }
    private val store = ArtworkPickStore(factory)

    private fun tmdb(name: String, language: String? = null) = ArtworkPick.tmdb("/picture$name.jpg", language)!!
    private val metaHub = ArtworkPick.metaHub("tt3521164")!!

    private suspend fun save(keys: Set<String>, type: ArtworkType, pick: ArtworkPick?) = assertEquals(SAVED, store.set(1, keys, type, pick))
    private suspend fun titles(profileId: Int = 1) = store.titlesFor(profileId).first()
    private suspend fun shown(keys: Set<String>, type: ArtworkType) = ArtworkPickIndex(titles()).find(keys, type)
    private fun made(image: PosterImage = PosterImage.colour(3)!!, title: PosterTitle = PosterTitle.Text, zoom: Int = 100) =
        MadePoster.of(image, zoom, 500, 0, title, 78, 500, 1000, PosterShade.MEDIUM)!!
    private suspend fun saveMade(keys: Set<String>, poster: MadePoster, type: ArtworkType = POSTER) =
        assertEquals(SAVED, store.saveMade(1, keys, type, poster))
    private suspend fun shownMade(keys: Set<String>, type: ArtworkType = POSTER) = ArtworkPickIndex(titles()).made(keys, type)?.poster
    private fun raw() = (stores.getValue(1) as TestPreferencesDataStore).value[KEY]
    private fun read(raw: String) = ArtworkPickStore.decode(mutablePreferencesOf(KEY to raw))
    private fun title(pick: String, key: String = "tt1") = """{"keys":["$key"],"poster":$pick}"""

    @Test
    fun `every kind round-trips for its own profile only, and a type is replaced alone`() = runTest {
        val picks = mapOf(BACKDROP to tmdb("one"), POSTER to ArtworkPick.Own, LANDSCAPE to tmdb("two", "en"), LOGO to metaHub)
        for ((type, pick) in picks) save(setOf("tt1"), type, pick)
        assertEquals(picks, picks.mapValues { shown(setOf("tt1"), it.key) })
        save(setOf("tt1"), POSTER, tmdb("three"))
        assertEquals(picks + (POSTER to tmdb("three")), picks.mapValues { shown(setOf("tt1"), it.key) })
        assertEquals(1, titles().size)
        assertEquals(emptyList<Any>(), titles(profileId = 2))
    }

    @Test
    fun `Automatic takes one type away, and the last one the title`() = runTest {
        save(setOf("tt1"), POSTER, tmdb("one"))
        save(setOf("tt1"), LOGO, metaHub)
        save(setOf("tt1"), POSTER, null)
        assertNull(shown(setOf("tt1"), POSTER))
        assertEquals(metaHub, shown(setOf("tt1"), LOGO))
        save(setOf("tt1"), LOGO, null)
        assertEquals(0, (stores.getValue(1) as TestPreferencesDataStore).value.asMap().size)
    }

    @Test
    fun `a title met under one id and later under both is joined, the newest pick of each type wins`() = runTest {
        save(setOf("movie:tmdb:5"), BACKDROP, tmdb("tmdbold"))
        save(setOf("tt1"), BACKDROP, tmdb("ttnewer"))
        // The first entry is now the last one written, but its backdrop is still the older.
        save(setOf("movie:tmdb:5"), POSTER, tmdb("poster"))
        val both = setOf("tt1", "movie:tmdb:5")
        assertEquals(tmdb("ttnewer"), shown(both, BACKDROP))

        save(both, LOGO, metaHub)
        assertEquals(both, titles().single().keys)
        for (key in both) {
            assertEquals(tmdb("ttnewer"), shown(setOf(key), BACKDROP))
            assertEquals(tmdb("poster"), shown(setOf(key), POSTER))
            assertEquals(metaHub, shown(setOf(key), LOGO))
        }
    }

    @Test
    fun `Automatic on a title known by both ids clears two entries not joined yet`() = runTest {
        save(setOf("movie:tmdb:5"), POSTER, tmdb("one"))
        save(setOf("tt1"), POSTER, tmdb("two"))
        save(setOf("tt1", "movie:tmdb:5"), POSTER, null)
        assertEquals(emptyList<Any>(), titles())
    }

    @Test
    fun `two seasons and their show, a film and a show of one number never share a pick`() = runTest {
        val titles = listOf(
            artworkTitleKeys("series", "kitsu:12", knownImdbId = "tt1"),
            artworkTitleKeys("series", "kitsu:13", knownImdbId = "tt1"),
            artworkTitleKeys("series", "tt1"),
            artworkTitleKeys("movie", "tmdb:5"),
            artworkTitleKeys("series", "tmdb:5")
        )
        for (order in listOf(titles, titles.reversed(), titles.drop(2) + titles.take(2))) {
            for (keys in order) save(keys, POSTER, tmdb("p${titles.indexOf(keys)}xx"))
            for (cleared in order) {
                titles.forEachIndexed { i, keys -> assertEquals(tmdb("p${i}xx"), shown(keys, POSTER)) }
                save(cleared, POSTER, null)
                assertNull(shown(cleared, POSTER))
                save(cleared, POSTER, tmdb("p${titles.indexOf(cleared)}xx"))
            }
            for (keys in order) save(keys, POSTER, null)
        }
    }

    @Test
    fun `a full store refuses a new title, drops nothing, and still changes a title it has`() = runTest {
        val longest = tmdb("x".repeat(57), "en")
        val longestMade = MadePoster.of(
            PosterImage.picture(longest, BACKDROP)!!, 200, 1000, 1000, PosterTitle.logo(longest)!!, 92, 1000, 1000, PosterShade.MEDIUM
        )!!
        for (i in 0 until ArtworkPickStore.MAX_TITLES) {
            // The largest title the caps allow, so the size cap is proven never to come first.
            val keys = List(ArtworkPickStore.MAX_KEYS) { "k$it-$i-".padEnd(64, 'a') }.toSet()
            for (type in ArtworkType.entries) if (i < 2 || i > 497) save(keys, type, longest)
            if (i in 2..497) save(keys, POSTER, longest)
            if (i < 2) for (type in listOf(POSTER, LANDSCAPE)) saveMade(keys, longestMade, type)
        }
        assertEquals(FULL, store.set(1, setOf("tt1"), POSTER, metaHub))
        assertEquals(FULL, store.saveMade(1, setOf("tt1"), POSTER, made()))
        assertEquals(FAILED, store.useMade(1, setOf("tt1"), POSTER))
        assertEquals(ArtworkPickStore.MAX_TITLES, titles().size)
        val known = setOf("k0-3-".padEnd(64, 'a'))
        save(known, POSTER, metaHub)
        assertEquals(metaHub, shown(known, POSTER))
        saveMade(known, made())
        assertEquals(made(), shownMade(known))
        assertEquals(SAVED, store.deleteMade(1, known, POSTER))
        save(known, POSTER, null)
        save(setOf("tt1"), POSTER, metaHub)
        val largestTitle = (stores.getValue(1) as TestPreferencesDataStore).value[KEY]!!.substringBefore("},{\"keys\"").length + 2
        // Orders grow with the number of saves; ten more digits each leaves room for any count.
        assertTrue("$largestTitle", (largestTitle + 6 * 10) * ArtworkPickStore.MAX_TITLES <= ArtworkPickStore.MAX_STORED_CHARS)
    }

    @Test
    fun `every kind of made poster round-trips, over the pick and without one`() = runTest {
        val images = listOf(
            PosterImage.picture(tmdb("one", "en"), BACKDROP)!!, PosterImage.picture(metaHub, POSTER)!!,
            PosterImage.ownPoster("https://a.example/p.jpg?key=secret"), PosterImage.colour(0)!!, PosterImage.colour(7)!!,
            PosterImage.photo("landscape-1763000000000-0123abcd-4567-89ab-cdef-0123456789ab")!!
        )
        val titles = listOf(PosterTitle.logo(tmdb("logo"))!!, PosterTitle.logo(metaHub)!!, PosterTitle.Text, PosterTitle.None)
        save(setOf("tt1"), POSTER, metaHub)
        for (image in images) for (title in titles) for (shade in PosterShade.entries) {
            val poster = MadePoster.of(image, 130, 0, 1000, title, 20, 250, 850, shade)!!
            saveMade(setOf("tt1"), poster)
            saveMade(setOf("tt2"), poster, LANDSCAPE)
            assertEquals(poster, shownMade(setOf("tt1")))
            assertEquals(poster, shownMade(setOf("tt2"), LANDSCAPE))
            assertFalse(raw()!!.contains("example") || raw()!!.contains("secret"))
        }
        assertNull(shownMade(setOf("tt1"), LANDSCAPE))
        assertEquals(metaHub, shown(setOf("tt1"), POSTER))
    }

    @Test
    fun `picking and Automatic put the made poster aside, using it brings it back, deleting it leaves the pick`() = runTest {
        val keys = setOf("tt1")
        saveMade(keys, made())
        // Only a made poster: other titles' saves and its own Automatic keep it.
        save(setOf("tt2"), POSTER, metaHub)
        assertEquals(made(), shownMade(keys))
        save(keys, POSTER, null)
        assertNull(shownMade(keys))
        assertEquals(SAVED, store.useMade(1, keys, POSTER))
        assertEquals(made(), shownMade(keys))
        save(keys, POSTER, metaHub)
        assertNull(shownMade(keys))
        // Another type changes nothing for this one.
        store.useMade(1, keys, POSTER)
        save(keys, LOGO, metaHub)
        assertEquals(made(), shownMade(keys))
        assertEquals(SAVED, store.deleteMade(1, keys, POSTER))
        assertNull(shownMade(keys))
        assertEquals(metaHub, shown(keys, POSTER))
        assertEquals(FAILED, store.useMade(1, keys, POSTER))
        // The last thing of a title takes the title with it.
        saveMade(setOf("tt3"), made())
        store.deleteMade(1, setOf("tt3"), POSTER)
        assertFalse(titles().any { "tt3" in it.keys })
    }

    @Test
    fun `every save and every use takes a new place in the order`() = runTest {
        suspend fun order() = titles().single().made.getValue(POSTER).savedOrder
        saveMade(setOf("tt1"), made())
        val first = order()
        store.useMade(1, setOf("tt1"), POSTER)
        val second = order()
        saveMade(setOf("tt1"), made())
        assertTrue(first < second && second < order())
    }

    @Test
    fun `two entries of one title - the newer choice is drawn, both are set aside or deleted, the drawn poster survives a join`() = runTest {
        val tmdbKey = setOf("movie:tmdb:5")
        val imdbKey = setOf("tt1")
        val both = tmdbKey + imdbKey
        saveMade(tmdbKey, made(zoom = 110))
        save(imdbKey, POSTER, metaHub)
        assertNull("a newer pick in the other entry", shownMade(both))
        saveMade(imdbKey, made(zoom = 120))
        store.useMade(1, tmdbKey, POSTER)
        assertEquals(made(zoom = 110), shownMade(both))

        save(both, POSTER, null)
        assertEquals(2, titles().size)
        assertNull(shownMade(tmdbKey))
        assertNull(shownMade(imdbKey))
        store.deleteMade(1, both, POSTER)
        assertEquals(0, titles().size)

        // The drawn one is the older.
        saveMade(tmdbKey, made(zoom = 110))
        saveMade(imdbKey, made(zoom = 120))
        save(imdbKey, POSTER, null)
        save(both, LOGO, metaHub)
        assertEquals(made(zoom = 110), titles().single().made.getValue(POSTER).poster)
        assertEquals(made(zoom = 110), shownMade(both))
        store.deleteMade(1, both, POSTER)

        // Automatic, then Yours: the one that was drawn, though the other is newer.
        saveMade(setOf("a1"), made(zoom = 130))
        saveMade(setOf("a2"), made(zoom = 140))
        save(setOf("a2"), POSTER, null)
        save(setOf("a1", "a2"), POSTER, null)
        store.useMade(1, setOf("a1", "a2"), POSTER)
        assertEquals(made(zoom = 130), shownMade(setOf("a2")))

        // None was drawn: the newest.
        saveMade(setOf("b1"), made(zoom = 150))
        saveMade(setOf("b2"), made(zoom = 160))
        for (key in listOf("b1", "b2")) save(setOf(key), POSTER, metaHub)
        for (key in listOf("b1", "b2")) save(setOf(key), POSTER, null)
        store.useMade(1, setOf("b1", "b2"), POSTER)
        assertEquals(made(zoom = 160), shownMade(setOf("b1")))
    }

    @Test
    fun `a damaged made poster is dropped alone`() = runTest {
        saveMade(setOf("tt1"), made(PosterImage.ownPoster("https://a.example/p.jpg"), PosterTitle.logo(metaHub)!!))
        save(setOf("tt1"), BACKDROP, metaHub)
        save(setOf("tt2"), POSTER, metaHub)
        val good = raw()!!
        assertEquals(1, read(good).first { "tt1" in it.keys }.made.size)
        val damage = listOf(
            """"zoom":100""" to """"zoom":"wide"""",
            """"zoom":100""" to """"zoom":201""",
            """"zoom":100""" to """"zoom":1.5""",
            """"zoom":100,""" to """""",
            """"titleY":1000""" to """"titleY":1001""",
            """"x":500""" to """"x":-1""",
            """"size":78""" to """"size":19""",
            """"shade":"medium"""" to """"shade":"pitch"""",
            """"kind":"own"""" to """"kind":"photo"""",
            """"kind":"own"""" to """"kind":[]""",
            """"mark":"""" to """"mark":"../""",
            """"kind":"metahub"""" to """"kind":"fanart"""",
            """"posterMade":{""" to """"posterMade":7,"x":{"""
        )
        for ((from, to) in damage) {
            // From the made part on: the backdrop before it stays as it is.
            val start = good.indexOf(""""posterMade"""")
            assertTrue(from, good.indexOf(from, start) >= 0)
            val read = read(good.substring(0, start) + good.substring(start).replaceFirst(from, to))
            val name = "$from -> $to"
            assertEquals(name, emptyMap<Any, Any>(), read.first { "tt1" in it.keys }.made)
            assertEquals(name, metaHub, ArtworkPickIndex(read).find(setOf("tt1"), BACKDROP))
            assertEquals(name, metaHub, ArtworkPickIndex(read).find(setOf("tt2"), POSTER))
        }
    }

    @Test
    fun `a list that would grow too long to read is not saved, and the old one stays`() = runTest {
        // Past any real list: more titles than the cap, as an edited backup could hold.
        val filler = List(2_100) { title ->
            val keys = List(6) { "\"" + "k$it-$title-".padEnd(64, 'a') + "\"" }
            """{"keys":$keys,"poster":{"kind":"own"},"logo":{"kind":"own"}}"""
        }
        val list = filler.joinToString(",", "[", "]").let { raw -> raw.takeIf { it.length <= ArtworkPickStore.MAX_STORED_CHARS } ?: error("${raw.length}") }
        stores[1] = TestPreferencesDataStore(mutablePreferencesOf(KEY to list))
        val before = titles()
        assertEquals(2_100, before.size)
        var result = SAVED
        var keys = 0
        // An existing title may still change until the list is full.
        while (result == SAVED) {
            result = store.saveMade(1, setOf("k0-$keys-".padEnd(64, 'a')), POSTER, made(PosterImage.picture(tmdb("x".repeat(57), "en"), BACKDROP)!!))
            if (result == SAVED) keys++
        }
        assertEquals(FAILED, result)
        assertTrue(raw()!!.length <= ArtworkPickStore.MAX_STORED_CHARS)
        assertEquals(2_100, titles().size)
        assertEquals(keys, titles().count { it.made.isNotEmpty() })
    }

    @Test
    fun `a bad pick or key is dropped alone`() {
        val good = """{"kind":"own"}"""
        val bad = listOf(
            """{"kind":"tmdb","path":"/../../abcdefgh.jpg"}""", """{"kind":"tmdb","path":"https://evil.example/a.jpg"}""",
            """{"kind":"tmdb"}""", "{}", """{"kind":"tmdb","path":"/abcdefgh.jpg","language":"english"}""",
            """{"kind":"metahub","id":"tt1/../x"}""", """{"kind":"fanart","path":"/abcdefgh.jpg"}"""
        )
        for (pick in bad) {
            val read = read("""[{"keys":["tt1"],"backdrop":$good,"poster":$pick}, ${title(pick, "tt2")}, ${title(good, "tt3")}]""")
            assertEquals(pick, listOf(setOf("tt1"), setOf("tt3")), read.map { it.keys })
            assertEquals(pick, setOf(BACKDROP), read.first().picks.keys)
        }
        assertEquals(setOf("tt4"), read("""[{"keys":["https://a.example/k?x=1","tt4"],"poster":$good}]""").single().keys)
        assertEquals(emptyList<Any>(), read("[${title(good, "a/b")}]"))
        // MetaHub has no landscape pictures.
        assertEquals(emptyList<Any>(), read("""[{"keys":["tt1"],"landscape":{"kind":"metahub","id":"tt3521164"}}]"""))
    }

    @Test
    fun `a value that cannot be read is no picks, and the next save replaces it`() = runTest {
        val damaged = listOf(
            "not json", "{}", """[{"keys":"tt1"}]""", "[".repeat(100_000),
            """[{"keys":["tt1"],"poster":{"kind":"own"},"posterMade":${"[".repeat(100_000)}${"]".repeat(100_000)}}]""",
            "[${title("""{"kind":"own"}""")}]" + " ".repeat(ArtworkPickStore.MAX_STORED_CHARS)
        )
        for (raw in damaged) {
            stores[1] = TestPreferencesDataStore(mutablePreferencesOf(KEY to raw))
            assertEquals(raw.take(20), emptyList<Any>(), titles())
            save(setOf("tt1"), POSTER, metaHub)
            assertEquals(metaHub, shown(setOf("tt1"), POSTER))
        }
    }

    @Test
    fun `an order edited to the limit does not overflow`() = runTest {
        stores[1] = TestPreferencesDataStore(mutablePreferencesOf(KEY to "[${title("""{"kind":"own","order":${Long.MAX_VALUE}}""")}]"))
        save(setOf("tt1"), POSTER, metaHub)
        save(setOf("tt2"), POSTER, tmdb("one"))
        assertEquals(tmdb("one"), shown(setOf("tt2"), POSTER))
        assertEquals(metaHub, shown(setOf("tt1"), POSTER))
    }

    @Test
    fun `a failed write and a title without keys report it`() = runTest {
        assertEquals(FAILED, store.set(1, emptySet(), POSTER, metaHub))
        stores[1] = object : TestPreferencesDataStore() {
            override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences = throw IOException("disk full")
        }
        assertEquals(FAILED, store.set(1, setOf("tt1"), POSTER, metaHub))
    }

    private companion object {
        val KEY = stringPreferencesKey("titles")
    }
}
