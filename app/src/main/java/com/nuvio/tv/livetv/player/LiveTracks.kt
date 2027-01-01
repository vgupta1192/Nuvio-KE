package com.nuvio.tv.livetv.player

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import com.nuvio.tv.core.player.TrackFormatNames
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * A subtitle or sound track by what the stream says about it, so a pick is found again in a reloaded
 * stream or the channel's next one. [nth] tells tracks with the same [label] and [language] apart. Both are
 * null when the stream gives neither ("und" counts as none).
 */
data class LiveTrackId(val label: String?, val language: String?, val nth: Int = 0)

/**
 * The playing channel's tracks this TV can play (Spec 225 D3), in the stream's order; [subtitle] is the one
 * shown (null = off), [audio] the one heard. [audioFormats] words the sound format of the [audios] whose stream
 * tells it ("AAC Stereo"); no part of a track's identity, as the channel's next stream may carry another.
 */
data class LiveTracks(
    val subtitles: List<LiveTrackId> = emptyList(),
    val audios: List<LiveTrackId> = emptyList(),
    val subtitle: LiveTrackId? = null,
    val audio: LiveTrackId? = null,
    val audioFormats: Map<LiveTrackId, String> = emptyMap()
) {
    companion object {
        val NONE = LiveTracks()
    }
}

/**
 * The viewer's subtitle and sound picks (Spec 225 D3): they last until another channel is tuned or playback
 * stops, over every reload and stream change of the channel. A pick the playing stream lacks shows as off (its
 * usual sound) and comes back with a stream that has it.
 */
@OptIn(UnstableApi::class)
internal class LiveTrackPicks {
    private val _shown = MutableStateFlow(LiveTracks.NONE)
    val shown: StateFlow<LiveTracks> = _shown.asStateFlow()

    private var channelKey: String? = null
    private var subtitle: LiveTrackId? = null
    private var audio: LiveTrackId? = null

    /** [key] is being tuned: another channel starts with subtitles off and its usual sound. */
    fun onTune(key: String) {
        if (key != channelKey) forget()
        channelKey = key
    }

    /** Playback stopped: nothing is shown or remembered. */
    fun onStop() {
        forget()
        hide()
    }

    private fun forget() {
        subtitle = null
        audio = null
    }

    /** Nothing plays; the picks stay for when the channel does again. */
    fun hide() {
        _shown.value = LiveTracks.NONE
    }

    /** The playing stream's [tracks] are known. */
    fun onTracks(tracks: Tracks) {
        val subtitles = choices(tracks, C.TRACK_TYPE_TEXT)
        val audios = choices(tracks, C.TRACK_TYPE_AUDIO)
        _shown.value = LiveTracks(
            subtitles = subtitles.map { it.id },
            audios = audios.map { it.id },
            subtitle = subtitles.pick(subtitle)?.id,
            audio = (audios.pick(audio) ?: audios.firstOrNull { it.group.isSelected })?.id,
            audioFormats = audios.mapNotNull { choice -> choice.audioFormat()?.let { choice.id to it } }.toMap()
        )
    }

    /** One of the [shown] subtitles, null = off. */
    fun pickSubtitle(id: LiveTrackId?) {
        if (id != null && id !in _shown.value.subtitles) return
        subtitle = id
        _shown.update { it.copy(subtitle = id) }
    }

    /** One of the [shown] sound tracks. */
    fun pickAudio(id: LiveTrackId) {
        if (id !in _shown.value.audios) return
        audio = id
        _shown.update { it.copy(audio = id) }
    }

    /** [base] playing the picks found in [tracks]: without one, text off (whatever the stream marks default or forced) and the usual sound. */
    fun parameters(base: TrackSelectionParameters, tracks: Tracks): TrackSelectionParameters {
        val text = choices(tracks, C.TRACK_TYPE_TEXT).pick(subtitle)
        val sound = choices(tracks, C.TRACK_TYPE_AUDIO).pick(audio)
        return base.buildUpon()
            .clearOverridesOfType(C.TRACK_TYPE_TEXT)
            .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, text == null)
            .apply { listOfNotNull(text, sound).forEach { addOverride(TrackSelectionOverride(it.group.mediaTrackGroup, it.index)) } }
            .build()
    }

    /** One pickable [group]: the versions in it are the same track at other bitrates, [index] the best this TV plays. */
    private class Choice(val id: LiveTrackId, val group: Tracks.Group, val index: Int)

    /** Codec and channels in the film player's words; null when the stream tells neither. */
    private fun Choice.audioFormat(): String? {
        val format = group.getTrackFormat(index)
        return listOfNotNull(
            TrackFormatNames.formatNameFromMime(format.sampleMimeType),
            TrackFormatNames.getChannelLayoutName(format.channelCount)
        ).joinToString(" ").ifEmpty { null }
    }

    private fun List<Choice>.pick(id: LiveTrackId?): Choice? = id?.let { firstOrNull { choice -> choice.id == it } }

    private fun choices(tracks: Tracks, type: Int): List<Choice> {
        val seen = mutableMapOf<LiveTrackId, Int>()
        return tracks.groups.filter { it.type == type }.mapNotNull { group ->
            val index = (0..<group.length).filter { group.isTrackSupported(it) }.maxByOrNull { group.getTrackFormat(it).bitrate }
                ?: return@mapNotNull null
            val format = group.getTrackFormat(index)
            val id = LiveTrackId(
                label = format.label?.trim()?.ifEmpty { null },
                language = format.language?.takeIf { it.isNotBlank() && it != C.LANGUAGE_UNDETERMINED }
            )
            val nth = seen.getOrDefault(id, 0)
            seen[id] = nth + 1
            Choice(id.copy(nth = nth), group, index)
        }
    }
}
