package com.nuvio.tv.ui.screens.cast

import com.nuvio.tv.core.tmdb.ACTING_DEPARTMENT
import com.nuvio.tv.core.util.RealUiStrings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Spec 192 T1c.4: a TMDB department's English label is TMDB's own name. */
class TmdbDepartmentsTest {

    @Test
    fun `every known department reads as TMDB sends it in English`() {
        listOf(
            ACTING_DEPARTMENT, "Art", "Camera", "Costume & Make-Up", "Creator", "Crew", "Directing", "Editing",
            "Lighting", "Production", "Sound", "Visual Effects", "Writing"
        ).forEach { name ->
            val res = requireNotNull(tmdbDepartmentRes(name)) { name }
            assertEquals(name, RealUiStrings.get(res).replace("&amp;", "&"))
        }
    }

    @Test
    fun `an unknown department has no label`() {
        assertNull(tmdbDepartmentRes("Puppetry"))
    }
}
