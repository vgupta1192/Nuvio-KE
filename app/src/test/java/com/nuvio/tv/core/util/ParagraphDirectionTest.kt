package com.nuvio.tv.core.util

import org.junit.Assert.assertEquals
import org.junit.Test

/** Toast text in an RTL app language starts with one RLM; LTR text is untouched (Spec 192 D12). */
class ParagraphDirectionTest {

    @Test
    fun rtlTextGetsOneLeadingRlm() {
        assertEquals("\u200FNuvio KE متصل", withParagraphDirection("Nuvio KE متصل", rtl = true))
        assertEquals("\u200F42 ملفًا", withParagraphDirection("\u200F42 ملفًا", rtl = true))
    }

    @Test
    fun ltrTextIsUnchanged() {
        assertEquals("Nuvio KE connected", withParagraphDirection("Nuvio KE connected", rtl = false))
    }
}
