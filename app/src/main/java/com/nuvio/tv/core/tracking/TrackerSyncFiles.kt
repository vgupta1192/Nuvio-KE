package com.nuvio.tv.core.tracking

import java.io.File

/**
 * Deletes [profileId]'s tracker snapshots and unsent marks under [filesDir] by name, for the two places that replace
 * or drop its sign-ins without the in-app connect and disconnect (Spec 201 L14-02): a restore, which runs before any
 * store exists and leaves WeTrakr alone ([weTrakr] false: that sign-in stays this TV's), and a profile deletion. The
 * stores in memory are not told, so a sync still running for a deleted profile may leave one file; the next connect on
 * that id clears file and memory. MDBList's app-wide caches in the same folder stay.
 *
 * False when a file could not be deleted.
 */
internal fun deleteTrackerSyncFiles(filesDir: File, profileId: Int, weTrakr: Boolean): Boolean {
    val folders = listOfNotNull(
        File(filesDir, "simkl_sync"),
        File(filesDir, "mdblist_sync"),
        File(filesDir, "wetrakr_sync").takeIf { weTrakr }
    )
    // The stores' own names (SimklSyncStore, SimklPendingMarks, MdbListSyncStore and the WeTrakr pair).
    val names = listOf("snapshot_$profileId.json", "pending_$profileId.json").flatMap { listOf(it, "$it.tmp") }
    val files = folders.flatMap { folder -> names.map { File(folder, it) } }
    files.forEach(File::delete)
    return files.none(File::exists)
}
