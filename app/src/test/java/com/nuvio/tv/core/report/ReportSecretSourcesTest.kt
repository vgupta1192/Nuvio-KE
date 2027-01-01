package com.nuvio.tv.core.report

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.preferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import com.nuvio.tv.core.builtinsources.BuiltInReportSecrets
import com.nuvio.tv.core.builtinsources.BuiltInSources
import com.nuvio.tv.core.network.access.AccessHeaderStore
import com.nuvio.tv.core.tmdb.TmdbApiKeyProvider
import com.nuvio.tv.core.tmdb.TmdbKeyState
import com.nuvio.tv.core.tracking.TrackingAccount
import com.nuvio.tv.core.tracking.TrackingAccountStore
import com.nuvio.tv.core.tracking.TrackingProviderId
import com.nuvio.tv.data.local.AddonPreferences
import com.nuvio.tv.data.local.ProfileDataStore
import com.nuvio.tv.data.local.ProfileDataStoreFactory
import com.nuvio.tv.data.simkl.SimklAppIdStore
import com.nuvio.tv.data.wetrakr.WeTrakrAppIdStore
import com.nuvio.tv.domain.model.UserProfile
import com.nuvio.tv.domain.repository.AddonRepository
import com.nuvio.tv.livetv.source.SourceStore
import com.nuvio.tv.livetv.source.XtreamAccountStore
import com.nuvio.tv.livetv.source.XtreamLogin
import io.github.jan.supabase.auth.Auth
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Spec 116 D6 step 3's sources (P3). */
class ReportSecretSourcesTest {

    @Test
    fun `Live TV logins in a URL path count as credentials at 6+ chars, any case`() {
        assertEquals(
            listOf("famuser", "sunpass"),
            ReportSecretSources.xtreamLogins("http://line.example.net:8080/playlist/famuser/sunpass/m3u_plus"),
        )
        assertEquals(listOf("arshadk"), ReportSecretSources.xtreamLogins("http://h.example/live/arshadk/k3y9q/1.ts"))
        assertEquals(emptyList<String>(), ReportSecretSources.xtreamLogins("http://h.example/get.php?username=famuser"))
        assertEquals(emptyList<String>(), ReportSecretSources.xtreamLogins("not a url"))
        // A numeric or dotted login is still a login.
        assertEquals(listOf("4455667", "pass.word"), ReportSecretSources.xtreamLogins("http://h.example/live/4455667/pass.word/1.ts"))
    }

    @Test
    fun `assemble derives known values from every source and names addons by first install`() {
        val secrets = ReportSecretSources.assemble(
            addonUrls = listOf(
                "https://torrentio.strem.fun/alldebrid=hQwErTyUiOpAsDfGhJkL/manifest.json",
                "https://other.example.org/manifest.json",
            ),
            namedAddons = listOf(
                "https://torrentio.strem.fun/alldebrid=hQwErTyUiOpAsDfGhJkL" to "Torrentio",
                "https://torrentio.strem.fun/lite" to "Torrentio Lite",
            ),
            liveUrls = listOf(
                "http://line.example.net:8080/playlist/famuser/sunpass/m3u_plus",
                "http://epg.example.net/xmltv.php?username=epguser1&password=Zk81mnQx",
            ),
            accessHosts = listOf("private.example.org"),
            credentials = listOf("", "sk_live_9f8e7d6c5b4a", "short"),
            xtreamLogins = emptyList(),
        )
        val known = secrets.knownValues
        for (value in listOf("hQwErTyUiOpAsDfGhJkL", "famuser", "sunpass", "epguser1", "Zk81mnQx", "sk_live_9f8e7d6c5b4a")) {
            assertTrue(value, value in known)
        }
        assertTrue("private.example.org" in known)
        for (word in listOf("playlist", "m3u_plus", "short", "", "torrentio.strem.fun")) assertFalse(word, word in known)
        assertEquals(mapOf("torrentio.strem.fun" to "Torrentio", "other.example.org" to null), secrets.addonHosts)
    }

    @Test
    fun `built-in source URLs count as stored URLs (Spec 163)`() {
        val secrets = ReportSecretSources.assemble(
            addonUrls = emptyList(),
            namedAddons = emptyList(),
            liveUrls = emptyList(),
            accessHosts = emptyList(),
            credentials = listOf("nzbKey123456", "news.example.net"),
            xtreamLogins = emptyList(),
            otherUrls = listOf("https://indexer.example.org/api?apikey=q8w7e6r5t4"),
        )
        for (value in listOf("indexer.example.org", "q8w7e6r5t4", "nzbKey123456", "news.example.net")) {
            assertTrue(value, value in secrets.knownValues)
        }
        assertTrue(secrets.addonHosts.isEmpty())
    }

    @Test
    fun `an Xtream login source's username and password count as credentials (Spec 109)`() {
        val secrets = ReportSecretSources.assemble(
            addonUrls = emptyList(),
            namedAddons = emptyList(),
            // Its record's URL is the bare server: the login is not in it.
            liveUrls = listOf("http://tv.example.net:8080"),
            accessHosts = emptyList(),
            credentials = emptyList(),
            xtreamLogins = listOf(XtreamLogin("http://tv.example.net:8080", "kamal.home", "s3cr3t-Pa55"), XtreamLogin("http://h", "abc", "xy")),
        )
        assertTrue("kamal.home" in secrets.knownValues)
        assertTrue("s3cr3t-Pa55" in secrets.knownValues)
        // Under 6 chars, as for any credential: too common to hide.
        assertFalse("abc" in secrets.knownValues)
    }

    @Test
    fun `read hides every profile's rating-poster template and tracker tokens, and the pasted app ids`() = runTest {
        val profileStore = mockk<ProfileDataStore>()
        every { profileStore.profilesList } returns
            flowOf(listOf(1, 2).map { UserProfile(id = it, name = "P$it", avatarColorHex = "#1E88E5") })
        val addonPreferences = mockk<AddonPreferences>()
        coEvery { addonPreferences.getStoredAddonUrls(any()) } returns emptyList()
        val addons = mockk<AddonRepository>()
        every { addons.getInstalledAddons() } returns flowOf(emptyList())
        val liveSources = mockk<SourceStore>(relaxed = true)
        every { liveSources.sources } returns MutableStateFlow(emptyList())
        val xtream = mockk<XtreamAccountStore>()
        coEvery { xtream.all() } returns emptyList()
        val accessHeaders = mockk<AccessHeaderStore>()
        every { accessHeaders.snapshot() } returns emptyList()
        val tmdb = mockk<TmdbApiKeyProvider>()
        every { tmdb.state } returns MutableStateFlow(TmdbKeyState(userKey = "", effectiveKey = ""))
        val auth = mockk<Auth>()
        every { auth.currentSessionOrNull() } returns null
        val builtIn = mockk<BuiltInSources>()
        coEvery { builtIn.reportSecrets() } returns BuiltInReportSecrets(emptyList(), emptyList())
        fun store(prefs: Preferences) = mockk<DataStore<Preferences>> { every { data } returns flowOf(prefs) }
        val stores = mockk<ProfileDataStoreFactory>()
        every { stores.get(1, "rating_posters") } returns store(emptyPreferences())
        every { stores.get(2, "rating_posters") } returns store(
            preferencesOf(stringPreferencesKey("template") to "https://posters.example.com/t2-k3y9qx/imdb/poster-default/{imdb_id}.jpg")
        )
        val trackers = mockk<TrackingAccountStore>()
        coEvery { trackers.get(any(), any()) } returns null
        coEvery { trackers.get(1, TrackingProviderId.MDBLIST) } returns TrackingAccount(accessToken = "mdbkey1")
        coEvery { trackers.get(2, TrackingProviderId.SIMKL) } returns TrackingAccount(accessToken = "acc-tok", refreshToken = "ref-tok")
        val simkl = mockk<SimklAppIdStore>()
        coEvery { simkl.get() } returns "simklid9"
        val weTrakr = mockk<WeTrakrAppIdStore>()
        coEvery { weTrakr.get() } returns "wt.app.7"

        val known = ReportSecretSources(
            profileStore, addonPreferences, addons, liveSources, xtream, accessHeaders, tmdb, auth, builtIn,
            stores, trackers, simkl, weTrakr
        ).read().knownValues

        for (value in listOf("t2-k3y9qx", "mdbkey1", "acc-tok", "ref-tok", "simklid9", "wt.app.7")) assertTrue(value, value in known)
    }
}
