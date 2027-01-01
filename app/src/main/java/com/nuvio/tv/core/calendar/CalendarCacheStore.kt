package com.nuvio.tv.core.calendar

import android.content.Context
import android.util.Log
import com.nuvio.tv.data.local.localStoreJson
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.decodeFromStream
import kotlinx.serialization.json.encodeToStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Single owner of the per-profile on-disk JSON cache for [CalendarCacheSnapshot] under
 * `filesDir/calendar/` (Spec 175 D13).
 *
 * Mirrors `com.nuvio.tv.livetv.data.JsonFile`: 64 KiB buffered streaming decode/encode via
 * [localStoreJson], `fd.sync()`, and `.tmp` atomic rename with a `.new` sibling copy+rename
 * fallback so an existing cache file is never truncated mid-copy. Nothing is cached in memory
 * between calls; per-profile reads, writes, deletes, and generation checks are serialized by a
 * per-profile [Mutex] so a profile deletion mid-fetch invalidates any in-flight write.
 */
@Singleton
@OptIn(ExperimentalSerializationApi::class)
class CalendarCacheStore internal constructor(
    private val cacheDir: File,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) {

    @Inject
    constructor(@ApplicationContext context: Context) : this(
        cacheDir = File(context.filesDir, CACHE_DIR_NAME),
        ioDispatcher = Dispatchers.IO
    )

    private val mutexes = ConcurrentHashMap<Int, Mutex>()
    private val generations = ConcurrentHashMap<Int, Long>()

    private fun mutexFor(profileId: Int): Mutex = mutexes.computeIfAbsent(profileId) { Mutex() }

    internal fun fileFor(profileId: Int): File = File(cacheDir, "simkl_calendar_${profileId}.json")

    /**
     * Returns the current invalidation generation for [profileId] (starts at `0` and increments on
     * every [delete]). Callers capture this before a network fetch and pass it to [write].
     */
    suspend fun generation(profileId: Int): Long = mutexFor(profileId).withLock {
        generations[profileId] ?: 0L
    }

    /**
     * Reads and decodes the cached snapshot for [profileId] from disk inside the per-profile lock.
     * Returns `null` when the file is missing or unreadable.
     */
    suspend fun read(profileId: Int): CalendarCacheSnapshot? = withContext(ioDispatcher) {
        mutexFor(profileId).withLock {
            val file = fileFor(profileId)
            if (!file.exists()) return@withLock null
            try {
                file.inputStream().buffered(BUFFER_BYTES).use { stream ->
                    localStoreJson.decodeFromStream(CalendarCacheSnapshot.serializer(), stream)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Unreadable ${file.name}, starting empty: ${e.javaClass.simpleName}")
                null
            }
        }
    }

    /**
     * Atomically writes [snapshot] for [profileId] if and only if [generation] still matches the
     * profile's current generation. Returns `true` when written, or `false` (without writing) when
     * the profile was deleted since [generation] was captured. Throws [IOException] on I/O failure.
     */
    suspend fun write(
        profileId: Int,
        snapshot: CalendarCacheSnapshot,
        generation: Long
    ): Boolean = withContext(ioDispatcher) {
        mutexFor(profileId).withLock {
            val currentGeneration = generations[profileId] ?: 0L
            if (generation != currentGeneration) return@withLock false

            val file = fileFor(profileId)
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, "${file.name}.tmp")
            val newFile = File(file.parentFile, "${file.name}.new")
            try {
                FileOutputStream(tmp).use { out ->
                    val buffered = out.buffered(BUFFER_BYTES)
                    localStoreJson.encodeToStream(CalendarCacheSnapshot.serializer(), snapshot, buffered)
                    buffered.flush()
                    out.fd.sync()
                }
                if (!tmp.renameTo(file)) {
                    // renameTo can fail on some filesystems; copy to a complete sibling first so
                    // the live target is never truncated by a partial copy.
                    tmp.inputStream().buffered(BUFFER_BYTES).use { input ->
                        FileOutputStream(newFile).use { out ->
                            input.copyTo(out, BUFFER_BYTES)
                            out.flush()
                            out.fd.sync()
                        }
                    }
                    if (!newFile.renameTo(file)) {
                        throw IOException("Failed to replace ${file.name}")
                    }
                    tmp.delete()
                }
                true
            } catch (e: Exception) {
                tmp.delete()
                newFile.delete()
                throw e
            }
        }
    }

    /**
     * Bumps the invalidation generation for [profileId] and deletes its cached file plus any
     * `.tmp` and `.new` siblings inside the per-profile lock.
     */
    suspend fun delete(profileId: Int) = withContext(ioDispatcher) {
        mutexFor(profileId).withLock {
            generations[profileId] = (generations[profileId] ?: 0L) + 1L
            val file = fileFor(profileId)
            file.delete()
            File(file.parentFile, "${file.name}.tmp").delete()
            File(file.parentFile, "${file.name}.new").delete()
        }
    }

    internal companion object {
        private const val TAG = "CalendarCacheStore"
        internal const val CACHE_DIR_NAME = "calendar"
        private const val BUFFER_BYTES = 64 * 1024
    }
}
