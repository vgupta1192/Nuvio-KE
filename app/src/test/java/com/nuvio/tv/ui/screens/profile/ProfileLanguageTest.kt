package com.nuvio.tv.ui.screens.profile

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.saveable.SaveableStateRegistry
import androidx.compose.runtime.setValue
import com.nuvio.tv.LocaleCache
import com.nuvio.tv.ui.CompositionHarness
import com.nuvio.tv.ui.runComposition
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/** Spec 222 X3-05: each way into and out of a profile draws in the right language, with one redraw and only when it differs. */
class ProfileLanguageTest {

    private val savedTag = LocaleCache.localeTag
    private val ownTags = mutableMapOf<Int, String>()
    private var tvTag = ""

    /** MainActivity's part of it: who shows, and an activity that a redraw replaces. */
    private var rememberLast = false
    private var saved: Map<String, List<Any?>>? = null
    private var picker by mutableStateOf(true)
    private var profile by mutableStateOf<Int?>(null)
    private var alive by mutableStateOf(true)
    private var drawn by mutableStateOf("")

    /** Each screen as it first showed, and each redraw. */
    private val seen = mutableListOf<String>()

    @Before
    fun startInTheTvsLanguage() {
        LocaleCache.localeTag = tvTag
    }

    @After
    fun restore() {
        LocaleCache.localeTag = savedTag
    }

    private fun run(block: suspend CompositionHarness.Scope.() -> Unit): List<String> {
        runComposition({
            // The next activity starts from what this one saved. Not key(activity): saved values are found by position.
            if (!alive) {
                LaunchedEffect(Unit) { alive = true }
                return@runComposition
            }
            val registry = remember { SaveableStateRegistry(saved) { true } }
            CompositionLocalProvider(LocalSaveableStateRegistry provides registry) {
                StartOnLastProfile(due = rememberLast, selected = !picker) {
                    profile = SARA
                    picker = false
                }
                val settled = languageSettled(
                    whosWatching = picker,
                    profileId = profile,
                    drawnTag = drawn,
                    tvTag = { tvTag },
                    profileTag = { ownTags[it] },
                    redraw = {
                        seen += "redraw"
                        drawn = LocaleCache.localeTag
                        saved = registry.performSave()
                        alive = false
                    }
                )
                val screen = "${if (picker) "picker" else profile.toString()} in ${drawn.ifEmpty { "tv" }}"
                if (settled && seen.lastOrNull() != screen) seen += screen
            }
        }) {
            rest()
            block()
        }
        return seen.toList()
    }

    /** settle() publishes state written before it, not by the effects it runs: a tag read, then a redraw, take a pass each. */
    private suspend fun CompositionHarness.Scope.rest() = repeat(8) { settle() }

    private suspend fun CompositionHarness.Scope.enter(id: Int) {
        profile = id
        picker = false
        rest()
    }

    private suspend fun CompositionHarness.Scope.whosWatching() {
        picker = true
        rest()
    }

    @Test
    fun `a profile with its own language redraws once in, and once back to Who's watching`() {
        ownTags[SARA] = "ur"
        val seen = run {
            enter(SARA)
            assertEquals("ur", LocaleCache.localeTag)
            whosWatching()
            assertEquals("", LocaleCache.localeTag)
            enter(ARSHAD)
        }
        assertEquals(listOf("picker in tv", "redraw", "$SARA in ur", "redraw", "picker in tv", "$ARSHAD in tv"), seen)
    }

    @Test
    fun `nothing redraws while no profile has a language, or it is the TV's`() {
        tvTag = "de"
        drawn = "de"
        ownTags[SARA] = "de"
        val seen = run {
            enter(ARSHAD)
            whosWatching()
            enter(SARA)
            whosWatching()
        }
        assertEquals(listOf("picker in de", "$ARSHAD in de", "picker in de", "$SARA in de", "picker in de"), seen)
    }

    @Test
    fun `an automatic start on the last profile redraws once and never shows Who's watching`() {
        ownTags[SARA] = "ur"
        picker = false
        val seen = run {
            rest()
            profile = SARA
            rest()
        }
        assertEquals(listOf("redraw", "$SARA in ur"), seen)
    }

    /** Red team 58c5c106: the redraw out of the profile started the last profile again. */
    @Test
    fun `Switch profile stays on Who's watching when the app starts on the last profile by itself`() {
        ownTags[SARA] = "ur"
        rememberLast = true
        val seen = run {
            assertEquals("$SARA in ur", seen.last())
            whosWatching()
        }
        assertEquals(listOf("redraw", "$SARA in ur", "redraw", "picker in tv"), seen.dropWhile { it == "picker in tv" })
    }

    @Test
    fun `a language that arrives while the screens are open waits for the next entry`() {
        val seen = run {
            enter(SARA)
            ownTags[SARA] = "ur"
            rest()
            whosWatching()
            enter(SARA)
        }
        assertEquals(listOf("picker in tv", "$SARA in tv", "picker in tv", "redraw", "$SARA in ur"), seen)
    }

    @Test
    fun `an active id that changes under the open screens leaves them`() {
        ownTags[SARA] = "ur"
        val seen = run {
            enter(SARA)
            profile = ARSHAD
            rest()
        }
        assertEquals(listOf("picker in tv", "redraw", "$SARA in ur", "$ARSHAD in ur"), seen)
    }

    @Test
    fun `an App language changed inside a profile with its own shows at Who's watching`() {
        ownTags[SARA] = "ur"
        val seen = run {
            enter(SARA)
            tvTag = "fr"
            whosWatching()
            enter(ARSHAD)
        }
        assertEquals(listOf("picker in tv", "redraw", "$SARA in ur", "redraw", "picker in fr", "$ARSHAD in fr"), seen)
    }

    private companion object {
        const val ARSHAD = 1
        const val SARA = 2
    }
}
