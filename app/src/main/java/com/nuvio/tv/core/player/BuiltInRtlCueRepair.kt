package com.nuvio.tv.core.player

import android.text.SpannableString
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import androidx.media3.common.text.Cue
import com.nuvio.tv.core.player.PlayerSubtitleRtlFix.ReorderMode

/**
 * Right-to-left repair for built-in tracks, whose cues arrive one by one (Spec 216 D9, D18). [PlayerSubtitleRtlFix]'s
 * session judges the track as they come; Arabic goes by that alone. Hebrew differs from it in two ways:
 * - Until the session finds the track displaced as a whole, only a line that starts with a displaced mark is repaired,
 *   from the first one on. The helper's mode for mixed tracks goes by more than that and would move the dash that ends
 *   a correct line, or a bracket that closes on the next.
 * - A line keeps its word order. The helper would turn "?Netflix X" into "X Netflix?", taking the Latin word as
 *   displaced with the mark. It sees no Latin words here, only stand-ins it reads as right-to-left ones.
 */
internal class BuiltInRtlCueRepair {

    private val session = PlayerSubtitleRtlFix.newSession()
    private var sessionTrackKey: String? = null
    private val learnedTexts = HashSet<String>()

    /** [trackKey] changes with the track on screen; null when the player cannot name it (Live TV): nothing is learned. */
    fun fix(cue: Cue, trackKey: String?): Cue {
        val text = cue.text ?: return cue
        if (trackKey != sessionTrackKey) {
            sessionTrackKey = trackKey
            session.reset()
            learnedTexts.clear()
        }
        // Once each: the player hands a cue over twice, and again after a rewind, and one odd line must not count as two.
        if (trackKey != null && learnedTexts.add(text.toString())) session.fixText(text)
        val profile = session.profile
        // A track stored backwards as a whole: its Latin words do have to change places with the rest.
        val byTheTrackAlone = profile.reorder == ReorderMode.FULLY_VISUAL || text.none { it in HEBREW } || text.any { it in ARABIC }
        val fixed = when {
            byTheTrackAlone -> PlayerSubtitleRtlFix.fixText(text, profile) ?: return cue
            profile.reorder == ReorderMode.BOUNDARY_SWAPPED -> showLatin(PlayerSubtitleRtlFix.fixText(hideLatin(text), profile) ?: return cue)
            else -> showLatin(fixDisplacedLines(hideLatin(text), profile))
        }
        return cue.buildUpon().setText(fixed).build()
    }

    /** Repairs the lines that start with a displaced mark; the others are only set right to left. */
    private fun fixDisplacedLines(text: CharSequence, profile: PlayerSubtitleRtlFix.Profile): CharSequence {
        val displaced = profile.copy(reorder = ReorderMode.MIXED_BOUNDARY)
        val inOrder = profile.copy(reorder = ReorderMode.LOGICAL)
        val out: Appendable = if (text is Spanned) SpannableStringBuilder() else StringBuilder()
        var start = 0
        while (true) {
            val end = text.indexOf('\n', start).let { if (it < 0) text.length else it }
            val line = text.subSequence(start, end)
            out.append(PlayerSubtitleRtlFix.fixLine(line, if (startsWithDisplacedMark(line)) displaced else inOrder))
            if (end == text.length) break
            out.append('\n')
            start = end + 1
        }
        return if (out is Spanned) out as CharSequence else out.toString()
    }

    private fun startsWithDisplacedMark(line: CharSequence): Boolean {
        val mark = line.trimStart()
        if (mark.isEmpty() || mark.startsWith("..")) return false // a line may start with dots
        return mark[0] in ".,?!:;)]}»"
    }

    /** Only in lines with Hebrew: an English line of the same cue must not read as right-to-left. */
    private fun hideLatin(text: CharSequence): CharSequence = text.withSameSpans(
        text.toString().split('\n').joinToString("\n") { line ->
            if (line.none { it in HEBREW }) line
            else LATIN_WORD.replace(line) { word -> word.value.map { it + STAND_IN_OFFSET }.joinToString("") }
        }
    )

    private fun showLatin(text: CharSequence): CharSequence = text.withSameSpans(
        text.map { if (it in STAND_INS) it - STAND_IN_OFFSET else it }.joinToString("")
    )

    /** [changed] has this text's length, so its styling fits as it is. */
    private fun CharSequence.withSameSpans(changed: String): CharSequence {
        if (this !is Spanned) return changed
        return SpannableString(changed).also { TextUtils.copySpansFrom(this, 0, length, Any::class.java, it, 0) }
    }

    private companion object {
        val HEBREW = '\u05D0'..'\u05EA'
        val ARABIC = '\u0600'..'\u06FF'

        /** With the digits in it: the helper would take the 4 of "4K" for a number of its own. */
        val LATIN_WORD = Regex("[0-9]*[A-Za-z][0-9A-Za-z]*")

        /** A run of Arabic-block letters, one per Latin letter or digit; a cue that holds real ones never gets here. */
        const val STAND_IN_OFFSET = '\u0671' - '0'
        val STAND_INS = '\u0671'..('z' + STAND_IN_OFFSET)
    }
}
