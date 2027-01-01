package com.nuvio.tv.ui.screens.settings.backup

import android.app.Application
import android.content.Context
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import androidx.core.view.children
import com.nuvio.tv.BuildConfig
import com.nuvio.tv.R
import com.nuvio.tv.core.backup.BACKUP_FORMAT_ID
import com.nuvio.tv.core.backup.BACKUP_FORMAT_VERSION
import com.nuvio.tv.core.backup.BackupExportResult
import com.nuvio.tv.core.backup.BackupHeader
import com.nuvio.tv.core.backup.BackupKind
import com.nuvio.tv.core.backup.BackupPhoneMode
import com.nuvio.tv.core.backup.BackupPhoneSession
import com.nuvio.tv.core.backup.BackupPhoneStart
import com.nuvio.tv.core.backup.BackupPhoneStarter
import com.nuvio.tv.core.backup.BackupProfile
import com.nuvio.tv.core.backup.BackupSummary
import com.nuvio.tv.core.backup.ManualBackups
import com.nuvio.tv.core.backup.ProfileMatching
import com.nuvio.tv.core.backup.RestoreNotice
import com.nuvio.tv.core.backup.RestoreNoticeToast
import com.nuvio.tv.core.backup.SavedBackup
import com.nuvio.tv.core.backup.SkippedProfile
import com.nuvio.tv.ui.SCREEN_QUALIFIERS
import com.nuvio.tv.ui.ScreenHarness
import com.nuvio.tv.ui.components.NuvioScrollDefaults
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.Description
import org.junit.runner.RunWith
import org.junit.runners.model.Statement
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** Spec 212 C20 (D9, D13): what the backup panels say about artwork and poster photos, and where. */
@OptIn(ExperimentalFoundationApi::class, ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = SCREEN_QUALIFIERS)
class BackupPosterPhotoPanelsTest {

    private val saved = SavedBackup("id", "Nuvio KE backup 2027-02-06 2142.json.gz", 1, 1)

    @Test
    fun `the restore panel's lines stand above its rows, the warning first`() {
        for (signedOut in listOf(true, false)) onPanel(checklist(signedOut)) { _, context ->
            val order = listOfNotNull(
                context.getString(if (signedOut) R.string.backup_restore_warn_out else R.string.backup_restore_warn_in),
                context.getString(R.string.backup_restore_addons_kept, "Sam").takeIf { signedOut },
                context.getString(R.string.backup_restore_skipped),
                context.getString(R.string.backup_restore_sign_in_later).takeIf { signedOut },
                context.getString(R.string.backup_restore_matched).uppercase(),
                context.getString(R.string.backup_restore_pair, "Arshad", "Arshad"),
            )
            val tops = order.map { text -> node(text).positionInRoot.y }
            assertEquals("signed out: $signedOut", tops.sorted(), tops)
        }
    }

    @Test
    fun `in every language the panel opens on its warning, and going up to the first row brings it back`() {
        for (locale in locales()) for (signedOut in listOf(true, false)) onPanel(checklist(signedOut), locale) { screen, context ->
            val case = "$locale, signed out: $signedOut"
            val warning = context.getString(if (signedOut) R.string.backup_restore_warn_out else R.string.backup_restore_warn_in)
            val restore = context.getString(R.string.backup_restore_confirm)
            assertEquals(case, restore, focused())
            assertTrue("$case: the warning is cut at the start", node(warning).isWhole())
            val opened = node(warning).positionInRoot.y

            // To the last row and up through all of them; past the first there is nothing more to go to.
            screen.press(KeyEvent.KEYCODE_DPAD_UP, times = 7)
            val first = context.getString(R.string.backup_restore_pair, "Arshad", "Arshad")
            assertEquals(case, first, focused())
            assertTrue("$case: the first row is cut", focusedNode().isWhole())
            // The top, or where the lines are too long for it, no further down than the row needs.
            val atTop = node(warning).positionInRoot.y == opened
            assertTrue("$case: scrolled past what the row needs", atTop || focusedNode().boundsInRoot.bottom >= panelBottom() - 1)
            if (locale == "en") assertTrue(case, atTop)
        }
    }

    @Test
    fun `with more lines than the panel holds, the first row still shows whole, as far up as it can`() {
        val panel = checklist(signedOut = true)
        val names = List(8) { "A profile with quite a long name, number $it" }
        val skipped = names.mapIndexed { i, name -> SkippedProfile(i + 10, name, SkippedProfile.Reason.NOT_ON_TV) }
        onPanel(panel.copy(matching = panel.matching.copy(skipped = skipped))) { screen, _ ->
            // Up from the buttons reaches the rows though none of them shows yet.
            screen.press(KeyEvent.KEYCODE_DPAD_UP)
            assertEquals("Passwords and keys", focused())
            assertTrue(focusedNode().isWhole())
            screen.press(KeyEvent.KEYCODE_DPAD_UP, times = 6)
            assertEquals("Arshad → Arshad", focused())
            assertTrue(focusedNode().isWhole())
            assertEquals(panelBottom(), focusedNode().boundsInRoot.bottom, 1f)
            // And down again, the row below it hidden too.
            for (row in listOf("Sam → Sam", "Kids → Kids", "This TV settings", "Passwords and keys", "Restore and restart")) {
                screen.press(KeyEvent.KEYCODE_DPAD_DOWN)
                assertEquals(row, focused())
            }
        }
    }

    @Test
    fun `unticking a profile keeps the rows where they are`() = onPanel(checklist(signedOut = true)) { screen, context ->
        val sam = context.getString(R.string.backup_restore_pair, "Sam", "Sam")
        while (focused() != sam) screen.press(KeyEvent.KEYCODE_DPAD_UP)
        val before = focusedNode().positionInRoot.y
        shown.value = (shown.value as BackupPanel.Checklist).copy(profiles = setOf(1))
        screen.settle()
        assertEquals(before, focusedNode().positionInRoot.y)
    }

    @Test
    fun `the saved card says how many poster photos did not fit, and nothing when all did`() {
        for (count in 0..2) onPanel(card(count)) { _, context ->
            fun line(n: Int) = context.resources.getQuantityString(R.plurals.backup_photos_left_out, n, n)
            for (n in 1..2) assertEquals("$count", n == count, texts().any { it == line(n) })
        }
    }

    @Test
    fun `in every language that line shows whole, since nothing on the card scrolls it into view`() {
        val cut = ArrayList<String>()
        for (locale in locales()) onPanel(card(photosLeftOut = 12), locale) { _, context ->
            val line = node(context.resources.getQuantityString(R.plurals.backup_photos_left_out, 12, 12))
            if (!line.isWhole()) cut += "$locale: ${line.boundsInRoot.height} of ${line.size.height}"
        }
        assertTrue("$cut", cut.isEmpty())
    }

    @Test
    fun `without passwords in the file, Up from the buttons goes to This TV settings`() {
        val panel = checklist(signedOut = true)
        onPanel(panel.copy(header = panel.header.copy(sealed = false), secrets = false)) { screen, _ ->
            screen.press(KeyEvent.KEYCODE_DPAD_UP)
            assertEquals("This TV settings", focused())
        }
    }

    @Test
    fun `Up held down ends on the whole first row with the warning over it`() = onPanel(checklist(signedOut = true)) { screen, context ->
        val warning = context.getString(R.string.backup_restore_warn_out)
        val opened = node(warning).positionInRoot.y
        screen.hold(KeyEvent.KEYCODE_DPAD_UP, repeats = 12)
        assertEquals("Arshad → Arshad", focused())
        assertTrue(focusedNode().isWhole())
        assertEquals(opened, node(warning).positionInRoot.y)
    }

    @Test
    fun `a backup that left photos out shows its card, on the way to the phone too, and the phone is one press on`() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        try {
            for (toPhone in listOf(false, true)) for (left in listOf(0, 2)) {
                val viewModel = viewModel(left)
                viewModel.openBackUp(toPhone)
                viewModel.chooseNext()
                if (toPhone && left == 0) {
                    assertEquals(BackupPanel.Phone(BackupPhoneMode.SAVE, PHONE_URL), viewModel.panel.value)
                } else {
                    assertEquals(BackupPanel.Saved(saved, summary = null, sealed = false, photosLeftOut = left), viewModel.panel.value)
                    viewModel.openPhone(BackupPhoneMode.SAVE)
                    assertEquals(BackupPanel.Phone(BackupPhoneMode.SAVE, PHONE_URL), viewModel.panel.value)
                }
                viewModel.dismiss()
            }
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `the restore's toast names poster photos apart from My photos`() {
        fun text(photos: Int, posters: Int) = with(RestoreNoticeToast) {
            RestoreNotice.Done(emptyList(), photos, posters).message(RuntimeEnvironment.getApplication())
        }
        assertEquals("Restore finished.", text(0, 0))
        assertEquals("Restore finished. 2 poster photos skipped: this TV already has 12.", text(0, 2))
        assertEquals("Restore finished. 1 photo skipped: My photos is full. 1 poster photo skipped: this TV already has 12.", text(1, 1))
    }

    private fun viewModel(photosLeftOut: Int) = BackupViewModel(
        manualBackups = mockk<ManualBackups> {
            coEvery { backUpNow(any()) } returns BackupExportResult.Saved(saved, photosLeftOut)
            coEvery { list() } returns emptyList()
        },
        exporter = mockk { coEvery { summary() } returns null },
        stager = mockk(),
        copies = mockk { coEvery { list() } returns emptyList() },
        profileDataStore = mockk(),
        restarter = mockk(),
        phoneStarter = mockk<BackupPhoneStarter> {
            every { session(any()) } answers {
                BackupPhoneSession(firstArg(), { _, _ -> BackupPhoneStart.Started(mockk(relaxed = true), PHONE_URL) })
            }
        },
    )

    /** The card at its fullest. */
    private fun card(photosLeftOut: Int) = BackupPanel.Saved(
        saved,
        BackupSummary(List(6) { BackupProfile(it + 1, "Profile $it", false) }, addons = 14, library = 1_212, history = 11_184),
        sealed = true,
        photosLeftOut,
    )

    /** The longest panel: four profiles, one keeping its addons (signed out only), two skipped, passwords in the file. */
    private fun checklist(signedOut: Boolean): BackupPanel.Checklist {
        val backup = listOf("Arshad", "Sam", "Kids", "Sara", "Guest").mapIndexed { i, name -> BackupProfile(i + 1, name, false) }
        val tv = listOf(BackupProfile(1, "Arshad", false), BackupProfile(2, "Sam", true), BackupProfile(3, "Kids", false))
        val matching = ProfileMatching.of(backup, tv)
        return BackupPanel.Checklist(
            file = RestoreFile.Manual(saved),
            header = BackupHeader(
                BACKUP_FORMAT_ID, BACKUP_FORMAT_VERSION, BuildConfig.VERSION_CODE, "1.5.0", 0, BackupKind.MANUAL, backup,
                sealed = true, deviceName = "SHIELD Android TV"
            ),
            matching = matching,
            tvNames = tv.associate { it.id to it.name },
            signedOut = signedOut,
            profiles = setOf(1, 2, 3),
            device = false,
            secrets = true,
        )
    }

    private val shown = MutableStateFlow<BackupPanel>(BackupPanel.None)

    /** [panel] over the Backup page. A harness shows one screen, so each call gets its own. */
    private fun onPanel(panel: BackupPanel, locale: String = "en", check: (ScreenHarness, Context) -> Unit) {
        RuntimeEnvironment.setQualifiers("$locale-$SCREEN_QUALIFIERS")
        shown.value = panel
        val viewModel = mockk<BackupViewModel>(relaxed = true) {
            every { pane } returns MutableStateFlow(BackupPaneState())
            every { this@mockk.panel } returns shown
            every { message } returns MutableStateFlow(null)
        }
        val screen = ScreenHarness()
        screen.apply(object : Statement() {
            override fun evaluate() {
                screen.show {
                    CompositionLocalProvider(LocalBringIntoViewSpec provides NuvioScrollDefaults.smoothScrollSpec) {
                        BackupSettingsContent(FocusRequester(), viewModel)
                    }
                }
                check(screen, panelView().context)
                shown.value = BackupPanel.None
                screen.settle()
            }
        }, Description.EMPTY).evaluate()
    }

    private fun locales(): List<String> {
        val translated = File("src/main/res").list().orEmpty()
            .filter { it.startsWith("values-") && File("src/main/res/$it/strings.xml").exists() }
            .map { it.removePrefix("values-") }
        assertTrue("$translated", translated.size >= 45)
        return listOf("en") + translated.sorted()
    }

    /** The panel's own window is the last. */
    private fun panelView(): View = WindowInspector.getGlobalWindowViews().last()

    private fun nodes(merged: Boolean = false): List<SemanticsNode> =
        panelView().composeRoot()!!.semanticsOwner.getAllSemanticsNodes(mergingEnabled = merged)

    private fun SemanticsNode.texts(): List<String> = config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }

    private fun texts(): List<String> = nodes().flatMap { it.texts() }

    private fun node(text: String): SemanticsNode = nodes().first { node -> node.texts().any { it.startsWith(text) } }

    private fun focusedNode(): SemanticsNode = nodes(merged = true).single { it.config.getOrNull(SemanticsProperties.Focused) == true }

    private fun focused(): String = focusedNode().texts().first()

    /** Where the scrolling part of the panel ends. */
    private fun panelBottom(): Float =
        nodes().first { it.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange) != null }.boundsInRoot.bottom

    /** Nothing of it is scrolled out. */
    private fun SemanticsNode.isWhole(): Boolean = boundsInRoot.height >= size.height - 1

    private fun View.composeRoot(): RootForTest? =
        this as? RootForTest ?: (this as? ViewGroup)?.children?.firstNotNullOfOrNull { it.composeRoot() }

    private companion object {
        const val PHONE_URL = "http://192.168.1.2:8110/x"
    }
}
