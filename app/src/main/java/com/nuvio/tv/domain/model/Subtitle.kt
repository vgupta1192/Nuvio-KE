package com.nuvio.tv.domain.model

import androidx.compose.runtime.Immutable
import com.nuvio.tv.core.util.languageCodeToName

@Immutable
data class Subtitle(
    val id: String,
    val url: String,
    val lang: String,
    val addonName: String,
    val addonLogo: String?,
    /** Per-subtitle request headers from the addon response; overrides stream headers on download. */
    val headers: Map<String, String>? = null,
    /** The addon's release name for this file (OpenSubtitles movieReleaseName, else its file name). */
    val releaseName: String? = null,
    val releaseGroup: String? = null,
    /** The addon's Stremio `label` for this subtitle (display text, one line, capped); null when absent or blank. */
    val label: String? = null,
    /**
     * The path of a file sent from a phone (Spec 222 X3-09); null for an addon's subtitle. Set by PhoneSubtitleStore
     * alone, and the only mark of such a file: an addon chooses its own [url] and [id].
     */
    val localFile: String? = null
) {
    val isFromPhone: Boolean get() = localFile != null

    fun getDisplayLanguage(unknownLabel: String = "Unknown"): String = languageCodeToName(lang, unknownLabel)

    companion object {
        fun languageCodeToName(code: String, unknownLabel: String = "Unknown"): String =
            com.nuvio.tv.core.util.languageCodeToName(code, unknownLabel)
    }
}
