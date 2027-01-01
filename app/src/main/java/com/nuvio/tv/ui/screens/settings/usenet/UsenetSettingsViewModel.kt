package com.nuvio.tv.ui.screens.settings.usenet

import android.content.Context
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.nuvio.tv.core.builtinsources.AccountRead
import com.nuvio.tv.core.builtinsources.BuiltInSources
import com.nuvio.tv.core.builtinsources.AccountSaveResult
import com.nuvio.tv.core.builtinsources.NewsServer
import com.nuvio.tv.core.builtinsources.NewznabIndexer
import com.nuvio.tv.core.builtinsources.UsenetAccounts
import com.nuvio.tv.core.builtinsources.usenet.IndexerStatus
import com.nuvio.tv.core.builtinsources.usenet.NewznabClient
import com.nuvio.tv.core.builtinsources.usenet.NntpServerTester
import com.nuvio.tv.core.builtinsources.usenet.ServerTestResult
import com.nuvio.tv.core.player.NuvioExoPlayerPerformanceHelper
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.core.server.DeviceIpAddress
import com.nuvio.tv.core.server.PasteKeyPhonePage
import com.nuvio.tv.core.server.UsenetSetupAnswer
import com.nuvio.tv.core.server.UsenetSetupProblem
import com.nuvio.tv.core.server.UsenetSetupSend
import com.nuvio.tv.core.server.UsenetSetupServer
import com.nuvio.tv.core.server.UsenetSetupWebPage
import dagger.Lazy
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import kotlin.time.Duration
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

private const val TAG = "UsenetSettings"

/** The profile's saved set-up as the pane shows it (only while Usenet is on). */
internal sealed interface UsenetSetupView {
    /** Its rows keep hosts out of [toString]. */
    data class Ready(val servers: List<UsenetServerRow>, val indexers: List<UsenetIndexerRow>) : UsenetSetupView

    /** F6: stored but unreadable now; [keyMissing] = this TV's key is gone (Sign in again, v6 u14). */
    data class Unreadable(val keyMissing: Boolean) : UsenetSetupView
}

/** Where the servers-and-indexers panel is (U4b, v6 u8-u10). */
internal sealed interface UsenetPanelPage {
    /** u4 / u12; [focusRef] = the row focused on coming back from it. */
    data class List(val focusRef: String? = null) : UsenetPanelPage
    data class Server(val ref: String) : UsenetPanelPage
    data class Indexer(val ref: String) : UsenetPanelPage
    /** u10: asked first, Cancel focused. */
    data class Remove(val ref: String, val server: Boolean) : UsenetPanelPage
}

/** A TV test of a saved server (u8 Test sign-in); results last while the panel is open. */
internal sealed interface ServerCheck {
    data object Running : ServerCheck
    data class Done(val result: ServerTestResult, val at: Long) : ServerCheck
}

/** u9 Check now. A pass leaves nothing here: the row's status then reads "checked just now". */
internal sealed interface IndexerCheck {
    data object Running : IndexerCheck
    data class Failed(val problem: UsenetSetupProblem) : IndexerCheck
}

/** The way out of a set-up that can't be read (v6 u13, u14). */
internal enum class UsenetFixPanel { UNREADABLE, CONFIRM_REMOVE, SIGN_IN_AGAIN }

/** A toast over the panel (u12). [seq] tells two equal notices apart. */
internal sealed interface UsenetNotice {
    val seq: Int

    data class PhoneSaved(val saved: UsenetPhoneSaved, override val seq: Int) : UsenetNotice
    data class Failed(override val seq: Int) : UsenetNotice
}

/** [setup] is null while Usenet is off: its store is not opened (F4). */
internal data class UsenetPaneState(val enabled: Boolean, val setup: UsenetSetupView?)

/** A running phone page and its QR address. */
class StartedUsenetSetupServer internal constructor(val server: UsenetSetupServer, val url: String)

/** Starts the Usenet phone page on this TV's LAN address; null with no network or no free port. */
class UsenetSetupServerStarter @Inject constructor(@ApplicationContext private val context: Context) {
    fun start(handle: (UsenetSetupServer, UsenetSetupSend) -> UsenetSetupAnswer): StartedUsenetSetupServer? {
        val ip = DeviceIpAddress.get(context) ?: return null
        val server = UsenetSetupServer.startOnAvailablePort(pageHtml = { UsenetSetupWebPage.html(context) }, handle = handle)
            ?: return null
        return StartedUsenetSetupServer(server, server.url(ip))
    }
}

/**
 * Spec 163 U4: Settings > Usenet (sandbox `spec-163-built-in-sources` stages u1-u5, v6 u8-u14). The switch (the first
 * turn-on of a profile asks first, u3), the servers-and-indexers row, and its panel (u4) with the phone page's QR; in the
 * panel a server's or indexer's own page (test, role, remove; u8-u10). The page runs only while the panel is open on a
 * readable set-up, at most [phoneLifetime]; its requests are answered on the server's handler thread
 * ([UsenetPhoneSends]), the list is read again after each pass and a save shows a toast (u12). A set-up that can't be
 * read offers Try again and Remove (u13), a lost key Sign in again (u14). Main thread otherwise. No secret is held in
 * state: an action reads the saved entry when it runs.
 */
@HiltViewModel
class UsenetSettingsViewModel internal constructor(
    private val sources: BuiltInSources,
    private val activeProfileId: StateFlow<Int>,
    private val indexerStatus: suspend (NewznabIndexer) -> IndexerStatus,
    private val testServer: suspend (NewsServer) -> ServerTestResult,
    private val verifyIndexer: suspend (NewznabIndexer) -> Unit,
    private val sendsFor: (profileId: Int, onSaved: (UsenetPhoneSaved) -> Unit) -> UsenetPhoneSends,
    private val startPhone: ((UsenetSetupServer, UsenetSetupSend) -> UsenetSetupAnswer) -> StartedUsenetSetupServer?,
    /** U3: a TV on the low-RAM tier (up to the 2 GB rung, or unknown) runs the engine at its low-memory setting. */
    val lowMemory: Boolean,
    private val phoneLifetime: Duration,
) : ViewModel() {

    @Inject
    constructor(
        sources: BuiltInSources,
        profileManager: ProfileManager,
        client: Lazy<NewznabClient>,
        tester: Lazy<NntpServerTester>,
        starter: UsenetSetupServerStarter,
        @ApplicationContext context: Context,
    ) : this(
        sources = sources,
        activeProfileId = profileManager.activeProfileId,
        indexerStatus = { client.get().status(it) },
        // A sign-in test never dials a LAN or loopback server (the tester's default rule; playback's policy is U3b's).
        testServer = { tester.get().test(it, allowPrivateNetwork = false) },
        verifyIndexer = { client.get().verify(it) },
        sendsFor = { profileId, onSaved ->
            UsenetPhoneSends(
                testServer = { tester.get().test(it, allowPrivateNetwork = false) },
                verifyIndexer = { client.get().verify(it) },
                capabilities = { client.get().capabilities(it) },
                read = { sources.usenetAccounts(profileId) },
                update = { change -> sources.updateUsenetAccounts(profileId, change) },
                profileName = { profileManager.profiles.value.firstOrNull { it.id == profileId }?.name.orEmpty() },
                onSaved = onSaved,
            )
        },
        startPhone = starter::start,
        lowMemory = NuvioExoPlayerPerformanceHelper.isLowRamTier(
            NuvioExoPlayerPerformanceHelper.getDevicePhysicalRamBytes(context),
        ) != false,
        phoneLifetime = PasteKeyPhonePage.LIFETIME,
    )

    private val _state = MutableStateFlow<UsenetPaneState?>(null)
    /** Null until the first read. */
    internal val state: StateFlow<UsenetPaneState?> = _state.asStateFlow()

    private val _askTurnOn = MutableStateFlow(false)
    /** U3: the first turn-on's dialog is showing. */
    val askTurnOn: StateFlow<Boolean> = _askTurnOn.asStateFlow()

    private val _panelOpen = MutableStateFlow(false)
    val panelOpen: StateFlow<Boolean> = _panelOpen.asStateFlow()

    private val _phoneUrl = MutableStateFlow<String?>(null)
    /** Null while no page runs (no network, no free port, or its lifetime ran out): the panel shows no QR. */
    val phoneUrl: StateFlow<String?> = _phoneUrl.asStateFlow()

    private val _page = MutableStateFlow<UsenetPanelPage>(UsenetPanelPage.List())
    internal val page: StateFlow<UsenetPanelPage> = _page.asStateFlow()

    private val _serverChecks = MutableStateFlow<Map<String, ServerCheck>>(emptyMap())
    internal val serverChecks: StateFlow<Map<String, ServerCheck>> = _serverChecks.asStateFlow()

    private val _indexerChecks = MutableStateFlow<Map<String, IndexerCheck>>(emptyMap())
    internal val indexerChecks: StateFlow<Map<String, IndexerCheck>> = _indexerChecks.asStateFlow()

    private val _fix = MutableStateFlow<UsenetFixPanel?>(null)
    internal val fix: StateFlow<UsenetFixPanel?> = _fix.asStateFlow()

    private val _notice = MutableStateFlow<UsenetNotice?>(null)
    /** Set from the phone page's thread too. */
    internal val notice: StateFlow<UsenetNotice?> = _notice.asStateFlow()
    private val noticeSeq = AtomicInteger()

    private var refreshJob: Job? = null
    private var phoneServer: UsenetSetupServer? = null
    private var phoneLifetimeJob: Job? = null
    /** A running Remove saved servers or Sign in again: a second OK waits for it. */
    private var fixJob: Job? = null
    /** The panel's tests and checks: cancelled with it. */
    private val panelJobs = mutableListOf<Job>()

    /** One phone send at a time, so a slow older send never saves over a newer one that already answered. */
    private val sendLock = Any()

    init {
        viewModelScope.launch {
            activeProfileId.collect {
                closePanel()
                _askTurnOn.value = false
                _fix.value = null
                refresh()
            }
        }
    }

    /** The switch. Off closes the panel at once and leaves the servers saved. */
    fun setEnabled(on: Boolean) {
        val profileId = activeProfileId.value
        viewModelScope.launch {
            if (on && safely { sources.usenetAsked(profileId) } != true) {
                _askTurnOn.value = true
            } else {
                apply(profileId, on, openIfEmpty = false)
            }
        }
    }

    /** U3's Turn on: goes straight to the panel when no server is saved yet. */
    fun confirmTurnOn() {
        if (!_askTurnOn.value) return
        _askTurnOn.value = false
        val profileId = activeProfileId.value
        viewModelScope.launch { apply(profileId, true, openIfEmpty = true) }
    }

    fun cancelTurnOn() {
        _askTurnOn.value = false
    }

    /** Opens the list only on a readable set-up (the phone could not save to any other). */
    fun openPanel() {
        if (_panelOpen.value || _state.value?.setup !is UsenetSetupView.Ready) return
        _page.value = UsenetPanelPage.List()
        _notice.value = null
        _panelOpen.value = true
        openPhone(activeProfileId.value)
    }

    /** ON_STOP, leaving the pane, Back on the list: the phone page ends with the panel. */
    fun closePanel() {
        _panelOpen.value = false
        _page.value = UsenetPanelPage.List()
        val running = panelJobs.toList()
        panelJobs.clear()
        running.forEach { it.cancel() }
        _serverChecks.value = emptyMap()
        _indexerChecks.value = emptyMap()
        closePhone()
    }

    /** u8: OK on a server row. */
    fun openServer(ref: String) {
        if (_panelOpen.value && ready()?.servers?.any { it.ref == ref } == true) _page.value = UsenetPanelPage.Server(ref)
    }

    /** u9: OK on an indexer row. */
    fun openIndexer(ref: String) {
        if (_panelOpen.value && ready()?.indexers?.any { it.ref == ref } == true) _page.value = UsenetPanelPage.Indexer(ref)
    }

    /** Back inside the panel: a page to the list (its row focused), the remove ask to its page, the list closes. */
    fun back() {
        _page.value = when (val page = _page.value) {
            is UsenetPanelPage.List -> return closePanel()
            is UsenetPanelPage.Server -> UsenetPanelPage.List(page.ref)
            is UsenetPanelPage.Indexer -> UsenetPanelPage.List(page.ref)
            is UsenetPanelPage.Remove ->
                if (page.server) UsenetPanelPage.Server(page.ref) else UsenetPanelPage.Indexer(page.ref)
        }
    }

    /** u8/u9 Remove: asks first (u10). */
    fun askRemove() {
        _page.value = when (val page = _page.value) {
            is UsenetPanelPage.Server -> UsenetPanelPage.Remove(page.ref, server = true)
            is UsenetPanelPage.Indexer -> UsenetPanelPage.Remove(page.ref, server = false)
            else -> return
        }
    }

    /** u10 Remove: forgets it on this profile and goes back to the list. */
    fun confirmRemove() {
        val page = _page.value as? UsenetPanelPage.Remove ?: return
        _page.value = UsenetPanelPage.List()
        change { if (page.server) it.withoutServer(page.ref) else it.withoutIndexer(page.ref) }
    }

    /** u8: Use as backup only / Use as a main server; saved at once. */
    fun setBackup(ref: String, backup: Boolean) {
        change { it.withServerRole(ref, backup) }
    }

    /** u8 Test sign-in, with the saved login; the answer goes in the page's head line. */
    fun testServer(ref: String) {
        if (_serverChecks.value[ref] == ServerCheck.Running) return
        val profileId = activeProfileId.value
        _serverChecks.update { it + (ref to ServerCheck.Running) }
        panelJob {
            val server = readyAccounts(profileId)?.servers?.firstOrNull { it.ref() == ref }
            val result = server?.let { safely { testServer(it) } ?: ServerTestResult.UNREACHABLE }
            if (profileId != activeProfileId.value) return@panelJob
            if (result == null) {
                // Removed meanwhile: the read closes the page.
                _serverChecks.update { it - ref }
                refresh()
            } else {
                _serverChecks.update { it + (ref to ServerCheck.Done(result, System.currentTimeMillis())) }
            }
        }
    }

    /** u9 Check now: a pass lifts the pause and sets the check time; a refusal keeps it (the head line says why). */
    fun checkIndexer(ref: String) {
        if (_indexerChecks.value[ref] == IndexerCheck.Running) return
        val profileId = activeProfileId.value
        _indexerChecks.update { it + (ref to IndexerCheck.Running) }
        panelJob {
            val indexer = readyAccounts(profileId)?.indexers?.firstOrNull { it.ref() == ref }
            val problem = if (indexer == null) null else try {
                verifyIndexer(indexer)
                null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                indexerProblem(e)
            }
            if (profileId != activeProfileId.value) return@panelJob
            _indexerChecks.update { if (problem == null) it - ref else it + (ref to IndexerCheck.Failed(problem)) }
            refresh()
        }
    }

    /** OK on the unreadable servers row: u13, or u14 when the key is gone. */
    fun openFix() {
        val setup = _state.value?.setup as? UsenetSetupView.Unreadable ?: return
        _notice.value = null
        _fix.value = if (setup.keyMissing) UsenetFixPanel.SIGN_IN_AGAIN else UsenetFixPanel.UNREADABLE
    }

    /** The toast showed [seq]: a later dialog doesn't show it again. */
    fun noticeShown(seq: Int) {
        _notice.update { if (it?.seq == seq) null else it }
    }

    /** Back or Cancel: the remove ask goes back to u13; the rest close. */
    fun fixBack() {
        _fix.value = if (_fix.value == UsenetFixPanel.CONFIRM_REMOVE) UsenetFixPanel.UNREADABLE else null
    }

    /** u13 Try again: reads it once more; a readable set-up closes the panel. */
    fun tryAgain() = refresh()

    /** u13 Remove saved servers and indexers: asked first. */
    fun askForget() {
        if (_fix.value == UsenetFixPanel.UNREADABLE) _fix.value = UsenetFixPanel.CONFIRM_REMOVE
    }

    /** The ask's Remove: this profile's set-up only. */
    fun confirmForget() {
        if (_fix.value != UsenetFixPanel.CONFIRM_REMOVE || fixJob?.isActive == true) return
        val profileId = activeProfileId.value
        fixJob = viewModelScope.launch {
            val removed = safely { sources.forgetUsenetAccounts(profileId) } == true
            if (profileId != activeProfileId.value) return@launch
            _fix.value = if (removed) null else UsenetFixPanel.UNREADABLE
            if (!removed) notify { UsenetNotice.Failed(it) }
            refresh()
        }
    }

    /** u14 Sign in again: clears every profile's Usenet logins and this TV's key (F6). */
    fun confirmSignInAgain() {
        if (_fix.value != UsenetFixPanel.SIGN_IN_AGAIN || fixJob?.isActive == true) return
        val profileId = activeProfileId.value
        fixJob = viewModelScope.launch {
            val reset = safely { sources.resetAccounts() } != null
            if (profileId != activeProfileId.value) return@launch
            // A failure keeps the ask open, so its toast has a panel to show over.
            if (reset) _fix.value = null else notify { UsenetNotice.Failed(it) }
            refresh()
        }
    }

    /**
     * A TV-side change (role, remove) under the one update lock; a failure says so, the read shows the rest. Not a panel
     * job: closing the panel right after Remove never cuts the save.
     */
    private fun change(block: (UsenetAccounts) -> UsenetAccounts) {
        val profileId = activeProfileId.value
        viewModelScope.launch {
            val result = try {
                sources.updateUsenetAccounts(profileId, block)
            } catch (e: CancellationException) {
                throw e
            } catch (_: UsenetEntryGoneException) {
                // Already gone (removed from the phone): the read shows it.
                null
            } catch (e: Exception) {
                Log.w(TAG, "Usenet settings change failed (${e.javaClass.simpleName})")
                AccountSaveResult.FAILED
            }
            if (profileId != activeProfileId.value) return@launch
            if (result == AccountSaveResult.FAILED) notify { UsenetNotice.Failed(it) }
            refresh()
        }
    }

    private fun panelJob(block: suspend () -> Unit) {
        val job = viewModelScope.launch { block() }
        // Main.immediate may already have run it to the end.
        if (job.isCompleted) return
        panelJobs += job
        job.invokeOnCompletion { panelJobs.remove(job) }
    }

    private fun notify(notice: (Int) -> UsenetNotice) {
        _notice.value = notice(noticeSeq.incrementAndGet())
    }

    private fun ready(): UsenetSetupView.Ready? = _state.value?.setup as? UsenetSetupView.Ready

    private suspend fun readyAccounts(profileId: Int): UsenetAccounts? =
        (safely { sources.usenetAccounts(profileId) } as? AccountRead.Ready)?.accounts

    /** Reads the flag and, while on, the set-up again. */
    fun refresh() {
        refreshJob?.cancel()
        refreshJob = viewModelScope.launch { read(activeProfileId.value) }
    }

    override fun onCleared() {
        closePhone()
    }

    private suspend fun apply(profileId: Int, on: Boolean, openIfEmpty: Boolean) {
        if (!on) closePanel()
        safely { sources.setUsenetEnabled(profileId, on) }
        refreshJob?.cancel()
        read(profileId)
        val setup = _state.value?.setup
        if (openIfEmpty && setup is UsenetSetupView.Ready && setup.servers.isEmpty()) openPanel()
    }

    private suspend fun read(profileId: Int) {
        val enabled = safely { sources.usenetEnabled(profileId) } == true
        val setup = if (!enabled) null else when (val read = safely { sources.usenetAccounts(profileId) }) {
            // Null: turned off since the flag was read; the next read shows it.
            null -> null
            AccountRead.None -> UsenetSetupView.Ready(emptyList(), emptyList())
            is AccountRead.Ready -> UsenetSetupView.Ready(
                servers = read.accounts.servers.map { it.row() },
                indexers = read.accounts.indexers.map { indexer ->
                    val status = safely { indexerStatus(indexer) } ?: IndexerStatus(0, 0)
                    UsenetIndexerRow(indexer.ref(), indexer.name, indexer.endpoint()?.host ?: indexer.url, status)
                },
            )
            is AccountRead.Unreadable -> UsenetSetupView.Unreadable(read.keyMissing)
        }
        if (profileId != activeProfileId.value) return
        _state.value = UsenetPaneState(enabled, setup)
        if (_panelOpen.value && setup !is UsenetSetupView.Ready) closePanel()
        if (setup is UsenetSetupView.Ready) {
            // A page whose entry went (removed from the phone, say) goes back to the list.
            val ref = when (val page = _page.value) {
                is UsenetPanelPage.List -> null
                is UsenetPanelPage.Server -> page.ref.takeUnless { r -> setup.servers.any { it.ref == r } }
                is UsenetPanelPage.Indexer -> page.ref.takeUnless { r -> setup.indexers.any { it.ref == r } }
                is UsenetPanelPage.Remove -> page.ref.takeUnless { r ->
                    if (page.server) setup.servers.any { it.ref == r } else setup.indexers.any { it.ref == r }
                }
            }
            if (ref != null) _page.value = UsenetPanelPage.List()
        }
        // The fix panels belong to their state: a readable set-up, or the other kind of unreadable, closes them.
        val fix = _fix.value
        if (fix != null) {
            val keyMissing = (setup as? UsenetSetupView.Unreadable)?.keyMissing
            if (keyMissing == null || keyMissing != (fix == UsenetFixPanel.SIGN_IN_AGAIN)) _fix.value = null
        }
    }

    private fun openPhone(profileId: Int) {
        closePhone()
        val sends = sendsFor(profileId) { saved ->
            // A phone save may have fixed the login or key a TV test refused: its old result would mislead.
            _serverChecks.value = emptyMap()
            _indexerChecks.value = emptyMap()
            notify { UsenetNotice.PhoneSaved(saved, it) }
        }
        val started = startPhone { from, send ->
            synchronized(sendLock) {
                if (from.isClosed) {
                    UsenetSetupAnswer.Closed
                } else {
                    runBlocking { sends.answer(send) { !from.isClosed } }.also { answer ->
                        // A pass may have saved, or recorded an indexer's check time: read the list again.
                        if (answer is UsenetSetupAnswer.Passed) viewModelScope.launch { refresh() }
                    }
                }
            }
        } ?: return
        phoneServer = started.server
        _phoneUrl.value = started.url
        phoneLifetimeJob = viewModelScope.launch {
            delay(phoneLifetime)
            if (phoneServer === started.server) closePhone()
        }
    }

    private fun closePhone() {
        phoneLifetimeJob?.cancel()
        phoneLifetimeJob = null
        val closing = phoneServer
        phoneServer = null
        _phoneUrl.value = null
        closing?.close()
    }

    /** A store failure reads as null (logged by class name only: messages may hold a secret). */
    private suspend fun <T> safely(block: suspend () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "Usenet settings read failed (${e.javaClass.simpleName})")
        null
    }
}
