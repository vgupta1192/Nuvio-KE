package com.nuvio.tv.core.calendar

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
class CalendarCacheStoreTest {

    @Rule
    @JvmField
    val tempFolder = TemporaryFolder()

    private fun newStore(): CalendarCacheStore =
        CalendarCacheStore(
            cacheDir = File(tempFolder.root, CalendarCacheStore.CACHE_DIR_NAME),
            ioDispatcher = UnconfinedTestDispatcher()
        )

    private fun sampleSnapshot(showTitle: String = "12 12 12"): CalendarCacheSnapshot =
        CalendarCacheSnapshot(
            fetchedAtEpochMs = 1_796_472_000_000L,
            horizonEndEpochMs = 1_799_323_200_000L,
            entries = listOf(
                SimklCalendarEntry(
                    simklId = 2465711L,
                    imdbId = "tt32375763",
                    tmdbId = 254630L,
                    showTitle = showTitle,
                    posterPath = "20/2057056587c85987cd",
                    fanartPath = "20/2059544517b3814067",
                    season = 1,
                    episode = 5,
                    episodeTitle = "One for the Money, Two for the Show",
                    airInstantEpochMs = 1_796_360_400_000L,
                    airDateIso = "2026-12-04",
                    hasAirTime = true
                ),
                SimklCalendarEntry(
                    simklId = 1361012L,
                    imdbId = "tt0068049",
                    tmdbId = null,
                    showTitle = "The Big Match Revisited",
                    posterPath = "98/984345825ccf2ab95",
                    fanartPath = null,
                    season = 11,
                    episode = 10,
                    episodeTitle = "5th November 1972",
                    airInstantEpochMs = null,
                    airDateIso = "2026-12-05",
                    hasAirTime = false
                )
            ),
            consecutiveFailures = 2,
            nextRetryAtEpochMs = 1_796_475_600_000L
        )

    @Test
    fun `round-trips snapshot via streaming write and fresh store read`() = runTest {
        val writer = newStore()
        val expected = sampleSnapshot()

        assertTrue(writer.write(profileId = 1, snapshot = expected, generation = writer.generation(1)))

        // Read through a fresh store instance over the same directory to prove the disk path.
        val reader = newStore()
        assertEquals(expected, reader.read(profileId = 1))
    }

    @Test
    fun `isolates cache files per profile across fresh store instance`() = runTest {
        val writer = newStore()
        val profile1 = sampleSnapshot("Profile One Show")
        val profile2 = sampleSnapshot("Profile Two Show")

        assertTrue(writer.write(profileId = 1, snapshot = profile1, generation = writer.generation(1)))
        assertTrue(writer.write(profileId = 2, snapshot = profile2, generation = writer.generation(2)))

        val reader = newStore()
        assertEquals(profile1, reader.read(profileId = 1))
        assertEquals(profile2, reader.read(profileId = 2))
        assertTrue(reader.fileFor(1).exists())
        assertTrue(reader.fileFor(2).exists())
    }

    @Test
    fun `returns null for missing or corrupt file`() = runTest {
        val store = newStore()

        assertNull(store.read(profileId = 99))

        val corrupt = store.fileFor(profileId = 3)
        corrupt.parentFile?.mkdirs()
        corrupt.writeText("{not valid json")

        assertNull(store.read(profileId = 3))
    }

    @Test
    fun `atomic write leaves no temporary file behind`() = runTest {
        val store = newStore()
        assertTrue(store.write(profileId = 1, snapshot = sampleSnapshot(), generation = store.generation(1)))

        val target = store.fileFor(1)
        val tmp = File(target.parentFile, "${target.name}.tmp")
        val newFile = File(target.parentFile, "${target.name}.new")
        assertTrue(target.exists())
        assertFalse(tmp.exists())
        assertFalse(newFile.exists())
    }

    @Test
    fun `overwriting an existing snapshot succeeds and leaves one file`() = runTest {
        val store = newStore()
        val first = sampleSnapshot("First Show")
        val second = sampleSnapshot("Second Show")

        assertTrue(store.write(profileId = 1, snapshot = first, generation = store.generation(1)))
        assertTrue(store.write(profileId = 1, snapshot = second, generation = store.generation(1)))

        assertEquals(second, newStore().read(profileId = 1))
        val cacheDir = File(tempFolder.root, CalendarCacheStore.CACHE_DIR_NAME)
        assertEquals(listOf("simkl_calendar_1.json"), cacheDir.listFiles()?.map { it.name })
    }

    @Test
    fun `returns null for zero-byte file`() = runTest {
        val store = newStore()
        val emptyFile = store.fileFor(profileId = 4)
        emptyFile.parentFile?.mkdirs()
        assertTrue(emptyFile.createNewFile())
        assertEquals(0L, emptyFile.length())

        assertNull(store.read(profileId = 4))
    }

    @Test
    fun `delete bumps generation, refuses stale-generation write, and removes temp siblings`() = runTest {
        val store = newStore()
        val snapshot = sampleSnapshot()

        val initialGen = store.generation(profileId = 1)
        assertEquals(0L, initialGen)
        assertTrue(store.write(profileId = 1, snapshot = snapshot, generation = initialGen))

        val target = store.fileFor(1)
        val tmp = File(target.parentFile, "${target.name}.tmp").apply { writeText("partial") }
        val newFile = File(target.parentFile, "${target.name}.new").apply { writeText("partial") }

        store.delete(profileId = 1)

        val bumpedGen = store.generation(profileId = 1)
        assertEquals(initialGen + 1L, bumpedGen)
        assertFalse(target.exists())
        assertFalse(tmp.exists())
        assertFalse(newFile.exists())
        assertNull(store.read(profileId = 1))

        // Write carrying the older generation is refused and leaves no file on disk.
        assertFalse(store.write(profileId = 1, snapshot = snapshot, generation = initialGen))
        assertFalse(target.exists())
        assertNull(newStore().read(profileId = 1))

        // Write carrying the current generation succeeds.
        assertTrue(store.write(profileId = 1, snapshot = snapshot, generation = bumpedGen))
        assertEquals(snapshot, newStore().read(profileId = 1))
    }
}
