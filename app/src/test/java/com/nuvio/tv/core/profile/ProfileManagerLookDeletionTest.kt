package com.nuvio.tv.core.profile

import android.content.Context
import com.nuvio.tv.core.recommendations.WatchNextRowMemory
import com.nuvio.tv.data.local.PhoneSubtitleStore
import com.nuvio.tv.data.local.ProfileContentFilterStore
import com.nuvio.tv.data.local.ProfileDataStore
import com.nuvio.tv.data.local.ProfileDataStoreFactory
import com.nuvio.tv.data.local.ProfileLookStore
import com.nuvio.tv.data.local.ProfileRatingCapStore
import com.nuvio.tv.domain.model.UserProfile
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Spec 44a / 64: deleting a profile deletes its look entry and rating cap (the per-profile sweep). */
class ProfileManagerLookDeletionTest {

    @get:Rule
    val tmpFolder = TemporaryFolder()

    @Test
    fun `deleting a profile deletes its look entry and rating cap and leaves the others`() = runTest {
        val filesDir = tmpFolder.newFolder("files")
        val dataStoreDir = File(filesDir, "datastore").apply { mkdirs() }
        fun file(name: String) = File(dataStoreDir, name).apply { writeText("x") }
        val deleted = listOf(
            file("${ProfileLookStore.FEATURE}_p3.preferences_pb"),
            file("${ProfileLookStore.FEATURE}_p3.preferences_pb.bak"),
            file("${ProfileRatingCapStore.FEATURE}_p3.preferences_pb"),
            file("${ProfileRatingCapStore.FEATURE}_p3.preferences_pb.bak")
        )
        val kept = listOf(
            file("${ProfileLookStore.FEATURE}.preferences_pb"),
            file("${ProfileLookStore.FEATURE}_p2.preferences_pb"),
            file("${ProfileRatingCapStore.FEATURE}_p2.preferences_pb")
        )
        val profiles = listOf(
            UserProfile(id = 1, name = "Arshad", avatarColorHex = "#1E88E5"),
            UserProfile(id = 2, name = "Sara", avatarColorHex = "#C2185B"),
            UserProfile(id = 3, name = "Kids", avatarColorHex = "#43A047")
        )
        val store = mockk<ProfileDataStore>(relaxed = true)
        every { store.profilesList } returns flowOf(profiles)
        every { store.activeProfileId } returns flowOf(1)
        every { store.hasEverSelectedProfile } returns flowOf(true)
        every { store.rememberLastProfileEnabled } returns flowOf(false)
        val factory = mockk<ProfileDataStoreFactory>(relaxed = true)
        val context = mockk<Context>()
        every { context.filesDir } returns filesDir
        every { context.getString(any(), *anyVararg()) } returns "Profile 1"
        val contentFilters = mockk<ProfileContentFilterStore>(relaxed = true)
        val manager = ProfileManager(store, factory, context, contentFilters)
        manager.profiles.first { list -> list.any { it.id == 3 } }

        assertTrue(manager.deleteProfile(3))

        coVerifyOrder {
            contentFilters.clearPreviewOf(3) // Spec 122: before the profile's files go
            factory.clearProfile(3)
        }
        deleted.forEach { assertFalse(it.name, it.exists()) }
        kept.forEach { assertTrue(it.name, it.exists()) }
    }

    @Test
    fun `deleting a profile deletes its calendar cache and leaves other profiles untouched`() = runTest {
        val filesDir = tmpFolder.newFolder("files_calendar")
        val calendarDir = File(filesDir, "calendar").apply { mkdirs() }
        val deletedCalendar = File(calendarDir, "simkl_calendar_3.json").apply { writeText("{}") }
        val keptCalendar = File(calendarDir, "simkl_calendar_2.json").apply { writeText("{}") }
        // Spec 201 L14-02: the history its trackers pulled goes too; the app-wide caches stay.
        fun tracker(path: String) = File(filesDir, path).apply { parentFile!!.mkdirs() }.apply { writeText("{}") }
        val deletedTrackers = listOf("simkl_sync/snapshot_3.json", "simkl_sync/pending_3.json", "mdblist_sync/snapshot_3.json",
            "wetrakr_sync/snapshot_3.json", "wetrakr_sync/pending_3.json").map(::tracker)
        val keptTrackers = listOf("simkl_sync/snapshot_2.json", "mdblist_sync/tvdb_maps.json", "wetrakr_sync/pending_2.json").map(::tracker)

        val profiles = listOf(
            UserProfile(id = 1, name = "Arshad", avatarColorHex = "#1E88E5"),
            UserProfile(id = 2, name = "Sara", avatarColorHex = "#C2185B"),
            UserProfile(id = 3, name = "Kids", avatarColorHex = "#43A047")
        )
        val store = mockk<ProfileDataStore>(relaxed = true)
        every { store.profilesList } returns flowOf(profiles)
        every { store.activeProfileId } returns flowOf(1)
        every { store.hasEverSelectedProfile } returns flowOf(true)
        every { store.rememberLastProfileEnabled } returns flowOf(false)
        val factory = mockk<ProfileDataStoreFactory>(relaxed = true)
        val context = mockk<Context>()
        every { context.filesDir } returns filesDir
        every { context.getString(any(), *anyVararg()) } returns "Profile 1"
        val contentFilters = mockk<ProfileContentFilterStore>(relaxed = true)
        val manager = ProfileManager(store, factory, context, contentFilters)
        manager.profiles.first { list -> list.any { it.id == 3 } }

        assertTrue(manager.deleteProfile(3))

        assertFalse(deletedCalendar.name, deletedCalendar.exists())
        assertTrue(keptCalendar.name, keptCalendar.exists())
        deletedTrackers.forEach { assertFalse(it.path, it.exists()) }
        keptTrackers.forEach { assertTrue(it.path, it.exists()) }
    }

    /** Spec 222 X3-09: a sent subtitle file is for every profile, but goes with the one that sent it. */
    @Test
    fun `the subtitle files a profile sent go with it, and never reach the next profile in its slot`() = runTest {
        val filesDir = tmpFolder.newFolder("files_subtitles")
        fun sent(name: String) = File(filesDir, "${PhoneSubtitleStore.FOLDER}/$name").apply { parentFile!!.mkdirs() }.apply { writeText("x") }
        val third = sent("p3-a-1-a.srt")
        val rowMemory = File(filesDir, WatchNextRowMemory.FILE_NAME).apply { writeText("[]") }
        val leftOver = sent("p2-b-2-b.srt") // of an earlier profile 2
        val primary = sent("p1-c-3-c.srt")
        val profiles = listOf(
            UserProfile(id = 1, name = "Arshad", avatarColorHex = "#1E88E5"),
            UserProfile(id = 3, name = "Kids", avatarColorHex = "#43A047")
        )
        val store = mockk<ProfileDataStore>(relaxed = true)
        every { store.profilesList } returns flowOf(profiles)
        every { store.activeProfileId } returns flowOf(1)
        every { store.hasEverSelectedProfile } returns flowOf(true)
        every { store.rememberLastProfileEnabled } returns flowOf(false)
        val context = mockk<Context>()
        every { context.filesDir } returns filesDir
        every { context.getString(any(), *anyVararg()) } returns "Profile 1"
        val manager = ProfileManager(store, mockk(relaxed = true), context, mockk(relaxed = true))
        manager.profiles.first { list -> list.any { it.id == 3 } }

        assertTrue(manager.deleteProfile(3))
        assertFalse(third.exists())
        assertFalse("Spec 228: titles it removed in the launcher", rowMemory.exists())
        assertTrue(leftOver.exists() && primary.exists())

        assertEquals(2, manager.createProfile("Sara", "#C2185B")?.id)
        assertFalse(leftOver.exists())
        assertTrue(primary.exists())
    }
}
