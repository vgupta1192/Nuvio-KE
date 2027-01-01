package com.nuvio.tv.ui.util

/**
 * [text] in a first-strong isolate (FSI … PDI): content text (a channel name, a programme title or category) joined
 * into one line with other text lays out in its own direction without reordering its neighbours, so "90's Kids" or
 * "Hey Arnold!" in an Arabic line keeps its digits and punctuation in place (Spec 192 D12, Spec 198 F3).
 */
internal fun bidiIsolate(text: String): String = "\u2068$text\u2069"
