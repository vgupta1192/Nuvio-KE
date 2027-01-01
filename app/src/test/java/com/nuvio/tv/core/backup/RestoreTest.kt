package com.nuvio.tv.core.backup

import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.byteArrayPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.mutablePreferencesOf
import androidx.datastore.preferences.core.preferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import com.nuvio.tv.BuildConfig
import com.nuvio.tv.core.builtinsources.BuiltInSourceVault
import com.nuvio.tv.core.builtinsources.FakeVaultCipher
import com.nuvio.tv.core.builtinsources.NewsServer
import com.nuvio.tv.core.builtinsources.NewznabIndexer
import com.nuvio.tv.core.builtinsources.UsenetAccountStore
import com.nuvio.tv.core.builtinsources.UsenetAccounts
import com.nuvio.tv.core.builtinsources.UsenetBackupSeal
import com.nuvio.tv.core.builtinsources.testVault
import com.nuvio.tv.data.local.ArtworkPickStore
import com.nuvio.tv.data.local.BuiltInSubtitleFont
import com.nuvio.tv.data.local.SubtitleBoxCorners
import com.nuvio.tv.data.local.TestPreferencesDataStore
import com.nuvio.tv.data.local.playerSettingsOver
import com.nuvio.tv.domain.artwork.ArtworkPick
import com.nuvio.tv.domain.artwork.ArtworkType
import com.nuvio.tv.domain.artwork.PosterImage
import com.nuvio.tv.domain.artwork.madeInUse
import com.nuvio.tv.livetv.data.ChannelIdentity
import com.nuvio.tv.livetv.data.LiveReminder
import com.nuvio.tv.livetv.data.LiveReminders
import com.nuvio.tv.livetv.data.LiveTvUserStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import kotlin.io.encoding.Base64
import kotlin.time.Clock
import kotlin.time.Instant

class RestoreTest {

    /** An Error escapes every catch in the applier, as a crash or a kill would end the run. */
    private class Crash : Error()

    private class FakePrefs : SharedPrefsFiles {
        val files = HashMap<String, Map<String, Any>>()
        var crashOnReplace = false
        override fun read(name: String): Map<String, *> = files[name].orEmpty()
        override fun replace(name: String, values: Map<String, Any>) {
            if (crashOnReplace) throw Crash()
            files[name] = values.toMap()
        }
    }

    private val root: File = Files.createTempDirectory("restore").toFile()
    private val filesDir = File(root, "files").apply { mkdirs() }
    private val dirs = RestoreDirs(filesDir)
    private val prefs = FakePrefs()
    private var nowMs = 1_763_000_000_000L
    private val clock = object : Clock {
        override fun now(): Instant = Instant.fromEpochMilliseconds(nowMs)
    }
    private val vc = BuildConfig.VERSION_CODE
    private var space = Long.MAX_VALUE
    private val pin = "246810"

    // Spec 163 B1b: the real Usenet seal over a fake Keystore.
    private val cipher = FakeVaultCipher()
    private val vault = testVault(filesDir, cipher, Dispatchers.Unconfined)
    private val usenetSeal = UsenetBackupSeal { vault }

    private val tvProfiles = listOf(BackupProfile(1, "Living room", false), BackupProfile(3, "kids", false))
    private val exporter = BackupExporter(filesDir, { prefs.read(it) }, { tvProfiles }, clock, Dispatchers.Unconfined, deviceSealed = usenetSeal)
    private val copies = PreRestoreCopies(dirs.copies, exporter, vc, clock, Dispatchers.Unconfined)
    private val stager = RestoreStager(filesDir, prefs, ACCOUNT, copies, vc, clock, Dispatchers.Unconfined, enabled = true, deviceSealed = usenetSeal) { space }

    private fun applier(versionCode: Int = vc) = RestoreApplier(filesDir, prefs, ACCOUNT, versionCode, clock)

    @After
    fun cleanUp() {
        root.deleteRecursively()
    }

    // --- TV state -------------------------------------------------------------------------------

    private fun dataStore(path: String, prefs: Preferences) = runBlocking { PrefsFiles.write(File(filesDir, path), prefs) }

    private fun values(path: String): Map<String, Any>? =
        runBlocking { PrefsFiles.read(File(filesDir, path)) }?.asMap()?.mapKeys { it.key.name }

    private val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 7)

    private fun photoName(n: Int) = "avatar-17630000000${n.toString().padStart(2, '0')}-0123abcd-4567-89ab-cdef-0123456789ab.jpg"

    private fun seedTv() {
        val profilesJson = """[{"id":1,"name":"Living room","avatarColorHex":"#1E88E5"},{"id":3,"name":"kids","avatarColorHex":"#000000","extra":1}]"""
        dataStore("datastore/profile_settings.preferences_pb", preferencesOf(stringPreferencesKey("profiles_json") to profilesJson))
        dataStore("datastore/theme_settings.preferences_pb", preferencesOf(stringPreferencesKey("accent") to "old"))
        File(filesDir, "datastore/theme_settings.preferences_pb.bak").writeText("old shadow")
        dataStore("datastore/theme_settings_p3.preferences_pb", preferencesOf(stringPreferencesKey("accent") to "oldkids"))
        dataStore(
            "datastore/library_preferences.preferences_pb",
            preferencesOf(stringPreferencesKey("library_items") to "[a]", intPreferencesKey("library_mutation_revision") to 7),
        )
        dataStore("datastore/trailer_settings.preferences_pb", preferencesOf(stringPreferencesKey("t") to "tv"))
        dataStore("datastore/profile_look_p3.preferences_pb", preferencesOf(stringPreferencesKey("look") to "tvlook"))
        dataStore("datastore/device_player_settings.preferences_pb", preferencesOf(stringPreferencesKey("tunneling") to "tv"))
        dataStore("datastore/layout_settings_p3.preferences_pb", preferencesOf(stringPreferencesKey("home_catalog_order_keys") to "tv-order"))
        dataStore("datastore/addon_preferences_p3.preferences_pb", preferencesOf(stringPreferencesKey("urls") to "tv-addons"))
        File(filesDir, "cw_enrichment").mkdirs()
        File(filesDir, "cw_enrichment/nextup_3.json").writeText("[]")
        File(filesDir, "cw_enrichment/nextup_2.json").writeText("[]")
        File(filesDir, "cw_enrichment/inprogress_3.json").writeText("[]")
        dataStore("datastore/watched_series_cache_p3.preferences_pb", preferencesOf(stringPreferencesKey("w") to "x"))
        File(filesDir, "datastore/watched_series_cache_p3.preferences_pb.bak").writeText("shadow")
        // last_ok_check_ms is an excluded key: kept from the TV in any store.
        prefs.files["app_locale"] = mapOf("tag" to "en", "last_ok_check_ms" to 9L)
    }

    private fun signIn() {
        prefs.files[ACCOUNT] = mapOf("sb-abc-def-session" to "{}")
    }

    // --- The backup -----------------------------------------------------------------------------

    private val backupProfiles = listOf(BackupProfile(1, "Arshad", false), BackupProfile(2, "Kids", false), BackupProfile(4, "Sara", false))

    private fun header(sealed: Boolean = false, kidsAddons: Boolean = false) = BackupHeader(
        BACKUP_FORMAT_ID, BACKUP_FORMAT_VERSION, vc, "1.3.0-ke104", nowMs - 1_000, BackupKind.MANUAL,
        backupProfiles.map { if (it.id == 2) it.copy(usesPrimaryAddons = kidsAddons) else it }, sealed,
    )

    private fun str(v: String) = BackupValue.Str(v)

    private val entries = listOf(
        BackupEntry.Prefs("theme_settings", 1, mapOf("accent" to str("amber"))),
        BackupEntry.Prefs("theme_settings", 2, mapOf("accent" to str("teal"))),
        BackupEntry.Prefs("library_preferences", 1, mapOf("library_items" to str("[b]"))),
        BackupEntry.Prefs("profile_look", 2, mapOf("look" to str("backuplook"))),
        BackupEntry.Prefs("profile_look", 4, mapOf("look" to str("sara"))),
        BackupEntry.Prefs("layout_settings", 2, mapOf("home_catalog_order_keys" to str("backup-order"), "rows" to str("3"))),
        BackupEntry.Prefs("addon_preferences", 2, mapOf("urls" to str("backup-addons"))),
        BackupEntry.Prefs("device_player_settings", values = mapOf("tunneling" to str("backup"))),
        BackupEntry.Prefs("app_locale", values = mapOf("tag" to str("de"))),
        BackupEntry.TextFile("livetv/hidden.json", "{\"keys\":[1]}"),
        BackupEntry.Photo(photoName(1), Base64.encode(jpeg)),
    )

    private val secrets = listOf(
        BackupEntry.Prefs("tracking_accounts", 1, mapOf("trakt" to str("{token}"))),
        BackupEntry.Prefs("tmdb_api_key", values = mapOf("user_key" to str("k"))),
    )

    private fun backup(sealed: Boolean = false, kidsAddons: Boolean = false, secrets: List<BackupEntry> = this.secrets): ByteArray {
        val h = header(sealed, kidsAddons)
        val box = if (sealed) BackupCodec.sealSecrets(h, secrets, pin, iterations = 1_000) else null
        return ByteArrayOutputStream().also { BackupCodec.write(it, h, BackupBody(entries, box)) }.toByteArray()
    }

    private fun source(bytes: ByteArray) = RestoreSource.Stream { ByteArrayInputStream(bytes) }

    private val all = RestoreRequest(profiles = setOf(1, 2, 4), device = true, secrets = false)

    private fun stage(bytes: ByteArray = backup(), request: RestoreRequest = all) = runBlocking { stager.stage(source(bytes), request) }

    private fun notice() = runBlocking { takeRestoreNotice(filesDir) }

    // --- Tests ----------------------------------------------------------------------------------

    @Test
    fun `signed out, matched profiles get their stores, the TV keeps its excluded keys and untouched stores`() {
        seedTv()
        dataStore(
            "datastore/theme_settings.preferences_pb",
            // An unsent list is excluded but not kept: it would describe the rows just replaced.
            preferencesOf(stringPreferencesKey("accent") to "old", stringPreferencesKey("watched_items_unsent") to "x")
        )
        val staged = stage()
        assertTrue("$staged", staged is RestoreStageResult.Staged)
        assertTrue(dirs.marker.isFile)
        applier().applyIfStaged()

        assertEquals(mapOf("accent" to "amber"), values("datastore/theme_settings.preferences_pb"))
        assertFalse(File(filesDir, "datastore/theme_settings.preferences_pb.bak").exists())
        // Backup "Kids" (2) restores into the TV's "kids" (3).
        assertEquals(mapOf("accent" to "teal"), values("datastore/theme_settings_p3.preferences_pb"))
        assertNull(values("datastore/theme_settings_p2.preferences_pb"))
        assertEquals(mapOf("library_items" to "[b]", "library_mutation_revision" to 7), values("datastore/library_preferences.preferences_pb"))
        assertEquals(mapOf("t" to "tv"), values("datastore/trailer_settings.preferences_pb"))
        assertEquals(mapOf("tunneling" to "backup"), values("datastore/device_player_settings.preferences_pb"))
        assertEquals(mapOf("tag" to "de", "last_ok_check_ms" to 9L), prefs.files["app_locale"])
        assertEquals("{\"keys\":[1]}", File(filesDir, "livetv/hidden.json").readText())
        assertTrue(File(filesDir, "my_photos/${photoName(1)}").readBytes().contentEquals(jpeg))
        assertFalse(File(filesDir, "cw_enrichment/nextup_3.json").exists())
        assertFalse(File(filesDir, "cw_enrichment/inprogress_3.json").exists())
        assertFalse(File(filesDir, "datastore/watched_series_cache_p3.preferences_pb").exists())
        assertFalse(File(filesDir, "datastore/watched_series_cache_p3.preferences_pb.bak").exists())
        assertTrue(File(filesDir, "cw_enrichment/nextup_2.json").exists())
        // No PIN, no secrets: the stores stay as they were (absent from the restore).
        assertNull(values("datastore/tracking_accounts.preferences_pb"))

        assertEquals(RestoreNotice.Done(listOf("Sara"), 0), notice())
        assertNull(notice())
        assertFalse(dirs.marker.exists() || dirs.staged.exists())
    }

    @Test
    fun `This TV settings unticked and a profile unticked stay as they are`() {
        seedTv()
        stage(request = RestoreRequest(profiles = setOf(1), device = false, secrets = false))
        applier().applyIfStaged()
        assertEquals(mapOf("accent" to "amber"), values("datastore/theme_settings.preferences_pb"))
        assertEquals(mapOf("accent" to "oldkids"), values("datastore/theme_settings_p3.preferences_pb"))
        assertTrue(File(filesDir, "cw_enrichment/nextup_3.json").exists())
        assertEquals(mapOf("tunneling" to "tv"), values("datastore/device_player_settings.preferences_pb"))
        assertEquals(mapOf("tag" to "en", "last_ok_check_ms" to 9L), prefs.files["app_locale"])
        assertEquals(RestoreNotice.Done(emptyList(), 0), notice())
    }

    @Test
    fun `signed in, only this TV's own items restore into the matched profiles`() {
        seedTv()
        signIn()
        stage()
        applier().applyIfStaged()
        assertEquals(mapOf("accent" to "old"), values("datastore/theme_settings.preferences_pb"))
        assertEquals(mapOf("library_items" to "[a]", "library_mutation_revision" to 7), values("datastore/library_preferences.preferences_pb"))
        assertEquals(mapOf("look" to "backuplook"), values("datastore/profile_look_p3.preferences_pb"))
        assertEquals(mapOf("tunneling" to "backup"), values("datastore/device_player_settings.preferences_pb"))
        assertTrue(notice() is RestoreNotice.Done)
    }

    @Test
    fun `an account change between confirm and restart applies nothing`() {
        seedTv()
        stage()
        signIn()
        applier().applyIfStaged()
        assertEquals(mapOf("accent" to "old"), values("datastore/theme_settings.preferences_pb"))
        assertEquals(RestoreNotice.AccountChanged, notice())
        assertFalse(dirs.marker.exists() || dirs.staged.exists())
    }

    @Test
    fun `signing out between confirm and restart applies nothing either`() {
        seedTv()
        signIn()
        stage()
        prefs.files.remove(ACCOUNT)
        applier().applyIfStaged()
        assertEquals(mapOf("look" to "tvlook"), values("datastore/profile_look_p3.preferences_pb"))
        assertEquals(RestoreNotice.AccountChanged, notice())
    }

    @Test
    fun `an unticked profile's opened secrets are not staged`() {
        seedTv()
        stage(backup(sealed = true), RestoreRequest(profiles = setOf(2), device = false, secrets = true, pin = pin))
        assertFalse(dirs.stagedProfileStore(1, BackupCatalog.store("tracking_accounts")!!).exists())
        applier().applyIfStaged()
        assertNull(values("datastore/tracking_accounts.preferences_pb"))
        // TV-wide keys travel with the ticked passwords and keys.
        assertEquals(mapOf("user_key" to "k"), values("datastore/tmdb_api_key.preferences_pb"))
        assertFalse(RestoreRequest(setOf(1), false, true, pin).toString().contains(pin))
    }

    @Test
    fun `had_nuvio_auth alone counts as signed in`() {
        seedTv()
        dataStore("datastore/auth_session_notice_store.preferences_pb", preferencesOf(androidx.datastore.preferences.core.booleanPreferencesKey("had_nuvio_auth") to true))
        stage()
        applier().applyIfStaged()
        assertEquals(mapOf("accent" to "old"), values("datastore/theme_settings.preferences_pb"))
        assertEquals(mapOf("look" to "backuplook"), values("datastore/profile_look_p3.preferences_pb"))
        assertEquals(RestoreNotice.Done(listOf("Sara"), 0), notice())
    }

    @Test
    fun `signed in with the PIN, the passwords and keys restore and synced stores do not`() {
        seedTv()
        signIn()
        stage(backup(sealed = true), all.copy(secrets = true, pin = pin))
        applier().applyIfStaged()
        assertEquals(mapOf("trakt" to "{token}"), values("datastore/tracking_accounts.preferences_pb"))
        assertEquals(mapOf("user_key" to "k"), values("datastore/tmdb_api_key.preferences_pb"))
        assertEquals(mapOf("accent" to "old"), values("datastore/theme_settings.preferences_pb"))
    }

    @Test
    fun `a run is counted before it applies, so a crash mid-apply reruns once and a second crash gives up`() {
        seedTv()
        stage()
        prefs.crashOnReplace = true
        assertThrows(Crash::class.java) { applier().applyIfStaged() }
        assertEquals(1, runBlocking { PrefsFiles.read(dirs.marker) }!!.let(RestoreMarker::of)!!.attempts)
        assertTrue(dirs.staged.isDirectory)
        // Profile stores come before This TV's: already written by the crashed run.
        assertEquals(mapOf("accent" to "amber"), values("datastore/theme_settings.preferences_pb"))

        assertThrows(Crash::class.java) { applier().applyIfStaged() }
        assertEquals(2, runBlocking { PrefsFiles.read(dirs.marker) }!!.let(RestoreMarker::of)!!.attempts)
        prefs.crashOnReplace = false
        applier().applyIfStaged()
        assertEquals(RestoreNotice.StoppedPartWay, notice())
        assertFalse(dirs.marker.exists() || dirs.staged.exists())
    }

    @Test
    fun `a rerun after a crash ends as a clean run would`() {
        seedTv()
        stage()
        prefs.crashOnReplace = true
        assertThrows(Crash::class.java) { applier().applyIfStaged() }
        prefs.crashOnReplace = false
        applier().applyIfStaged()
        assertEquals(RestoreNotice.Done(listOf("Sara"), 0), notice())
        assertEquals(mapOf("library_items" to "[b]", "library_mutation_revision" to 7), values("datastore/library_preferences.preferences_pb"))
        assertEquals(mapOf("tag" to "de", "last_ok_check_ms" to 9L), prefs.files["app_locale"])
        assertEquals(1, File(filesDir, "my_photos").listFiles()!!.size)
    }

    @Test
    fun `matching runs again at apply - a profile renamed since the confirm is skipped`() {
        seedTv()
        stage()
        val renamed = """[{"id":1,"name":"Living room","avatarColorHex":"#1E88E5"},{"id":3,"name":"Teens","avatarColorHex":"#000000"}]"""
        dataStore("datastore/profile_settings.preferences_pb", preferencesOf(stringPreferencesKey("profiles_json") to renamed))
        applier().applyIfStaged()
        assertEquals(mapOf("accent" to "oldkids"), values("datastore/theme_settings_p3.preferences_pb"))
        assertEquals(RestoreNotice.Done(listOf("Kids", "Sara"), 0), notice())
    }

    @Test
    fun `a missing or garbled profile list matches the primary only`() {
        for (list in listOf(null, "not json")) {
            seedTv()
            stage()
            if (list == null) File(filesDir, "datastore/profile_settings.preferences_pb").delete()
            else dataStore("datastore/profile_settings.preferences_pb", preferencesOf(stringPreferencesKey("profiles_json") to list))
            applier().applyIfStaged()
            assertEquals(mapOf("accent" to "amber"), values("datastore/theme_settings.preferences_pb"))
            assertEquals(mapOf("accent" to "oldkids"), values("datastore/theme_settings_p3.preferences_pb"))
            assertEquals(RestoreNotice.Done(listOf("Kids", "Sara"), 0), notice())
        }
    }

    @Test
    fun `after a cut-off run any refusal reports part-way, and a garbled marker is dropped`() {
        seedTv()
        stage()
        val marker = runBlocking { PrefsFiles.read(dirs.marker) }!!.let(RestoreMarker::of)!!
        runBlocking { PrefsFiles.write(dirs.marker, marker.copy(attempts = 1).toPreferences()) }
        nowMs += RestoreApplier.MAX_AGE_MS + 1
        applier().applyIfStaged()
        assertEquals(RestoreNotice.StoppedPartWay, notice())

        nowMs = 1_763_000_000_000L
        stage()
        dirs.marker.writeText("not a proto")
        applier().applyIfStaged()
        assertEquals(RestoreNotice.StoppedPartWay, notice())
        assertFalse(dirs.marker.exists() || dirs.staged.exists())
        assertEquals(mapOf("accent" to "old"), values("datastore/theme_settings.preferences_pb"))
    }

    @Test
    fun `temp files a killed run left beside its targets are swept`() {
        seedTv()
        val leftover = File(filesDir, "datastore/tracking_accounts.preferences_pb$RESTORE_TMP").apply { writeText("token") }
        stage()
        applier().applyIfStaged()
        assertFalse(leftover.exists())
    }

    @Test
    fun `a staging too old, dated in the future or from another version is discarded unapplied`() {
        for (case in 0..2) {
            seedTv()
            stage()
            val applier = when (case) {
                0 -> applier().also { nowMs += RestoreApplier.MAX_AGE_MS + 1 }
                1 -> applier().also { nowMs -= 1 }
                else -> applier(versionCode = vc + 1)
            }
            applier.applyIfStaged()
            assertEquals("case $case", mapOf("accent" to "old"), values("datastore/theme_settings.preferences_pb"))
            assertEquals("case $case", RestoreNotice.Discarded, notice())
            assertFalse(dirs.marker.exists() || dirs.staged.exists())
            nowMs = 1_763_000_000_000L
        }
    }

    @Test
    fun `a run cut off once runs again, a third start gives up with the part-way notice`() {
        seedTv()
        stage()
        val marker = runBlocking { PrefsFiles.read(dirs.marker) }!!.let(RestoreMarker::of)!!
        // As if the first run was killed after counting itself.
        runBlocking { PrefsFiles.write(dirs.marker, marker.copy(attempts = 1).toPreferences()) }
        applier().applyIfStaged()
        assertEquals(mapOf("accent" to "amber"), values("datastore/theme_settings.preferences_pb"))
        assertTrue(notice() is RestoreNotice.Done)

        seedTv()
        stage()
        runBlocking { PrefsFiles.write(dirs.marker, marker.copy(attempts = 2).toPreferences()) }
        applier().applyIfStaged()
        assertEquals(mapOf("accent" to "old"), values("datastore/theme_settings.preferences_pb"))
        assertEquals(RestoreNotice.StoppedPartWay, notice())
        assertFalse(dirs.marker.exists() || dirs.staged.exists())
    }

    @Test
    fun `an error inside the apply stops it with the part-way notice and drops the staging`() {
        seedTv()
        stage()
        dirs.stagedProfileStore(2, BackupCatalog.store("theme_settings")!!).writeText("not a proto")
        applier().applyIfStaged()
        assertEquals(RestoreNotice.StoppedPartWay, notice())
        assertFalse(dirs.marker.exists() || dirs.staged.exists())
    }

    @Test
    fun `an unreadable target is replaced without its kept keys`() {
        seedTv()
        File(filesDir, "datastore/library_preferences.preferences_pb").writeText("not a proto")
        stage()
        applier().applyIfStaged()
        assertEquals(mapOf("library_items" to "[b]"), values("datastore/library_preferences.preferences_pb"))
    }

    @Test
    fun `a damaged target keeps the kept keys of its shadow copy`() {
        seedTv()
        val library = File(filesDir, "datastore/library_preferences.preferences_pb")
        library.copyTo(File(library.path + ".bak"))
        library.writeText("not a proto")
        stage()
        applier().applyIfStaged()
        assertEquals(mapOf("library_items" to "[b]", "library_mutation_revision" to 7), values("datastore/library_preferences.preferences_pb"))
    }

    @Test
    fun `staging leftovers without a marker are deleted and never applied`() {
        seedTv()
        stage()
        dirs.marker.delete()
        applier().applyIfStaged()
        assertFalse(dirs.staged.exists())
        assertEquals(mapOf("accent" to "old"), values("datastore/theme_settings.preferences_pb"))
        assertNull(notice())
    }

    @Test
    fun `addons differ - the TV keeps its addon store and addon-owned layout keys`() {
        seedTv()
        stage(backup(kidsAddons = true))
        applier().applyIfStaged()
        assertEquals(mapOf("urls" to "tv-addons"), values("datastore/addon_preferences_p3.preferences_pb"))
        assertEquals(mapOf("home_catalog_order_keys" to "tv-order", "rows" to "3"), values("datastore/layout_settings_p3.preferences_pb"))
    }

    @Test
    fun `addons same - the addon store and layout keys come from the backup`() {
        seedTv()
        stage()
        applier().applyIfStaged()
        assertEquals(mapOf("urls" to "backup-addons"), values("datastore/addon_preferences_p3.preferences_pb"))
        assertEquals(mapOf("home_catalog_order_keys" to "backup-order", "rows" to "3"), values("datastore/layout_settings_p3.preferences_pb"))
    }

    @Test
    fun `secrets need the right PIN, a wrong one stages nothing and makes no copy`() {
        seedTv()
        val withSecrets = all.copy(secrets = true, pin = "999999")
        assertEquals(RestoreStageResult.WrongPin, stage(backup(sealed = true), withSecrets))
        assertEquals(RestoreStageResult.WrongPin, stage(backup(sealed = true), withSecrets.copy(pin = null)))
        assertFalse(dirs.marker.exists() || dirs.staged.exists())
        assertEquals(emptyList<File>(), runBlocking { copies.list() })

        assertTrue(stage(backup(sealed = true), withSecrets.copy(pin = pin)) is RestoreStageResult.Staged)
        applier().applyIfStaged()
        assertEquals(mapOf("trakt" to "{token}"), values("datastore/tracking_accounts.preferences_pb"))
        assertEquals(mapOf("user_key" to "k"), values("datastore/tmdb_api_key.preferences_pb"))
    }

    @Test
    fun `secrets unticked leave the sealed part unopened`() {
        seedTv()
        assertTrue(stage(backup(sealed = true), all) is RestoreStageResult.Staged)
        applier().applyIfStaged()
        assertNull(values("datastore/tracking_accounts.preferences_pb"))
    }

    @Test
    fun `the pre-restore copy holds the TV as it was, secrets unsealed, and undoes the restore`() {
        seedTv()
        dataStore("datastore/tracking_accounts.preferences_pb", preferencesOf(stringPreferencesKey("trakt") to "tv-token"))
        val staged = stage(backup(sealed = true), all.copy(secrets = true, pin = pin)) as RestoreStageResult.Staged
        assertEquals(listOf(staged.copy), runBlocking { copies.list() })
        val copy = staged.copy.inputStream().use { BackupCodec.read(it, vc, trustedCopy = true) } as BackupReadResult.Ok
        assertEquals(BackupKind.PRE_RESTORE_COPY, copy.header.kind)
        assertEquals(tvProfiles, copy.header.profiles)
        // A restore only adds photos, so the copy holds none.
        assertTrue(copy.body.entries.none { it is BackupEntry.Photo })
        assertTrue(copy.body.copySecrets.any { it is BackupEntry.Prefs && it.store == "tracking_accounts" && it.values["trakt"] == str("tv-token") })
        applier().applyIfStaged()
        assertEquals(mapOf("trakt" to "{token}"), values("datastore/tracking_accounts.preferences_pb"))

        nowMs += 60_000
        val undo = runBlocking { stager.stage(RestoreSource.Copy(staged.copy), RestoreRequest(setOf(1, 3), device = true, secrets = true)) }
        assertTrue("$undo", undo is RestoreStageResult.Staged)
        applier().applyIfStaged()
        assertEquals(mapOf("accent" to "old"), values("datastore/theme_settings.preferences_pb"))
        assertEquals(mapOf("accent" to "oldkids"), values("datastore/theme_settings_p3.preferences_pb"))
        assertEquals(mapOf("trakt" to "tv-token"), values("datastore/tracking_accounts.preferences_pb"))
        assertEquals(mapOf("tag" to "en", "last_ok_check_ms" to 9L), prefs.files["app_locale"])
    }

    @Test
    fun `a backup made on System default language resets a language chosen since`() {
        // System default: never chosen (no tag), or picked again in the language picker (an empty tag).
        // last_ok_check_ms is an excluded key, kept from the TV.
        for (made in listOf(mapOf("last_ok_check_ms" to 9L), mapOf("locale_tag" to "", "last_ok_check_ms" to 9L))) {
            seedTv()
            prefs.files["app_locale"] = made
            val file = File(root, "made-on-default.json.gz")
            assertTrue(runBlocking { exporter.export(file, pin = null) } is BackupExportResult.Written)
            prefs.files["app_locale"] = mapOf("locale_tag" to "de", "last_ok_check_ms" to 9L)
            nowMs += 60_000
            val staged = runBlocking { stager.stage(source(file.readBytes()), RestoreRequest(setOf(1, 3), device = true, secrets = false)) }
            assertTrue("$staged", staged is RestoreStageResult.Staged)
            applier().applyIfStaged()
            assertEquals(made, prefs.files["app_locale"])
        }
    }

    @Test
    fun `a copy is trusted only from the copies folder`() {
        seedTv()
        val staged = stage() as RestoreStageResult.Staged
        val outside = File(root, staged.copy.name).also { staged.copy.copyTo(it) }
        val result = runBlocking { stager.stage(RestoreSource.Copy(outside), all) }
        assertTrue("$result", result is RestoreStageResult.Refused && (result.read as BackupReadResult.Invalid).reason == BackupReadResult.Reason.DAMAGED)
    }

    @Test
    fun `copies keep the newest two, never the one being restored`() {
        seedTv()
        val made = (1..3).map { nowMs += 1_000; (stage() as RestoreStageResult.Staged).copy }
        assertEquals(made.takeLast(2).reversed(), runBlocking { copies.list() })
        // Restoring the oldest kept copy keeps it, beside the new one.
        nowMs += 1_000
        val restoring = made[1]
        val again = runBlocking { stager.stage(RestoreSource.Copy(restoring), RestoreRequest(setOf(1), device = false, secrets = false)) } as RestoreStageResult.Staged
        assertEquals(listOf(again.copy, made[2], restoring), runBlocking { copies.list() })
    }

    @Test
    fun `a clock set back never prunes the copy just made`() {
        seedTv()
        repeat(2) { nowMs += 1_000; stage() }
        nowMs -= 60_000
        val made = (stage() as RestoreStageResult.Staged).copy
        assertTrue(made.exists())
        assertEquals(3, runBlocking { copies.list() }.size)
    }

    @Test
    fun `a copy that cannot be made stops the restore before anything is staged`() {
        seedTv()
        dirs.copies.parentFile!!.mkdirs()
        dirs.copies.writeText("a file where the folder goes")
        val result = stage()
        assertTrue("$result", result is RestoreStageResult.CopyFailed)
        assertFalse(dirs.marker.exists() || dirs.staged.exists())
    }

    @Test
    fun `refused files, too little space and the switch stage nothing`() {
        seedTv()
        val newer = ByteArrayOutputStream().also { BackupCodec.write(it, header().copy(appVersionCode = vc + 1), BackupBody(entries)) }.toByteArray()
        assertTrue(stage(newer) is RestoreStageResult.Refused)
        space = 0
        assertEquals(RestoreStageResult.NoSpace, stage())
        val off = RestoreStager(filesDir, prefs, ACCOUNT, copies, vc, clock, Dispatchers.Unconfined, enabled = false, deviceSealed = usenetSeal)
        assertEquals(RestoreStageResult.Disabled, runBlocking { off.stage(source(backup()), all) })
        assertFalse(dirs.marker.exists() || dirs.staged.exists())
        assertEquals(emptyList<File>(), runBlocking { copies.list() })
    }

    @Test
    fun `photos are added by name, never deleted, and none past the cap`() {
        seedTv()
        val gallery = File(filesDir, "my_photos").apply { mkdirs() }
        // 11 of the TV's own photos leave one free slot for the backup's three.
        for (n in 1..11) File(gallery, photoName(n + 10)).writeBytes(jpeg)
        val photos = (1..3).map { BackupEntry.Photo(photoName(it), Base64.encode(jpeg)) }
        val bytes = ByteArrayOutputStream().also { BackupCodec.write(it, header(), BackupBody(entries.filter { it !is BackupEntry.Photo } + photos)) }.toByteArray()
        stage(bytes)
        applier().applyIfStaged()
        assertEquals(12, gallery.listFiles()!!.size)
        assertTrue(File(gallery, photoName(1)).exists())
        assertEquals(RestoreNotice.Done(listOf("Sara"), 2), notice())
    }

    @Test
    fun `every backup work file lives in the one folder the sign-out wipe deletes`() {
        val root = File(filesDir, RestoreDirs.DIR_NAME)
        assertEquals(root, dirs.root)
        for (f in listOf(dirs.staged, dirs.marker, dirs.notice, dirs.copies, dirs.stagedPhotos)) {
            assertTrue(f.path, f.toPath().startsWith(root.toPath()))
        }
        seedTv()
        val copy = (stage() as RestoreStageResult.Staged).copy
        assertTrue(copy.toPath().startsWith(root.toPath()))
        val auth = File("src/main/java/com/nuvio/tv/core/auth/AccountLocalDataResetService.kt").readText()
        assertTrue("the sign-out wipe no longer deletes the backup work folder", "RestoreDirs.DIR_NAME" in auth)
    }

    @Test
    fun `marker and notice round-trip, and a foreign marker is refused`() {
        val marker = RestoreMarker(vc, 5, 1, true, listOf(BackupProfile(1, "A", false), BackupProfile(3, "B", true)))
        assertEquals(marker, RestoreMarker.of(marker.toPreferences()))
        assertNull(RestoreMarker.of(marker.copy(profiles = listOf(BackupProfile(2, "B", true))).toPreferences()))
        assertNull(RestoreMarker.of(preferencesOf(intPreferencesKey("version_code") to 1)))
        for (n in listOf(RestoreNotice.Done(listOf("B", "A", "B"), 2), RestoreNotice.StoppedPartWay, RestoreNotice.Discarded, RestoreNotice.AccountChanged)) {
            assertEquals(n, restoreNoticeOf(n.toPreferences()))
        }
    }

    @Test
    fun `kept keys come from the target, never from the backup`() {
        val incoming = preferencesOf(stringPreferencesKey("a") to "new", intPreferencesKey("library_mutation_revision") to 99)
        val current = preferencesOf(stringPreferencesKey("a") to "old", intPreferencesKey("watch_progress_delta_cursor") to 3)
        val merged = withKeptKeys(incoming, current, BackupCatalog.excludedKeys)
        assertEquals(mapOf("a" to "new", "watch_progress_delta_cursor" to 3), merged.asMap().mapKeys { it.key.name })
    }

    @Test
    fun `the unsent lists and their watermarks come from neither side`() {
        val dropped = BackupCatalog.droppedOnRestore
        assertTrue(BackupCatalog.excludedKeys.containsAll(dropped))
        assertEquals(
            setOf(
                "last_successful_push_ms", "watch_progress_unsent", "watch_progress_pending_deletes",
                "last_successful_watched_push_ms", "watched_items_unsent", "watched_items_pending_deletes",
                "library_pending_deletes"
            ),
            dropped
        )
        val both = preferencesOf(*dropped.map { stringPreferencesKey(it) to "x" }.toTypedArray())
        assertTrue(withKeptKeys(both, both, BackupCatalog.excludedKeys, dropped).asMap().isEmpty())
    }

    @Test
    fun `a title removed on this TV comes back with a restore`() {
        seedTv()
        dataStore(
            "datastore/library_preferences.preferences_pb",
            preferencesOf(
                stringPreferencesKey("library_items") to "[a]", stringSetPreferencesKey("library_pending_deletes") to setOf("b"),
                intPreferencesKey("library_mutation_revision") to 7,
            ),
        )
        stage()
        applier().applyIfStaged()
        // library_pending_deletes would hide the restored title on every read (LibrarySyncReducer.sanitize).
        assertEquals(mapOf("library_items" to "[b]", "library_mutation_revision" to 7), values("datastore/library_preferences.preferences_pb"))
    }

    // --- Spec 201 L14-02: the tracker files of a replaced sign-in --------------------------------------

    private fun trackerFile(path: String) = File(filesDir, path)

    private val replacedTrackerFiles = listOf(
        "simkl_sync/snapshot_1.json", "simkl_sync/snapshot_1.json.tmp", "simkl_sync/pending_1.json", "mdblist_sync/snapshot_1.json",
    )

    private val otherTrackerFiles = listOf(
        "simkl_sync/snapshot_3.json", "simkl_sync/pending_3.json", "mdblist_sync/snapshot_3.json",
        "mdblist_sync/tvdb_maps.json", "mdblist_sync/ratings.json", "wetrakr_sync/snapshot_1.json", "wetrakr_sync/pending_1.json",
    )

    private fun seedTrackers() {
        for (path in replacedTrackerFiles + otherTrackerFiles) trackerFile(path).apply { parentFile!!.mkdirs() }.writeText("{}")
        dataStore("datastore/tracking_accounts.preferences_pb", preferencesOf(stringPreferencesKey("simkl") to "tv"))
    }

    @Test
    fun `restored sign-ins drop that profile's Simkl and MDBList files and nothing else`() {
        seedTv()
        seedTrackers()
        stage(backup(sealed = true), all.copy(secrets = true, pin = pin))
        applier().applyIfStaged()
        assertEquals(mapOf("trakt" to "{token}"), values("datastore/tracking_accounts.preferences_pb"))
        for (path in replacedTrackerFiles) assertFalse(path, trackerFile(path).exists())
        for (path in otherTrackerFiles) assertTrue(path, trackerFile(path).exists())
    }

    @Test
    fun `a restore without the passwords and keys keeps every tracker file`() {
        seedTv()
        seedTrackers()
        stage()
        applier().applyIfStaged()
        for (path in replacedTrackerFiles + otherTrackerFiles) assertTrue(path, trackerFile(path).exists())
    }

    private val scout = "datastore/scout.preferences_pb"

    private fun seedSentRatings() = dataStore(
        scout, preferencesOf(stringPreferencesKey("picks") to "tv", stringPreferencesKey("simkl_sent") to "tv", stringPreferencesKey("wetrakr_sent") to "tv"),
    )

    private fun scoutBackup(sealed: Boolean): ByteArray {
        val h = header(sealed)
        val prefs = BackupEntry.Prefs("scout", 1, mapOf("picks" to str("backup")))
        val box = if (sealed) BackupCodec.sealSecrets(h, secrets, pin, iterations = 1_000) else null
        return ByteArrayOutputStream().also { BackupCodec.write(it, h, BackupBody(listOf(prefs), box)) }.toByteArray()
    }

    @Test
    fun `the record of sent ratings stays with the TV's sign-ins, and goes with a replaced Simkl one`() {
        seedTv()
        seedSentRatings()
        stage(scoutBackup(sealed = false))
        applier().applyIfStaged()
        assertEquals(mapOf("picks" to "backup", "simkl_sent" to "tv", "wetrakr_sent" to "tv"), values(scout))

        stage(scoutBackup(sealed = true), all.copy(secrets = true, pin = pin))
        applier().applyIfStaged()
        assertEquals(mapOf("picks" to "backup", "wetrakr_sent" to "tv"), values(scout))

        // An older backup may still carry them: they never replace the TV's.
        val older = preferencesOf(stringPreferencesKey("simkl_sent") to "backup", stringPreferencesKey("wetrakr_sent") to "backup")
        assertTrue(withKeptKeys(older, null, BackupCatalog.excludedKeys, BackupCatalog.droppedOnRestore).asMap().isEmpty())
    }

    @Test
    fun `a replaced sign-in drops the Simkl record when the backup has no scout entry too`() {
        seedTv()
        seedSentRatings()
        File(filesDir, "$scout.bak").writeText("old shadow")
        stage(backup(sealed = true), all.copy(secrets = true, pin = pin))
        applier().applyIfStaged()
        assertEquals(mapOf("picks" to "tv", "wetrakr_sent" to "tv"), values(scout))
        assertFalse(File(filesDir, "$scout.bak").exists())
    }

    @Test
    fun `a snapshot that cannot be deleted stops the restore with the TV's own sign-in in place`() {
        seedTv()
        seedTrackers()
        // A folder with a file in it: File.delete() refuses it.
        trackerFile("simkl_sync/snapshot_1.json").delete()
        trackerFile("simkl_sync/snapshot_1.json/x").apply { parentFile!!.mkdirs() }.writeText("x")
        stage(backup(sealed = true), all.copy(secrets = true, pin = pin))
        applier().applyIfStaged()
        assertEquals(mapOf("simkl" to "tv"), values("datastore/tracking_accounts.preferences_pb"))
        assertEquals(RestoreNotice.StoppedPartWay, notice())
    }

    // --- Spec 201 L14-03 -------------------------------------------------------------------------------

    @Test
    fun `a damaged profile list is matched from its shadow copy`() {
        seedTv()
        stage()
        val list = File(filesDir, "datastore/profile_settings.preferences_pb")
        list.copyTo(File(list.path + ".bak"))
        list.writeText("not a proto")
        applier().applyIfStaged()
        assertEquals(mapOf("accent" to "teal"), values("datastore/theme_settings_p3.preferences_pb"))
        assertEquals(RestoreNotice.Done(listOf("Sara"), 0), notice())
    }

    // --- Spec 201 L14-04: the subtitle font ------------------------------------------------------------

    private fun font(id: Any?, name: String? = null): Preferences = mutablePreferencesOf().apply {
        when (id) {
            is String -> this[stringPreferencesKey("subtitle_font_id")] = id
            is Int -> this[intPreferencesKey("subtitle_font_id")] = id
        }
        if (name != null) this[stringPreferencesKey("subtitle_font_name")] = name
    }

    private fun mergedFont(incoming: Preferences, current: Preferences?): Map<String, Any> =
        withKeptKeys(incoming, current, BackupCatalog.excludedKeys, BackupCatalog.droppedOnRestore).asMap().mapKeys { it.key.name }

    @Test
    fun `a font every TV has is restored, a phone-sent one on either side leaves the TV's choice`() {
        val inter = BuiltInSubtitleFont.INTER.id
        val dmSans = BuiltInSubtitleFont.DM_SANS.id
        val phone = font("font-1-abc", "Papyrus")
        val phoneKept = mapOf("subtitle_font_id" to "font-1-abc", "subtitle_font_name" to "Papyrus")

        assertEquals(mapOf("subtitle_font_id" to inter), mergedFont(font(inter, "Crafted"), null))
        assertEquals(mapOf("subtitle_font_id" to inter), mergedFont(font(inter), font(dmSans, "DM Sans 9pt")))
        // Default, written as a blank id.
        assertEquals(mapOf("subtitle_font_id" to ""), mergedFont(font(""), font(inter, "Inter")))

        assertEquals(phoneKept, mergedFont(font(inter), phone))
        assertEquals(mapOf("subtitle_font_id" to inter), mergedFont(phone, font(inter)))
        // An older backup has no key; a crafted one may hold another type.
        assertEquals(mapOf("subtitle_font_id" to inter), mergedFont(font(null), font(inter)))
        assertEquals(mapOf("subtitle_font_id" to inter), mergedFont(font(7), font(inter)))
        assertEquals(emptyMap<String, Any>(), mergedFont(phone, null))
    }

    @Test
    fun `restoring the safety copy brings Default back, for a profile with no player settings file too`() {
        seedTv()
        val path = "datastore/player_settings_p3.preferences_pb"
        val withFont = BackupBody(listOf(BackupEntry.Prefs("player_settings", 2, mapOf("subtitle_font_id" to str(BuiltInSubtitleFont.INTER.id)))))
        val bytes = ByteArrayOutputStream().also { BackupCodec.write(it, header(), withFont) }.toByteArray()
        val copy = (stage(bytes) as RestoreStageResult.Staged).copy
        applier().applyIfStaged()
        assertEquals(mapOf("subtitle_font_id" to BuiltInSubtitleFont.INTER.id), values(path))

        val undo = runBlocking { stager.stage(RestoreSource.Copy(copy), RestoreRequest(profiles = setOf(1, 3), device = true, secrets = false)) }
        assertTrue("$undo", undo is RestoreStageResult.Staged)
        applier().applyIfStaged()
        assertEquals(mapOf("subtitle_font_id" to ""), values(path))
    }

    /** Spec 213 (REL-DATA-1): exported in the safety copy and restored; a backup from before the key reads as Sharp. */
    @Test
    fun `subtitle corners come back from a backup, an older backup without them gives Sharp`() {
        seedTv()
        val path = "datastore/player_settings_p3.preferences_pb"
        val kids = TestPreferencesDataStore()
        runBlocking { playerSettingsOver(kids).setSubtitleBoxCorners(SubtitleBoxCorners.ROUND) }
        dataStore(path, kids.value)
        fun corners() = runBlocking {
            playerSettingsOver(TestPreferencesDataStore(PrefsFiles.read(File(filesDir, path))!!)).playerSettings.first().subtitleStyle.boxCorners
        }

        val old = BackupBody(listOf(BackupEntry.Prefs("player_settings", 2, mapOf("subtitle_preferred_language" to str("fr")))))
        val copy = (stage(ByteArrayOutputStream().also { BackupCodec.write(it, header(), old) }.toByteArray()) as RestoreStageResult.Staged).copy
        applier().applyIfStaged()
        assertEquals(SubtitleBoxCorners.SHARP, corners())

        val undo = runBlocking { stager.stage(RestoreSource.Copy(copy), RestoreRequest(profiles = setOf(1, 3), device = true, secrets = false)) }
        assertTrue("$undo", undo is RestoreStageResult.Staged)
        applier().applyIfStaged()
        assertEquals(SubtitleBoxCorners.ROUND, corners())
    }

    /** Spec 222 S2 (REL-DATA-1): exported in the safety copy and restored; a backup from before the key reads as on. */
    @Test
    fun `the switch for subtitles after a rewind comes back from a backup, an older backup without it gives on`() {
        seedTv()
        val path = "datastore/player_settings_p3.preferences_pb"
        val kids = TestPreferencesDataStore()
        runBlocking { playerSettingsOver(kids).setSubtitlesAfterRewind(false) }
        dataStore(path, kids.value)
        fun on() = runBlocking {
            playerSettingsOver(TestPreferencesDataStore(PrefsFiles.read(File(filesDir, path))!!)).playerSettings.first().subtitlesAfterRewind
        }

        val old = BackupBody(listOf(BackupEntry.Prefs("player_settings", 2, mapOf("subtitle_preferred_language" to str("fr")))))
        val copy = (stage(ByteArrayOutputStream().also { BackupCodec.write(it, header(), old) }.toByteArray()) as RestoreStageResult.Staged).copy
        applier().applyIfStaged()
        assertTrue(on())

        val undo = runBlocking { stager.stage(RestoreSource.Copy(copy), RestoreRequest(profiles = setOf(1, 3), device = true, secrets = false)) }
        assertTrue("$undo", undo is RestoreStageResult.Staged)
        applier().applyIfStaged()
        assertEquals(false, on())
    }

    /** Spec 222 S4 (REL-DATA-1): exported in the safety copy and restored; a backup from before the key gives none. */
    @Test
    fun `a profile's language comes back from a backup, an older backup gives none`() {
        seedTv()
        val path = "datastore/theme_settings_p3.preferences_pb"
        val mine = mapOf("selected_font" to "INTER", "profile_language_tag" to "ur")
        dataStore(path, preferencesOf(*mine.map { (key, value) -> stringPreferencesKey(key) to value }.toTypedArray()))

        val older = mapOf("selected_font" to "INTER")
        val old = BackupBody(listOf(BackupEntry.Prefs("theme_settings", 2, older.mapValues { str(it.value) })))
        val copy = (stage(ByteArrayOutputStream().also { BackupCodec.write(it, header(), old) }.toByteArray()) as RestoreStageResult.Staged).copy
        applier().applyIfStaged()
        assertEquals(older, values(path))

        val undo = runBlocking { stager.stage(RestoreSource.Copy(copy), RestoreRequest(profiles = setOf(1, 3), device = true, secrets = false)) }
        assertTrue("$undo", undo is RestoreStageResult.Staged)
        applier().applyIfStaged()
        assertEquals(mine, values(path))
    }

    /** Spec 222 S5 (REL-DATA-1): exported in the safety copy and restored; a backup from before the keys gives no second one. */
    @Test
    fun `a title's second subtitle comes back from a backup, an older backup gives none`() {
        seedTv()
        val path = "datastore/track_preference_p3.preferences_pb"
        val mine = mapOf("sub_type|tt1" to "INTERNAL", "sub2_lang|tt1" to "ur", "sub2_addon_id|tt1" to "x", "sub2_addon_name|tt1" to "Subs", "ts|tt1" to "5")
        dataStore(path, preferencesOf(*mine.map { (key, value) -> stringPreferencesKey(key) to value }.toTypedArray()))

        val older = mapOf("sub_type|tt1" to "INTERNAL", "ts|tt1" to "4")
        val old = BackupBody(listOf(BackupEntry.Prefs("track_preference", 2, older.mapValues { str(it.value) })))
        val copy = (stage(ByteArrayOutputStream().also { BackupCodec.write(it, header(), old) }.toByteArray()) as RestoreStageResult.Staged).copy
        applier().applyIfStaged()
        assertEquals(older, values(path))

        val undo = runBlocking { stager.stage(RestoreSource.Copy(copy), RestoreRequest(profiles = setOf(1, 3), device = true, secrets = false)) }
        assertTrue("$undo", undo is RestoreStageResult.Staged)
        applier().applyIfStaged()
        assertEquals(mine, values(path))
    }

    /** Spec 222 S3 (REL-DATA-1): the choice travels without a path or a name; the file itself stays on its TV. */
    @Test
    fun `a title's phone subtitle choice comes back from a backup`() {
        seedTv()
        val path = "datastore/track_preference_p3.preferences_pb"
        val choice = mapOf("sub_type|tt1" to "PHONE", "ts|tt1" to "4")
        val body = BackupBody(listOf(BackupEntry.Prefs("track_preference", 2, choice.mapValues { str(it.value) })))
        assertTrue(stage(ByteArrayOutputStream().also { BackupCodec.write(it, header(), body) }.toByteArray()) is RestoreStageResult.Staged)
        applier().applyIfStaged()
        assertEquals(choice, values(path))
    }

    @Test
    fun `an older backup's old-form subtitle languages read right after the restart, in every profile`() = runBlocking {
        seedTv()
        // No migration_* flags, "forced" kept as a language (before the forced-subtitles switch existed).
        val old = BackupBody(
            listOf(
                BackupEntry.Prefs(
                    "player_settings", 1,
                    mapOf(
                        "subtitle_preferred_language" to str("forced"), "subtitle_secondary_language" to str("POB"),
                        "preferred_audio_language" to str("por"), "secondary_preferred_audio_language" to str("forced")
                    )
                ),
                BackupEntry.Prefs(
                    "player_settings", 2,
                    mapOf("subtitle_preferred_language" to str("fr"), "subtitle_secondary_language" to str("forc"))
                )
            )
        )
        val staged = stage(ByteArrayOutputStream().also { BackupCodec.write(it, header(), old) }.toByteArray())
        assertTrue("$staged", staged is RestoreStageResult.Staged)
        applier().applyIfStaged()

        // The restart: the stores open on the restored files. Backup "Kids" (2) is the TV's "kids" (3).
        val stores = listOf(1, 3).associateWith { id ->
            TestPreferencesDataStore(PrefsFiles.read(File(filesDir, profileDataStorePath("player_settings", id)))!!)
        }
        val active = MutableStateFlow(1)
        val settings = playerSettingsOver(stores.getValue(1), activeProfileId = active) { stores.getValue(it) }
        val first = settings.playerSettings.first()
        assertEquals("pt-br", first.subtitleStyle.preferredLanguage)
        assertNull(first.subtitleStyle.secondaryPreferredLanguage)
        assertTrue(first.subtitleStyle.useForcedSubtitles)
        assertEquals("pt", first.preferredAudioLanguage)
        assertNull(first.secondaryPreferredAudioLanguage)

        active.value = 3
        val kids = settings.playerSettings.first().subtitleStyle
        assertEquals("fr", kids.preferredLanguage)
        assertNull(kids.secondaryPreferredLanguage)
        assertTrue(kids.useForcedSubtitles)
        // The files themselves are cleaned too, each when its profile becomes the active one.
        val forced = booleanPreferencesKey("subtitle_use_forced_subtitles")
        withTimeout(10_000) { while (stores.values.any { it.value[forced] != true }) delay(5) }
        assertEquals("pt-br", stores.getValue(1).value[stringPreferencesKey("subtitle_preferred_language")])
        assertNull(stores.getValue(3).value[stringPreferencesKey("subtitle_secondary_language")])
    }

    @Test
    fun `secrets opened from a read share its memory budget`() {
        val h = header(sealed = true)
        val box = BackupCodec.sealSecrets(h, secrets, pin, iterations = 1_000)
        BackupCodec.openSecrets(h, box, pin, retained = 0)
        val e = runCatching { BackupCodec.openSecrets(h, box, pin, retained = BackupLimits.MEMORY_BUDGET_BYTES - 10) }.exceptionOrNull()
        assertTrue("$e", e is BackupCheckException && e.detail.contains("memory budget"))
    }

    // --- Spec 163 B1b: Usenet logins ----------------------------------------------------------------

    private val usenet = UsenetAccounts(
        servers = listOf(NewsServer("news.example.net", 563, username = "kamal.nntp", password = "nn7pPass")),
        indexers = listOf(NewznabIndexer("Geek", "https://indexer.example.org", apiKey = "nzbKey123456")),
    )
    private val usenetSecrets = listOf("kamal.nntp", "nn7pPass", "nzbKey123456", "news.example.net")
    private val usenetPath = "datastore/usenet_accounts.preferences_pb"
    private val accountsKey = byteArrayPreferencesKey(UsenetAccountStore.ENTRY_KEY)

    /** Stores [accounts] as UsenetAccountStore does: one blob sealed with this TV's key. */
    private fun storeUsenet(accounts: UsenetAccounts, path: String = usenetPath) {
        val blob = runBlocking { vault.write { it.seal(UsenetAccountStore.encode(accounts)) } }
        dataStore(path, preferencesOf(accountsKey to blob))
    }

    private fun storedUsenet(path: String = usenetPath): UsenetAccounts? {
        val blob = runBlocking { PrefsFiles.read(File(filesDir, path)) }?.get(accountsKey) ?: return null
        return UsenetAccountStore.decode(cipher.decrypt(blob))
    }

    private fun rawBytes(path: String) = File(filesDir, path).readBytes().toString(Charsets.ISO_8859_1)

    private fun usenetEntry(accounts: UsenetAccounts, profile: Int = 1) = BackupEntry.Prefs(
        "usenet_accounts", profile,
        mapOf(UsenetAccountStore.ENTRY_KEY to str(UsenetAccountStore.encode(accounts).toString(Charsets.UTF_8))),
    )

    private fun exportToFile(pin: String?): File {
        val file = File(root, "usenet-${pin != null}.nkb")
        assertTrue(runBlocking { exporter.export(file, pin) } is BackupExportResult.Written)
        return file
    }

    @Test
    fun `Usenet logins leave sealed by the PIN and come back sealed with this TV's key`() {
        seedTv()
        storeUsenet(usenet)
        val file = exportToFile(pin)
        val read = file.inputStream().use { BackupCodec.read(it, vc) } as BackupReadResult.Ok
        // Only inside the PIN box: never in the plain part.
        assertTrue(read.body.entries.none { it.store == "usenet_accounts" })
        val opened = BackupCodec.openSecrets(read, pin)
        assertEquals(usenetEntry(usenet), opened.single { it.store == "usenet_accounts" && (it as BackupEntry.Prefs).profile == 1 })
        // The kids profile has no logins: an empty entry, so a restore sets it as this TV had it.
        assertEquals(BackupEntry.Prefs("usenet_accounts", 3, emptyMap()), opened.single { it.store == "usenet_accounts" && (it as BackupEntry.Prefs).profile == 3 })

        // A TV that lost its logins restores them.
        File(filesDir, usenetPath).delete()
        nowMs += 60_000
        val sealsBefore = cipher.encryptCalls
        val staged = runBlocking { stager.stage(source(file.readBytes()), RestoreRequest(setOf(1, 3), device = false, secrets = true, pin = pin)) }
        assertTrue("$staged", staged is RestoreStageResult.Staged)
        assertEquals(sealsBefore + 1, cipher.encryptCalls)
        val stagedFile = dirs.stagedProfileStore(1, BackupCatalog.store("usenet_accounts")!!)
        val stagedText = stagedFile.readBytes().toString(Charsets.ISO_8859_1)
        for (secret in usenetSecrets) assertFalse(secret, stagedText.contains(secret))

        val opensBefore = cipher.calls
        applier().applyIfStaged()
        // The applier copies ciphertext only: no Keystore before onCreate (Z3).
        assertEquals(opensBefore, cipher.calls)
        assertEquals(usenet, storedUsenet())
        for (secret in usenetSecrets) assertFalse(secret, rawBytes(usenetPath).contains(secret))
        assertEquals(emptyMap<String, Any>(), values("datastore/usenet_accounts_p3.preferences_pb"))
    }

    @Test
    fun `the pre-restore copy holds the TV's Usenet logins unsealed and undoes the restore`() {
        seedTv()
        val tvOwn = usenet.copy(indexers = emptyList())
        storeUsenet(tvOwn)
        val staged = stage(backup(sealed = true, secrets = secrets + usenetEntry(usenet)), all.copy(secrets = true, pin = pin)) as RestoreStageResult.Staged
        val copy = staged.copy.inputStream().use { BackupCodec.read(it, vc, trustedCopy = true) } as BackupReadResult.Ok
        assertTrue(copy.body.copySecrets.contains(usenetEntry(tvOwn)))
        applier().applyIfStaged()
        assertEquals(usenet, storedUsenet())

        nowMs += 60_000
        val undo = runBlocking { stager.stage(RestoreSource.Copy(staged.copy), RestoreRequest(setOf(1, 3), device = false, secrets = true)) }
        assertTrue("$undo", undo is RestoreStageResult.Staged)
        applier().applyIfStaged()
        assertEquals(tvOwn, storedUsenet())
    }

    @Test
    fun `logins that can't be opened now are left out and the export still runs`() {
        seedTv()
        storeUsenet(usenet)
        cipher.deleteKey()
        val read = exportToFile(pin).inputStream().use { BackupCodec.read(it, vc) } as BackupReadResult.Ok
        val opened = BackupCodec.openSecrets(read, pin)
        assertTrue(opened.none { it.store == "usenet_accounts" && (it as BackupEntry.Prefs).profile == 1 })
        assertTrue(opened.any { it.store == "usenet_accounts" && (it as BackupEntry.Prefs).profile == 3 })
    }

    @Test
    fun `Z5 a backup without passwords never opens the Usenet store or the Keystore`() {
        seedTv()
        storeUsenet(usenet)
        val before = cipher.calls
        val read = exportToFile(pin = null).inputStream().use { BackupCodec.read(it, vc) } as BackupReadResult.Ok
        assertEquals(before, cipher.calls)
        assertTrue(read.body.entries.none { it.store == "usenet_accounts" })
        // With the PIN but no logins anywhere: still no Keystore call.
        File(filesDir, usenetPath).delete()
        val fresh = FakeVaultCipher()
        val exporter = BackupExporter(filesDir, { prefs.read(it) }, { tvProfiles }, clock, Dispatchers.Unconfined, deviceSealed = UsenetBackupSeal { testVault(filesDir, fresh, Dispatchers.Unconfined) })
        assertTrue(runBlocking { exporter.export(File(root, "fresh.nkb"), pin) } is BackupExportResult.Written)
        assertEquals(0, fresh.calls)
    }

    @Test
    fun `restored logins this build would not write refuse the restore and make no key`() {
        seedTv()
        val bad = listOf(
            listOf(BackupEntry.Prefs("usenet_accounts", 1, mapOf(UsenetAccountStore.ENTRY_KEY to str("not json")))),
            listOf(BackupEntry.Prefs("usenet_accounts", 1, mapOf("other" to str("{}")))),
            listOf(BackupEntry.Prefs("usenet_accounts", 1, mapOf(UsenetAccountStore.ENTRY_KEY to BackupValue.IntValue(1)))),
            // A good entry staged before a bad one still makes no key: all are checked before any is sealed.
            listOf(usenetEntry(usenet, 1), BackupEntry.Prefs("usenet_accounts", 2, mapOf(UsenetAccountStore.ENTRY_KEY to str("{")))),
        )
        for (entries in bad) {
            val result = stage(backup(sealed = true, secrets = secrets + entries), all.copy(secrets = true, pin = pin))
            assertTrue("$result", result is RestoreStageResult.Refused && (result.read as BackupReadResult.Invalid).reason == BackupReadResult.Reason.DAMAGED)
            assertFalse(dirs.marker.exists() || dirs.staged.exists())
        }
        assertEquals(0, cipher.keysMade)
        assertFalse(File(filesDir, BuiltInSourceVault.KEY_MARKER_NAME).exists())
    }

    @Test
    fun `an old backup holding stream addresses restores, and a backup made before Live TV opens holds none`() {
        // Spec 220 D11: 1.4.0 and older saved a channel without a tvg-id under its stream address.
        val url = "http://tv.example.net/live/user/pass/101.ts"
        val old = "s#url:$url"
        val bytes = ByteArrayOutputStream().also {
            val oldEntries = listOf(
                BackupEntry.Prefs("live_tv", 1, mapOf("favorites" to str("""["$old"]"""), "recents" to str("""[{"key":"$old","atMs":5}]"""))),
                BackupEntry.TextFile("livetv/hidden.json", """{"version":1,"keys":["$old"]}"""),
                BackupEntry.TextFile("livetv/epg-overrides.json", """{"$old":{}}"""),
                BackupEntry.TextFile("livetv/learned-provider-ids.json", """{"$old":["sam-in4000600q"]}"""),
            )
            BackupCodec.write(it, header(), BackupBody(oldEntries, null))
        }.toByteArray()
        assertTrue(stage(bytes, RestoreRequest(profiles = setOf(1), device = true, secrets = false)) is RestoreStageResult.Staged)
        applier().applyIfStaged()

        // The channel the playlist lists now is still the favorite.
        val key = ChannelIdentity.m3uKey("s", null, url)
        val restored = values("datastore/live_tv.preferences_pb")!!
        assertEquals(listOf(key), LiveTvUserStore.decodeFavorites(restored["favorites"] as String))

        val file = File(root, "again.nuviobackup")
        assertTrue(runBlocking { exporter.export(file, pin = null) } is BackupExportResult.Written)
        val again = (file.inputStream().use { BackupCodec.read(it, vc) } as BackupReadResult.Ok).body.entries
        assertTrue(again.none { "tv.example.net" in it.toString() })
        assertEquals(5, Regex(Regex.escape(key)).findAll(again.toString()).count())

        // That backup restores to the same channels.
        assertTrue(stage(file.readBytes(), RestoreRequest(profiles = setOf(1), device = true, secrets = false)) is RestoreStageResult.Staged)
        applier().applyIfStaged()
        val twice = values("datastore/live_tv.preferences_pb")!!
        assertEquals(listOf(key), LiveTvUserStore.decodeFavorites(twice["favorites"] as String))
        assertEquals(listOf(key), LiveTvUserStore.decodeRecents(twice["recents"] as String).map { it.key })
        assertTrue(key in File(filesDir, "livetv/hidden.json").readText())
    }

    @Test
    fun `the viewer's Favorites order survives a backup and restore, and an older backup brings none`() {
        // Spec 225 D2, REL-DATA-1.
        fun favorites() = values("datastore/live_tv.preferences_pb")!!
        dataStore(
            "datastore/live_tv.preferences_pb",
            preferencesOf(stringPreferencesKey("favorites") to """["s#id:c","s#id:a"]""", booleanPreferencesKey("favorites_ordered") to true),
        )
        val file = File(root, "order.nuviobackup")
        assertTrue(runBlocking { exporter.export(file, pin = null) } is BackupExportResult.Written)
        dataStore("datastore/live_tv.preferences_pb", preferencesOf(stringPreferencesKey("favorites") to """["s#id:z"]"""))
        val request = RestoreRequest(profiles = setOf(1), device = false, secrets = false)
        assertTrue(stage(file.readBytes(), request) is RestoreStageResult.Staged)
        applier().applyIfStaged()
        assertEquals("""["s#id:c","s#id:a"]""", favorites()["favorites"])
        assertEquals(true, favorites()["favorites_ordered"])

        val older = BackupBody(listOf(BackupEntry.Prefs("live_tv", 1, mapOf("favorites" to str("""["s#id:a","s#id:b"]""")))), null)
        val bytes = ByteArrayOutputStream().also { BackupCodec.write(it, header(), older) }.toByteArray()
        assertTrue(stage(bytes, request) is RestoreStageResult.Staged)
        applier().applyIfStaged()
        assertEquals("""["s#id:a","s#id:b"]""", favorites()["favorites"])
        assertFalse("favorites_ordered" in favorites())
    }

    @Test
    fun `a channel's picture shape survives a backup and restore, and an older backup leaves the TV's`() {
        // Spec 225 D5, REL-DATA-1.
        val aspect = File(filesDir, "livetv/aspect.json").apply { parentFile!!.mkdirs() }
        val stored = """{"version":1,"modes":{"s#id:a":"FULL_SCREEN"}}"""
        aspect.writeText(stored)
        val file = File(root, "aspect.nuviobackup")
        assertTrue(runBlocking { exporter.export(file, pin = null) } is BackupExportResult.Written)
        aspect.writeText("""{"version":1,"modes":{"s#id:z":"STRETCH"}}""")
        val request = RestoreRequest(profiles = emptySet(), device = true, secrets = false)
        assertTrue(stage(file.readBytes(), request) is RestoreStageResult.Staged)
        applier().applyIfStaged()
        assertEquals(stored, aspect.readText())

        val older = BackupBody(listOf(BackupEntry.TextFile("livetv/hidden.json", "{}")), null)
        val bytes = ByteArrayOutputStream().also { BackupCodec.write(it, header(), older) }.toByteArray()
        assertTrue(stage(bytes, request) is RestoreStageResult.Staged)
        applier().applyIfStaged()
        assertEquals(stored, aspect.readText())
    }

    @Test
    fun `Live TV reminders survive a backup and restore without an address, and an older backup brings none`() {
        // Spec 225 D4, REL-DATA-1.
        fun stored() = values("datastore/live_tv.preferences_pb")!!
        val url = "http://tv.example.net/live/user/pass/101.ts"
        val raw = """[{"key":"s#url:$url","sourceId":"s","startMs":10,"stopMs":20,"title":"Toon Hour $url","name":"$url","categories":["kids","$url"]},""" +
            """{"key":"s#id:a","sourceId":"s","startMs":30,"stopMs":40,"title":"Story Time","number":"6"}]"""
        dataStore("datastore/live_tv.preferences_pb", preferencesOf(stringPreferencesKey("reminders") to raw))
        val file = File(root, "reminders.nuviobackup")
        assertTrue(runBlocking { exporter.export(file, pin = null) } is BackupExportResult.Written)
        dataStore("datastore/live_tv.preferences_pb", preferencesOf(stringPreferencesKey("reminders") to "[]"))
        val request = RestoreRequest(profiles = setOf(1), device = false, secrets = false)
        assertTrue(stage(file.readBytes(), request) is RestoreStageResult.Staged)
        applier().applyIfStaged()
        assertFalse("tv.example.net" in stored().toString())
        assertEquals(
            listOf(
                LiveReminder(ChannelIdentity.m3uKey("s", null, url), "s", 10, 20, categories = setOf("kids")),
                LiveReminder("s#id:a", "s", 30, 40, title = "Story Time", number = "6"),
            ),
            LiveReminders.decodeOrNull(stored()["reminders"] as String)
        )

        val older = BackupBody(listOf(BackupEntry.Prefs("live_tv", 1, mapOf("favorites" to str("""["s#id:a"]""")))), null)
        val bytes = ByteArrayOutputStream().also { BackupCodec.write(it, header(), older) }.toByteArray()
        assertTrue(stage(bytes, request) is RestoreStageResult.Staged)
        applier().applyIfStaged()
        assertFalse("reminders" in stored())
    }

    @Test
    fun `undoing a restore leaves the limits it brought, and a limit made since a backup outlives it`() {
        // Spec 220 D12: the parent lifts a limit in the editor, never a backup file.
        seedTv()
        val cap = "datastore/profile_rating_cap_p3.preferences_pb"
        val choice = "datastore/profile_live_channels_p3.preferences_pb"
        val limited = """{"limited":true,"categories":["kids"],"channels":["s#id:toon"],"names":{"s#id:toon":"Toon Town"}}"""
        val body = BackupBody(
            listOf(
                BackupEntry.Prefs("profile_rating_cap", 2, mapOf("cap" to str("teens"))),
                BackupEntry.Prefs("profile_live_channels", 2, mapOf("choice" to str(limited))),
                BackupEntry.Prefs("live_tv", 2, mapOf("live_channels_limited" to BackupValue.Bool(true))),
            ),
        )
        val bytes = ByteArrayOutputStream().also { BackupCodec.write(it, header(), body) }.toByteArray()
        val copy = (stage(bytes) as RestoreStageResult.Staged).copy
        applier().applyIfStaged()
        assertEquals(mapOf("cap" to "teens"), values(cap))
        assertEquals(mapOf("choice" to limited), values(choice))

        // The copy holds both stores as empty: this TV had no limit then.
        val undo = runBlocking { stager.stage(RestoreSource.Copy(copy), RestoreRequest(profiles = setOf(1, 3), device = true, secrets = false)) }
        assertTrue("$undo", undo is RestoreStageResult.Staged)
        applier().applyIfStaged()
        assertTrue(notice() is RestoreNotice.Done)
        assertEquals(mapOf("cap" to "teens"), values(cap))
        assertEquals(mapOf("choice" to limited), values(choice))
        assertEquals(mapOf("live_channels_limited" to true), values("datastore/live_tv_p3.preferences_pb"))
    }

    @Test
    fun `artwork picks come back signed in, stay when an older backup has none, and clear when a new one is empty`() =
        restoresArtworkPicks(signedIn = true)

    @Test
    fun `artwork picks come back signed out, stay when an older backup has none, and clear when a new one is empty`() =
        restoresArtworkPicks(signedIn = false)

    private fun restoresArtworkPicks(signedIn: Boolean) {
        // Spec 211 P6. Backup "Kids" (2) restores into the TV's "kids" (3).
        val path = "datastore/artwork_picks_p3.preferences_pb"
        val picked = """[{"keys":["tt3521164"],"poster":{"kind":"tmdb","path":"/9F7daAmibx8ZHTE17CdM5FAwiHE.png","language":"en","order":1},"posterMade":{"image":{"kind":"colour","colour":2},"zoom":100,"x":0,"y":0,"title":{"kind":"text"},"size":50,"titleX":500,"titleY":500,"shade":"off","inUse":true,"order":2}}]"""
        fun restore(vararg entries: BackupEntry) {
            stage(ByteArrayOutputStream().also { BackupCodec.write(it, header(), BackupBody(entries.toList())) }.toByteArray())
            applier().applyIfStaged()
            assertTrue(notice() is RestoreNotice.Done)
        }
        val look = BackupEntry.Prefs("profile_look", 2, mapOf("look" to str("x")))
        seedTv()
        if (signedIn) signIn()
        restore(BackupEntry.Prefs("artwork_picks", 2, mapOf("titles" to str(picked))))
        val restored = ArtworkPickStore.decode(preferencesOf(stringPreferencesKey("titles") to values(path)!!.getValue("titles") as String))
        assertEquals(ArtworkPick.tmdb("/9F7daAmibx8ZHTE17CdM5FAwiHE.png", "en"), restored.single().picks[ArtworkType.POSTER]?.pick)
        // Spec 212: a made poster travels with them.
        assertEquals(PosterImage.colour(2), restored.madeInUse(ArtworkType.POSTER)?.poster?.image)

        restore(look)
        assertEquals(mapOf("titles" to picked), values(path))
        restore(look, BackupEntry.Prefs("artwork_picks", 2, emptyMap()))
        assertTrue(values(path).isNullOrEmpty())
    }

    @Test
    fun `a TV that never had Usenet makes its key at staging, and a failed first seal takes the marker back`() {
        seedTv()
        val marker = File(filesDir, BuiltInSourceVault.KEY_MARKER_NAME)
        val withUsenet = backup(sealed = true, secrets = secrets + usenetEntry(usenet))

        cipher.failEncrypt = true
        val failed = stage(withUsenet, all.copy(secrets = true, pin = pin))
        assertTrue("$failed", failed is RestoreStageResult.Failed)
        assertFalse(marker.exists() || dirs.marker.exists() || dirs.staged.exists())

        cipher.failEncrypt = false
        cipher.deleteKey()
        val keysBefore = cipher.keysMade
        assertTrue(stage(withUsenet, all.copy(secrets = true, pin = pin)) is RestoreStageResult.Staged)
        assertEquals(keysBefore + 1, cipher.keysMade)
        assertTrue(marker.exists())
        applier().applyIfStaged()
        assertEquals(usenet, storedUsenet())
    }

    @Test
    fun `a lost key with its marker present fails the restore, stages nothing and makes no key`() {
        seedTv()
        storeUsenet(usenet)
        cipher.deleteKey()
        val result = stage(backup(sealed = true, secrets = secrets + usenetEntry(usenet)), all.copy(secrets = true, pin = pin))
        assertTrue("$result", result is RestoreStageResult.Failed)
        assertFalse(dirs.marker.exists() || dirs.staged.exists())
        assertEquals(1, cipher.keysMade)
    }

    private companion object {
        const val ACCOUNT = "com.nuvio.tv.ke_preferences"
    }
}
