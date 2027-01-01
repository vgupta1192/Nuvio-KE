package com.nuvio.tv.ui.screens.settings

import android.app.Application
import android.content.Context
import android.view.KeyEvent
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.focus.FocusRequester
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.preferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import com.nuvio.tv.LocaleCache
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.data.local.ProfileDataStoreFactory
import com.nuvio.tv.data.local.TestPreferencesDataStore
import com.nuvio.tv.data.local.ThemeDataStore
import com.nuvio.tv.domain.model.UserProfile
import com.nuvio.tv.ui.SCREEN_QUALIFIERS
import com.nuvio.tv.ui.ScreenHarness
import com.nuvio.tv.ui.util.requestFocusAfterFrames
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Spec 222 X3-05: the real Appearance pane, driven with D-pad keys. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = SCREEN_QUALIFIERS)
class ProfileLanguageRowTest {

    @get:Rule
    val screen = ScreenHarness()

    private val savedTag = LocaleCache.localeTag
    private val languageKey = stringPreferencesKey("profile_language_tag")
    private lateinit var store: TestPreferencesDataStore
    private val app: Context get() = RuntimeEnvironment.getApplication()

    @Before
    fun tvInEnglish() {
        app.getSharedPreferences(LocaleCache.PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString(LocaleCache.PREFS_KEY_TAG, "en").commit()
        LocaleCache.localeTag = "en"
    }

    @After
    fun restore() {
        LocaleCache.localeTag = savedTag
    }

    private fun show(profiles: Int, own: String? = null) {
        if (own != null) LocaleCache.localeTag = own
        store = TestPreferencesDataStore(own?.let { preferencesOf(languageKey to it) } ?: emptyPreferences())
        val factory = mockk<ProfileDataStoreFactory>()
        every { factory.get(any(), any()) } returns store
        val profileManager = mockk<ProfileManager>()
        every { profileManager.activeProfileId } returns MutableStateFlow(SARA)
        every { profileManager.profiles } returns MutableStateFlow(
            listOf(UserProfile(SARA, "Sara", "#C2185B"), UserProfile(1, "Arshad", "#1E88E5")).take(profiles)
        )
        val viewModel = ThemeSettingsViewModel(ThemeDataStore(factory, profileManager), profileManager, app)
        screen.show {
            val entry = remember { FocusRequester() }
            ThemeSettingsContent(viewModel = viewModel, initialFocusRequester = entry)
            LaunchedEffect(Unit) { entry.requestFocusAfterFrames() }
        }
        screen.settle()
    }

    /** From the theme swatches: AMOLED mode, App font, App language, Language for this profile. */
    private fun openRow(down: Int) {
        screen.press(KeyEvent.KEYCODE_DPAD_DOWN, times = down)
        screen.press(KeyEvent.KEYCODE_DPAD_CENTER)
    }

    @Test
    fun `the row shows with two profiles, or while the only one has a language`() {
        show(profiles = 2)
        assertTrue(screen.shows("Language for this profile"))
        assertTrue(screen.shows("Only for Sara’s profile"))
        assertTrue(screen.shows("Same as this TV"))
    }

    @Test
    fun `a TV with one profile does not show it`() {
        show(profiles = 1)
        assertTrue(screen.shows("App language"))
        assertFalse(screen.shows("Language for this profile"))
    }

    @Test
    fun `the only profile keeps the row while it has a language`() {
        show(profiles = 1, own = "de")
        assertTrue(screen.shows("Language for this profile"))
        assertTrue(screen.shows("Deutsch"))
    }

    @Test
    fun `a picked language is stored for the profile and used, the TV's stays`() {
        show(profiles = 2)
        openRow(PROFILE_ROW)
        screen.press(KeyEvent.KEYCODE_DPAD_DOWN)
        screen.press(KeyEvent.KEYCODE_DPAD_CENTER)
        val picked = checkNotNull(store.value[languageKey])
        assertEquals(picked, LocaleCache.localeTag)
        assertEquals("en", LocaleCache.tvTag(app))
    }

    @Test
    fun `Same as this TV undoes it`() {
        show(profiles = 2, own = "az")
        openRow(PROFILE_ROW)
        screen.press(KeyEvent.KEYCODE_DPAD_UP)
        screen.press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertNull(store.value[languageKey])
        assertEquals("en", LocaleCache.localeTag)
    }

    @Test
    fun `App language changed by a profile with its own leaves that profile's screen alone`() {
        show(profiles = 2, own = "de")
        openRow(APP_ROW)
        screen.press(KeyEvent.KEYCODE_DPAD_DOWN)
        screen.press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertTrue(LocaleCache.tvTag(app) != "en")
        assertTrue(LocaleCache.tvTag(app).isNotEmpty())
        assertEquals("de", LocaleCache.localeTag)
        assertEquals("de", store.value[languageKey])
    }

    private companion object {
        const val SARA = 2
        const val APP_ROW = 3
        const val PROFILE_ROW = 4
    }
}
