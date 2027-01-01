package com.nuvio.tv.data.local

/**
 * Spec 172 S2 (D1, sandbox spec-172-subtitle-style stages settings, hc, hc-rows, player): one press
 * sets a whole look. A preset writes only these six fields; font, vertical offset, outline width
 * and the HDR style stay the viewer's. No preset is stored: one reads as picked while the style
 * matches it ([matching]). Standard is the defaults.
 */
enum class SubtitleStylePreset(
    val size: Int,
    val bold: Boolean,
    val textColor: Int,
    val backgroundColor: Int,
    val edgeStyle: SubtitleEdgeStyle,
    val outlineColor: Int = BLACK
) {
    STANDARD(SubtitleStyleSettings.DEFAULT_SIZE, false, WHITE, 0, SubtitleEdgeStyle.OUTLINE),
    LARGE(150, true, WHITE, 0, SubtitleEdgeStyle.OUTLINE),
    /** Yellow on a 75 % black box, the TV caption standard look. */
    HIGH_CONTRAST(120, true, 0xFFFFFF00.toInt(), 0xBF000000.toInt(), SubtitleEdgeStyle.NONE),
    /** Light grey with a drop shadow: less glare in a dark room. */
    SOFT(SubtitleStyleSettings.DEFAULT_SIZE, false, 0xFFD9D9D9.toInt(), 0, SubtitleEdgeStyle.DROP_SHADOW);

    /** The style's fields match; the outline colour counts only while the edge is Outline (it draws nothing else). */
    fun matches(style: SubtitleStyleSettings): Boolean =
        style.size == size &&
            style.bold == bold &&
            style.textColor == textColor &&
            style.backgroundColor == backgroundColor &&
            style.edgeStyle == edgeStyle &&
            (edgeStyle != SubtitleEdgeStyle.OUTLINE || style.outlineColor == outlineColor)

    companion object {
        /** The preset the style reads as, or null (the viewer changed a row since). */
        fun matching(style: SubtitleStyleSettings): SubtitleStylePreset? = entries.firstOrNull { it.matches(style) }
    }
}

private const val WHITE = 0xFFFFFFFF.toInt()
private const val BLACK = 0xFF000000.toInt()
