package com.nuvio.tv.ui.screens.settings.usenet

import com.nuvio.tv.core.builtinsources.AccountRead
import com.nuvio.tv.core.builtinsources.AccountSaveResult
import com.nuvio.tv.core.builtinsources.NewsServer
import com.nuvio.tv.core.builtinsources.NewznabIndexer
import com.nuvio.tv.core.builtinsources.UsenetAccounts
import com.nuvio.tv.core.builtinsources.usenet.IndexerCooldownException
import com.nuvio.tv.core.builtinsources.usenet.NewznabAuthException
import com.nuvio.tv.core.builtinsources.usenet.NewznabCapabilities
import com.nuvio.tv.core.builtinsources.usenet.NewznabResponseException
import com.nuvio.tv.core.builtinsources.usenet.ServerTestResult
import com.nuvio.tv.core.server.UsenetIndexerForm
import com.nuvio.tv.core.server.UsenetSavedList
import com.nuvio.tv.core.server.configServerJson
import com.nuvio.tv.core.server.UsenetServerForm
import com.nuvio.tv.core.server.UsenetSetupAnswer
import com.nuvio.tv.core.server.UsenetSetupProblem
import com.nuvio.tv.core.server.UsenetSetupSend
import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Spec 163 U4: names from hosts, the phone's forms as the store's model, the phone sends' test-then-save, and (U4b) the
 * saved list, edits by ref with kept secrets, removal and roles.
 */
class UsenetSetupTest {

    @Test
    fun `a display name is the host's registrable label`() {
        assertEquals("Newshosting", displayNameOf("news.newshosting.com"))
        assertEquals("Eweka", displayNameOf("news.eweka.nl"))
        assertEquals("Nzbgeek", displayNameOf("api.nzbgeek.info"))
        assertEquals("Example", displayNameOf("news.example.co.uk"))
        assertEquals("Nzb", displayNameOf("api.nzb.su"))
        assertEquals("Ntl", displayNameOf("news.ntl.nl"))
        assertEquals("Example", displayNameOf("example.com."))
        assertEquals("192.168.1.10", displayNameOf("192.168.1.10"))
        assertEquals("::1", displayNameOf("[::1]"))
        assertEquals("localhost", displayNameOf("localhost"))
    }

    @Test
    fun `a server form maps Main and Backup only to priorities, blank login to none`() {
        val main = UsenetServerForm(host = " news.example.com ", port = 563, connections = 20).toServer()
        assertEquals(NewsServer("news.example.com", 563, tls = true, connections = 20, priority = MAIN_PRIORITY), main)
        val backup = UsenetServerForm(host = "b.example", port = 119, tls = false, connections = 4, username = "me", password = "pw", backup = true)
            .toServer()!!
        assertEquals(BACKUP_PRIORITY, backup.priority)
        assertEquals("me", backup.username)
        assertEquals("pw", backup.password)
        assertTrue(backup.row().backup)
        assertTrue("b.example" !in backup.row().toString())
        assertEquals("B", backup.row().name.take(1))
    }

    @Test
    fun `an indexer form is named after its endpoint's host`() {
        val indexer = UsenetIndexerForm(url = " https://api.nzbgeek.info ", apiPath = "/api", apiKey = " key123 ").toIndexer()
        assertEquals(NewznabIndexer("Nzbgeek", "https://api.nzbgeek.info", "/api", "key123"), indexer)
        assertEquals("", UsenetIndexerForm(url = "ftp://x", apiKey = "k").toIndexer()!!.name)
    }

    @Test
    fun `a send with the same server or endpoint replaces it, a new one goes last`() {
        val a = NewsServer("news.a.com", 563)
        val b = NewsServer("news.b.com", 563)
        val accounts = UsenetAccounts(servers = listOf(a, b))
        val edited = NewsServer("NEWS.B.COM", 563, connections = 30)
        assertEquals(listOf(a, edited), accounts.withServer(edited).servers)
        assertEquals(3, accounts.withServer(b.copy(port = 119)).servers.size)

        val geek = NewznabIndexer("Geek", "https://api.geek.info", apiKey = "old")
        val withKey = UsenetAccounts(indexers = listOf(geek)).withIndexer(geek.copy(url = "https://api.geek.info/api", apiKey = "new"))
        assertEquals(listOf("new"), withKey.indexers.map { it.apiKey })
        assertEquals(2, withKey.withIndexer(NewznabIndexer("Other", "https://other.example", apiKey = "k")).indexers.size)
    }

    @Test
    fun `id searches come from the caps, in a fixed order`() {
        assertEquals(listOf("IMDb", "TVDB"), NewznabCapabilities(movieParams = setOf("q", "imdbid"), tvParams = setOf("tvdbid", "season")).idSearches())
        assertEquals(emptyList<String>(), NewznabCapabilities(movieParams = setOf("q"), tvParams = setOf("q")).idSearches())
    }

    private class Rig {
        var serverResult = ServerTestResult.SUCCESS
        var verifyError: Exception? = null
        var saveResult: AccountSaveResult? = AccountSaveResult.SAVED
        var saved = UsenetAccounts()
        /** Null: the saved set-up, readable. */
        var readResult: AccountRead? = null
        var off = false
        val tested = mutableListOf<NewsServer>()
        val verifiedWith = mutableListOf<NewznabIndexer>()
        val heard = mutableListOf<UsenetPhoneSaved>()
        /** Runs between the test and the save (another send, a TV removal). */
        var beforeSave: () -> Unit = {}
        val sends = UsenetPhoneSends(
            testServer = { tested += it; serverResult },
            verifyIndexer = { verifiedWith += it; verifyError?.let { throw it } },
            capabilities = { NewznabCapabilities(movieParams = setOf("imdbid"), tvParams = setOf("tvdbid")) },
            read = { if (off) null else readResult ?: AccountRead.Ready(saved) },
            update = { change ->
                beforeSave()
                saveResult.also { if (it == AccountSaveResult.SAVED) saved = change(saved) }
            },
            profileName = { "Arshad" },
            onSaved = { heard += it },
        )
        val verified get() = verifiedWith.size
    }

    private val server = UsenetServerForm(host = "news.example.com", port = 563, connections = 20, username = "me", password = "pw")
    private val indexer = UsenetIndexerForm(url = "https://api.indexer.example", apiKey = "key123")

    @Test
    fun `a test saves nothing, a send tests and then saves`() = runBlocking {
        val rig = Rig()
        assertEquals(UsenetSetupAnswer.Passed(saved = false), rig.sends.answer(UsenetSetupSend.Server(server)) { true })
        assertTrue(rig.saved.servers.isEmpty())

        val send = UsenetServerForm(host = "news.example.com", port = 563, connections = 20, save = true)
        assertEquals(UsenetSetupAnswer.Passed(saved = true), rig.sends.answer(UsenetSetupSend.Server(send)) { true })
        assertEquals(2, rig.tested.size)
        assertEquals(listOf("news.example.com"), rig.saved.servers.map { it.host })

        val indexerSend = UsenetIndexerForm(url = indexer.url, apiKey = indexer.apiKey, save = true)
        assertEquals(
            UsenetSetupAnswer.Passed(saved = true, searchesBy = listOf("IMDb", "TVDB")),
            rig.sends.answer(UsenetSetupSend.Indexer(indexerSend)) { true },
        )
        assertEquals(listOf("Indexer"), rig.saved.indexers.map { it.name })
    }

    @Test
    fun `a failed test or an invalid form never saves`() = runBlocking {
        val rig = Rig()
        rig.serverResult = ServerTestResult.AUTH
        val send = UsenetServerForm(host = "news.example.com", port = 563, connections = 20, save = true)
        assertEquals(UsenetSetupAnswer.Failed(UsenetSetupProblem.AUTH), rig.sends.answer(UsenetSetupSend.Server(send)) { true })

        val invalid = UsenetServerForm(host = "https://news.example.com", port = 563, connections = 20, save = true)
        assertEquals(UsenetSetupAnswer.Failed(UsenetSetupProblem.INVALID), rig.sends.answer(UsenetSetupSend.Server(invalid)) { true })
        assertEquals(1, rig.tested.size)
        val noConnections = UsenetServerForm(host = "news.example.com", port = 563, connections = 0, save = true)
        assertEquals(UsenetSetupAnswer.Failed(UsenetSetupProblem.INVALID), rig.sends.answer(UsenetSetupSend.Server(noConnections)) { true })

        val noKeyHost = UsenetIndexerForm(url = "not a url", apiKey = "k", save = true)
        assertEquals(UsenetSetupAnswer.Failed(UsenetSetupProblem.INVALID), rig.sends.answer(UsenetSetupSend.Indexer(noKeyHost)) { true })
        assertEquals(0, rig.verified)
        assertTrue(rig.saved.servers.isEmpty() && rig.saved.indexers.isEmpty())
    }

    @Test
    fun `indexer failures map to the page's problems`() = runBlocking {
        val rig = Rig()
        val cases = mapOf(
            NewznabAuthException() to UsenetSetupProblem.AUTH,
            IndexerCooldownException(1) to UsenetSetupProblem.LIMIT,
            IOException("down") to UsenetSetupProblem.UNREACHABLE,
            NewznabResponseException() to UsenetSetupProblem.RESPONSE,
        )
        for ((error, problem) in cases) {
            rig.verifyError = error
            assertEquals(UsenetSetupAnswer.Failed(problem), rig.sends.answer(UsenetSetupSend.Indexer(indexer)) { true })
        }
    }

    @Test
    fun `a send whose page closed, or whose set-up can't be read, saves nothing`() = runBlocking {
        val rig = Rig()
        val send = UsenetSetupSend.Server(UsenetServerForm(host = "news.example.com", port = 563, connections = 20, save = true))
        assertEquals(UsenetSetupAnswer.Closed, rig.sends.answer(send) { false })
        rig.saveResult = AccountSaveResult.UNREADABLE
        assertEquals(UsenetSetupAnswer.NotSaved, rig.sends.answer(send) { true })
        rig.saveResult = AccountSaveResult.KEY_MISSING
        assertEquals(UsenetSetupAnswer.NotSaved, rig.sends.answer(send) { true })
        rig.saveResult = AccountSaveResult.FAILED
        assertEquals(UsenetSetupAnswer.SaveFailed, rig.sends.answer(send) { true })
        // Usenet turned off meanwhile: the store was not opened.
        rig.saveResult = null
        assertEquals(UsenetSetupAnswer.Closed, rig.sends.answer(send) { true })
        assertTrue(rig.saved.servers.isEmpty())
        assertNull(rig.saveResult)
    }

    private val saved = NewsServer("news.eweka.nl", 563, username = "me", password = "old-pw", connections = 20, priority = 2)
    private val geek = NewznabIndexer("Nzbgeek", "https://api.nzbgeek.info", "/api", "old-key")

    @Test
    fun `refs name an entry by its identity and stay stable`() {
        assertEquals(saved.ref(), saved.copy(host = "NEWS.EWEKA.NL", password = "x", connections = 2).ref())
        assertNotEquals(saved.ref(), saved.copy(port = 119).ref())
        assertEquals(geek.ref(), geek.copy(url = "https://api.nzbgeek.info/api", apiKey = "new").ref())
        assertNotEquals(saved.ref(), NewznabIndexer("x", "news.eweka.nl:563", apiKey = "").ref())
        assertEquals(32, saved.ref().length)
    }

    @Test
    fun `an edit replaces in place and drops a twin, removal and role act by ref, a gone ref throws`() {
        val a = NewsServer("news.a.com", 563)
        val accounts = UsenetAccounts(servers = listOf(a, saved), indexers = listOf(geek))
        // The edit moves Eweka onto a's address: one entry, in Eweka's place.
        val moved = saved.copy(host = "news.a.com")
        assertEquals(listOf(moved), accounts.withServer(moved, replacing = saved.ref()).servers)
        assertEquals(listOf(a), accounts.withoutServer(saved.ref()).servers)
        assertEquals(emptyList<NewznabIndexer>(), accounts.withoutIndexer(geek.ref()).indexers)
        assertEquals(listOf(1, 1), accounts.withServerRole(saved.ref(), backup = false).servers.map { it.priority })
        assertEquals(listOf(2, 2), accounts.withServerRole(a.ref(), backup = true).servers.map { it.priority })
        listOf<() -> Unit>(
            { accounts.withServer(moved, replacing = "gone") },
            { accounts.withIndexer(geek, replacing = "gone") },
            { accounts.withoutServer("gone") },
            { accounts.withoutIndexer("gone") },
            { accounts.withServerRole("gone", true) },
        ).forEach { change ->
            try {
                change()
                throw AssertionError("no throw")
            } catch (_: UsenetEntryGoneException) {
            }
        }
    }

    @Test
    fun `the saved list carries no password or key, and withholds an address with a query`() = runBlocking {
        val rig = Rig()
        val keyed = NewznabIndexer("Hydra", "https://hydra.example/api?apikey=in-url-key", "/api", "k2")
        rig.saved = UsenetAccounts(servers = listOf(saved), indexers = listOf(geek, keyed))
        val list = (rig.sends.answer(UsenetSetupSend.List) { true } as UsenetSetupAnswer.Listed).list
        assertEquals("Arshad", list.profile)
        val server = list.servers.single()
        assertEquals(listOf(saved.ref(), "Eweka", "news.eweka.nl", "me"), listOf(server.ref, server.name, server.host, server.username))
        assertTrue(server.backup)
        assertEquals(listOf("https://api.nzbgeek.info", ""), list.indexers.map { it.url })
        val json = configServerJson.encodeToString(UsenetSavedList.serializer(), list) + list.toString()
        listOf("old-pw", "old-key", "k2", "in-url-key").forEach { assertFalse(it, it in json) }

        rig.readResult = AccountRead.Unreadable(keyMissing = false)
        assertEquals(UsenetSetupAnswer.NotSaved, rig.sends.answer(UsenetSetupSend.List) { true })
        rig.off = true
        assertEquals(UsenetSetupAnswer.Closed, rig.sends.answer(UsenetSetupSend.List) { true })
    }

    @Test
    fun `a server edit with a blank password keeps the saved one only for the same host over TLS`() = runBlocking {
        val rig = Rig()
        rig.saved = UsenetAccounts(servers = listOf(saved))
        val edit = UsenetServerForm(
            host = "news.eweka.nl", port = 563, connections = 40, username = "me", backup = true, save = true, ref = saved.ref(),
        )
        assertEquals(UsenetSetupAnswer.Passed(saved = true), rig.sends.answer(UsenetSetupSend.Server(edit)) { true })
        assertEquals("old-pw", rig.tested.single().password)
        assertEquals(listOf(saved.copy(connections = 40)), rig.saved.servers)
        assertEquals(listOf(UsenetPhoneSaved("Eweka", updated = true)), rig.heard)

        // Another address (a Unicode case fold included), or TLS dropped, with the password blank: never sent anywhere.
        for (form in listOf(
            UsenetServerForm(host = "evil.example", port = 563, connections = 4, username = "me", save = true, ref = saved.ref()),
            UsenetServerForm(host = "newſ.eweka.nl", port = 563, connections = 4, username = "me", ref = saved.ref()),
            UsenetServerForm(host = "news.eweka.nl", port = 119, tls = false, connections = 4, username = "me", ref = saved.ref()),
        )) {
            assertEquals(UsenetSetupAnswer.Failed(UsenetSetupProblem.REENTER), rig.sends.answer(UsenetSetupSend.Server(form)) { true })
        }
        assertEquals(1, rig.tested.size)
        // A typed password goes to the new address.
        val typed = UsenetServerForm(host = "news.other.example", port = 563, connections = 4, username = "me", password = "new", save = true, ref = saved.ref())
        assertEquals(UsenetSetupAnswer.Passed(saved = true), rig.sends.answer(UsenetSetupSend.Server(typed)) { true })
        assertEquals(listOf("news.other.example"), rig.saved.servers.map { it.host })
    }

    @Test
    fun `an edit whose entry went, before the test or before the save, saves nothing`() = runBlocking {
        val rig = Rig()
        val edit = UsenetServerForm(host = "news.eweka.nl", port = 563, connections = 40, username = "me", save = true, ref = saved.ref())
        assertEquals(UsenetSetupAnswer.Failed(UsenetSetupProblem.GONE), rig.sends.answer(UsenetSetupSend.Server(edit)) { true })
        assertTrue(rig.tested.isEmpty())

        rig.saved = UsenetAccounts(servers = listOf(saved))
        rig.beforeSave = { rig.saved = UsenetAccounts() }
        assertEquals(UsenetSetupAnswer.Failed(UsenetSetupProblem.GONE), rig.sends.answer(UsenetSetupSend.Server(edit)) { true })
        assertTrue(rig.saved.servers.isEmpty())
        assertTrue(rig.heard.isEmpty())

        rig.readResult = AccountRead.Unreadable(keyMissing = true)
        assertEquals(UsenetSetupAnswer.NotSaved, rig.sends.answer(UsenetSetupSend.Server(edit)) { true })
    }

    @Test
    fun `an indexer edit keeps a blank key for the same host and a withheld address`() = runBlocking {
        val rig = Rig()
        val keyed = NewznabIndexer("Hydra", "https://hydra.example/x?apikey=in-url", "/api", "k2")
        rig.saved = UsenetAccounts(indexers = listOf(geek, keyed))
        val path = UsenetIndexerForm(url = "https://api.nzbgeek.info", apiPath = "/api", apiKey = "", save = true, ref = geek.ref())
        assertEquals(UsenetSetupAnswer.Passed(saved = true, searchesBy = listOf("IMDb", "TVDB")), rig.sends.answer(UsenetSetupSend.Indexer(path)) { true })
        assertEquals("old-key", rig.verifiedWith.last().apiKey)

        val withheld = UsenetIndexerForm(url = "", apiPath = "/api", apiKey = "", save = true, ref = keyed.ref())
        assertTrue(rig.sends.answer(UsenetSetupSend.Indexer(withheld)) { true } is UsenetSetupAnswer.Passed)
        assertEquals(keyed.url, rig.verifiedWith.last().url)
        assertEquals("k2", rig.verifiedWith.last().apiKey)

        val moved = UsenetIndexerForm(url = "https://evil.example", apiKey = "", ref = geek.ref())
        assertEquals(UsenetSetupAnswer.Failed(UsenetSetupProblem.REENTER), rig.sends.answer(UsenetSetupSend.Indexer(moved)) { true })
        val downgraded = UsenetIndexerForm(url = "http://api.nzbgeek.info", apiKey = "", ref = geek.ref())
        assertEquals(UsenetSetupAnswer.Failed(UsenetSetupProblem.REENTER), rig.sends.answer(UsenetSetupSend.Indexer(downgraded)) { true })
        assertEquals(2, rig.verified)
    }

    @Test
    fun `a save tells the TV whether it added or updated`() = runBlocking {
        val rig = Rig()
        val send = UsenetServerForm(host = "news.example.com", port = 563, connections = 20, save = true)
        rig.sends.answer(UsenetSetupSend.Server(send)) { true }
        rig.sends.answer(UsenetSetupSend.Server(send)) { true }
        rig.sends.answer(UsenetSetupSend.Indexer(UsenetIndexerForm(url = indexer.url, apiKey = indexer.apiKey, save = true))) { true }
        assertEquals(
            listOf(UsenetPhoneSaved("Example", false), UsenetPhoneSaved("Example", true), UsenetPhoneSaved("Indexer", false)),
            rig.heard,
        )
    }
}
