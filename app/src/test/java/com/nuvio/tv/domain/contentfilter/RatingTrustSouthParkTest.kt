package com.nuvio.tv.domain.contentfilter

import com.nuvio.tv.data.repository.NO_MDBLIST_AGE
import com.nuvio.tv.core.di.NetworkModule
import com.nuvio.tv.core.network.NetworkResult
import com.nuvio.tv.data.mapper.toDomain
import com.nuvio.tv.data.mapper.toDomainOrNull
import com.nuvio.tv.data.remote.dto.CatalogResponseDto
import com.nuvio.tv.data.remote.dto.MetaDto
import com.nuvio.tv.core.profile.ActiveRatingLimit
import com.nuvio.tv.data.repository.CatalogRatingFilter
import com.nuvio.tv.domain.model.CatalogRow
import com.nuvio.tv.domain.model.ContentRatingCap
import com.nuvio.tv.domain.model.ContentRatingCap.ALL_AGES
import com.nuvio.tv.domain.model.ContentRatingCap.MATURE
import com.nuvio.tv.domain.model.ContentRatingCap.OLDER_KIDS
import com.nuvio.tv.domain.model.ContentRatingCap.TEENS
import com.nuvio.tv.domain.model.ContentType
import com.nuvio.tv.domain.model.ContinueWatchingItem
import com.nuvio.tv.domain.model.Meta
import com.nuvio.tv.domain.model.MetaPreview
import com.nuvio.tv.domain.model.PosterShape
import com.nuvio.tv.domain.model.WatchProgress
import com.nuvio.tv.domain.model.isRatingAllowed
import com.nuvio.tv.domain.repository.MetaRepository
import com.nuvio.tv.ui.screens.detail.detailRatingBlock
import com.nuvio.tv.ui.screens.home.ContinueWatchingRatingGate
import com.nuvio.tv.ui.screens.home.CwRatingLookup
import com.nuvio.tv.ui.screens.home.HomeUiState
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Spec 167 A: a known US code cross-checked by the boards' median. Fixtures are TMDB `content_ratings`
 * fetched 2026-11-30 (South Park still carries the 2026-11-28 edit, US TV-Y), as AIOMetadata copies
 * them into `app_extras.certifications`.
 */
class RatingTrustSouthParkTest {

    private val southPark = mapOf(
        "US" to "TV-Y", "CA" to "14+", "FR" to "16", "RU" to "18+", "DE" to "16", "KR" to "19", "GB" to "U",
        "BR" to "18", "NL" to "16", "SE" to "15", "HU" to "18", "ES" to "18", "PH" to "SPG", "SG" to "M18",
        "TR" to "7+", "MX" to "C", "AU" to "MA 15+", "DK" to "15", "NO" to "18", "AT" to "16", "IE" to "18",
        "CH" to "0", "FI" to "K16", "TW" to "0+", "AR" to "SAM 16", "BE" to "14", "CL" to "I12", "GR" to "16",
        "IN" to "A", "ID" to "D", "IT" to "VM14", "BG" to "18", "LU" to "16", "MY" to "18", "NZ" to "16",
        "PL" to "16", "PT" to "12", "RO" to "15", "ZA" to "18", "TH" to "ส", "UA" to "0+", "PR" to "TV-MA"
    )
    private val dalmatians = mapOf(
        "US" to "TV-Y7", "BR" to "L", "DK" to "A", "NO" to "A", "SE" to "Från 7 år", "KR" to "ALL", "IE" to "G",
        "GB" to "U"
    )
    private val simpsons = mapOf(
        "DE" to "12", "CA" to "14+", "AU" to "M", "FR" to "12", "RU" to "18+", "KR" to "15", "GB" to "12",
        "BR" to "12", "PT" to "10AP", "LT" to "N-7", "ES" to "12", "IN" to "U/A 13+", "IL" to "12+", "US" to "TV-14",
        "SG" to "G", "DK" to "11", "PH" to "G", "MX" to "B", "NL" to "6", "IT" to "T", "TR" to "13+", "MY" to "U",
        "AT" to "12", "IE" to "12", "CH" to "12", "PL" to "12", "RO" to "12", "FI" to "S"
    )
    private val seinfeld = mapOf(
        "US" to "TV-PG", "AU" to "M", "RU" to "6+", "DE" to "12", "GB" to "15", "BR" to "12", "SG" to "PG",
        "PH" to "PG", "MY" to "P13", "NO" to "15", "DK" to "7", "FR" to "18", "ES" to "13", "CA" to "PG", "AT" to "14",
        "IE" to "15", "CH" to "16", "HU" to "16", "PL" to "16", "CZ" to "15+", "RO" to "15", "TW" to "12+",
        "MX" to "B", "TH" to "น 13+", "FI" to "K12", "KR" to "15"
    )
    private val yuGiOhGx = mapOf(
        "US" to "TV-Y", "GB" to "12", "BR" to "L", "HU" to "16", "DE" to "12", "PT" to "NR", "CA" to "C8",
        "IT" to "T", "TR" to "13+", "FR" to "12", "ES" to "13", "AT" to "14", "IE" to "15", "CH" to "16",
        "PL" to "16", "CZ" to "15+", "RO" to "15", "DK" to "15", "NO" to "6", "SE" to "Från 15 år", "AU" to "PG"
    )

    // ---- domain -----------------------------------------------------------------

    @Test
    fun `South Park's TV-Y is overruled by the boards' median`() {
        assertEquals(MATURE, ContentRatingCap.effectiveTierOf("TV-Y", southPark))
        assertFalse(isRatingAllowed("TV-Y", ALL_AGES, southPark))
        assertFalse(isRatingAllowed("TV-Y", OLDER_KIDS, southPark))
        assertFalse(isRatingAllowed("TV-Y", TEENS, southPark))
        assertTrue(isRatingAllowed("TV-Y", MATURE, southPark))
        // The US entry inside the map is cross-checked the same way.
        assertFalse(isRatingAllowed(null, ALL_AGES, southPark))
        assertEquals(MATURE, ContentRatingCap.effectiveTierOf("TV-Y", yuGiOhGx))
    }

    @Test
    fun `honest US ratings stay with the US code`() {
        // 101 Dalmatians: The Series, boards more lenient than US: never lowered.
        assertEquals(OLDER_KIDS, ContentRatingCap.effectiveTierOf("TV-Y7", dalmatians))
        assertTrue(isRatingAllowed("TV-Y7", OLDER_KIDS, dalmatians))
        // The Simpsons: blocked under Older kids, as before.
        assertEquals(TEENS, ContentRatingCap.effectiveTierOf("TV-14", simpsons))
        assertFalse(isRatingAllowed("TV-14", OLDER_KIDS, simpsons))
    }

    @Test
    fun `Seinfeld's TV-PG is now Mature (Arshad Q1, two tiers overrule)`() {
        assertEquals(MATURE, ContentRatingCap.effectiveTierOf("TV-PG", seinfeld))
        assertFalse(isRatingAllowed("TV-PG", TEENS, seinfeld))
    }

    @Test
    fun `the overrule gap is two tiers`() {
        val adults = mapOf("GB" to "18", "DE" to "18", "KR" to "19")
        val mature = mapOf("GB" to "15", "DE" to "16", "KR" to "15")
        val teens = mapOf("GB" to "12", "DE" to "12", "KR" to "12")
        // Gap 2: overruled.
        assertEquals(MATURE, ContentRatingCap.effectiveTierOf("TV-PG", mature))
        assertEquals(ContentRatingCap.ADULTS_ONLY, ContentRatingCap.effectiveTierOf("TV-14", adults))
        assertEquals(TEENS, ContentRatingCap.effectiveTierOf("TV-Y", teens))
        // Gap 1: the US code stands.
        assertEquals(OLDER_KIDS, ContentRatingCap.effectiveTierOf("TV-PG", teens))
        assertEquals(TEENS, ContentRatingCap.effectiveTierOf("TV-14", mature))
        assertEquals(MATURE, ContentRatingCap.effectiveTierOf("TV-MA", adults))
        assertTrue(ContentRatingCap.canBeOverruled(TEENS))
        assertFalse(ContentRatingCap.canBeOverruled(MATURE))
    }

    @Test
    fun `one harsh board cannot raise a title`() {
        val lenient = mapOf("GB" to "U", "KR" to "ALL", "BR" to "L", "DE" to "0")
        assertEquals(ALL_AGES, ContentRatingCap.effectiveTierOf("TV-Y", lenient + ("FR" to "18")))
        assertEquals(ALL_AGES, ContentRatingCap.effectiveTierOf("TV-Y", lenient + ("RU" to "18+") + ("IE" to "18")))
    }

    // ---- surfaces ---------------------------------------------------------------

    private fun preview(id: String, rating: String?, nonUs: Map<String, String>) = MetaPreview(
        id = id, type = ContentType.SERIES, name = id, poster = null, posterShape = PosterShape.POSTER,
        background = null, logo = null, description = null, releaseInfo = null, imdbRating = null,
        genres = emptyList(), ageRating = rating, nonUsRatings = nonUs
    )

    private fun row(vararg items: MetaPreview) = CatalogRow(
        addonId = "a", addonName = "A", addonBaseUrl = "https://addon.example", catalogId = "c",
        catalogName = "C", type = ContentType.SERIES, items = items.toList()
    )

    private val json = NetworkModule.provideWireJson()

    /** `app_extras` as AIOMetadata sends it, so every surface below gets what the parser keeps. */
    private fun extras(rating: String, nonUs: Map<String, String>) = buildJsonObject {
        put("certification", rating)
        put("certifications", JsonObject(nonUs.mapValues { JsonPrimitive(it.value) }))
    }

    /** A catalog item through the catalog DTO serializer and mapper (and back through the disk cache). */
    private fun parsedPreview(id: String, rating: String, nonUs: Map<String, String>): MetaPreview {
        val body = buildJsonObject {
            put("metas", JsonArray(listOf(buildJsonObject {
                put("id", id); put("type", "series"); put("name", id); put("app_extras", extras(rating, nonUs))
            })))
        }
        val dto = json.decodeFromString(CatalogResponseDto.serializer(), body.toString())
        val cached = json.decodeFromString(CatalogResponseDto.serializer(), json.encodeToString(CatalogResponseDto.serializer(), dto))
        return cached.metas.single()!!.toDomainOrNull("series")!!
    }

    /** An addon meta through MetaDto and MetaMapper. */
    private fun meta(rating: String, nonUs: Map<String, String>): Meta {
        val body = buildJsonObject {
            put("id", "tt0121955"); put("type", "series"); put("name", "South Park"); put("app_extras", extras(rating, nonUs))
        }
        return json.decodeFromString(MetaDto.serializer(), body.toString()).toDomain()
    }

    @Test
    fun `catalog rows and Search lookups hide South Park under kids caps`() = runTest {
        val metaRepository = mockk<MetaRepository>()
        // Search: the row carries no rating; the addon meta has US TV-Y and the boards.
        coEvery { metaRepository.getMeta(any(), any(), "search-sp") } returns
            flowOf(NetworkResult.Success(meta("TV-Y", southPark)))
        // Positive control: an honest kids series looked up the same way stays (a failed lookup would hide it).
        coEvery { metaRepository.getMeta(any(), any(), "search-dal") } returns
            flowOf(NetworkResult.Success(meta("TV-Y7", dalmatians)))
        val filter = CatalogRatingFilter(metaRepository, NO_MDBLIST_AGE)
        listOf(ALL_AGES, OLDER_KIDS).forEach { cap ->
            val catalog = filter.filter(
                row(parsedPreview("sp", "TV-Y", southPark), parsedPreview("dal", "TV-Y7", dalmatians)), cap, lookUpUnratedSeries = false
            )
            assertEquals(cap.name, if (cap == ALL_AGES) emptyList() else listOf("dal"), catalog.items.map { it.id })
            val search = filter.filter(
                row(preview("search-sp", null, emptyMap()), preview("search-dal", null, emptyMap())), cap,
                lookUpUnratedSeries = true
            )
            assertEquals(cap.name, if (cap == ALL_AGES) emptyList() else listOf("search-dal"), search.items.map { it.id })
        }
    }

    @Test
    fun `a catalog row hides Seinfeld under Teens (Arshad Q1)`() = runTest {
        val out = CatalogRatingFilter(mockk(), NO_MDBLIST_AGE).filter(
            row(parsedPreview("seinfeld", "TV-PG", seinfeld), parsedPreview("simpsons", "TV-14", simpsons)),
            TEENS,
            lookUpUnratedSeries = false
        )
        assertEquals(listOf("simpsons"), out.items.map { it.id })
    }

    @Test
    fun `Detail blocks South Park under kids caps`() {
        listOf(ALL_AGES, OLDER_KIDS).forEach { cap ->
            val block = detailRatingBlock(meta("TV-Y", southPark), ActiveRatingLimit(cap, "JxJxA"), fromTmdbFallback = false)
            assertEquals(cap.name, 15, block?.abroadAge)
        }
    }

    @Test
    fun `Continue Watching hides South Park under kids caps`() = runTest {
        fun progress(id: String) = ContinueWatchingItem.InProgress(
            WatchProgress(
                contentId = id, contentType = "series", name = id, poster = null, backdrop = null,
                logo = null, videoId = "$id:1:1", season = 1, episode = 1, episodeTitle = null, position = 1,
                duration = 10, lastWatched = 1
            )
        )
        val answers = mapOf("sp" to CwRatingLookup.Found("TV-Y", southPark), "dal" to CwRatingLookup.Found("TV-Y7", dalmatians))
        // Positive control: Dalmatians, resolved by the same lookup, stays under Older kids.
        listOf(ALL_AGES to emptyList(), OLDER_KIDS to listOf("dal")).forEach { (cap, expected) ->
            val source = MutableStateFlow(HomeUiState(continueWatchingItems = listOf(progress("sp"), progress("dal"))))
            val gated = ContinueWatchingRatingGate(backgroundScope, { cap }) { _, id -> answers.getValue(id) }.gate(source)
            runCurrent()
            assertEquals(
                cap.name,
                expected,
                gated.value.continueWatchingItems.map { (it as ContinueWatchingItem.InProgress).progress.contentId }
            )
        }
    }
}
