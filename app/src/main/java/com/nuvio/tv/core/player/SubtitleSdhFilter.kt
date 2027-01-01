package com.nuvio.tv.core.player

import androidx.media3.common.text.Cue
import androidx.media3.common.text.CueGroup
import androidx.media3.exoplayer.text.TextOutput

internal object SubtitleSdhFilter {
    private val squareBrackets = Regex("\\[[^]]*][ \\t]*")
    private val parentheses = Regex(
        "(?:\\((?=[A-Za-z0-9 '#.,\\\"\\\\\\-\\r\\n]*\\))(?![0-9]*\\))[^)]*\\)|" +
            "\uFF08(?=[A-Za-z0-9 '#.,\\\"\\\\\\-\\r\\n]*\uFF09)(?![0-9]*\uFF09)[^\uFF09]*\uFF09)[ \\t]*"
    )
    /** A right-to-left line arrives wrapped in these ([PlayerSubtitleRtlFix]). */
    private const val DIRECTION_MARKS = "\u202B\u200F\u202C"
    private val speakerLabel = Regex(
        "(?m)^([$DIRECTION_MARKS]*(?:[ \\t]*-[ \\t]*)?)([A-Za-z0-9 ()'#.,]+|\\[[^]\\r\\n]*]):(?=[\\s$DIRECTION_MARKS]|$)[ \\t]*"
    )
    private val labelWords = Regex("[ \\t]+")

    fun filterCues(cues: List<Cue>): List<Cue> = cues.mapNotNull { cue ->
        val text = cue.text?.toString() ?: return@mapNotNull cue
        val filtered = filterPlainText(text) ?: return@mapNotNull null
        if (filtered == text) cue else cue.buildUpon().setText(filtered).build()
    }

    internal fun filterPlainText(text: String): String? {
        // Spec 48 P5 (upstream NM 7bb59699a): a line ending in a colon is dialogue unless it reads as a label.
        var filtered = speakerLabel.replace(text) { match ->
            val textFollows = text.substring(match.range.last + 1).substringBefore('\n').isNotBlank()
            if (isSpeakerLabel(match.groupValues[2], textFollows)) match.groups[1]?.value.orEmpty() else match.value
        }
        filtered = squareBrackets.replace(filtered, "")
        filtered = parentheses.replace(filtered, "")
        return filtered.lines()
            .filter { line -> line.any { !it.isWhitespace() && it != '-' && it !in DIRECTION_MARKS } }
            .joinToString("\n")
            .takeIf(String::isNotBlank)
    }

    /**
     * "JOHN:" and "[John]:" are always labels. A label in normal case only counts when it reads like a
     * name and the line goes on after it ("John: Hello"), so a sentence that ends in a colon ("He said:")
     * stays.
     */
    internal fun isSpeakerLabel(label: String, textFollows: Boolean): Boolean {
        if (label.startsWith("[")) return true
        if (label.none(Char::isLetter)) return false
        if (label.none(Char::isLowerCase)) return true
        if (!textFollows) return false
        val words = label.trim().split(labelWords)
        return words.size <= 3 && words.none { it.first().isLowerCase() }
    }
}

internal class SdhFilteringTextOutput(
    private val delegate: TextOutput,
    private val enabled: () -> Boolean
) : TextOutput {
    override fun onCues(cueGroup: CueGroup) {
        if (!enabled()) {
            delegate.onCues(cueGroup)
            return
        }
        delegate.onCues(
            CueGroup(SubtitleSdhFilter.filterCues(cueGroup.cues), cueGroup.presentationTimeUs)
        )
    }

    @Suppress("DEPRECATION")
    @Deprecated("Uses the deprecated Media3 callback for text outputs.")
    override fun onCues(cues: List<Cue>) {
        delegate.onCues(if (enabled()) SubtitleSdhFilter.filterCues(cues) else cues)
    }
}
