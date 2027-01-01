package com.nuvio.tv.core.recommendations

import android.app.Application
import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.database.MatrixCursor
import android.net.Uri
import androidx.tvprovider.media.tv.TvContractCompat.WatchNextPrograms
import com.nuvio.tv.core.artwork.ArtworkPicks
import com.nuvio.tv.domain.model.ContinueWatchingItem
import com.nuvio.tv.domain.model.WatchProgress
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/** Spec 228 F46: a row the launcher deleted for the user stays away until its title is played again. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class WatchNextRowMemoryTest {

    @get:Rule
    val tmp = TemporaryFolder()

    /** The provider's rows: row number to the app's id and content fingerprint. */
    private val provider = LinkedHashMap<Long, Pair<String, Long>>()
    private var nextRow = 1L
    private var insertsWork = true
    private var browsable = 1

    private val resolver = mockk<ContentResolver>()
    private val app = RuntimeEnvironment.getApplication()
    private val context = mockk<Context> {
        every { contentResolver } returns resolver
        every { filesDir } answers { tmp.root }
        every { packageName } returns app.packageName
        every { resources } returns app.resources
        every { applicationContext } returns app
        every { packageManager } returns mockk {
            every { hasSystemFeature(PackageManager.FEATURE_LEANBACK) } returns true
        }
        every { createConfigurationContext(any()) } returns app
    }

    @Before
    fun fakeProvider() {
        every { resolver.query(any(), any(), any(), any(), any()) } answers {
            MatrixCursor(COLUMNS).apply { provider.forEach { (row, of) -> addRow(arrayOf<Any>(row, of.first, of.second, browsable)) } }
        }
        every { resolver.insert(any(), any()) } answers {
            if (insertsWork) Uri.parse("content://rows/$nextRow").also { provider[nextRow++] = rowOf(secondArg()) } else null
        }
        every { resolver.update(any(), any(), any(), any()) } answers {
            val row = ContentUris.parseId(firstArg())
            if (row in provider) 1.also { provider[row] = rowOf(secondArg()) } else 0
        }
        every { resolver.delete(any(), any(), any()) } answers {
            if (provider.remove(ContentUris.parseId(firstArg())) != null) 1 else 0
        }
    }

    private fun rowOf(values: ContentValues) =
        values.getAsString(WatchNextPrograms.COLUMN_INTERNAL_PROVIDER_ID) to
            values.getAsLong(WatchNextPrograms.COLUMN_INTERNAL_PROVIDER_FLAG1)

    private val rows get() = provider.values.map { it.first }

    /** What the launcher does with the tile's "Remove from Play Next". */
    private fun launcherRemoves(id: String) {
        provider.values.removeIf { it.first == id }
    }

    /** A new app process: only the files and the provider are left of the last one. */
    private fun TestScope.startedApp() = TvRecommendationManager(
        context, ProgramBuilder(context), backgroundScope, StandardTestDispatcher(testScheduler), picksFor = { flowOf(ArtworkPicks.NotRead) }
    )

    private fun TestScope.homeShows(manager: TvRecommendationManager, vararg ids: String) {
        manager.publishContinueWatching(ids.map { ContinueWatchingItem.InProgress(progress(it)) }, profileId = null)
        advanceTimeBy(WATCH_NEXT_SETTLE_MS + 1)
        manager.onAppBackgrounded()
        runCurrent()
    }

    @Test
    fun `a title removed in the launcher stays away when the app is left, restarted or switched to another profile`() = runTest {
        val manager = startedApp()
        homeShows(manager, "tt1", "tt2")
        launcherRemoves("wn_tt2")

        manager.onAppBackgrounded()
        runCurrent()
        assertEquals("left again", listOf("wn_tt1"), rows)

        val restarted = startedApp()
        homeShows(restarted, "tt1", "tt2")
        assertEquals("restarted", listOf("wn_tt1"), rows)

        restarted.onContinueWatchingReset()
        homeShows(restarted, "tt3")
        assertEquals("another profile", listOf("wn_tt3"), rows)
        restarted.onContinueWatchingReset()
        homeShows(restarted, "tt1", "tt2")
        assertEquals("a row the app itself deleted comes back, the removed one does not", listOf("wn_tt1"), rows)
    }

    @Test
    fun `playing a removed title brings it back, and it can be removed again`() = runTest {
        val manager = startedApp()
        homeShows(manager, "tt1")
        launcherRemoves("wn_tt1")

        manager.updateSingleWatchNextProgram(progress("tt1", position = 30_000L))
        assertEquals(listOf("wn_tt1"), rows)
        homeShows(manager, "tt1")
        assertEquals(listOf("wn_tt1"), rows)

        launcherRemoves("wn_tt1")
        homeShows(manager, "tt1")
        assertEquals(emptyList<String>(), rows)
    }

    @Test
    fun `a removed title that left the list and came back later is shown`() = runTest {
        val manager = startedApp()
        homeShows(manager, "tt1")
        launcherRemoves("wn_tt1")

        manager.onProgressRemoved("tt1")
        homeShows(manager, "tt1")

        assertEquals(listOf("wn_tt1"), rows)
    }

    @Test
    fun `rows an earlier version wrote are known from the first look`() = runTest {
        provider[90L] = "wn_tt1" to 0L
        val manager = startedApp()
        homeShows(manager, "tt1")
        launcherRemoves("wn_tt1")
        homeShows(manager, "tt1")

        assertEquals(emptyList<String>(), rows)
    }

    @Test
    fun `a row that could not be written is tried again`() = runTest {
        val manager = startedApp()
        insertsWork = false
        homeShows(manager, "tt1")
        insertsWork = true
        homeShows(manager, "tt1")

        assertEquals(listOf("wn_tt1"), rows)
    }

    @Test
    fun `after the TV provider's data is wiped, the next row written brings the others back`() = runTest {
        val manager = startedApp()
        homeShows(manager, "tt1", "tt2")
        provider.clear()
        nextRow = 1L

        manager.updateSingleWatchNextProgram(progress("tt3"))
        homeShows(manager, "tt3", "tt1", "tt2")

        assertEquals(setOf("wn_tt1", "wn_tt2", "wn_tt3"), rows.toSet())
    }

    @Test
    fun `the wipe also shows when every row was written by an earlier version`() = runTest {
        provider[90L] = "wn_tt1" to 0L
        val manager = startedApp()
        homeShows(manager, "tt1") // updates its row, inserts none
        provider.clear()
        nextRow = 1L

        manager.updateSingleWatchNextProgram(progress("tt3"))
        homeShows(manager, "tt3", "tt1")

        assertEquals(setOf("wn_tt1", "wn_tt3"), rows.toSet())
    }

    @Test
    fun `removing every tile by hand keeps them all away`() = runTest {
        val manager = startedApp()
        homeShows(manager, "tt1", "tt2")
        provider.clear()

        manager.updateSingleWatchNextProgram(progress("tt3"))
        homeShows(manager, "tt3", "tt1", "tt2")

        assertEquals(listOf("wn_tt3"), rows)
    }

    @Test
    fun `an app killed while it replaces a hidden row does not take the title for a removed one`() = runTest {
        val manager = startedApp()
        homeShows(manager, "tt1")
        browsable = 0
        homeShows(manager, "tt1") // the hidden row is known
        every { resolver.insert(any(), any()) } throws IllegalStateException("killed")
        manager.updateSingleWatchNextProgram(progress("tt1", position = 30_000L))
        assertEquals(emptyList<String>(), rows)

        fakeProvider()
        browsable = 1
        homeShows(startedApp(), "tt1")
        assertEquals(listOf("wn_tt1"), rows)
    }

    @Test
    fun `a damaged or cleared memory hides nothing`() = runTest {
        val manager = startedApp()
        homeShows(manager, "tt1")
        launcherRemoves("wn_tt1")
        File(tmp.root, WatchNextRowMemory.FILE_NAME).writeText("[\"wn_t")
        homeShows(manager, "tt1")
        assertEquals("damaged", listOf("wn_tt1"), rows)

        launcherRemoves("wn_tt1")
        WatchNextRowMemory.clear(tmp.root)
        homeShows(manager, "tt1")
        assertEquals("cleared", listOf("wn_tt1"), rows)
    }

    private fun progress(contentId: String, position: Long = 10_000L) = WatchProgress(
        contentId = contentId,
        contentType = "movie",
        name = "Title $contentId",
        poster = null,
        backdrop = null,
        logo = null,
        videoId = contentId,
        season = null,
        episode = null,
        episodeTitle = null,
        position = position,
        duration = 60_000L,
        lastWatched = 1_000L
    )

    private companion object {
        val COLUMNS = arrayOf(
            WatchNextPrograms._ID,
            WatchNextPrograms.COLUMN_INTERNAL_PROVIDER_ID,
            WatchNextPrograms.COLUMN_INTERNAL_PROVIDER_FLAG1,
            WatchNextPrograms.COLUMN_BROWSABLE
        )
    }
}
