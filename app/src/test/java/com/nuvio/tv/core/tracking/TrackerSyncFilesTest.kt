package com.nuvio.tv.core.tracking

import com.nuvio.tv.data.mdblist.MdbListSnapshot
import com.nuvio.tv.data.mdblist.MdbListSyncStore
import com.nuvio.tv.data.simkl.SimklPendingMarks
import com.nuvio.tv.data.simkl.SimklSnapshot
import com.nuvio.tv.data.simkl.SimklSyncStore
import com.nuvio.tv.data.wetrakr.WeTrakrSnapshot
import com.nuvio.tv.data.wetrakr.WeTrakrSyncStore
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Spec 201 L14-02: the names deleted are the ones the stores write. */
class TrackerSyncFilesTest {

    @get:Rule
    val folder = TemporaryFolder()

    private fun files(): Set<String> =
        folder.root.walkTopDown().filter(File::isFile).map { it.relativeTo(folder.root).path }.toSet()

    @Test
    fun `it deletes what the stores wrote for that profile`() = runTest {
        fun dir(name: String) = File(folder.root, name)
        val io = Dispatchers.Unconfined
        for (profile in 1..2) {
            assertTrue(SimklSyncStore(dir("simkl_sync"), io).saveIf(profile, 0L, SimklSnapshot()))
            SimklPendingMarks(dir("simkl_sync"), io).add(
                profile,
                listOf(TrackingHistoryItem(TrackingMediaReference(kind = TrackingMediaKind.MOVIE, ids = TrackingExternalIds(imdb = "tt1"))))
            )
            assertTrue(MdbListSyncStore(dir("mdblist_sync"), io).saveIf(profile, 0L, MdbListSnapshot()))
            assertTrue(WeTrakrSyncStore(dir("wetrakr_sync"), io).saveIf(profile, 0L, WeTrakrSnapshot()))
        }
        val before = files()
        assertEquals(8, before.size)

        assertTrue(deleteTrackerSyncFiles(folder.root, 1, weTrakr = false))
        assertEquals(before.filterTo(HashSet()) { "_2." in it || "wetrakr" in it }, files())

        assertTrue(deleteTrackerSyncFiles(folder.root, 1, weTrakr = true))
        assertEquals(before.filterTo(HashSet()) { "_2." in it }, files())
    }
}
