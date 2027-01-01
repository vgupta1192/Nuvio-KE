package com.nuvio.tv.ui.screens.home

import com.nuvio.tv.domain.artwork.artworkTitleKeys
import com.nuvio.tv.ui.artwork.BackdropArt

/**
 * Backdrop hand-off from a clicked card to the Detail screen, which shows it for the whole visit.
 * Click-time writers name the title ([updateForTitle]) where the route checks it
 * ([consumeForTitle]); the Home hero shows a debounced item, so its art is never the hand-off.
 */
object HeroBackdropState {
    @Volatile
    var currentHeroBackdropUrl: String? = null
        private set

    /**
     * The last backdrop displayed (survives navigation for seamless back transitions): its original address, and the
     * title's ids where the writer knows them, so coming back draws the title's pick again (Spec 211 P3).
     */
    @Volatile
    var lastDisplayed: BackdropArt? = null

    /** The (id, type) whose art [currentHeroBackdropUrl] is; null for an untitled [update]. */
    @Volatile
    private var selectedTitle: Pair<String, String>? = null

    fun update(url: String?) = write(url, title = null, titleKeys = emptySet())

    /** [titleKeys]: every id the writer knows the title by (`artworkTitleKeys`). */
    fun updateForTitle(id: String, type: String, url: String?, titleKeys: Set<String> = artworkTitleKeys(type, id)) =
        write(url, title = id to type, titleKeys)

    private fun write(url: String?, title: Pair<String, String>?, titleKeys: Set<String>) {
        selectedTitle = title
        currentHeroBackdropUrl = url
        if (!url.isNullOrBlank()) {
            lastDisplayed = BackdropArt(url, titleKeys)
        }
    }

    /** The hand-off URL only when [updateForTitle] wrote it for this title; always clears. */
    fun consumeForTitle(id: String, type: String): String? {
        val matches = selectedTitle == (id to type)
        val url = consumeAndClear()
        return url.takeIf { matches }
    }

    fun consumeAndClear(): String? {
        val url = currentHeroBackdropUrl
        currentHeroBackdropUrl = null
        selectedTitle = null
        return url
    }
}
