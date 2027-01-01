package com.nuvio.tv.ui.screens.detail

import com.nuvio.tv.core.tracking.TrackingListStatus
import com.nuvio.tv.core.tracking.TrackingListStatus.COMPLETED
import com.nuvio.tv.core.tracking.TrackingListStatus.DROPPED
import com.nuvio.tv.core.tracking.TrackingListStatus.ON_HOLD
import com.nuvio.tv.core.tracking.TrackingListStatus.PLAN_TO_WATCH
import com.nuvio.tv.core.tracking.TrackingListStatus.WATCHING
import com.nuvio.tv.core.tracking.TrackingListStatus.WAITING
import com.nuvio.tv.core.tracking.TrackingProviderId
import com.nuvio.tv.data.simkl.SimklListing
import com.nuvio.tv.data.wetrakr.WeTrakrListing
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Spec 106 F1, F1b, F2: which lists the picker offers, where it opens, and what the Remove confirm names. */
class DetailSimklListPickerTest {
    private fun picker(list: TrackingListStatus?, isMovie: Boolean = false, focusRemove: Boolean = false) =
        SimklListPickerUi(isMovie, SimklListing(list), focusRemove = focusRemove)

    @Test
    fun `a series gets all five lists in Simkl's order, a film three`() {
        assertEquals(listOf(WATCHING, PLAN_TO_WATCH, ON_HOLD, COMPLETED, DROPPED), simklPickerLists(isMovie = false))
        assertEquals(listOf(PLAN_TO_WATCH, COMPLETED, DROPPED), simklPickerLists(isMovie = true))
    }

    @Test
    fun `the picker opens on the current list, else Plan to watch, or on Remove after a Cancel`() {
        assertEquals(ON_HOLD, simklPickerFocus(picker(ON_HOLD)))
        assertEquals(PLAN_TO_WATCH, simklPickerFocus(picker(null, isMovie = true)))
        // A film Simkl lists as Watching (no such row for films) opens on Plan to watch.
        assertEquals(PLAN_TO_WATCH, simklPickerFocus(picker(WATCHING, isMovie = true)))
        assertNull(simklPickerFocus(picker(COMPLETED, focusRemove = true)))
        // Nothing to remove: no Remove row to land on.
        assertEquals(PLAN_TO_WATCH, simklPickerFocus(picker(null, focusRemove = true)))
    }

    @Test
    fun `the confirm names each loss only when there is one`() {
        fun body(watched: Int, rating: Int?, isMovie: Boolean = false) =
            simklRemovalBody(SimklListing(WATCHING, watched, rating), isMovie)
        assertEquals(SimklRemovalBody.EPISODES_AND_RATING, body(2, 8))
        assertEquals(SimklRemovalBody.EPISODES, body(2, null))
        assertEquals(SimklRemovalBody.RATING, body(0, 8))
        assertEquals(SimklRemovalBody.FILM_AND_RATING, body(1, 8, isMovie = true))
        assertEquals(SimklRemovalBody.FILM, body(1, null, isMovie = true))
        assertEquals(SimklRemovalBody.LIST, body(0, null))
    }

    @Test
    fun `Dropped is offered to keep what goes, unless nothing goes or it is on Dropped`() {
        assertTrue(simklRemovalKeepHint(SimklListing(COMPLETED, watched = 3), isMovie = false))
        assertFalse(simklRemovalKeepHint(SimklListing(WATCHING), isMovie = false))
        assertFalse(simklRemovalKeepHint(SimklListing(DROPPED, watched = 3, rating = 6), isMovie = false))
    }

    @Test
    fun `only a loss beyond a bare Plan to watch asks first`() {
        assertFalse(SimklListing(null).removalNeedsConfirm)
        assertFalse(SimklListing(PLAN_TO_WATCH).removalNeedsConfirm)
        assertTrue(SimklListing(PLAN_TO_WATCH, rating = 5).removalNeedsConfirm)
        assertTrue(SimklListing(PLAN_TO_WATCH, watched = 1).removalNeedsConfirm)
        assertTrue(SimklListing(DROPPED).removalNeedsConfirm)
        // A title Simkl lists twice is refused anyway: no confirm first.
        assertTrue(SimklListPickerUi(false, SimklListing(COMPLETED, watched = 3)).removalNeedsConfirm)
        assertFalse(SimklListPickerUi(false, SimklListing(COMPLETED, watched = 3, duplicated = true)).removalNeedsConfirm)
    }

    // Spec 166 W2b: WeTrakr's statuses (mockup F1/F2, D13-D15).

    private fun weTrakr(list: TrackingListStatus?, isMovie: Boolean = false, onWatched: Boolean = false, watched: Int = 0) =
        weTrakrPickerUi(isMovie, WeTrakrListing(list, onWatched, watched))

    @Test
    fun `WeTrakr offers a film three statuses and a series five, Waiting only as the current one`() {
        assertEquals(listOf(PLAN_TO_WATCH, COMPLETED, DROPPED), weTrakr(null, isMovie = true).lists)
        assertEquals(listOf(WATCHING, PLAN_TO_WATCH, ON_HOLD, COMPLETED, DROPPED), weTrakr(WATCHING).lists)
        val waiting = weTrakr(WAITING, onWatched = true, watched = 8)
        assertEquals(listOf(WATCHING, PLAN_TO_WATCH, WAITING, ON_HOLD, COMPLETED, DROPPED), waiting.lists)
        assertFalse(waiting.isPickable(WAITING))
        assertTrue(waiting.isPickable(DROPPED))
        // Simkl's picker never offers it.
        assertFalse(WAITING in picker(WATCHING).lists)
        assertEquals(TrackingProviderId.WETRAKR, waiting.tracker)
        assertEquals(TrackingProviderId.SIMKL, picker(null).tracker)
    }

    @Test
    fun `WeTrakr's picker opens on the current status, Waiting's on Plan to watch`() {
        assertEquals(WATCHING, simklPickerFocus(weTrakr(WATCHING)))
        assertEquals(PLAN_TO_WATCH, simklPickerFocus(weTrakr(WAITING, watched = 3)))
        assertEquals(PLAN_TO_WATCH, simklPickerFocus(weTrakr(null, isMovie = true)))
    }

    @Test
    fun `WeTrakr asks first only when the removal deletes plays, and names them`() {
        assertFalse(weTrakr(PLAN_TO_WATCH).removalNeedsConfirm)
        assertFalse(weTrakr(DROPPED).removalNeedsConfirm)
        assertTrue(weTrakr(WATCHING, watched = 2).removalNeedsConfirm)
        assertTrue(weTrakr(COMPLETED, isMovie = true, onWatched = true, watched = 1).removalNeedsConfirm)
        assertTrue(weTrakr(WAITING).removalNeedsConfirm)
        assertEquals(WeTrakrRemovalBody.EPISODES, weTrakrRemovalBody(weTrakr(WATCHING, watched = 2).listing, isMovie = false))
        assertEquals(WeTrakrRemovalBody.FILM, weTrakrRemovalBody(weTrakr(COMPLETED, isMovie = true, watched = 1).listing, isMovie = true))
        assertEquals(WeTrakrRemovalBody.HISTORY, weTrakrRemovalBody(weTrakr(WAITING).listing, isMovie = false))
    }
}
