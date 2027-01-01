package com.nuvio.tv.core.player

import androidx.media3.exoplayer.SeekParameters
import com.nuvio.tv.R
import com.nuvio.tv.domain.model.Subtitle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.nuvio.tv.core.network.IPv4FirstDns
import com.nuvio.tv.core.player.autosync.AutoSyncSubtitleCueParser
import com.nuvio.tv.core.network.access.AccessHeaderInterceptor
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.TimeUnit

internal val subtitleDownloadHttpClient: OkHttpClient by lazy {
    OkHttpClient.Builder()
        .dns(IPv4FirstDns())
        // Every subtitle download (sidecar, Manual sync) uses this client; keep timeouts generous for flaky hosts.
        .connectTimeout(12_000, TimeUnit.MILLISECONDS)
        .readTimeout(15_000, TimeUnit.MILLISECONDS)
        .callTimeout(25_000, TimeUnit.MILLISECONDS)
        .retryOnConnectionFailure(true)
        .addNetworkInterceptor(subtitleRedirectCredentialInterceptor())
        // Spec 97 A3: validated TLS, so a saved site's secret headers may ride it.
        .addNetworkInterceptor(AccessHeaderInterceptor)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()
}

/**
 * Network interceptor: OkHttp itself drops only Authorization on a cross-host redirect; a hop
 * that leaves the first request's site loses Cookie/Proxy-Authorization too (Spec 68 X1).
 */
internal fun subtitleRedirectCredentialInterceptor(
    registrableDomain: (String) -> String? = ::pslRegistrableDomain
): Interceptor = Interceptor { chain ->
    val request = chain.request()
    val firstUrl = chain.call().request().url.toString()
    if (shouldSendStreamCredentials(request.url.toString(), firstUrl, registrableDomain)) {
        chain.proceed(request)
    } else {
        chain.proceed(request.newBuilder().apply {
            SUBTITLE_CREDENTIAL_HEADERS.forEach { removeHeader(it) }
        }.build())
    }
}

private const val SUBTITLE_DOWNLOAD_MAX_ATTEMPTS = 3
private const val SUBTITLE_DOWNLOAD_RETRY_DELAY_MS = 350L

internal const val MANUAL_SYNC_REACTION_COMPENSATION_MS = 300L

/** Spec 133: Manual sync's "Replay 5 s". */
private const val MANUAL_SYNC_REPLAY_MS = 5_000L

/**
 * The delay that shows the cue starting at [cueStartTimeMs] at video [captureMs], less the reaction allowance
 * (Spec 133 D4: the timeline lands the line 0.3 s before now, as the list did). One home for the apply and the
 * timeline's "OK moves subtitles N s" chip.
 */
internal fun manualSyncDelayMs(captureMs: Long, cueStartTimeMs: Long): Int =
    (captureMs - cueStartTimeMs - MANUAL_SYNC_REACTION_COMPENSATION_MS)
        .coerceIn(SUBTITLE_DELAY_MIN_MS.toLong(), SUBTITLE_DELAY_MAX_MS.toLong())
        .toInt()

/** Spec 133 D3: closing resumes only what Manual sync paused, and never a play already under way. */
internal fun manualSyncResumesOnClose(resumeOnClose: Boolean, playIntent: Boolean): Boolean =
    resumeOnClose && !playIntent

internal fun PlayerRuntimeController.showSubtitleTimingDialog() {
    // A second open would read the tool's own pause as "was paused" and drop the D3 resume.
    if (_uiState.value.showSubtitleTimingDialog) return
    // Spec 133: Manual sync works on a paused frame. Play intent, not isPlaying (a rebuffer reads not playing).
    val playingOnEntry = hasActivePlayIntent()
    // An uncommitted seek-bar preview would otherwise be written back into the timeline by Exo's paused tick and
    // become the "now" OK applies against (Seek review F3's panels-mid-gesture case): drop it, as OnSeekBy does.
    pendingPreviewSeekExpiryJob?.cancel()
    pendingPreviewSeekPosition = null
    _uiState.update { it.copy(pendingPreviewSeekPosition = null, previewThumbPositionMs = null) }
    if (playingOnEntry) setManualSyncPaused(true) else refreshManualSyncNow()
    _uiState.update {
        it.copy(
            showSubtitleTimingDialog = true,
            subtitleManualSyncResumeOnClose = playingOnEntry,
            subtitleManualSyncPlayIntent = false,
            showSubtitleOverlay = false,
            showSubtitleDelayOverlay = false,
            showMoreDialog = false,
            showSpeedPanel = false,
            showSleepPanel = false,
            showChaptersPanel = false,
            showAudioOverlay = false,
            showControls = false,
            subtitleManualSyncStatus = null
        )
    }
    maybeLoadSubtitleManualSyncCues(force = false)
}

internal fun PlayerRuntimeController.dismissSubtitleTimingDialog() {
    subtitleManualSyncLoadJob?.cancel()
    subtitleManualSyncLoadJob = null
    val resume = _uiState.value.subtitleManualSyncResumeOnClose
    _uiState.update {
        it.copy(
            showSubtitleTimingDialog = false,
            subtitleManualSyncStatus = null,
            subtitleManualSyncResumeOnClose = false
        )
    }
    // D3: resume only what Manual sync paused; a play started inside the tool keeps playing.
    if (manualSyncResumesOnClose(resume, hasActivePlayIntent())) setManualSyncPaused(false)
    scheduleHideControls()
}

/** Spec 133: Play/Pause inside Manual sync, without the OSD or the pause overlay that OnPlayPause brings. */
internal fun PlayerRuntimeController.toggleManualSyncPlayback() {
    if (!_uiState.value.showSubtitleTimingDialog) return
    setManualSyncPaused(hasActivePlayIntent())
}

/** Spec 133: "Replay 5 s"; PREVIOUS_SYNC, so it never lands short of 5 s back on a long GOP. */
internal fun PlayerRuntimeController.replayManualSync() {
    if (!_uiState.value.showSubtitleTimingDialog) return
    val target = ((currentPlaybackPositionMs() ?: return) - MANUAL_SYNC_REPLAY_MS).coerceAtLeast(0L)
    seekPlaybackTo(target, SeekParameters.PREVIOUS_SYNC)
    updatePlaybackTimeline(currentPosition = target)
}

/**
 * Pause/resume for Manual sync, mirroring OnPlayPause's engine split. The pause is the user's (userPausedManually),
 * so track changes and error recovery keep it paused; it skips the pause overlay and the long-pause rewind stamp.
 * Resume is skipped where OnPlayPause skips it: a stopped mpv start (Spec 85) and an Exo forced end (Spec 61 Q2).
 */
private fun PlayerRuntimeController.setManualSyncPaused(paused: Boolean) {
    if (isUsingMpvEngine()) {
        if (mpvView?.isStopped() == true) return
        userPausedManually = paused
        // As OnPlayPause's resume: a pause-overlay job armed during the tool's pause must not fire on a resume
        // still buffering.
        if (!paused) cancelPauseOverlay()
        setPlaybackPaused(paused)
        if (paused) {
            stopProgressUpdates()
            stopWatchProgressSaving()
        } else {
            startProgressUpdates()
            startWatchProgressSaving()
        }
    } else {
        if (!paused && exoEndOverrunHandled) return
        userPausedManually = paused
        if (!paused) cancelPauseOverlay()
        setPlaybackPaused(paused)
    }
    _uiState.update { it.copy(subtitleManualSyncPlayIntent = !paused) }
    if (paused) refreshManualSyncNow()
}

/**
 * The paused frame's position into the timeline Manual sync draws and applies against. The progress tick is up to
 * 500 ms old at a pause, and mpv stops it while paused; Replay sets the timeline to its target itself (mpv's
 * absolute time-pos seek lands on it; Exo's tick keeps running while paused and settles a keyframe landing).
 */
private fun PlayerRuntimeController.refreshManualSyncNow() {
    updatePlaybackTimeline(currentPosition = currentPlaybackPositionMs() ?: return)
}

internal fun PlayerRuntimeController.applySubtitleManualSyncCue(cueStartTimeMs: Long) {
    // The "now" the timeline shows (its chip and arrow), so OK applies exactly what the panel promised; the
    // timeline is refreshed from the engine on the tool's pause and open (refreshManualSyncNow).
    val newDelayMs = manualSyncDelayMs(playbackTimeline.value.currentPosition, cueStartTimeMs)

    // Spec 133 D3: the panel stays open to check the result. The shared setter also pushes the delay to mpv,
    // which the old direct write skipped (mpv kept the old delay until the next seek), and persists it.
    setSubtitleDelayMs(targetMs = newDelayMs, showOverlay = false)
    _uiState.update {
        it.copy(
            subtitleManualSyncStatus = textContext.getString(
                R.string.subtitle_auto_sync_applied,
                formatManualSyncDelay(newDelayMs)
            ),
            subtitleManualSyncError = null
        )
    }
}

internal fun PlayerRuntimeController.reloadSubtitleManualSyncCues() {
    maybeLoadSubtitleManualSyncCues(force = true)
}

internal fun PlayerRuntimeController.resetSubtitleManualSyncState(clearLoadedTrack: Boolean = true) {
    subtitleManualSyncLoadJob?.cancel()
    subtitleManualSyncLoadJob = null
    _uiState.update {
        it.copy(
            subtitleManualSyncCues = emptyList(),
            subtitleManualSyncStatus = null,
            subtitleManualSyncError = null,
            subtitleManualSyncLoading = false,
            subtitleManualSyncLoadedTrackKey = if (clearLoadedTrack) null else it.subtitleManualSyncLoadedTrackKey
        )
    }
}

private fun PlayerRuntimeController.maybeLoadSubtitleManualSyncCues(force: Boolean) {
    val selectedSubtitle = _uiState.value.selectedAddonSubtitle
    if (selectedSubtitle == null) {
        _uiState.update {
            it.copy(
                subtitleManualSyncCues = emptyList(),
                subtitleManualSyncLoading = false,
                subtitleManualSyncError = textContext.getString(R.string.subtitle_auto_sync_select_addon_track),
                subtitleManualSyncLoadedTrackKey = null
            )
        }
        return
    }

    val selectedTrackKey = selectedSubtitle.manualSyncTrackKey()
    val state = _uiState.value
    if (!force &&
        state.subtitleManualSyncLoadedTrackKey == selectedTrackKey &&
        state.subtitleManualSyncCues.isNotEmpty()
    ) {
        return
    }

    subtitleManualSyncLoadJob?.cancel()
    subtitleManualSyncLoadJob = scope.launch {
        _uiState.update {
            it.copy(
                subtitleManualSyncLoading = true,
                subtitleManualSyncError = null,
                subtitleManualSyncStatus = null,
                subtitleManualSyncCues = if (force) emptyList() else it.subtitleManualSyncCues,
                subtitleManualSyncLoadedTrackKey = selectedTrackKey
            )
        }

        try {
            val rawSubtitleBody = subtitleBody(selectedSubtitle)
            // Off the main thread and cancellable, as AutoSync's own parse runs (AutomaticSubtitleSync).
            val parsedCues = withContext(Dispatchers.Default) {
                val parseContext = currentCoroutineContext()
                manualSyncCuesFrom(rawSubtitleBody, selectedSubtitle.url) { parseContext.ensureActive() }
            }

            if (_uiState.value.selectedAddonSubtitle?.manualSyncTrackKey() != selectedTrackKey) {
                return@launch
            }

            _uiState.update {
                it.copy(
                    subtitleManualSyncLoading = false,
                    subtitleManualSyncCues = parsedCues,
                    subtitleManualSyncError = if (parsedCues.isEmpty()) {
                        textContext.getString(com.nuvio.tv.R.string.subtitle_timing_file_no_lines)
                    } else {
                        null
                    },
                    subtitleManualSyncLoadedTrackKey = selectedTrackKey
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (_uiState.value.selectedAddonSubtitle?.manualSyncTrackKey() != selectedTrackKey) {
                return@launch
            }
            _uiState.update {
                it.copy(
                    subtitleManualSyncLoading = false,
                    subtitleManualSyncCues = emptyList(),
                    subtitleManualSyncError = e.message ?: textContext.getString(com.nuvio.tv.R.string.subtitle_timing_load_lines_failed),
                    subtitleManualSyncLoadedTrackKey = selectedTrackKey
                )
            }
        }
    }
}

/** The text of [subtitle]: a phone's file from this TV (stored as UTF-8), any other downloaded. */
internal suspend fun PlayerRuntimeController.subtitleBody(subtitle: Subtitle): String {
    val path = subtitle.localFile ?: return downloadSubtitleBody(subtitle.url, subtitle.lang, subtitle.headers)
    return withContext(Dispatchers.IO) { File(path).readText() }
}

/**
 * Downloads a remote subtitle body for sidecar rendering / auto-sync.
 *
 * Stream headers ride along scoped by domain (see [buildSubtitleRequestHeaders]): the same
 * domain keeps debrid/CDN auth, foreign hosts get Referer/Origin only, and explicit
 * per-subtitle headers (addon-provided) win last. Forwarding debrid auth wholesale to
 * OpenSubtitles-style hosts is a common cause of intermittent HTTP 4xx / empty bodies.
 */
internal suspend fun PlayerRuntimeController.downloadSubtitleBody(
    url: String,
    languageHint: String? = null,
    headers: Map<String, String>? = null
): String =
    withContext(Dispatchers.IO) {
        var lastError: Exception? = null
        repeat(SUBTITLE_DOWNLOAD_MAX_ATTEMPTS) { attempt ->
            try {
                return@withContext executeSubtitleDownload(url, languageHint, headers)
            } catch (e: CancellationException) {
                throw e
            } catch (e: SubtitleTooLargeException) {
                throw e
            } catch (e: Exception) {
                lastError = e
                if (attempt < SUBTITLE_DOWNLOAD_MAX_ATTEMPTS - 1) {
                    delay(SUBTITLE_DOWNLOAD_RETRY_DELAY_MS * (attempt + 1))
                }
            }
        }
        throw lastError ?: IllegalStateException("Subtitle download failed")
    }

/** Hop-by-hop / transport headers that must never be replayed on a subtitle request. */
internal val SUBTITLE_HOP_BY_HOP_HEADERS = setOf("range", "host", "connection", "transfer-encoding")

/** Stream credential headers, sent to a subtitle host only when [shouldSendStreamCredentials]. */
internal val SUBTITLE_CREDENTIAL_HEADERS = setOf("authorization", "cookie", "proxy-authorization")

/**
 * Registrable domain (public suffix + one label) of [host] from OkHttp's bundled public suffix
 * list; null for IP literals and bare public suffixes. On Android the list is read from OkHttp's
 * asset on first use (call off the main thread); a load failure throws IllegalStateException.
 */
internal fun pslRegistrableDomain(host: String): String? =
    HttpUrl.Builder().scheme("https").host(host).build().topPrivateDomain()

/**
 * True when both hosts are non-blank and are the same host or share one registrable domain by
 * the public suffix list (cdn.example.com vs example.com: same; a.co.uk vs b.co.uk: foreign).
 * Hosts must be canonical ([HttpUrl.host]: lowercase ASCII/punycode), so the identical-host check
 * is exact. IP literals match only exactly. Fails closed: an invalid host or a PSL load failure
 * counts as foreign.
 */
internal fun sharesRegistrableDomain(
    host1: String?,
    host2: String?,
    registrableDomain: (String) -> String? = ::pslRegistrableDomain
): Boolean {
    if (host1.isNullOrBlank() || host2.isNullOrBlank()) return false
    if (host1 == host2) return true
    val domain1 = registrableDomainOrNull(host1, registrableDomain) ?: return false
    val domain2 = registrableDomainOrNull(host2, registrableDomain) ?: return false
    return domain1 == domain2
}

/**
 * The one credential decision for subtitle fetches (Spec 68 X1): the stream's Authorization/
 * Cookie/Proxy-Authorization may go to [subtitleUrl] only when both are http(s) URLs on one
 * registrable domain and the subtitle does not downgrade an https stream to http. Both URLs go
 * through OkHttp's parser, the one the request itself uses, so a host that only looks equal
 * (Unicode case folding) cannot pass.
 */
internal fun shouldSendStreamCredentials(
    subtitleUrl: String?,
    streamUrl: String?,
    registrableDomain: (String) -> String? = ::pslRegistrableDomain
): Boolean {
    val subtitle = subtitleUrl?.toHttpUrlOrNull() ?: return false
    val stream = streamUrl?.toHttpUrlOrNull() ?: return false
    if (stream.isHttps && !subtitle.isHttps) return false
    return sharesRegistrableDomain(subtitle.host, stream.host, registrableDomain)
}

/**
 * The URL mpv may fetch itself after the OkHttp download failed, or null. mpv sends the stream's
 * global http-header-fields, so this needs [shouldSendStreamCredentials], and it returns OkHttp's
 * canonical form of the URL it judged: mpv/ffmpeg split a raw authority differently
 * (`https://host\@evil/` is host to OkHttp, evil to ffmpeg).
 */
internal fun mpvSubtitleFallbackUrl(
    subtitleUrl: String,
    streamUrl: String?,
    registrableDomain: (String) -> String? = ::pslRegistrableDomain
): String? {
    if (!shouldSendStreamCredentials(subtitleUrl, streamUrl, registrableDomain)) return null
    return subtitleUrl.toHttpUrlOrNull()?.toString()
}

private fun registrableDomainOrNull(host: String, registrableDomain: (String) -> String?): String? =
    try {
        registrableDomain(host)
    } catch (e: IllegalArgumentException) {
        null // not a valid host
    } catch (e: IllegalStateException) {
        null // public suffix list failed to load
    }

/**
 * Headers to send with a subtitle download, in application order:
 * 1. stream headers, hop-by-hop always dropped; unless [sendCredentials]
 *    ([shouldSendStreamCredentials]), Authorization/Cookie/Proxy-Authorization are dropped too
 *    (foreign auth rejection) while Referer/Origin/metadata survive (CDN 403 fix);
 * 2. explicit per-subtitle headers on top (addon-specified, override stream values);
 * 3. [defaultUserAgent]/[defaultAccept] only when no case-insensitive match is present.
 */
internal fun buildSubtitleRequestHeaders(
    streamHeaders: Map<String, String>,
    sendCredentials: Boolean,
    explicitHeaders: Map<String, String>?,
    defaultUserAgent: String,
    defaultAccept: String
): Map<String, String> {
    val excluded = if (sendCredentials) {
        SUBTITLE_HOP_BY_HOP_HEADERS
    } else {
        SUBTITLE_HOP_BY_HOP_HEADERS + SUBTITLE_CREDENTIAL_HEADERS
    }
    val headers = LinkedHashMap<String, String>()
    streamHeaders
        .filterKeys { it.lowercase() !in excluded }
        .forEach { (key, value) -> headers[key] = value }
    explicitHeaders
        ?.filterKeys { it.lowercase() !in SUBTITLE_HOP_BY_HOP_HEADERS }
        ?.forEach { (key, value) ->
            // Case-insensitive override: drop any case-variant stream key so the map-level
            // contract holds without relying on OkHttp's header() replacement semantics.
            headers.keys.removeAll { it.equals(key, ignoreCase = true) }
            headers[key] = value
        }
    if (headers.keys.none { it.equals("User-Agent", ignoreCase = true) }) {
        headers["User-Agent"] = defaultUserAgent
    }
    if (headers.keys.none { it.equals("Accept", ignoreCase = true) }) {
        headers["Accept"] = defaultAccept
    }
    return headers
}

/**
 * The headers a download of the subtitle at [url] sends: [buildSubtitleRequestHeaders] over the
 * current stream's headers. Shared by [downloadSubtitleBody] and AutoSync's own subtitle reads.
 */
internal fun PlayerRuntimeController.subtitleRequestHeadersFor(
    url: String,
    customHeaders: Map<String, String>?,
    // AutoSync passes the stream it started on, so a stream switch mid-run cannot pair one
    // stream's URL with another's credentials.
    streamUrl: String = currentStreamUrl,
    streamHeaders: Map<String, String> = currentHeaders
): Map<String, String> {
    // Stream UA rides along when present (even cross-domain); the browser UA is only a
    // fallback when the stream carries none.
    val streamUa = streamHeaders.entries.firstOrNull {
        it.key.equals("User-Agent", ignoreCase = true)
    }?.value
    val defaultUa = streamUa ?: (
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) " +
            "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
        )

    return buildSubtitleRequestHeaders(
        streamHeaders = streamHeaders,
        sendCredentials = shouldSendStreamCredentials(url, streamUrl),
        explicitHeaders = customHeaders,
        defaultUserAgent = defaultUa,
        defaultAccept = "text/plain, text/vtt, application/x-subrip, */*"
    )
}

private fun PlayerRuntimeController.executeSubtitleDownload(
    url: String,
    languageHint: String? = null,
    customHeaders: Map<String, String>? = null
): String {
    val requestHeaders = subtitleRequestHeadersFor(url, customHeaders)
    val requestBuilder = requestHeaders.entries.fold(Request.Builder().url(url)) { builder, (key, value) ->
        builder.header(key, value)
    }

    subtitleDownloadHttpClient.newCall(requestBuilder.build()).execute().use { response ->
        if (!response.isSuccessful) {
            error(textContext.getString(com.nuvio.tv.R.string.subtitle_download_failed_http, response.code))
        }
        val bodyBytes = cappedSubtitleBytes(response.body)
        if (bodyBytes.isEmpty()) {
            error(textContext.getString(com.nuvio.tv.R.string.subtitle_download_empty_content))
        }
        val body = SubtitleCharsetDetector.decode(bodyBytes, languageHint = languageHint)
        if (body.isBlank()) {
            error(textContext.getString(com.nuvio.tv.R.string.subtitle_download_empty_content))
        }
        return body
    }
}

/**
 * Manual sync's timeline lines (Spec 133 D5): AutoSync's parser, so ASS/SSA (dialogue only) and
 * TTML files get a timeline too, not just SRT/WebVTT. The body is mojibake-sanitized first:
 * AutoSync's parser does not, and Nuvio's old SRT/VTT parser did per cue. Right-to-left lines get
 * the same repair as on screen.
 */
internal fun manualSyncCuesFrom(
    rawBody: String,
    sourceUrl: String,
    cancellationCheck: (() -> Unit)? = null,
): List<SubtitleSyncCue> =
    PlayerSubtitleRtlFix.fixSyncCues(
        AutoSyncSubtitleCueParser.parse(
            text = SubtitleMojibakeSanitizer.sanitize(rawBody).toString(),
            sourceUrl = sourceUrl,
            cancellationCheck = cancellationCheck,
        ).filter { cue -> cue.text.isNotBlank() }
    )

private fun Subtitle.manualSyncTrackKey(): String = "$id|$url"

internal fun formatManualSyncTimestamp(positionMs: Long): String =
    com.nuvio.tv.ui.util.formatPlaybackClock(positionMs, padMinutesUnderHour = true)

internal fun formatManualSyncDelay(delayMs: Int): String {
    val sign = if (delayMs >= 0) "+" else "-"
    val absMs = kotlin.math.abs(delayMs)
    val seconds = absMs / 1000
    val millis = absMs % 1000
    return "$sign${seconds}.${millis.toString().padStart(3, '0')}s"
}
