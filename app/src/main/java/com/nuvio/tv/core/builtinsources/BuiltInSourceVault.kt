package com.nuvio.tv.core.builtinsources

import android.content.Context
import android.system.Os
import android.system.OsConstants
import com.nuvio.tv.core.network.access.AccessHeaderCipher
import com.nuvio.tv.core.network.access.FileState
import com.nuvio.tv.core.network.access.KeystoreAccessHeaderCipher
import com.nuvio.tv.core.network.access.statFile
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Seals one plaintext under the vault's key; only handed out inside [BuiltInSourceVault.write]. */
internal fun interface Sealer {
    fun seal(plain: ByteArray): ByteArray
}

/**
 * Spec 163 F6: the Keystore key that seals the built-in Usenet logins (servers, indexer keys), so the DataStore
 * files and their `.bak` shadows hold ciphertext only. Same cipher as the access headers (Spec 97), its own alias.
 *
 * Key rule. `ProfileDataStoreFactory.get` pre-creates store files, so "no file" can't mean "no blob" here; a
 * marker file outside `files/datastore/` (the sign-out sweep never touches it) stands in: written before the
 * first blob is sealed, deleted only after every blob is gone ([reset]). A key is made only while the marker is
 * definitely absent ([statFile]); with the marker present or unknown a missing key fails the seal and no blob
 * is overwritten (Spec 97 D23/D24: a transient Keystore fault can report a key as missing). One writer at a
 * time: two first saves would otherwise each make a key and orphan the first one's blob.
 */
@Singleton
class BuiltInSourceVault internal constructor(
    private val cipher: AccessHeaderCipher,
    markerFileOf: () -> File,
    dataStoreDirOf: () -> File,
    private val fileState: (File) -> FileState = ::statFile,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val syncDir: (File) -> Unit = { syncDirectory(it) },
) {
    /** Resolves `filesDir` only on first use, so construction touches no disk (Z4). */
    @Inject
    constructor(@ApplicationContext context: Context) : this(
        cipher = KeystoreAccessHeaderCipher(KEY_ALIAS),
        markerFileOf = { File(context.filesDir, KEY_MARKER_NAME) },
        dataStoreDirOf = { File(context.filesDir, "datastore") },
    )

    private val marker by lazy(markerFileOf)
    private val dataStoreDir by lazy(dataStoreDirOf)
    private val mutex = Mutex()
    private val sealer = Sealer(::seal)

    /** Runs [block] on IO as the only writer: every save of a sealed entry goes through here. */
    internal suspend fun <T> write(block: suspend (Sealer) -> T): T =
        mutex.withLock { withContext(io) { block(sealer) } }

    /** Decrypts a blob [Sealer.seal] made; throws on any failure (a missing key is `AccessKeyMissingException`). */
    internal suspend fun open(blob: ByteArray): ByteArray = withContext(io) { cipher.decrypt(blob) }

    /** [open] for a caller already inside [write] (on IO, holding the lock). */
    internal fun openLocked(blob: ByteArray): ByteArray = cipher.decrypt(blob)

    /**
     * "Sign in again" after the key is lost (F6): [clearEverything] wipes every sealed entry of every
     * profile first; only once it returns do the marker and the key go, so no blob ever outlives its key. A
     * failure anywhere keeps the marker (no new key can be made) and throws.
     */
    internal suspend fun reset(clearEverything: suspend () -> Unit) = mutex.withLock {
        withContext(io) {
            clearEverything()
            if (fileState(marker) != FileState.ABSENT && !marker.delete()) throw IOException("marker not deleted")
            // Best effort: with the marker gone the next seal may make a key, and a leftover one is simply reused.
            runCatching { cipher.deleteKey() }
        }
    }

    /**
     * The profiles that have a [feature] store file, by `ProfileDataStoreFactory.get`'s name rule (profile 1
     * unsuffixed). Lists the folder only: opening a store would create its file (Z6).
     */
    internal fun profilesWithStore(feature: String): List<Int> {
        // Profile 1 is never suffixed, so `_p1` is not a store (as in `LegacyFeatureDataCleanup`).
        val pattern = Regex("""^${Regex.escape(feature)}(?:_p([2-9]|[1-9][0-9]{1,8}))?\.preferences_pb$""")
        return dataStoreDir.listFiles().orEmpty().mapNotNull { file ->
            pattern.matchEntire(file.name)?.groupValues?.get(1)?.let { suffix -> if (suffix.isEmpty()) 1 else suffix.toInt() }
        }.sorted()
    }

    private fun seal(plain: ByteArray): ByteArray {
        if (fileState(marker) != FileState.ABSENT) return cipher.encrypt(plain, mayCreateKey = false)
        return try {
            writeMarker()
            cipher.encrypt(plain, mayCreateKey = true)
        } catch (t: Throwable) {
            // Nothing was sealed: leave the TV as it was.
            marker.delete()
            throw t
        }
    }

    /** File and folder entry synced, so a blob that reached disk never has a marker that didn't. */
    private fun writeMarker() {
        val dir = marker.parentFile ?: throw IOException("no parent")
        if (!dir.isDirectory && !dir.mkdirs()) throw IOException("mkdirs failed")
        FileOutputStream(marker).use { it.fd.sync() }
        syncDir(dir)
    }

    internal companion object {
        /** fsync of a folder, so a new file's name in it survives a power cut (a file's own sync does not cover it). */
        fun syncDirectory(dir: File) {
            val fd = Os.open(dir.path, OsConstants.O_RDONLY, 0)
            try {
                Os.fsync(fd)
            } finally {
                Os.close(fd)
            }
        }

        const val KEY_ALIAS = "nuvio_builtin_sources_v1"

        /** `files/` child: present = a key was (or is being) made and blobs may exist. */
        const val KEY_MARKER_NAME = "builtin_sources_key"
    }
}
