package com.nuvio.tv.core.builtinsources

import com.nuvio.tv.core.network.access.AccessHeaderCipher
import com.nuvio.tv.core.network.access.AccessKeyMissingException
import com.nuvio.tv.core.network.access.FileState
import com.nuvio.tv.data.local.ProfileDataStoreFactory
import com.nuvio.tv.data.local.TestPreferencesDataStore
import io.mockk.every
import io.mockk.mockk
import java.io.File
import java.security.GeneralSecurityException
import kotlinx.coroutines.CoroutineDispatcher

/** A Keystore stand-in: XOR "encryption" (no plaintext byte survives), a key that can be lost, call counts. */
internal class FakeVaultCipher : AccessHeaderCipher {
    var keyPresent = false
    var keysMade = 0
    var encryptCalls = 0
    var decryptCalls = 0
    var keysDeleted = 0
    var failEncrypt = false
    val mayCreateKeyArgs = mutableListOf<Boolean>()

    /** Runs at the start of each encrypt (to look at the disk at that moment). */
    var onEncrypt: () -> Unit = {}

    override fun encrypt(plain: ByteArray, mayCreateKey: Boolean): ByteArray {
        encryptCalls++
        onEncrypt()
        mayCreateKeyArgs += mayCreateKey
        if (!keyPresent) {
            if (!mayCreateKey) throw AccessKeyMissingException()
            keyPresent = true
            keysMade++
        }
        if (failEncrypt) throw GeneralSecurityException("encrypt failed")
        return byteArrayOf(VERSION) + plain.map { (it.toInt() xor 0x5A).toByte() }
    }

    override fun decrypt(blob: ByteArray): ByteArray {
        decryptCalls++
        if (!keyPresent) throw AccessKeyMissingException()
        return blob.drop(1).map { (it.toInt() xor 0x5A).toByte() }.toByteArray()
    }

    override fun deleteKey() {
        keysDeleted++
        keyPresent = false
    }

    val calls: Int get() = encryptCalls + decryptCalls + keysDeleted

    private companion object {
        const val VERSION: Byte = 1
    }
}

/**
 * A factory over in-memory stores that, like the real one, creates `datastore/<name>.preferences_pb` on
 * [ProfileDataStoreFactory.get]; records every (profile, feature) opened.
 */
internal class FakeStoreFactory(private val filesDir: File) {
    val opened = mutableListOf<Pair<Int, String>>()
    val stores = mutableMapOf<Pair<Int, String>, TestPreferencesDataStore>()
    val dataStoreDir = File(filesDir, "datastore")

    val factory: ProfileDataStoreFactory = mockk {
        every { get(any(), any()) } answers {
            val profileId = firstArg<Int>()
            val feature = secondArg<String>()
            opened += profileId to feature
            val name = if (profileId == 1) feature else "${feature}_p$profileId"
            dataStoreDir.mkdirs()
            File(dataStoreDir, "$name.preferences_pb").createNewFile()
            stores.getOrPut(profileId to feature) { TestPreferencesDataStore() }
        }
    }
}

internal fun existsState(file: File): FileState = if (file.exists()) FileState.PRESENT else FileState.ABSENT

internal fun testVault(
    filesDir: File,
    cipher: FakeVaultCipher,
    dispatcher: CoroutineDispatcher,
    fileState: (File) -> FileState = ::existsState,
) = BuiltInSourceVault(
    cipher = cipher,
    markerFileOf = { File(filesDir, BuiltInSourceVault.KEY_MARKER_NAME) },
    dataStoreDirOf = { File(filesDir, "datastore") },
    fileState = fileState,
    io = dispatcher,
    syncDir = {},
)
