package com.nuvio.tv.data.wetrakr

import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.core.scout.ScoutPicksRepository
import com.nuvio.tv.core.server.PasteCheck
import com.nuvio.tv.core.tracking.TrackingAccount
import com.nuvio.tv.core.tracking.TrackingProviderId
import com.nuvio.tv.core.tracking.TrackingSourceController
import com.nuvio.tv.data.simkl.FakeClock
import com.nuvio.tv.data.simkl.accountStore
import com.nuvio.tv.domain.model.UserProfile
import dagger.Lazy
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.mockk
import java.nio.file.Files
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Spec 166 W1d: the module's own wiring (what a grant change clears, sign-out on a key change, the K3 spare code). */
@OptIn(ExperimentalCoroutinesApi::class)
class WeTrakrModuleTest {

    private val dir = Files.createTempDirectory("wetrakr").toFile()
    private val engine = FakeWeTrakrEngine()
    private val clock = FakeClock()
    private val accounts = accountStore()
    private val quota = WeTrakrQuota { clock.now }
    private val profiles = mockk<ProfileManager> {
        every { this@mockk.profiles } returns MutableStateFlow(listOf(UserProfile(1, "A", "#fff"), UserProfile(2, "B", "#fff")))
        every { activeProfileId } returns MutableStateFlow(1)
    }

    @Test
    fun `a disconnect drops the profile's snapshot, its unsynced plays, library changes, kept marks and the ratings Rate sent`() = runTest(UnconfinedTestDispatcher()) {
        val client = weTrakrClient(engine, clock)
        val session = WeTrakrSession(client, WeTrakrTokens(client, accounts, quota) { clock.now }, quota)
        val store = WeTrakrSyncStore(dir.resolve("wetrakr_sync"), Dispatchers.Unconfined)
        val sync = WeTrakrSync(session, store, accounts) { clock.now }
        val progress = WeTrakrTrackingProgressProvider(
            store, sync, accounts, MutableStateFlow(KEY), profiles.activeProfileId, backgroundScope, Dispatchers.Unconfined
        ) { clock.now }
        val pending = WeTrakrPendingMarks(dir.resolve("wetrakr_sync"), Dispatchers.Unconfined)
        val writer = WeTrakrHistoryWriter(session, pending, nowEpochMs = { clock.now })
        val scout = mockk<ScoutPicksRepository>(relaxUnitFun = true)
        val library = mockk<WeTrakrTrackingLibraryProvider>(relaxUnitFun = true)
        val auth = WeTrakrModule.provideWeTrakrDeviceAuth(
            client, WETRAKR_TEST_CONFIG, accounts, session, store, progress, library, writer, scout, WeTrakrSpareCode()
        )
        pending.add(1, listOf(WeTrakrTarget(WeTrakrIds(imdb = "tt0133093"), null, null, null, null).toPendingMark(WeTrakrPendingOp.ADD, 1L, false)))
        accounts.save(1, TrackingProviderId.WETRAKR, TrackingAccount("at", "rt", clock.now + 7 * DAY_MS, "arshad"))
        store.saveIf(1, store.generation(1), WeTrakrSnapshot(journalMark = "2026-11-01T00:00:00Z"))
        engine.reply(200, "{}")

        auth.disconnect(1)

        assertNull(store.get(1))
        assertEquals(1L, store.generation(1))
        assertNull(accounts.get(1, TrackingProviderId.WETRAKR))
        assertEquals(emptyList<WeTrakrPendingMark>(), pending.get(1))
        coVerify { scout.clearWeTrakrSent(1) }
        coVerify { library.forget(1) }
    }

    @Test
    fun `removing the key signs every profile out and puts its sources back to Nuvio`() = runTest(UnconfinedTestDispatcher()) {
        val appIds = WeTrakrAppIdStore(dir.resolve("wetrakr_app_id"), UnconfinedTestDispatcher(testScheduler), backgroundScope)
        appIds.save(KEY)
        val deviceAuth = mockk<WeTrakrDeviceAuth>(relaxed = true)
        val sources = mockk<TrackingSourceController>(relaxed = true)
        val client = weTrakrClient(engine, clock, WETRAKR_TEST_CONFIG.copy(clientId = appIds::get))

        WeTrakrModule.provideWeTrakrAppIdSetup(appIds, client, quota, deviceAuth, Lazy { sources }, profiles, WeTrakrSpareCode()).remove()

        listOf(1, 2).forEach { profileId ->
            coVerifyOrder {
                deviceAuth.disconnect(profileId)
                sources.onProviderDisconnected(TrackingProviderId.WETRAKR, profileId)
            }
        }
        assertNull(appIds.get())
    }

    @Test
    fun `the setup check's code serves the first connect only, for that key, while it has time left`() = runTest(UnconfinedTestDispatcher()) {
        val appIds = WeTrakrAppIdStore(dir.resolve("wetrakr_app_id"), UnconfinedTestDispatcher(testScheduler), backgroundScope)
        val client = weTrakrClient(engine, clock, WETRAKR_TEST_CONFIG.copy(clientId = appIds::get))
        val spare = WeTrakrSpareCode()
        val setup = WeTrakrAppIdSetup(
            appIds, client, quota, profileIds = { emptyList() }, signOut = {}, text = WETRAKR_SETUP_TEXT, scope = backgroundScope,
            spareCode = spare, nowEpochMs = { clock.now }
        )
        val session = WeTrakrSession(client, WeTrakrTokens(client, accounts, quota) { clock.now }, quota)
        val auth = WeTrakrDeviceAuth(client, WETRAKR_TEST_CONFIG.copy(clientId = appIds::get), accounts, session, spareCode = spare) { clock.now }
        engine.reply(200, codeReply("AB12CD"))

        assertEquals(PasteCheck.Saved, setup.submit(KEY) { true })
        assertEquals("AB12CD", auth.start(1).userCode)
        assertEquals(1, engine.calls.size)

        engine.reply(200, codeReply("EF34GH"))
        assertEquals("EF34GH", auth.start(1).userCode)

        // A code with under three minutes left is not offered: the user could not finish in time.
        engine.reply(200, codeReply("IJ56KL", expiresIn = 120))
        assertEquals(PasteCheck.Saved, setup.submit(KEY) { true })
        engine.reply(200, codeReply("MN78OP"))
        assertEquals("MN78OP", auth.start(1).userCode)

        // Taken for another key: never used.
        spare.offer(OTHER_KEY, parseWeTrakrDeviceCode(codeReply("QR90ST"), clock.now))
        engine.reply(200, codeReply("UV12WX"))
        assertEquals("UV12WX", auth.start(1).userCode)

        engine.reply(200, codeReply("YZ34AB"))
        assertEquals(PasteCheck.Saved, setup.submit(KEY) { true })
        setup.remove()
        engine.reply(200, codeReply("CD56EF"))
        appIds.save(KEY)
        assertEquals("CD56EF", auth.start(1).userCode)
    }

    private fun codeReply(userCode: String, expiresIn: Int = 600) =
        """{"device_code":"dc-$userCode","user_code":"$userCode","verification_url":"https://wetrakr.com/activate","expires_in":$expiresIn,"interval":5}"""

    private companion object {
        const val KEY = "wt_live_0123456789abcdef"
        const val OTHER_KEY = "wt_live_fedcba9876543210"
        const val DAY_MS = 24L * 60 * 60_000L
    }
}
