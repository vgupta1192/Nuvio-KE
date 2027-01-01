package com.nuvio.tv.core.builtinsources.usenet

import android.app.Activity
import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.util.Base64
import com.nuvio.tv.core.builtinsources.BuiltInSourceFlags
import com.nuvio.tv.core.player.MemoryBudget
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.KeyStore
import java.security.SecureRandom
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import javax.inject.Singleton
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * Where a running engine answers: loopback only, every control request carrying [token] as a bearer. [lowMemory]: the
 * engine was started with the low-memory budget, so its sessions use the low-memory profile too (F5, D8).
 */
class UsenetEngineEndpoint(val port: Int, val token: String, val lowMemory: Boolean = false) {
    val baseUrl: String get() = "http://127.0.0.1:$port"
    override fun toString(): String = "UsenetEngineEndpoint(port=$port, lowMemory=$lowMemory)"
}

/** Why the engine did not start: a category only (U3 words it for the user). */
class UsenetEngineException(val reason: Reason) : IOException("Usenet engine: $reason") {
    enum class Reason { DISABLED, MISSING, START_FAILED, BACKGROUND }
}

/** What starting the engine needs from Android; a seam so unit tests run a fake process. */
internal interface UsenetEngineHost {
    /** The installed engine, or null when this APK carries none (an ABI without a pinned build). */
    fun binary(): File?

    fun spawn(binary: File): Process

    /** Android's trusted CAs as PEM: Go cannot find the APEX trust store on every Android version. */
    fun caCertificates(): List<String>

    /** The low-memory budget (F5, D8): under the 2 GB rung; else balanced. */
    fun lowMemory(): Boolean

    fun nzbCacheDir(): File

    /**
     * Calls [onChange] (main thread) each time the app enters (true) or leaves (false) the foreground; registered once.
     * Also reports an app already out at registration (on the starting thread, under the engine's lock).
     */
    fun watchForeground(onChange: (foreground: Boolean) -> Unit)
}

/**
 * Spec 163 U1 (NM `UsenetSidecar.start`/`stopLocked`): the gated launcher of the Usenet engine, a PIE executable the APK
 * carries as `libnuvio_usenet.so` and execs as a child of the app (F3); it is never loaded into the app (Z2). Nothing
 * starts it while the profile's Usenet is off (Z1), building this starts nothing (Z4: no `init`, no scope), and turning
 * Usenet off or leaving the app stops it (Z11; F5 cleanup: gone <= 3 s after Home, a playing session included: the player
 * opens again on its return, U3c). The bootstrap travels on stdin and stdin stays open: when the app dies the pipe closes
 * and the engine exits on its own. The engine's stderr is read and dropped, so nothing it prints reaches logcat or a
 * report (F6). [UsenetSessions] (U3b) is its one user: it runs the engine only while a session is open or opening and
 * stops it when the last one goes.
 *
 * One lock guards the child: starts and stops are blocking (a 15 s readiness wait, a 2 s exit wait), so they run on
 * [io] and on a stop thread, never on the main thread.
 */
@Singleton
class UsenetEngine internal constructor(
    private val usenetEnabled: suspend (profileId: Int) -> Boolean,
    private val host: UsenetEngineHost,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val readyTimeoutMs: Long = READY_TIMEOUT_MS,
    private val exitGraceMs: Long = EXIT_GRACE_MS,
) {
    @Inject
    constructor(flags: BuiltInSourceFlags, @ApplicationContext context: Context) :
        this(flags::usenetEnabled, AndroidUsenetEngineHost(context))

    /** [owner]: the profile of the latest start, whose Usenet switch stops this child (written under [lock]). */
    private class Child(val process: Process, val endpoint: UsenetEngineEndpoint, var owner: Int)

    private val lock = Any()

    /** Written under [lock]; read without it by [isRunning], which must not wait out a 15 s start. */
    @Volatile private var child: Child? = null

    /**
     * Bumped by every stop: a start that read the flag before a stop must not spawn after it. One counter for every
     * profile: a start racing another profile's switch-off is refused too (one profile uses the TV at a time).
     */
    private val stops = AtomicInteger()

    /** False once the app left the foreground: a queued background stop runs only if it still is (no new start lost). */
    @Volatile private var foreground = true
    private val watching = AtomicBoolean()

    /**
     * Starts the engine for [profileId] or returns the one already running. Throws [UsenetEngineException]: DISABLED when
     * the profile's Usenet is off (or turned off meanwhile), MISSING without a binary, START_FAILED when it did not come
     * up in time, BACKGROUND when the app is out of the foreground (F5: no engine there; a background stop that ran
     * before this start found nothing to stop).
     */
    suspend fun start(profileId: Int): UsenetEngineEndpoint {
        val stopsBefore = stops.get()
        if (!usenetEnabled(profileId)) throw UsenetEngineException(UsenetEngineException.Reason.DISABLED)
        return withContext(io) {
            synchronized(lock) {
                if (stops.get() != stopsBefore) throw UsenetEngineException(UsenetEngineException.Reason.DISABLED)
                if (!foreground) throw UsenetEngineException(UsenetEngineException.Reason.BACKGROUND)
                child?.let {
                    if (isAlive(it.process)) {
                        it.owner = profileId
                        return@withContext it.endpoint
                    }
                }
                stopLocked()
                startLocked(profileId).also {
                    // The first start's registration may just have found the app out.
                    if (!foreground) {
                        stopLocked()
                        throw UsenetEngineException(UsenetEngineException.Reason.BACKGROUND)
                    }
                }
            }
        }
    }

    /**
     * Stops the engine if it runs: [ownerProfileId] null = whoever started it (logins cleared, the last session gone),
     * else only when that profile started it last (its Usenet turned off). Waits for a start in progress (at most its
     * readiness deadline), then at most [exitGraceMs] for the exit. Not cancellable: a caller leaving mid-stop (Back right
     * after the switch) must not leave the engine running with Usenet off.
     */
    suspend fun stop(ownerProfileId: Int? = null) {
        stops.incrementAndGet()
        withContext(io + NonCancellable) {
            synchronized(lock) { if (ownerProfileId == null || child?.owner == ownerProfileId) stopLocked() }
        }
    }

    /**
     * Stops the engine on a thread of its own (the caller may be the main thread, which never waits on [lock]) if [idle]
     * still holds once the lock is free: a session opened meanwhile keeps it. [idle] runs under [lock].
     */
    fun stopWhenIdle(idle: () -> Boolean) {
        daemon("usenet-engine-stop") { synchronized(lock) { if (idle()) stopLocked() } }
    }

    /** Whether a child is running now (U3, tests). */
    fun isRunning(): Boolean = child?.let { isAlive(it.process) } == true

    private fun startLocked(profileId: Int): UsenetEngineEndpoint {
        val binary = host.binary() ?: throw UsenetEngineException(UsenetEngineException.Reason.MISSING)
        if (watching.compareAndSet(false, true)) host.watchForeground(::onForegroundChange)
        val token = newToken()
        val lowMemory = host.lowMemory()
        val bootstrap = buildJsonObject {
            put("token", token)
            put("certificates", JsonArray(host.caCertificates().map(::JsonPrimitive)))
            put("memoryMiB", if (lowMemory) LOW_MEMORY_MIB else BALANCED_MIB)
            put("nzbCacheDir", host.nzbCacheDir().absolutePath)
        }
        val process = try {
            host.spawn(binary)
        } catch (_: IOException) {
            throw UsenetEngineException(UsenetEngineException.Reason.START_FAILED)
        }
        daemon("usenet-engine-stderr") { drainQuietly(process.errorStream) }
        val port = try {
            // The CA list outgrows a pipe buffer, so the write blocks until the engine reads it: the deadline covers it.
            val ready = FutureTask {
                process.outputStream.write((bootstrap.toString() + "\n").toByteArray())
                process.outputStream.flush()
                readReadyPort(process.inputStream).also {
                    // The engine writes nothing after its ready record; drain anyway so stray output can't block it.
                    daemon("usenet-engine-stdout") { drainQuietly(process.inputStream) }
                }
            }
            daemon("usenet-engine-ready") { ready.run() }
            ready.get(readyTimeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: Exception) {
            kill(process)
            if (e is InterruptedException) Thread.currentThread().interrupt()
            throw UsenetEngineException(UsenetEngineException.Reason.START_FAILED)
        }
        return UsenetEngineEndpoint(port, token, lowMemory).also { child = Child(process, it, profileId) }
    }

    private fun stopLocked() {
        val running = child ?: return
        child = null
        end(running.process)
    }

    /**
     * A started engine (its bootstrap fully written, so closing stdin can't wait on a blocked write): closing stdin asks
     * it to exit; past [exitGraceMs] it is killed (Android's destroy is SIGKILL).
     */
    private fun end(process: Process) {
        runCatching { process.outputStream.close() }
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(exitGraceMs)
        try {
            while (isAlive(process) && System.nanoTime() < deadline) Thread.sleep(POLL_MS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        kill(process)
    }

    /**
     * Kills first: a start that failed may have its bootstrap write blocked on a full pipe, holding the stdin stream's
     * monitor, and closing stdin before the kill would wait on that write forever. The kill fails the write.
     */
    private fun kill(process: Process) {
        if (isAlive(process)) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) process.destroyForcibly() else process.destroy()
        }
        runCatching { process.outputStream.close() }
        runCatching { process.inputStream.close() }
        runCatching { process.errorStream.close() }
    }

    /**
     * The app left the foreground (main thread, which never waits on [lock]): stop on a thread of its own, unless the
     * app is back by the time the lock is free. A start still running when the app left is stopped after it.
     */
    private fun onForegroundChange(isForeground: Boolean) {
        foreground = isForeground
        if (isForeground) return
        daemon("usenet-engine-stop") { synchronized(lock) { if (!foreground) stopLocked() } }
    }

    internal companion object {
        /** The engine's Go memory limits (F5): low-memory and balanced. */
        const val LOW_MEMORY_MIB = 96
        const val BALANCED_MIB = 144
        const val READY_TIMEOUT_MS = 15_000L
        const val EXIT_GRACE_MS = 2_000L
        private const val POLL_MS = 20L
        private const val READY_LINE_MAX = 256
        private const val PROTOCOL = 1

        /** API 24 has no `Process.isAlive`. */
        fun isAlive(process: Process): Boolean = try {
            process.exitValue()
            false
        } catch (_: IllegalThreadStateException) {
            true
        }

        fun newToken(): String = ByteArray(32).also(SecureRandom()::nextBytes).joinToString("") { "%02x".format(it) }

        /** The engine's one stdout record, `{"protocol":1,"port":N}`; read by bytes so a broken engine can't flood us. */
        fun readReadyPort(input: InputStream): Int {
            val line = StringBuilder()
            while (true) {
                val b = input.read()
                if (b < 0) throw IOException("engine exited before it was ready")
                if (b == '\n'.code) break
                if (line.length >= READY_LINE_MAX) throw IOException("ready record too long")
                line.append(b.toChar())
            }
            val record = Json.parseToJsonElement(line.toString()).jsonObject
            if (record["protocol"]?.jsonPrimitive?.intOrNull != PROTOCOL) throw IOException("unknown engine protocol")
            return record["port"]?.jsonPrimitive?.intOrNull?.takeIf { it in 1..65535 }
                ?: throw IOException("bad engine port")
        }

        /** Reads until the stream ends and keeps nothing. Stopping closes it under the read, which then throws. */
        fun drainQuietly(input: InputStream) {
            try {
                input.use { val bytes = ByteArray(4096); while (it.read(bytes) >= 0) Unit }
            } catch (_: IOException) {
            }
        }

        private fun daemon(name: String, body: () -> Unit) =
            Thread(body, name).apply { isDaemon = true }.start()
    }
}

/** The Android side of [UsenetEngine]; the one place the engine is exec'd (Z2). */
internal class AndroidUsenetEngineHost(private val context: Context) : UsenetEngineHost {
    override fun binary(): File? =
        File(context.applicationInfo.nativeLibraryDir, BINARY_FILE).takeIf { it.isFile && it.canExecute() }

    override fun spawn(binary: File): Process =
        ProcessBuilder(binary.absolutePath)
            // Go returns freed memory with MADV_FREE on Android, so the RSS stays high until the kernel is pressed
            // (F5). GODEBUG is read before main, hence the environment.
            .apply { environment()["GODEBUG"] = "madvdontneed=1" }
            .start()

    override fun caCertificates(): List<String> {
        val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        factory.init(null as KeyStore?)
        val trust = factory.trustManagers.filterIsInstance<X509TrustManager>().first()
        return trust.acceptedIssuers.map { cert ->
            "-----BEGIN CERTIFICATE-----\n" + Base64.encodeToString(cert.encoded, Base64.NO_WRAP) +
                "\n-----END CERTIFICATE-----\n"
        }
    }

    override fun lowMemory(): Boolean = MemoryBudget.isLowRamTier

    override fun nzbCacheDir(): File = File(context.cacheDir, NZB_CACHE_DIR)

    /** KE has one activity: its stop, other than for a configuration change, means the app went to the background. */
    override fun watchForeground(onChange: (foreground: Boolean) -> Unit) {
        (context.applicationContext as Application).registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityStopped(activity: Activity) {
                if (!activity.isChangingConfigurations) onChange(false)
            }

            override fun onActivityStarted(activity: Activity) = onChange(true)
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
        // Registered from a start, which may run while the app is out (no activity started since).
        val state = ActivityManager.RunningAppProcessInfo().also(ActivityManager::getMyMemoryState)
        if (state.importance > ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND) onChange(false)
    }

    companion object {
        const val BINARY_FILE = "libnuvio_usenet.so"
        const val NZB_CACHE_DIR = "usenet-nzb"
    }
}
