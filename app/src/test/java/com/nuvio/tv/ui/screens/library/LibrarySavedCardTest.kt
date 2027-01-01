package com.nuvio.tv.ui.screens.library

import com.nuvio.tv.domain.model.LibraryEntry
import com.nuvio.tv.ui.screens.home.HeroCarouselRow
import com.nuvio.tv.ui.util.asStable
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Spec 208: where Back from Details finds the card left, once its rows changed. */
class LibrarySavedCardTest {

    private val today = "history:today"
    private val week = "history:week"

    @Test
    fun `a card still in its row is found there, though an earlier row holds its title too`() {
        val rows = listOf(row(today, "a", "b"), row(HISTORY_HIDDEN_KEY, "c", "b"))
        assertEquals(HISTORY_HIDDEN_KEY to 1, savedCardPlace(rows, saved(HISTORY_HIDDEN_KEY, 0, "b"), isHistory = true))
    }

    @Test
    fun `a History title is followed to another row, also when its own row left`() {
        assertEquals(today to 0, savedCardPlace(listOf(row(today, "b", "a"), row(week, "c")), saved(week, 1, "b"), isHistory = true))
        assertEquals(today to 0, savedCardPlace(listOf(row(today, "b", "a")), saved(week, 0, "b"), isHistory = true))
    }

    @Test
    fun `a title marked watched is not followed to another shelf`() {
        val rows = listOf(row("all:not_watched", "a", "c"), row("all:watched", "b"))
        assertEquals("all:not_watched" to 1, savedCardPlace(rows, saved("all:not_watched", 1, "b"), isHistory = false))
    }

    @Test
    fun `a title gone gives its place, the last card once the row is shorter, nothing without the row`() {
        assertEquals(today to 1, savedCardPlace(listOf(row(today, "a", "b")), saved(today, 2, "c"), isHistory = true))
        assertNull(savedCardPlace(listOf(row(today, "a", "b")), saved(week, 0, "c"), isHistory = true))
    }

    private fun saved(rowKey: String, index: Int, id: String) = LibrarySavedCard(rowKey, index, libraryCard(rowKey, entry(id)).key)

    private fun row(key: String, vararg ids: String) = LibraryShelfRow(
        row = HeroCarouselRow(key = key, title = key, globalRowIndex = 0, items = ids.map { libraryCard(key, entry(it)) }.asStable()),
        entries = emptyMap()
    )

    private fun entry(id: String) = LibraryEntry(
        id = id,
        type = "movie",
        name = id,
        poster = null,
        background = null,
        logo = null,
        description = null,
        releaseInfo = null,
        imdbRating = null,
        genres = emptyList(),
        addonBaseUrl = null
    )
}
