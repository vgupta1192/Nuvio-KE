package com.nuvio.tv.core.backup

import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.preferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import com.nuvio.tv.BuildConfig
import com.nuvio.tv.core.builtinsources.FakeVaultCipher
import com.nuvio.tv.core.builtinsources.UsenetBackupSeal
import com.nuvio.tv.core.builtinsources.testVault
import com.nuvio.tv.core.server.PhotoBounds
import com.nuvio.tv.data.local.MyPhotoGroup
import com.nuvio.tv.data.local.MyPhotoKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import kotlin.io.encoding.Base64
import kotlin.time.Clock
import kotlin.time.Instant

/** Spec 212 S4 (H8, D9, D10; REL-DATA-1): poster photos out of one TV and into another. */
class PosterPhotoBackupTest {

    private val root: File = Files.createTempDirectory("poster-photos").toFile()
    private val target = File(root, "out.tmp")
    private val pin = "246810"
    private val clock = object : Clock {
        override fun now(): Instant = Instant.fromEpochMilliseconds(1_763_000_100_000)
    }

    private object NoPrefs : SharedPrefsFiles {
        override fun read(name: String): Map<String, *> = emptyMap<String, Any>()
        override fun replace(name: String, values: Map<String, Any>) = Unit
    }

    /** One TV's `files/`, with its two profiles. */
    private inner class Tv(name: String) {
        val filesDir = File(root, name).apply { mkdirs() }
        val gallery = File(filesDir, "my_photos")
        val profiles = listOf(BackupProfile(1, "Living room", false), BackupProfile(2, "Kids", false))
        private val seal = UsenetBackupSeal { testVault(filesDir, FakeVaultCipher(), Dispatchers.Unconfined) }
        private val exporter = BackupExporter(filesDir, NoPrefs::read, { profiles }, clock, Dispatchers.Unconfined, deviceSealed = seal)
        private val copies = PreRestoreCopies(File(RestoreDirs(filesDir).root, "copies"), exporter, VERSION, clock, Dispatchers.Unconfined)
        private val stager = RestoreStager(
            filesDir, NoPrefs, "account", copies, VERSION, clock, Dispatchers.Unconfined, enabled = true, deviceSealed = seal,
            photoBounds = ::bounds
        ) { Long.MAX_VALUE }

        init {
            val json = profiles.joinToString(",", "[", "]") { """{"id":${it.id},"name":"${it.name}","avatarColorHex":"#1E88E5"}""" }
            write("profile_settings", preferencesOf(stringPreferencesKey("profiles_json") to json))
        }

        fun write(store: String, prefs: Preferences) =
            runBlocking { PrefsFiles.write(File(filesDir, "datastore/$store.preferences_pb"), prefs) }

        fun signIn() = write("auth_session_notice_store", preferencesOf(booleanPreferencesKey("had_nuvio_auth") to true))

        fun photo(name: String, bytes: ByteArray = jpeg()) = File(gallery.apply { mkdirs() }, name).writeBytes(bytes)

        fun names(): Set<String> = gallery.list().orEmpty().toSet()

        fun backUp(pin: String? = null): BackupExportResult = runBlocking { exporter.export(target, pin) }

        fun restore(backup: ByteArray = target.readBytes()): RestoreNotice? = runBlocking {
            val request = RestoreRequest(profiles = setOf(1, 2), device = false, secrets = false)
            val staged = stager.stage(RestoreSource.Stream { ByteArrayInputStream(backup) }, request)
            assertTrue("$staged", staged is RestoreStageResult.Staged)
            RestoreApplier(filesDir, NoPrefs, "account", VERSION, clock).applyIfStaged()
            takeRestoreNotice(filesDir)
        }
    }

    /** The test's own photos write their size after the JPEG mark; [size] pads the file. */
    private fun jpeg(kind: MyPhotoKind = MyPhotoKind.Poster, size: Int = 16): ByteArray =
        byteArrayOf(-1, -40, -1, (kind.width / 10).toByte(), (kind.height / 10).toByte()).copyOf(size)

    private fun bounds(bytes: ByteArray) =
        PhotoBounds("image/jpeg", (bytes[3].toInt() and 0xFF) * 10, (bytes[4].toInt() and 0xFF) * 10)

    private fun name(n: Int, kind: MyPhotoKind = MyPhotoKind.Poster) =
        "${kind.prefix}-${1_763_000_000_000 + n}-0123abcd-4567-89ab-cdef-0123456789ab.jpg"

    private fun recipeOn(photo: String) = preferencesOf(
        stringPreferencesKey("titles") to """[{"keys":["tt3521164"],"posterMade":{"image":{"kind":"photo","photo":"${photo.removeSuffix(".jpg")}"},"zoom":100,"x":0,"y":0,"title":{"kind":"none"},"size":50,"titleX":500,"titleY":500,"shade":"off","inUse":true,"order":2}}]"""
    )

    private fun photosIn(backup: File): List<String> =
        (backup.inputStream().use { BackupCodec.read(it, VERSION) } as BackupReadResult.Ok).body.entries
            .filterIsInstance<BackupEntry.Photo>().map { it.name }

    /** Stores that take [mib] MiB of the memory budget, each small enough for one section. */
    private fun Tv.fill(mib: Double) {
        val stores = listOf("theme_settings", "layout_settings", "player_settings", "trailer_settings", "tmdb_settings", "trakt_settings", "collections")
        var chars = (mib * 1024 * 1024 / 2).toInt()
        for (store in stores) {
            val part = minOf(chars, 3 * 1024 * 1024)
            if (part > 0) write(store, preferencesOf(stringPreferencesKey("k") to "x".repeat(part)))
            chars -= part
        }
        check(chars <= 0)
    }

    @After
    fun cleanUp() {
        root.deleteRecursively()
    }

    @Test
    fun `photos and the posters on them come back on another TV, signed in or out, without a PIN`() {
        val from = Tv("a")
        val photos = setOf(name(1), name(2, MyPhotoKind.Landscape))
        from.photo(name(1))
        from.photo(name(2, MyPhotoKind.Landscape), jpeg(MyPhotoKind.Landscape))
        from.write("artwork_picks_p2", recipeOn(name(1)))
        assertEquals(0, (from.backUp() as BackupExportResult.Written).photosLeftOut)
        for (signedIn in listOf(false, true)) {
            val to = Tv("b$signedIn")
            if (signedIn) to.signIn()
            assertEquals(RestoreNotice.Done(emptyList(), 0, 0), to.restore())
            assertEquals(photos, to.names())
            assertTrue(File(to.gallery, name(1)).readBytes().contentEquals(jpeg()))
            assertEquals(recipeOn(name(1)), runBlocking { PrefsFiles.read(File(to.filesDir, "datastore/artwork_picks_p2.preferences_pb")) })
        }
    }

    @Test
    fun `an older backup without poster photos leaves this TV's as they are`() {
        val from = Tv("a")
        from.photo(name(1, MyPhotoKind.Avatar))
        from.backUp()
        val to = Tv("b")
        to.photo(name(5))
        assertEquals(RestoreNotice.Done(emptyList(), 0, 0), to.restore())
        assertEquals(setOf(name(5), name(1, MyPhotoKind.Avatar)), to.names())
    }

    @Test
    fun `each group has its own 12, and each is counted apart`() {
        val from = Tv("a")
        for (n in 1..12) from.photo(name(n, MyPhotoKind.Avatar))
        for (n in 1..12) from.photo(name(n))
        assertEquals(0, (from.backUp() as BackupExportResult.Written).photosLeftOut)
        val to = Tv("b")
        for (n in 21..31) to.photo(name(n, MyPhotoKind.Avatar))
        for (n in 21..29) to.photo(name(n))
        // Already there: not a new one.
        to.photo(name(1))
        assertEquals(RestoreNotice.Done(emptyList(), photosSkipped = 11, posterPhotosSkipped = 9), to.restore())
        for (group in MyPhotoGroup.entries) assertEquals(12, to.names().count { BackupCatalog.photoKind(it)?.group == group })
    }

    @Test
    fun `the last free place goes to the photo a restored poster uses`() {
        val from = Tv("a")
        for (n in 1..3) from.photo(name(n, MyPhotoKind.Landscape), jpeg(MyPhotoKind.Landscape))
        from.photo(name(9))
        from.write("artwork_picks_p2", recipeOn(name(9)))
        from.backUp()
        val to = Tv("b")
        for (n in 21..31) to.photo(name(n))
        assertEquals(RestoreNotice.Done(emptyList(), 0, posterPhotosSkipped = 3), to.restore())
        assertTrue(name(9) in to.names())
    }

    @Test
    fun `a full backup is still made, the photos a poster uses go in first, then the newest, and it says how many stayed out`() {
        val tv = Tv("a")
        // A photo takes 8/3 of its size: 0.78 MiB. Two and a bit fit.
        tv.fill(40 - 1.7)
        for (n in 1..5) tv.photo(name(n), jpeg(size = MyPhotoGroup.Poster.maxBytes))
        tv.write("artwork_picks_p2", recipeOn(name(2)))
        assertEquals(3, (tv.backUp() as BackupExportResult.Written).photosLeftOut)
        assertEquals(listOf(name(2), name(5)), photosIn(target))
        assertEquals(RestoreNotice.Done(emptyList(), 0, 0), Tv("b").restore())
    }

    @Test
    fun `the sealed passwords count before the photos, and the file opens with its PIN`() {
        val tv = Tv("a")
        tv.fill(40 - 2.4)
        for (n in 1..3) tv.photo(name(n), jpeg(size = MyPhotoGroup.Poster.maxBytes))
        val open = (tv.backUp() as BackupExportResult.Written).photosLeftOut
        tv.write("tracking_accounts", preferencesOf(stringPreferencesKey("trakt") to "x".repeat(200_000)))
        val sealed = (tv.backUp(pin) as BackupExportResult.Written).photosLeftOut
        assertTrue("$open, $sealed", sealed > open)
        val read = target.inputStream().use { BackupCodec.read(it, VERSION) } as BackupReadResult.Ok
        assertTrue(BackupCodec.openSecrets(read, pin).isNotEmpty())
    }

    @Test
    fun `the file's size cap leaves photos out too`() {
        val photo = BackupEntry.Photo(name(1), Base64.encode(jpeg(size = MyPhotoGroup.Poster.maxBytes)))
        // Three bytes a character on disk and two in memory: 33,400,000 of the 33,554,432 bytes, 22,300,000 of the budget.
        val wide = listOf("theme_settings", "layout_settings", "player_settings", "trailer_settings", "tmdb_settings", "trakt_settings", "collections", "search_history")
            .map { BackupEntry.Prefs(it, 1, mapOf("k" to BackupValue.Str("\u4e2d".repeat(33_400_000 / 3 / 8)))) }
        val out = ByteArrayOutputStream()
        assertEquals(1, BackupCodec.write(out, BackupFixtures.header(), BackupBody(wide), listOf(photo)))
        assertTrue(BackupFixtures.read(out.toByteArray()) is BackupReadResult.Ok)
    }

    @Test
    fun `a poster photo too large or damaged on disk stays out and is counted, and the backup is made`() {
        val tv = Tv("a")
        tv.photo(name(1), jpeg(size = MyPhotoGroup.Poster.maxBytes + 1))
        tv.photo(name(2))
        tv.photo(name(3), ByteArray(0))
        tv.photo(name(4), byteArrayOf(1, 2, 3, 4))
        assertEquals(3, (tv.backUp() as BackupExportResult.Written).photosLeftOut)
        assertEquals(listOf(name(2)), photosIn(target))
    }

    @Test
    fun `the copy made before a restore holds no photos and leaves none out`() {
        val tv = Tv("a")
        tv.photo(name(1))
        val copy = runBlocking {
            BackupExporter(tv.filesDir, NoPrefs::read, { tv.profiles }, clock, Dispatchers.Unconfined).exportCopy(target)
        }
        assertEquals(0, (copy as BackupExportResult.Written).photosLeftOut)
    }

    @Test
    fun `a poster photo of another size or over 300 KB is skipped alone, more than 12 refuse the file`() {
        fun entry(n: Int, bytes: ByteArray, kind: MyPhotoKind = MyPhotoKind.Poster) =
            BackupEntry.Photo(name(n, kind), Base64.encode(bytes))
        fun file(photos: List<BackupEntry>) = ByteArrayOutputStream().also { BackupCodec.write(it, header(), BackupBody(photos)) }.toByteArray()
        val tv = Tv("a")
        val backup = file(
            listOf(
                entry(1, jpeg()),
                entry(2, jpeg(MyPhotoKind.Landscape)),
                entry(3, jpeg(size = MyPhotoGroup.Poster.maxBytes + 1)),
                entry(4, jpeg(MyPhotoKind.Landscape), MyPhotoKind.Landscape),
            )
        )
        assertEquals(RestoreNotice.Done(emptyList(), 0, 0), tv.restore(backup))
        assertEquals(setOf(name(1), name(4, MyPhotoKind.Landscape)), tv.names())
        val refused = runCatching { file((1..13).map { entry(it, jpeg()) }) }.exceptionOrNull()
        assertEquals("photo count", (refused as BackupCheckException).detail)
        assertFalse(File(tv.gallery, name(2)).exists())
    }

    private fun header() = BackupHeader(
        BACKUP_FORMAT_ID, BACKUP_FORMAT_VERSION, VERSION, "1.5.0", 1_763_000_000_000, BackupKind.MANUAL,
        listOf(BackupProfile(1, "Living room", false), BackupProfile(2, "Kids", false)), sealed = false
    )

    private companion object {
        val VERSION = BuildConfig.VERSION_CODE
    }
}
