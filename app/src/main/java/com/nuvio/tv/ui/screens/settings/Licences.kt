package com.nuvio.tv.ui.screens.settings

import android.content.Context
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val TAG = "Licences"

/** The APK folder THIRD_PARTY_NOTICES.md and every licence text it names live in. */
internal const val LICENCES_DIR = "licenses"
internal const val NOTICES_FILE = "THIRD_PARTY_NOTICES.md"

/**
 * One component of THIRD_PARTY_NOTICES.md (Spec 163 U1b, sandbox `spec-163-licences`): [name] (every bold name on
 * its first line), [version] and [licence] for the list row (either may be empty), its [notice] as written (markdown
 * marks dropped), and the licence [files] it names, in order (paths under [LICENCES_DIR]).
 */
internal data class LicenceEntry(
    val name: String,
    val version: String,
    val licence: String,
    val notice: String,
    val files: List<String>,
)

/** A `## ` section of the notices (Fonts, Native libraries, ...), in the file's order. */
internal data class LicenceGroup(val title: String, val entries: List<LicenceEntry>)

private val BOLD = Regex("""\*\*(.+?)\*\*""")
private val CODE = Regex("`([^`]+)`")
private val COMMIT = Regex("""commit `([0-9a-f]{7,40})`""")
private val PARENS = Regex("""\([^()]*\)""")
private val UNDER = Regex("""^.*\bunder (the )?""")

/**
 * Parses THIRD_PARTY_NOTICES.md: everything before the first `## ` is the preamble; in a section, a line starting
 * with `**` starts an entry, which runs to the next entry or section. [available] holds the files under
 * [LICENCES_DIR] (relative paths) and its folders (with a trailing `/`): only those count as an entry's licence files,
 * and a folder named in an entry stands for every file in it.
 */
internal fun parseNotices(text: String, available: Set<String>): List<LicenceGroup> {
    val groups = mutableListOf<LicenceGroup>()
    var title: String? = null
    val entries = mutableListOf<LicenceEntry>()
    val current = mutableListOf<String>()
    fun endEntry() {
        if (current.isNotEmpty()) entries += entryOf(current.joinToString("\n").trimEnd(), available)
        current.clear()
    }
    fun endGroup() {
        endEntry()
        title?.let { if (entries.isNotEmpty()) groups += LicenceGroup(it, entries.toList()) }
        entries.clear()
    }
    for (line in text.lines()) {
        when {
            line.startsWith("## ") -> {
                endGroup()
                title = line.removePrefix("## ").trim()
            }
            title == null -> Unit
            line.startsWith("**") -> {
                endEntry()
                current += line
            }
            current.isNotEmpty() -> current += line
        }
    }
    endGroup()
    return groups
}

private fun entryOf(text: String, available: Set<String>): LicenceEntry {
    val first = text.lineSequence().first()
    val bolds = BOLD.findAll(first).toList()
    val name = bolds.joinToString(" and ") { it.groupValues[1] }.trimEnd('.')
    return LicenceEntry(
        name = name,
        // One version per name ("1.0.1 / 1.1.7" for an entry naming two components).
        version = bolds.indices.mapNotNull { versionOf(first, bolds, it).ifEmpty { null } }.joinToString(" / "),
        licence = licenceOf(text, available),
        notice = text.replace("**", "").replace("`", ""),
        files = filesOf(text, available),
    )
}

/**
 * The version after name [at]: its first token with a digit once parenthesised parts are dropped ("1.8.0, modified"
 * keeps "modified"); else, for the first name, a short commit on the line; else empty.
 */
private fun versionOf(first: String, bolds: List<MatchResult>, at: Int): String {
    val head = bolds[at]
    var rest = first.substring(head.range.last + 1, bolds.getOrNull(at + 1)?.range?.first ?: first.length)
    while (true) {
        val next = PARENS.replace(rest, " ")
        if (next == rest) break
        rest = next
    }
    // A parenthesis that runs on to the next line.
    rest = rest.substringBefore('(').trim()
    val words = rest.split(Regex("""\s+"""))
    val token = words.first().trimEnd(',', ';', '.')
    if (token.any { it.isDigit() }) {
        return if (words.getOrNull(1)?.startsWith("modified") == true) "$token, modified" else token
    }
    return if (at == 0) COMMIT.find(first)?.groupValues?.get(1)?.take(7).orEmpty() else ""
}

/**
 * The licence as the entry names it: the words before the first licence file given in parentheses ("SIL Open Font
 * License 1.1 (`OFL-1.1_Inter.txt`)"), from the start of that sentence or line, minus "distributed under the". Only
 * the entry's own lines count, before its list of parts; an entry that names licences only for its parts and has GPL
 * code among them is GPL-3.0 as a whole (mpv-android-lib), else its first part's licence.
 */
private fun licenceOf(text: String, available: Set<String>): String {
    val head = text.substringBefore("\n- ")
    labelIn(head, available)?.let { return it }
    if ("(`GPL-3.0.txt`)" in text) return "GPL-3.0"
    return labelIn(text, available).orEmpty()
}

private fun labelIn(text: String, available: Set<String>): String? {
    for (match in CODE.findAll(text)) {
        val file = match.groupValues[1]
        if (file !in available || match.range.first == 0 || text[match.range.first - 1] != '(') continue
        val prefix = text.substring(0, match.range.first - 1)
        val cut = maxOf(prefix.lastIndexOf(". ") + 2, prefix.lastIndexOf("; ") + 2, prefix.lastIndexOf('\n') + 1, 0)
        return UNDER.replace(prefix.substring(cut).trim(), "").trim().ifEmpty { null } ?: continue
    }
    return null
}

/** The licence files the entry names, in order and once each; a named folder adds all of its files. */
private fun filesOf(text: String, available: Set<String>): List<String> {
    val files = LinkedHashSet<String>()
    for (match in CODE.findAll(text)) {
        val ref = match.groupValues[1]
        when {
            ref.endsWith("/") && ref in available ->
                files += available.filter { it.startsWith(ref) && !it.endsWith("/") }.sortedBy { it.lowercase() }
            ref in available && !ref.endsWith("/") -> files += ref
        }
    }
    return files.toList()
}

/** What the licences list shows. */
internal sealed interface LicencesState {
    data object Loading : LicencesState
    data object Failed : LicencesState
    data class Loaded(val groups: List<LicenceGroup>) : LicencesState
}

/** One entry's page: its notice, then the text of each licence file it names ([texts]: file to text). */
internal data class LicencePage(val entry: LicenceEntry, val texts: List<Pair<String, String>>?)

/**
 * Spec 163 U1b in Settings: About's Open-source licences list (in About's pane) and one entry's page (over the whole
 * Settings screen), read from the APK's assets, no network. One instance per Settings back-stack entry, so
 * SettingsScreen (the page) and About (the list) share it, as [ChangelogViewModel].
 */
@HiltViewModel
class LicencesViewModel internal constructor(
    private val readNotices: suspend () -> List<LicenceGroup>,
    private val readFile: suspend (String) -> String,
) : ViewModel() {

    @Inject
    constructor(@ApplicationContext context: Context) : this(
        readNotices = { readAssetNotices(context) },
        readFile = { path -> withContext(Dispatchers.IO) { readAsset(context, "$LICENCES_DIR/$path") } },
    )

    private val _listOpen = MutableStateFlow(false)
    val listOpen: StateFlow<Boolean> = _listOpen.asStateFlow()

    private val _list = MutableStateFlow<LicencesState>(LicencesState.Loading)
    internal val list: StateFlow<LicencesState> = _list.asStateFlow()

    private val _page = MutableStateFlow<LicencePage?>(null)
    /** The open entry's page; its texts null while they load. */
    internal val page: StateFlow<LicencePage?> = _page.asStateFlow()

    /** The entry whose page was opened last: its row takes focus when the list shows again. */
    internal var lastOpened: LicenceEntry? = null
        private set

    private var loading: Job? = null
    private var pageLoading: Job? = null

    /** About's row: the list opens (read once; the APK doesn't change while the app runs). */
    fun openList() {
        _listOpen.value = true
        if (_list.value !is LicencesState.Loaded) load()
    }

    /** Back from the list, or Settings leaving About. */
    fun closeList() {
        lastOpened = null
        _listOpen.value = false
    }

    fun retry() = load()

    internal fun openPage(entry: LicenceEntry) {
        lastOpened = entry
        _page.value = LicencePage(entry, null)
        pageLoading?.cancel()
        pageLoading = viewModelScope.launch {
            // A file that can't be read is left out: the notice still names it.
            val texts = entry.files.mapNotNull { file -> safely { file to readFile(file) } }
            if (_page.value?.entry == entry) _page.value = LicencePage(entry, texts)
        }
    }

    /** Back from the page: the list shows again. */
    fun closePage() {
        pageLoading?.cancel()
        _page.value = null
    }

    private fun load() {
        loading?.cancel()
        _list.value = LicencesState.Loading
        loading = viewModelScope.launch {
            _list.value = safely { readNotices() }?.takeIf { it.isNotEmpty() }?.let { LicencesState.Loaded(it) }
                ?: LicencesState.Failed
        }
    }

    private suspend fun <T> safely(block: suspend () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "Licences read failed (${e.javaClass.simpleName})")
        null
    }
}

private fun readAsset(context: Context, path: String): String =
    context.assets.open(path).use { it.readBytes().toString(Charsets.UTF_8) }

/** The notices and the file list of [LICENCES_DIR] (one folder level deep, as the APK has). */
private suspend fun readAssetNotices(context: Context): List<LicenceGroup> = withContext(Dispatchers.IO) {
    val assets = context.assets
    val available = buildSet {
        for (name in assets.list(LICENCES_DIR).orEmpty()) {
            val inner = assets.list("$LICENCES_DIR/$name").orEmpty()
            if (inner.isEmpty()) add(name) else {
                add("$name/")
                inner.forEach { add("$name/$it") }
            }
        }
    }
    parseNotices(readAsset(context, "$LICENCES_DIR/$NOTICES_FILE"), available)
}
