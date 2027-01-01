package com.nuvio.tv.ui.screens.settings.usenet

import com.nuvio.tv.core.builtinsources.AccountRead
import com.nuvio.tv.core.builtinsources.AccountSaveResult
import com.nuvio.tv.core.builtinsources.NewsServer
import com.nuvio.tv.core.builtinsources.NewznabIndexer
import com.nuvio.tv.core.builtinsources.UsenetAccounts
import com.nuvio.tv.core.builtinsources.usenet.IndexerCooldownException
import com.nuvio.tv.core.builtinsources.usenet.IndexerStatus
import com.nuvio.tv.core.builtinsources.usenet.NewznabAuthException
import com.nuvio.tv.core.builtinsources.usenet.NewznabCapabilities
import com.nuvio.tv.core.builtinsources.usenet.NewznabQuotaException
import com.nuvio.tv.core.builtinsources.usenet.ServerTestResult
import com.nuvio.tv.core.server.UsenetIndexerForm
import com.nuvio.tv.core.server.UsenetSavedIndexer
import com.nuvio.tv.core.server.UsenetSavedList
import com.nuvio.tv.core.server.UsenetSavedServer
import com.nuvio.tv.core.server.UsenetServerForm
import com.nuvio.tv.core.server.UsenetSetupAnswer
import com.nuvio.tv.core.server.UsenetSetupProblem
import com.nuvio.tv.core.server.UsenetSetupSend
import java.io.IOException
import java.security.MessageDigest
import java.util.Locale
import kotlinx.coroutines.CancellationException

/** Spec 163 U4 mapping: Main = priority 1, Backup only = 2. */
internal const val MAIN_PRIORITY = 1
internal const val BACKUP_PRIORITY = 2

/**
 * A display name from a host (U4: the forms have no name field): its registrable label, first letter capitalised
 * ("news.newshosting.com" -> "Newshosting", "news.example.co.uk" -> "Example"); an IP address or a one-label host
 * stays as it is.
 */
internal fun displayNameOf(host: String): String {
    val bare = host.trim().removeSurrounding("[", "]").trimEnd('.')
    if (bare.contains(':') || bare.all { it.isDigit() || it == '.' }) return bare
    val labels = bare.split('.').filter { it.isNotEmpty() }
    if (labels.size < 2) return bare
    val countrySecondLevel = labels.size >= 3 && labels.last().length == 2 && labels[labels.size - 2] in COUNTRY_SECOND_LEVELS
    val label = if (countrySecondLevel) labels[labels.size - 3] else labels[labels.size - 2]
    return label.replaceFirstChar { it.titlecase(Locale.ROOT) }
}

/** Second levels under a country code that are not the name ("co" in example.co.uk); "nzb" in api.nzb.su is. */
private val COUNTRY_SECOND_LEVELS = setOf("co", "com", "net", "org", "ac", "gov", "ne", "or", "edu")

/**
 * U4b: a saved entry's name for an edit or a TV action, from the identity a send replaces by (host and port; endpoint),
 * hashed so it carries no secret an indexer URL might hold. Stable across reads; two entries never share one.
 */
internal fun NewsServer.ref(): String = refOf("server", "${host.lowercase(Locale.ROOT)}:$port")

internal fun NewznabIndexer.ref(): String = refOf("indexer", endpoint()?.toString() ?: url.trim())

private fun refOf(kind: String, identity: String): String =
    MessageDigest.getInstance("SHA-256").digest("$kind\n$identity".toByteArray(Charsets.UTF_8))
        .take(16).joinToString("") { "%02x".format(it) }

/** ASCII-exact host match, as [ref] (equals(ignoreCase) folds U+017F to s and the like). */
private fun sameHost(a: String, b: String) = a.trim().lowercase(Locale.ROOT) == b.trim().lowercase(Locale.ROOT)

private fun NewsServer.sameAs(other: NewsServer) = sameHost(host, other.host) && port == other.port

/** The entry an edit or a TV action names is no longer saved (removed meanwhile): nothing is saved. */
internal class UsenetEntryGoneException : IllegalStateException("entry gone")

/**
 * [item] at [at] (an edit: any other entry with its identity goes, so an edited address never leaves a twin), or with
 * no [at] in place of the entry with its identity, else last.
 */
private fun <T> List<T>.upsert(item: T, at: Int?, sameAs: (T) -> Boolean): List<T> {
    if (at != null) return mapIndexedNotNull { i, it -> if (i == at) item else it.takeUnless(sameAs) }
    val existing = indexOfFirst(sameAs)
    return if (existing < 0) this + item else toMutableList().also { it[existing] = item }
}

private fun <T> List<T>.indexOfRef(ref: String, refOf: (T) -> String): Int =
    indexOfFirst { refOf(it) == ref }.takeIf { it >= 0 } ?: throw UsenetEntryGoneException()

/**
 * Adds [server]; the same server (host and port) is replaced, so a plain send also edits. [replacing]: the ref of the
 * saved server an edit changes (it may change the address); throws [UsenetEntryGoneException] when it is gone.
 */
internal fun UsenetAccounts.withServer(server: NewsServer, replacing: String? = null): UsenetAccounts {
    val at = replacing?.let { servers.indexOfRef(it) { s -> s.ref() } }
    return copy(servers = servers.upsert(server, at) { it.sameAs(server) })
}

/** As [withServer]: the same endpoint is replaced (a new key for it, say). */
internal fun UsenetAccounts.withIndexer(indexer: NewznabIndexer, replacing: String? = null): UsenetAccounts {
    val endpoint = indexer.endpoint()
    val at = replacing?.let { indexers.indexOfRef(it) { i -> i.ref() } }
    return copy(indexers = indexers.upsert(indexer, at) { it.endpoint() == endpoint })
}

/** U4b (v6 u10): throws [UsenetEntryGoneException] when it is already gone. */
internal fun UsenetAccounts.withoutServer(ref: String): UsenetAccounts =
    copy(servers = servers.toMutableList().also { it.removeAt(servers.indexOfRef(ref) { s -> s.ref() }) })

internal fun UsenetAccounts.withoutIndexer(ref: String): UsenetAccounts =
    copy(indexers = indexers.toMutableList().also { it.removeAt(indexers.indexOfRef(ref) { i -> i.ref() }) })

/** U4b (v6 u8): Use as backup only / Use as a main server. */
internal fun UsenetAccounts.withServerRole(ref: String, backup: Boolean): UsenetAccounts {
    val at = servers.indexOfRef(ref) { it.ref() }
    val priority = if (backup) BACKUP_PRIORITY else MAIN_PRIORITY
    return copy(servers = servers.toMutableList().also { it[at] = it[at].copy(priority = priority) })
}

/**
 * The phone's form as a server; blank login fields are no login. An edit ([saved]: the server it changes) with a
 * blank password keeps the saved one, but only for the same host over TLS when it was TLS: otherwise the page could
 * send a saved password to an address it chose. Null then (the password must be typed again).
 */
internal fun UsenetServerForm.toServer(saved: NewsServer? = null): NewsServer? {
    val username = username.trim().ifEmpty { null }
    var password = password.ifEmpty { null }
    if (saved != null && username != null && password == null && saved.password != null) {
        if (!sameHost(host, saved.host) || (saved.tls && !tls)) return null
        password = saved.password
    }
    return NewsServer(
        host = host.trim(),
        port = port,
        tls = tls,
        username = username,
        password = password.takeIf { username != null },
        connections = connections,
        priority = if (backup) BACKUP_PRIORITY else MAIN_PRIORITY,
    )
}

/**
 * The phone's form as an indexer, named after its host. An edit ([saved]) keeps the saved address when the form's is
 * blank (the list withholds one with a query), and the saved key when the form's is blank, the latter only for the same
 * host and scheme (as [toServer]); null when a key must be typed again.
 */
internal fun UsenetIndexerForm.toIndexer(saved: NewznabIndexer? = null): NewznabIndexer? {
    val url = url.trim().ifEmpty { saved?.url.orEmpty() }
    var apiKey = apiKey.trim()
    val probe = NewznabIndexer(name = "", url = url, apiPath = apiPath.trim(), apiKey = apiKey)
    val endpoint = probe.endpoint()
    if (saved != null && apiKey.isEmpty() && saved.apiKey.isNotEmpty()) {
        val before = saved.endpoint()
        if (endpoint == null || before == null || endpoint.host != before.host ||
            endpoint.scheme != before.scheme
        ) return null
        apiKey = saved.apiKey
    }
    return probe.copy(name = displayNameOf(endpoint?.host ?: ""), apiKey = apiKey)
}

/** The phone's saved list (v6 u11): hosts, usernames and roles; never a password or API key. */
internal fun UsenetAccounts.savedList(profile: String) = UsenetSavedList(
    profile = profile,
    servers = servers.map {
        UsenetSavedServer(
            ref = it.ref(),
            name = displayNameOf(it.host),
            host = it.host,
            port = it.port,
            tls = it.tls,
            connections = it.connections,
            username = it.username.orEmpty(),
            backup = it.priority > MAIN_PRIORITY,
        )
    },
    // An address with a query may carry a key in it: withheld, and an edit keeps it unless a new one is typed.
    indexers = indexers.map { UsenetSavedIndexer(it.ref(), it.name, if ('?' in it.url) "" else it.url.trim(), it.apiPath) },
)

/** The id searches an indexer's caps offer, for the phone's "searches by IMDb and TVDB id" line. */
internal fun NewznabCapabilities.idSearches(): List<String> {
    val params = movieParams + tvParams
    return ID_PARAMS.filter { it.first in params }.map { it.second }
}

private val ID_PARAMS = listOf("imdbid" to "IMDb", "tvdbid" to "TVDB", "tmdbid" to "TMDB")

/** A saved server as the TV's list shows it; [ref] names it in an action. [toString] keeps the host out (as [NewsServer]'s). */
internal data class UsenetServerRow(
    val ref: String,
    val name: String,
    val host: String,
    val port: Int,
    val tls: Boolean,
    val connections: Int,
    val backup: Boolean,
) {
    override fun toString(): String = "UsenetServerRow(port=$port, tls=$tls, connections=$connections, backup=$backup)"
}

/** A saved indexer as the TV's list shows it, with its last check and pause. [toString] keeps the host out. */
internal data class UsenetIndexerRow(val ref: String, val name: String, val host: String, val status: IndexerStatus) {
    override fun toString(): String = "UsenetIndexerRow($status)"
}

internal fun NewsServer.row() =
    UsenetServerRow(ref(), displayNameOf(host), host, port, tls, connections, backup = priority > MAIN_PRIORITY)

/** A phone send the TV saved (v6 u12's toast): [updated] = it replaced a saved one, else it was added. */
internal data class UsenetPhoneSaved(val name: String, val updated: Boolean)

/**
 * The phone page's requests (U4): the saved list, a test, and on Send the save. Runs on the page server's handler thread
 * (the caller blocks on it), so closing the panel never cuts a test from its save or the phone from its answer.
 * [stillWanted] turns false once that page closed: a Send then saves nothing. An edit (a form's `ref`) reads the saved
 * entry first, for the secret a blank field keeps. [onSaved] hears each save (the TV's toast). The checks are function
 * values so tests can stand in for the network.
 */
internal class UsenetPhoneSends(
    private val testServer: suspend (NewsServer) -> ServerTestResult,
    private val verifyIndexer: suspend (NewznabIndexer) -> Unit,
    private val capabilities: suspend (NewznabIndexer) -> NewznabCapabilities,
    private val read: suspend () -> AccountRead?,
    private val update: suspend ((UsenetAccounts) -> UsenetAccounts) -> AccountSaveResult?,
    private val profileName: () -> String,
    private val onSaved: (UsenetPhoneSaved) -> Unit = {},
) {
    suspend fun answer(send: UsenetSetupSend, stillWanted: () -> Boolean): UsenetSetupAnswer = when (send) {
        is UsenetSetupSend.Server -> server(send.form, stillWanted)
        is UsenetSetupSend.Indexer -> indexer(send.form, stillWanted)
        UsenetSetupSend.List -> list()
    }

    private suspend fun list(): UsenetSetupAnswer = when (val saved = read()) {
        null -> UsenetSetupAnswer.Closed
        is AccountRead.Unreadable -> UsenetSetupAnswer.NotSaved
        AccountRead.None -> UsenetSetupAnswer.Listed(UsenetAccounts().savedList(profileName()))
        is AccountRead.Ready -> UsenetSetupAnswer.Listed(saved.accounts.savedList(profileName()))
    }

    /** The saved entry an edit names, else (null, the answer that ends the send: Usenet off, unreadable, gone). */
    private suspend fun <T : Any> edited(pick: (UsenetAccounts) -> T?): Pair<T?, UsenetSetupAnswer?> {
        val gone = UsenetSetupAnswer.Failed(UsenetSetupProblem.GONE)
        return when (val saved = read()) {
            null -> null to UsenetSetupAnswer.Closed
            is AccountRead.Unreadable -> null to UsenetSetupAnswer.NotSaved
            AccountRead.None -> null to gone
            is AccountRead.Ready -> pick(saved.accounts)?.let { it to null } ?: (null to gone)
        }
    }

    private suspend fun server(form: UsenetServerForm, stillWanted: () -> Boolean): UsenetSetupAnswer {
        val (saved, stop) = if (form.ref.isEmpty()) null to null
        else edited { accounts -> accounts.servers.firstOrNull { it.ref() == form.ref } }
        if (stop != null) return stop
        val server = form.toServer(saved) ?: return UsenetSetupAnswer.Failed(UsenetSetupProblem.REENTER)
        if (!isValid { server.validate() }) return UsenetSetupAnswer.Failed(UsenetSetupProblem.INVALID)
        val problem = when (testServer(server)) {
            ServerTestResult.SUCCESS -> null
            ServerTestResult.UNREACHABLE -> UsenetSetupProblem.UNREACHABLE
            ServerTestResult.TLS -> UsenetSetupProblem.TLS
            ServerTestResult.AUTH -> UsenetSetupProblem.AUTH
            ServerTestResult.REFUSED -> UsenetSetupProblem.REFUSED
            ServerTestResult.PRIVATE_NETWORK -> UsenetSetupProblem.PRIVATE_NETWORK
        }
        if (problem != null) return UsenetSetupAnswer.Failed(problem)
        if (!form.save) return UsenetSetupAnswer.Passed(saved = false)
        val replacing = form.ref.ifEmpty { null }
        return save(stillWanted, displayNameOf(server.host)) { accounts ->
            val updated = replacing != null || accounts.servers.any { it.sameAs(server) }
            accounts.withServer(server, replacing) to updated
        }
    }

    private suspend fun indexer(form: UsenetIndexerForm, stillWanted: () -> Boolean): UsenetSetupAnswer {
        val (saved, stop) = if (form.ref.isEmpty()) null to null
        else edited { accounts -> accounts.indexers.firstOrNull { it.ref() == form.ref } }
        if (stop != null) return stop
        val indexer = form.toIndexer(saved) ?: return UsenetSetupAnswer.Failed(UsenetSetupProblem.REENTER)
        if (!isValid { indexer.validate() }) return UsenetSetupAnswer.Failed(UsenetSetupProblem.INVALID)
        try {
            verifyIndexer(indexer)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return UsenetSetupAnswer.Failed(indexerProblem(e))
        }
        // verify just stored fresh caps: this reads them, no request.
        val searches = try {
            capabilities(indexer).idSearches()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList()
        }
        if (!form.save) return UsenetSetupAnswer.Passed(saved = false, searchesBy = searches)
        val replacing = form.ref.ifEmpty { null }
        val endpoint = indexer.endpoint()
        val answer = save(stillWanted, indexer.name) { accounts ->
            val updated = replacing != null || accounts.indexers.any { it.endpoint() == endpoint }
            accounts.withIndexer(indexer, replacing) to updated
        }
        return if (answer is UsenetSetupAnswer.Passed) answer.copy(searchesBy = searches) else answer
    }

    /** [change] returns the new set-up and whether it replaced a saved entry (the toast's "updated"). */
    private suspend fun save(
        stillWanted: () -> Boolean,
        name: String,
        change: (UsenetAccounts) -> Pair<UsenetAccounts, Boolean>,
    ): UsenetSetupAnswer {
        if (!stillWanted()) return UsenetSetupAnswer.Closed
        var updated = false
        val result = try {
            update { accounts -> change(accounts).also { updated = it.second }.first }
        } catch (_: UsenetEntryGoneException) {
            // Removed on the TV while this edit was tested: nothing saved.
            return UsenetSetupAnswer.Failed(UsenetSetupProblem.GONE)
        }
        return when (result) {
            AccountSaveResult.SAVED -> UsenetSetupAnswer.Passed(saved = true).also { onSaved(UsenetPhoneSaved(name, updated)) }
            AccountSaveResult.UNREADABLE, AccountSaveResult.KEY_MISSING -> UsenetSetupAnswer.NotSaved
            AccountSaveResult.FAILED -> UsenetSetupAnswer.SaveFailed
            // Usenet was turned off meanwhile: as for a closed panel.
            null -> UsenetSetupAnswer.Closed
        }
    }

    private inline fun isValid(check: () -> Unit): Boolean = try {
        check()
        true
    } catch (_: IllegalArgumentException) {
        false
    }
}

/** Why an indexer check failed, as the phone and the TV word it. */
internal fun indexerProblem(e: Exception): UsenetSetupProblem = when (e) {
    is NewznabAuthException -> UsenetSetupProblem.AUTH
    is IndexerCooldownException, is NewznabQuotaException -> UsenetSetupProblem.LIMIT
    is IOException -> UsenetSetupProblem.UNREACHABLE
    is IllegalArgumentException -> UsenetSetupProblem.INVALID
    else -> UsenetSetupProblem.RESPONSE
}
