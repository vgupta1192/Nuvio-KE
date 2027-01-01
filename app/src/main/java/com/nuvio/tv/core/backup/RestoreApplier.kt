package com.nuvio.tv.core.backup

import android.content.Context
import android.util.Log
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.stringPreferencesKey
import com.nuvio.tv.BuildConfig
import com.nuvio.tv.core.tracking.deleteTrackerSyncFiles
import com.nuvio.tv.data.local.ArtworkPickStore
import com.nuvio.tv.data.local.ContinueWatchingEnrichmentCache
import com.nuvio.tv.data.local.MyPhotoGroup
import com.nuvio.tv.data.local.MyPhotosStore
import com.nuvio.tv.data.local.ProfileJson
import com.nuvio.tv.domain.artwork.photoIds
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import java.io.File
import java.io.IOException
import kotlin.time.Clock

/**
 * Spec 101 R6: writes a staged restore as files before `super.onCreate()` in NuvioApplication, where Hilt
 * injects and the first store opens, so no DataStore has a file open and no store class needs an import
 * method. Matching (R1) runs again here from the profile list then on disk. A run is counted in the marker
 * before it starts; a run cut off by a kill repeats (it writes the same files from the same staging), and
 * after [MAX_ATTEMPTS] runs, or on any exception, the staging is dropped with a notice pointing to the
 * pre-restore copy. Never throws an Exception: a restore must not stop the app from starting.
 */
internal class RestoreApplier(
    private val filesDir: File,
    private val sharedPrefs: SharedPrefsFiles,
    private val accountPrefsName: String,
    private val versionCode: Int,
    private val clock: Clock,
) {
    private val dirs = RestoreDirs(filesDir)

    /** Blocking. Without a staged restore this is one file check. */
    fun applyIfStaged() {
        if (!dirs.marker.exists()) {
            // A staging cut off before its marker: never complete, never applied.
            if (dirs.staged.exists()) dirs.discardStaging()
            return
        }
        try {
            runBlocking { run() }
        } catch (e: Exception) {
            // Something outside apply() failed (it catches its own): drop the staging rather than retry it.
            Log.w(TAG, "restore not run: ${e.javaClass.simpleName}")
            dirs.discardStaging()
        }
    }

    private suspend fun run() {
        val marker = try {
            PrefsFiles.read(dirs.marker)?.let(RestoreMarker::of)
        } catch (_: IOException) {
            null
        } ?: return finish(RestoreNotice.StoppedPartWay)
        val now = clock.now().toEpochMilliseconds()
        // After a cut-off run, any refusal leaves a part-way restore behind.
        val refused = if (marker.attempts > 0) RestoreNotice.StoppedPartWay else null
        when {
            marker.attempts >= MAX_ATTEMPTS -> return finish(RestoreNotice.StoppedPartWay)
            marker.versionCode != versionCode || marker.createdAtMs > now || now - marker.createdAtMs > MAX_AGE_MS ->
                return finish(refused ?: RestoreNotice.Discarded)
            BackupAccountCheck.isSignedOut(filesDir, sharedPrefs.read(accountPrefsName)) != marker.signedOut ->
                return finish(refused ?: RestoreNotice.AccountChanged)
        }
        try {
            PrefsFiles.write(dirs.marker, marker.copy(attempts = marker.attempts + 1).toPreferences())
        } catch (_: IOException) {
            // Uncounted, a run could repeat forever: do not start one.
            return finish(refused ?: RestoreNotice.Discarded)
        }
        val notice = try {
            apply(marker)
        } catch (e: Exception) {
            Log.w(TAG, "restore stopped: ${e.javaClass.simpleName}")
            RestoreNotice.StoppedPartWay
        }
        finish(notice)
    }

    /**
     * The notice first, then the staging (marker first): a kill in between reruns an idempotent apply.
     * Then the temp files a killed run may have left beside its targets (all within two folder levels).
     */
    private suspend fun finish(notice: RestoreNotice) {
        try {
            PrefsFiles.write(dirs.notice, notice.toPreferences())
        } catch (e: IOException) {
            Log.w(TAG, "restore notice not saved: ${e.javaClass.simpleName}")
        }
        dirs.discardStaging()
        filesDir.walkTopDown().maxDepth(2).filter { it.isFile && it.name.endsWith(RESTORE_TMP) }.forEach { it.delete() }
    }

    private suspend fun apply(marker: RestoreMarker): RestoreNotice {
        val matching = ProfileMatching.of(marker.profiles, tvProfiles())
        for (match in matching.matches) {
            if (!dirs.stagedProfile(match.backupId).isDirectory) continue
            val limits = TvLimits.read(filesDir, match.tvId)
            for (store in BackupCatalog.stores) {
                if (!store.perProfile || !store.restores(marker.signedOut)) continue
                if (match.addonsDiffer && store.id == BackupCatalog.ADDON_STORE) continue
                val staged = dirs.stagedProfileStore(match.backupId, store)
                if (!staged.isFile) continue
                val keep = if (match.addonsDiffer && store.id == BackupCatalog.LAYOUT_STORE) {
                    BackupCatalog.excludedKeys + BackupCatalog.addonOwnedLayoutKeys
                } else {
                    BackupCatalog.excludedKeys
                }
                // Before the sign-ins change (Spec 201 L14-02): a run stopped in between must not leave the new account
                // on the old one's data. The next sync pulls everything once.
                if (store.id == BackupCatalog.TRACKING_STORE) dropTrackerData(match.tvId)
                val target = File(filesDir, store.dataStorePath(match.tvId))
                val incoming = limits.admit(store.id, readStaged(staged))
                if (incoming == null) keepDataStore(target) else replaceDataStore(incoming, target, keep)
            }
            deleteDerivedCaches(match.tvId)
        }
        for (store in BackupCatalog.stores) {
            if (store.perProfile || store.kind == StoreKind.PHOTOS) continue
            val staged = dirs.stagedTvStore(store)
            if (!staged.isFile) continue
            when (store.kind) {
                StoreKind.DATASTORE -> replaceDataStore(readStaged(staged), File(filesDir, store.dataStorePath()), BackupCatalog.excludedKeys)
                StoreKind.SHARED_PREFS -> replaceSharedPrefs(staged, store.id)
                StoreKind.TEXT_FILE -> copyAtomically(staged, File(filesDir, store.id))
                StoreKind.PROFILE_DATASTORE, StoreKind.PHOTOS -> Unit
            }
        }
        val skipped = matching.skipped.filter { dirs.stagedProfile(it.backupId).isDirectory }.map { it.name }
        val photosSkipped = addPhotos(photosOfRestoredPosters(matching))
        return RestoreNotice.Done(skipped, photosSkipped[MyPhotoGroup.Profile] ?: 0, photosSkipped[MyPhotoGroup.Poster] ?: 0)
    }

    private suspend fun readStaged(file: File): Preferences = PrefsFiles.read(file) ?: throw IOException("staged file missing")

    /**
     * A store [TvLimits] leaves as it is. Its shadow copy goes when the store itself reads: a run cut off between
     * writing a limit and deleting the old copy would leave one without it. When only the copy reads, it is the limit.
     */
    private suspend fun keepDataStore(target: File) {
        if (readOrNull(target) != null) deleteShadowCopy(target)
    }

    /** R4: the backup's copy, keeping the target's [keep] keys except [BackupCatalog.droppedOnRestore]; then the shadow copies that could resurrect the old one. */
    private suspend fun replaceDataStore(incoming: Preferences, target: File, keep: Set<String>) {
        // A damaged target keeps the keys of its shadow copy, as the app would have recovered it; with
        // neither readable it is replaced without them ([8:m]).
        val current = readOrNull(target) ?: readOrNull(File(target.path + ".bak"))
        PrefsFiles.write(target, withKeptKeys(incoming, current, keep, BackupCatalog.droppedOnRestore))
        deleteShadowCopy(target)
    }

    /** What the app drops when a Simkl or MDBList sign-in changes: the synced files, and the ratings Nuvio sent to Simkl. */
    private suspend fun dropTrackerData(tvId: Int) {
        if (!deleteTrackerSyncFiles(filesDir, tvId, weTrakr = false)) throw IOException("tracker files not deleted")
        val scout = File(filesDir, profileDataStorePath(BackupCatalog.SCOUT_STORE, tvId))
        val current = readOrNull(scout) ?: readOrNull(File(scout.path + ".bak")) ?: return
        val sent = stringPreferencesKey(BackupCatalog.SIMKL_SENT)
        if (sent !in current) return
        PrefsFiles.write(scout, current.toMutablePreferences().apply { remove(sent) })
        deleteShadowCopy(scout)
    }

    /** ProfileDataStoreFactory's shadow copy of [store] and its temp (R6, [7:m]). */
    private fun deleteShadowCopy(store: File) {
        File(store.path + ".bak").delete()
        File(store.path + ".bak.tmp").delete()
    }

    private suspend fun readOrNull(file: File): Preferences? =
        try {
            PrefsFiles.read(file)
        } catch (_: IOException) {
            null
        }

    /** SharedPreferences through their own API: nothing has the file loaded yet, and commit() syncs it. */
    private suspend fun replaceSharedPrefs(staged: File, name: String) {
        val incoming = readStaged(staged)
        val current = sharedPrefs.read(name)
        val values = LinkedHashMap<String, Any>()
        for ((key, value) in incoming.asMap()) if (key.name !in BackupCatalog.excludedKeys) values[key.name] = value
        for ((key, value) in current) if (key in BackupCatalog.excludedKeys && value != null) values[key] = value
        sharedPrefs.replace(name, values)
    }

    /** The derived caches of a restored profile (R4 [7:m]); the app rebuilds them. */
    private fun deleteDerivedCaches(tvId: Int) {
        ContinueWatchingEnrichmentCache.nextUpCacheFile(filesDir, tvId).delete()
        ContinueWatchingEnrichmentCache.inProgressCacheFile(filesDir, tvId).delete()
        val watched = File(filesDir, profileDataStorePath(WATCHED_SERIES, tvId))
        watched.delete()
        File(watched.path + ".bak").delete()
    }

    private suspend fun photosOfRestoredPosters(matching: ProfileMatching): Set<String> {
        val store = checkNotNull(BackupCatalog.store(ArtworkPickStore.FEATURE))
        return matching.matches.flatMapTo(HashSet()) { match ->
            readOrNull(dirs.stagedProfileStore(match.backupId, store))?.let { ArtworkPickStore.decode(it).photoIds() }.orEmpty()
        }
    }

    /**
     * R4 [7:m]: added by name, never deleted, none past its group's cap; returns how many of each group did not fit.
     * Those in [used] (ids) come first, so a restored poster does not lose its photo to one nothing uses (Spec 212 H8).
     */
    private fun addPhotos(used: Set<String>): Map<MyPhotoGroup, Int> {
        val staged = dirs.stagedPhotos.listFiles().orEmpty().filter { it.isFile && BackupCatalog.isPhotoName(it.name) }
        if (staged.isEmpty()) return emptyMap()
        // A literal, not BackupCatalog.MY_PHOTOS: the catalog guard cannot resolve another file's constant.
        val gallery = File(filesDir, "my_photos")
        val present = gallery.listFiles().orEmpty().filter { it.isFile && BackupCatalog.isPhotoName(it.name) }.mapTo(HashSet()) { it.name }
        val skipped = HashMap<MyPhotoGroup, Int>()
        for (photo in staged.sortedWith(compareByDescending<File> { it.nameWithoutExtension in used }.thenBy { it.name })) {
            if (photo.name in present) continue
            val group = BackupCatalog.photoKind(photo.name)?.group ?: continue
            if (present.count { BackupCatalog.photoKind(it)?.group == group } >= MyPhotosStore.CAP) {
                skipped.merge(group, 1, Int::plus)
                continue
            }
            copyAtomically(photo, File(gallery, photo.name))
            present += photo.name
        }
        return skipped
    }

    private fun copyAtomically(source: File, target: File) {
        writeAtomically(target) { out -> source.inputStream().use { it.copyTo(out) } }
    }

    /**
     * The TV's profiles as ProfileDataStore reads them: its list, with the primary added when missing, or
     * the primary alone when the list is absent or unreadable. A damaged file is read from its shadow copy, as
     * the app would recover it.
     */
    private suspend fun tvProfiles(): List<BackupProfile> {
        val file = File(File(filesDir, "datastore"), "profile_settings.preferences_pb")
        val prefs = try {
            PrefsFiles.read(file)
        } catch (_: IOException) {
            readOrNull(File(file.path + ".bak"))
        }
        val json = prefs?.get(PROFILES_JSON)
        val listed = try {
            json?.takeIf { it.isNotBlank() }?.let { backupJson.decodeFromString(ListSerializer(ProfileJson.serializer()), it) }.orEmpty()
        } catch (_: SerializationException) {
            emptyList()
        } catch (_: IllegalArgumentException) {
            emptyList()
        }
        val profiles = listed.filter { it.id in 1..BackupLimits.MAX_PROFILES }.distinctBy { it.id }
            .map { BackupProfile(it.id, it.name, it.usesPrimaryAddons) }
        return if (profiles.any { it.id == 1 }) profiles else listOf(BackupProfile(1, "", usesPrimaryAddons = false)) + profiles
    }

    companion object {
        private const val TAG = "RestoreApplier"
        const val MAX_ATTEMPTS = 2
        /** R6: a staging older than this is discarded (it was confirmed, then the TV sat). */
        const val MAX_AGE_MS = 10L * 60 * 1000
        private const val WATCHED_SERIES = "watched_series_cache"
        private val PROFILES_JSON = stringPreferencesKey("profiles_json")

        /** The one call in NuvioApplication.onCreate, before super.onCreate(). */
        fun applyIfStaged(context: Context) {
            RestoreApplier(
                context.filesDir,
                // Named: the catalog guard reads a capitalised name after `filesDir,` as a store constant.
                sharedPrefs = ContextSharedPrefsFiles(context),
                BackupAccountCheck.accountPrefsName(context),
                BuildConfig.VERSION_CODE,
                Clock.System,
            ).applyIfStaged()
        }
    }
}
