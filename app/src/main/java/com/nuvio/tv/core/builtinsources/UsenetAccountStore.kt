package com.nuvio.tv.core.builtinsources

import android.util.Log
import androidx.datastore.preferences.core.byteArrayPreferencesKey
import androidx.datastore.preferences.core.edit
import com.nuvio.tv.core.network.access.AccessKeyMissingException
import com.nuvio.tv.data.local.ProfileDataStoreFactory
import com.nuvio.tv.data.local.localStoreJson
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.serialization.Serializable
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

private const val TAG = "UsenetAccountStore"

/** A news (NNTP) server (Spec 163 F3). Never logged: [toString] keeps the host and login out. */
@Serializable
data class NewsServer(
    val host: String,
    val port: Int,
    val tls: Boolean = true,
    val username: String? = null,
    val password: String? = null,
    val connections: Int = 8,
    /** 1-5: same = load-balanced, lower = tried first (F3). */
    val priority: Int = 1,
) {
    override fun toString(): String = "NewsServer(port=$port, tls=$tls, connections=$connections, priority=$priority)"

    /**
     * Spec 163 U2 (NM `UsenetProvider.validate`): throws IllegalArgumentException with fixed text (never a value) for a
     * server no login could use. CR, LF or NUL in the login would end an AUTHINFO line early and inject a command.
     */
    fun validate() {
        // One colon is a port (news.example.net:563); an IPv6 literal has at least two, bracketed only whole ([::1]:563 is
        // a port too).
        val bracketed = host.startsWith('[') || host.endsWith(']')
        require(
            host.isNotBlank() && !host.contains(HOST_FORBIDDEN) && host.count { it == ':' } != 1 &&
                (!bracketed || (host.startsWith('[') && host.endsWith(']') && host.count { it == '[' || it == ']' } == 2)),
        ) {
            "Enter a server host without a URL or port"
        }
        require(port in 1..65535 && connections in 1..MAX_CONNECTIONS) { "Invalid port or connection count" }
        require(priority in PRIORITIES) { "Invalid priority" }
        val login = username.orEmpty() + password.orEmpty()
        require(':' !in username.orEmpty() && !login.contains(LINE_BREAK)) { "Invalid server login" }
    }

    companion object {
        const val MAX_CONNECTIONS = 100
        val PRIORITIES = 1..5
        private val HOST_FORBIDDEN = Regex("""[\s/@?#]""")
        private val LINE_BREAK = Regex("[\\r\\n\\u0000]")
    }
}

/** A Newznab indexer (F3): user-entered, no built-in list. Never logged: [toString] keeps the URL and key out. */
@Serializable
data class NewznabIndexer(
    val name: String,
    val url: String,
    val apiPath: String = "/api",
    val apiKey: String,
) {
    override fun toString(): String = "NewznabIndexer(name=$name)"

    /**
     * The Newznab endpoint (NM `UsenetIndexer.endpointUrl`): [url] with [apiPath] appended, its query kept; a URL that
     * already ends with the path is used as is, so a pasted full endpoint works. Null for anything but http(s).
     */
    fun endpoint(): HttpUrl? {
        val base = url.trim().toHttpUrlOrNull() ?: return null
        val path = apiPath.trim().trim('/')
        if (path.isEmpty()) return base
        val segments = path.split('/')
        if (base.pathSegments.filter { it.isNotEmpty() }.takeLast(segments.size) == segments) return base
        return base.newBuilder().addPathSegments(path).build()
    }

    /** Throws IllegalArgumentException with fixed text (never a value) for an indexer no search could use. */
    fun validate() {
        val endpoint = endpoint()
        require(name.isNotBlank() && endpoint != null) { "A name and a valid HTTP(S) API URL are required" }
        require(!apiPath.contains(PATH_FORBIDDEN) && apiPath.split('/').none { it == "." || it == ".." }) {
            "Enter an API path such as /api"
        }
        require(endpoint.username.isEmpty() && endpoint.password.isEmpty() && endpoint.fragment == null) {
            "Use an API URL without a login or a fragment"
        }
        require(!apiKey.contains(KEY_FORBIDDEN)) { "Invalid API key" }
    }

    private companion object {
        val PATH_FORBIDDEN = Regex("""[?#\\\s]""")
        val KEY_FORBIDDEN = Regex("""[\s&#]""")
    }
}

/** A profile's Usenet set-up: the servers and indexers it signed in to. */
@Serializable
data class UsenetAccounts(
    val servers: List<NewsServer> = emptyList(),
    val indexers: List<NewznabIndexer> = emptyList(),
)

/** The stored set-up, read. */
sealed interface AccountRead {
    data object None : AccountRead

    data class Ready(val accounts: UsenetAccounts) : AccountRead

    /**
     * Stored but unreadable now; the entry is left as it is (F6: "Can't read this account right now", Usenet stays off).
     * [keyMissing]: the Keystore reports no key, the case that offers "Sign in again" ([BuiltInSources.resetAccounts]).
     */
    data class Unreadable(val keyMissing: Boolean) : AccountRead
}

enum class AccountSaveResult {
    SAVED,

    /**
     * The Keystore reports no key while the marker says one was made (entries may be sealed under it), or can't
     * tell: nothing was saved; "Sign in again" resets (F6).
     */
    KEY_MISSING,

    /** The stored entry exists but can't be opened now: it is left as it is and nothing was saved (F6). */
    UNREADABLE,

    /** Sealing or writing failed; the stored entry is unchanged. */
    FAILED,
}

/**
 * Per-profile Usenet logins (Spec 163 F6) as one entry: a [BuiltInSourceVault] blob of the set-up's JSON, so neither
 * the store nor its `.bak` shadow holds a secret. Not in `profileSettingsSyncedFeatures` (never pushed); wiped with the
 * profile and on sign-out; in backups only opened inside the PIN box ([UsenetBackupSeal], D9). Opened only through [BuiltInSources] while Usenet
 * is on, or for Send a report. Nothing here logs an entry or an exception message (they may carry a secret,
 * KT-JSON-04, CWE-532): class names only.
 */
@Singleton
class UsenetAccountStore @Inject constructor(
    private val factory: ProfileDataStoreFactory,
    private val vault: BuiltInSourceVault,
) {
    companion object {
        /** On-disk name: never rename (it would sign every profile out). */
        const val FEATURE = "usenet_accounts"

        /** The one entry's key name (a byte-array key: the sealed set-up). */
        internal const val ENTRY_KEY = "accounts"
        private val ENTRY = byteArrayPreferencesKey(ENTRY_KEY)

        /** The set-up's JSON, as sealed. */
        internal fun encode(accounts: UsenetAccounts): ByteArray =
            localStoreJson.encodeToString(UsenetAccounts.serializer(), accounts).toByteArray(Charsets.UTF_8)

        /** Throws `SerializationException` (an IllegalArgumentException) for bytes that are not a set-up. */
        internal fun decode(plain: ByteArray): UsenetAccounts =
            localStoreJson.decodeFromString(UsenetAccounts.serializer(), plain.toString(Charsets.UTF_8))
    }

    /** Never throws (bar cancellation). Opens [FEATURE]'s store for [profileId]. */
    suspend fun read(profileId: Int): AccountRead {
        val blob = try {
            factory.get(profileId, FEATURE).data.first()[ENTRY]
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Store unreadable (${e.javaClass.simpleName})")
            return AccountRead.Unreadable(keyMissing = false)
        } ?: return AccountRead.None
        return try {
            AccountRead.Ready(decode(vault.open(blob)))
        } catch (e: CancellationException) {
            throw e
        } catch (e: AccessKeyMissingException) {
            AccountRead.Unreadable(keyMissing = true)
        } catch (e: Exception) {
            Log.w(TAG, "Entry unreadable (${e.javaClass.simpleName})")
            AccountRead.Unreadable(keyMissing = false)
        }
    }

    /**
     * Replaces [profileId]'s set-up. Under the vault's lock it first checks that the stored entry, if any, still
     * opens: one that can't is never overwritten (it holds every server and indexer; only [BuiltInSources.resetAccounts]
     * removes it). A Keystore that reports the key missing answers [AccountSaveResult.KEY_MISSING].
     */
    suspend fun save(profileId: Int, accounts: UsenetAccounts): AccountSaveResult = try {
        vault.write { sealer ->
            val store = factory.get(profileId, FEATURE)
            val current = store.data.first()[ENTRY]
            // Throws AccessKeyMissingException for a lost key; anything else (decrypt or decode) means the entry can't
            // be read now.
            val opens = current == null || try {
                decode(vault.openLocked(current))
                true
            } catch (e: AccessKeyMissingException) {
                throw e
            } catch (e: Exception) {
                false
            }
            if (!opens) {
                AccountSaveResult.UNREADABLE
            } else {
                val blob = sealer.seal(encode(accounts))
                store.edit { prefs -> prefs[ENTRY] = blob }
                AccountSaveResult.SAVED
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: AccessKeyMissingException) {
        AccountSaveResult.KEY_MISSING
    } catch (e: Exception) {
        Log.w(TAG, "Save failed (${e.javaClass.simpleName})")
        AccountSaveResult.FAILED
    }

    /**
     * Removes [profileId]'s entry, readable or not (U4b: "Remove saved servers and indexers", the way out of an entry that
     * can't be read). Under the vault's lock, so it never races a save. False when the write failed (the entry stays).
     */
    suspend fun forget(profileId: Int): Boolean = try {
        vault.write { factory.get(profileId, FEATURE).edit { prefs -> prefs.remove(ENTRY) } }
        true
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "Forget failed (${e.javaClass.simpleName})")
        false
    }

    /** Every profile's entry, for [BuiltInSourceVault.reset]; throws on a failed write. */
    internal suspend fun clearEverywhere() {
        for (profileId in vault.profilesWithStore(FEATURE)) factory.get(profileId, FEATURE).edit { it.clear() }
    }

    /**
     * Every readable entry of every profile whose store file exists (Send a report's scrub, F6: also while Usenet is
     * off, since log lines from an earlier on-period stay in the dump). Never creates a file.
     */
    internal suspend fun readAllForReport(): List<UsenetAccounts> =
        vault.profilesWithStore(FEATURE).mapNotNull { profileId -> (read(profileId) as? AccountRead.Ready)?.accounts }
}
