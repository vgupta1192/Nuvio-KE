package com.nuvio.tv.core.backup

import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.preferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import com.nuvio.tv.data.local.ProfileRatingCapStore
import com.nuvio.tv.domain.model.ContentRatingCap
import com.nuvio.tv.livetv.data.LiveChannelLimit
import com.nuvio.tv.livetv.data.LiveTvUserStore
import com.nuvio.tv.livetv.data.ProfileLiveChannelsStore
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * Spec 220 D10, D12, D14: a limit already set on a TV profile outlives every restore, and a profile without one takes the
 * backup's. The staging is written by hand, so each case controls exactly what the TV and the backup hold.
 */
class RestoreLimitsTest {

    private val root: File = Files.createTempDirectory("limits").toFile()
    private var filesDir = root
    private val dirs get() = RestoreDirs(filesDir)
    private val clock = object : Clock {
        override fun now(): Instant = Instant.fromEpochMilliseconds(NOW)
    }

    private object NoSharedPrefs : SharedPrefsFiles {
        override fun read(name: String): Map<String, *> = emptyMap<String, Any>()
        override fun replace(name: String, values: Map<String, Any>) = Unit
    }

    @After
    fun cleanUp() {
        root.deleteRecursively()
    }

    // --- A TV with profile 3 "kids", a backup whose "Kids" is profile 2 -----------------------------

    /** A fresh TV: the cases of one test never see each other's files. */
    private fun freshTv(signedIn: Boolean = false) {
        filesDir = Files.createTempDirectory(root.toPath(), "tv").toFile()
        write(
            File(filesDir, "datastore/profile_settings.preferences_pb"),
            preferencesOf(
                stringPreferencesKey("profiles_json") to
                    """[{"id":1,"name":"Living room","avatarColorHex":"#1E88E5"},{"id":3,"name":"kids","avatarColorHex":"#000000"}]""",
            ),
        )
        if (signedIn) {
            write(File(filesDir, "datastore/auth_session_notice_store.preferences_pb"), preferencesOf(booleanPreferencesKey("had_nuvio_auth") to true))
        }
    }

    private fun write(file: File, prefs: Preferences) = runBlocking { PrefsFiles.write(file, prefs) }

    private fun tvFile(store: String, profile: Int = 3) = File(filesDir, profileDataStorePath(store, profile))

    private fun shadow(store: String) = File(tvFile(store).path + ".bak")

    private fun tv(store: String, vararg pairs: Preferences.Pair<*>) = write(tvFile(store), preferencesOf(*pairs))

    private fun tvPrefs(store: String, profile: Int = 3): Preferences? = runBlocking { PrefsFiles.read(tvFile(store, profile)) }

    private fun values(store: String, profile: Int = 3): Map<String, Any>? = tvPrefs(store, profile)?.asMap()?.mapKeys { it.key.name }

    /** Restores [stores] of the backup's profile [from] (2 = Kids, 1 = the primary); [attempts] = runs already cut off. */
    private fun restore(vararg stores: Pair<String, Preferences>, from: Int = 2, signedIn: Boolean = false, attempts: Int = 0): RestoreNotice? {
        dirs.stagedProfile(from).mkdirs()
        for ((id, prefs) in stores) write(dirs.stagedProfileStore(from, BackupCatalog.store(id)!!), prefs)
        return run(signedIn, attempts)
    }

    private fun run(signedIn: Boolean = false, attempts: Int = 0): RestoreNotice? {
        val profiles = listOf(BackupProfile(1, "Arshad", false), BackupProfile(2, "Kids", false))
        write(dirs.marker, RestoreMarker(1, NOW, attempts, signedOut = !signedIn, profiles).toPreferences())
        RestoreApplier(filesDir, NoSharedPrefs, "account", 1, clock).applyIfStaged()
        return runBlocking { takeRestoreNotice(filesDir) }
    }

    private fun cap(value: String) = stringPreferencesKey("cap") to value
    private fun filters(json: String) = stringPreferencesKey("settings") to json
    private fun choice(json: String) = stringPreferencesKey("choice") to json
    private fun marker(on: Boolean) = booleanPreferencesKey("live_channels_limited") to on
    private fun enabled(on: Boolean) = booleanPreferencesKey("enabled") to on
    private fun favorites(key: String) = stringPreferencesKey("favorites") to """["$key"]"""

    private val done = RestoreNotice.Done(emptyList(), 0)

    /** One store's cases: a value that limits, others wider and tighter than it, and the values that say no limit. */
    private class Limits(val store: String, val tv: Preferences.Pair<String>, val others: List<Preferences.Pair<String>>, val none: List<Preferences>)

    private val packs = filters("""{"enabledPacks":["horror"]}""")

    private val each = listOf(
        Limits(CAP, cap("older_kids"), listOf(cap("mature"), cap("all_ages")), listOf(emptyPreferences())),
        Limits(
            FILTERS, packs,
            listOf(filters("""{"myWords":["clown"]}"""), filters("""{"enabledPacks":["horror","gore"],"myWords":["clown"]}""")),
            listOf(emptyPreferences(), preferencesOf(filters("""{"previewProfileId":2}"""))),
        ),
        Limits(
            CHANNELS, choice("""{"limited":true,"categories":["kids"]}"""),
            listOf(choice("""{"limited":true,"categories":["kids","news"]}"""), choice("""{"limited":true}""")),
            listOf(emptyPreferences(), preferencesOf(choice("""{"limited":false,"categories":["news"]}"""))),
        ),
    )

    private fun value(pair: Preferences.Pair<String>) = preferencesOf(pair).asMap().mapKeys { it.key.name }

    // --- The rule, for each of the three stores ------------------------------------------------------

    @Test
    fun `a limit on the TV stays, whether the backup has none, a wider or a tighter one`() {
        for (l in each) for (signedIn in listOf(false, true)) {
            for (backup in l.none + l.others.map { preferencesOf(it) }) {
                freshTv(signedIn)
                tv(l.store, l.tv)
                assertEquals(done, restore(l.store to backup, signedIn = signedIn))
                assertEquals("${l.store} against $backup", value(l.tv), values(l.store))
            }
        }
    }

    @Test
    fun `a profile without a limit takes the backup's, from profile 2 into profile 3`() {
        for (l in each) for (signedIn in listOf(false, true)) for (backup in l.others) {
            // Null: a profile that never opened the store.
            for (none in l.none + null) {
                freshTv(signedIn)
                if (none != null) write(tvFile(l.store), none)
                assertEquals(done, restore(l.store to preferencesOf(backup), signedIn = signedIn))
                assertEquals("${l.store} over $none", value(backup), values(l.store))
                assertFalse(tvFile(l.store, 2).exists())
            }
        }
    }

    @Test
    fun `a backup without the store leaves a limit alone`() {
        for (l in each) {
            freshTv()
            tv(l.store, l.tv)
            assertEquals(done, restore("theme_settings" to preferencesOf(stringPreferencesKey("accent") to "teal")))
            assertEquals(value(l.tv), values(l.store))
        }
    }

    // --- Damaged and missing files --------------------------------------------------------------------

    @Test
    fun `a damaged file is judged by its shadow copy, which stays when it holds the limit`() {
        for (l in each) {
            freshTv()
            tvFile(l.store).apply { parentFile!!.mkdirs() }.writeText("not a proto")
            write(shadow(l.store), preferencesOf(l.tv))
            assertEquals(done, restore(l.store to preferencesOf(l.others[0])))
            // The app recovers the copy at its next open.
            assertEquals(l.store, "not a proto", tvFile(l.store).readText())
            assertEquals(l.store, value(l.tv), runBlocking { PrefsFiles.read(shadow(l.store)) }!!.asMap().mapKeys { it.key.name })

            for (copy in listOf("none", "damaged", "no limit")) {
                freshTv()
                tvFile(l.store).apply { parentFile!!.mkdirs() }.writeText("not a proto")
                if (copy == "damaged") shadow(l.store).writeText("not a proto either")
                if (copy == "no limit") write(shadow(l.store), l.none[0])
                assertEquals(done, restore(l.store to preferencesOf(l.others[0])))
                assertEquals("${l.store}, copy: $copy", value(l.others[0]), values(l.store))
                assertFalse(shadow(l.store).exists())
            }
        }
    }

    @Test
    fun `a missing or empty file holds no limit, whatever an old shadow copy says`() {
        for (l in each) for (empty in listOf(false, true)) {
            freshTv()
            write(shadow(l.store), preferencesOf(l.tv))
            if (empty) tvFile(l.store).createNewFile()
            assertEquals(done, restore(l.store to preferencesOf(l.others[0])))
            assertEquals(l.store, value(l.others[0]), values(l.store))
            assertFalse(shadow(l.store).exists())
        }
    }

    @Test
    fun `a file that cannot be opened counts as limited`() {
        for (l in each) {
            freshTv()
            tv(l.store, l.tv)
            tvFile(l.store).setReadable(false)
            assumeFalse(tvFile(l.store).canRead())
            assertEquals(done, restore(l.store to preferencesOf(l.others[0])))
            tvFile(l.store).setReadable(true)
            assertEquals(l.store, value(l.tv), values(l.store))
        }
    }

    @Test
    fun `a run cut off before the old shadow copy went is repeated and deletes it`() {
        for (l in each) {
            freshTv()
            // The first run wrote the backup's limit; the copy is from before it.
            tv(l.store, l.others[0])
            write(shadow(l.store), l.none[0])
            assertEquals(done, restore(l.store to preferencesOf(l.others[0]), attempts = 1))
            assertEquals(l.store, value(l.others[0]), values(l.store))
            assertFalse(l.store, shadow(l.store).exists())
        }
    }

    // --- Rating limit -----------------------------------------------------------------------------------

    @Test
    fun `any stored cap is a limit, the key being the store's own`() {
        // Ties TvLimits' key name to the store's.
        assertEquals(ContentRatingCap.STRICTEST, ProfileRatingCapStore.decode(preferencesOf(TvLimits.RATING_CAP_KEY to "from a newer version")))
        for (stored in listOf(cap("from a newer version"), intPreferencesKey("cap") to 3)) {
            freshTv()
            tv(CAP, stored)
            restore(CAP to preferencesOf(cap("mature")))
            assertEquals(mapOf(preferencesOf(stored).asMap().entries.single().let { it.key.name to it.value }), values(CAP))
        }
    }

    @Test
    fun `a cap in a backup that is unknown or not text restores as the strictest, never as none`() {
        for (backup in listOf(cap("from a newer version"), intPreferencesKey("cap") to 3)) {
            freshTv()
            assertEquals(done, restore(CAP to preferencesOf(backup)))
            assertEquals(ContentRatingCap.STRICTEST, ProfileRatingCapStore.decode(tvPrefs(CAP)!!))
        }
    }

    @Test
    fun `a cap on the primary, which its editor cannot lift, is replaced`() {
        freshTv()
        write(tvFile(CAP, 1), preferencesOf(cap("teens")))
        restore(CAP to emptyPreferences(), from = 1)
        assertEquals(emptyMap<String, Any>(), values(CAP, 1))
        // And none comes in from a hand-edited backup.
        for (backup in listOf(cap("teens"), intPreferencesKey("cap") to 3)) {
            freshTv()
            restore(CAP to preferencesOf(backup), from = 1)
            assertEquals(emptyMap<String, Any>(), values(CAP, 1))
        }
    }

    // --- Content filters --------------------------------------------------------------------------------

    @Test
    fun `anything but the preview choice is a limit, on the primary too`() {
        val limits = listOf(
            """{"hiddenTitles":[{"keys":["tv:tt0121955"],"name":"South Park"}]}""",
            """{"myWords":["clown"]}""",
            """{"ownPacks":[{"id":"own:1","name":"Ours","words":["clown"]}]}""",
            """{"enabledPacks":["horror"],"previewProfileId":3}""",
        )
        for (json in limits) for (profile in listOf(1, 3)) {
            freshTv()
            write(tvFile(FILTERS, profile), preferencesOf(filters(json)))
            restore(FILTERS to preferencesOf(filters("""{"enabledPacks":["gore"]}""")), from = if (profile == 1) 1 else 2)
            assertEquals(mapOf("settings" to json), values(FILTERS, profile))
        }
    }

    @Test
    fun `unreadable filters give way only to a backup's that limit something`() {
        val unreadable = listOf(filters("{not json"), intPreferencesKey("settings") to 3)
        // The last two are stored limits that hide nothing: they would leave the profile without filters.
        val nothing = listOf(
            """{"previewProfileId":2}""",
            """{"ownPacks":[{"id":"own:1","name":"Ours","words":["clown"]}]}""",
            """{"enabledPacks":["own:1"],"ownPacks":[{"id":"own:1","name":"Ours"}]}""",
        )
        val keeps = listOf(emptyPreferences()) + nothing.map { preferencesOf(filters(it)) } + unreadable.map { preferencesOf(it) }
        for (stored in unreadable) {
            for (backup in keeps) {
                freshTv()
                tv(FILTERS, stored)
                assertEquals(done, restore(FILTERS to backup))
                assertEquals(preferencesOf(stored).asMap().mapKeys { it.key.name }, values(FILTERS))
            }
            freshTv()
            tv(FILTERS, stored)
            restore(FILTERS to preferencesOf(packs))
            assertEquals(value(packs), values(FILTERS))
        }
        val own = filters("""{"enabledPacks":["own:1"],"ownPacks":[{"id":"own:1","name":"Ours","words":["clown"]}]}""")
        freshTv()
        tv(FILTERS, unreadable[0])
        restore(FILTERS to preferencesOf(own))
        assertEquals(value(own), values(FILTERS))
        // Onto a profile without filters, unreadable ones would lock the editor's row: never written.
        for (backup in unreadable) {
            freshTv()
            assertEquals(done, restore(FILTERS to preferencesOf(backup)))
            assertEquals(null, values(FILTERS))
        }
    }

    // --- Live TV: the channel limit's two files, and the switch ------------------------------------------

    private val kids = choice("""{"limited":true,"categories":["kids"]}""")
    private val news = choice("""{"limited":true,"categories":["news"]}""")

    /** The limit as the app reads it from the two files, and Live TV's favorites beside it. */
    private fun channelLimit(): LiveChannelLimit = ProfileLiveChannelsStore.resolve(
        ProfileLiveChannelsStore.decode(tvPrefs(CHANNELS) ?: emptyPreferences()),
        ProfileLiveChannelsStore.decodeMarker(tvPrefs(LIVE_TV) ?: emptyPreferences()),
    )

    private fun allows(category: String) = channelLimit().allows("s#id:a", setOf(category))

    private fun tvFavorites() = LiveTvUserStore.decodeFavorites(values(LIVE_TV)!!["favorites"] as String?)

    @Test
    fun `a kept channel limit keeps its marker, and the rest of Live TV is restored`() {
        // Limited by both files, by the choice alone (a save cut off), or by the marker alone (a lost choice).
        val states = listOf(kids to true, kids to false, kids to null, null to true)
        for ((stored, mark) in states) {
            freshTv()
            if (stored != null) tv(CHANNELS, stored)
            if (mark != null) tv(LIVE_TV, marker(mark), favorites("s#id:tv"))
            restore(CHANNELS to emptyPreferences(), LIVE_TV to preferencesOf(marker(false), favorites("s#id:backup")))
            assertTrue("$stored $mark", channelLimit().limited)
            assertEquals(stored != null, allows("kids"))
            assertFalse(allows("news"))
            assertEquals(true, values(LIVE_TV)!!["live_channels_limited"])
            assertEquals(listOf("s#id:backup"), tvFavorites())
        }
    }

    @Test
    fun `a marker in the shadow copy of a damaged Live TV file still counts`() {
        freshTv()
        tv(CHANNELS, choice("""{"limited":false}"""))
        tvFile(LIVE_TV).writeText("not a proto")
        write(shadow(LIVE_TV), preferencesOf(marker(true), enabled(false)))
        restore(CHANNELS to preferencesOf(news), LIVE_TV to preferencesOf(enabled(true)))
        assertEquals(LiveChannelLimit.Unreadable, channelLimit())
        assertEquals(false, values(LIVE_TV)!!["enabled"])
    }

    @Test
    fun `a backup's channel limit restores whole, and a run cut between its two files ends the same`() {
        freshTv()
        tv(LIVE_TV, favorites("s#id:tv"))
        // The staged Live TV file does not read: the run stops there, after the choice was written.
        dirs.stagedProfile(2).mkdirs()
        val stagedLiveTv = dirs.stagedProfileStore(2, BackupCatalog.store(LIVE_TV)!!).apply { writeText("not a proto") }
        val stagedChoice = dirs.stagedProfileStore(2, BackupCatalog.store(CHANNELS)!!)
        write(stagedChoice, preferencesOf(news))
        assertEquals(RestoreNotice.StoppedPartWay, run())
        assertTrue("the choice comes first, so a cut never opens Live TV", allows("news") && !allows("kids"))
        assertEquals(listOf("s#id:tv"), tvFavorites())

        assertFalse(stagedLiveTv.exists())
        assertEquals(done, restore(CHANNELS to preferencesOf(news), LIVE_TV to preferencesOf(marker(true), favorites("s#id:backup")), attempts = 1))
        assertEquals(value(news), values(CHANNELS))
        assertEquals(mapOf("live_channels_limited" to true, "favorites" to """["s#id:backup"]"""), values(LIVE_TV))
        assertTrue(allows("news") && !allows("kids"))
    }

    @Test
    fun `the primary is never limited, so its backup restores as it is`() {
        freshTv()
        write(tvFile(CHANNELS, 1), preferencesOf(kids))
        write(tvFile(LIVE_TV, 1), preferencesOf(marker(true)))
        restore(CHANNELS to emptyPreferences(), LIVE_TV to preferencesOf(favorites("s#id:a")), from = 1)
        assertEquals(emptyMap<String, Any>(), values(CHANNELS, 1))
        assertEquals(mapOf("favorites" to """["s#id:a"]"""), values(LIVE_TV, 1))
    }

    @Test
    fun `a Live TV file that cannot be opened is kept whole, its switch included`() {
        for (profile in listOf(1, 3)) {
            freshTv()
            val file = tvFile(LIVE_TV, profile)
            write(file, preferencesOf(enabled(false), favorites("s#id:tv")))
            file.setReadable(false)
            assumeFalse(file.canRead())
            assertEquals(done, restore(LIVE_TV to preferencesOf(enabled(true)), from = if (profile == 1) 1 else 2))
            file.setReadable(true)
            assertEquals(mapOf("enabled" to false, "favorites" to """["s#id:tv"]"""), values(LIVE_TV, profile))
        }
    }

    @Test
    fun `Live TV switched off stays off, on takes the backup's`() {
        for (backup in listOf(preferencesOf(enabled(true), favorites("s#id:a")), preferencesOf(favorites("s#id:a")))) {
            freshTv()
            tv(LIVE_TV, enabled(false))
            restore(LIVE_TV to backup)
            assertEquals(mapOf("enabled" to false, "favorites" to """["s#id:a"]"""), values(LIVE_TV))
        }
        for (on in listOf(true, null)) {
            freshTv()
            if (on != null) tv(LIVE_TV, enabled(on))
            restore(LIVE_TV to preferencesOf(enabled(false)))
            assertEquals(mapOf("enabled" to false), values(LIVE_TV))
        }
    }

    private companion object {
        const val NOW = 1_763_000_000_000L
        const val CAP = "profile_rating_cap"
        const val FILTERS = "profile_content_filters"
        const val CHANNELS = "profile_live_channels"
        const val LIVE_TV = "live_tv"
    }
}
