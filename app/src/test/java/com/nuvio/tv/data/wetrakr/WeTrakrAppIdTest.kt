package com.nuvio.tv.data.wetrakr

import com.nuvio.tv.R
import com.nuvio.tv.core.server.PasteCheck
import com.nuvio.tv.core.server.PasteKeyPageStrings
import com.nuvio.tv.core.tracking.TrackingSetupText
import com.nuvio.tv.data.simkl.FakeClock
import com.nuvio.tv.data.simkl.assertFailsSuspend
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Test

/** Spec 166 W1a: this TV's WeTrakr app key (store, check, setup) and every call reading it per request (D2). */
@OptIn(ExperimentalCoroutinesApi::class)
class WeTrakrAppIdTest {

    private val dir: File = Files.createTempDirectory("wetrakr").toFile()
    private val file = File(dir, "wetrakr_app_id")
    private val engine = FakeWeTrakrEngine()
    private val clock = FakeClock()
    private val quota = WeTrakrQuota { clock.now }
    private val signedOut = mutableListOf<Int>()

    /** The key the store held at each sign-out: the old one, never the new one. */
    private val keyAtSignOut = mutableListOf<String?>()
    private var storeForSignOut: WeTrakrAppIdStore? = null

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    private fun TestScope.store() = WeTrakrAppIdStore(file, UnconfinedTestDispatcher(testScheduler), backgroundScope)

    private fun client(store: WeTrakrAppIdStore) = weTrakrClient(engine, clock, WETRAKR_TEST_CONFIG.copy(clientId = store::get))

    private fun TestScope.setup(store: WeTrakrAppIdStore) = WeTrakrAppIdSetup(
        store = store,
        client = client(store),
        quota = quota,
        profileIds = { listOf(1, 2) },
        signOut = {
            signedOut += it
            keyAtSignOut += storeForSignOut?.appId?.value
        },
        text = SETUP_TEXT,
        scope = backgroundScope
    )

    @Test
    fun `a key survives a new store, a removed one is gone, and a malformed file reads as none`() = runTest(UnconfinedTestDispatcher()) {
        val first = store()
        assertNull(first.get())
        first.save(APP_KEY)
        assertEquals(APP_KEY, first.appId.value)
        assertEquals(APP_KEY, store().get())
        assertFalse(File(dir, "wetrakr_app_id.tmp").exists())

        first.save(null)
        assertFalse(file.exists())
        assertNull(store().get())

        file.writeText("not a key\r\nX-Injected: 1")
        assertNull(store().get())
        file.writeText("  $APP_KEY\n")
        assertEquals(APP_KEY, store().get())
    }

    @Test
    fun `a save that cannot reach the disk throws and keeps the key in use`() = runTest(UnconfinedTestDispatcher()) {
        val good = store()
        good.save(APP_KEY)
        // The key's path taken by a folder with something in it: the rename and the delete both fail.
        file.delete()
        file.mkdirs()
        File(file, "x").writeText("x")
        assertFailsSuspend<IOException> { good.save(OTHER_KEY) }
        assertEquals(APP_KEY, good.appId.value)
        assertFailsSuspend<IOException> { good.save(null) }
        assertEquals(APP_KEY, good.appId.value)
    }

    @Test
    fun `a pasted key is cleaned to a header-safe value or refused`() {
        assertEquals("abc.DEF_123~x-9", cleanWeTrakrAppId(" abc.DEF_123~x-9 \n"))
        assertNull(cleanWeTrakrAppId("short"))
        assertNull(cleanWeTrakrAppId("abcdefgh:ijk"))
        assertNull(cleanWeTrakrAppId("a".repeat(129)))
    }

    @Test
    fun `the check asks for a device code with the pasted key and reads the answer`() = runTest(UnconfinedTestDispatcher()) {
        val client = client(store())
        engine.reply(200, """{"device_code":"d","user_code":"ABC123"}""")
        assertEquals(PasteCheck.Saved, checkWeTrakrAppId(client, APP_KEY))
        val sent = engine.calls.single()
        assertEquals("/oauth/device/code", sent.path)
        assertEquals(APP_KEY, sent.headers["wetrakr-api-key"])
        assertNull(sent.headers["Authorization"])
        assertEquals(APP_KEY, Json.parseToJsonElement(sent.body!!).jsonObject["client_id"]!!.jsonPrimitive.content)

        for (status in listOf(400, 401, 403, 404)) {
            engine.reply(status, """{"message":"unknown app"}""")
            assertEquals("$status", PasteCheck.Refused, checkWeTrakrAppId(client, APP_KEY))
        }
        engine.reply(423)
        assertEquals(PasteCheck.Refused, checkWeTrakrAppId(client, APP_KEY))
        engine.reply(408)
        assertEquals(PasteCheck.Unreachable, checkWeTrakrAppId(client, APP_KEY))
        engine.reply(429)
        assertEquals(PasteCheck.Unreachable, checkWeTrakrAppId(client, APP_KEY))
        repeat(3) { engine.fail(IOException("no route")) }
        assertEquals(PasteCheck.Unreachable, checkWeTrakrAppId(client, APP_KEY))
    }

    @Test
    fun `a first key and a new key sign everyone out, then save and drop the old key's pause`() = runTest(UnconfinedTestDispatcher()) {
        val store = store()
        storeForSignOut = store
        val setup = setup(store)
        quota.recordFailure(null, WeTrakrApiException(423, null))

        engine.reply(200)
        assertEquals(PasteCheck.Saved, setup.submit(" $APP_KEY ") { true })
        assertEquals(listOf(1, 2), signedOut)
        assertEquals(APP_KEY, store.get())
        assertEquals(APP_KEY.takeLast(4), setup.savedHint.value)
        assertFalse(quota.isPaused(1))

        // The same key again, after WeTrakr suspended and then restored it: checked, nobody signed out, the key-off ends.
        quota.recordFailure(1, WeTrakrApiException(423, null))
        engine.reply(200)
        assertEquals(PasteCheck.Saved, setup.submit(APP_KEY) { true })
        assertEquals(listOf(1, 2), signedOut)
        assertFalse(quota.isPaused(1))

        engine.reply(200)
        assertEquals(PasteCheck.Saved, setup.submit(OTHER_KEY) { true })
        assertEquals(listOf(1, 2, 1, 2), signedOut)
        // Each sign-out ran while the old key was still saved (its grants are the old app's).
        assertEquals(listOf(null, null, APP_KEY, APP_KEY), keyAtSignOut)
        assertEquals(OTHER_KEY, store.get())
        assertEquals(8210, setup.phonePagePort)
    }

    @Test
    fun `a refused or abandoned key changes nothing`() = runTest(UnconfinedTestDispatcher()) {
        val store = store()
        val setup = setup(store)
        quota.recordFailure(null, WeTrakrApiException(423, null))
        assertEquals(PasteCheck.Refused, setup.submit("bad key!") { true })
        assertTrue(engine.calls.isEmpty())

        engine.reply(401)
        assertEquals(PasteCheck.Refused, setup.submit(APP_KEY) { true })
        assertEquals(PasteCheck.Closed, setup.submit(APP_KEY) { false })
        var wanted = true
        engine.reply(200)
        assertEquals(PasteCheck.Closed, setup.submit(APP_KEY) { wanted.also { wanted = false } })
        engine.reply(503)
        engine.reply(503)
        engine.reply(503)
        assertEquals(PasteCheck.Unreachable, setup.submit(APP_KEY) { true })
        assertNull(store.get())
        assertTrue(signedOut.isEmpty())
        assertTrue("only an accepted key ends the old key's pause", quota.isPaused(1))
    }

    @Test
    fun `once WeTrakr said yes the sign-outs and the save finish even if the caller is cancelled`() = runTest(UnconfinedTestDispatcher()) {
        val store = store()
        val gate = CompletableDeferred<Unit>()
        val setup = WeTrakrAppIdSetup(
            store = store, client = client(store), quota = quota, profileIds = { listOf(1, 2) },
            signOut = { gate.await(); signedOut += it }, text = SETUP_TEXT, scope = backgroundScope
        )
        quota.recordFailure(null, WeTrakrApiException(423, null))
        engine.reply(200)
        val submit = launch { setup.submit(APP_KEY) { true } }
        submit.cancel()
        gate.complete(Unit)
        submit.join()
        assertEquals(listOf(1, 2), signedOut)
        assertEquals(APP_KEY, store.get())
        assertFalse(quota.isPaused(1))
    }

    @Test
    fun `a key saved before startup shows its hint at once`() = runTest(UnconfinedTestDispatcher()) {
        file.writeText(APP_KEY)
        val setup = setup(store())
        assertEquals(APP_KEY.takeLast(4), setup.savedHint.value)
    }

    @Test
    fun `remove signs everyone out, then forgets the key and its pause`() = runTest(UnconfinedTestDispatcher()) {
        val store = store()
        store.save(APP_KEY)
        storeForSignOut = store
        val setup = setup(store)
        quota.recordFailure(1, WeTrakrApiException(429, "APP_QUOTA_EXCEEDED"))

        setup.remove()
        assertEquals(listOf(1, 2), signedOut)
        assertEquals(listOf(APP_KEY, APP_KEY), keyAtSignOut)
        assertNull(store.get())
        assertNull(setup.savedHint.value)
        assertFalse(quota.isPaused(1))
    }

    private companion object {
        const val APP_KEY = "wt_live_0123456789abcdef"
        const val OTHER_KEY = "wt_live_fedcba9876543210"

        val SETUP_TEXT = TrackingSetupText(
            rowLine = R.string.simkl_setup_row_line,
            valueName = R.string.simkl_setup_value_name,
            steps = emptyList(),
            phoneTitle = R.string.simkl_setup_phone_title,
            replaceTitle = R.string.simkl_setup_replace_title,
            savedBody = R.string.simkl_setup_saved_body,
            removeBody = R.string.simkl_setup_remove_body,
            phonePage = PasteKeyPageStrings(
                title = R.string.simkl_setup_value_name,
                intro = R.string.simkl_setup_web_intro,
                placeholder = R.string.simkl_setup_web_placeholder,
                hint = R.string.simkl_setup_web_hint,
                hintBold = R.string.simkl_setup_app_type,
                savedBody = R.string.simkl_setup_web_saved_body,
                rejectedTitle = R.string.simkl_setup_web_rejected_title,
                rejectedBody = R.string.simkl_setup_web_rejected_body,
                unreachable = R.string.simkl_setup_web_unreachable,
                maxLength = 128
            )
        )
    }
}
