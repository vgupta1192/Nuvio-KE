package com.nuvio.tv.core.server

import android.app.Application
import com.nuvio.tv.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Spec 192 T4c: the phone page's TMDB quick chips are page JS inside a Kotlin raw string, which
 * `scan_literals.py` skips; every label must come from the TV editor's translated keys, JS-escaped.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class AddonWebPageChipsTest {

    private val chipKeys = listOf(
        R.string.collections_editor_language_english, R.string.collections_editor_language_korean,
        R.string.collections_editor_language_japanese, R.string.collections_editor_language_hindi,
        R.string.collections_editor_language_spanish,
        R.string.collections_editor_country_us, R.string.collections_editor_country_korea,
        R.string.collections_editor_country_japan, R.string.collections_editor_country_india,
        R.string.collections_editor_country_uk, R.string.collections_editor_country_canada,
        R.string.collections_editor_country_australia, R.string.collections_editor_country_germany,
        R.string.collections_editor_keyword_superhero, R.string.collections_editor_keyword_based_on_novel,
        R.string.collections_editor_keyword_time_travel, R.string.collections_editor_keyword_space,
        R.string.collections_editor_tmdb_genre_action, R.string.collections_editor_tmdb_genre_adventure,
        R.string.collections_editor_tmdb_genre_animation, R.string.collections_editor_tmdb_genre_comedy,
        R.string.collections_editor_tmdb_genre_horror, R.string.collections_editor_tmdb_genre_scifi,
        R.string.collections_editor_tmdb_genre_drama, R.string.collections_editor_tmdb_genre_crime,
        R.string.collections_editor_tmdb_genre_reality
    )

    @Test
    @Config(qualifiers = "de")
    fun `every quick chip renders in the page language`() {
        val html = assertChipsRendered()
        listOf("'Korean'", "'Germany'", "'Time Travel'", "'Adventure'").forEach { english ->
            assertFalse("English chip $english left in the page", html.contains(english))
        }
    }

    /** fr's "D'après un roman" holds an apostrophe: the JS string literal must carry it escaped. */
    @Test
    @Config(qualifiers = "fr")
    fun `a label with an apostrophe stays one JS string`() {
        val html = assertChipsRendered()
        val novel = RuntimeEnvironment.getApplication().getString(R.string.collections_editor_keyword_based_on_novel)
        assertTrue("fixture: fr label has an apostrophe", novel.contains('\''))
        assertTrue(html.contains("['" + novel.replace("'", "\\'") + "', 'tmdb-keywords', '818']"))
    }

    /** Spec 201 L10-07: a profile that shares the primary's Home rows cannot save hiding a collection. */
    @Test
    fun `only a page that manages catalogs offers to hide collections`() {
        val context = RuntimeEnvironment.getApplication()
        val hideAll = "onclick=\"disableAllCollections()\""
        assertTrue(AddonWebPage.getHtml(context, AddonWebConfigMode.FULL).contains(hideAll))
        val collectionsOnly = AddonWebPage.getHtml(context, AddonWebConfigMode.COLLECTIONS_ONLY)
        assertFalse(collectionsOnly.contains(hideAll))
        assertTrue(collectionsOnly.contains("var allowCatalogManagement = false;"))
    }

    /** Every chip key's label appears as a quoted JS string; returns the page. */
    private fun assertChipsRendered(): String {
        val context = RuntimeEnvironment.getApplication()
        val html = AddonWebPage.getHtml(context)
        val missing = chipKeys.map { context.getString(it).jsEscaped() }.filterNot { html.contains("'$it', '") }
        assertEquals(emptyList<String>(), missing)
        return html
    }
}
