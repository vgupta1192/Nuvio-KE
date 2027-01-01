package com.nuvio.tv.core.server

import org.junit.Assert.assertEquals
import org.junit.Test

/** Phone pages' <html> attributes follow the app language (Spec 192 D13, sheet P1). */
class HtmlLangDirTest {

    @Test
    fun rtlLanguageGetsRtl() {
        assertEquals("""lang="ar" dir="rtl"""", htmlLangDir("ar", rtl = true))
    }

    @Test
    fun ltrLanguageGetsLtr() {
        assertEquals("""lang="pt-BR" dir="ltr"""", htmlLangDir("pt-BR", rtl = false))
        assertEquals(htmlLangDir("en", rtl = false), HTML_LANG_DIR_EN)
    }
}
