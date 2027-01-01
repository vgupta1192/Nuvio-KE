package com.nuvio.tv.core.artwork

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import com.nuvio.tv.core.artwork.ArtworkPickState.NoPicks
import com.nuvio.tv.core.artwork.ArtworkPickState.NotRead
import com.nuvio.tv.core.artwork.ArtworkPickState.Off
import com.nuvio.tv.core.artwork.ArtworkPickState.On
import com.nuvio.tv.core.artwork.ArtworkPickState.Waiting
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.data.local.ArtworkPickStore
import com.nuvio.tv.data.local.ProfileContentFilterStore
import com.nuvio.tv.data.local.ProfileDataStore
import com.nuvio.tv.data.local.ProfileDataStoreFactory
import com.nuvio.tv.data.local.ProfileRatingCapStore
import com.nuvio.tv.data.local.TestPreferencesDataStore
import com.nuvio.tv.domain.artwork.ArtworkPick
import com.nuvio.tv.domain.artwork.ArtworkType.POSTER
import com.nuvio.tv.domain.artwork.MadePoster
import com.nuvio.tv.domain.artwork.PosterImage
import com.nuvio.tv.domain.artwork.PosterShade
import com.nuvio.tv.domain.artwork.PosterTitle
import com.nuvio.tv.domain.contentfilter.ContentFilterSettings
import com.nuvio.tv.domain.model.ContentRatingCap
import com.nuvio.tv.domain.model.UserProfile
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class ArtworkPickRepositoryTest {

    @get:Rule
    val tmpFolder = TemporaryFolder()

    private val stores = HashMap<Pair<Int, String>, DataStore<Preferences>>()
    private val factory = mockk<ProfileDataStoreFactory>().also { f ->
        every { f.get(any(), any()) } answers { stores.getOrPut(firstArg<Int>() to secondArg()) { TestPreferencesDataStore() } }
    }
    private val picks = ArtworkPickStore(factory)
    private val caps = ProfileRatingCapStore(factory)
    private val filters = ProfileContentFilterStore(factory)
    private val photos = MutableStateFlow<Set<String>?>(null)
    private val pick = ArtworkPick.metaHub("tt3521164")!!
    private val title = setOf("tt3521164")

    /** A store whose read is [read] until it is replaced; writes work. */
    private fun reading(profileId: Int, feature: String, read: () -> Flow<Preferences>) {
        stores[profileId to feature] = object : TestPreferencesDataStore() {
            override val data: Flow<Preferences> get() = read()
        }
    }

    private fun TestScope.repository() =
        ArtworkPickRepository(picks, caps, photos, UnconfinedTestDispatcher(testScheduler), RETRY_MS)

    /** Every value from now on; the last one is the current. */
    private fun TestScope.collected(profileId: Int = 2): List<ArtworkPicks> {
        val seen = mutableListOf<ArtworkPicks>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { repository().picksFor(profileId).collect { seen += it } }
        runCurrent()
        return seen
    }

    private fun List<ArtworkPicks>.showsPick() = last().pickFor(title, POSTER) == pick

    @Test
    fun `a poster on a photo waits for the photo list, is drawn while the photo is there, else gives way to the pick`() = runTest {
        val id = "poster-1763000000000-0123abcd-4567-89ab-cdef-0123456789ab"
        val poster = MadePoster.of(PosterImage.photo(id)!!, 100, 0, 0, PosterTitle.None, 50, 500, 500, PosterShade.OFF)!!
        picks.set(2, title, POSTER, pick)
        val seen = collected()
        assertTrue("picks without a photo wait for nothing", seen.showsPick())
        picks.saveMade(2, title, POSTER, poster)
        runCurrent()
        assertEquals(Waiting, seen.last().state)
        photos.value = setOf(id)
        runCurrent()
        assertEquals(poster, seen.last().madeFor(title, POSTER)?.poster)
        val changes = seen.size
        photos.value = setOf(id, "another")
        runCurrent()
        assertEquals("another photo changes nothing", changes, seen.size)
        photos.value = setOf("another")
        runCurrent()
        assertNull(seen.last().madeFor(title, POSTER))
        assertTrue(seen.showsPick())
        assertEquals("kept, to be edited", poster, seen.last().madeToEdit(title, POSTER)?.poster)
        photos.value = setOf(id)
        runCurrent()
        assertEquals(poster, seen.last().madeFor(title, POSTER)?.poster)
    }

    @Test
    fun `the first save goes from no picks to on, and other profiles are untouched`() = runTest {
        val seen = collected()
        val other = collected(profileId = 3)
        assertEquals(ArtworkPicks(2, NoPicks, allowed = true), seen.last())
        picks.set(2, title, POSTER, pick)
        runCurrent()
        assertTrue(seen.showsPick())
        assertEquals(ArtworkPicks(3, NoPicks, allowed = true), other.last())
        assertFalse(seen.any { it.state == Waiting || it.state == Off })
    }

    @Test
    fun `a rating limit hides the picks at once, with a content filter or without, and none shows them again`() = runTest {
        picks.set(2, title, POSTER, pick)
        val seen = collected()
        for (filter in listOf(ContentFilterSettings(), ContentFilterSettings(enabledPacks = setOf("horror"), myWords = listOf("wwe")))) {
            filters.write(2, filter)
            runCurrent()
            assertTrue(seen.showsPick() && seen.last().allowed)
            caps.write(2, ContentRatingCap.TEENS)
            runCurrent()
            assertEquals(ArtworkPicks(2, Off, allowed = false), seen.last())
            caps.write(2, null)
            runCurrent()
            assertTrue(seen.showsPick() && seen.last().allowed)
        }
    }

    @Test
    fun `picks saved before a content filter show under it, and one can be saved under it`() = runTest {
        picks.set(2, title, POSTER, pick)
        filters.write(2, ContentFilterSettings(enabledPacks = setOf("horror")))
        filters.write(3, ContentFilterSettings(enabledPacks = setOf("horror")))
        assertTrue(collected().showsPick())
        val none = collected(profileId = 3)
        assertEquals(ArtworkPicks(3, NoPicks, allowed = true), none.last())
        picks.set(3, title, POSTER, pick)
        runCurrent()
        assertTrue(none.showsPick())
    }

    @Test
    fun `content filters that cannot be read change nothing`() = runTest {
        picks.set(2, title, POSTER, pick)
        reading(2, ProfileContentFilterStore.FEATURE) { flow { throw IOException() } }
        val seen = collected()
        assertTrue(seen.showsPick() && seen.last().allowed)
    }

    @Test
    fun `a title with only a made poster turns the picks on, and nothing gives it while they are off, waiting or unread`() = runTest {
        val poster = MadePoster.of(PosterImage.colour(1)!!, 100, 0, 0, PosterTitle.Text, 50, 500, 500, PosterShade.OFF)!!
        val seen = collected()
        assertEquals(NoPicks, seen.last().state)
        picks.saveMade(2, title, POSTER, poster)
        runCurrent()
        assertEquals(poster, seen.last().madeFor(title, POSTER)?.poster)
        caps.write(2, ContentRatingCap.TEENS)
        runCurrent()
        assertEquals(Off, seen.last().state)
        for (state in listOf(Off, Waiting, NotRead, NoPicks)) {
            assertNull(ArtworkPicks(2, state, allowed = true).madeFor(title, POSTER))
        }
        assertNull(seen.last().madeFor(title, POSTER))
    }

    @Test
    fun `picks wait for the rating limit, no picks wait for nothing`() = runTest {
        val capRead = CompletableDeferred<Unit>()
        for (profile in listOf(2, 3)) reading(profile, ProfileRatingCapStore.FEATURE) {
            flow { capRead.await(); emitAll(TestPreferencesDataStore().data) }
        }
        picks.set(2, title, POSTER, pick)
        val seen = collected()
        val empty = collected(profileId = 3)
        assertEquals(ArtworkPicks(2, Waiting, allowed = false), seen.last())
        assertEquals(ArtworkPicks(3, NoPicks, allowed = false), empty.last())
        capRead.complete(Unit)
        runCurrent()
        assertTrue(seen.showsPick())
        assertTrue(empty.last().allowed)
    }

    @Test
    fun `a limit read that fails, ends or is cancelled is off, and comes back from the store asked for again`() = runTest {
        val broken = listOf<() -> Flow<Preferences>>(
            { flow { throw IOException() } }, { flow { throw IllegalStateException() } }, { emptyFlow() },
            { flow { throw CancellationException("store closed") } }
        )
        picks.set(2, title, POSTER, pick)
        val feature = ProfileRatingCapStore.FEATURE
        for (read in broken) {
            // A good value first: combine must not go on with it.
            reading(2, feature) { flow { emit(TestPreferencesDataStore().value); emitAll(read()) } }
            val seen = collected()
            assertEquals(ArtworkPicks(2, Off, allowed = false), seen.last())
            stores[2 to feature] = TestPreferencesDataStore()
            advanceTimeBy(RETRY_MS + 1)
            runCurrent()
            assertTrue(seen.showsPick() && seen.last().allowed)
        }
    }

    @Test
    fun `picks that cannot be read are not read, and come back`() = runTest {
        picks.set(2, title, POSTER, pick)
        val good = stores.getValue(2 to ArtworkPickStore.FEATURE)
        reading(2, ArtworkPickStore.FEATURE) { flow { throw IOException() } }
        val seen = collected()
        assertEquals(ArtworkPicks(2, NotRead, allowed = true), seen.last())
        stores[2 to ArtworkPickStore.FEATURE] = good
        advanceTimeBy(RETRY_MS + 1)
        runCurrent()
        assertTrue(seen.showsPick())
    }

    @Test
    fun `leaving ends the reading`() = runTest {
        var reads = 0
        reading(2, ProfileRatingCapStore.FEATURE) { reads++; emptyFlow() }
        val job = launch(UnconfinedTestDispatcher(testScheduler)) { repository().picksFor(2).collect {} }
        advanceTimeBy(RETRY_MS + 1)
        runCurrent()
        assertEquals(2, reads)
        job.cancel()
        advanceTimeBy(5 * RETRY_MS)
        runCurrent()
        assertEquals(2, reads)
    }

    private fun realFactory(): Pair<Context, ProfileDataStoreFactory> {
        val context = mockk<Context>(relaxed = true)
        every { context.filesDir } returns tmpFolder.root
        every { context.applicationContext } returns context
        return context to ProfileDataStoreFactory(context)
    }

    @Test
    fun `on real stores, a deletion closes them under an open screen and the limits read again`() = runBlocking {
        val (_, factory) = realFactory()
        val picks = ArtworkPickStore(factory)
        val caps = ProfileRatingCapStore(factory)
        val repository = ArtworkPickRepository(picks, caps, photos, Dispatchers.IO, retryMs = 1_000)
        picks.set(2, title, POSTER, pick)
        val seen = Channel<ArtworkPicks>(Channel.UNLIMITED)
        val screen = launch { repository.picksFor(2).collect { seen.send(it) } }
        suspend fun until(match: (ArtworkPicks) -> Boolean) = withTimeout(20_000) { while (!match(seen.receive())) Unit }

        until { it.pickFor(title, POSTER) == pick }
        factory.clearProfile(2)
        until { it.pickFor(title, POSTER) == null && !it.allowed }
        // Read again from the stores opened after the deletion.
        until { it.state == NoPicks && it.allowed }
        picks.set(2, title, POSTER, pick)
        until { it.pickFor(title, POSTER) == pick }
        caps.write(2, ContentRatingCap.TEENS)
        until { it.state == Off }
        screen.cancel()
    }

    @Test
    fun `a save landing during a deletion is not inherited by the slot's next profile, and a sign-out empties it`() = runBlocking {
        val (context, factory) = realFactory()
        every { context.getString(any(), *anyVararg()) } returns "Profile"
        val picks = ArtworkPickStore(factory)
        val listed = MutableStateFlow(listOf(UserProfile(1, "Arshad", "#1E88E5"), UserProfile(2, "Kids", "#43A047")))
        val picksWhenListed = mutableListOf<Int>()
        val profiles = mockk<ProfileDataStore>(relaxed = true)
        every { profiles.profilesList } returns listed
        every { profiles.activeProfileId } returns flowOf(1)
        // The deletion's last step: the stores are swept, the profile is still listed.
        coEvery { profiles.deleteProfile(2) } coAnswers {
            picks.set(2, title, POSTER, pick)
            listed.value = listed.value.filter { it.id != 2 }
        }
        coEvery { profiles.upsertProfile(any()) } coAnswers { picksWhenListed += picks.titlesFor(2).first().size }
        val manager = ProfileManager(profiles, factory, context, mockk(relaxed = true))
        withTimeout(20_000) { manager.profiles.first { list -> list.any { it.id == 2 } } }

        assertTrue(manager.deleteProfile(2))
        assertEquals(1, picks.titlesFor(2).first().size)
        withTimeout(20_000) { manager.profiles.first { list -> list.none { it.id == 2 } } }
        assertEquals(2, manager.createProfile("New", "#000000")?.id)
        assertEquals(listOf(0), picksWhenListed)

        picks.set(1, title, POSTER, pick)
        factory.clearProfileScopedData()
        assertEquals(emptyList<Any>(), picks.titlesFor(1).first())
        assertFalse(File(tmpFolder.root, "datastore/artwork_picks.preferences_pb.bak").exists())
    }

    private companion object {
        const val RETRY_MS = 30_000L
    }
}
