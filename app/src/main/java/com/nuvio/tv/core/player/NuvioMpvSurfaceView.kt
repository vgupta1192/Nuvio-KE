package com.nuvio.tv.core.player

import android.content.Context
import android.util.AttributeSet
import android.util.Log
import android.view.SurfaceHolder
import com.nuvio.tv.data.local.MpvHardwareDecodeMode
import com.nuvio.tv.data.local.SubtitleStyleSettings
import `is`.xyz.mpv.BaseMPVView
import `is`.xyz.mpv.MPV
import `is`.xyz.mpv.MPVNode
import `is`.xyz.mpv.Utils
import java.io.File
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import kotlin.math.pow
import kotlin.math.roundToLong

class NuvioMpvSurfaceView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : BaseMPVView(context, attrs) {

    private var initialized = false
    private var hasQueuedInitialMedia = false
    private var lastMediaRequestKey: String? = null
    private var pendingInitialMediaUrl: String? = null
    private var pendingInitialStartOption: String? = null
    private var hasDeferredSurfaceLoad = false
    private var hardwareDecodeMode: MpvHardwareDecodeMode = MpvHardwareDecodeMode.AUTO_SAFE
    /** Spec 132: the user font for the next core (its file and family); null = Roboto. */
    private var nextSubtitleFont: Pair<File, String>? = null
    /** The `sub-font` this core loaded; null = Roboto. */
    private var subtitleFontFamily: String? = null
    private var currentAspectMode: AspectMode = AspectMode.ORIGINAL
    private var pendingAspectRetryCount = 0
    // readChapters() cache (worker only): the list is fixed per load, but the snapshot is read every poll tick.
    private var chapterCacheKey: String? = null
    private var chapterCache: List<PlaybackChapter> = emptyList()

    // Spec 184 D1: every runtime libmpv call goes through [calls]; the main thread reads these (main-only) copies.
    private val calls = MpvCallQueue(MpvWorker.executor)
    /** The core's state as last read on the worker ([refreshState]), with this thread's later seek/pause writes. */
    private var state = MpvPlaybackState()
    // Writes posted, counted on main: a read posted before a later write keeps that write's value (refreshState) or
    // is read again (refreshTrackSnapshot).
    private var seekWrites = 0L
    private var pauseWrites = 0L
    private var trackWrites = 0L
    private var trackSnapshot = MpvTrackSnapshot(emptyList(), emptyList())
    /** Every track's `type` from the last snapshot (the startup watchdog's input). */
    private var trackTypes: List<String> = emptyList()
    private val aspectReapplyRunnable = Runnable {
        applyAspectModeInternal(currentAspectMode, allowRetry = true)
    }
    // Spec 85 D3: this core's failed load (END_FILE reason=error) and whether its playback has
    // started (PLAYBACK_RESTART), written on mpv's event thread and read by the controller. One
    // core per start (initializeMpvPlayer releases a live core first), so per-core slots are enough.
    private val loadFailure = AtomicReference<String?>(null)
    private val playbackRestarted = AtomicBoolean(false)
    // Set by stopPlayback (main thread): this core's file was ended on purpose. Read by the demuxer sizing (worker).
    @Volatile private var stopped = false
    // Runs on mpv's native event thread, holding the observer list's lock that releasePlayer's
    // removeObserver waits on: it must never block or throw.
    private val endFileObserver = object : MPV.EventObserver {
        override fun eventProperty(property: String) = Unit
        override fun eventProperty(property: String, value: Long) = Unit
        override fun eventProperty(property: String, value: Boolean) = Unit
        override fun eventProperty(property: String, value: String) = Unit
        override fun eventProperty(property: String, value: Double) = Unit
        override fun eventProperty(property: String, value: MPVNode) = Unit
        override fun event(eventId: Int, data: MPVNode) {
            when (eventId) {
                MPV.mpvEvent.MPV_EVENT_PLAYBACK_RESTART -> playbackRestarted.set(true)
                // Spec 93 P3: size the cache on the worker (Spec 184); this thread must not block.
                MPV.mpvEvent.MPV_EVENT_FILE_LOADED -> calls.enqueue { sizeDemuxerCacheForBitrate() }
                MPV.mpvEvent.MPV_EVENT_END_FILE -> runCatching {
                    mpvLoadFailureOf(
                        reason = data.get("reason")?.asString(),
                        fileError = data.get("file_error")?.asString()
                    )
                }.onFailure {
                    Log.w(TAG, "END_FILE decode failed: ${it.message}")
                }.getOrNull()?.let { loadFailure.set(it) }
            }
        }
    }

    /**
     * Spec 93 P3 (P2-7): forward read-ahead from the file's average bitrate, set once the file is
     * loaded (mpv applies demux option changes on its demux thread, `update_opts`). Runs on the worker.
     */
    private fun sizeDemuxerCacheForBitrate() {
        if (stopped) return
        // No size or duration (live, chunked): the default, not a previous file's size.
        val bytes = runCatching {
            mpvForwardCacheBytes(
                fileSizeBytes = mpv.getPropertyLong("file-size"),
                durationSec = mpv.getPropertyDouble("duration"),
                lowRamTier = MemoryBudget.isLowRamTier
            )
        }.getOrNull() ?: MPV_FORWARD_CACHE_DEFAULT_BYTES
        runCatching { mpv.setPropertyString("demuxer-max-bytes", bytes.toString()) }
            .onSuccess { Log.d(TAG, "demuxer-max-bytes=${bytes / MIB} MiB") }
            .onFailure { Log.w(TAG, "Failed to size the demuxer cache: ${it.message}") }
    }

    fun ensureInitialized() {
        if (initialized) return
        Utils.copyAssets(context)
        subtitleFontFamily = syncMpvUserSubtitleFont(
            File(context.filesDir, MPV_FONTS_DIR), nextSubtitleFont?.first, nextSubtitleFont?.second
        )
        initialize(
            configDir = context.filesDir.path,
            cacheDir = context.cacheDir.path
        )
        initialized = true
    }

    fun setMedia(url: String, headers: Map<String, String>, startPositionMs: Long = 0L) {
        // Spec 184: the load runs here on main; a write still queued for this core must land before it.
        if (initialized) calls.drain()
        ensureInitialized()
        // URL of the stream last requested, the key under which Custom Stretch remembers its result.
        requestedMediaUrl = url
        mediaGeneration++
        val requestKey = buildMediaRequestKey(url = url, headers = headers) +
            "#start=${startPositionMs.coerceAtLeast(0L)}"
        if (hasQueuedInitialMedia && requestKey == lastMediaRequestKey) {
            return
        }
        applyHeaders(headers)
        val startOption = startPositionMs
            .takeIf { it > 0L }
            ?.let { String.format(Locale.US, "start=+%.3f", it / 1000.0) }
        if (startOption != null && holder.surface?.isValid == true) {
            hasDeferredSurfaceLoad = false
            ensureSurfaceAttachedIfAlreadyAvailable()
            loadFileWithOptions(url, startOption)
            hasQueuedInitialMedia = true
            pendingInitialMediaUrl = null
            pendingInitialStartOption = null
        } else if (startOption != null) {
            pendingInitialMediaUrl = url
            pendingInitialStartOption = startOption
            hasDeferredSurfaceLoad = true
            hasQueuedInitialMedia = true
        } else if (hasQueuedInitialMedia) {
            pendingInitialMediaUrl = null
            pendingInitialStartOption = null
            if (holder.surface?.isValid == true) {
                hasDeferredSurfaceLoad = false
                ensureSurfaceAttachedIfAlreadyAvailable()
                mpv.command("loadfile", url, "replace")
            } else {
                hasDeferredSurfaceLoad = true
                playFile(url)
            }
        } else {
            pendingInitialMediaUrl = null
            pendingInitialStartOption = null
            hasDeferredSurfaceLoad = holder.surface?.isValid != true
            playFile(url)
            ensureSurfaceAttachedIfAlreadyAvailable()
            hasQueuedInitialMedia = true
        }
        lastMediaRequestKey = requestKey
        applyDefaultTrackSelectionForNewLoad()
        scheduleAspectModeRefresh(resetRetryCount = true)
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        // Spec 184: drain queued session settings (alang/slang/aid/sid/pause) only when setMedia
        // deferred a load to this callback (super.surfaceCreated via playFile, or pendingInitialMediaUrl).
        // Mid-playback surface recreations have no deferred load and must not block main on the worker.
        val deferredLoad = hasDeferredSurfaceLoad
        hasDeferredSurfaceLoad = false
        if (deferredLoad && initialized) calls.drain()
        super.surfaceCreated(holder)
        val url = pendingInitialMediaUrl ?: return
        val startOption = pendingInitialStartOption
        pendingInitialMediaUrl = null
        pendingInitialStartOption = null
        if (startOption != null) {
            loadFileWithOptions(url, startOption)
        } else {
            mpv.command("loadfile", url, "replace")
        }
    }

    /**
     * mpv's `loadfile` signature is `<url> [<flags> [<index> [<options>]]]`, so the per-file option
     * list belongs in the fifth argument. Passing it where `<index>` is expected makes mpv reject
     * the whole command and stay idle, i.e. resuming at a position would never load the file.
     */
    private fun loadFileWithOptions(url: String, options: String) {
        mpv.command("loadfile", url, "replace", LOADFILE_DEFAULT_INDEX, options)
    }

    private fun ensureSurfaceAttachedIfAlreadyAvailable() {
        if (!initialized) return
        val currentHolder = holder
        val currentSurface = currentHolder.surface ?: return
        if (!currentSurface.isValid) return
        runCatching {
            // Some fallback transitions initialize mpv after the Surface is already alive.
            // In that path, SurfaceHolder callback may not fire again, so force attach.
            surfaceCreated(currentHolder)
        }.onFailure {
            Log.w(TAG, "Failed to force MPV surface attach: ${it.message}")
        }
    }

    private fun applyDefaultTrackSelectionForNewLoad() = enqueueTrackWrite {
        runCatching {
            // Let mpv choose the default streams for every new media load.
            mpv.setPropertyString("aid", "auto")
            mpv.setPropertyString("sid", "auto")
            mpv.setPropertyBoolean("sub-visibility", true)
        }.onFailure {
            Log.w(TAG, "Failed to reset default A/V track selection: ${it.message}")
        }
    }

    /** Spec 184: posts a write that can change the selected or listed tracks (see [refreshTrackSnapshot]). */
    private fun enqueueTrackWrite(block: () -> Unit) {
        trackWrites++
        calls.enqueue(block)
    }

    fun setPaused(paused: Boolean) {
        if (!initialized) return
        state = state.copy(paused = paused)
        pauseWrites++
        calls.enqueue { mpv.setPropertyBoolean("pause", paused) }
    }

    /**
     * Spec 184: reads the core's playback state on the worker (the caller suspends; main stays free) into the cache
     * the `...Now()` getters return. A seek or pause posted after this read keeps its own value.
     */
    suspend fun refreshState() {
        if (!initialized) return
        val seeksBefore = seekWrites
        val pausesBefore = pauseWrites
        val read = calls.read { readPlaybackStateNow() } ?: return
        state = mergePlaybackState(
            cached = state,
            read = read,
            seekPostedSinceRead = seekWrites != seeksBefore,
            pausePostedSinceRead = pauseWrites != pausesBefore
        )
    }

    /** Worker only. */
    private fun readPlaybackStateNow(): MpvPlaybackState {
        val positionSec = mpv.getPropertyDouble("time-pos/full")
            ?: mpv.getPropertyDouble("time-pos")
            ?: 0.0
        val vid = mpv.getPropertyString("vid")?.trim()
        return MpvPlaybackState(
            positionMs = (positionSec * 1000.0).roundToLong().coerceAtLeast(0L),
            durationMs = ((mpv.getPropertyDouble("duration/full") ?: 0.0) * 1000.0).roundToLong().coerceAtLeast(0L),
            paused = mpv.getPropertyBoolean("pause"),
            pausedForCache = mpv.getPropertyBoolean("paused-for-cache") == true,
            coreIdle = mpv.getPropertyBoolean("core-idle") == true,
            demuxerCacheSec = mpv.getPropertyDouble("demuxer-cache-duration") ?: 0.0,
            eofReached = mpv.getPropertyBoolean("eof-reached") == true,
            videoSelected = !vid.isNullOrBlank() && !vid.equals("no", ignoreCase = true),
            outputIsHdr = readOutputIsHdrNow()
        )
    }

    fun isPlayingNow(): Boolean {
        if (!initialized) return false
        return state.paused == false
    }

    /** mpv's `pause` property is set (a user or app pause; a cache stall is [isPausedForCacheNow]). */
    fun isPausedNow(): Boolean {
        if (!initialized) return false
        return state.paused == true
    }

    fun isPausedForCacheNow(): Boolean {
        if (!initialized) return false
        return state.pausedForCache
    }

    fun demuxerCacheDurationSec(): Double {
        if (!initialized) return 0.0
        return state.demuxerCacheSec
    }

    fun isCoreIdleNow(): Boolean {
        if (!initialized) return false
        return state.coreIdle
    }

    /**
     * Seeks to [positionMs] and re-applies the sticky subtitle/audio delays. Spec 184 D2: a seek still queued takes
     * this target instead, so a D-pad burst sends one seek. The position reads [positionMs] at once, as mpv's own
     * `time-pos` reports the seek target until playback restarts.
     */
    fun seekToMs(positionMs: Long, subtitleDelayMs: Int, audioDelayMs: Int) {
        if (!initialized) return
        val target = positionMs.coerceAtLeast(0L)
        state = state.copy(positionMs = target)
        seekWrites++
        calls.seek(MpvSeek(target, subtitleDelayMs, audioDelayMs)) { seek ->
            mpv.setPropertyDouble("time-pos", seek.positionMs / 1000.0)
            setSubtitleDelayNow(seek.subtitleDelayMs)
            setAudioDelayNow(seek.audioDelayMs)
        }
    }

    fun currentPositionMs(): Long {
        if (!initialized) return 0L
        return state.positionMs
    }

    fun durationMs(): Long {
        if (!initialized) return 0L
        return state.durationMs
    }

    fun hasVideoTrackSelectedNow(): Boolean {
        if (!initialized) return false
        return state.videoSelected
    }

    /** False once [releasePlayer] destroyed the core (until the next load initializes a new one). */
    fun isCoreAlive(): Boolean = initialized

    /** Spec 85 D3: the failed load mpv reported for this core, once; null when none or stopped. */
    fun takeLoadFailure(): String? = loadFailure.getAndSet(null)?.takeUnless { stopped }

    /**
     * Spec 85: mpv finished this core's first playback start (MPV_EVENT_PLAYBACK_RESTART): audio and
     * video ready, the first frame decoded; it also fires on a paused start (mpv playloop.c
     * handle_playback_restart, audio.c reaches READY on a full queue whether paused or not). Unlike
     * `time-pos`, which reports the seek target of a resume start once the file opens.
     */
    fun hasStartedPlayback(): Boolean = playbackRestarted.get()

    /**
     * Spec 85 G9/E7: ends the file (mpv `stop`, which also cancels a stalled open), so nothing it
     * loaded can play again and its demuxer cache stops filling. Its END_FILE is reason=stop, which
     * [mpvLoadFailureOf] ignores. The core then quits (idle=once); the next start releases it.
     */
    fun stopPlayback() {
        if (!initialized) return
        stopped = true
        loadFailure.set(null)
        calls.enqueue {
            runCatching { mpv.command("stop") }
                .onFailure { Log.w(TAG, "Failed to stop mpv playback: ${it.message}") }
        }
    }

    /** [stopPlayback] ended this core's file: nothing here can play again until the next start. */
    fun isStopped(): Boolean = stopped

    /** mpv's `eof-reached`: with keep-open, a file that hit its end sits paused there (no END_FILE). */
    fun isEofReachedNow(): Boolean {
        if (!initialized) return false
        return state.eofReached
    }

    /** Spec 85 G10: the startup watchdog's track facts on mpv ([mpvWatchdogFireInput]), from the last reads. */
    fun startupWatchdogFireInput(): PlayerStartupWatchdogPolicy.FireInput {
        if (!initialized) return mpvWatchdogFireInput(emptyList(), videoSelected = false)
        return mpvWatchdogFireInput(trackTypes, videoSelected = state.videoSelected)
    }

    fun setPlaybackSpeed(speed: Float) {
        if (!initialized) return
        calls.enqueue { mpv.setPropertyDouble("speed", speed.toDouble()) }
    }

    fun applyAudioAmplificationDb(db: Int) {
        if (!initialized) return
        val clampedDb = db.coerceIn(AUDIO_AMPLIFICATION_MIN_DB, AUDIO_AMPLIFICATION_MAX_DB)
        val linearScale = 10.0.pow(clampedDb / 20.0)
        val targetVolumePercent = (100.0 * linearScale).coerceIn(0.0, MPV_MAX_VOLUME_PERCENT)
        calls.enqueue {
            runCatching {
                mpv.setPropertyDouble("volume", targetVolumePercent)
            }.onFailure {
                Log.w(TAG, "Failed to apply audio amplification on mpv (db=$clampedDb): ${it.message}")
            }
        }
    }

    fun applyAudioLanguagePreferences(languages: List<String>) {
        if (!initialized) return
        val normalized = languages
            .mapNotNull { language ->
                language.trim().takeIf { it.isNotBlank() }
            }
            .distinct()
        enqueueTrackWrite {
            runCatching {
                // Empty value resets language preference back to default behavior.
                mpv.setPropertyString("alang", normalized.joinToString(","))
                // Re-run automatic audio selection with the latest preferences.
                mpv.setPropertyString("aid", "auto")
            }.onFailure {
                Log.w(TAG, "Failed to set audio language preference: ${it.message}")
            }
        }
    }

    /** Spec 132 D2: the chosen font ([file], [family]) for the next core; a running one keeps its font. */
    fun applySubtitleFont(file: File?, family: String?) {
        nextSubtitleFont = if (file != null && !family.isNullOrBlank()) file to family else null
    }

    fun applyHardwareDecodeMode(mode: MpvHardwareDecodeMode) {
        hardwareDecodeMode = mode
        if (!initialized) return
        calls.enqueue {
            runCatching {
                mpv.setPropertyString("hwdec", mode.toMpvHwdecValue())
            }.onFailure {
                Log.w(TAG, "Failed to apply mpv hardware decode mode ($mode): ${it.message}")
            }
        }
    }

    fun setSubtitleDelayMs(delayMs: Int) {
        if (!initialized) return
        calls.enqueue { setSubtitleDelayNow(delayMs) }
    }

    /** Worker only. */
    private fun setSubtitleDelayNow(delayMs: Int) {
        runCatching {
            mpv.setPropertyDouble("sub-delay", delayMs / 1000.0)
        }.onFailure {
            Log.w(TAG, "Failed to set subtitle delay on mpv: ${it.message}")
        }
    }

    fun setAudioDelayMs(delayMs: Int) {
        if (!initialized) return
        calls.enqueue { setAudioDelayNow(delayMs) }
    }

    /** Worker only. */
    private fun setAudioDelayNow(delayMs: Int) {
        runCatching {
            mpv.setPropertyDouble("audio-delay", audioDelayMsToSeconds(delayMs))
        }.onFailure {
            Log.w(TAG, "Failed to set audio delay on mpv (delayMs=$delayMs): ${it.message}")
        }
    }

    /**
     * Bluetooth A2DP/LE cannot carry encoded passthrough. Force a stereo PCM mix.
     * Mid-session route changes pass [reloadOutput] so AudioTrack follows the new device
     * without restarting video.
     */
    fun applyBluetoothAudioRoute(isBluetooth: Boolean, reloadOutput: Boolean = false) {
        if (!initialized) return
        calls.enqueue { applyBluetoothAudioRouteNow(isBluetooth, reloadOutput) }
    }

    /** Worker only. */
    private fun applyBluetoothAudioRouteNow(isBluetooth: Boolean, reloadOutput: Boolean) {
        val wasPaused = mpv.getPropertyBoolean("pause") != false
        runCatching {
            mpv.setPropertyString("audio-channels", MpvBluetoothAudioPolicy.audioChannels(isBluetooth))
            if (MpvBluetoothAudioPolicy.shouldClearAudioSpdif(isBluetooth)) {
                mpv.setPropertyString("audio-spdif", "")
            }
            if (reloadOutput) {
                reloadAudioOutput()
                if (wasPaused) {
                    mpv.setPropertyBoolean("pause", true)
                }
            }
        }.onFailure {
            Log.w(TAG, "Failed to apply bluetooth audio route on mpv (bt=$isBluetooth): ${it.message}")
        }
    }

    /** Worker only. */
    private fun reloadAudioOutput() {
        val reloaded = runCatching {
            mpv.command("ao-reload")
            true
        }.getOrDefault(false)
        if (reloaded) return
        val aid = mpv.getPropertyString("aid")
        if (!aid.isNullOrBlank() && !aid.equals("no", ignoreCase = true)) {
            runCatching { mpv.setPropertyString("aid", aid) }
        }
    }

    fun applyAspectMode(mode: AspectMode) {
        currentAspectMode = mode
        pendingAspectRetryCount = 0
        removeCallbacks(aspectReapplyRunnable)
        applyAspectModeInternal(mode, allowRetry = true)
    }

    /** URL of the stream last requested, the key under which Custom Stretch remembers its result. */
    fun currentMediaUrl(): String? = requestedMediaUrl ?: pendingInitialMediaUrl

    /** Changes with every media request, so Custom Stretch can start over for a new stream. */
    var mediaGeneration = 0L
        private set
    private var requestedMediaUrl: String? = null
    private var customStretchRect: VideoContentRect? = null
    /** Picture area mpv currently crops to (null = whole frame), as last applied. */
    @Volatile private var appliedCustomStretchRect: VideoContentRect? = null
    @Volatile private var appliedVideoCrop = ""
    @Volatile private var customStretchPropsApplied = false

    /** Picture area for Custom Stretch (null = stretch the whole frame). */
    internal fun setCustomStretchContent(rect: VideoContentRect?) {
        customStretchRect = rect
        if (currentAspectMode == AspectMode.CUSTOM_STRETCH) applyCustomStretchProps(active = true)
    }

    /**
     * Picture area of the current frame, from a capture of the rendered surface. The capture
     * shows the current crop and mpv's subtitles, so it is mapped back to frame fractions and
     * made symmetric (a subtitle drawn inside the bottom bar must not count as picture).
     * The surface is captured instead of mpv's decoded frame because direct hardware decoding
     * cannot hand frames out.
     */
    internal fun sampleCustomStretchContent(onResult: (BarSample?) -> Unit) {
        if (!initialized) {
            onResult(null)
            return
        }
        val capture = {
            val crop = appliedCustomStretchRect
            captureVideoLuma { frame ->
                onResult(frame?.detectContent()?.symmetric()?.mapFromCrop(crop))
            }
        }
        // The crop needs the source size, so it is retried on every sample until mpv knows it.
        // Spec 184: the crop is applied on the mpv worker; the capture follows on main.
        if (currentAspectMode == AspectMode.CUSTOM_STRETCH) {
            applyCustomStretchProps(active = true, onApplied = capture)
        } else {
            capture()
        }
    }

    /**
     * Custom Stretch runs inside mpv instead of scaling the view, so mpv keeps subtitles inside
     * the visible picture: keepaspect=no stretches the frame over the view and video-crop drops
     * the bars first (mpv ignores video-zoom/scale/pan when keepaspect is off).
     */
    private fun applyCustomStretchProps(active: Boolean, onApplied: (() -> Unit)? = null) {
        if (!initialized || (!active && !customStretchPropsApplied)) {
            onApplied?.let { post(it) }
            return
        }
        val rect = if (active) customStretchRect else null
        customStretchPropsApplied = active
        // Spec 184: libmpv calls never run on main; the worker reads the size, sets the props, then reports back.
        calls.enqueue {
            runCatching {
                val crop = rect.toMpvVideoCrop(
                    mpv.getPropertyInt("video-params/w") ?: 0,
                    mpv.getPropertyInt("video-params/h") ?: 0,
                )
                mpv.setPropertyString("keepaspect", if (active) "no" else "yes")
                if (crop != appliedVideoCrop) {
                    mpv.setPropertyString("video-crop", crop)
                    appliedVideoCrop = crop
                }
                appliedCustomStretchRect = if (crop.isEmpty()) null else rect
            }.onFailure { Log.w(TAG, "Failed to apply custom stretch: ${it.message}") }
            onApplied?.let { post(it) }
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w == oldw && h == oldh) return
        pendingAspectRetryCount = 0
        removeCallbacks(aspectReapplyRunnable)
        post {
            applyAspectModeInternal(currentAspectMode, allowRetry = true)
        }
    }

    private fun applyAspectModeInternal(mode: AspectMode, allowRetry: Boolean) {
        if (mode == AspectMode.CUSTOM_STRETCH) {
            scaleX = 1.0f
            scaleY = 1.0f
            applyCustomStretchProps(active = true)
            return
        }
        applyCustomStretchProps(active = false)
        if (!initialized) {
            applyAspectScale(mode, videoAspect = null, allowRetry = allowRetry)
            return
        }
        // Spec 184: the video's aspect is read on the worker, the scale set back on main (the latest mode wins).
        calls.enqueue {
            val videoAspect = readVideoAspectRatio()
            post {
                if (!initialized) return@post
                applyAspectScale(currentAspectMode, videoAspect, allowRetry)
            }
        }
    }

    private fun applyAspectScale(mode: AspectMode, videoAspect: Float?, allowRetry: Boolean) {
        val viewAspect = readViewAspectRatio(width, height)
        val scale = resolveAspectScale(
            mode = mode,
            viewAspect = viewAspect,
            videoAspect = videoAspect
        )
        scaleX = scale.scaleX
        scaleY = scale.scaleY
        if (
            allowRetry &&
            aspectModeNeedsVideoAspect(mode) &&
            (viewAspect <= 0f || videoAspect == null || videoAspect <= 0f)
        ) {
            scheduleAspectModeRefresh(resetRetryCount = false)
        }
    }

    private fun scheduleAspectModeRefresh(resetRetryCount: Boolean) {
        if (resetRetryCount) {
            pendingAspectRetryCount = 0
        }
        removeCallbacks(aspectReapplyRunnable)
        if (pendingAspectRetryCount >= MAX_ASPECT_RETRY_COUNT) {
            return
        }
        val delayMs = if (pendingAspectRetryCount == 0) 0L else ASPECT_RETRY_DELAY_MS
        pendingAspectRetryCount += 1
        postDelayed(aspectReapplyRunnable, delayMs)
    }

    fun applySubtitleStyle(style: SubtitleStyleSettings) {
        if (!initialized) return
        calls.enqueue { applySubtitleStyleNow(style) }
    }

    /** Worker only. */
    private fun applySubtitleStyleNow(style: SubtitleStyleSettings) {
        runCatching {
            val scale = (style.size / 100.0).coerceIn(0.5, 3.0)
            val clampedOffset = style.verticalOffset.coerceIn(
                SUBTITLE_VERTICAL_OFFSET_MIN,
                SUBTITLE_VERTICAL_OFFSET_MAX
            )
            val normalizedOffset = (clampedOffset - SUBTITLE_VERTICAL_OFFSET_MIN).toDouble() /
                (SUBTITLE_VERTICAL_OFFSET_MAX - SUBTITLE_VERTICAL_OFFSET_MIN).toDouble()
            val subPos = MPV_SUB_POS_AT_BOTTOM -
                (normalizedOffset * (MPV_SUB_POS_AT_BOTTOM - MPV_SUB_POS_AT_TOP))
            val subMarginY = (MPV_SUB_MARGIN_Y_MIN +
                (normalizedOffset * (MPV_SUB_MARGIN_Y_MAX - MPV_SUB_MARGIN_Y_MIN))).toInt()
            val edges = mpvSubtitleEdges(style)

            mpv.setPropertyDouble("sub-scale", scale)
            mpv.setPropertyBoolean("sub-bold", style.bold)
            mpv.setPropertyDouble("sub-outline-size", edges.outlineSize)
            mpv.setPropertyDouble("sub-pos", subPos)
            mpv.setPropertyInt("sub-margin-y", subMarginY)
            mpv.setPropertyDouble("sub-shadow-offset", edges.shadowOffset)
            mpv.setPropertyString("sub-border-style", edges.borderStyle)
            mpv.setPropertyString("sub-color", toMpvColor(style.textColor))
            mpv.setPropertyString("sub-back-color", toMpvColor(edges.backColor))
            mpv.setPropertyString("sub-outline-color", toMpvColor(style.outlineColor))
            mpv.setPropertyBoolean("sub-filter-sdh", style.stripSdh)
            mpv.setPropertyBoolean("sub-filter-sdh-harder", style.stripSdh)
        }.onFailure {
            Log.w(TAG, "Failed to apply subtitle style on mpv: ${it.message}")
        }
    }

    /**
     * True when mpv renders to a PQ or HLG target (the TV receives HDR), false for any other
     * target transfer, null until mpv has chosen one (Spec 62 D7: the output, not the file).
     */
    fun readOutputIsHdr(): Boolean? {
        if (!initialized) return null
        return state.outputIsHdr
    }

    /** Worker only. */
    private fun readOutputIsHdrNow(): Boolean? {
        val gamma = runCatching { mpv.getPropertyString("video-target-params/gamma") }.getOrNull()
            ?.trim()
            ?.lowercase(Locale.ROOT)
            ?.takeIf { it.isNotEmpty() }
            ?: return null
        return gamma == "pq" || gamma == "hlg"
    }

    // Spec 184: the track writes below are queued, so they return true once posted to a live core (the JNI
    // never reported a failure to Kotlin: libmpv errors are logged natively).

    fun selectAudioTrackById(trackId: Int): Boolean {
        if (!initialized) return false
        trackSnapshot = trackSnapshot.copy(audioTracks = selectMpvTrackInList(trackSnapshot.audioTracks, trackId))
        enqueueTrackWrite {
            runCatching {
                mpv.setPropertyInt("aid", trackId)
            }.onFailure {
                Log.w(TAG, "Failed to select audio track id=$trackId: ${it.message}")
            }
        }
        return true
    }

    fun selectSubtitleTrackById(trackId: Int): Boolean {
        if (!initialized) return false
        trackSnapshot = trackSnapshot.copy(subtitleTracks = selectMpvTrackInList(trackSnapshot.subtitleTracks, trackId))
        enqueueTrackWrite {
            runCatching {
                mpv.setPropertyBoolean("sub-visibility", true)
                mpv.setPropertyInt("sid", trackId)
            }.onFailure {
                Log.w(TAG, "Failed to select subtitle track id=$trackId: ${it.message}")
            }
        }
        return true
    }

    fun disableSubtitles(): Boolean {
        if (!initialized) return false
        trackSnapshot = trackSnapshot.copy(
            subtitleTracks = selectMpvTrackInList(trackSnapshot.subtitleTracks, selectedId = null)
        )
        enqueueTrackWrite {
            runCatching {
                mpv.setPropertyString("sid", "no")
                mpv.setPropertyBoolean("sub-visibility", false)
            }.onFailure {
                Log.w(TAG, "Failed to disable subtitles: ${it.message}")
            }
        }
        return true
    }

    fun addAndSelectExternalSubtitle(
        url: String,
        title: String? = null,
        language: String? = null
    ): Boolean {
        if (!initialized) return false
        if (url.isBlank()) return false
        trackSnapshot = trackSnapshot.copy(
            subtitleTracks = selectMpvTrackInList(trackSnapshot.subtitleTracks, selectedId = null)
        )
        enqueueTrackWrite { addAndSelectExternalSubtitleNow(url, title, language) }
        return true
    }

    /** Worker only: `sub-add` fetches the file before it returns ([withMpvSubtitleFetchTimeout]). */
    private fun addAndSelectExternalSubtitleNow(url: String, title: String?, language: String?) {
        runCatching {
            // "cached" avoids duplicate re-loads for the same external subtitle.
            val safeTitle = title?.takeIf { it.isNotBlank() }
            val safeLanguage = language?.takeIf { it.isNotBlank() }
            withMpvSubtitleFetchTimeout(
                url = url,
                read = { mpv.getPropertyDouble("network-timeout") },
                write = { mpv.setPropertyDouble("network-timeout", it) }
            ) {
                when {
                    safeTitle != null && safeLanguage != null ->
                        mpv.command("sub-add", url, "cached", safeTitle, safeLanguage)
                    safeTitle != null ->
                        mpv.command("sub-add", url, "cached", safeTitle)
                    else ->
                        mpv.command("sub-add", url, "cached")
                }
            }
            mpv.setPropertyBoolean("sub-visibility", true)
        }.onFailure {
            Log.w(TAG, "Failed to add external subtitle: ${it.message}")
        }
    }

    fun applySubtitleLanguagePreferences(preferred: String, secondary: String?) {
        if (!initialized) return
        val languages = listOfNotNull(
            preferred.takeIf { it.isNotBlank() && !it.equals("none", ignoreCase = true) },
            secondary?.takeIf { it.isNotBlank() && !it.equals("none", ignoreCase = true) }
        )
        if (languages.isEmpty()) {
            disableSubtitles()
            return
        }
        enqueueTrackWrite {
            runCatching {
                mpv.setPropertyString("slang", languages.joinToString(","))
            }.onFailure {
                Log.w(TAG, "Failed to set subtitle language preference: ${it.message}")
            }
        }
    }

    /** The last snapshot [refreshTrackSnapshot] read, plus optimistic selection from later track writes (Spec 184: no libmpv call here). */
    fun readTrackSnapshot(): MpvTrackSnapshot {
        if (!initialized) return MpvTrackSnapshot(emptyList(), emptyList())
        return trackSnapshot
    }

    /**
     * Spec 184 (P3): reads the track and chapter lists on the worker; the caller suspends. It steps aside for a
     * queued seek and reads again behind it, and reads again when a track write was posted meanwhile (that write
     * runs after this read). Null once the core is released.
     */
    suspend fun refreshTrackSnapshot(): MpvTrackSnapshot? {
        while (initialized) {
            val writesBefore = trackWrites
            val outcome = calls.read { isStale ->
                MpvTrackReadOutcome(readTrackSnapshotNow(shouldStop = { isStale() || calls.seekPending }))
            } ?: return null
            val read = outcome.read ?: continue
            if (trackWrites != writesBefore) continue
            trackSnapshot = read.snapshot
            trackTypes = read.trackTypes
            return read.snapshot
        }
        return null
    }

    /** Worker only. Null when [shouldStop] turned true between reads. */
    private fun readTrackSnapshotNow(shouldStop: () -> Boolean): MpvTrackRead? {
        if (shouldStop()) return null
        val trackCount = runCatching { mpv.getPropertyInt("track-list/count") ?: 0 }
            .getOrDefault(0)
        if (trackCount <= 0) {
            return MpvTrackRead(MpvTrackSnapshot(emptyList(), emptyList()), emptyList())
        }

        val selectedAudioTrackId = mpv.getPropertyString("aid")?.toIntOrNull()
            ?: mpv.getPropertyInt("current-tracks/audio/id")
        val selectedSubtitleTrackId = mpv.getPropertyString("sid")?.toIntOrNull()
            ?: mpv.getPropertyInt("current-tracks/sub/id")

        val audioTracks = mutableListOf<MpvTrack>()
        val subtitleTracks = mutableListOf<MpvTrack>()
        val trackTypes = mutableListOf<String>()

        for (i in 0 until trackCount) {
            if (shouldStop()) return null
            val rawType = mpv.getPropertyString("track-list/$i/type") ?: continue
            trackTypes += rawType
            val type = rawType.lowercase()
            val id = mpv.getPropertyInt("track-list/$i/id") ?: continue
            val language = mpv.getPropertyString("track-list/$i/lang")
                ?.trim()
                ?.takeIf { it.isNotBlank() }
            val title = mpv.getPropertyString("track-list/$i/title")
                ?.trim()
                ?.takeIf { it.isNotBlank() }
            val codec = mpv.getPropertyString("track-list/$i/codec")
                ?.trim()
                ?.takeIf { it.isNotBlank() }
            val selectedByFlag = mpv.getPropertyBoolean("track-list/$i/selected") == true
            val external = mpv.getPropertyBoolean("track-list/$i/external") == true
            val channelCount = mpv.getPropertyInt("track-list/$i/demux-channel-count")
                ?: mpv.getPropertyInt("track-list/$i/audio-channels")
                ?: mpv.getPropertyInt("track-list/$i/channels")
            val forced = (mpv.getPropertyBoolean("track-list/$i/forced") == true) || listOfNotNull(title, language).any {
                it.contains("forced", ignoreCase = true)
            }
            val selected = when (type) {
                "audio" -> (selectedAudioTrackId != null && selectedAudioTrackId == id) || selectedByFlag
                "sub" -> (selectedSubtitleTrackId != null && selectedSubtitleTrackId == id) || selectedByFlag
                else -> selectedByFlag
            }

            when (type) {
                "audio" -> {
                    audioTracks += MpvTrack(
                        id = id,
                        type = type,
                        name = title ?: language ?: context.getString(com.nuvio.tv.R.string.player_track_audio_fallback, id),
                        language = language,
                        codec = codec,
                        channelCount = channelCount,
                        isSelected = selected,
                        isForced = false,
                        isExternal = external
                    )
                }

                "sub" -> {
                    subtitleTracks += MpvTrack(
                        id = id,
                        type = type,
                        name = title ?: language ?: context.getString(com.nuvio.tv.R.string.player_track_subtitle_fallback, id),
                        language = language,
                        codec = codec,
                        channelCount = null,
                        isSelected = selected,
                        isForced = forced,
                        isExternal = external
                    )
                }
            }
        }

        if (shouldStop()) return null
        val chapters = readChapters(shouldStop) ?: return null
        val snapshot = MpvTrackSnapshot(
            audioTracks = audioTracks,
            subtitleTracks = subtitleTracks,
            chapters = chapters
        )
        return MpvTrackRead(snapshot, trackTypes)
    }

    /**
     * The loaded file's `chapter-list` (format-capability F2/G1), re-read when mpv's loaded `path`
     * or the count changes. Keyed on mpv's own path, not [lastMediaRequestKey]: that is set before
     * mpv drops the previous file, so the old list could be cached under the new key.
     * Worker only. Null when [shouldStop] turned true mid-read (caches nothing).
     */
    private fun readChapters(shouldStop: () -> Boolean): List<PlaybackChapter>? {
        if (shouldStop()) return null
        val count = runCatching { mpv.getPropertyInt("chapter-list/count") ?: 0 }.getOrDefault(0)
        val key = "${mpv.getPropertyString("path")}#$count"
        if (key == chapterCacheKey) return chapterCache
        val limit = count.coerceIn(0, PlaybackChapter.MAX_CHAPTERS)
        val chapters = ArrayList<PlaybackChapter>(limit)
        for (i in 0 until limit) {
            if (shouldStop()) return null
            val seconds = mpv.getPropertyDouble("chapter-list/$i/time")
                ?.takeIf { it.isFinite() } ?: continue
            chapters += PlaybackChapter(
                startMs = (seconds * 1000.0).roundToLong(),
                title = mpv.getPropertyString("chapter-list/$i/title")
            )
        }
        chapterCache = PlaybackChapter.normalized(chapters)
        chapterCacheKey = key
        return chapterCache
    }

    fun releasePlayer() {
        if (!initialized) return
        removeCallbacks(aspectReapplyRunnable)
        // Before destroy: the MPV instance (and its observer list) outlives the core, and the
        // teardown's own END_FILE belongs to no load.
        runCatching { mpv.removeObserver(endFileObserver) }
        // Spec 184: after the observer (no event of this core queues work any more), before destroy (libmpv: no
        // call may run beside it). Drops this core's queued calls and waits for the one in flight.
        calls.invalidateAndDrain()
        runCatching { destroy() }
            .onFailure { Log.w(TAG, "Failed to destroy libmpv view cleanly: ${it.message}") }
        loadFailure.set(null)
        playbackRestarted.set(false)
        stopped = false
        state = MpvPlaybackState()
        trackSnapshot = MpvTrackSnapshot(emptyList(), emptyList())
        trackTypes = emptyList()
        initialized = false
        customStretchPropsApplied = false
        appliedVideoCrop = ""
        appliedCustomStretchRect = null
        hasQueuedInitialMedia = false
        lastMediaRequestKey = null
        pendingInitialMediaUrl = null
        pendingInitialStartOption = null
        hasDeferredSurfaceLoad = false
    }

    override fun initOptions() {
        mpv.setOptionString("profile", "fast")
        setVo("gpu")
        mpv.setOptionString("gpu-context", "android")
        mpv.setOptionString("opengl-es", "yes")
        mpv.setOptionString("user-agent", PlayerMediaSourceFactory.DEFAULT_USER_AGENT)
        // Preserve native ASS/SSA styling behavior on MPV.
        mpv.setOptionString("sub-ass-override", "no")
        mpv.setOptionString("sub-codepage", "auto:utf-8")
        mpv.setOptionString("sub-font", subtitleFontFamily ?: "Roboto")
        mpv.setOptionString("sub-use-margins", "yes")
        mpv.setOptionString("sub-ass-force-margins", "yes")
        mpv.setOptionString("hwdec", hardwareDecodeMode.toMpvHwdecValue())
        mpv.setOptionString("hwdec-codecs", "h264,hevc,mpeg4,mpeg2video,vp8,vp9,av1")
        mpv.setOptionString("ao", "audiotrack,opensles")
        mpv.setOptionString("audio-set-media-role", "yes")
        mpv.setOptionString("tls-verify", "yes")
        mpv.setOptionString("tls-ca-file", "${context.filesDir.path}/cacert.pem")
        mpv.setOptionString("input-default-bindings", "yes")
        // Spec 93 P3: until the file's bitrate is known; the back cache funds the larger forward
        // one, so the total stays at the 128 MiB the Shield has run since mpv shipped.
        mpv.setOptionString("demuxer-max-bytes", "${MPV_FORWARD_CACHE_DEFAULT_BYTES}")
        mpv.setOptionString("demuxer-max-back-bytes", "${MPV_BACK_CACHE_BYTES}")
        mpv.setOptionString("keep-open", "yes")
        mpv.setOptionString("softvol", "yes")
        mpv.setOptionString("volume-max", MPV_MAX_VOLUME_PERCENT.toInt().toString())
    }

    override fun postInitOptions() {
        mpv.setOptionString("save-position-on-quit", "no")
    }

    override fun observeProperties() {
        // Progress is polled by PlayerRuntimeController; only END_FILE is observed (Spec 85 D3).
        // Runs once per core, inside initialize(); releasePlayer removes the observer.
        loadFailure.set(null)
        playbackRestarted.set(false)
        stopped = false
        mpv.addObserver(endFileObserver)
    }

    private fun applyHeaders(headers: Map<String, String>) {
        if (headers.isEmpty()) {
            mpv.setPropertyString("http-header-fields", "")
            return
        }
        val raw = headers.entries
            .filter { it.key.isNotBlank() && it.value.isNotBlank() }
            .sortedWith(compareBy({ it.key.lowercase(Locale.ROOT) }, { it.value }))
            .joinToString(separator = ",") { (key, value) ->
                val escapedHeader = "$key: $value"
                    .replace("\\", "\\\\")
                    .replace(",", "\\,")
                escapedHeader
            }
        mpv.setPropertyString("http-header-fields", raw)
    }

    private fun buildMediaRequestKey(url: String, headers: Map<String, String>): String {
        val normalizedHeaders = headers.entries
            .filter { it.key.isNotBlank() && it.value.isNotBlank() }
            .sortedWith(compareBy({ it.key.lowercase(Locale.ROOT) }, { it.value }))
            .joinToString(separator = "|") { "${it.key.trim()}:${it.value.trim()}" }
        return "$url#$normalizedHeaders"
    }

    private fun MpvHardwareDecodeMode.toMpvHwdecValue(): String {
        return when (this) {
            MpvHardwareDecodeMode.LEGACY_DIRECT_COPY -> "mediacodec,mediacodec-copy"
            MpvHardwareDecodeMode.AUTO_SAFE -> "auto-safe"
            MpvHardwareDecodeMode.HARDWARE_COPY -> "mediacodec-copy"
            MpvHardwareDecodeMode.HARDWARE_DIRECT -> "mediacodec"
            MpvHardwareDecodeMode.DISABLED -> "no"
        }
    }

    private fun toMpvColor(color: Int): String {
        return String.format(Locale.US, "#%08X", color)
    }

    /** Worker only. */
    private fun readVideoAspectRatio(): Float? {
        val directAspect = runCatching {
            mpv.getPropertyDouble("video-out-params/aspect")
                ?: mpv.getPropertyDouble("video-params/aspect")
        }.getOrNull()
        if (directAspect != null && directAspect > 0.0) {
            return directAspect.toFloat()
        }

        val width = runCatching {
            mpv.getPropertyInt("video-out-params/dw")
                ?: mpv.getPropertyInt("video-params/w")
        }.getOrNull() ?: return null
        val height = runCatching {
            mpv.getPropertyInt("video-out-params/dh")
                ?: mpv.getPropertyInt("video-params/h")
        }.getOrNull() ?: return null
        if (width <= 0 || height <= 0) return null

        return width.toFloat() / height.toFloat()
    }

    companion object {
        private const val TAG = "NuvioMpvSurfaceView"
        /** `loadfile` insertion index; only meaningful for insert-at flags, -1 is mpv's default. */
        private const val LOADFILE_DEFAULT_INDEX = "-1"
        private const val MPV_MAX_VOLUME_PERCENT = 400.0
        private const val ASPECT_RETRY_DELAY_MS = 120L
        private const val MAX_ASPECT_RETRY_COUNT = 10
        private const val SUBTITLE_VERTICAL_OFFSET_MIN = -20
        private const val SUBTITLE_VERTICAL_OFFSET_MAX = 50
        private const val MPV_SUB_POS_AT_BOTTOM = 103.4
        private const val MPV_SUB_POS_AT_TOP = 72.4
        private const val MPV_SUB_MARGIN_Y_MIN = 0
        private const val MPV_SUB_MARGIN_Y_MAX = 60
    }
}

private const val MIB = 1024L * 1024L
/** libmpv's `~~/fonts` (configDir = filesDir), read once per core (Spec 98). */
private const val MPV_FONTS_DIR = "fonts"
private const val MPV_FORWARD_CACHE_DEFAULT_BYTES = 64 * MIB
private const val MPV_BACK_CACHE_BYTES = 32 * MIB
private const val MPV_FORWARD_CACHE_MIN_BYTES = 32 * MIB
// Spec 93 P3 bound: mpv's demux cache is native memory. On the 2 GB Shield (Spec 56: MemTotal
// 1,987,624 kB, 250 MB safe native, 4K playback ~470 MB RSS, lmkd kills at +176 MB in flight)
// forward + back stays at the 128 MiB it has always run with; above that tier 192 + 32.
private const val MPV_FORWARD_CACHE_MAX_BYTES_LOW_RAM = 96 * MIB
private const val MPV_FORWARD_CACHE_MAX_BYTES = 192 * MIB
private const val MPV_FORWARD_CACHE_SECONDS = 60

/**
 * Spec 93 P3: mpv's forward cache (`demuxer-max-bytes`) for a file's average bitrate: 60 s of it,
 * at least 32 MiB, at most the RAM tier's cap. Null when mpv knows no size or duration (a live
 * or chunked stream): the caller then sets the default.
 */
internal fun mpvForwardCacheBytes(fileSizeBytes: Long?, durationSec: Double?, lowRamTier: Boolean): Long? {
    val size = fileSizeBytes?.takeIf { it > 0L } ?: return null
    val duration = durationSec?.takeIf { it.isFinite() && it > 0.0 } ?: return null
    val cap = if (lowRamTier) MPV_FORWARD_CACHE_MAX_BYTES_LOW_RAM else MPV_FORWARD_CACHE_MAX_BYTES
    val wanted = (size / duration * MPV_FORWARD_CACHE_SECONDS).toLong()
    return wanted.coerceIn(MPV_FORWARD_CACHE_MIN_BYTES, cap)
}

/**
 * Spec 85 D3: what an mpv END_FILE event says about the load: mpv's error text (`file_error`, an
 * mpv_error_string such as "loading failed") when [reason] is `error`, null for eof, stop, quit
 * and redirect.
 */
internal fun mpvLoadFailureOf(reason: String?, fileError: String?): String? {
    if (reason != "error") return null
    return fileError?.trim()?.takeIf { it.isNotEmpty() } ?: "unknown error"
}

/**
 * Spec 85 G10: the startup watchdog's track facts from mpv's `track-list` types. Tracks count as
 * read once the file has an audio or video track (an external subtitle added before the load does
 * not count); [videoSelected] is mpv's `vid`.
 */
internal fun mpvWatchdogFireInput(
    trackTypes: List<String>,
    videoSelected: Boolean
): PlayerStartupWatchdogPolicy.FireInput {
    val types = trackTypes.map { it.lowercase(Locale.US) }
    return PlayerStartupWatchdogPolicy.FireInput(
        hasScannedTracksOnce = types.any { it == "video" || it == "audio" },
        streamHasVideoTrack = "video" in types,
        videoTrackSelected = videoSelected
    )
}

/** mpv's own `network-timeout` default, put back when the running value could not be read. */
private const val MPV_NETWORK_TIMEOUT_DEFAULT_SEC = 60.0
/**
 * Per network wait, not for the whole fetch. Leaving the player waits for it on the main thread, so a host that never
 * answers stays under Android's 5 s "not responding" limit; one that redirects, drips or stalls mid-file can pass it.
 */
private const val MPV_SUBTITLE_FETCH_TIMEOUT_SEC = 4.0

/**
 * Spec 221 L2-04: runs [add] (a `sub-add` of [url], which holds the mpv worker until it returns) with mpv's
 * `network-timeout` cut to [MPV_SUBTITLE_FETCH_TIMEOUT_SEC] when mpv fetches [url] itself, so a host that accepts
 * and never answers cannot hold every seek, pause and exit for mpv's 60 s. mpv reads the option at each open, so the
 * stream already playing keeps its own; the old value is back before the next queued call. A local file changes nothing.
 */
internal fun withMpvSubtitleFetchTimeout(
    url: String,
    read: () -> Double?,
    write: (Double) -> Unit,
    add: () -> Unit
) {
    if ("://" !in url) return add()
    val before = read() ?: MPV_NETWORK_TIMEOUT_DEFAULT_SEC
    write(MPV_SUBTITLE_FETCH_TIMEOUT_SEC)
    try {
        add()
    } finally {
        write(before)
    }
}

/** Spec 184 D1: the one thread every runtime libmpv call runs on (one player at a time); a daemon, never holding the process. */
internal object MpvWorker {
    val executor: Executor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "mpv-worker").apply { isDaemon = true }
    }
}

/**
 * Spec 184 D1/D2: runs one view's runtime libmpv calls on [executor] (one thread), in post order, never on the main
 * thread: a synchronous libmpv call waits for the playback core, which "can take an unbounded time" (mpv client.h).
 * Lifecycle calls (core create and destroy, `loadfile`, surface attach) stay on main after [drain]; [invalidateAndDrain]
 * drops what a released core left queued, as libmpv allows no call beside `mpv_terminate_destroy`.
 */
internal class MpvCallQueue(private val executor: Executor) {
    private val dispatcher = executor.asCoroutineDispatcher()
    private val generation = AtomicInteger()
    private val pendingSeek = AtomicReference<MpvSeek?>(null)

    /** Runs [block] on the worker after everything posted before; dropped if the core is released first. */
    fun enqueue(block: () -> Unit) {
        val posted = generation.get()
        executor.execute {
            if (posted != generation.get()) return@execute
            try {
                block()
            } catch (e: Exception) {
                Log.w(TAG, "mpv call failed: ${e.message}")
            }
        }
    }

    /** D2: while a seek is still queued, [request] replaces its target; one seek task waits at most. */
    fun seek(request: MpvSeek, apply: (MpvSeek) -> Unit) {
        if (pendingSeek.getAndSet(request) != null) return
        enqueue { pendingSeek.getAndSet(null)?.let(apply) }
    }

    /** A seek is posted and not yet sent (a long read on the worker steps aside for it). */
    val seekPending: Boolean get() = pendingSeek.get() != null

    /**
     * Runs [block] on the worker and suspends the caller until it returns. [block] gets an `isStale` check for long
     * reads. Null when the core was released before or during the read.
     */
    suspend fun <T : Any> read(block: (isStale: () -> Boolean) -> T?): T? {
        val posted = generation.get()
        val isStale = { posted != generation.get() }
        val result = withContext(dispatcher) {
            if (isStale()) {
                null
            } else {
                try {
                    block(isStale)
                } catch (e: Exception) {
                    Log.w(TAG, "mpv read failed: ${e.message}")
                    null
                }
            }
        }
        return result.takeUnless { isStale() }
    }

    /** Blocks until every call posted so far has run (main, before a lifecycle call). */
    fun drain() {
        val done = CountDownLatch(1)
        executor.execute { done.countDown() }
        done.await()
    }

    /** Drops every queued call, then waits for the one in flight (main, before the core is destroyed). */
    fun invalidateAndDrain() {
        generation.incrementAndGet()
        pendingSeek.set(null)
        drain()
    }

    private companion object {
        const val TAG = "MpvCallQueue"
    }
}

/** A seek target with the sticky delays the seek re-applies (Spec 184 D2: the latest wins). */
internal data class MpvSeek(val positionMs: Long, val subtitleDelayMs: Int, val audioDelayMs: Int)

/** Spec 184: the playback facts the main thread reads from cache; [paused] is null until first read or set. */
internal data class MpvPlaybackState(
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val paused: Boolean? = null,
    val pausedForCache: Boolean = false,
    val coreIdle: Boolean = false,
    val demuxerCacheSec: Double = 0.0,
    val eofReached: Boolean = false,
    val videoSelected: Boolean = false,
    val outputIsHdr: Boolean? = null
)

/**
 * Spec 184: a worker [read] replaces the cache, except the position and pause of a seek or pause posted after the
 * read was posted: that write runs after the read, so its own (optimistic) value stays.
 */
internal fun mergePlaybackState(
    cached: MpvPlaybackState,
    read: MpvPlaybackState,
    seekPostedSinceRead: Boolean,
    pausePostedSinceRead: Boolean
): MpvPlaybackState = read.copy(
    positionMs = if (seekPostedSinceRead) cached.positionMs else read.positionMs,
    paused = if (pausePostedSinceRead) cached.paused else read.paused
)

/**
 * Spec 184: updates [tracks]'s `isSelected` flags on main to match a queued track write ([selectedId] == null clears
 * selection, as for `disableSubtitles`). The next [NuvioMpvSurfaceView.refreshTrackSnapshot] reconciles with mpv.
 */
internal fun selectMpvTrackInList(tracks: List<MpvTrack>, selectedId: Int?): List<MpvTrack> =
    tracks.map { track ->
        val selected = selectedId != null && track.id == selectedId
        if (track.isSelected == selected) track else track.copy(isSelected = selected)
    }

internal class MpvTrackRead(val snapshot: MpvTrackSnapshot, val trackTypes: List<String>)

/** [read] null: the read stepped aside for a seek. */
internal class MpvTrackReadOutcome(val read: MpvTrackRead?)

data class MpvTrackSnapshot(
    val audioTracks: List<MpvTrack>,
    val subtitleTracks: List<MpvTrack>,
    val chapters: List<PlaybackChapter> = emptyList()
)

data class MpvTrack(
    val id: Int,
    val type: String,
    val name: String,
    val language: String?,
    val codec: String?,
    val channelCount: Int?,
    val isSelected: Boolean,
    val isForced: Boolean,
    val isExternal: Boolean
)
