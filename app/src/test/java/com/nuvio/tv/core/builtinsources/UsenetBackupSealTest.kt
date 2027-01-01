package com.nuvio.tv.core.builtinsources

import com.nuvio.tv.core.backup.BackupCheckException
import com.nuvio.tv.core.backup.BackupValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Spec 163 B1b: the backup seal's paths that never need the Keystore (the round trip is in RestoreTest). */
class UsenetBackupSealTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val cipher = FakeVaultCipher()
    private var vaultGets = 0
    private val seal by lazy {
        val vault = testVault(tmp.root, cipher, Dispatchers.Unconfined)
        UsenetBackupSeal { vaultGets++; vault }
    }

    @Test
    fun `Z4 building it builds no vault`() {
        seal
        assertEquals(0, vaultGets)
    }

    @Test
    fun `an empty store stays empty and an entry this build never writes is left out, without the Keystore`() = runBlocking {
        assertTrue(seal.seal(emptyMap()).asMap().isEmpty())
        assertNull(seal.open(mapOf(UsenetAccountStore.ENTRY_KEY to "not bytes")))
        assertNull(seal.open(mapOf(UsenetAccountStore.ENTRY_KEY to byteArrayOf(1), "extra" to 1)))
        val thrown = runCatching { seal.seal(mapOf("extra" to BackupValue.Str("{}"))) }.exceptionOrNull()
        assertTrue("$thrown", thrown is BackupCheckException)
        assertEquals(0, vaultGets)
        assertEquals(0, cipher.calls)
    }
}
