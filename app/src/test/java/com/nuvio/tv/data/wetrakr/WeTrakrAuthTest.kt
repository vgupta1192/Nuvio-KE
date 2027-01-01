package com.nuvio.tv.data.wetrakr

import com.nuvio.tv.core.tracking.TrackingAccount
import com.nuvio.tv.core.tracking.TrackingAccountStore
import com.nuvio.tv.core.tracking.TrackingDeviceCode
import com.nuvio.tv.core.tracking.TrackingDevicePoll
import com.nuvio.tv.core.tracking.TrackingProviderId
import com.nuvio.tv.data.simkl.FakeClock
import com.nuvio.tv.data.simkl.accountStore
import com.nuvio.tv.data.simkl.assertFailsSuspend
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Spec 166 W1b: rotating tokens, the signed-in session, the device sign-in and disconnect. */
@OptIn(ExperimentalCoroutinesApi::class)
class WeTrakrAuthTest {

    private val engine = FakeWeTrakrEngine()
    private val clock = FakeClock()
    private val client = weTrakrClient(engine, clock)
    private val accounts: TrackingAccountStore = accountStore()
    private val quota = WeTrakrQuota { clock.now }
    private val tokens = WeTrakrTokens(client, accounts, quota) { clock.now }
    private val session = WeTrakrSession(client, tokens, quota)
    private val grantChanges = mutableListOf<Int>()

    /** At each grant change: whether the profile held an account then ("saved" / "none"). */
    private val grantChangeSeen = mutableListOf<String>()
    private val auth = WeTrakrDeviceAuth(client, WETRAKR_TEST_CONFIG, accounts, session, onGrantChange = {
        grantChanges += it
        grantChangeSeen += if (accounts.get(it, TrackingProviderId.WETRAKR) == null) "none" else "saved"
    }) { clock.now }

    private suspend fun signIn(expiresInMs: Long = 7 * DAY, access: String = "at_1", refresh: String = "rt_1") {
        accounts.save(1, TrackingProviderId.WETRAKR, TrackingAccount(access, refresh, clock.now + expiresInMs))
    }

    private suspend fun account(): TrackingAccount? = accounts.get(1, TrackingProviderId.WETRAKR)

    private fun tokenReply(access: String = "at_2", refresh: String? = "rt_2", extra: String = "") =
        """{"access_token":"$access","token_type":"Bearer","expires_in":604800${refresh?.let { ""","refresh_token":"$it"""" } ?: ""}$extra}"""

    // Tokens

    @Test
    fun `a token far from expiry is used as is`() = runTest {
        signIn()
        assertEquals("at_1", tokens.accessToken(1))
        assertTrue(engine.calls.isEmpty())
    }

    @Test
    fun `a token close to expiry is refreshed with the app key alone and the rotated pair is saved`() = runTest {
        signIn(expiresInMs = 2 * HOUR)
        engine.reply(200, tokenReply(refresh = null, extra = ""","new_refresh_token":"rt_2""""))
        assertEquals("at_2", tokens.accessToken(1))

        val sent = engine.calls.single()
        assertEquals("/oauth/token/refresh", sent.path)
        assertNull(sent.headers["Authorization"])
        assertEquals("wt-client-key", sent.headers["wetrakr-api-key"])
        assertEquals("rt_1", Json.parseToJsonElement(sent.body!!).jsonObject["refresh_token"]!!.jsonPrimitive.content)
        assertEquals(TrackingAccount("at_2", "rt_2", clock.now + 7 * DAY), account())
    }

    @Test
    fun `a refused refresh marks the account revoked and signs the profile out`() = runTest {
        for (status in listOf(401, 400)) {
            signIn(expiresInMs = 0)
            engine.reply(status, """{"error":"TOKEN_REVOKED"}""")
            assertNull(tokens.accessToken(1))
            assertTrue(account()!!.revoked)
            assertNull(tokens.accessToken(1))
        }
        assertEquals(2, engine.calls.size)
    }

    @Test
    fun `an unreachable refresh keeps a token that still works and throws for one that ran out`() = runTest {
        signIn(expiresInMs = 2 * HOUR)
        repeat(3) { engine.fail() }
        assertEquals("at_1", tokens.accessToken(1))

        signIn(expiresInMs = 0)
        val untouched = account()
        repeat(3) { engine.fail() }
        assertFailsSuspend<WeTrakrException> { tokens.accessToken(1) }
        assertEquals(untouched, account())
    }

    @Test
    fun `a paused app key sends no refresh`() = runTest {
        signIn(expiresInMs = 2 * HOUR)
        quota.recordFailure(null, WeTrakrApiException(423, null))
        assertEquals("at_1", tokens.accessToken(1))
        assertTrue(engine.calls.isEmpty())
    }

    @Test
    fun `a caller holding a replaced token gets the new one without a second refresh`() = runTest(UnconfinedTestDispatcher()) {
        signIn(expiresInMs = 0)
        val gate = CompletableDeferred<Unit>()
        engine.hold = gate
        engine.reply(200, tokenReply())
        val first = launch { assertEquals("at_2", tokens.refresh(1, "at_1")) }
        val second = launch { assertEquals("at_2", tokens.refresh(1, "at_1")) }
        gate.complete(Unit)
        first.join()
        second.join()
        assertEquals(1, engine.calls.size)
    }

    @Test
    fun `a refresh finishes and saves even if its caller is cancelled`() = runTest(UnconfinedTestDispatcher()) {
        signIn(expiresInMs = 0)
        val gate = CompletableDeferred<Unit>()
        engine.hold = gate
        engine.reply(200, tokenReply())
        val caller = launch { tokens.refresh(1, "at_1") }
        caller.cancel()
        gate.complete(Unit)
        caller.join()
        assertEquals("rt_2", account()!!.refreshToken)
    }

    @Test
    fun `a sign-in or sign-out during a refresh is not undone`() = runTest(UnconfinedTestDispatcher()) {
        signIn(expiresInMs = 0)
        val gate = CompletableDeferred<Unit>()
        engine.hold = gate
        engine.reply(200, tokenReply())
        val refresh = launch { assertEquals("at_new", tokens.refresh(1, "at_1")) }
        signIn(access = "at_new", refresh = "rt_new")
        gate.complete(Unit)
        refresh.join()
        assertEquals("rt_new", account()!!.refreshToken)

        accounts.clear(1, TrackingProviderId.WETRAKR)
        assertNull(tokens.refresh(1, "at_new"))
    }

    @Test
    fun `a refused refresh does not revoke a sign-in that landed meanwhile`() = runTest(UnconfinedTestDispatcher()) {
        signIn(expiresInMs = 0)
        val gate = CompletableDeferred<Unit>()
        engine.hold = gate
        engine.reply(401, """{"error":"TOKEN_REVOKED"}""")
        val refresh = launch { assertEquals("at_new", tokens.refresh(1, "at_1")) }
        signIn(access = "at_new", refresh = "rt_new")
        gate.complete(Unit)
        refresh.join()
        assertFalse(account()!!.revoked)
        assertEquals("rt_new", account()!!.refreshToken)
    }

    @Test
    fun `an account with no refresh token is revoked without a call, and a paused key throws for an expired token`() = runTest {
        accounts.save(1, TrackingProviderId.WETRAKR, TrackingAccount("at_1", null, clock.now))
        assertNull(tokens.accessToken(1))
        assertTrue(account()!!.revoked)

        signIn(expiresInMs = 0)
        quota.recordFailure(null, WeTrakrApiException(423, null))
        assertFailsSuspend<WeTrakrPausedException> { tokens.accessToken(1) }
        assertTrue(engine.calls.isEmpty())
    }

    @Test
    fun `a short or fractional lifetime reads sanely`() {
        assertEquals(1_000L + 7 * DAY, parseWeTrakrTokens(tokenReply(extra = "").replace("604800", "60")).expiresAtEpochMs(1_000L))
        assertEquals(1_000L + 7 * DAY, parseWeTrakrTokens(tokenReply().replace("604800", "604800.0")).expiresAtEpochMs(1_000L))
        assertEquals(1_000L + 3 * DAY, parseWeTrakrTokens(tokenReply().replace("604800", "259200")).expiresAtEpochMs(1_000L))
    }

    @Test
    fun `token-carrying replies leave their tokens out of their text`() {
        assertFalse(parseWeTrakrTokens(tokenReply()).toString().contains("at_2"))
        assertFalse(WeTrakrTokenReply(accessToken = "at_x", refreshToken = "rt_x").toString().contains("_x"))
        assertFalse(WeTrakrDeviceCodeReply(deviceCode = "dc_x", userCode = "ABC123").toString().contains("dc_x"))
    }

    // Session

    @Test
    fun `a 401 refreshes once and resends, and the allowance is recorded for the profile`() = runTest {
        signIn()
        engine.reply(401, """{"error":"TOKEN_REVOKED"}""")
        engine.reply(200, tokenReply())
        engine.reply(200, "[]", mapOf("X-Quota-Limit" to "1000", "X-Quota-Remaining" to "990"))
        val request = WeTrakrRequest(WeTrakrHttpMethod.GET, "/sync/last_activities")
        assertEquals("[]", session.call(1, request).body)
        assertEquals(listOf("Bearer at_1", null, "Bearer at_2"), engine.calls.map { it.headers["Authorization"] })
        assertEquals(990, quota.user(1).remaining)
    }

    @Test
    fun `a 401 after the refresh is thrown, not looped`() = runTest {
        signIn()
        engine.reply(401)
        engine.reply(200, tokenReply())
        engine.reply(401)
        assertEquals(401, assertFailsSuspend<WeTrakrApiException> { session.call(1, WeTrakrRequest(WeTrakrHttpMethod.GET, "/sync/last_activities")) }.status)
        assertEquals(3, engine.calls.size)
    }

    @Test
    fun `a paused profile or a signed-out one sends nothing`() = runTest {
        val request = WeTrakrRequest(WeTrakrHttpMethod.GET, "/sync/last_activities")
        assertFailsSuspend<WeTrakrSignedOutException> { session.call(1, request) }
        signIn()
        quota.recordFailure(1, WeTrakrApiException(429, "QUOTA_EXCEEDED"))
        assertFailsSuspend<WeTrakrPausedException> { session.call(1, request) }
        assertTrue(engine.calls.isEmpty())
    }

    // Device sign-in

    @Test
    fun `start reads the code and builds the QR address on wetrakr dot com`() = runTest {
        engine.reply(
            200,
            """{"device_code":"dc_secret","user_code":"ABC123","verification_url":"https://wetrakr.com/activate","expires_in":600,"interval":5}"""
        )
        val code = auth.start(1)
        assertEquals(TrackingDeviceCode("dc_secret", "ABC123", "https://wetrakr.com/activate", "https://wetrakr.com/activate?code=ABC123", clock.now + 600_000L, 5), code)
        assertFalse(code.toString().contains("dc_secret"))

        engine.reply(200, """{"device_code":"d2","user_code":"XYZ789","verification_url":"https://evil.example/activate","interval":0}""")
        val other = auth.start(1)
        assertEquals("https://wetrakr.com/activate", other.verificationUri)
        assertEquals(5, other.intervalSeconds)

        engine.reply(200, """{"device_code":"d3","user_code":"<script>"}""")
        assertFailsSuspend<WeTrakrException> { auth.start(1) }
    }

    @Test
    fun `too many codes is not retried and a suspended key pauses the app key`() = runTest {
        engine.reply(429, headers = mapOf("RateLimit-Reset" to "2"))
        assertEquals(429, assertFailsSuspend<WeTrakrApiException> { auth.start(1) }.status)
        assertEquals(1, engine.calls.size)

        engine.reply(423)
        assertFailsSuspend<WeTrakrApiException> { auth.start(1) }
        assertTrue(quota.isPaused(1))
        assertFailsSuspend<WeTrakrPausedException> { auth.start(1) }
        assertEquals(2, engine.calls.size)
    }

    @Test
    fun `each poll answer maps to the sign-in's next step`() = runTest {
        val code = TrackingDeviceCode("dc", "ABC123", "https://wetrakr.com/activate", null, clock.now + 600_000L, 5)
        engine.reply(400, """{"error":"authorization_pending"}""")
        engine.reply(400, """{"message":"pending"}""")
        engine.reply(429, headers = mapOf("RateLimit-Reset" to "1"))
        engine.reply(418)
        engine.reply(404)
        engine.reply(409)
        engine.reply(410)
        engine.reply(400, """{"error":"INVALID_PARAMETER"}""")
        engine.reply(400, """{"error":"slow_down"}""")
        engine.reply(400, """{"error":"access_denied"}""")
        engine.reply(400, """{"error":"expired_token"}""")
        assertEquals(TrackingDevicePoll.Pending, auth.poll(1, code))
        assertEquals(TrackingDevicePoll.Pending, auth.poll(1, code))
        assertEquals(TrackingDevicePoll.SlowDown, auth.poll(1, code))
        assertEquals(TrackingDevicePoll.Denied, auth.poll(1, code))
        repeat(3) { assertEquals(TrackingDevicePoll.Expired, auth.poll(1, code)) }
        assertEquals(400, assertFailsSuspend<WeTrakrApiException> { auth.poll(1, code) }.status)
        assertEquals(TrackingDevicePoll.SlowDown, auth.poll(1, code))
        assertEquals(TrackingDevicePoll.Denied, auth.poll(1, code))
        assertEquals(TrackingDevicePoll.Expired, auth.poll(1, code))
        assertEquals(11, engine.calls.size)
        val body = Json.parseToJsonElement(engine.calls.first().body!!).jsonObject
        assertEquals("dc", body["code"]!!.jsonPrimitive.content)
        assertEquals("wt-client-key", body["client_id"]!!.jsonPrimitive.content)
    }

    @Test
    fun `an approval saves the account over cleared data and fills the name`() = runTest {
        quota.recordFailure(1, WeTrakrApiException(429, "QUOTA_EXCEEDED"))
        val code = TrackingDeviceCode("dc", "ABC123", "https://wetrakr.com/activate", null, clock.now + 600_000L, 5)
        engine.reply(200, tokenReply(access = "at_new", refresh = "rt_new"))
        engine.reply(200, """{"id":42,"info":{"username":"arshadk","display_name":"Arshad"}}""")
        assertEquals(TrackingDevicePoll.Approved, auth.poll(1, code))
        assertEquals(TrackingAccount("at_new", "rt_new", clock.now + 7 * DAY, accountName = "Arshad"), account())
        assertEquals(listOf(1, 1), grantChanges)
        assertEquals("cleared before the save and again after it", listOf("none", "saved"), grantChangeSeen)
        assertEquals("Bearer at_new", engine.calls.last().headers["Authorization"])
        assertFalse(quota.isPaused(1))
    }

    @Test
    fun `an approval whose name cannot be read still signs in`() = runTest {
        val code = TrackingDeviceCode("dc", "ABC123", "https://wetrakr.com/activate", null, clock.now + 600_000L, 5)
        engine.reply(200, tokenReply(access = "at_new", refresh = "rt_new"))
        repeat(3) { engine.reply(500) }
        assertEquals(TrackingDevicePoll.Approved, auth.poll(1, code))
        assertEquals("rt_new", account()!!.refreshToken)
        assertNull(account()!!.accountName)
    }

    @Test
    fun `an approval without a refresh token or with a bad token saves nothing`() = runTest {
        val code = TrackingDeviceCode("dc", "ABC123", "https://wetrakr.com/activate", null, clock.now + 600_000L, 5)
        engine.reply(200, tokenReply(refresh = null))
        assertFailsSuspend<WeTrakrException> { auth.poll(1, code) }
        engine.reply(200, tokenReply(access = "has space"))
        assertFailsSuspend<WeTrakrException> { auth.poll(1, code) }
        engine.reply(200, """{"access_token":"a","refresh_token":"r","token_type":"mac"}""")
        assertFailsSuspend<WeTrakrException> { auth.poll(1, code) }
        assertNull(account())
        assertTrue(grantChanges.isEmpty())
    }

    // Disconnect

    @Test
    fun `disconnect logs out with the refresh token, then forgets the account`() = runTest {
        signIn()
        quota.record(1, mapOf("x-quota-limit" to "1000", "x-quota-remaining" to "5"))
        engine.reply(200, """{"revoked":true}""")
        auth.disconnect(1)
        val sent = engine.calls.single()
        assertEquals("/oauth/logout", sent.path)
        assertEquals("Bearer at_1", sent.headers["Authorization"])
        assertEquals("rt_1", Json.parseToJsonElement(sent.body!!).jsonObject["refresh_token"]!!.jsonPrimitive.content)
        assertNull(account())
        assertEquals(WeTrakrQuotaState(), quota.user(1))
        assertEquals(listOf(1), grantChanges)
        assertEquals("data cleared after the account", listOf("none"), grantChangeSeen)
    }

    @Test
    fun `disconnect refreshes a run-out token first, so the logout really revokes the grant`() = runTest {
        signIn(expiresInMs = 0)
        engine.reply(200, tokenReply())
        engine.reply(200, """{"revoked":true}""")
        auth.disconnect(1)
        val logout = engine.calls.last()
        assertEquals("/oauth/logout", logout.path)
        assertEquals("Bearer at_2", logout.headers["Authorization"])
        assertEquals("rt_2", Json.parseToJsonElement(logout.body!!).jsonObject["refresh_token"]!!.jsonPrimitive.content)
        assertNull(account())
    }

    @Test
    fun `disconnect waits for a refresh in flight and logs out the rotated token`() = runTest(UnconfinedTestDispatcher()) {
        signIn(expiresInMs = 0)
        val gate = CompletableDeferred<Unit>()
        engine.hold = gate
        engine.reply(200, tokenReply())
        engine.reply(200)
        val refresh = launch { tokens.refresh(1, "at_1") }
        val disconnect = launch { auth.disconnect(1) }
        assertEquals(1, engine.calls.size)
        gate.complete(Unit)
        refresh.join()
        disconnect.join()
        assertEquals("rt_2", Json.parseToJsonElement(engine.calls.last().body!!).jsonObject["refresh_token"]!!.jsonPrimitive.content)
        assertNull(account())
    }

    @Test
    fun `a logout WeTrakr never answers gives up after 10 s and still forgets the account`() = runTest {
        signIn()
        engine.hold = CompletableDeferred()
        engine.reply(200)
        auth.disconnect(1)
        assertNull(account())
        assertTrue(testScheduler.currentTime >= 10_000L)
    }

    @Test
    fun `disconnect forgets the account when WeTrakr refuses, cannot be reached, or the key is paused or gone`() = runTest {
        signIn()
        engine.reply(401)
        auth.disconnect(1)
        assertNull(account())

        signIn()
        repeat(3) { engine.fail(IOException("down")) }
        auth.disconnect(1)
        assertNull(account())

        signIn()
        quota.recordFailure(null, WeTrakrApiException(423, null))
        auth.disconnect(1)
        assertNull(account())
        assertEquals(4, engine.calls.size)

        val keyless = WeTrakrDeviceAuth(client, WETRAKR_TEST_CONFIG.copy(clientId = { null }), accounts, session) { clock.now }
        signIn()
        keyless.disconnect(1)
        assertNull(account())
        assertEquals(4, engine.calls.size)
    }

    @Test
    fun `a cancelled disconnect still forgets the account`() = runTest(UnconfinedTestDispatcher()) {
        signIn()
        engine.hold = CompletableDeferred()
        engine.reply(200)
        val job = launch { auth.disconnect(1) }
        job.cancel()
        job.join()
        assertNull(account())
        assertEquals(listOf(1), grantChanges)
    }

    // Parsers

    @Test
    fun `the account name is read from either user shape`() {
        assertEquals("Arshad", weTrakrAccountName("""{"info":{"username":"a","display_name":"Arshad"}}"""))
        assertEquals("alex", weTrakrAccountName("""{"user":{"ids":{"wetrakr":42},"username":"alex"}}"""))
        assertEquals("bo", weTrakrAccountName("""{"user":{"info":{"display_name":"  ","username":"bo"}}}"""))
        assertNull(weTrakrAccountName("""{"id":1}"""))
        assertNull(weTrakrAccountName("not json"))
    }

    @Test
    fun `only a wetrakr dot com https page is shown`() {
        assertTrue(isWeTrakrPage("https://wetrakr.com/activate"))
        assertTrue(isWeTrakrPage("https://www.wetrakr.com/activate"))
        assertFalse(isWeTrakrPage("http://wetrakr.com/activate"))
        assertFalse(isWeTrakrPage("https://wetrakr.com.evil.example/activate"))
        assertFalse(isWeTrakrPage("https://user@wetrakr.com/activate"))
    }

    private companion object {
        const val HOUR = 60L * 60 * 1_000
        const val DAY = 24 * HOUR
    }
}
