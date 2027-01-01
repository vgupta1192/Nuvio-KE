package com.nuvio.tv.core.util

import java.util.Locale

/**
 * Pure language-code → display-name resolution (no Android dependencies).
 *
 * G6 layering fix (2026-08-31): moved from ui/util/LanguageUtils.kt so domain
 * (Subtitle) and data (PlayerSettingsDataStore) stop importing the ui layer.
 * ui/util/LanguageUtils.kt keeps only the context-dependent helpers.
 */

internal val LANGUAGE_DISPLAY_OVERRIDES = mapOf(
    "id" to "Indonesia",
    "in" to "Indonesia",
    "ind" to "Indonesia"
)

internal val LANGUAGE_OVERRIDES = mapOf(
    "pt" to "pt",
    "pt-pt" to "pt",
    "pt_pt" to "pt",
    "por" to "pt",
    "pt-br" to "pt-BR",
    "pt_br" to "pt-BR",
    "br" to "pt-BR",
    "pob" to "pt-BR",
    "fre" to "fr",
    "ger" to "de",
    "deu" to "de",
    "dut" to "nl",
    "nld" to "nl",
    "chi" to "zh",
    "zho" to "zh",
    "jpn" to "ja",
    "kor" to "ko",
    "ara" to "ar",
    "hin" to "hi",
    "rus" to "ru",
    "pol" to "pl",
    "spa" to "es",
    "spn" to "es",
    "sp" to "es",
    "spl" to "es-419",
    "es-419" to "es-419",
    "es_419" to "es-419",
    "es-la" to "es-419",
    "es-lat" to "es-419",
    "fra" to "fr",
    "ita" to "it",
    "eng" to "en",
    "swe" to "sv",
    "nor" to "no",
    "dan" to "da",
    "fin" to "fi",
    "tur" to "tr",
    "ell" to "el",
    "gre" to "el",
    "heb" to "he",
    "iw" to "he",
    "tha" to "th",
    "vie" to "vi",
    "ind" to "id",
    "msa" to "ms",
    "may" to "ms",
    "ces" to "cs",
    "cze" to "cs",
    "hun" to "hu",
    "ron" to "ro",
    "rum" to "ro",
    "ukr" to "uk",
    "bul" to "bg",
    "hrv" to "hr",
    "srp" to "sr",
    "slk" to "sk",
    "slo" to "sk",
    "slv" to "sl",
    "zht" to "zh-TW",
    "zhs" to "zh-CN",
    "chi-tw" to "zh-TW",
    "chi-cn" to "zh-CN",
    "zh-tw" to "zh-TW",
    "zh_tw" to "zh-TW",
    "zh-cn" to "zh-CN",
    "zh_cn" to "zh-CN",
    "cat" to "ca",
    "alb" to "sq",
    "sqi" to "sq",
    "bos" to "bs",
    "mac" to "mk",
    "mkd" to "mk",
    "lav" to "lv",
    "lit" to "lt",
    "est" to "et",
    "isl" to "is",
    "ice" to "is",
    "glg" to "gl",
    "baq" to "eu",
    "eus" to "eu",
    "wel" to "cy",
    "cym" to "cy",
    "gle" to "ga",
    "ben" to "bn",
    "tam" to "ta",
    "tel" to "te",
    "mal" to "ml",
    "kan" to "kn",
    "mar" to "mr",
    "pan" to "pa",
    "guj" to "gu",
    "urd" to "ur",
    "fas" to "fa",
    "per" to "fa",
    "amh" to "am",
    "swa" to "sw",
    "zul" to "zu",
    "afr" to "af",
    "mlt" to "mt",
    "bel" to "be",
    "geo" to "ka",
    "kat" to "ka",
    "arm" to "hy",
    "hye" to "hy",
    "aze" to "az",
    "kaz" to "kk",
    "uzb" to "uz",
    "mon" to "mn",
    "khm" to "km",
    "lao" to "lo",
    "mya" to "my",
    "bur" to "my",
    "sin" to "si",
    "nep" to "ne",
    "tgl" to "tl",
    "fil" to "tl"
)

/** English language names → ISO codes for addon subtitles that label tracks by full name. */
internal val LANGUAGE_NAME_ALIASES = mapOf(
    "afrikaans" to "af",
    "albanian" to "sq",
    "amharic" to "am",
    "arabic" to "ar",
    "armenian" to "hy",
    "azerbaijani" to "az",
    "basque" to "eu",
    "belarusian" to "be",
    "bengali" to "bn",
    "bosnian" to "bs",
    "bulgarian" to "bg",
    "burmese" to "my",
    "catalan" to "ca",
    "chinese" to "zh",
    "mandarin" to "zh",
    "croatian" to "hr",
    "czech" to "cs",
    "danish" to "da",
    "dutch" to "nl",
    "english" to "en",
    "estonian" to "et",
    "filipino" to "tl",
    "finnish" to "fi",
    "french" to "fr",
    "galician" to "gl",
    "georgian" to "ka",
    "german" to "de",
    "greek" to "el",
    "gujarati" to "gu",
    "hebrew" to "he",
    "hindi" to "hi",
    "hungarian" to "hu",
    "icelandic" to "is",
    "indonesian" to "id",
    "irish" to "ga",
    "italian" to "it",
    "japanese" to "ja",
    "kannada" to "kn",
    "kazakh" to "kk",
    "khmer" to "km",
    "korean" to "ko",
    "lao" to "lo",
    "latvian" to "lv",
    "lithuanian" to "lt",
    "macedonian" to "mk",
    "malay" to "ms",
    "malayalam" to "ml",
    "maltese" to "mt",
    "marathi" to "mr",
    "mongolian" to "mn",
    "nepali" to "ne",
    "norwegian" to "no",
    "persian" to "fa",
    "polish" to "pl",
    "punjabi" to "pa",
    "romanian" to "ro",
    "russian" to "ru",
    "serbian" to "sr",
    "sinhala" to "si",
    "slovak" to "sk",
    "slovenian" to "sl",
    "swahili" to "sw",
    "swedish" to "sv",
    "tamil" to "ta",
    "telugu" to "te",
    "thai" to "th",
    "turkish" to "tr",
    "ukrainian" to "uk",
    "urdu" to "ur",
    "uzbek" to "uz",
    "vietnamese" to "vi",
    "welsh" to "cy",
    "zulu" to "zu"
)

/**
 * Resolves an English language name inside an already-tokenized subtitle label
 * ("english", "english forced", "forced german"). Longest matching token wins so
 * compound names take priority over fragments; a fragment inside a larger token
 * ("notenglish") never matches because matching is per whole token.
 */
internal fun resolveLanguageNameAlias(tokenized: String): String? {
    if (tokenized.isBlank()) return null
    LANGUAGE_NAME_ALIASES[tokenized]?.let { return it }
    return tokenized.split(' ')
        .filter { it in LANGUAGE_NAME_ALIASES }
        .maxByOrNull { it.length }
        ?.let { LANGUAGE_NAME_ALIASES[it] }
        ?: COUNTRY_LANGUAGE_NAMES.firstOrNull { (name, _) -> " $tokenized ".contains(" $name ") }?.second
}

/**
 * Names built on a country, tried only when no language is named: "Chinese Malaysia" stays Chinese. "Bahasa
 * Indonesia" is found by its second word.
 */
private val COUNTRY_LANGUAGE_NAMES = listOf(
    "indonesia" to "id",
    "malaysian" to "ms",
    "bahasa malaysia" to "ms",
    "bahasa melayu" to "ms"
)

/** Runs of whitespace, compiled once (A8 N3-8, NM d1b9ba4ce): the subtitle menu resolves names per row. */
internal val WHITESPACE_RUN = Regex("\\s+")

/**
 * [code]'s name in [displayLocale], by default the default locale (MainActivity sets it to the app's language).
 * [unknownLabel] names und/unknown: shown text passes the resource; the English default serves matchers and data.
 */
fun languageCodeToName(
    code: String,
    unknownLabel: String = "Unknown",
    displayLocale: Locale = Locale.getDefault()
): String {
    val lowerCode = code.lowercase()
    if (lowerCode == "none") return "None"
    if (lowerCode == "und" || lowerCode == "unknown" || lowerCode == "unk") {
        return unknownLabel
    }
    LANGUAGE_DISPLAY_OVERRIDES[lowerCode]?.let { return it }
    val tokenized = lowerCode
        .replace('_', ' ')
        .replace('-', ' ')
        .replace('.', ' ')
        .replace('/', ' ')
        .replace(WHITESPACE_RUN, " ")
        .trim()
    val bcp47 = LANGUAGE_OVERRIDES[lowerCode]
        ?: LANGUAGE_OVERRIDES[lowerCode.replace('_', '-')]
        ?: resolveLanguageNameAlias(tokenized)
        ?: lowerCode.replace('_', '-')
    LANGUAGE_DISPLAY_OVERRIDES[bcp47]?.let { return it }
    return try {
        val locale = Locale.forLanguageTag(bcp47)
        val name = if (locale.country.isNotEmpty()) {
            val displayName = locale.getDisplayName(displayLocale)
            // Locale.forLanguageTag("es-419") returns country="419" which Android may not resolve
            if (displayName.contains("419")) {
                val langName = locale.getDisplayLanguage(displayLocale)
                    .replaceFirstChar { it.uppercase() }
                "$langName (Latinoamérica)"
            } else {
                displayName
            }
        } else {
            locale.getDisplayLanguage(displayLocale)
        }
        if (name.isNotBlank() && name != bcp47) name.replaceFirstChar { it.uppercase() }
        else code.uppercase()
    } catch (_: Exception) {
        code.uppercase()
    }
}
