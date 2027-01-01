package com.nuvio.tv.livetv.data

import android.content.Context
import com.nuvio.tv.core.player.AspectMode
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

/** [modes]: channel key to [AspectMode] name. */
@Serializable
internal data class AspectFile(val version: Int = 1, val modes: Map<String, String> = emptyMap())

/**
 * The picture shape chosen for a channel (Spec 225 D5), one for the whole TV, by channel key, in
 * `filesDir/livetv/aspect.json`. A channel without one shows as Fit ([AspectMode.ORIGINAL]), which is never stored;
 * a name this build does not know reads as Fit too.
 */
@Singleton
class LiveAspectStore internal constructor(dir: File, private val io: CoroutineDispatcher) {

    @Inject
    constructor(@ApplicationContext context: Context) : this(File(context.filesDir, "livetv"), Dispatchers.IO)

    private val file = JsonFile(File(dir, "aspect.json"), AspectFile.serializer())
    private val mutex = Mutex()
    private var loaded = false

    private val _modes = MutableStateFlow<Map<String, AspectMode>>(emptyMap())
    val modes: StateFlow<Map<String, AspectMode>> = _modes.asStateFlow()

    suspend fun load() = withContext(io) { mutex.withLock { ensureLoaded() } }

    /** Shows channel [key] as [mode] from now on; false (nothing changed) when the file cannot be written. */
    suspend fun set(key: String, mode: AspectMode): Boolean = withContext(io) {
        mutex.withLock {
            ensureLoaded()
            val updated = if (mode == AspectMode.ORIGINAL) _modes.value - key else _modes.value + (key to mode)
            if (updated == _modes.value) return@withLock true
            try {
                file.write(AspectFile(modes = updated.mapValues { it.value.name }))
            } catch (_: IOException) {
                return@withLock false
            }
            _modes.value = updated
            true
        }
    }

    private fun ensureLoaded() {
        if (loaded) return
        val names = AspectMode.entries.associateBy { it.name }
        _modes.value = file.read()?.modes.orEmpty().mapNotNull { (key, name) -> names[name]?.let { key to it } }.toMap()
        loaded = true
    }
}
