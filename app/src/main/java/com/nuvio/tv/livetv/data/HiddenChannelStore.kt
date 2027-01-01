package com.nuvio.tv.livetv.data

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import java.io.File
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

@Serializable
internal data class HiddenFile(val version: Int = 1, val keys: Set<String> = emptySet()) {
    /** Keys saved by 1.4.0 or older could hold a stream address ([addressFreeKey]). */
    fun addressFree(): HiddenFile {
        val hash = AddressHash()
        return copy(keys = keys.mapTo(LinkedHashSet()) { addressFreeKey(it, hash) })
    }
}

/**
 * Channels the household hid (D16 "Hide channel"; unhidden from Sources > Hidden channels), by
 * channel key, in `filesDir/livetv/hidden.json`: a small store of its own so hiding never
 * rewrites the channel cache (D11).
 */
@Singleton
class HiddenChannelStore internal constructor(dir: File, private val io: CoroutineDispatcher) {

    @Inject
    constructor(@ApplicationContext context: Context) : this(File(context.filesDir, "livetv"), Dispatchers.IO)

    private val path = File(dir, "hidden.json")
    private val file = JsonFile(path, HiddenFile.serializer())
    private val mutex = Mutex()
    private var loaded = false

    /** As `SourceStore.unreadable`: the file was there at load but could not be read, so [keys] is empty until a write. */
    @Volatile var unreadable = false
        private set

    private val _keys = MutableStateFlow<Set<String>>(emptySet())
    val keys: StateFlow<Set<String>> = _keys.asStateFlow()

    suspend fun load() = withContext(io) { mutex.withLock { ensureLoaded() } }

    /** Hides or unhides channel [key]; false (nothing changed) when the file cannot be written. */
    suspend fun setHidden(key: String, hidden: Boolean): Boolean = withContext(io) {
        mutex.withLock {
            ensureLoaded()
            val updated = if (hidden) _keys.value + key else _keys.value - key
            if (updated == _keys.value) return@withLock true
            try {
                file.write(HiddenFile(keys = updated))
            } catch (_: IOException) {
                return@withLock false
            }
            unreadable = false
            _keys.value = updated
            true
        }
    }

    private fun ensureLoaded() {
        if (loaded) return
        val stored = file.read()
        unreadable = stored == null && path.exists()
        _keys.value = stored?.addressFree()?.keys.orEmpty()
        loaded = true
    }
}
