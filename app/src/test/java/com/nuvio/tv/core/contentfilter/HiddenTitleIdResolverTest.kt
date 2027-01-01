package com.nuvio.tv.core.contentfilter

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.mutablePreferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.core.tmdb.TmdbService
import com.nuvio.tv.data.local.ContentFilterRead
import com.nuvio.tv.data.local.ProfileContentFilterStore
import com.nuvio.tv.data.local.ProfileDataStoreFactory
import com.nuvio.tv.data.local.TestPreferencesDataStore
import com.nuvio.tv.domain.contentfilter.HiddenTitle
import com.nuvio.tv.domain.model.UserProfile
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/** Spec 167 D16: the app-wide completion of a hidden title's other id namespace. */
@OptIn(ExperimentalCoroutinesApi::class)
class HiddenTitleIdResolverTest {

    private val dispatcher = StandardTestDispatcher()
    private val stores = mutableMapOf<Int, DataStore<Preferences>>()
    private val factory = mockk<ProfileDataStoreFactory> {
        every { get(any(), ProfileContentFilterStore.FEATURE) } answers { stores.getOrPut(firstArg()) { TestPreferencesDataStore() } }
    }
    private val store = ProfileContentFilterStore(factory)
    private val activeProfile = MutableStateFlow<Int?>(1)
    private val profileManager = mockk<ProfileManager> {
        every { storedActiveProfileId } returns this@HiddenTitleIdResolverTest.activeProfile
        every { storedProfiles } returns MutableStateFlow(listOf(1, 2, 3).map { UserProfile(id = it, name = "P$it", avatarColorHex = "#1E88E5") })
    }

    // What TMDB answers per asked id: a value, null (not found), a failure, or never (a hung call).
    private var key = "k"
    private var findTmdb: suspend (String) -> String? = { "45745" }
    private var findImdb: suspend (Int) -> String? = { "tt1" }
    private val asked = mutableListOf<String>()
    private val tmdb = mockk<TmdbService> {
        coEvery { apiKey() } coAnswers { key }
        coEvery { ensureTmdbId(any(), any()) } coAnswers { asked += firstArg<String>(); findTmdb(firstArg()) }
        coEvery { tmdbToImdb(any(), any()) } coAnswers { asked += "tmdb:${firstArg<Int>()}"; findImdb(firstArg()) }
    }

    private val resolver = HiddenTitleIdResolver(profileManager, store, tmdb, dispatcher)

    private fun test(body: suspend TestScope.() -> Unit) = runTest(dispatcher) { body() }

    private suspend fun hidden(profileId: Int): List<HiddenTitle> =
        (store.settingsFor(profileId).first() as ContentFilterRead.Stored).settings.hiddenTitles

    @Test
    fun `an IMDb-keyed hide gets its TMDB id on every profile hiding it, others untouched`() = test {
        store.hideTitle(2, HiddenTitle(listOf("movie:tt1"), "Sintel", 2010))
        store.hideTitle(3, HiddenTitle(listOf("movie:tt1", "movie:kitsu:5"), "Sintel"))
        resolver.complete(listOf("movie:tt1"))
        advanceUntilIdle()
        assertEquals(listOf(HiddenTitle(listOf("movie:tt1", "movie:tmdb:45745"), "Sintel", 2010)), hidden(2))
        assertEquals(listOf("movie:tt1", "movie:kitsu:5", "movie:tmdb:45745"), hidden(3).single().keys)
        assertEquals(emptyList<HiddenTitle>(), hidden(1))
        assertEquals(listOf("tt1"), asked)
    }

    @Test
    fun `a tmdb-keyed hide gets its IMDb id, and a junk answer is no id`() = test {
        store.hideTitle(2, HiddenTitle(listOf("tv:tmdb:9"), "Pepper"))
        resolver.complete(listOf("tv:tmdb:9"))
        advanceUntilIdle()
        assertEquals(listOf("tv:tmdb:9", "tv:tt1"), hidden(2).single().keys)

        findImdb = { "not-imdb" }
        store.hideTitle(2, HiddenTitle(listOf("tv:tmdb:10"), "Other"))
        resolver.complete(listOf("tv:tmdb:10"))
        advanceUntilIdle()
        assertEquals(listOf("tv:tmdb:10"), hidden(2).last().keys)
    }

    @Test
    fun `no key asks TMDB nothing, and a title with both kinds or neither is not asked about`() = test {
        key = " "
        store.hideTitle(2, HiddenTitle(listOf("movie:tt1"), "Sintel"))
        resolver.complete(listOf("movie:tt1"))
        advanceUntilIdle()
        assertEquals(listOf("movie:tt1"), hidden(2).single().keys)

        key = "k"
        resolver.complete(listOf("movie:tt1", "movie:tmdb:45745"))
        resolver.complete(listOf("movie:kitsu:5", "movie:junk"))
        resolver.complete(listOf("anime:tt1"))
        advanceUntilIdle()
        assertEquals(emptyList<String>(), asked)
    }

    @Test
    fun `a failed or empty lookup is asked once, not retried, and changes nothing`() = test {
        store.hideTitle(2, HiddenTitle(listOf("movie:tt1"), "Sintel"))
        findTmdb = { throw IllegalStateException("offline") }
        resolver.complete(listOf("movie:tt1"))
        advanceUntilIdle()
        findTmdb = { null }
        resolver.complete(listOf("movie:tt1"))
        advanceUntilIdle()
        assertEquals(listOf("tt1", "tt1"), asked) // one call per hide, no loop
        assertEquals(listOf("movie:tt1"), hidden(2).single().keys)
    }

    @Test
    fun `a hide while its title's lookup runs makes no second call and still gets the id`() = test {
        val answer = CompletableDeferred<String?>()
        findTmdb = { answer.await() }
        store.hideTitle(2, HiddenTitle(listOf("movie:tt1"), "Sintel"))
        resolver.complete(listOf("movie:tt1"))
        advanceUntilIdle()
        store.hideTitle(3, HiddenTitle(listOf("movie:tt1"), "Sintel"))
        resolver.complete(listOf("movie:tt1"))
        advanceUntilIdle()
        answer.complete("45745")
        advanceUntilIdle()
        assertEquals(listOf("tt1"), asked)
        assertEquals(listOf("movie:tt1", "movie:tmdb:45745"), hidden(2).single().keys)
        assertEquals(listOf("movie:tt1", "movie:tmdb:45745"), hidden(3).single().keys)
    }

    @Test
    fun `a hide while the merge runs, on a profile already passed, gets the id with no second call`() = test {
        val gate = CompletableDeferred<Unit>()
        val gated = GatedStore()
        stores[2] = gated
        store.hideTitle(2, HiddenTitle(listOf("movie:tt1"), "Sintel"))
        gated.gate = gate
        resolver.complete(listOf("movie:tt1"))
        advanceUntilIdle() // the merge passed profile 1 and waits on profile 2
        store.hideTitle(1, HiddenTitle(listOf("movie:tt1"), "Sintel"))
        resolver.complete(listOf("movie:tt1"))
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(listOf("tt1"), asked)
        assertEquals(listOf("movie:tt1", "movie:tmdb:45745"), hidden(1).single().keys)
        assertEquals(listOf("movie:tt1", "movie:tmdb:45745"), hidden(2).single().keys)
    }

    @Test
    fun `a hide that joined a failed lookup gets one more try, a lone failure none`() = test {
        val first = CompletableDeferred<String?>()
        var calls = 0
        findTmdb = { calls++; if (calls == 1) first.await() else "45745" }
        store.hideTitle(2, HiddenTitle(listOf("movie:tt1"), "Sintel"))
        resolver.complete(listOf("movie:tt1"))
        advanceUntilIdle()
        store.hideTitle(3, HiddenTitle(listOf("movie:tt1"), "Sintel"))
        resolver.complete(listOf("movie:tt1"))
        first.complete(null)
        advanceUntilIdle()
        assertEquals(2, calls)
        assertEquals(listOf("movie:tt1", "movie:tmdb:45745"), hidden(2).single().keys)
        assertEquals(listOf("movie:tt1", "movie:tmdb:45745"), hidden(3).single().keys)
    }

    @Test
    fun `a profile being deleted during the merge is skipped, the others still get the id`() = test {
        store.hideTitle(1, HiddenTitle(listOf("movie:tt1"), "Sintel"))
        store.hideTitle(3, HiddenTitle(listOf("movie:tt1"), "Sintel"))
        stores[2] = object : TestPreferencesDataStore() {
            override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
                throw CancellationException("store cleared")
        }
        resolver.complete(listOf("movie:tt1"))
        advanceUntilIdle()
        assertEquals(listOf("movie:tt1", "movie:tmdb:45745"), hidden(1).single().keys)
        assertEquals(listOf("movie:tt1", "movie:tmdb:45745"), hidden(3).single().keys)
    }

    @Test
    fun `an unhide while the lookup runs stays shown`() = test {
        val answer = CompletableDeferred<String?>()
        findTmdb = { answer.await() }
        store.hideTitle(2, HiddenTitle(listOf("movie:tt1"), "Sintel"))
        resolver.complete(listOf("movie:tt1"))
        advanceUntilIdle()
        store.unhideTitle(2, listOf("movie:tt1"))
        answer.complete("45745")
        advanceUntilIdle()
        assertEquals(emptyList<HiddenTitle>(), hidden(2))
    }

    @Test
    fun `at most two lookups run at once while TMDB hangs`() = test {
        var running = 0
        var most = 0
        val hang = CompletableDeferred<String?>()
        findTmdb = { running++; most = maxOf(most, running); try { hang.await() } finally { running-- } }
        (1..6).forEach { resolver.complete(listOf("movie:tt$it")) }
        advanceUntilIdle()
        assertEquals(2, most)
        hang.complete(null)
        advanceUntilIdle()
        assertEquals("each title asked once", 6, asked.size)
    }

    @Test
    fun `app start fills each stored title missing one id kind, one call per title`() = test {
        store.hideTitle(1, HiddenTitle(listOf("movie:tt1"), "Sintel"))
        store.hideTitle(2, HiddenTitle(listOf("movie:tt1"), "Sintel"))
        store.hideTitle(2, HiddenTitle(listOf("tv:tmdb:9"), "Pepper"))
        store.hideTitle(2, HiddenTitle(listOf("tv:tt7", "tv:tmdb:70"), "Complete"))
        store.hideTitle(2, HiddenTitle(listOf("tv:kitsu:5"), "No TMDB id"))
        stores[3] = TestPreferencesDataStore(mutablePreferencesOf(stringPreferencesKey("settings") to "not json"))
        resolver.fillMissing()
        advanceUntilIdle()
        assertEquals(setOf("tt1", "tmdb:9"), asked.toSet())
        assertEquals(2, asked.size)
        assertEquals(listOf("movie:tt1", "movie:tmdb:45745"), hidden(1).single().keys)
        assertEquals(listOf("movie:tt1", "movie:tmdb:45745"), hidden(2)[0].keys)
        assertEquals(listOf("tv:tmdb:9", "tv:tt1"), hidden(2)[1].keys)
        assertEquals(listOf("tv:tt7", "tv:tmdb:70"), hidden(2)[2].keys)
        assertEquals(listOf("tv:kitsu:5"), hidden(2)[3].keys)
    }

    @Test
    fun `app start returns at once and reads nothing before its delay`() = test {
        store.hideTitle(2, HiddenTitle(listOf("movie:tt1"), "Sintel"))
        var keyReads = 0
        coEvery { tmdb.apiKey() } coAnswers { keyReads++; key }
        resolver.fillMissing()
        testScheduler.runCurrent()
        assertEquals(0, keyReads)
        assertEquals(emptyList<String>(), asked)
        testScheduler.advanceTimeBy(9_999)
        testScheduler.runCurrent()
        assertEquals(emptyList<String>(), asked)
        advanceUntilIdle()
        assertEquals(listOf("tt1"), asked)
    }

    @Test
    fun `a profile switch fills again at once, a missed id repaired without an app start (D17)`() = test {
        store.hideTitle(2, HiddenTitle(listOf("movie:tt1"), "Sintel"))
        findTmdb = { null } // a TMDB blip during the start fill
        resolver.fillMissing()
        advanceUntilIdle()
        assertEquals(listOf("tt1"), asked)
        findTmdb = { "45745" }
        activeProfile.value = 2
        testScheduler.runCurrent() // no delay on a switch
        assertEquals(listOf("tt1", "tt1"), asked)
        assertEquals(listOf("movie:tt1", "movie:tmdb:45745"), hidden(2).single().keys)
        activeProfile.value = 1
        advanceUntilIdle()
        assertEquals("a complete list asks nothing", 2, asked.size)
    }

    @Test
    fun `switches while TMDB hangs join the running lookup, one more try after it fails`() = test {
        store.hideTitle(2, HiddenTitle(listOf("movie:tt1"), "Sintel"))
        val hang = CompletableDeferred<String?>()
        findTmdb = { hang.await() }
        resolver.fillMissing()
        advanceUntilIdle()
        repeat(5) { activeProfile.value = if (it % 2 == 0) 2 else 1; advanceUntilIdle() }
        assertEquals(listOf("tt1"), asked)
        findTmdb = { null }
        hang.complete(null)
        advanceUntilIdle()
        assertEquals(listOf("tt1", "tt1"), asked)
    }

    @Test
    fun `a fill skips a profile being deleted and still fills the others`() = test {
        store.hideTitle(3, HiddenTitle(listOf("movie:tt1"), "Sintel"))
        stores[2] = object : TestPreferencesDataStore() {
            override val data: Flow<Preferences> = flow { throw CancellationException("store cleared") }
        }
        resolver.fillMissing()
        advanceUntilIdle()
        assertEquals(listOf("movie:tt1", "movie:tmdb:45745"), hidden(3).single().keys)
    }

    @Test
    fun `a failed pass does not stop later switches from filling`() = test {
        var broken = true
        every { profileManager.storedProfiles } answers {
            if (broken) throw IllegalStateException("boom")
            MutableStateFlow(listOf(UserProfile(id = 2, name = "P2", avatarColorHex = "#1E88E5")))
        }
        store.hideTitle(2, HiddenTitle(listOf("movie:tt1"), "Sintel"))
        resolver.fillMissing()
        advanceUntilIdle()
        assertEquals(emptyList<String>(), asked)
        broken = false
        activeProfile.value = 2
        advanceUntilIdle()
        assertEquals(listOf("movie:tt1", "movie:tmdb:45745"), hidden(2).single().keys)
    }

    @Test
    fun `app start without a key asks nothing`() = test {
        key = ""
        store.hideTitle(2, HiddenTitle(listOf("movie:tt1"), "Sintel"))
        resolver.fillMissing()
        advanceUntilIdle()
        assertEquals(emptyList<String>(), asked)
    }

    /** A store whose writes wait on [gate] while it is set. */
    private class GatedStore : TestPreferencesDataStore() {
        var gate: CompletableDeferred<Unit>? = null

        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
            gate?.await()
            return super.updateData(transform)
        }
    }
}
