package com.nuvio.tv.ui.screens.detail

import com.nuvio.tv.core.profile.ActiveRatingLimit
import com.nuvio.tv.domain.model.ContentRatingCap
import com.nuvio.tv.domain.model.ContentType
import com.nuvio.tv.domain.model.Meta
import com.nuvio.tv.domain.model.PosterShape
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Spec 64 K2b: which titles Detail opens under the active profile's rating limit (D13). */
class DetailRatingGateTest {
    private val olderKids = ActiveRatingLimit(ContentRatingCap.OLDER_KIDS, "Zayn")

    @Test
    fun `no limit opens every title, rated or not`() {
        assertNull(detailRatingBlock(meta("NC-17"), limit = null, fromTmdbFallback = false))
        assertNull(detailRatingBlock(meta(null), limit = null, fromTmdbFallback = false))
        assertNull(detailRatingBlock(meta("15"), limit = null, fromTmdbFallback = true))
    }

    @Test
    fun `a rating within the limit opens`() {
        assertNull(detailRatingBlock(meta("PG"), olderKids, fromTmdbFallback = false))
        assertNull(detailRatingBlock(meta("TV-Y"), olderKids, fromTmdbFallback = false))
    }

    @Test
    fun `a rating over the limit blocks with that rating, normalised`() {
        assertEquals(
            DetailRatingBlock(title = "Tears of Steel", rating = "PG-13", limit = olderKids),
            detailRatingBlock(meta(" pg-13 "), olderKids, fromTmdbFallback = false)
        )
    }

    @Test
    fun `unknown, NR and non-US ratings block as unrated`() {
        listOf(null, "", "NR", "15", "PG13").forEach { rating ->
            assertEquals(
                rating.toString(),
                DetailRatingBlock(title = "Tears of Steel", rating = null, limit = olderKids),
                detailRatingBlock(meta(rating), olderKids, fromTmdbFallback = false)
            )
        }
    }

    @Test
    fun `boards that overrule the US rating name the age they rate it (Spec 167 A)`() {
        val teensLimit = ActiveRatingLimit(ContentRatingCap.TEENS, "Zayn")
        assertEquals(
            DetailRatingBlock(title = "Tears of Steel", rating = "TV-PG", limit = teensLimit, abroadAge = 15),
            detailRatingBlock(meta("TV-PG", mapOf("GB" to "15", "DE" to "16", "KR" to "15")), teensLimit, fromTmdbFallback = false)
        )
        assertEquals(
            DetailRatingBlock(title = "Tears of Steel", rating = "TV-Y", limit = olderKids, abroadAge = 18),
            detailRatingBlock(meta("TV-Y", mapOf("GB" to "18", "DE" to "18", "KR" to "19")), olderKids, fromTmdbFallback = false)
        )
        assertEquals(
            DetailRatingBlock(title = "Tears of Steel", rating = "TV-Y", limit = olderKids, abroadAge = 10),
            detailRatingBlock(meta("TV-Y", mapOf("GB" to "12", "DE" to "12", "KR" to "12")), olderKids, fromTmdbFallback = false)
        )
        // The US code from the map's own US entry is cross-checked the same way.
        assertEquals(
            DetailRatingBlock(title = "Tears of Steel", rating = "TV-Y", limit = olderKids, abroadAge = 15),
            detailRatingBlock(
                meta(null, mapOf("US" to "TV-Y", "GB" to "15", "DE" to "16", "KR" to "15")),
                olderKids,
                fromTmdbFallback = false
            )
        )
        // A US rating above the limit that the boards do not overrule keeps the plain copy.
        assertEquals(
            DetailRatingBlock(title = "Tears of Steel", rating = "TV-14", limit = olderKids),
            detailRatingBlock(meta("TV-14", mapOf("GB" to "12", "DE" to "12", "KR" to "15")), olderKids, fromTmdbFallback = false)
        )
    }

    @Test
    fun `a TMDB fallback meta blocks as unrated even with an allowed-looking rating`() {
        assertEquals(
            DetailRatingBlock(title = "Tears of Steel", rating = null, limit = olderKids),
            detailRatingBlock(meta("PG"), olderKids, fromTmdbFallback = true)
        )
    }

    @Test
    fun `non-US ratings decide when the US rating is unknown, blocking as unrated (Spec 102 D4)`() {
        val olderKidsBoards = mapOf("GB" to "PG", "DE" to "6", "KR" to "7")
        assertNull(detailRatingBlock(meta("NR", olderKidsBoards), olderKids, fromTmdbFallback = false))
        assertEquals(
            DetailRatingBlock(title = "Tears of Steel", rating = null, limit = olderKids),
            detailRatingBlock(meta(null, olderKidsBoards + ("FR" to "16")), olderKids, fromTmdbFallback = false)
        )
        // A known US code in the map is shown as the rating.
        assertEquals(
            DetailRatingBlock(title = "Tears of Steel", rating = "TV-MA", limit = olderKids),
            detailRatingBlock(meta(null, olderKidsBoards + ("US" to "tv-ma")), olderKids, fromTmdbFallback = false)
        )
        // A TMDB fallback meta's map is ignored.
        assertEquals(
            DetailRatingBlock(title = "Tears of Steel", rating = null, limit = olderKids),
            detailRatingBlock(meta(null, olderKidsBoards), olderKids, fromTmdbFallback = true)
        )
    }

    private fun meta(ageRating: String?, nonUs: Map<String, String> = emptyMap()) = Meta(
        id = "tt1", type = ContentType.MOVIE, name = "Tears of Steel", poster = null, posterShape = PosterShape.POSTER,
        background = null, logo = null, description = null, releaseInfo = null, imdbRating = null,
        genres = emptyList(), runtime = null, director = emptyList(), writer = emptyList(), cast = emptyList(),
        castMembers = emptyList(), videos = emptyList(), country = null, awards = null, language = null,
        links = emptyList(), ageRating = ageRating, nonUsRatings = nonUs
    )

    @Test
    fun `190 an unrated title opens on an MDBList tier within the limit, else blocks as unrated`() {
        val teens = ActiveRatingLimit(ContentRatingCap.TEENS, "Zayn")
        assertNull(detailRatingBlock(meta(null), teens, fromTmdbFallback = false, mdbListTier = ContentRatingCap.TEENS))
        assertEquals(
            DetailRatingBlock(title = "Tears of Steel", rating = null, limit = teens),
            detailRatingBlock(meta(null), teens, fromTmdbFallback = false, mdbListTier = ContentRatingCap.MATURE)
        )
        assertEquals(
            DetailRatingBlock(title = "Tears of Steel", rating = "TV-MA", limit = teens),
            detailRatingBlock(meta("TV-MA"), teens, fromTmdbFallback = false, mdbListTier = ContentRatingCap.TEENS)
        )
        assertEquals(
            "a TMDB fallback meta never takes MDBList's tier",
            DetailRatingBlock(title = "Tears of Steel", rating = null, limit = teens),
            detailRatingBlock(meta(null), teens, fromTmdbFallback = true, mdbListTier = ContentRatingCap.TEENS)
        )
    }

    @Test
    fun `190 MDBList is asked only for an unplaceable addon meta under a Teens or higher limit`() {
        val teens = ActiveRatingLimit(ContentRatingCap.TEENS, "Zayn")
        assertTrue(asksMdbListAge(meta(null), teens, fromTmdbFallback = false))
        assertTrue(asksMdbListAge(meta("NR"), ActiveRatingLimit(ContentRatingCap.ADULTS_ONLY, "Zayn"), fromTmdbFallback = false))
        assertFalse(asksMdbListAge(meta(null), olderKids, fromTmdbFallback = false))
        assertFalse(asksMdbListAge(meta(null), null, fromTmdbFallback = false))
        assertFalse(asksMdbListAge(meta(null), teens, fromTmdbFallback = true))
        assertFalse(asksMdbListAge(meta("PG-13"), teens, fromTmdbFallback = false))
        assertFalse(asksMdbListAge(meta(null, mapOf("GB" to "12A", "DE" to "12", "KR" to "12")), teens, fromTmdbFallback = false))
    }
}
