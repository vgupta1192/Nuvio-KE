@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.nuvio.tv.core.player

import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.text.Cue
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.text.CuesWithTiming
import androidx.media3.extractor.text.SubtitleParser
import androidx.media3.ui.SubtitleView
import com.nuvio.tv.R
import com.nuvio.tv.domain.model.Subtitle
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.lang.ref.WeakReference

/**
 * Buffer-preserving sidecar path for external addon subtitles on ExoPlayer.
 *
 * Media3 requires a full [androidx.media3.exoplayer.ExoPlayer.setMediaSource] reload to add
 * [androidx.media3.common.MediaItem.SubtitleConfiguration] tracks mid-playback, which wipes the
 * progressive/VOD buffer. Fast-startup preferred-language auto-select hits that path often.
 *
 * Instead we download + parse with Media3's parsers ([AssDrawingFilter.parserFactory]: ASS drawings
 * filtered), then push active [Cue]s to [SubtitleView] while leaving the video MediaPeriod untouched.
 *
 * Failures stay on this path (retry download / multi-mime parse / lenient SRT·VTT fallback).
 * We intentionally do **not** fall back to media reload — that was the main source of mid-play
 * infinite buffering when a flaky subtitle host failed once.
 */
private val sidecarParserFactory = AssDrawingFilter.parserFactory()
private val mainHandler = Handler(Looper.getMainLooper())

/**
 * One addon subtitle on this path, with the view its cues draw in (Spec 222 X3-11). The controller's `mainSidecar` is
 * the chosen subtitle: AutoSync, its fitted copy, the delay and [isSidecarAddonSubtitleActive] know that one only;
 * `secondSidecar` is the small one at the top (SecondSubtitle.kt).
 */
internal class SidecarSubtitle {
    var job: Job? = null
    var key: String? = null

    /** Spec 108: one attachment of [key]; 0 when none. Bumped on every start/swap. */
    var generation = 0L
    var generationCounter = 0L

    /** Spec 108: the raw body of the current attachment (null on failure/cancel), shared with AutoSync. */
    var rawBody: CompletableDeferred<String?>? = null
    var timedCues: List<CuesWithTiming> = emptyList()
    var lastCueSignature: Long? = null

    /** Spec 213: the rounded box the cues of [viewRef] draw. */
    val box = SubtitleBox()
    var viewRef: WeakReference<SubtitleView>? = null

    fun postToView(block: (SubtitleView) -> Unit) {
        val view = viewRef?.get() ?: return
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block(view)
        } else {
            mainHandler.post {
                viewRef?.get()?.let(block)
            }
        }
    }
}

/**
 * Whether [subtitle] can be hot-attached without [androidx.media3.exoplayer.ExoPlayer.setMediaSource].
 *
 * ASS/SSA are excluded when libass is requested/active: those must stay on the media-source path so
 * [io.github.peerless2012.ass.media.parser.AssSubtitleParserFactory] / AssSubtitleView keep full
 * styling. SRT/VTT/TTML still use the buffer-preserving sidecar.
 */
internal fun PlayerRuntimeController.canAttachAddonSubtitleViaSidecar(subtitle: Subtitle): Boolean {
    val mime = PlayerSubtitleUtils.mimeTypeFromUrl(subtitle.url)
    // Preserve pre-sidecar libass behavior for external ASS/SSA addons. A phone's file has no address to load there.
    if (mime == MimeTypes.TEXT_SSA && !subtitle.isFromPhone && shouldKeepAssOnLibassMediaPath()) {
        return false
    }
    val format = Format.Builder().setSampleMimeType(mime).build()
    return sidecarParserFactory.supportsFormat(format)
}

/**
 * User wants libass (or the current Exo player already runs the libass pipeline).
 * In that case external ASS/SSA must not be rendered via Media3's basic SsaParser sidecar.
 */
private fun PlayerRuntimeController.shouldKeepAssOnLibassMediaPath(): Boolean {
    if (isUsingMpvEngine()) return false
    return requestedUseLibassByUser || activePlayerUsesLibass
}

internal fun PlayerRuntimeController.isSidecarAddonSubtitleActive(): Boolean {
    return activeSidecarSubtitleKey != null && _uiState.value.selectedAddonSubtitle != null
}

internal fun PlayerRuntimeController.bindExoSubtitleView(
    subtitleView: SubtitleView?,
    sidecar: SidecarSubtitle = mainSidecar
) {
    if (subtitleView != null && subtitleView !== sidecar.viewRef?.get()) {
        // A view made after the subtitle started (the second one's always is): it draws only what its tag names, and
        // the line on now may count as drawn already.
        subtitleView.setTag(R.id.player_view_sidecar_generation_tag, sidecar.key)
        sidecar.lastCueSignature = null
    }
    sidecar.viewRef = subtitleView?.let { WeakReference(it) }
    if (subtitleView == null && sidecar.key != null) {
        // View unbound while sidecar still active; ticker will no-op until rebound.
        return
    }
    if (sidecar.key != null && sidecar.timedCues.isNotEmpty()) {
        renderSidecarCuesAtCurrentPosition(sidecar)
    }
}

internal fun PlayerRuntimeController.stopSidecarAddonSubtitle(
    clearView: Boolean = true,
    sidecar: SidecarSubtitle = mainSidecar
) {
    sidecar.job?.cancel()
    sidecar.job = null
    sidecar.lastCueSignature = null
    clearSidecarSubtitle(sidecar, clearView)
}

/** Drops [sidecar]'s key and cues and, when [clearView], blanks its bound view. */
private fun PlayerRuntimeController.clearSidecarSubtitle(sidecar: SidecarSubtitle, clearView: Boolean = true) {
    sidecar.key = null
    sidecar.generation = 0L
    sidecar.rawBody = null
    sidecar.timedCues = emptyList()
    if (sidecar === mainSidecar) clearAutoSyncedSubtitle()
    if (clearView) {
        sidecar.postToView { view ->
            view.setTag(R.id.player_view_sidecar_generation_tag, null)
            view.setCues(emptyList())
        }
    }
}

/**
 * Downloads, parses, and starts rendering [subtitle] without reloading the media source.
 * Returns false if the format is unsupported or a newer selection superseded this request.
 */
internal fun PlayerRuntimeController.startSidecarAddonSubtitle(
    subtitle: Subtitle,
    // Spec 108: AutoSync shares its one download of the body. Null, a null result, a failure or a
    // cancelled share all fall back to this function's own download, so the subtitle still shows.
    rawBodyLoader: (suspend () -> String?)? = null,
    // Spec 222: the cues and body from before it was turned off; nothing is downloaded or parsed then.
    kept: KeptSubtitle.Addon? = null,
    sidecar: SidecarSubtitle = mainSidecar
): Boolean {
    if (!canAttachAddonSubtitleViaSidecar(subtitle)) return false

    val subtitleKey = addonSubtitleKey(subtitle)
    val urlMimeHint = PlayerSubtitleUtils.mimeTypeFromUrl(subtitle.url)

    sidecar.job?.cancel()
    val generation = ++sidecar.generationCounter
    sidecar.generation = generation
    sidecar.key = subtitleKey
    // Spec 108: AutoSync reads this attachment's body instead of downloading it again.
    val rawBodyShare = kept?.rawBody ?: CompletableDeferred()
    sidecar.rawBody = rawBodyShare
    sidecar.lastCueSignature = null
    sidecar.timedCues = kept?.cues.orEmpty()
    // Spec 108: a (re)started attachment shows the original timing until AutoSync applies again.
    if (sidecar === mainSidecar) clearAutoSyncedSubtitle()
    sidecar.postToView { view ->
        view.setTag(R.id.player_view_sidecar_generation_tag, subtitleKey)
        view.setCues(emptyList())
    }

    fun isCurrent() = sidecar.key == subtitleKey && sidecar.generation == generation

    suspend fun renderWhileCurrent() {
        while (currentCoroutineContext().isActive && isCurrent()) {
            renderSidecarCuesAtCurrentPosition(sidecar)
            delay(SIDECAR_RENDER_INTERVAL_MS)
        }
    }

    sidecar.job = scope.launch {
        if (kept != null) {
            rawBodyShare.complete(null) // no body kept: AutoSync downloads its own
            renderWhileCurrent()
            return@launch
        }
        try {
            val sharedBody = rawBodyLoader?.let { loader ->
                try {
                    loader()
                } catch (e: kotlinx.coroutines.CancellationException) {
                    ensureActive() // only the share was cancelled, not this job
                    null
                } catch (e: Exception) {
                    null
                }
            }
            val rawBody = sharedBody ?: subtitleBody(subtitle)
            rawBodyShare.complete(rawBody)
            if (!isCurrent()) return@launch

            val resolvedMime = PlayerSubtitleUtils.sniffSubtitleMimeType(rawBody, subtitle.url)
            val parseResult = withContext(Dispatchers.Default) {
                parseSidecarTimedCuesRobust(rawBody, subtitle.url)
            }
            if (!isCurrent()) return@launch

            if (parseResult.cues.isEmpty()) {
                Log.w(
                    PlayerRuntimeController.TAG,
                    "Sidecar subtitle parse empty for id=${subtitle.id} " +
                        "urlMime=$urlMimeHint sniffed=$resolvedMime " +
                        "(buffer preserved; no media reload)"
                )
                // Stay on sidecar path — do not wipe progressive buffer via setMediaSource.
                clearSidecarSubtitle(sidecar)
                return@launch
            }

            sidecar.timedCues = parseResult.cues
            Log.d(
                PlayerRuntimeController.TAG,
                "Sidecar subtitle ready id=${subtitle.id} cues=${parseResult.cues.size} " +
                    "mime=${parseResult.effectiveMime} source=${parseResult.source} " +
                    "(buffer preserved)"
            )

            renderWhileCurrent()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!isCurrent()) return@launch
            Log.w(
                PlayerRuntimeController.TAG,
                "Sidecar subtitle failed id=${subtitle.id}: ${e.javaClass.simpleName} ${e.message.orEmpty()} " +
                    "(buffer preserved; no media reload)"
            )
            clearSidecarSubtitle(sidecar)
            // Intentionally no attachAddonSubtitleViaMediaReload — keeps A/V buffer intact.
        }
    }.also { job -> job.invokeOnCompletion { rawBodyShare.complete(null) } }
    return true
}

/** Spec 108: the raw body shared by the attachment of [key], or null when [key] is not attached. */
internal fun PlayerRuntimeController.currentSidecarRawBodyFor(key: String): CompletableDeferred<String?>? =
    mainSidecar.rawBody.takeIf { activeSidecarSubtitleKey == key }

/** Spec 108: identifies one attachment of [key]; changes whenever the sidecar restarts or stops. */
internal fun PlayerRuntimeController.currentSidecarGenerationFor(key: String): Long? =
    mainSidecar.generation.takeIf { activeSidecarSubtitleKey == key && it != 0L }

/**
 * Spec 108 (upstream AutoSync): replaces the cues of the attached subtitle with already-parsed
 * [cues], switching the attachment to [newKey], only if [expectedCurrentKey] (and
 * [expectedGeneration]) is still the active attachment. Keeps the buffer; no re-download.
 */
internal fun PlayerRuntimeController.commitPreparedSidecarSubtitle(
    expectedCurrentKey: String,
    newKey: String,
    cues: List<CuesWithTiming>,
    expectedGeneration: Long? = null
): Boolean {
    val sidecar = mainSidecar
    if (cues.isEmpty() || sidecar.key != expectedCurrentKey) return false
    if (expectedGeneration != null && sidecar.generation != expectedGeneration) return false

    val keyChanged = newKey != expectedCurrentKey
    if (keyChanged) {
        sidecar.job?.cancel()
        sidecar.key = newKey
        sidecar.generation = ++sidecar.generationCounter
        sidecar.rawBody = null // the old attachment's body is not newKey's
    }

    val committedGeneration = sidecar.generation
    sidecar.timedCues = cues
    sidecar.lastCueSignature = null
    sidecar.postToView { view ->
        view.setTag(R.id.player_view_sidecar_generation_tag, newKey)
    }
    renderSidecarCuesAtCurrentPosition()

    if (keyChanged) {
        sidecar.job = scope.launch {
            while (
                isActive &&
                sidecar.key == newKey &&
                sidecar.generation == committedGeneration
            ) {
                renderSidecarCuesAtCurrentPosition()
                delay(SIDECAR_RENDER_INTERVAL_MS)
            }
        }
    }
    return true
}

internal fun PlayerRuntimeController.renderSidecarCuesAtCurrentPosition(sidecar: SidecarSubtitle = mainSidecar) {
    val cues = sidecar.timedCues
    if (cues.isEmpty() || sidecar.key == null) return
    val player = _exoPlayer ?: return
    val second = sidecar === secondSidecar
    val positionUs = (
        player.currentPosition.coerceAtLeast(0L) * 1_000L +
            audioDelayUs.get() -
            // Set by ear for the main file; the second one has its own timing.
            (if (second) 0L else subtitleDelayUs.get())
        ).coerceAtLeast(0L)
    val active = (if (second && !secondSubtitleMayDraw()) emptyList() else collectActiveSidecarCues(cues, positionUs)).let { current ->
        val sanitized = current.map { SubtitleMojibakeSanitizer.sanitizeCue(it) }
        if (currentPlayerSettings.subtitleStyle.stripSdh) SubtitleSdhFilter.filterCues(sanitized) else sanitized
    }
    val merged = if (second) active.asTopBlock() else PlayerSubtitleUtils.mergeOverlappingCues(active)
    // Spec 172 S4 / Spec 199 S1: the cue style joins the signature, so a style change redraws within one tick.
    val cueStyle = currentPlayerSettings.subtitleStyle.exoCueStyle(sidecar.box)
    val signature = 31L * activeCueSignature(merged) + cueStyle.hashCode()
    if (signature == sidecar.lastCueSignature) return
    sidecar.lastCueSignature = signature
    val styled = merged.map { it.withExoCueStyle(cueStyle) }
    val currentKey = sidecar.key ?: return
    val currentGeneration = sidecar.generation
    sidecar.postToView { view ->
        // Spec 108 (upstream): a render posted for an older attachment of the same key draws nothing.
        if (
            view.getTag(R.id.player_view_sidecar_generation_tag) == currentKey &&
            sidecar.key == currentKey &&
            sidecar.generation == currentGeneration
        ) {
            view.setCues(styled)
        }
    }
}

internal data class SidecarParseResult(
    val cues: List<CuesWithTiming>,
    val effectiveMime: String,
    val source: String
)

/**
 * Tries Media3 parsers across sniffed + common mime types, then a lenient SRT/VTT fallback.
 */
internal fun parseSidecarTimedCuesRobust(rawText: String, sourceUrl: String): SidecarParseResult {
    val cleaned = SubtitleMojibakeSanitizer.sanitize(rawText.replace("\uFEFF", "")).toString()
    val candidates = PlayerSubtitleUtils.sidecarMimeCandidates(cleaned, sourceUrl)
    for (mime in candidates) {
        val parsed = parseSidecarTimedCuesWithMime(cleaned, mime)
        if (parsed.isNotEmpty()) {
            val fixed = PlayerSubtitleRtlFix.fixTimedCues(parsed)
            val normalized = if (mime == MimeTypes.TEXT_VTT) normalizeTimedCuePositions(fixed) else fixed
            return SidecarParseResult(
                normalized,
                mime,
                source = "media3"
            )
        }
    }

    val lenient = parseSidecarTimedCuesLenient(cleaned, sourceUrl)
    if (lenient.isNotEmpty()) {
        val mime = PlayerSubtitleUtils.sniffSubtitleMimeType(cleaned, sourceUrl)
        val fixed = PlayerSubtitleRtlFix.fixTimedCues(lenient)
        val normalized = if (mime == MimeTypes.TEXT_VTT) normalizeTimedCuePositions(fixed) else fixed
        return SidecarParseResult(
            normalized,
            mime,
            source = "lenient"
        )
    }

    return SidecarParseResult(
        cues = emptyList(),
        effectiveMime = candidates.firstOrNull() ?: MimeTypes.APPLICATION_SUBRIP,
        source = "none"
    )
}

private fun normalizeTimedCuePositions(cues: List<CuesWithTiming>): List<CuesWithTiming> {
    return cues.map { entry ->
        val normalized = entry.cues.map { PlayerSubtitleUtils.normalizeBottomCuePosition(it) }
        val durationUs = when {
            entry.durationUs != C.TIME_UNSET -> entry.durationUs
            entry.endTimeUs != C.TIME_UNSET && entry.startTimeUs != C.TIME_UNSET ->
                (entry.endTimeUs - entry.startTimeUs).coerceAtLeast(1L)
            else -> C.TIME_UNSET
        }
        CuesWithTiming(normalized, entry.startTimeUs, durationUs)
    }
}

private fun parseSidecarTimedCuesWithMime(rawText: String, mimeType: String): List<CuesWithTiming> {
    val format = Format.Builder().setSampleMimeType(mimeType).build()
    if (!sidecarParserFactory.supportsFormat(format)) return emptyList()
    return try {
        val parser = sidecarParserFactory.create(format)
        val data = rawText.toByteArray(Charsets.UTF_8)
        val out = ArrayList<CuesWithTiming>(256)
        parser.parse(data, SubtitleParser.OutputOptions.allCues()) { cueGroup ->
            if (cueGroup.startTimeUs != C.TIME_UNSET) {
                out.add(cueGroup)
            }
        }
        out.sortBy { it.startTimeUs }
        out
    } catch (e: Exception) {
        Log.d(
            PlayerRuntimeController.TAG,
            "Sidecar Media3 parse failed mime=$mimeType: ${e.message}"
        )
        emptyList()
    }
}

/**
 * Lenient SRT/VTT path using [PlayerSubtitleCueParser] when Media3 rejects slightly malformed files.
 * Uses each cue's exact [SubtitleSyncCue.endTimeMs] (not stretched to the next cue start).
 * The parser returns file order; the result is stably sorted by start time because
 * [collectActiveSidecarCues] stops at the first cue that starts after the position, so one
 * out-of-order block would otherwise hide every later cue.
 */
internal fun parseSidecarTimedCuesLenient(rawText: String, sourceUrl: String): List<CuesWithTiming> {
    val syncCues = try {
        PlayerSubtitleCueParser.parseFromText(rawText, sourceUrl)
            .filter { it.text.isNotBlank() && it.startTimeMs >= 0L }
            .sortedBy { it.startTimeMs }
    } catch (_: Exception) {
        emptyList()
    }
    if (syncCues.isEmpty()) return emptyList()

    val out = ArrayList<CuesWithTiming>(syncCues.size)
    for (i in syncCues.indices) {
        val startUs = syncCues[i].startTimeMs * 1_000L
        val endUs = (syncCues[i].endTimeMs * 1_000L).coerceAtLeast(startUs + 1L)
        val durationUs = (endUs - startUs).coerceAtLeast(1L)
        val cue = Cue.Builder().setText(syncCues[i].text).build()
        out.add(CuesWithTiming(listOf(cue), startUs, durationUs))
    }
    return out
}

/** Cues active at [positionUs]; [cues] must be sorted by start time (early exit). */
internal fun collectActiveSidecarCues(
    cues: List<CuesWithTiming>,
    positionUs: Long
): List<Cue> {
    if (cues.isEmpty()) return emptyList()
    val active = ArrayList<Cue>(4)
    for (entry in cues) {
        if (entry.startTimeUs > positionUs) break
        val end = when {
            entry.endTimeUs != C.TIME_UNSET -> entry.endTimeUs
            entry.durationUs != C.TIME_UNSET -> entry.startTimeUs + entry.durationUs
            else -> Long.MAX_VALUE
        }
        if (positionUs < end) {
            active.addAll(entry.cues)
        }
    }
    return active
}

private fun activeCueSignature(cues: List<Cue>): Long {
    if (cues.isEmpty()) return EMPTY_CUE_SIGNATURE
    var hash = cues.size.toLong()
    for (cue in cues) {
        hash = 31L * hash + (cue.text?.hashCode()?.toLong() ?: 0L)
        hash = 31L * hash + cue.line.toBits().toLong()
        hash = 31L * hash + cue.position.toBits().toLong()
        hash = 31L * hash + cue.lineAnchor.toLong()
        hash = 31L * hash + cue.positionAnchor.toLong()
        hash = 31L * hash + cue.size.toBits().toLong()
    }
    return hash
}

private const val SIDECAR_RENDER_INTERVAL_MS = 100L
private const val EMPTY_CUE_SIGNATURE = 0x4E5556494FL // "NUVIO"
