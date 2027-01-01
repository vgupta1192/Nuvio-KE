package com.nuvio.tv.domain.contentfilter

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Spec 117 S1: the shipped pack file (P2). */
class PackFileTest {

    private val packs = BuiltInPacks.parse(File(ASSET).readText())

    @Test
    fun `nineteen packs with unique ids`() {
        assertEquals(19, packs.size)
        assertEquals(19, packs.map { it.id }.toSet().size)
    }

    @Test
    fun `every pack has a name and a description string`() {
        val strings = File(STRINGS).readText()
        packs.forEach { pack ->
            assertTrue(pack.id, "name=\"content_filter_pack_${pack.id}\"" in strings)
            assertTrue(pack.id, "name=\"content_filter_pack_${pack.id}_desc\"" in strings)
        }
    }

    @Test
    fun `words are lowercase, already tokenised, and listed once per pack`() {
        packs.forEach { pack ->
            val texts = pack.words.map { it.text }
            assertEquals(pack.id, texts.size, texts.toSet().size)
            texts.forEach { word ->
                assertEquals("${pack.id}: $word", word.lowercase(), word)
                assertEquals("${pack.id}: $word", ContentFilter.tokenize(word).joinToString(" "), word)
            }
        }
    }

    @Test
    fun `every pack can hit something`() {
        packs.forEach { pack ->
            assertTrue(
                pack.id,
                pack.words.isNotEmpty() || pack.genreIds.isNotEmpty() || pack.keywordIds.isNotEmpty() || pack.adult
            )
        }
    }

    @Test
    fun `every keyword id is listed once per pack and has a name for the pack's page (S7a)`() {
        assertEquals(117, packs.sumOf { it.keywordIds.size })
        assertEquals(2, packs.sumOf { it.animationKeywordIds.size })
        // An id in both lists would hit ungated.
        packs.forEach { assertTrue(it.id, it.keywordIds.intersect(it.animationKeywordIds).isEmpty()) }
        packs.forEach { pack ->
            assertEquals(pack.id, pack.keywordIds.size + pack.animationKeywordIds.size, pack.keywordNames.size)
            pack.keywordNames.forEach { assertTrue("${pack.id}: '$it'", it.isNotBlank() && it == it.trim()) }
        }
        assertEquals(listOf(267122, 281741), packs.first { it.id == "sexual_content" }.keywordIds.take(2))
        assertEquals(listOf("sex", "nudity"), packs.first { it.id == "sexual_content" }.keywordNames.take(2))
    }

    @Test
    fun `every keyword id has its name for matching a catalog row's keyword names (Spec 168 H1)`() {
        packs.forEach { pack ->
            assertEquals(pack.id, pack.keywordIds + pack.animationKeywordIds, pack.keywordNamesById.keys)
            pack.keywordNamesById.forEach { (id, name) ->
                assertTrue("${pack.id}: $id", ContentFilter.tokenize(name).isNotEmpty())
            }
        }
    }

    @Test
    fun `a pack with TMDB genre ids names them, so its page shows its genres (P10)`() {
        packs.filter { it.genreIds.isNotEmpty() }.forEach { assertTrue(it.id, it.genreNames.size >= it.genreIds.size) }
    }

    @Test
    fun `the D30, D32 and D33 allowlists ship their titles`() {
        val byId = packs.associateBy { it.id }
        assertEquals(setOf("movie:8587"), byId.getValue("crime").allowTitles)
        assertEquals(setOf("movie:1381071", "movie:238"), byId.getValue("war").allowTitles)
        assertEquals(setOf("movie:28288"), byId.getValue("lgbtq").allowTitles)
        assertEquals(setOf("movie:238"), byId.getValue("religion").allowTitles)
        assertEquals(listOf("The Lion King (1994)"), byId.getValue("crime").allowTitleNames)
        assertEquals(2, byId.getValue("war").allowTitleNames.size)
    }

    @Test
    fun `decided word scopes hold (D23, D29, R9-M2, R10-m5)`() {
        fun word(pack: String, text: String) = packs.first { it.id == pack }.words.firstOrNull { it.text == text }
        assertEquals(PackWord("sex", textToo = true, tagNameToo = false), word("sexual_content", "sex"))
        packs.forEach { assertEquals(it.id, null, word(it.id, "sexual")) }
        assertEquals(PackWord("sexual abuse"), word("abuse", "sexual abuse"))
        assertEquals(PackWord("dating", textToo = false), word("romance", "dating"))
        assertEquals(PackWord("campaign", textToo = false, tagNameToo = true), word("politics", "campaign"))
        assertEquals(PackWord("monster", textToo = false, tagNameToo = false), word("scary_kids", "monster"))
        assertEquals(null, word("scary_kids", "monsters"))
        assertEquals(PackWord("murder"), word("crime", "murder"))
        assertEquals(PackWord("war"), word("war", "war"))
        assertEquals(null, word("religion", "christian"))
    }

    @Test
    fun `the shipped packs pass the E3 cases and the allowlist exempts by TMDB id`() {
        val filter = ContentFilter(packs)
        fun hits(name: String, description: String? = null, key: String? = null) =
            filter.hits(FilterSubject(name, description = description, tmdbKey = key))
        assertEquals(emptyList<String>(), hits("Essex Boys", "Two friends in Sussex find a sextant."))
        assertEquals(emptyList<String>(), hits("Godzilla"))
        assertEquals(emptyList<String>(), hits("Christopher Robin"))
        assertEquals(emptyList<String>(), hits("Star Wars"))
        assertEquals(emptyList<String>(), hits("Treasure", "A legend dating back to 1600, a haunting song."))
        assertEquals(listOf("crime"), hits("The Lion King", "A murder."))
        assertEquals(emptyList<String>(), hits("The Lion King", "A murder.", key = "movie:8587"))
        // D32, D33: allowlisted for religion and war; still hidden by crime
        assertEquals(listOf("religion", "war", "crime"), hits("The Godfather", "A mafia war, a church and a murder."))
        assertEquals(listOf("crime"), hits("The Godfather", "A mafia war, a church and a murder.", key = "movie:238"))
    }

    @Test
    fun `Adult animation hits the adult cartoons' real TMDB keywords, not kids cartoons' (Spec 167 B)`() {
        // TMDB tv keyword ids and genre ids, fetched 2026-11-30.
        val adult = mapOf(
            "South Park" to setOf(1981, 8102, 8201, 9755, 9964, 11192, 11514, 12392, 155294, 155939, 161919, 179428, 193171, 230696, 276775, 325765),
            "Family Guy" to setOf(5713, 6071, 8201, 9755, 9964, 10041, 11192, 11514, 33353, 41393, 155294, 161919, 193171),
            "American Dad!" to setOf(591, 9951, 9964, 11514, 155294, 161919, 193171, 321874),
            "Rick and Morty" to setOf(4379, 4412, 7464, 9951, 10041, 10125, 14760, 161919, 170652, 173959, 194215, 252937),
            "BoJack Horseman" to setOf(726, 837, 894, 1541, 2673, 5627, 7464, 8201, 11192, 11477, 12396, 161919, 179418, 181324, 193171, 213742, 325771, 345917),
            "Archer" to setOf(470, 591, 4289, 6282, 10123, 14964, 161919, 193171, 210605, 212569, 282758, 319397, 320420, 322496, 325772, 325835),
            "Big Mouth" to setOf(704, 1525, 6054, 6513, 9964, 10683, 11192, 13035, 156777, 193171, 194055, 290589, 290913, 319397, 325765),
            "The Simpsons" to setOf(4368, 6071, 6513, 8201, 9755, 10041, 10873, 11192, 11514, 18035, 155294, 161919, 193171, 208349, 283953)
        )
        // Live action carrying "crude humor" (9964): never this pack (TMDB, 2026-11-30).
        val liveAction = mapOf(
            "Scary Movie" to (setOf(35) to setOf(6270, 6259, 2101, 8201, 9755, 9964, 11931, 12339, 12416, 14964, 179430, 243617, 249969, 309974, 324713, 325809)),
            "Ghostbusters II" to (setOf(35, 14) to setOf(613, 242, 5918, 6152, 3335, 3093, 11627, 3092, 2035, 5484, 9663, 3977, 9964, 14768, 15043, 33386, 33519, 33556, 155851, 162632, 162846, 164246, 172320, 172327, 172339, 212776, 288025, 289108, 309974, 325765)),
            "It's Always Sunny in Philadelphia" to (setOf(35) to setOf(276, 380, 970, 3230, 8631, 9964, 10041, 10123, 10235, 11475, 193171, 277050, 285576, 325815, 325849))
        )
        val kids = mapOf(
            "Bluey" to setOf(6054, 6513, 9825, 15162, 18035, 155644, 157955, 197692, 208349, 288816, 319357, 325782, 325856),
            "Peppa Pig" to setOf(4931, 6513, 18035, 18165),
            "PAW Patrol" to setOf(11107, 15162, 18031, 178898, 220019, 278823, 278856, 370572)
        )
        val filter = ContentFilter(packs.filter { it.id == "adult_animation" })
        fun hits(name: String, keywords: Set<Int>) = filter.hits(
            FilterSubject(name, tags = TitleTags(setOf(16, 35), keywords, emptyList(), "en", adult = false))
        )
        adult.forEach { (name, keywords) -> assertEquals(name, listOf("adult_animation"), hits(name, keywords)) }
        // Big Mouth has no "adult animation" tag: only the animation-gated humour tags catch it.
        assertEquals(
            emptyList<String>(),
            filter.hits(FilterSubject("Big Mouth", tags = TitleTags(setOf(35), adult.getValue("Big Mouth"), emptyList(), "en", adult = false)))
        )
        liveAction.forEach { (name, tagged) ->
            val (genres, keywords) = tagged
            assertEquals(name, emptyList<String>(), filter.hits(FilterSubject(name, tags = TitleTags(genres, keywords, emptyList(), "en", adult = false))))
            // With the gated keywords' names too: names never bypass the gate.
            val names = keywords.map { if (it == 9964) "crude humor" else if (it == 11192) "adult humor" else "k$it" }
            assertEquals(name, emptyList<String>(), filter.hits(FilterSubject(name, tags = TitleTags(genres, keywords, names, "en", adult = false))))
        }
        kids.forEach { (name, keywords) -> assertEquals(name, emptyList<String>(), hits(name, keywords)) }
        // Words reach a title with no tags (no TMDB key), and a keyword's name with an unknown id.
        assertEquals(listOf("adult_animation"), filter.hits(FilterSubject("Tuca", description = "An adult animated comedy.")))
        assertEquals(listOf("adult_animation"), filter.hits(FilterSubject("Tuca", description = "Adult cartoons for late nights.")))
        assertEquals(
            listOf("adult_animation"),
            filter.hits(FilterSubject("X", tags = TitleTags(setOf(35), setOf(999_999), listOf("adult animation"), "en", adult = false)))
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun `an allowlist entry of an unknown kind is rejected`() {
        BuiltInPacks.parse(
            """{"packs":[{"id":"x","words":["a"],"allowTitles":[{"kind":"film","tmdbId":1,"name":"X"}]}]}"""
        )
    }

    companion object {
        // Unit tests run with the module directory as the working directory.
        const val ASSET = "src/main/assets/content_filter_packs.json"
        const val STRINGS = "src/main/res/values/strings.xml"
    }
}
