package com.nuvio.tv.core.builtinsources

import android.util.Log
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.byteArrayPreferencesKey
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.preferencesOf
import com.nuvio.tv.core.backup.BackupCheckException
import com.nuvio.tv.core.backup.BackupValue
import com.nuvio.tv.core.backup.DeviceSealedStore
import dagger.Lazy
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException

private const val TAG = "UsenetBackupSeal"

/**
 * Spec 163 B1b (D9): the Usenet logins in a backup. Export opens a profile's sealed set-up into its JSON (the
 * exporter seals it again with the backup PIN, or keeps it in the app-private pre-restore copy); staging a restore
 * checks that JSON is a set-up and seals it with this TV's key. A user action only, so building this opens nothing
 * (Z4: the vault is behind [Lazy]). Nothing here logs a value or an exception message: class names only.
 */
@Singleton
class UsenetBackupSeal @Inject constructor(
    private val vault: Lazy<BuiltInSourceVault>,
) : DeviceSealedStore {
    override val storeId: String = UsenetAccountStore.FEATURE

    override suspend fun open(raw: Map<String, Any>): Map<String, BackupValue>? {
        val blob = raw[UsenetAccountStore.ENTRY_KEY] as? ByteArray
        if (blob == null || raw.size != 1) return null
        return try {
            // Decoded and encoded again, so a backup only ever holds a set-up this build reads.
            val accounts = UsenetAccountStore.decode(vault.get().open(blob))
            mapOf(UsenetAccountStore.ENTRY_KEY to BackupValue.Str(UsenetAccountStore.encode(accounts).toString(Charsets.UTF_8)))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Logins left out of the backup (${e.javaClass.simpleName})")
            null
        }
    }

    override fun check(values: Map<String, BackupValue>) {
        plainOf(values)
    }

    override suspend fun seal(values: Map<String, BackupValue>): Preferences {
        val plain = plainOf(values) ?: return emptyPreferences()
        val blob = try {
            vault.get().write { sealer -> sealer.seal(plain) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // A lost key with the marker present (Spec 97 D23) lands here too: "Sign in again" first (F6).
            throw IOException("seal: ${e.javaClass.simpleName}")
        }
        return preferencesOf(byteArrayPreferencesKey(UsenetAccountStore.ENTRY_KEY) to blob)
    }

    /** The set-up to seal (null for an empty store); throws [BackupCheckException] for anything else. */
    private fun plainOf(values: Map<String, BackupValue>): ByteArray? {
        if (values.isEmpty()) return null
        val json = (values[UsenetAccountStore.ENTRY_KEY] as? BackupValue.Str)?.value
        if (json == null || values.size != 1) throw BackupCheckException("usenet logins shape", store = storeId)
        return try {
            UsenetAccountStore.encode(UsenetAccountStore.decode(json.toByteArray(Charsets.UTF_8)))
        } catch (_: IllegalArgumentException) {
            throw BackupCheckException("usenet logins", store = storeId)
        }
    }
}
