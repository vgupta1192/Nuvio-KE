package com.nuvio.tv.ui.screens.addon

import android.app.Application
import android.view.KeyEvent
import androidx.activity.compose.BackHandler
import com.nuvio.tv.core.server.AddonWebConfigMode
import com.nuvio.tv.ui.SCREEN_QUALIFIERS
import com.nuvio.tv.ui.ScreenHarness
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Spec 207 S3 (F40): Back on the phone page's overlays, which are popup windows: the QR closes, the question is a Reject. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = SCREEN_QUALIFIERS)
class PhoneManageBackTest {

    @get:Rule
    val screen = ScreenHarness()

    private val calls = mutableListOf<String>()
    private val uiState = MutableStateFlow(AddonManagerUiState(isQrModeActive = true, serverUrl = "http://192.168.1.2:8080"))

    @Test
    fun `Back on the QR closes the phone page`() {
        show()
        screen.press(KeyEvent.KEYCODE_BACK)
        assertEquals(listOf("stop"), calls)
    }

    @Test
    fun `Back on the question rejects the changes and keeps the QR, the next Back closes it`() {
        uiState.update { it.copy(pendingChange = PendingChangeInfo("1", proposedUrls = emptyList(), addedUrls = emptyList(), removedUrls = emptyList())) }
        show()
        screen.press(KeyEvent.KEYCODE_BACK)
        assertEquals(listOf("reject"), calls)
        screen.press(KeyEvent.KEYCODE_BACK)
        assertEquals(listOf("reject", "stop"), calls)
    }

    private fun show() {
        val viewModel = mockk<AddonManagerViewModel>(relaxed = true)
        every { viewModel.uiState } returns uiState
        every { viewModel.webConfigMode } returns AddonWebConfigMode.COLLECTIONS_ONLY
        every { viewModel.stopQrMode() } answers {
            calls += "stop"
            uiState.update { it.copy(isQrModeActive = false, pendingChange = null) }
        }
        every { viewModel.rejectPendingChange() } answers {
            calls += "reject"
            uiState.update { it.copy(pendingChange = null) }
        }
        screen.show {
            // The screen behind must not take the Back.
            BackHandler { calls += "screen" }
            PhoneManageHost(viewModel)
        }
    }
}
