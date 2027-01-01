@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.nuvio.tv.data.local

import android.content.Context
import android.util.Log
import com.nuvio.tv.core.player.SubtitleCharsetDetector
import com.nuvio.tv.core.player.SubtitleMojibakeSanitizer
import com.nuvio.tv.core.player.parseSidecarTimedCuesRobust
import com.nuvio.tv.domain.model.Subtitle
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Clock
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

sealed interface PhoneSubtitleAddResult {
    data class Added(val subtitle: Subtitle) : PhoneSubtitleAddResult
    /** Over [PhoneSubtitleStore.MAX_BYTES]. */
    data object TooBig : PhoneSubtitleAddResult
    /** Not a name ending in one of [PhoneSubtitleStore.EXTENSIONS]. */
    data object NotASubtitle : PhoneSubtitleAddResult
    /** The name fits, but the player's own reader finds no line in it. */
    data object Unreadable : PhoneSubtitleAddResult
    data object Failed : PhoneSubtitleAddResult
}

/**
 * The subtitle files sent from a phone (Spec 222 X3-09, D8, D10): one per film or episode, for every profile, on this
 * TV only (not synced, not in a backup). The folder is the index: `p<sender>-<sha256 of the video id>-<millis>-<name>`;
 * the newest file of a title is the one that counts. An add writes `.tmp` and renames, then drops the title's older
 * file and, over [MAX_FILES] or [MAX_TOTAL_BYTES], the oldest of all; a crash leaves only a `.tmp` the next add deletes.
 *
 * Files are untrusted: the name is cleaned, and only text the player's own reader finds lines in is kept. It is kept
 * decoded and repaired ([SubtitleMojibakeSanitizer]), as UTF-8, so both engines read the file as it is.
 */
@Singleton
class PhoneSubtitleStore internal constructor(
    private val dir: File,
    private val clock: Clock,
    private val io: CoroutineDispatcher
) {
    @Inject
    constructor(@ApplicationContext context: Context) :
        this(File(context.filesDir, FOLDER), Clock.System, Dispatchers.IO)

    private val mutex = Mutex()

    /** The file sent for [videoId], or null. */
    suspend fun find(videoId: String): Subtitle? = withContext(io) {
        val key = videoKey(videoId)
        stored().filter { it.videoKey == key }.maxByOrNull { it.millis }?.toSubtitle()
    }

    /** Checks and stores [bytes], sent as [fileName] (any path in it is dropped) by [profileId], for [videoId]. */
    suspend fun add(profileId: Int, videoId: String, fileName: String, bytes: ByteArray): PhoneSubtitleAddResult =
        mutex.withLock {
            withContext(io) {
                val name = cleanFileName(fileName, EXTENSIONS) ?: return@withContext PhoneSubtitleAddResult.NotASubtitle
                if (bytes.size > MAX_BYTES) return@withContext PhoneSubtitleAddResult.TooBig
                val text = SubtitleMojibakeSanitizer.sanitize(SubtitleCharsetDetector.decode(bytes)).toString()
                if (!hasLines(text, name)) return@withContext PhoneSubtitleAddResult.Unreadable

                val before = stored()
                // Past every stored file's, so a clock set back cannot leave an older file on top.
                val millis = maxOf(clock.now().toEpochMilliseconds(), (before.maxOfOrNull { it.millis } ?: 0L) + 1)
                val key = videoKey(videoId)
                val stem = "p$profileId-$key-$millis"
                val file = File(dir, "$stem-$name")
                val tmp = File(dir, "$stem$TMP_SUFFIX")
                try {
                    if (!dir.isDirectory && !dir.mkdirs()) throw IOException("no folder")
                    dir.listFiles { leftover -> leftover.name.endsWith(TMP_SUFFIX) }?.forEach { it.delete() }
                    // Synced before the rename, so a power cut cannot leave a renamed but empty file.
                    FileOutputStream(tmp).use { out ->
                        out.write(text.toByteArray())
                        out.fd.sync()
                    }
                    if (!tmp.renameTo(file)) throw IOException("rename failed")
                } catch (e: IOException) {
                    tmp.delete()
                    Log.w(TAG, "Phone subtitle not added: ${e.javaClass.simpleName}")
                    return@withContext PhoneSubtitleAddResult.Failed
                }
                val (replaced, others) = before.partition { it.videoKey == key }
                replaced.forEach { it.file.delete() }
                dropOldest(others, file.length())
                PhoneSubtitleAddResult.Added(StoredFile(file, key, millis, name).toSubtitle())
            }
        }

    /** Drops the oldest of [others] until they and the new file ([newBytes]) are within both limits. */
    private fun dropOldest(others: List<StoredFile>, newBytes: Long) {
        var files = others.size + 1
        var bytes = others.sumOf { it.file.length() } + newBytes
        for (oldest in others.sortedBy { it.millis }) {
            if (files <= MAX_FILES && bytes <= MAX_TOTAL_BYTES) return
            val length = oldest.file.length()
            if (oldest.file.delete()) {
                files--
                bytes -= length
            }
        }
    }

    private fun hasLines(text: String, name: String): Boolean = try {
        parseSidecarTimedCuesRobust(text, name).cues.any { entry -> entry.cues.any { !it.text.isNullOrBlank() } }
    } catch (e: OutOfMemoryError) {
        // A crafted .ass whose lines all overlap grows with the square of its lines: refused here, never played.
        Log.w(TAG, "Phone subtitle too heavy to read")
        false
    }

    private fun stored(): List<StoredFile> = dir.listFiles().orEmpty().mapNotNull { file ->
        val (key, millis, name) = STORED_NAME.matchEntire(file.name)?.destructured ?: return@mapNotNull null
        StoredFile(file, key, millis.toLong(), name)
    }

    private class StoredFile(val file: File, val videoKey: String, val millis: Long, val name: String) {
        /** The url is this file's alone ([millis] is never reused) and keeps its ending, which gives the type. */
        fun toSubtitle() = Subtitle(
            id = "phone",
            url = "phone-subtitle:/$videoKey-$millis.${name.substringAfterLast('.')}",
            lang = "",
            addonName = "",
            addonLogo = null,
            releaseName = name,
            localFile = file.absolutePath
        )
    }

    companion object {
        private const val TAG = "PhoneSubtitleStore"

        /** Under `filesDir`. */
        const val FOLDER = "phone-subtitles"
        val EXTENSIONS = setOf("srt", "vtt", "ass", "ssa")
        const val MAX_BYTES = 5 * 1024 * 1024
        internal const val MAX_FILES = 50
        internal const val MAX_TOTAL_BYTES = 50L * 1024 * 1024
        private const val TMP_SUFFIX = ".tmp"
        private val STORED_NAME =
            Regex("""p\d{1,3}-([0-9a-f]{64})-(\d{1,16})-(.+\.(?:srt|vtt|ass|ssa))""", RegexOption.DOT_MATCHES_ALL)

        private fun videoKey(videoId: String): String =
            MessageDigest.getInstance("SHA-256").digest(videoId.toByteArray()).toHexString()
    }
}

/** Deletes the files profile [profileId] sent; the other profiles' stay. */
internal fun deletePhoneSubtitlesOf(filesDir: File, profileId: Int) {
    File(filesDir, PhoneSubtitleStore.FOLDER).listFiles { file -> file.name.startsWith("p$profileId-") }
        ?.forEach { it.delete() }
}
