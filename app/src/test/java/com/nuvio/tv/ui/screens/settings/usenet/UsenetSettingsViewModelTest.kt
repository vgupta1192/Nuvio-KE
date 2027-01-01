package com.nuvio.tv.ui.screens.settings.usenet

import androidx.datastore.preferences.core.byteArrayPreferencesKey
import com.nuvio.tv.MainDispatcherRule
import com.nuvio.tv.core.builtinsources.AccountRead
import com.nuvio.tv.core.builtinsources.BuiltInSourceFlags
import com.nuvio.tv.core.builtinsources.BuiltInSources
import com.nuvio.tv.core.builtinsources.FakeStoreFactory
import com.nuvio.tv.core.builtinsources.FakeVaultCipher
import com.nuvio.tv.core.builtinsources.NewsServer
import com.nuvio.tv.core.builtinsources.NewznabIndexer
import com.nuvio.tv.core.builtinsources.UsenetAccountStore
import com.nuvio.tv.core.builtinsources.UsenetAccounts
import com.nuvio.tv.core.builtinsources.testVault
import com.nuvio.tv.core.builtinsources.usenet.FakeEngineHost
import com.nuvio.tv.core.builtinsources.usenet.IndexerStatus
import com.nuvio.tv.core.builtinsources.usenet.NewznabAuthException
import com.nuvio.tv.core.builtinsources.usenet.NewznabCapabilities
import com.nuvio.tv.core.builtinsources.usenet.ServerTestResult
import com.nuvio.tv.core.builtinsources.usenet.testEngine
import com.nuvio.tv.core.server.UsenetServerForm
import com.nuvio.tv.core.server.UsenetSetupAnswer
import com.nuvio.tv.core.server.UsenetSetupProblem
import com.nuvio.tv.core.server.UsenetSetupSend
import com.nuvio.tv.core.server.UsenetSetupServer
import dagger.Lazy
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Spec 163 U4: the switch and its first-time ask, the panel and its phone page, a phone send landing in the list with
 * its toast, and (U4b) a server's and an indexer's page, removal, and the ways out of an unreadable set-up.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class UsenetSettingsViewModelTest {

    @get:Rule
    val main = MainDispatcherRule()

    @get:Rule
    val tmp = TemporaryFolder()

    private val files by lazy { FakeStoreFactory(tmp.root) }
    private val cipher = FakeVaultCipher()
    private val vault by lazy { testVault(tmp.root, cipher, Dispatchers.Unconfined) }
    private val store by lazy { UsenetAccountStore(files.factory, vault) }
    private val sources by lazy {
        BuiltInSourceFlags(files.factory).let { flags ->
            BuiltInSources(flags, Lazy { store }, Lazy { vault }, Lazy { testEngine(FakeEngineHost(), flags::usenetEnabled) })
        }
    }
    private val profile = MutableStateFlow(1)
    private val servers = mutableListOf<UsenetSetupServer>()
    private var handle: ((UsenetSetupServer, UsenetSetupSend) -> UsenetSetupAnswer)? = null
    private var network = true
    private var serverResult = ServerTestResult.SUCCESS
    private val tested = mutableListOf<NewsServer>()
    private var verifyError: Exception? = null
    private var checkedAt = 0L

    private fun viewModel() = UsenetSettingsViewModel(
        sources = sources,
        activeProfileId = profile,
        indexerStatus = { IndexerStatus(checkedAt, 0) },
        testServer = { tested += it; serverResult },
        verifyIndexer = { verifyError?.let { throw it }; checkedAt = 42 },
        sendsFor = { profileId, onSaved ->
            UsenetPhoneSends(
                testServer = { ServerTestResult.SUCCESS },
                verifyIndexer = {},
                capabilities = { NewznabCapabilities() },
                read = { sources.usenetAccounts(profileId) },
                update = { change -> sources.updateUsenetAccounts(profileId, change) },
                profileName = { "Arshad" },
                onSaved = onSaved,
            )
        },
        startPhone = { h ->
            if (!network) null else {
                handle = h
                var closed = false
                val server = mockk<UsenetSetupServer>(relaxed = true) {
                    every { isClosed } answers { closed }
                    every { close() } answers { closed = true }
                }
                servers += server
                StartedUsenetSetupServer(server, "http://192.0.2.119:8200/u/token${servers.size}/")
            }
        },
        lowMemory = true,
        phoneLifetime = 10.minutes,
    )

    private fun idle() = main.dispatcher.scheduler.runCurrent()

    @Test
    fun `the first turn-on asks, Turn on opens the empty list with its page, and the next turn-on doesn't ask`() {
        val vm = viewModel()
        idle()
        assertEquals(UsenetPaneState(enabled = false, setup = null), vm.state.value)
        // Off: only the flag store was opened.
        assertEquals(setOf(BuiltInSourceFlags.FEATURE), files.opened.map { it.second }.toSet())

        vm.setEnabled(true)
        idle()
        assertTrue(vm.askTurnOn.value)
        assertFalse(vm.state.value!!.enabled)

        vm.confirmTurnOn()
        idle()
        assertEquals(UsenetPaneState(true, UsenetSetupView.Ready(emptyList(), emptyList())), vm.state.value)
        assertTrue(vm.panelOpen.value)
        assertEquals(1, servers.size)
        assertNotNull(vm.phoneUrl.value)

        vm.setEnabled(false)
        idle()
        assertFalse(vm.panelOpen.value)
        assertNull(vm.phoneUrl.value)
        verify { servers[0].close() }
        assertEquals(UsenetPaneState(enabled = false, setup = null), vm.state.value)

        vm.setEnabled(true)
        idle()
        assertFalse(vm.askTurnOn.value)
        assertTrue(vm.state.value!!.enabled)
        assertFalse("a later turn-on doesn't open the panel", vm.panelOpen.value)
    }

    @Test
    fun `Cancel leaves Usenet off`() {
        val vm = viewModel()
        idle()
        vm.setEnabled(true)
        idle()
        vm.cancelTurnOn()
        idle()
        assertFalse(vm.askTurnOn.value)
        assertFalse(vm.state.value!!.enabled)
        assertFalse(runBlocking { sources.usenetEnabled(1) })
    }

    @Test
    fun `a phone send is saved and the list reads it`() {
        runBlocking { sources.setUsenetEnabled(1, true) }
        val vm = viewModel()
        idle()
        vm.openPanel()
        idle()
        val form = UsenetServerForm(host = "news.eweka.nl", port = 563, connections = 20, backup = true, save = true)
        assertEquals(UsenetSetupAnswer.Passed(saved = true), handle!!(servers[0], UsenetSetupSend.Server(form)))
        idle()
        val setup = vm.state.value!!.setup as UsenetSetupView.Ready
        val ref = NewsServer("news.eweka.nl", 563).ref()
        assertEquals(listOf(UsenetServerRow(ref, "Eweka", "news.eweka.nl", 563, true, 20, backup = true)), setup.servers)
        val notice = vm.notice.value as UsenetNotice.PhoneSaved
        assertEquals(UsenetPhoneSaved("Eweka", updated = false), notice.saved)
        vm.noticeShown(notice.seq)
        assertNull(vm.notice.value)

        // u11: the list the page opens on names it, never its secrets.
        val listed = handle!!(servers[0], UsenetSetupSend.List) as UsenetSetupAnswer.Listed
        assertEquals(listOf(ref), listed.list.servers.map { it.ref })
    }

    private fun savedSetUp(): Pair<NewsServer, NewznabIndexer> {
        val server = NewsServer("news.eweka.nl", 563, username = "me", password = "pw", connections = 20)
        val indexer = NewznabIndexer("Nzbgeek", "https://api.nzbgeek.info", apiKey = "key")
        runBlocking {
            sources.setUsenetEnabled(1, true)
            store.save(1, UsenetAccounts(servers = listOf(server), indexers = listOf(indexer)))
        }
        return server to indexer
    }

    @Test
    fun `a server's page tests with the saved login, flips its role and removes it after the ask`() {
        val (server, _) = savedSetUp()
        val vm = viewModel()
        idle()
        vm.openServer(server.ref())
        assertEquals("closed panel: no page", UsenetPanelPage.List(), vm.page.value)
        vm.openPanel()
        idle()
        vm.openServer(server.ref())
        assertEquals(UsenetPanelPage.Server(server.ref()), vm.page.value)

        serverResult = ServerTestResult.AUTH
        vm.testServer(server.ref())
        idle()
        assertEquals("pw", tested.single().password)
        assertEquals(ServerTestResult.AUTH, (vm.serverChecks.value[server.ref()] as ServerCheck.Done).result)

        // The phone fixes the login: the TV's refusal goes.
        handle!!(servers[0], UsenetSetupSend.Server(UsenetServerForm(host = "news.eweka.nl", port = 563, connections = 20, username = "me", password = "new", save = true)))
        assertTrue(vm.serverChecks.value.isEmpty())

        vm.setBackup(server.ref(), backup = true)
        idle()
        assertTrue((vm.state.value!!.setup as UsenetSetupView.Ready).servers.single().backup)
        assertEquals(UsenetPanelPage.Server(server.ref()), vm.page.value)

        vm.askRemove()
        assertEquals(UsenetPanelPage.Remove(server.ref(), server = true), vm.page.value)
        vm.back()
        assertEquals(UsenetPanelPage.Server(server.ref()), vm.page.value)
        vm.askRemove()
        vm.confirmRemove()
        idle()
        assertEquals(UsenetPanelPage.List(), vm.page.value)
        assertTrue((vm.state.value!!.setup as UsenetSetupView.Ready).servers.isEmpty())
        assertTrue((runBlocking { store.read(1) } as AccountRead.Ready).accounts.servers.isEmpty())
        assertTrue("its indexer stays", (runBlocking { store.read(1) } as AccountRead.Ready).accounts.indexers.isNotEmpty())

        vm.back()
        assertFalse(vm.panelOpen.value)
        assertTrue(vm.serverChecks.value.isEmpty())
    }

    @Test
    fun `an indexer's Check now records a pass and shows a refusal, and Back returns to its row`() {
        val (_, indexer) = savedSetUp()
        val vm = viewModel()
        idle()
        vm.openPanel()
        idle()
        vm.openIndexer(indexer.ref())
        verifyError = NewznabAuthException()
        vm.checkIndexer(indexer.ref())
        idle()
        assertEquals(IndexerCheck.Failed(UsenetSetupProblem.AUTH), vm.indexerChecks.value[indexer.ref()])

        verifyError = null
        vm.checkIndexer(indexer.ref())
        idle()
        assertNull(vm.indexerChecks.value[indexer.ref()])
        assertEquals(42L, (vm.state.value!!.setup as UsenetSetupView.Ready).indexers.single().status.checkedAt)

        vm.back()
        assertEquals(UsenetPanelPage.List(indexer.ref()), vm.page.value)
    }

    @Test
    fun `a page whose entry is removed from the phone goes back to the list`() {
        val (server, _) = savedSetUp()
        val vm = viewModel()
        idle()
        vm.openPanel()
        idle()
        vm.openServer(server.ref())
        runBlocking { sources.updateUsenetAccounts(1) { it.withoutServer(server.ref()) } }
        vm.refresh()
        idle()
        assertEquals(UsenetPanelPage.List(), vm.page.value)
    }

    private fun breakEntry() = runBlocking {
        files.stores.getValue(1 to UsenetAccountStore.FEATURE).updateData { prefs ->
            prefs.toMutablePreferences().apply { this[byteArrayPreferencesKey("accounts")] = byteArrayOf(1, 2, 3) }
        }
    }

    @Test
    fun `an unreadable set-up offers Try again and Remove saved servers, asked first, for this profile only`() {
        savedSetUp()
        runBlocking { store.save(2, UsenetAccounts(servers = listOf(NewsServer("news.other.example", 563)))) }
        breakEntry()
        val vm = viewModel()
        idle()
        vm.openFix()
        assertEquals(UsenetFixPanel.UNREADABLE, vm.fix.value)
        vm.tryAgain()
        idle()
        assertEquals("still unreadable: stays open", UsenetFixPanel.UNREADABLE, vm.fix.value)
        vm.askForget()
        assertEquals(UsenetFixPanel.CONFIRM_REMOVE, vm.fix.value)
        vm.fixBack()
        assertEquals(UsenetFixPanel.UNREADABLE, vm.fix.value)
        vm.askForget()
        vm.confirmForget()
        idle()
        assertNull(vm.fix.value)
        assertEquals(UsenetSetupView.Ready(emptyList(), emptyList()), vm.state.value!!.setup)
        assertEquals(AccountRead.None, runBlocking { store.read(1) })
        assertTrue(runBlocking { store.read(2) } is AccountRead.Ready)
    }

    @Test
    fun `a lost key offers Sign in again, which clears every profile's logins`() {
        savedSetUp()
        cipher.keyPresent = false
        val vm = viewModel()
        idle()
        assertEquals(UsenetSetupView.Unreadable(keyMissing = true), vm.state.value!!.setup)
        vm.openFix()
        assertEquals(UsenetFixPanel.SIGN_IN_AGAIN, vm.fix.value)
        vm.fixBack()
        assertNull(vm.fix.value)
        vm.openFix()
        vm.confirmSignInAgain()
        idle()
        assertNull(vm.fix.value)
        assertEquals(UsenetSetupView.Ready(emptyList(), emptyList()), vm.state.value!!.setup)
    }

    @Test
    fun `a send that lands after the panel closed, or the profile changed, answers Closed and saves nothing`() {
        runBlocking { sources.setUsenetEnabled(1, true) }
        val vm = viewModel()
        idle()
        vm.openPanel()
        idle()
        val send = UsenetSetupSend.Server(UsenetServerForm(host = "news.eweka.nl", port = 563, connections = 20, save = true))
        val page = servers[0]
        vm.closePanel()
        assertEquals(UsenetSetupAnswer.Closed, handle!!(page, send))

        vm.openPanel()
        idle()
        profile.value = 2
        idle()
        assertEquals(UsenetSetupAnswer.Closed, handle!!(servers[1], send))
        assertEquals(AccountRead.None, runBlocking { store.read(1) })
    }

    @Test
    fun `the page ends after its lifetime while the panel stays open`() {
        runBlocking { sources.setUsenetEnabled(1, true) }
        val vm = viewModel()
        idle()
        vm.openPanel()
        idle()
        assertNotNull(vm.phoneUrl.value)
        main.dispatcher.scheduler.advanceTimeBy(10.minutes.inWholeMilliseconds + 1)
        idle()
        assertNull(vm.phoneUrl.value)
        assertTrue(servers[0].isClosed)
        assertTrue(vm.panelOpen.value)
    }

    @Test
    fun `an unreadable set-up opens no panel and no page`() {
        runBlocking {
            sources.setUsenetEnabled(1, true)
            store.save(1, UsenetAccounts(servers = listOf(NewsServer("news.example.net", 563))))
        }
        breakEntry()
        val vm = viewModel()
        idle()
        assertEquals(UsenetSetupView.Unreadable(keyMissing = false), vm.state.value!!.setup)
        vm.openPanel()
        idle()
        assertFalse(vm.panelOpen.value)
        assertTrue(servers.isEmpty())
    }

    @Test
    fun `a profile switch closes the panel and reads the other profile`() {
        runBlocking { sources.setUsenetEnabled(1, true) }
        val vm = viewModel()
        idle()
        vm.openPanel()
        idle()
        assertTrue(vm.panelOpen.value)

        profile.value = 2
        idle()
        assertFalse(vm.panelOpen.value)
        verify { servers[0].close() }
        assertEquals(UsenetPaneState(enabled = false, setup = null), vm.state.value)
    }

    @Test
    fun `with no network the panel opens without a QR`() {
        network = false
        runBlocking { sources.setUsenetEnabled(1, true) }
        val vm = viewModel()
        idle()
        vm.openPanel()
        idle()
        assertTrue(vm.panelOpen.value)
        assertNull(vm.phoneUrl.value)
    }
}
