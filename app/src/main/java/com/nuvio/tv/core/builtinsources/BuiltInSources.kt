package com.nuvio.tv.core.builtinsources

import com.nuvio.tv.core.builtinsources.usenet.UsenetEngine
import com.nuvio.tv.core.builtinsources.usenet.UsenetReleases
import com.nuvio.tv.core.stream.StreamPrefetchCache
import dagger.Lazy
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Send a report's built-in values (Spec 116 D6 step 3): stored URLs and credentials. */
data class BuiltInReportSecrets(val urls: List<String>, val credentials: List<String>) {
    override fun toString(): String = "BuiltInReportSecrets(urls=${urls.size}, credentials=${credentials.size})"
}

/**
 * What a stream search needs (Spec 163 U3a): the set-up, and a [generation] that changes with it (the search session key,
 * so an edited set-up searches again). Memory only; [toString] names counts.
 */
class UsenetSearchSetup(val accounts: UsenetAccounts, val generation: String) {
    override fun toString(): String =
        "UsenetSearchSetup(servers=${accounts.servers.size}, indexers=${accounts.indexers.size})"
}

/**
 * Spec 163 F4 gate: the one way into built-in Usenet logins. While Usenet is off a request reads one flag (Z5); the
 * account store, the vault and the Keystore are built and opened only while it is on, so no account file is created
 * (Z4-Z6). No `init`, and the store and vault sit behind [Lazy]: building this opens nothing.
 */
@Singleton
class BuiltInSources @Inject constructor(
    private val flags: BuiltInSourceFlags,
    private val usenetAccounts: Lazy<UsenetAccountStore>,
    private val vault: Lazy<BuiltInSourceVault>,
    private val engine: Lazy<UsenetEngine>,
    private val releases: UsenetReleases = UsenetReleases(),
) {
    /** One read-change-save at a time, so two phone sends never drop each other's server (U4). */
    private val updates = Mutex()

    suspend fun usenetEnabled(profileId: Int): Boolean = flags.usenetEnabled(profileId)

    /**
     * Settings > Usenet's switch (U4). Off opens nothing and leaves the saved servers as they are; it waits for an update
     * already past its flag check, so no save opens the store once the flag is off (F4). Off then stops the engine this
     * profile started (Z11), outside the lock (a stop may wait out a starting engine) and after the flag, so a start that
     * read it before is refused by the stop.
     */
    suspend fun setUsenetEnabled(profileId: Int, enabled: Boolean) {
        updates.withLock { flags.setUsenetEnabled(profileId, enabled) }
        if (!enabled) {
            // The listed releases' download links (they may hold an indexer key) leave memory with the switch.
            releases.clear()
            // A details-page prefetch keys by title only: its Usenet rows must not reach a Play after the switch.
            StreamPrefetchCache.invalidate()
            engine.get().stop(ownerProfileId = profileId)
        }
    }

    /** Whether the profile turned Usenet on before: the first-time dialog asks once per profile (U3). */
    suspend fun usenetAsked(profileId: Int): Boolean = flags.usenetAsked(profileId)

    /**
     * The set-up a stream search uses (U3a): null while Usenet is off (one flag read, Z5), when the set-up can't be read,
     * and until it has a news server and an indexer (no row it found could play).
     */
    suspend fun usenetSearchSetup(profileId: Int): UsenetSearchSetup? {
        if (!flags.usenetEnabled(profileId)) return null
        val accounts = (usenetAccounts.get().read(profileId) as? AccountRead.Ready)?.accounts ?: return null
        if (accounts.servers.isEmpty() || accounts.indexers.isEmpty()) return null
        // The registry's epoch too: rows cached before Usenet was turned off hold cleared handles, so search again.
        val generation = MessageDigest.getInstance("SHA-256").digest(UsenetAccountStore.encode(accounts))
            .joinToString("") { "%02x".format(it) } + ":" + releases.epoch
        return UsenetSearchSetup(accounts, generation)
    }

    /** The Usenet set-up, or null while Usenet is off (its store is not opened). */
    suspend fun usenetAccounts(profileId: Int): AccountRead? =
        if (flags.usenetEnabled(profileId)) usenetAccounts.get().read(profileId) else null

    /**
     * Reads the profile's set-up, applies [change] and saves it (U4: a phone send adds or replaces one server or
     * indexer). Null while Usenet is off (nothing opened). An entry that can't be read is never overwritten:
     * [AccountSaveResult.UNREADABLE] or [AccountSaveResult.KEY_MISSING] without a save.
     */
    suspend fun updateUsenetAccounts(profileId: Int, change: (UsenetAccounts) -> UsenetAccounts): AccountSaveResult? =
        updates.withLock {
            if (!flags.usenetEnabled(profileId)) return@withLock null
            val store = usenetAccounts.get()
            val current = when (val read = store.read(profileId)) {
                AccountRead.None -> UsenetAccounts()
                is AccountRead.Ready -> read.accounts
                is AccountRead.Unreadable ->
                    return@withLock if (read.keyMissing) AccountSaveResult.KEY_MISSING else AccountSaveResult.UNREADABLE
            }
            store.save(profileId, change(current))
        }

    /**
     * U4b "Remove saved servers and indexers" (v6 u13): removes this profile's set-up, readable or not, so an entry that
     * can't be read stops blocking new logins. Other profiles and the key are untouched. Null while Usenet is off (nothing
     * opened); else whether it was removed. Then, as for the switch: the listed releases and prefetched rows go, and the
     * engine this profile started stops (a session holds the old logins).
     */
    suspend fun forgetUsenetAccounts(profileId: Int): Boolean? {
        val removed = updates.withLock {
            if (!flags.usenetEnabled(profileId)) return@withLock null
            usenetAccounts.get().forget(profileId)
        }
        if (removed == true) {
            releases.clear()
            StreamPrefetchCache.invalidate()
            engine.get().stop(ownerProfileId = profileId)
        }
        return removed
    }

    /**
     * Every stored Usenet secret of every profile, read only where an account file exists, flags aside (F6). Building
     * a report is a user action, so this read does not break F4. Newznab URLs count as stored URLs; keys, news server
     * hosts and logins as credentials.
     */
    suspend fun reportSecrets(): BuiltInReportSecrets {
        val urls = mutableListOf<String>()
        val credentials = mutableListOf<String>()
        usenetAccounts.get().readAllForReport().forEach { accounts ->
            accounts.servers.forEach { credentials += listOfNotNull(it.host, it.username, it.password) }
            accounts.indexers.forEach {
                urls += it.url
                credentials += it.apiKey
            }
        }
        return BuiltInReportSecrets(urls, credentials)
    }

    /**
     * "Sign in again" after the key is lost (F6): signs every profile out of Usenet, then drops the key, so the next
     * sign-in makes a new one, and stops the engine (a session holds the old logins). Throws when an entry could not be
     * wiped (the key stays).
     */
    suspend fun resetAccounts() {
        val usenet = usenetAccounts.get()
        vault.get().reset { usenet.clearEverywhere() }
        releases.clear()
        StreamPrefetchCache.invalidate()
        engine.get().stop()
    }
}
