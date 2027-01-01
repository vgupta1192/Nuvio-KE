package com.nuvio.tv.core.backup

import androidx.datastore.preferences.core.Preferences

/**
 * Spec 163 B1b (D9): a [BackupGroup.PROFILE_SECRET] store whose file this TV seals with its own Keystore key
 * (built-in Usenet logins, `UsenetBackupSeal`). A backup holds its values opened: inside the PIN box, or unsealed
 * in an app-private pre-restore copy, like tracker tokens. A restore seals them again with this TV's key while
 * staging (RestoreStager, app running), so the startup applier copies ciphertext only and no Keystore or Usenet
 * class runs before onCreate.
 */
interface DeviceSealedStore {
    /** Its [BackupCatalog] id. */
    val storeId: String

    /**
     * One profile's store as it lies ([raw], not empty) opened for a backup; null when it can't be opened now,
     * which leaves the entry out (a restore then leaves the target's own as it is, like a damaged store).
     */
    suspend fun open(raw: Map<String, Any>): Map<String, BackupValue>?

    /** Throws [BackupCheckException] for backup [values] the store never holds; uses no key. */
    fun check(values: Map<String, BackupValue>)

    /**
     * A backup's [values] sealed with this TV's key, as the store holds them (empty stays empty, no key used).
     * Throws as [check] does, IOException when sealing fails.
     */
    suspend fun seal(values: Map<String, BackupValue>): Preferences
}
