package com.nuvio.tv.core.recommendations

import android.app.Application
import com.nuvio.tv.LocaleCache
import com.nuvio.tv.domain.model.WatchProgress
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Spec 192 D9 (T4b): a Watch Next row shows a stored English "Episode N" in the app language, and the
 * fingerprint it stores is the one a rebuild recomputes under that language (else the row never rewrites,
 * or rewrites on every rebuild).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ProgramBuilderLanguageTest {

    private val savedTag = LocaleCache.localeTag

    @After
    fun restore() {
        LocaleCache.localeTag = savedTag
    }

    @Test
    fun `untitled episode is shown in the app language with a matching fingerprint`() {
        val builder = ProgramBuilder(RuntimeEnvironment.getApplication())
        val progress = episode(title = "Episode 3")

        LocaleCache.localeTag = "de"
        val german = builder.buildWatchNextProgram(progress)
        assertEquals("Folge 3", german.episodeTitle)
        assertEquals(watchNextFingerprint(progress), german.internalProviderFlag1)

        LocaleCache.localeTag = "en"
        val english = builder.buildWatchNextProgram(progress)
        assertEquals("Episode 3", english.episodeTitle)
        assertEquals(watchNextFingerprint(progress), english.internalProviderFlag1)
    }

    @Test
    fun `a real episode title is kept as is`() {
        LocaleCache.localeTag = "de"
        val program = ProgramBuilder(RuntimeEnvironment.getApplication()).buildWatchNextProgram(episode(title = "Pilot"))
        assertEquals("Pilot", program.episodeTitle)
    }

    private fun episode(title: String) = WatchProgress(
        contentId = "tt1",
        contentType = "series",
        name = "Show",
        poster = null,
        backdrop = null,
        logo = null,
        videoId = "tt1:1:3",
        season = 1,
        episode = 3,
        episodeTitle = title,
        position = 10_000L,
        duration = 60_000L,
        lastWatched = 1_000L
    )
}
