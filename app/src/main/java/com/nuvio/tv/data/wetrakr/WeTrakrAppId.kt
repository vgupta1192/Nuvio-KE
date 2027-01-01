package com.nuvio.tv.data.wetrakr

import com.nuvio.tv.R
import com.nuvio.tv.core.server.PasteCheck
import com.nuvio.tv.core.server.PasteKeyPageStrings
import com.nuvio.tv.core.tracking.TrackingDeviceCode
import com.nuvio.tv.core.tracking.TrackingProviderSetup
import com.nuvio.tv.core.tracking.TrackingSetupStep
import com.nuvio.tv.core.tracking.TrackingSetupText
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * This TV's WeTrakr app key (`client_id`, Spec 166 D2; the Simkl app id pattern, Spec 106 D8/D9): one plain-text file
 * in app storage, shared by every profile, never synced, kept across same-signature updates. Written to a temp file,
 * then renamed over, so a crash leaves the old key or the new one. An unreadable or malformed file reads as no key (the
 * setup asks again). [appId] is null until the first read; [get] waits for it.
 */
class WeTrakrAppIdStore(
    private val file: File,
    private val ioDispatcher: CoroutineDispatcher,
    scope: CoroutineScope
) {
    private val _appId = MutableStateFlow<String?>(null)
    val appId: StateFlow<String?> = _appId.asStateFlow()
    private val writeLock = Mutex()
    private val loaded: Deferred<Unit> = scope.async(ioDispatcher) { _appId.value = read() }

    suspend fun get(): String? {
        loaded.await()
        return _appId.value
    }

    /** Saves [id] for this TV; null forgets it. Throws [IOException] when the file cannot be written (nothing changed). */
    suspend fun save(id: String?) = writeLock.withLock {
        loaded.await()
        withContext(ioDispatcher) {
            if (id == null) {
                if (file.exists() && !file.delete()) throw IOException("WeTrakr app key not removed")
            } else {
                file.parentFile?.mkdirs()
                val temp = File(file.parentFile, "${file.name}.tmp")
                FileOutputStream(temp).use { out ->
                    out.write(id.toByteArray(Charsets.UTF_8))
                    out.fd.sync()
                }
                if (!temp.renameTo(file)) {
                    temp.delete()
                    throw IOException("WeTrakr app key not saved")
                }
            }
        }
        _appId.value = id
    }

    private fun read(): String? = try {
        if (file.isFile) cleanWeTrakrAppId(file.readText()) else null
    } catch (_: IOException) {
        null
    }
}

/**
 * A pasted key as WeTrakr takes it: whitespace dropped, then letters, digits and `.`, `_`, `~`, `-` only (it goes into
 * a header and a JSON body), 8 to 128 long. WeTrakr does not document the key's shape; the Close smoke with a real key
 * checks this charset. Null = not a key.
 */
internal fun cleanWeTrakrAppId(raw: String): String? = raw.filterNot(Char::isWhitespace).takeIf(WETRAKR_APP_ID::matches)

/** `POST /oauth/device/code` for [clientId]: the setup check here, the device sign-in's first step. A `429` is final. */
internal fun weTrakrDeviceCodeRequest(clientId: String): WeTrakrRequest = WeTrakrRequest(
    WeTrakrHttpMethod.POST,
    "/oauth/device/code",
    jsonBody = buildJsonObject { put("client_id", clientId) }.toString(),
    retryRateLimit = false
)

/**
 * Asks WeTrakr for a device sign-in code with [id] (K3): no account needed. 2xx = WeTrakr knows the app (the reply goes
 * to [onCode]); 400/401/403/404 (unknown key) or `423` (key suspended) = refused; anything else (no network, `429` too many
 * codes from this address, another 4xx, 5xx) = unreachable, nothing decided. Each check spends one of the 5 codes per 15 minutes
 * WeTrakr allows an address.
 */
internal suspend fun checkWeTrakrAppId(client: WeTrakrClient, id: String, onCode: (String) -> Unit = {}): PasteCheck {
    return try {
        onCode(client.execute(weTrakrDeviceCodeRequest(id), null, id).body)
        PasteCheck.Saved
    } catch (failure: WeTrakrApiException) {
        if (failure.status in REFUSED_KEY_STATUSES) PasteCheck.Refused else PasteCheck.Unreachable
    } catch (_: WeTrakrException) {
        PasteCheck.Unreachable
    }
}

/**
 * WeTrakr's per-TV setup (K1-K5, as Simkl's). Submits and removes run one at a time. Any change of the saved key (a
 * first key, Replace, Remove) signs every profile on this TV out first, while the old key is still the one requests
 * use: their grants belong to the old app ([signOut] logs out where it can, then resets that profile's sources). Every
 * key WeTrakr just accepted drops the app key's allowance and pause, the same key too: a key WeTrakr turned back on
 * after a `423` answers the check, so re-pasting it ends the key-off. Once WeTrakr said yes, the sign-outs and the save finish even if
 * the caller is cancelled. [text] is the setup's words, from the module (Spec 166 M1). The check's sign-in code is
 * kept in [spareCode] for the first Connect (K3); a removal drops it.
 */
class WeTrakrAppIdSetup(
    private val store: WeTrakrAppIdStore,
    private val client: WeTrakrClient,
    private val quota: WeTrakrQuota,
    private val profileIds: () -> Collection<Int>,
    private val signOut: suspend (profileId: Int) -> Unit,
    override val text: TrackingSetupText,
    scope: CoroutineScope,
    private val spareCode: WeTrakrSpareCode = WeTrakrSpareCode(),
    private val nowEpochMs: () -> Long = System::currentTimeMillis
) : TrackingProviderSetup {
    private val lock = Mutex()

    override val savedHint: StateFlow<String?> = store.appId
        .map { it?.takeLast(HINT_LENGTH) }
        .stateIn(scope, SharingStarted.Eagerly, store.appId.value?.takeLast(HINT_LENGTH))

    override val phonePagePort: Int = PHONE_PAGE_PORT

    override suspend fun submit(value: String, stillWanted: () -> Boolean): PasteCheck = lock.withLock {
        val id = cleanWeTrakrAppId(value) ?: return@withLock PasteCheck.Refused
        if (!stillWanted()) return@withLock PasteCheck.Closed
        // Read when the check answers: the sign-outs below can take seconds a profile, and the code's life runs from now.
        var code: TrackingDeviceCode? = null
        val check = checkWeTrakrAppId(client, id) { code = spareCodeOf(it) }
        if (check != PasteCheck.Saved) return@withLock check
        if (!stillWanted()) return@withLock PasteCheck.Closed
        withContext(NonCancellable) {
            // Any change, a first key included: an account stored without this key (a sign-in that landed during a
            // removal) belongs to another app's grant.
            if (store.get() != id) {
                signOutEveryone()
                store.save(id)
            }
            quota.clearApp()
            code?.let { spareCode.offer(id, it) } ?: spareCode.clear()
        }
        PasteCheck.Saved
    }

    override suspend fun remove() = lock.withLock {
        withContext(NonCancellable) {
            signOutEveryone()
            store.save(null)
            quota.clearApp()
            spareCode.clear()
        }
    }

    /** A check reply that is not a usable code (R1) is simply not kept: Connect asks for a new one. */
    private fun spareCodeOf(reply: String): TrackingDeviceCode? = try {
        parseWeTrakrDeviceCode(reply, nowEpochMs())
    } catch (_: WeTrakrException) {
        null
    }

    private suspend fun signOutEveryone() {
        profileIds().forEach { profileId -> signOut(profileId) }
    }

    private companion object {
        const val HINT_LENGTH = 4

        /** The first of the phone page's ten ports, 8210-8219 (Simkl 8160-8169, MDBList 8190, Usenet 8200-8209). */
        const val PHONE_PAGE_PORT = 8210
    }
}

private val REFUSED_KEY_STATUSES = setOf(400, 401, 403, 404, 423)

private val WETRAKR_APP_ID = Regex("[A-Za-z0-9._~-]{8,128}")

/** WeTrakr's words for the setup (sandbox `spec-166-wetrakr` K1-K4). */
internal val WETRAKR_SETUP_TEXT = TrackingSetupText(
    rowLine = R.string.wetrakr_setup_row_line,
    valueName = R.string.wetrakr_setup_value_name,
    steps = listOf(
        TrackingSetupStep(R.string.wetrakr_setup_step_create, listOf(R.string.wetrakr_setup_developer_page)),
        TrackingSetupStep(R.string.wetrakr_setup_step_copy, listOf(R.string.wetrakr_setup_client_id)),
        TrackingSetupStep(R.string.wetrakr_setup_step_scan)
    ),
    phoneTitle = R.string.wetrakr_setup_phone_title,
    replaceTitle = R.string.wetrakr_setup_replace_title,
    savedBody = R.string.wetrakr_setup_saved_body,
    removeBody = R.string.wetrakr_setup_remove_body,
    phonePage = PasteKeyPageStrings(
        title = R.string.wetrakr_setup_value_name,
        intro = R.string.wetrakr_setup_web_intro,
        placeholder = R.string.wetrakr_setup_web_placeholder,
        hint = R.string.wetrakr_setup_web_hint,
        hintBold = null,
        savedBody = R.string.wetrakr_setup_web_saved_body,
        rejectedTitle = R.string.wetrakr_setup_web_rejected_title,
        rejectedBody = R.string.wetrakr_setup_web_rejected_body,
        unreachable = R.string.wetrakr_setup_web_unreachable,
        maxLength = 128
    )
)
