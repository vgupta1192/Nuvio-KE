package com.nuvio.tv.core.builtinsources

import androidx.datastore.preferences.core.byteArrayPreferencesKey
import com.nuvio.tv.core.builtinsources.usenet.FakeEngineHost
import com.nuvio.tv.core.builtinsources.usenet.ListedRelease
import com.nuvio.tv.core.builtinsources.usenet.UsenetReleases
import com.nuvio.tv.core.builtinsources.usenet.UsenetEngineException
import com.nuvio.tv.core.builtinsources.usenet.testEngine
import com.nuvio.tv.core.sync.profileSettingsSyncedFeatures
import android.content.Context
import dagger.Lazy
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.io.IOException
import java.io.File
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Spec 163 B1: the Usenet flag, the sealed account store and the gate; zero-resource gates Z4, Z5, Z6 (unit). */
class BuiltInSourcesTest {

    @get:Rule
    val tmp = TemporaryFolder()

    /** Counts how often the gate builds a part. */
    private class CountingLazy<T>(make: () -> T) : Lazy<T> {
        var gets = 0
        private val value by lazy(make)
        override fun get(): T {
            gets++
            return value
        }
    }

    private inner class Rig(scope: TestScope) {
        val filesDir: File = tmp.newFolder()
        val files = FakeStoreFactory(filesDir)
        val cipher = FakeVaultCipher()
        val vaultImpl = testVault(filesDir, cipher, StandardTestDispatcher(scope.testScheduler))
        val vault = CountingLazy { vaultImpl }
        val flags = BuiltInSourceFlags(files.factory)
        val usenet = CountingLazy { UsenetAccountStore(files.factory, vaultImpl) }
        val engineHost = FakeEngineHost()
        val engine = CountingLazy { testEngine(engineHost, flags::usenetEnabled) }
        val releases = UsenetReleases()
        val gate = BuiltInSources(flags, usenet, vault, engine, releases)

        fun dataStoreFiles(): Set<String> = files.dataStoreDir.list().orEmpty().toSet()
        fun marker() = File(filesDir, BuiltInSourceVault.KEY_MARKER_NAME)
        fun stored(profileId: Int) = files.stores.getValue(profileId to UsenetAccountStore.FEATURE).value
    }

    private val setup = UsenetAccounts(
        servers = listOf(NewsServer("news.example.net", 563, username = "kamal.nntp", password = "nn7pPass")),
        indexers = listOf(NewznabIndexer("Geek", "https://indexer.example.org", apiKey = "nzbKey123456")),
    )
    private val entry = byteArrayPreferencesKey("accounts")

    @Test
    fun `Z4 building the gate and its parts opens nothing`() = runTest {
        val rig = Rig(this)
        assertTrue(rig.files.opened.isEmpty())
        assertEquals(0, rig.usenet.gets + rig.vault.gets + rig.engine.gets)
        assertEquals(0, rig.cipher.calls)
        assertTrue(rig.dataStoreFiles().isEmpty())
        assertFalse(rig.marker().exists())
    }

    @Test
    fun `Z5 Z6 with Usenet off a request reads the flag once and nothing else`() = runTest {
        val rig = Rig(this)

        assertNull(rig.gate.usenetAccounts(1))

        assertEquals(listOf(1 to BuiltInSourceFlags.FEATURE), rig.files.opened)
        assertEquals(0, rig.usenet.gets + rig.vault.gets)
        assertEquals(0, rig.cipher.calls)
        assertEquals(setOf("builtin_sources.preferences_pb"), rig.dataStoreFiles())
        assertFalse(rig.marker().exists())
    }

    @Test
    fun `Usenet off is never read, even with stored logins`() = runTest {
        val rig = Rig(this)
        rig.usenet.get().save(1, setup)
        val decrypts = rig.cipher.decryptCalls

        assertFalse(rig.gate.usenetEnabled(1))
        assertNull(rig.gate.usenetAccounts(1))
        assertEquals(decrypts, rig.cipher.decryptCalls)
    }

    @Test
    fun `the flag is per profile, off leaves no Usenet entry, and the profile stays asked`() = runTest {
        val rig = Rig(this)
        assertFalse(rig.flags.usenetAsked(2))
        rig.flags.setUsenetEnabled(2, true)
        assertFalse(rig.flags.usenetEnabled(1))
        assertFalse(rig.flags.usenetAsked(1))
        assertTrue(rig.flags.usenetEnabled(2))

        rig.flags.setUsenetEnabled(2, false)
        assertFalse(rig.flags.usenetEnabled(2))
        assertTrue(rig.flags.usenetAsked(2))
        assertEquals(setOf("usenet_asked"), rig.files.stores.getValue(2 to BuiltInSourceFlags.FEATURE).value.asMap().keys.map { it.name }.toSet())
    }

    @Test
    fun `logins round-trip sealed, and the store holds no secret byte`() = runTest {
        val rig = Rig(this)
        assertEquals(AccountSaveResult.SAVED, rig.usenet.get().save(2, setup))
        rig.flags.setUsenetEnabled(2, true)
        rig.flags.setUsenetEnabled(1, true)

        assertEquals(AccountRead.Ready(setup), rig.gate.usenetAccounts(2))
        assertEquals(AccountRead.None, rig.gate.usenetAccounts(1))

        val text = String(rig.stored(2)[entry]!!, Charsets.ISO_8859_1)
        for (secret in listOf("kamal.nntp", "nn7pPass", "nzbKey123456", "news.example.net")) assertFalse(secret, text.contains(secret))
    }

    @Test
    fun `a lost key reads as unreadable, refuses saves and leaves the stored entry alone`() = runTest {
        val rig = Rig(this)
        rig.usenet.get().save(1, setup)
        rig.flags.setUsenetEnabled(1, true)
        val before = rig.stored(1)[entry]!!
        rig.cipher.keyPresent = false

        assertEquals(AccountRead.Unreadable(keyMissing = true), rig.gate.usenetAccounts(1))
        assertEquals(AccountSaveResult.KEY_MISSING, rig.usenet.get().save(1, setup.copy(indexers = emptyList())))
        assertEquals(1, rig.cipher.keysMade)
        assertArrayEquals(before, rig.stored(1)[entry])
    }

    @Test
    fun `a corrupt entry reads as unreadable, not as a lost key`() = runTest {
        val rig = Rig(this)
        rig.usenet.get().save(1, setup)
        rig.files.stores.getValue(1 to UsenetAccountStore.FEATURE).updateData { prefs ->
            prefs.toMutablePreferences().apply { this[entry] = byteArrayOf(1, 2, 3) }
        }
        assertEquals(AccountRead.Unreadable(keyMissing = false), rig.usenet.get().read(1))
    }

    @Test
    fun `an entry that can't be read now is never overwritten by a save`() = runTest {
        val rig = Rig(this)
        rig.usenet.get().save(1, setup)
        val corrupt = byteArrayOf(1, 2, 3)
        rig.files.stores.getValue(1 to UsenetAccountStore.FEATURE).updateData { prefs ->
            prefs.toMutablePreferences().apply { this[entry] = corrupt }
        }

        assertEquals(AccountSaveResult.UNREADABLE, rig.usenet.get().save(1, setup.copy(indexers = emptyList())))
        assertArrayEquals(corrupt, rig.stored(1)[entry])
        // Another profile with no entry still saves.
        assertEquals(AccountSaveResult.SAVED, rig.usenet.get().save(2, setup))
    }

    @Test
    fun `U4 an update applies to what is saved, and opens nothing while Usenet is off`() = runTest {
        val rig = Rig(this)
        assertNull(rig.gate.updateUsenetAccounts(1) { setup })
        assertEquals(0, rig.usenet.gets + rig.vault.gets)

        rig.flags.setUsenetEnabled(1, true)
        assertEquals(AccountSaveResult.SAVED, rig.gate.updateUsenetAccounts(1) { it.copy(servers = setup.servers) })
        assertEquals(AccountSaveResult.SAVED, rig.gate.updateUsenetAccounts(1) { it.copy(indexers = setup.indexers) })
        assertEquals(AccountRead.Ready(setup), rig.gate.usenetAccounts(1))
    }

    @Test
    fun `U4 overlapping updates keep both changes`() = runTest {
        val rig = Rig(this)
        rig.flags.setUsenetEnabled(1, true)
        val first = async { rig.gate.updateUsenetAccounts(1) { it.copy(servers = it.servers + setup.servers) } }
        val second = async { rig.gate.updateUsenetAccounts(1) { it.copy(indexers = it.indexers + setup.indexers) } }
        assertEquals(AccountSaveResult.SAVED, first.await())
        assertEquals(AccountSaveResult.SAVED, second.await())
        assertEquals(AccountRead.Ready(setup), rig.gate.usenetAccounts(1))
    }

    @Test
    fun `U4b Remove saved servers clears this profile's unreadable entry only, and opens nothing while off`() = runTest {
        val rig = Rig(this)
        assertNull(rig.gate.forgetUsenetAccounts(1))
        assertEquals(0, rig.usenet.gets + rig.vault.gets)

        rig.usenet.get().save(1, setup)
        rig.usenet.get().save(2, setup)
        rig.flags.setUsenetEnabled(1, true)
        rig.files.stores.getValue(1 to UsenetAccountStore.FEATURE).updateData { prefs ->
            prefs.toMutablePreferences().apply { this[entry] = byteArrayOf(1, 2, 3) }
        }
        val handle = rig.releases.register(ListedRelease(1, "k", "https://indexer.example.org/getnzb?id=1&apikey=x", "t", 1L))
        assertEquals(true, rig.gate.forgetUsenetAccounts(1))
        assertNull(rig.releases.get(handle))
        assertEquals(AccountRead.None, rig.gate.usenetAccounts(1))
        assertEquals(AccountRead.Ready(setup), rig.usenet.get().read(2))
        assertTrue("the key stays", rig.cipher.keyPresent && rig.marker().exists())
        assertEquals(AccountSaveResult.SAVED, rig.gate.updateUsenetAccounts(1) { setup })
    }

    @Test
    fun `U4 an update never overwrites an entry that can't be read`() = runTest {
        val rig = Rig(this)
        rig.usenet.get().save(1, setup)
        rig.flags.setUsenetEnabled(1, true)
        val corrupt = byteArrayOf(1, 2, 3)
        rig.files.stores.getValue(1 to UsenetAccountStore.FEATURE).updateData { prefs ->
            prefs.toMutablePreferences().apply { this[entry] = corrupt }
        }
        var changed = false
        assertEquals(AccountSaveResult.UNREADABLE, rig.gate.updateUsenetAccounts(1) { changed = true; it })
        assertFalse(changed)
        assertArrayEquals(corrupt, rig.stored(1)[entry])

        rig.usenet.get().save(2, setup)
        rig.flags.setUsenetEnabled(2, true)
        rig.cipher.keyPresent = false
        assertEquals(AccountSaveResult.KEY_MISSING, rig.gate.updateUsenetAccounts(2) { changed = true; it })
        assertFalse(changed)
    }

    @Test
    fun `a flag store that fails to read means off, never an error`() = runTest {
        val broken = BuiltInSourceFlags(mockk { every { get(any(), any()) } throws IOException("disk") })
        assertFalse(broken.usenetEnabled(1))
        assertNull(
            BuiltInSources(broken, CountingLazy { error("opened") }, CountingLazy { error("opened") }, CountingLazy { error("built") })
                .usenetAccounts(1),
        )
    }

    @Test
    fun `Z4 the production vault touches nothing until used`() {
        val context = mockk<Context>(relaxed = true)
        BuiltInSourceVault(context)
        verify(exactly = 0) { context.filesDir }
    }

    @Test
    fun `Sign in again wipes every profile's logins, then drops the key`() = runTest {
        val rig = Rig(this)
        rig.usenet.get().save(1, setup)
        rig.usenet.get().save(3, setup)
        rig.cipher.keyPresent = false

        rig.gate.resetAccounts()

        assertTrue(rig.stored(1).asMap().isEmpty())
        assertTrue(rig.stored(3).asMap().isEmpty())
        assertFalse(rig.marker().exists())
        assertEquals(AccountSaveResult.SAVED, rig.usenet.get().save(1, setup))
        assertEquals(2, rig.cipher.keysMade)
    }

    @Test
    fun `report secrets come from every profile with an account file, Usenet off, and open no other`() = runTest {
        val rig = Rig(this)
        val other = UsenetAccounts(servers = listOf(NewsServer("eu.example.net", 563, username = "second.user", password = "s3condPw")))
        rig.usenet.get().save(1, setup)
        rig.usenet.get().save(4, other)
        rig.files.opened.clear()

        val secrets = rig.gate.reportSecrets()

        assertEquals(listOf("https://indexer.example.org"), secrets.urls)
        assertEquals(
            setOf("news.example.net", "kamal.nntp", "nn7pPass", "nzbKey123456", "eu.example.net", "second.user", "s3condPw"),
            secrets.credentials.toSet(),
        )
        assertEquals(setOf(1 to UsenetAccountStore.FEATURE, 4 to UsenetAccountStore.FEATURE), rig.files.opened.toSet())
        assertFalse(secrets.toString().contains("nn7pPass"))
    }

    @Test
    fun `logins stay on this TV and never print a secret`() {
        for (feature in listOf(BuiltInSourceFlags.FEATURE, UsenetAccountStore.FEATURE)) {
            assertFalse(feature, feature in profileSettingsSyncedFeatures)
        }
        val text = listOf(
            NewsServer("host-1", 563, username = "usr-1", password = "pwd-1"),
            NewznabIndexer("Geek", "https://url-1", apiKey = "key-1"),
            setup,
        ).joinToString()
        for (secret in listOf("host-1", "usr-1", "pwd-1", "url-1", "key-1", "kamal.nntp", "nn7pPass", "nzbKey123456", "news.example.net")) {
            assertFalse(secret, text.contains(secret))
        }
    }

    @Test
    fun `Z11 turning Usenet off stops a running engine, turning it on starts none`() = runTest {
        val rig = Rig(this)
        rig.gate.setUsenetEnabled(1, true)
        assertEquals(0, rig.engine.gets)
        rig.engine.get().start(1)
        assertTrue(rig.engine.get().isRunning())

        rig.gate.setUsenetEnabled(1, false)

        assertFalse(rig.engine.get().isRunning())
        assertTrue(rig.engineHost.spawned.single().stdinClosed)
        val refused = runCatching { rig.engine.get().start(1) }.exceptionOrNull() as UsenetEngineException
        assertEquals(UsenetEngineException.Reason.DISABLED, refused.reason)
        assertEquals(1, rig.engineHost.spawned.size)
    }

    @Test
    fun `another profile's switch-off leaves the engine, Sign in again stops it`() = runTest {
        val rig = Rig(this)
        rig.gate.setUsenetEnabled(1, true)
        rig.gate.setUsenetEnabled(2, true)
        rig.engine.get().start(1)

        rig.gate.setUsenetEnabled(2, false)
        assertTrue(rig.engine.get().isRunning())

        rig.gate.resetAccounts()
        assertFalse(rig.engine.get().isRunning())
    }

    @Test
    fun `Z5 a stream search's set-up reads one flag while off, and needs a server and an indexer while on`() = runTest {
        val rig = Rig(this)
        assertNull(rig.gate.usenetSearchSetup(1))
        // Exactly one store opened: the flags.
        assertEquals(listOf(1 to BuiltInSourceFlags.FEATURE), rig.files.opened)
        assertEquals(0, rig.usenet.gets + rig.vault.gets)

        rig.flags.setUsenetEnabled(1, true)
        assertNull(rig.gate.usenetSearchSetup(1))
        rig.usenet.get().save(1, setup.copy(servers = emptyList()))
        assertNull(rig.gate.usenetSearchSetup(1))
        rig.usenet.get().save(1, setup)
        val first = rig.gate.usenetSearchSetup(1)!!
        assertEquals(setup, first.accounts)
        assertFalse(first.toString().contains("nzbKey123456"))
        assertEquals(first.generation, rig.gate.usenetSearchSetup(1)!!.generation)
        rig.usenet.get().save(1, setup.copy(indexers = setup.indexers + NewznabIndexer("Two", "https://two.example", apiKey = "k2")))
        val edited = rig.gate.usenetSearchSetup(1)!!.generation
        assertFalse(first.generation == edited)
        // Off then on with the same set-up: the cleared handles' cached rows must not be replayed.
        rig.gate.setUsenetEnabled(1, false)
        rig.gate.setUsenetEnabled(1, true)
        assertFalse(edited == rig.gate.usenetSearchSetup(1)!!.generation)
        // An unreadable set-up searches nothing.
        rig.cipher.keyPresent = false
        assertNull(rig.gate.usenetSearchSetup(1))
    }

    @Test
    fun `turning Usenet off or signing in again forgets the listed releases`() = runTest {
        val rig = Rig(this)
        rig.gate.setUsenetEnabled(1, true)
        val handle = rig.releases.register(ListedRelease(1, "k", "https://i.example/get?apikey=x", "T", 1L))
        rig.gate.setUsenetEnabled(1, false)
        assertNull(rig.releases.get(handle))

        val again = rig.releases.register(ListedRelease(1, "k", "https://i.example/get?apikey=x", "T", 1L))
        rig.gate.resetAccounts()
        assertNull(rig.releases.get(again))
    }

    @Test
    fun `Z4 guard the built-in package has no init block and no scope of its own`() {
        val dir = File("src/main/java/com/nuvio/tv/core/builtinsources")
        assertTrue("sources not found at ${dir.absolutePath}", dir.isDirectory)
        val banned = Regex("""\binit\s*\{|CoroutineScope\(|MainScope\(|GlobalScope|\blaunch\s*[({]|\basync\s*[({]|\bstateIn\(|\bshareIn\(""")
        dir.walkTopDown().filter { it.isFile && it.extension == "kt" }.forEach { file ->
            assertFalse(file.name, banned.containsMatchIn(file.readText()))
        }
    }
}
