package com.nuvio.tv.ui.screens.addon

import android.content.Context
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.nuvio.tv.MainDispatcherRule
import com.nuvio.tv.R
import com.nuvio.tv.core.network.AddonHostGuard
import com.nuvio.tv.core.network.NetworkResult
import com.nuvio.tv.core.network.tls.AddonCertPinKeeper
import com.nuvio.tv.core.network.tls.AddonCertProbe
import com.nuvio.tv.core.network.tls.AddonCertProbeResult
import com.nuvio.tv.core.network.tls.AddonCertTrustAction
import com.nuvio.tv.core.health.AddonHealthStore
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.core.qr.QrCodeGenerator
import com.nuvio.tv.core.server.AddonConfigServer
import com.nuvio.tv.core.server.AddonWebConfigMode
import com.nuvio.tv.core.server.DeviceIpAddress
import com.nuvio.tv.core.server.PageState
import com.nuvio.tv.core.server.PendingAddonChange
import com.nuvio.tv.core.server.configServerJson
import com.nuvio.tv.core.sync.HomeCatalogSettingsSyncService
import com.nuvio.tv.data.local.CollectionsDataStore
import com.nuvio.tv.data.local.LayoutPreferenceDataStore
import com.nuvio.tv.data.local.ProfileDataStoreFactory
import com.nuvio.tv.data.local.TestPreferencesDataStore
import com.nuvio.tv.domain.model.Addon
import com.nuvio.tv.domain.model.CatalogDescriptor
import com.nuvio.tv.domain.model.Collection
import com.nuvio.tv.domain.model.CollectionFolder
import com.nuvio.tv.domain.model.ContentType
import com.nuvio.tv.domain.model.TmdbCollectionFilters
import com.nuvio.tv.domain.model.TmdbCollectionMediaType
import com.nuvio.tv.domain.model.TmdbCollectionSource
import com.nuvio.tv.domain.model.TmdbCollectionSourceType
import com.nuvio.tv.domain.model.UserProfile
import com.nuvio.tv.domain.repository.AddonRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.slot
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * L5-09/30 / FR-25: confirming a QR proposal writes the synced disabled-key list once
 * (the proposal's addon-catalog keys, then its collection keys) and pushes once.
 * L5-b (QB2): removals are the served page's addons the proposal dropped.
 * Spec 31 P-Addons-2: Reload addon fetches the manifest once per press and reports the result.
 * Spec 68 X7: Install / Review certificate on a server whose certificate is refused.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AddonManagerConfirmTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val disabledKey = stringPreferencesKey("disabled_home_catalog_keys")
    private val orderKey = stringPreferencesKey("home_catalog_order_keys")
    private val addonUrl = "https://addon.example"
    private val two = "addon_movie_two"
    private val collectionKey = "collection_c"

    /** Every distinct value the disabled-key list took, one entry per write that changed it. */
    private val disabledWrites = mutableListOf<String?>()
    private val store = object : TestPreferencesDataStore() {
        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
            val before = value[disabledKey]
            return super.updateData(transform).also { after ->
                if (after[disabledKey] != before) disabledWrites += after[disabledKey]
            }
        }
    }
    private val homeSync = mockk<HomeCatalogSettingsSyncService>(relaxed = true)
    private val installed = MutableStateFlow(listOf(addon()))
    private val addonRepository = mockk<AddonRepository>(relaxed = true)
    private val certProbe = mockk<AddonCertProbe>()
    private val certTrustAction = mockk<AddonCertTrustAction>(relaxed = true)
    /** Runs every install inside its exemption, like the real keeper; records the calls. */
    private val certPinKeeper = mockk<AddonCertPinKeeper>(relaxed = true).also { keeper ->
        coEvery { keeper.withInstallExemption<Any?>(any(), any()) } coAnswers {
            secondArg<suspend () -> Any?>().invoke()
        }
    }
    private val pageState = slot<() -> PageState>()
    private val context = mockk<Context>(relaxed = true).also {
        // loadLogoBytes swallows this; a relaxed InputStream would loop forever in readBytes.
        every { it.resources.openRawResource(any()) } throws IllegalStateException("no resources in unit tests")
        // Reload results, told apart by text.
        every { it.getString(R.string.addon_reload_failed, any()) } returns "failed"
        every { it.getString(R.string.addon_reload_done, any()) } returns "reloaded"
    }
    private val onChangeProposed = slot<(PendingAddonChange) -> Unit>()
    private val configServer = mockk<AddonConfigServer>(relaxed = true)
    private val storedCollections = MutableStateFlow<List<Collection>>(emptyList())

    private fun startServer() {
        mockkObject(DeviceIpAddress, QrCodeGenerator, AddonConfigServer.Companion)
        every { DeviceIpAddress.get(any()) } returns "192.0.2.1"
        every { QrCodeGenerator.generate(any(), any(), any()) } returns mockk(relaxed = true)
        every {
            AddonConfigServer.startOnAvailablePort(
                any(), any(), capture(pageState), capture(onChangeProposed), any(), any(), any(), any(), any()
            )
        } returns configServer
    }

    private suspend fun storedList(key: Preferences.Key<String>): List<String> =
        store.data.first()[key]?.let { Json.decodeFromString<List<String>>(it) }.orEmpty()

    @After
    fun tearDown() {
        unmockkAll()
    }

    @Test
    fun `confirm writes the disabled keys once and pushes once`() = runTest(mainDispatcherRule.dispatcher) {
        startServer()
        val viewModel = viewModel()
        advanceUntilIdle()
        viewModel.startQrMode(AddonWebConfigMode.FULL)
        onChangeProposed.captured(
            PendingAddonChange(
                served = pageState.captured(),
                proposedUrls = listOf(addonUrl),
                proposedDisabledCatalogKeys = listOf(two),
                proposedDisabledCollectionKeys = listOf(collectionKey)
            )
        )

        viewModel.confirmPendingChange()
        advanceUntilIdle()

        val expected = """["$two","$collectionKey"]"""
        assertEquals(listOf<String?>(expected), disabledWrites)
        assertEquals(expected, store.value[disabledKey])
        verify(exactly = 1) { homeSync.triggerPush() }
    }

    @Test
    fun `a reject once the save has started changes nothing`() = runTest(mainDispatcherRule.dispatcher) {
        startServer()
        val viewModel = viewModel()
        advanceUntilIdle()
        viewModel.startQrMode(AddonWebConfigMode.FULL)
        val save = PendingAddonChange(served = pageState.captured(), proposedUrls = listOf(addonUrl))
        onChangeProposed.captured(save)

        viewModel.confirmPendingChange()
        viewModel.rejectPendingChange()
        assertNotNull(viewModel.uiState.value.pendingChange)
        advanceUntilIdle()

        verify(exactly = 0) { configServer.rejectChange(any()) }
        verify(exactly = 1) { configServer.confirmChange(save.id) }
    }

    @Test
    fun `an addon that loaded after the page was served is not removed`() = runTest(mainDispatcherRule.dispatcher) {
        val late = "https://late.example"
        val other = "https://other.example"
        installed.value = listOf(addon(), addon(other))
        startServer()
        val viewModel = viewModel()
        advanceUntilIdle()
        viewModel.startQrMode(AddonWebConfigMode.FULL)
        val served = pageState.captured() // the phone loads the page: addon + other; late still loading
        installed.value = listOf(addon(), addon(other), addon(late))
        runCurrent()

        onChangeProposed.captured(PendingAddonChange(served = served, proposedUrls = listOf(addonUrl)))
        assertEquals(listOf(other), viewModel.uiState.value.pendingChange?.removedUrls)
        viewModel.confirmPendingChange()
        advanceUntilIdle()

        coVerify(exactly = 1) { addonRepository.spliceAddonOrder(listOf(addonUrl), listOf(other)) }
    }

    @Test
    fun `showing the last hidden catalog again is a change, a save without the list is not`() =
        runTest(mainDispatcherRule.dispatcher) {
            store.edit { it[disabledKey] = """["$two"]""" }
            startServer()
            val viewModel = viewModel()
            advanceUntilIdle()
            viewModel.startQrMode(AddonWebConfigMode.FULL)
            val save = PendingAddonChange(served = pageState.captured(), proposedUrls = listOf(addonUrl))

            onChangeProposed.captured(save)
            assertEquals(emptyList<String>(), viewModel.uiState.value.pendingChange?.enabledCatalogNames)
            assertEquals(listOf(two), viewModel.uiState.value.pendingChange?.proposedDisabledCatalogKeys)
            onChangeProposed.captured(save.copy(proposedDisabledCatalogKeys = emptyList()))
            assertEquals(listOf("two • Addon"), viewModel.uiState.value.pendingChange?.enabledCatalogNames)
            viewModel.confirmPendingChange()
            advanceUntilIdle()

            assertEquals(emptyList<String>(), storedList(disabledKey))
        }

    @Test
    fun `a save keeps the order and hidden state of catalogs the page did not show, but not a removed addon's`() =
        runTest(mainDispatcherRule.dispatcher) {
            val off = "https://off.example"
            val offGone = "https://offgone.example"
            val late = "https://late.example"
            installed.value = listOf(addon(), addon(off).copy(enabled = false), addon(offGone).copy(enabled = false))
            val one = "addon_movie_one"
            store.edit {
                it[orderKey] = """["${late}_movie_one","$two","${off}_movie_two","$one","${offGone}_movie_one","mdblist_7"]"""
                // $two is hidden under its old key format; the page shows it as hidden and the user shows it again.
                it[disabledKey] = """["${addonUrl}_movie_two_two","${off}_movie_one","${offGone}_movie_one","${late}_movie_two","mdblist_7"]"""
            }
            startServer()
            val viewModel = viewModel()
            advanceUntilIdle()
            viewModel.startQrMode(AddonWebConfigMode.FULL)
            val served = pageState.captured()
            assertEquals(listOf(two, one), served.catalogs.map { it.key })
            assertEquals(listOf(true, false), served.catalogs.map { it.isDisabled })
            installed.value = installed.value + addon(late)
            runCurrent()
            // The real one emits the shorter list before it returns.
            coEvery { addonRepository.spliceAddonOrder(any(), any()) } coAnswers {
                installed.value = installed.value.filterNot { it.baseUrl in secondArg<List<String>>() }
                delay(1) // the screen has seen it
            }

            onChangeProposed.captured(
                PendingAddonChange(
                    served = served,
                    proposedUrls = listOf(addonUrl, off),
                    proposedCatalogOrderKeys = listOf(one, two),
                    proposedDisabledCatalogKeys = listOf(one)
                )
            )
            val pending = viewModel.uiState.value.pendingChange!!
            assertEquals(listOf(offGone), pending.removedUrls)
            assertEquals(listOf("one • Addon"), pending.disabledCatalogNames)
            assertEquals(listOf("two • Addon"), pending.enabledCatalogNames)
            viewModel.confirmPendingChange()
            advanceUntilIdle()

            assertEquals(
                listOf("${late}_movie_one", one, "mdblist_7", two, "${off}_movie_two"),
                storedList(orderKey)
            )
            assertEquals(
                setOf(one, "${off}_movie_one", "${late}_movie_two", "mdblist_7"),
                storedList(disabledKey).toSet()
            )
        }

    @Test
    fun `a TMDB source's exclude filters survive the trip to the phone page and back`() =
        runTest(mainDispatcherRule.dispatcher) {
            val filters = TmdbCollectionFilters(
                withGenres = "28",
                withoutGenres = "16",
                withoutKeywords = "9715",
                withoutCompanies = "2",
                withoutWatchProviders = "8|337"
            )
            val source = TmdbCollectionSource(
                sourceType = TmdbCollectionSourceType.DISCOVER,
                title = "Action",
                mediaType = TmdbCollectionMediaType.MOVIE,
                filters = filters
            )
            storedCollections.value = listOf(
                Collection(id = "c", title = "Mine", folders = listOf(CollectionFolder(id = "f", title = "F", sources = listOf(source))))
            )
            startServer()
            val viewModel = viewModel()
            advanceUntilIdle()
            viewModel.startQrMode(AddonWebConfigMode.FULL)

            val json = configServerJson.encodeToString(pageState.captured().collections)
            val back = CollectionsDataStore(context, mockk(), mockk(relaxed = true)).importFromJson(json)

            assertEquals(filters, (back.single().folders.single().sources.single() as TmdbCollectionSource).filters)
        }

    @Test
    fun `the page names each catalog's addon and catalog id, underscores included`() =
        runTest(mainDispatcherRule.dispatcher) {
            installed.value = listOf(addon().copy(id = "org.my_addon"))
            startServer()
            val viewModel = viewModel()
            advanceUntilIdle()
            viewModel.startQrMode(AddonWebConfigMode.FULL)

            val catalog = pageState.captured().catalogs.first()
            assertEquals("org.my_addon" to "one", catalog.addonId to catalog.catalogId)
        }

    @Test
    fun `the phone page closes at its time limit, but not under a save waiting for an answer`() =
        runTest(mainDispatcherRule.dispatcher) {
            startServer()
            val viewModel = viewModel()
            advanceUntilIdle()

            viewModel.startQrMode(AddonWebConfigMode.FULL)
            onChangeProposed.captured(PendingAddonChange(served = pageState.captured(), proposedUrls = listOf(addonUrl)))
            advanceTimeBy(AddonManagerViewModel.QR_LIFETIME - 1.minutes)
            assertTrue(viewModel.uiState.value.qrKeepsScreenOn)
            advanceTimeBy(2.minutes)
            // The question stays, but the TV may sleep, which ends the page (ON_STOP).
            assertTrue(viewModel.uiState.value.isQrModeActive)
            assertNotNull(viewModel.uiState.value.pendingChange)
            assertFalse(viewModel.uiState.value.qrKeepsScreenOn)
            viewModel.rejectPendingChange()
            runCurrent()
            assertFalse(viewModel.uiState.value.isQrModeActive)
            verify(exactly = 1) { configServer.stop() }

            viewModel.startQrMode(AddonWebConfigMode.FULL)
            advanceTimeBy(AddonManagerViewModel.QR_LIFETIME - 1.minutes)
            assertTrue(viewModel.uiState.value.isQrModeActive)
            advanceTimeBy(2.minutes)
            assertFalse(viewModel.uiState.value.isQrModeActive)
        }

    @Test
    fun `a confirm past the time limit lets the phone read the answer, and never closes a page opened since`() =
        runTest(mainDispatcherRule.dispatcher) {
            startServer()
            val second = mockk<AddonConfigServer>(relaxed = true)
            val viewModel = viewModel()
            advanceUntilIdle()

            viewModel.startQrMode(AddonWebConfigMode.FULL)
            val save = PendingAddonChange(served = pageState.captured(), proposedUrls = listOf(addonUrl))
            onChangeProposed.captured(save)
            advanceTimeBy(AddonManagerViewModel.QR_LIFETIME + 1.minutes)
            viewModel.confirmPendingChange()
            advanceTimeBy(1.seconds)
            verify(exactly = 1) { configServer.confirmChange(save.id) }
            verify(exactly = 0) { configServer.stop() }

            viewModel.stopQrMode()
            every {
                AddonConfigServer.startOnAvailablePort(any(), any(), any(), any(), any(), any(), any(), any(), any())
            } returns second
            viewModel.startQrMode(AddonWebConfigMode.FULL)
            advanceTimeBy(1.minutes)
            assertTrue(viewModel.uiState.value.isQrModeActive)
            verify(exactly = 0) { second.stop() }
        }

    @Test
    fun `reload fetches once, ignores a second press while running, and reports`() =
        runTest(mainDispatcherRule.dispatcher) {
            val gate = CompletableDeferred<NetworkResult<Addon>>()
            coEvery { addonRepository.fetchAddon(addonUrl) } coAnswers { gate.await() }
            val viewModel = viewModel()
            advanceUntilIdle()

            viewModel.reloadAddon(addon())
            viewModel.reloadAddon(addon())
            runCurrent() // advanceUntilIdle would run the clock past the reload timeout
            assertNull(viewModel.uiState.value.transientMessage)
            gate.complete(NetworkResult.Error("down"))
            advanceUntilIdle()

            coVerify(exactly = 1) { addonRepository.fetchAddon(addonUrl) }
            verify { context.getString(R.string.addon_reload_failed, "Addon") }
            assertEquals("failed", viewModel.uiState.value.transientMessage)
        }

    @Test
    fun `a successful reload reports reloaded`() = runTest(mainDispatcherRule.dispatcher) {
        coEvery { addonRepository.fetchAddon(addonUrl) } returns NetworkResult.Success(addon())
        val viewModel = viewModel()
        advanceUntilIdle()

        viewModel.reloadAddon(addon())
        advanceUntilIdle()

        assertEquals("reloaded", viewModel.uiState.value.transientMessage)
    }

    private val certUrl = "https://nas.lan:8443/key"

    private fun untrusted() = AddonCertProbeResult.Untrusted(
        host = "nas.lan", port = 8443, leaf = mockk(relaxed = true), sha256 = "AB".repeat(32),
        reason = AddonCertProbeResult.Reason.SELF_SIGNED, shownName = null, previous = null
    )

    private fun certificateError() = NetworkResult.Error("cert", certificate = true)

    @Test
    fun `Install on a refused certificate opens the panel, Trust stores it and the install goes on`() =
        runTest(mainDispatcherRule.dispatcher) {
            val probed = untrusted()
            coEvery { addonRepository.fetchAddon(certUrl) } returnsMany listOf(certificateError(), NetworkResult.Success(addon(certUrl)))
            coEvery { certProbe.probe(certUrl) } returns probed
            val viewModel = viewModel()
            advanceUntilIdle()

            viewModel.onInstallUrlChange(certUrl)
            viewModel.installAddon()
            advanceUntilIdle()
            assertEquals(probed, viewModel.uiState.value.certificatePanel?.probed)
            assertNull(viewModel.uiState.value.certificatePanel?.addonName)
            assertNull(viewModel.uiState.value.certificatePanel?.addonUrl) // focus returns to Install
            coVerify(exactly = 0) { addonRepository.addAddon(any()) }

            viewModel.onCertificateDecision(trust = true)
            advanceUntilIdle()

            coVerify(exactly = 1) { certTrustAction.trust(probed) }
            coVerify(exactly = 1) { addonRepository.addAddon(certUrl) }
            assertNull(viewModel.uiState.value.certificatePanel)
            assertFalse(viewModel.uiState.value.isInstalling)
        }

    @Test
    fun `Cancel on the panel installs nothing and ends the attempt`() = runTest(mainDispatcherRule.dispatcher) {
        coEvery { addonRepository.fetchAddon(certUrl) } returns certificateError()
        coEvery { certProbe.probe(certUrl) } returns untrusted()
        val viewModel = viewModel()
        advanceUntilIdle()

        viewModel.onInstallUrlChange(certUrl)
        viewModel.installAddon()
        advanceUntilIdle()
        viewModel.onCertificateDecision(trust = false)
        advanceUntilIdle()

        coVerify(exactly = 0) { certTrustAction.trust(any()) }
        coVerify(exactly = 0) { addonRepository.addAddon(any()) }
        coVerify(exactly = 1) { addonRepository.fetchAddon(certUrl) }
        assertNull(viewModel.uiState.value.certificatePanel)
        assertFalse(viewModel.uiState.value.isInstalling)
    }

    @Test
    fun `Review certificate on an unreachable server shows its line and no panel`() = runTest(mainDispatcherRule.dispatcher) {
        coEvery { certProbe.probe(certUrl) } returns AddonCertProbeResult.NoCertificate
        every { context.getString(R.string.addon_cert_unreachable, "nas.lan:8443") } returns "unreachable"
        val viewModel = viewModel()
        advanceUntilIdle()

        viewModel.reviewCertificate(addon(certUrl))
        advanceUntilIdle()

        assertNull(viewModel.uiState.value.certificatePanel)
        assertEquals("unreachable", viewModel.uiState.value.transientMessage)
        assertTrue(viewModel.uiState.value.transientMessageIsError)
    }

    @Test
    fun `Review certificate names the addon in the panel, Keep paused trusts nothing`() =
        runTest(mainDispatcherRule.dispatcher) {
            coEvery { certProbe.probe(certUrl) } returns untrusted()
            val viewModel = viewModel()
            advanceUntilIdle()

            viewModel.reviewCertificate(addon(certUrl))
            advanceUntilIdle()
            assertNotNull(viewModel.uiState.value.certificatePanel)
            assertEquals("Addon", viewModel.uiState.value.certificatePanel?.addonName)
            viewModel.onCertificateDecision(trust = false)
            advanceUntilIdle()

            coVerify(exactly = 0) { certTrustAction.trust(any()) }
            assertNull(viewModel.uiState.value.certificatePanel)
        }

    @Test
    fun `the Addons page prunes on open, and Install's Trust runs inside the install exemption`() =
        runTest(mainDispatcherRule.dispatcher) {
            val probed = untrusted()
            coEvery { addonRepository.fetchAddon(certUrl) } returnsMany listOf(certificateError(), NetworkResult.Success(addon(certUrl)))
            coEvery { certProbe.probe(certUrl) } returns probed
            var exemptionHeld = false
            var trustedInsideExemption = false
            coEvery { certPinKeeper.withInstallExemption<Any?>(certUrl, any()) } coAnswers {
                exemptionHeld = true
                try {
                    secondArg<suspend () -> Any?>().invoke()
                } finally {
                    exemptionHeld = false
                }
            }
            coEvery { certTrustAction.trust(probed) } coAnswers { trustedInsideExemption = exemptionHeld }
            val viewModel = viewModel()
            advanceUntilIdle()
            coVerify(exactly = 1) { certPinKeeper.prune() }

            viewModel.onInstallUrlChange(certUrl)
            viewModel.installAddon()
            advanceUntilIdle()
            viewModel.onCertificateDecision(trust = true)
            advanceUntilIdle()

            coVerify(exactly = 1) { certTrustAction.trust(probed) }
            assertTrue(trustedInsideExemption)
        }

    @Test
    fun `a second Install or Review while the panel is open is ignored`() = runTest(mainDispatcherRule.dispatcher) {
        val probed = untrusted()
        coEvery { addonRepository.fetchAddon(certUrl) } returns certificateError()
        coEvery { certProbe.probe(certUrl) } returns probed
        val viewModel = viewModel()
        advanceUntilIdle()

        viewModel.onInstallUrlChange(certUrl)
        viewModel.installAddon()
        advanceUntilIdle()
        viewModel.installAddon()
        viewModel.reviewCertificate(addon(certUrl))
        advanceUntilIdle()

        coVerify(exactly = 1) { certProbe.probe(any()) }
        val panel = viewModel.uiState.value.certificatePanel
        assertNotNull(panel) // still the Install's panel
        assertNull(panel?.addonName)
    }

    @Test
    fun `Review then Trust stores it with no line after, focus returning to the row`() =
        runTest(mainDispatcherRule.dispatcher) {
            val probed = untrusted()
            coEvery { certProbe.probe(certUrl) } returns probed
            val viewModel = viewModel()
            advanceUntilIdle()

            viewModel.reviewCertificate(addon(certUrl))
            advanceUntilIdle()
            assertEquals(certUrl, viewModel.uiState.value.certificatePanel?.addonUrl)
            viewModel.onCertificateDecision(trust = true)
            advanceUntilIdle()

            coVerify(exactly = 1) { certTrustAction.trust(probed) }
            assertNull(viewModel.uiState.value.transientMessage) // D11 Q9
        }

    @Test
    fun `Install on a server that passes now, or shows different certificates, shows its line and never the panel`() =
        runTest(mainDispatcherRule.dispatcher) {
            coEvery { addonRepository.fetchAddon(certUrl) } returns certificateError()
            coEvery { certProbe.probe(certUrl) } returnsMany listOf(
                AddonCertProbeResult.VerifiesNow, AddonCertProbeResult.Inconsistent
            )
            every { context.getString(R.string.addon_cert_verifies_now, "nas.lan:8443") } returns "now"
            every { context.getString(R.string.addon_cert_inconsistent, "nas.lan:8443") } returns "different"
            val viewModel = viewModel()
            advanceUntilIdle()
            viewModel.onInstallUrlChange(certUrl)

            viewModel.installAddon()
            advanceUntilIdle()
            assertEquals("now", viewModel.uiState.value.transientMessage)
            assertFalse(viewModel.uiState.value.transientMessageIsError)
            viewModel.clearTransientMessage()
            viewModel.installAddon()
            advanceUntilIdle()
            assertEquals("different", viewModel.uiState.value.transientMessage)
            assertTrue(viewModel.uiState.value.transientMessageIsError)

            assertNull(viewModel.uiState.value.certificatePanel)
            coVerify(exactly = 0) { certTrustAction.trust(any()) }
            coVerify(exactly = 0) { addonRepository.addAddon(any()) }
            assertFalse(viewModel.uiState.value.isInstalling)
        }

    private fun viewModel(): AddonManagerViewModel {
        val profileManager = mockk<ProfileManager>(relaxed = true)
        every { profileManager.activeProfileId } returns MutableStateFlow(1)
        every { profileManager.profiles } returns MutableStateFlow(
            listOf(UserProfile(id = 1, name = "Parent", avatarColorHex = "#000000"))
        )
        val factory = mockk<ProfileDataStoreFactory>()
        every { factory.get(any(), any()) } returns store

        every { addonRepository.getInstalledAddons() } returns installed
        val collections = mockk<CollectionsDataStore>(relaxed = true)
        every { collections.collections } returns storedCollections
        val healthStore = mockk<AddonHealthStore>(relaxed = true)
        every { healthStore.levels } returns flowOf(emptyMap())

        return AddonManagerViewModel(
            addonRepository = addonRepository,
            layoutPreferenceDataStore = LayoutPreferenceDataStore(factory, profileManager),
            collectionsDataStore = collections,
            collectionSyncService = mockk(relaxed = true),
            homeCatalogSettingsSyncService = homeSync,
            startupSyncService = mockk(relaxed = true),
            profileManager = profileManager,
            tmdbCollectionSourceResolver = mockk(relaxed = true),
            context = context,
            healthStore = healthStore,
            hostGuard = AddonHostGuard(nowMs = { 0L }, wallNowMs = { 0L }),
            certProbe = certProbe,
            certTrustAction = certTrustAction,
            certPinKeeper = certPinKeeper
        )
    }

    private fun addon(url: String = addonUrl) = Addon(
        id = if (url == addonUrl) "addon" else url,
        name = "Addon",
        version = "1",
        description = null,
        logo = null,
        baseUrl = url,
        catalogs = listOf("one", "two").map { id ->
            CatalogDescriptor(type = ContentType.MOVIE, id = id, name = id)
        },
        types = listOf(ContentType.MOVIE),
        resources = emptyList()
    )
}
