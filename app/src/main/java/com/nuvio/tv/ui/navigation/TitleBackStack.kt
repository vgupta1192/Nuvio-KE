package com.nuvio.tv.ui.navigation

import android.os.Bundle
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavHostController

/**
 * A launch from outside (the launcher's Watch Next row) puts one title's screens on top of another's, so every
 * way back finds its entry by title, never by route pattern: the pattern matches any title's screen.
 */

/** Details' saved mark: the content it last opened sources for ([contentKey]). */
private const val OPENED_CONTENT_KEY = "openedContent"

private fun contentKey(type: String, id: String) = "${type.lowercase()}|$id"

/**
 * Called when Details opens a title's sources. Its route id can differ from the content id those screens carry
 * (a tmdb: card plays under its IMDb id), so the way back needs the mark to know its own Details.
 */
internal fun NavBackStackEntry.markOpenedContent(contentType: String, contentId: String?) {
    if (!contentId.isNullOrBlank()) savedStateHandle[OPENED_CONTENT_KEY] = contentKey(contentType, contentId)
}

/** The topmost Details of this title (same item id and, when both are known, type; or marked as having opened it). */
internal fun NavHostController.detailEntryOf(contentId: String, contentType: String): NavBackStackEntry? {
    if (contentId.isBlank()) return null
    return currentBackStack.value.lastOrNull { entry ->
        if (entry.destination.route != Screen.Detail.route) return@lastOrNull false
        val itemId = entry.arguments?.getString("itemId").orEmpty()
        val itemType = entry.arguments?.getString("itemType").orEmpty()
        val sameItem = itemId == contentId &&
            (itemType.isBlank() || contentType.isBlank() || itemType.equals(contentType, ignoreCase = true))
        sameItem || entry.savedStateHandle.get<String>(OPENED_CONTENT_KEY) == contentKey(contentType, contentId)
    }
}

/** Pops everything above [entry]: in one call when it is the topmost of its route, else screen by screen. */
internal fun NavHostController.popBackTo(entry: NavBackStackEntry) {
    val stack = currentBackStack.value
    if (stack.none { it.id == entry.id }) return
    val route = entry.destination.route
    if (route != null && stack.last { it.destination.route == route }.id == entry.id) {
        popBackStack(route, inclusive = false)
        return
    }
    while (currentBackStackEntry?.id != entry.id) {
        if (!popBackStack()) return
    }
}

/**
 * Back from a source list or player that does not return to an episode in Details (a movie, or a session started
 * outside Details). Started from Home or the launcher ([returnToHomeOnBack]) it leaves for the title's own Details
 * when that is open, else Home, never another title's screen below; else the screen below.
 */
internal fun NavHostController.leaveTitle(contentId: String, contentType: String, returnToHomeOnBack: Boolean) {
    if (returnToHomeOnBack) {
        detailEntryOf(contentId, contentType)?.let { return popBackTo(it) }
        if (popBackStack(Screen.Home.route, inclusive = false)) return
    }
    popBackStack()
}

/**
 * Player -> its own source list: pops to the topmost Stream entry of the title, and of the episode when both name
 * one, in [playerArgs]; false = none.
 */
internal fun NavHostController.popBackToSourcesOf(playerArgs: Bundle?): Boolean {
    val key = playerArgs?.sourcesKey() ?: return false
    val playerVideo = playerArgs.videoIdOrNull()
    val entry = currentBackStack.value.lastOrNull {
        it.destination.route == Screen.Stream.route && it.arguments?.sourcesKey() == key &&
            it.arguments?.videoIdOrNull().let { video -> video == null || playerVideo == null || video == playerVideo }
    } ?: return false
    popBackTo(entry)
    return true
}

/**
 * What a Stream or Player route plays: its content id, else the video id's first part, which is the content id
 * the Stream screen gives the player for a route without one.
 */
private fun Bundle.sourcesKey(): String? =
    getString("contentId")?.takeIf { it.isNotBlank() }
        ?: videoIdOrNull()?.substringBefore(':')?.takeIf { it.isNotBlank() }

private fun Bundle.videoIdOrNull(): String? = getString("videoId")?.takeIf { it.isNotBlank() }

/**
 * A press's navigation: dropped once [from] is no longer the current screen. The outgoing screen stays composed and
 * can take a second OK during the route fade, which would open the same page twice.
 */
internal fun NavHostController.navigateFrom(from: NavBackStackEntry, route: String) {
    if (currentBackStackEntry?.id == from.id) navigate(route)
}
