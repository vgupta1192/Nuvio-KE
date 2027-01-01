package com.nuvio.tv.core.server

import org.junit.Assert.assertEquals
import org.junit.Test

/** Spec 192 T1b.5: the phone page's count forms, one per plural category the rules reach. */
class JsPluralFormsTest {

    @Test
    fun `English rules give one and other in first-count order`() {
        val forms = jsPluralForms(
            category = { if (it == 1) "one" else "other" },
            text = { if (it == 1) "%d issue" else "%d issues" }
        )
        assertEquals("{other:'%d issues',one:'%d issue'}", forms)
    }

    @Test
    fun `every category a count under 200 reaches is listed once`() {
        // Russian-shaped cardinal rules: one (1, 21...), few (2-4, 22-24...), many (the rest).
        val russian: (Int) -> String = { n ->
            when {
                n % 10 == 1 && n % 100 != 11 -> "one"
                n % 10 in 2..4 && n % 100 !in 12..14 -> "few"
                else -> "many"
            }
        }
        val forms = jsPluralForms(category = russian, text = { "%d ${russian(it)}" })
        assertEquals("{many:'%d many',one:'%d one',few:'%d few'}", forms)
    }

    @Test
    fun `form text is escaped for a single-quoted JS string`() {
        val forms = jsPluralForms(category = { "other" }, text = { "%d l'issue" })
        assertEquals("{other:'%d l\\'issue'}", forms)
    }
}
