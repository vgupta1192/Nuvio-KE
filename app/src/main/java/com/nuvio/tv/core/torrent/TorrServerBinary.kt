package com.nuvio.tv.core.torrent

import android.content.Context
import android.os.Build
import android.util.Log
import com.nuvio.tv.core.util.appLanguageContext
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Manages the TorrServer binary lifecycle.
 * The binary is bundled in jniLibs/ as libtorrserver.so and installed
 * to nativeLibraryDir by the Android package manager.
 */
@Singleton
class TorrServerBinary @Inject constructor(
    @param:ApplicationContext private val context: Context
) {
    companion object {
        private const val TAG = "TorrServerBinary"
        const val HOST = "127.0.0.1"
        /** The port TorrServer is started on when it is free; [serverPort] is the one in use. */
        const val PORT = 8091
        private const val STARTUP_TIMEOUT_MS = 15_000L
        private const val HEALTH_CHECK_INTERVAL_MS = 200L
        private const val STOP_GRACE_MS = 3_000L

        // TorrServer logs each added link (F-9: a magnet or its hash names the content), whole or as a query value.
        private val CONTENT_ID = Regex("""(?i)magnet(?::|%3A)\S*|(?<![0-9a-z])[0-9a-f]{40}(?![0-9a-z])""")

        /** [line] of TorrServer's output as it may be logged: magnets and info hashes hidden. */
        internal fun withoutContentIds(line: String): String = CONTENT_ID.replace(line, "<torrent>")

        private const val SETTINGS_FILE = "settings.json"
        private val LAN_FEATURES = listOf("EnableBonjour", "EnableLPD")

        /**
         * MatriX.152's own defaults (its SetDefaultConfig) that are not zero, for a first start: TorrServer reads
         * a key missing from an existing file as 0 or false. It adds its tracker list itself. Compare them again
         * when the binary is updated (app/libs/README.md).
         */
        private const val FIRST_START_SETTINGS = """{
            "CacheSize": 67108864, "PreloadCache": 50, "ReaderReadAHead": 95, "ConnectionsLimit": 25,
            "RetrackersMode": 1, "TorrentDisconnectTimeout": 30, "ResponsiveMode": true, "ShowFSActiveTorr": true,
            "StoreSettingsInJson": true
        }"""

        /**
         * Spec 221: TorrServer's settings file with its two LAN features off. Since MatriX.152 it announces itself
         * on the home network (Bonjour) and announces each torrent there (local peer discovery) unless told not to;
         * nothing outside the TV uses it (Spec 148 D2). [current] is the file's text, null when there is none; its
         * other settings stay. An unreadable one is replaced, as TorrServer would fall back to its defaults. A file
         * that has both off already comes back as it is.
         */
        internal fun settingsWithLanOff(current: String?): String {
            val root = current?.let { runCatching { JSONObject(it) }.getOrNull() } ?: JSONObject()
            val torrent = root.optJSONObject("BitTorr") ?: JSONObject(FIRST_START_SETTINGS)
            if (current != null && LAN_FEATURES.all { !torrent.optBoolean(it, true) }) return current
            LAN_FEATURES.forEach { torrent.put(it, false) }
            return root.put("BitTorr", torrent).toString(2)
        }

        /**
         * Writes [settingsWithLanOff] into [dir] when the file does not say so already. Before each start, while no
         * TorrServer runs: it reads the file before it opens a socket. A failed write only logs, so playback goes
         * on; the next start tries again.
         */
        internal fun turnOffLanFeatures(dir: File) {
            val file = File(dir, SETTINGS_FILE)
            val tmp = File(dir, "$SETTINGS_FILE.tmp")
            try {
                val current = if (file.exists()) file.readText() else null
                val wanted = settingsWithLanOff(current)
                if (wanted == current) return
                tmp.writeText(wanted)
                if (!tmp.renameTo(file)) throw IOException("rename failed")
            } catch (e: IOException) {
                tmp.delete()
                Log.w(TAG, "TorrServer's LAN features not turned off this start", e)
            }
        }

        /**
         * Spec 148: [preferred] when TorrServer can listen on it at [HOST] (another app holding it
         * there or on all interfaces aborts TorrServer; one holding only the LAN address does not),
         * else a free port from the OS. Probed and released before TorrServer binds: a port taken
         * in between still fails that start as before.
         */
        internal fun pickPort(preferred: Int): Int =
            if (canListen(preferred)) preferred else listenOnLoopback(0) { it.localPort }

        private fun canListen(port: Int): Boolean = try {
            listenOnLoopback(port) { }
            true
        } catch (_: IOException) {
            false
        }

        // Bound as TorrServer's own check and listener (--ip HOST: net.Listen("tcp", HOST:port),
        // SO_REUSEADDR set by Go).
        private inline fun <T> listenOnLoopback(port: Int, use: (ServerSocket) -> T): T =
            ServerSocket().use {
                it.reuseAddress = true
                it.bind(InetSocketAddress(InetAddress.getByName(HOST), port))
                use(it)
            }
    }

    // Spec 148: the port of the TorrServer this app started last; set by start() (serialized by
    // TorrentService's start mutex), read by every request. Kept after stop() so the next start
    // finds a server still answering there.
    @Volatile
    private var port: Int = PORT

    /** The port TorrServer listens on: [PORT], or a free port when [PORT] was taken at start. */
    val serverPort: Int get() = port

    // Written by start()/stop() on different IO threads.
    @Volatile
    private var process: Process? = null

    /**
     * The one client for the local TorrServer, shared with TorrServerApi (one connection pool).
     * No custom Dns: [baseUrl] is an IP literal, which OkHttp connects to without a lookup.
     */
    internal val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    // Short timeouts for health checks and /shutdown; shares httpClient's pool.
    private val healthClient = httpClient.newBuilder()
        .connectTimeout(2, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .build()

    val baseUrl: String get() = "http://$HOST:$port"

    private val binaryFile: File
        get() = File(context.applicationInfo.nativeLibraryDir, "libtorrserver.so")

    private val configDir: File
        get() = File(context.filesDir, "torrserver").also { it.mkdirs() }

    val isBinaryAvailable: Boolean
        get() = binaryFile.exists()

    /**
     * TorrServer answers /echo with its version ("MatriX.152"); Spec 148: requiring it keeps another
     * app's HTTP server on the port from passing as ours.
     */
    fun isRunning(): Boolean {
        return try {
            val request = Request.Builder().url("$baseUrl/echo").build()
            healthClient.newCall(request).execute().use {
                it.isSuccessful && it.body.string().startsWith("MatriX")
            }
        } catch (e: Exception) {
            false
        }
    }

    suspend fun start() = withContext(Dispatchers.IO) {
        if (isRunning()) {
            Log.d(TAG, "TorrServer already running")
            return@withContext
        }

        // Kill any orphaned TorrServer process that may be holding the port
        // (e.g., from a previous app session that was force-killed).
        killOrphanedProcess()

        if (!isBinaryAvailable) {
            throw TorrentException(context.appLanguageContext().getString(com.nuvio.tv.R.string.torrent_error_binary_missing, binaryFile.absolutePath))
        }

        if (!binaryFile.canExecute()) {
            binaryFile.setExecutable(true)
        }

        // Spec 148 (F26): on the Shield another app holds 8091 after a reboot.
        val chosen = pickPort(PORT)
        if (chosen != PORT) Log.w(TAG, "Port $PORT in use; starting TorrServer on $chosen")
        port = chosen
        turnOffLanFeatures(configDir)

        val pb = ProcessBuilder(
            binaryFile.absolutePath,
            // Spec 148 D2: loopback only; nothing off the device uses TorrServer.
            "--ip", HOST,
            "--port", chosen.toString(),
            "--path", configDir.absolutePath
        )
        pb.directory(configDir)
        pb.redirectErrorStream(true)

        Log.d(TAG, "Starting TorrServer on port $chosen from ${binaryFile.absolutePath}")
        val proc = pb.start()
        process = proc

        // Read stdout in daemon thread for debugging
        Thread {
            try {
                proc.inputStream.bufferedReader().forEachLine { line ->
                    Log.d(TAG, "[server] ${withoutContentIds(line)}")
                }
            } catch (_: Exception) {}
        }.apply {
            isDaemon = true
            start()
        }

        // Wait for health check — also detect early process death so we
        // don't spin for 15s if the binary crashed on launch.
        val deadline = System.currentTimeMillis() + STARTUP_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            if (isRunning()) {
                Log.d(TAG, "TorrServer started successfully")
                return@withContext
            }
            // The local proc: a concurrent stop() may null the field mid-loop.
            if (!isProcessAlive(proc)) {
                val exitCode = runCatching { proc.exitValue() }.getOrDefault(-1)
                if (process === proc) process = null
                throw TorrentException(context.appLanguageContext().getString(com.nuvio.tv.R.string.torrent_error_process_died, exitCode))
            }
            delay(HEALTH_CHECK_INTERVAL_MS)
        }

        stop()
        throw TorrentException(context.appLanguageContext().getString(com.nuvio.tv.R.string.torrent_error_start_timeout, (STARTUP_TIMEOUT_MS / 1000).toInt()))
    }

    private suspend fun killOrphanedProcess() {
        try {
            // Try graceful shutdown in case an old instance is still responding
            val request = Request.Builder().url("$baseUrl/shutdown").build()
            healthClient.newCall(request).execute().close()
            delay(1000)
            Log.d(TAG, "Shut down orphaned TorrServer instance")
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // No orphan responding — nothing to do
        }
    }

    /**
     * Graceful /shutdown, then waits up to [STOP_GRACE_MS] for our process to exit and
     * force-kills it if it has not (also when the wait is cancelled).
     */
    suspend fun stop(): Unit = withContext(Dispatchers.IO) {
        val proc = process
        process = null
        try {
            val request = Request.Builder().url("$baseUrl/shutdown").build()
            healthClient.newCall(request).execute().close()
        } catch (_: Exception) {}

        if (proc != null) {
            try {
                val deadline = System.currentTimeMillis() + STOP_GRACE_MS
                while (isProcessAlive(proc) && System.currentTimeMillis() < deadline) {
                    delay(HEALTH_CHECK_INTERVAL_MS)
                }
            } finally {
                // Spec 107: destroyForcibly is API 26 (NoSuchMethodError on Fire OS 6 / API 25); destroy() there.
                if (isProcessAlive(proc)) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) proc.destroyForcibly() else proc.destroy()
                }
            }
        }
        Log.d(TAG, "TorrServer stopped")
    }

    private fun isProcessAlive(proc: Process?): Boolean {
        if (proc == null) return false
        return try {
            proc.exitValue()
            false
        } catch (_: IllegalThreadStateException) {
            true
        } catch (_: Exception) {
            false
        }
    }
}
