package com.nuvio.tv.core.builtinsources

import com.nuvio.tv.core.network.access.AccessKeyMissingException
import com.nuvio.tv.core.network.access.FileState
import java.io.File
import java.io.IOException
import java.security.GeneralSecurityException
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Spec 163 F6 key rules: a key is made only while the marker is definitely absent; no blob outlives its key. */
class BuiltInSourceVaultTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val cipher = FakeVaultCipher()
    private val plain = "nzb_secret_key".toByteArray()

    private fun marker(filesDir: File) = File(filesDir, BuiltInSourceVault.KEY_MARKER_NAME)

    @Test
    fun `the first seal writes the marker before making the key, later seals never make one`() = runTest {
        val filesDir = tmp.newFolder("files")
        val vault = testVault(filesDir, cipher, StandardTestDispatcher(testScheduler))
        val markerAtEncrypt = mutableListOf<Boolean>()
        cipher.onEncrypt = { markerAtEncrypt += marker(filesDir).exists() }

        val blob = vault.write { it.seal(plain) }
        assertEquals(listOf(true), markerAtEncrypt)
        assertTrue(marker(filesDir).exists())
        assertEquals(1, cipher.keysMade)
        assertArrayEquals(plain, vault.open(blob))

        vault.write { it.seal(plain) }
        assertEquals(listOf(true, false), cipher.mayCreateKeyArgs)
    }

    @Test
    fun `with the marker present a lost key fails the seal and makes no new key`() = runTest {
        val filesDir = tmp.newFolder("files")
        marker(filesDir).createNewFile()
        val vault = testVault(filesDir, cipher, StandardTestDispatcher(testScheduler))

        try {
            vault.write { it.seal(plain) }
            fail("sealed without a key")
        } catch (_: AccessKeyMissingException) {
        }
        assertEquals(0, cipher.keysMade)
        assertTrue(marker(filesDir).exists())
    }

    @Test
    fun `a marker whose presence can't be checked never allows a new key`() = runTest {
        val filesDir = tmp.newFolder("files")
        val vault = testVault(filesDir, cipher, StandardTestDispatcher(testScheduler), fileState = { FileState.UNKNOWN })

        try {
            vault.write { it.seal(plain) }
            fail("sealed without a key")
        } catch (_: AccessKeyMissingException) {
        }
        assertEquals(listOf(false), cipher.mayCreateKeyArgs)
        assertFalse(marker(filesDir).exists())
    }

    @Test
    fun `a failed first seal takes its marker back`() = runTest {
        val filesDir = tmp.newFolder("files")
        cipher.failEncrypt = true
        val vault = testVault(filesDir, cipher, StandardTestDispatcher(testScheduler))

        try {
            vault.write { it.seal(plain) }
            fail("seal should fail")
        } catch (_: GeneralSecurityException) {
        }
        assertFalse(marker(filesDir).exists())
    }

    @Test
    fun `reset wipes entries first, then the marker and the key`() = runTest {
        val filesDir = tmp.newFolder("files")
        val vault = testVault(filesDir, cipher, StandardTestDispatcher(testScheduler))
        vault.write { it.seal(plain) }

        var markerDuringClear = false
        vault.reset { markerDuringClear = marker(filesDir).exists() }

        assertTrue("the marker must outlive the wipe", markerDuringClear)
        assertFalse(marker(filesDir).exists())
        assertEquals(1, cipher.keysDeleted)
        // The next sign-in makes a new key.
        vault.write { it.seal(plain) }
        assertEquals(2, cipher.keysMade)
    }

    @Test
    fun `a failed wipe keeps the marker and the key`() = runTest {
        val filesDir = tmp.newFolder("files")
        val vault = testVault(filesDir, cipher, StandardTestDispatcher(testScheduler))
        vault.write { it.seal(plain) }

        try {
            vault.reset { throw IOException("write failed") }
            fail("reset should fail")
        } catch (_: IOException) {
        }
        assertTrue(marker(filesDir).exists())
        assertEquals(0, cipher.keysDeleted)
    }

    @Test
    fun `writes run one at a time, even on a multi-thread dispatcher`() = runBlocking {
        val vault = testVault(tmp.newFolder("files"), cipher, Dispatchers.Default)
        val active = AtomicInteger()
        val peak = AtomicInteger()
        (1..4).map {
            launch(Dispatchers.Default) {
                vault.write { sealer ->
                    peak.accumulateAndGet(active.incrementAndGet(), ::maxOf)
                    Thread.sleep(30)
                    sealer.seal(plain)
                    active.decrementAndGet()
                }
            }
        }.joinAll()
        assertEquals(1, peak.get())
        assertEquals(1, cipher.keysMade)
    }

    @Test
    fun `store files map to profiles by the factory's name rule only`() {
        val filesDir = tmp.newFolder("files")
        val dir = File(filesDir, "datastore").apply { mkdirs() }
        listOf(
            "usenet_accounts.preferences_pb",
            "usenet_accounts_p3.preferences_pb",
            "usenet_accounts_p3.preferences_pb.bak",
            "usenet_accounts_p1.preferences_pb",
            "usenet_accounts_p0.preferences_pb",
            "usenet_accounts_p03.preferences_pb",
            "usenet_accounts_backup.preferences_pb",
            "xusenet_accounts.preferences_pb",
            "builtin_sources_p2.preferences_pb",
        ).forEach { File(dir, it).createNewFile() }
        val vault = testVault(filesDir, cipher, StandardTestDispatcher())

        assertEquals(listOf(1, 3), vault.profilesWithStore(UsenetAccountStore.FEATURE))
        assertEquals(listOf(2), vault.profilesWithStore(BuiltInSourceFlags.FEATURE))
        assertEquals(emptyList<Int>(), testVault(tmp.newFolder("empty"), cipher, StandardTestDispatcher()).profilesWithStore("x"))
    }
}
