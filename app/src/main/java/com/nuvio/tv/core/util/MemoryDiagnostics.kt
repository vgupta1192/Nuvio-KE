package com.nuvio.tv.core.util

import android.app.ActivityManager
import android.content.ComponentCallbacks2
import android.content.Context
import android.os.Debug
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

/**
 * Memory snapshots for Shield windows (Spec 149 L3). Ported from NuvioTV-Lite
 * `core/diagnostics/MemoryDiagnostics.kt` (hackerslash/NuvioTV-Lite 307606122, GPL-3.0);
 * modified: on in every build (Shield builds are public release builds), throttled per
 * reason instead of globally so scrape end and Play start a second apart both log, and the
 * Debug.getMemoryInfo read moved off the caller's thread, and no `graphics=` figure (its
 * in-process `summary.graphics` read 0 on the Shield, API 30, against ~43 MB in dumpsys).
 * For graphics memory use `dumpsys meminfo com.nuvio.tv.ke`.
 *
 * Logs PSS (total / dalvik / native), Java heap and system available memory at
 * a few named moments: trim events, scrape end, Play start. Figures and event names only,
 * never a title or anything about the user. Filter: `adb logcat -s NuvioMem`.
 */
object MemoryDiagnostics {
    private const val TAG = "NuvioMem"
    private const val MIN_SNAPSHOT_INTERVAL_MS = 2_000L
    private const val BYTES_PER_MB = 1024L * 1024L

    /** Debug.MemoryInfo PSS and its memory stats are in kB. */
    private const val KB_PER_MB = 1024

    @Volatile
    private var appContext: Context? = null
    private val gate = SnapshotGate(MIN_SNAPSHOT_INTERVAL_MS)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    /** Logs a snapshot tagged [reason], at most one per reason every 2 s. Returns at once. */
    fun snapshot(reason: String) {
        val context = appContext ?: return
        if (!gate.tryPass(reason, SystemClock.elapsedRealtime())) return
        // Debug.getMemoryInfo walks the process's smaps: tens of ms, never on the caller.
        scope.launch {
            runCatching { Log.i(TAG, "[$reason] ${readFigures(context)}") }
                .onFailure { Log.w(TAG, "[$reason] snapshot failed: ${it.message}") }
        }
    }

    fun onTrim(level: Int) {
        val name = trimName(level)
        Log.w(TAG, "onTrimMemory level=$level ($name)")
        snapshot("trim_$name")
    }

    private fun readFigures(context: Context): String {
        val mi = Debug.MemoryInfo().also(Debug::getMemoryInfo)
        val rt = Runtime.getRuntime()
        val heapUsedMb = (rt.totalMemory() - rt.freeMemory()) / BYTES_PER_MB
        val heapMaxMb = rt.maxMemory() / BYTES_PER_MB
        val am = context.getSystemService(ActivityManager::class.java)
        val avail = am?.let { ActivityManager.MemoryInfo().also(it::getMemoryInfo) }
        return "totalPss=${mi.totalPss / KB_PER_MB}MB " +
            "dalvik=${mi.dalvikPss / KB_PER_MB}MB native=${mi.nativePss / KB_PER_MB}MB " +
            "heap=$heapUsedMb/${heapMaxMb}MB " +
            "sysAvail=${avail?.let { it.availMem / BYTES_PER_MB } ?: -1}MB " +
            "lowMem=${avail?.lowMemory ?: "n/a"}"
    }

    @Suppress("DEPRECATION") // the RUNNING_* levels are deprecated from API 34 but still sent below it
    internal fun trimName(level: Int): String = when (level) {
        ComponentCallbacks2.TRIM_MEMORY_COMPLETE -> "COMPLETE"
        ComponentCallbacks2.TRIM_MEMORY_MODERATE -> "MODERATE"
        ComponentCallbacks2.TRIM_MEMORY_BACKGROUND -> "BACKGROUND"
        ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN -> "UI_HIDDEN"
        ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL -> "RUNNING_CRITICAL"
        ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW -> "RUNNING_LOW"
        ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE -> "RUNNING_MODERATE"
        else -> "OTHER"
    }

    /** Per-reason rate limit; the reasons are a fixed handful, so the map stays tiny. */
    internal class SnapshotGate(private val intervalMs: Long) {
        private val lastAt = ConcurrentHashMap<String, Long>()

        fun tryPass(reason: String, nowMs: Long): Boolean {
            var passed = false
            lastAt.compute(reason) { _, last ->
                if (last == null || nowMs - last >= intervalMs) {
                    passed = true
                    nowMs
                } else {
                    last
                }
            }
            return passed
        }
    }
}
