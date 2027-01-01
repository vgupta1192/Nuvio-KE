package com.nuvio.tv.ui.screens.settings.trackers

import com.nuvio.tv.data.mdblist.MdbListHomeIndex
import com.nuvio.tv.data.mdblist.MdbListHomeList
import com.nuvio.tv.data.mdblist.MdbListHomeListKind
import com.nuvio.tv.core.tracking.TrackingProviderId
import com.nuvio.tv.data.wetrakr.WeTrakrHomeList
import org.junit.Assert.assertEquals
import org.junit.Test

/** Spec 105 S5b2 D33: the Lists on Home count takes every MDBList Home row, the watchlist included. */
class ListsOnHomeTest {

    private val index = MdbListHomeIndex(
        watchlistTitle = "Watchlist",
        lists = listOf(
            MdbListHomeList(MdbListHomeListKind.OWN, 1, "Own", 3),
            MdbListHomeList(MdbListHomeListKind.LIKED, 2, "Liked", 9),
            MdbListHomeList(MdbListHomeListKind.EXTERNAL, 1, "Imported", 4)
        )
    )

    @Test
    fun `hidden MDBList rows, the watchlist included, are not counted as shown`() {
        val ui = listsOnHomeUi(index, listOf("mdblist_watchlist", "mdblist_ext_1", "addon_movie_top"))
        assertEquals(ListsOnHomeUi(shown = 2, total = 4), ui)
    }

    @Test
    fun `WeTrakr counts only its lists, no watchlist`() {
        val lists = listOf(WeTrakrHomeList(7, "Sunday", 41, dynamic = false), WeTrakrHomeList(10, "Auto", 80, dynamic = true))
        assertEquals(ListsOnHomeUi(shown = 1, total = 2), weTrakrListsOnHomeUi(lists, listOf("wetrakr_10", "mdblist_watchlist")))
    }

    @Test
    fun `each tracker gets a row only with Home rows, and a read-only profile gets none`() {
        val weTrakr = listOf(WeTrakrHomeList(7, "Sunday", 41, dynamic = false))
        assertEquals(
            setOf(TrackingProviderId.MDBLIST, TrackingProviderId.WETRAKR),
            listsOnHomeByTracker(index, weTrakr, emptyList(), readOnly = false).keys
        )
        assertEquals(setOf(TrackingProviderId.MDBLIST), listsOnHomeByTracker(index, emptyList(), emptyList(), readOnly = false).keys)
        assertEquals(setOf(TrackingProviderId.WETRAKR), listsOnHomeByTracker(null, weTrakr, emptyList(), readOnly = false).keys)
        assertEquals(emptyMap<TrackingProviderId, ListsOnHomeUi>(), listsOnHomeByTracker(index, weTrakr, emptyList(), readOnly = true))
    }

    @Test
    fun `nothing hidden shows every row`() {
        assertEquals(ListsOnHomeUi(shown = 4, total = 4), listsOnHomeUi(index, emptyList()))
    }
}
