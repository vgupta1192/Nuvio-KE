package com.nuvio.tv.data.repository

import com.nuvio.tv.core.network.NetworkResult
import com.nuvio.tv.core.profile.ProfileManager
import androidx.datastore.preferences.core.Preferences
import com.nuvio.tv.data.local.LibraryPreferences
import com.nuvio.tv.data.local.ProfileDataStoreFactory
import com.nuvio.tv.data.local.TestPreferencesDataStore
import com.nuvio.tv.domain.model.Meta
import com.nuvio.tv.domain.model.PosterShape
import com.nuvio.tv.domain.model.SavedLibraryItem
import com.nuvio.tv.domain.repository.MetaRepository
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

/** Spec 180 S5: a hydration pass fetches at most 4 logos at once and saves all it found in one edit. */
class LibraryLogoHydrationTest {

    @Test
    fun `one bounded pass, one save of every logo found`() = runBlocking {
        val items = (1..10).map { item("tt$it") }
        val running = AtomicInteger()
        val peak = AtomicInteger()
        val metaRepository = mockk<MetaRepository> {
            every { getMetaFromPrimaryAddon(any(), any()) } answers {
                val id = secondArg<String>()
                flow {
                    peak.accumulateAndGet(running.incrementAndGet()) { a, b -> maxOf(a, b) }
                    try {
                        Thread.sleep(30)
                        when (id) {
                            "tt3" -> throw IOException("offline")
                            "tt4" -> emit(NetworkResult.Success(meta(null)))
                            else -> emit(NetworkResult.Success(meta("logo-$id")))
                        }
                    } finally {
                        running.decrementAndGet()
                    }
                }
            }
        }
        // A real LibraryPreferences on an in-memory store (a mock's default profileId argument reads a null field).
        val store = CountingStore()
        val profileManager = mockk<ProfileManager> { every { activeProfileId } returns MutableStateFlow(1) }
        val factory = mockk<ProfileDataStoreFactory> { every { get(any(), any()) } returns store }
        val libraryPreferences = LibraryPreferences(factory, profileManager)
        items.forEach { libraryPreferences.addItem(it) }
        val writesBefore = store.writes.get()
        val repository = LibraryRepositoryImpl(
            libraryPreferences = libraryPreferences,
            librarySyncService = mockk(relaxed = true),
            authManager = mockk(relaxed = true),
            metaRepository = metaRepository,
            profileManager = profileManager,
            trackingSources = mockk { every { activeLibraryProvider } returns flowOf(null) }
        )

        repository.libraryItems.first()

        val deadline = System.currentTimeMillis() + 5_000
        while (store.writes.get() == writesBefore && System.currentTimeMillis() < deadline) Thread.sleep(20)
        Thread.sleep(200) // a second (wrong) write would land by now
        assertEquals(writesBefore + 1, store.writes.get())
        val logos = libraryPreferences.getAllItems().associate { it.id to it.logo }
        assertEquals((1..10).associate { "tt$it" to if (it == 3 || it == 4) null else "logo-tt$it" }, logos)
        assertEquals(true, peak.get() in 1..4)
    }

    private class CountingStore : TestPreferencesDataStore() {
        val writes = AtomicInteger()
        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
            writes.incrementAndGet()
            return super.updateData(transform)
        }
    }

    private fun meta(logo: String?): Meta = mockk { every { this@mockk.logo } returns logo }

    private fun item(id: String) = SavedLibraryItem(
        id = id, type = "movie", name = id, poster = null, posterShape = PosterShape.POSTER, background = null,
        description = null, releaseInfo = null, imdbRating = null, genres = emptyList(), addonBaseUrl = null
    )
}
