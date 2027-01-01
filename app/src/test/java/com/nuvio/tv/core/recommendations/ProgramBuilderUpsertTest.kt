package com.nuvio.tv.core.recommendations

import android.app.Application
import android.content.ContentResolver
import android.content.Context
import android.database.MatrixCursor
import androidx.tvprovider.media.tv.TvContractCompat.WatchNextPrograms
import androidx.tvprovider.media.tv.WatchNextProgram
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Spec 203 L5-09: an update cannot bring back a row the user removed, so playing the title replaces it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ProgramBuilderUpsertTest {

    private val resolver = mockk<ContentResolver>(relaxed = true)
    private val builder = ProgramBuilder(mockk<Context> {
        every { contentResolver } returns resolver
        every { filesDir } returns RuntimeEnvironment.getApplication().filesDir
    })
    private val program = WatchNextProgram.Builder().setTitle("Film").build()

    private fun providerHolds(browsable: Int) {
        every { resolver.query(any(), any(), any(), any(), any()) } answers {
            MatrixCursor(
                arrayOf(WatchNextPrograms._ID, WatchNextPrograms.COLUMN_INTERNAL_PROVIDER_ID, WatchNextPrograms.COLUMN_BROWSABLE)
            ).apply { addRow(arrayOf<Any>(7L, "wn_tt1", browsable)) }
        }
    }

    private fun verifyWrites(updates: Int, deletes: Int, inserts: Int) {
        verify(exactly = updates) { resolver.update(any(), any(), any(), any()) }
        verify(exactly = deletes) { resolver.delete(any(), any(), any()) }
        verify(exactly = inserts) { resolver.insert(any(), any()) }
    }

    @Test
    fun `a removed row is replaced when its title is played`() {
        providerHolds(browsable = 0)
        builder.upsertWatchNextProgram(program, "wn_tt1", restoreRemoved = true)
        verifyWrites(updates = 0, deletes = 1, inserts = 1)
    }

    @Test
    fun `a rebuild leaves a removed row hidden`() {
        providerHolds(browsable = 0)
        builder.upsertWatchNextProgram(program, "wn_tt1", restoreRemoved = false)
        verifyWrites(updates = 1, deletes = 0, inserts = 0)
    }

    @Test
    fun `a visible row is updated in place and a missing one inserted`() {
        providerHolds(browsable = 1)
        builder.upsertWatchNextProgram(program, "wn_tt1", restoreRemoved = true)
        verifyWrites(updates = 1, deletes = 0, inserts = 0)
        builder.upsertWatchNextProgram(program, "wn_tt2", restoreRemoved = true)
        verifyWrites(updates = 1, deletes = 0, inserts = 1)
    }
}
