package com.nuvio.tv.ui.screens.library

import com.nuvio.tv.domain.model.LibraryEntry
import com.nuvio.tv.ui.screens.home.heroBackdropOf
import org.junit.Assert.assertEquals
import org.junit.Test

/** Spec 170 F1: a Library card saved with only a poster (MDBList, Simkl) heroes on its meta's backdrop. */
class LibraryHeroBackdropTest {

    private fun entry(background: String?) = LibraryEntry(
        id = "tt0111161",
        type = "movie",
        name = "The Shawshank Redemption",
        poster = POSTER,
        background = background,
        logo = null,
        description = null,
        releaseInfo = null,
        imdbRating = null,
        genres = emptyList(),
        addonBaseUrl = null
    )

    @Test
    fun `a card with no background takes the meta backdrop`() {
        val item = libraryCard("shelf", entry(background = null)).withMetaBackdrop(META_BACKDROP)
        assertEquals(META_BACKDROP, heroBackdropOf(item.heroPreview))
    }

    @Test
    fun `a card with no background and no meta backdrop keeps its poster`() {
        val item = libraryCard("shelf", entry(background = null)).withMetaBackdrop(null)
        assertEquals(POSTER, heroBackdropOf(item.heroPreview))
    }

    @Test
    fun `a card with its own background keeps it`() {
        val item = libraryCard("shelf", entry(background = OWN_BACKDROP)).withMetaBackdrop(META_BACKDROP)
        assertEquals(OWN_BACKDROP, heroBackdropOf(item.heroPreview))
    }

    private companion object {
        const val POSTER = "https://image.tmdb.org/t/p/w500/poster.jpg"
        const val META_BACKDROP = "https://image.tmdb.org/t/p/original/meta-backdrop.jpg"
        const val OWN_BACKDROP = "https://image.tmdb.org/t/p/original/own-backdrop.jpg"
    }
}
