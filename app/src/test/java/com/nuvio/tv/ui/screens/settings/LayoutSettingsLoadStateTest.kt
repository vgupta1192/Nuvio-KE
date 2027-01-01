package com.nuvio.tv.ui.screens.settings

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import com.nuvio.tv.MainDispatcherRule
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.core.qr.QrCodeGenerator
import com.nuvio.tv.core.server.DeviceIpAddress
import com.nuvio.tv.core.server.StreamBadgeConfigServer
import com.nuvio.tv.core.streams.StreamBadgeSettings
import com.nuvio.tv.core.sync.HomeCatalogSettingsSyncService
import com.nuvio.tv.data.local.LayoutPreferenceDataStore
import com.nuvio.tv.data.local.ProfileDataStoreFactory
import com.nuvio.tv.data.local.StreamBadgeSettingsDataStore
import com.nuvio.tv.data.local.TestPreferencesDataStore
import com.nuvio.tv.data.local.TrailerSettingsDataStore
import com.nuvio.tv.domain.model.TrailerAutoplayMode
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import io.mockk.verify
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import kotlin.time.Duration.Companion.minutes

/** Spec 31 S7d: rows wait for stored values; the placeholders equal the stores' defaults. */
class LayoutSettingsLoadStateTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    @After
    fun tearDown() = unmockkAll()

    /** A store whose data never emits: its bindings never load. */
    private object SilentStore : DataStore<Preferences> {
        override val data: Flow<Preferences> = flow { awaitCancellation() }
        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
            error("not written in this test")
    }

    private val sync = mockk<HomeCatalogSettingsSyncService>(relaxed = true)

    private fun viewModel(
        silentFeature: String? = null,
        badgeSettings: Flow<StreamBadgeSettings> = flowOf(StreamBadgeSettings()),
        layoutStore: TestPreferencesDataStore = TestPreferencesDataStore()
    ): LayoutSettingsViewModel {
        // The stores' stateIn flows call the factory from Dispatchers.IO.
        val stores = ConcurrentHashMap<String, DataStore<Preferences>>()
        val factory = mockk<ProfileDataStoreFactory>()
        every { factory.get(any(), any()) } answers {
            val feature = secondArg<String>()
            stores.computeIfAbsent("${firstArg<Int>()}/$feature") {
                when {
                    feature == silentFeature -> SilentStore
                    feature == "layout_settings" -> layoutStore
                    else -> TestPreferencesDataStore()
                }
            }
        }
        val profileManager = mockk<ProfileManager>(relaxed = true)
        every { profileManager.activeProfileId } returns MutableStateFlow(1)
        val badges = mockk<StreamBadgeSettingsDataStore>(relaxed = true)
        every { badges.settings } returns badgeSettings
        val context = mockk<Context>(relaxed = true)
        // A relaxed InputStream reads 0 bytes forever; the VM swallows this and has no logo.
        every { context.resources.openRawResource(any()) } throws RuntimeException("no resources in JVM tests")
        return LayoutSettingsViewModel(
            context = context,
            layoutPreferenceDataStore = LayoutPreferenceDataStore(factory, profileManager),
            streamBadgeSettingsDataStore = badges,
            trailerSettingsDataStore = TrailerSettingsDataStore(factory, profileManager),
            metaRepository = mockk(relaxed = true),
            homeCatalogSettingsSyncService = sync
        )
    }

    @Test
    fun `loads once every preference has emitted`() = runTest(mainDispatcherRule.dispatcher) {
        val vm = viewModel()
        advanceUntilIdle()
        assertTrue(vm.uiState.value.loaded)
    }

    @Test
    fun `one silent store keeps the screen unloaded`() = runTest(mainDispatcherRule.dispatcher) {
        val vm = viewModel(silentFeature = "trailer_settings")
        advanceUntilIdle()
        assertFalse(vm.uiState.value.loaded)
    }

    @Test
    fun `silent stream badge settings keep the screen unloaded`() = runTest(mainDispatcherRule.dispatcher) {
        val vm = viewModel(badgeSettings = emptyFlow())
        advanceUntilIdle()
        assertFalse(vm.uiState.value.loaded)
    }

    @Test
    fun `the trailer mode and preview delay events reach the store and come back`() = runTest(mainDispatcherRule.dispatcher) {
        val vm = viewModel()
        advanceUntilIdle()
        vm.onEvent(LayoutSettingsEvent.SetTrailerAutoplayMode(TrailerAutoplayMode.CARD))
        vm.onEvent(LayoutSettingsEvent.SetTrailerCardPreviewDelaySeconds(7))
        advanceUntilIdle()
        assertEquals(TrailerAutoplayMode.CARD, vm.uiState.value.trailerAutoplayMode)
        assertEquals(7, vm.uiState.value.trailerCardPreviewDelaySeconds)
    }

    @Test
    fun `the calendar switch is on by default and reaches the store and comes back`() = runTest(mainDispatcherRule.dispatcher) {
        val layoutStore = TestPreferencesDataStore()
        val vm = viewModel(layoutStore = layoutStore)
        val key = booleanPreferencesKey("calendar_enabled")
        advanceUntilIdle()
        assertTrue(vm.uiState.value.calendarEnabled)
        // Default-on is a read-time default: an untouched store holds no value for the key.
        assertNull(layoutStore.value[key])

        vm.onEvent(LayoutSettingsEvent.SetCalendarEnabled(false))
        advanceUntilIdle()
        assertFalse(vm.uiState.value.calendarEnabled)
        assertEquals(false, layoutStore.value[key])

        vm.onEvent(LayoutSettingsEvent.SetCalendarEnabled(true))
        advanceUntilIdle()
        assertTrue(vm.uiState.value.calendarEnabled)
        assertEquals(true, layoutStore.value[key])
    }

    @Test
    fun `synchronous first values during init still load exactly once init ends`() {
        // Main.immediate-like: every collector runs inside bindTo, before later bindings register.
        // The class rule's finished() resets Main afterwards.
        Dispatchers.setMain(UnconfinedTestDispatcher())
        assertTrue(viewModel().uiState.value.loaded)
        assertFalse(viewModel(silentFeature = "trailer_settings").uiState.value.loaded)
    }

    @Test
    fun `placeholders equal what empty stores read`() = runTest(mainDispatcherRule.dispatcher) {
        val vm = viewModel()
        advanceUntilIdle()
        assertEquals(LayoutSettingsUiState(), vm.uiState.value.copy(loaded = false))
    }

    @Test
    fun `toggling hide-unreleased pushes the home-catalog sync blob`() = runTest(mainDispatcherRule.dispatcher) {
        val vm = viewModel()
        advanceUntilIdle()

        vm.onEvent(LayoutSettingsEvent.SetHideUnreleasedContent(!vm.uiState.value.hideUnreleasedContent))
        advanceUntilIdle()

        verify(exactly = 1) { sync.triggerPush() }
    }

    @Test
    fun `the badge page closes at its time limit, counted from its last start`() = runTest(mainDispatcherRule.dispatcher) {
        val server = mockk<StreamBadgeConfigServer>(relaxed = true)
        mockkObject(DeviceIpAddress, QrCodeGenerator, StreamBadgeConfigServer.Companion)
        every { DeviceIpAddress.get(any()) } returns "10.0.0.2"
        every { QrCodeGenerator.generate(any(), any()) } returns mockk(relaxed = true)
        every { StreamBadgeConfigServer.startOnAvailablePort(any(), any(), any(), any(), any(), any()) } returns server
        val vm = viewModel()
        advanceUntilIdle()

        vm.startStreamBadgeQrMode()
        advanceTimeBy(6.minutes)
        vm.stopStreamBadgeQrMode()
        vm.startStreamBadgeQrMode()
        advanceTimeBy(LayoutSettingsViewModel.STREAM_BADGE_QR_LIFETIME - 1.minutes)
        assertTrue(vm.streamBadgeUiState.value.isQrModeActive)
        advanceTimeBy(2.minutes)
        assertFalse(vm.streamBadgeUiState.value.isQrModeActive)
        verify(exactly = 2) { server.stop() }
    }
}
