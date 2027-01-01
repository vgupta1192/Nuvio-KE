package com.nuvio.tv.core.player

import android.app.Application
import android.graphics.Typeface
import android.text.SpannableString
import android.text.Spanned
import android.text.style.StyleSpan
import androidx.media3.common.text.Cue
import androidx.media3.common.text.CueGroup
import androidx.media3.exoplayer.text.TextOutput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Spec 216 S4 (D9, D18): the repair built-in Hebrew had before upstream's helper came in still works, mark by mark. */
class PlayerSubtitleBuiltInRtlTest {

    private val controls = "\u202B\u200F\u202C"

    private fun BuiltInRtlCueRepair.show(line: String, key: String? = "track") =
        fix(Cue.Builder().setText(line).build(), key).text.toString().filter { it !in controls }

    private val displaced = mapOf(
        ".שלום" to "שלום.", ",שלום" to "שלום,", "?שלום" to "שלום?", "!שלום" to "שלום!", ":שלום" to "שלום:",
        ";שלום" to "שלום;", "?!שלום" to "שלום?!", ")שלום" to "שלום)", ".שלום 12" to "שלום 12."
    )
    private val correct = listOf(
        "שלום אבא.", "- שלום אבא.", "- שלום?\n- אבא!", "...שלום אבא", "…שלום", "שלום...", "(שלום אבא)",
        "Netflix שלום?", "12 שלום.", "-שלום", "שלום: אבא", "\"שלום אבא\"",
        "שלום אבא -", "שלום אבא-", "[שלום אבא", "אבא]", "\"...שלום אבא\"", "4K שלום", "...שלום\nשלום -"
    )

    @Test
    fun `the first line of a displaced track is repaired, whichever mark it carries`() {
        for (key in listOf("track", null)) for ((stored, shown) in displaced) {
            assertEquals("$stored key=$key", shown, BuiltInRtlCueRepair().show(stored, key))
        }
    }

    @Test
    fun `a correct track is left as it is, and one stray line in it is repaired`() {
        for (key in listOf("track", null)) {
            val repair = BuiltInRtlCueRepair()
            for (line in correct) assertEquals("key=$key", line, repair.show(line, key))
            assertEquals("שלום אבא.", repair.show(".שלום אבא", key))
            assertEquals("- אבא", repair.show("- אבא", key))
            assertEquals("שלום.\nאבא -", repair.show(".שלום\nאבא -", key))
        }
    }

    @Test
    fun `leading dots move once the track is known to be displaced, and not in the next track`() {
        val repair = BuiltInRtlCueRepair()
        for (line in listOf(".שלום אבא", "?אבא שלום", "!שלום")) repair.show(line)
        assertEquals("שלום אבא...", repair.show("...שלום אבא"))
        assertEquals("...שלום אבא", repair.show("...שלום אבא", key = "another"))
    }

    @Test
    fun `a repaired line keeps its word order, before and after the track is judged`() {
        val mixed = mapOf(
            "?Netflix שלום" to "Netflix שלום?", ".שלום Netflix" to "שלום Netflix.",
            ".שלום Netflix אבא" to "שלום Netflix אבא.", "!Netflix Zoo 12 שלום" to "Netflix Zoo 12 שלום!",
            "Netflix שלום" to "Netflix שלום", "שלום Netflix אבא" to "שלום Netflix אבא",
            ".Hello\n?Netflix שלום" to ".Hello\nNetflix שלום?"
        )
        for (key in listOf("track", null)) for ((stored, shown) in mixed) {
            assertEquals("$stored key=$key", shown, BuiltInRtlCueRepair().show(stored, key))
        }
        val judged = BuiltInRtlCueRepair()
        for (line in listOf(".שלום אבא", "?אבא שלום", "!שלום")) judged.show(line)
        for ((stored, shown) in mixed) assertEquals("judged: $stored", shown, judged.show(stored))
    }

    @Test
    fun `a line stored backwards as a whole still gets its Latin word in the right place`() {
        val repair = BuiltInRtlCueRepair()
        for (word in listOf("םולש", "ןושאר", "םימש", "ךלמ")) repair.show(word)
        assertEquals("שלום Netflix", repair.show("Netflix םולש"))
    }

    /** Two displaced lines among many: the session calls the track mixed, and its correct lines stay. */
    @Test
    fun `a track with a few displaced lines keeps its correct ones`() {
        val repair = BuiltInRtlCueRepair()
        for (line in listOf(".שלום אבא", "?אבא שלום") + List(10) { "שלום אבא" }) repair.show(line)
        for (line in correct) assertEquals(line, repair.show(line))
        assertEquals("שלום.", repair.show(".שלום"))
    }

    /** The player hands each cue over twice, and again after a rewind: one line that ends in a dash stays one line. */
    @Test
    fun `a line is learned once however often the player shows it`() {
        val lines = listOf("شكرا لك", "لكنني كنت-", "لكنني كنت-", "نعم", "شكرا", "لا", "اذهب", "تعال", "هيا بنا", "انتظر، أنا-")
        assertEquals(lines, shownByThePlayer(lines))
    }

    @Test
    fun `the player's output learns that an Arabic track is displaced`() {
        val lines = listOf(".شكرا لك", "؟من أنت", ".اذهب الآن", ".تعال هنا")
        assertEquals("تعال هنا.", shownByThePlayer(lines).last())
    }

    private fun shownByThePlayer(lines: List<String>): List<String> {
        val shown = mutableListOf<String>()
        val screen = object : TextOutput {
            override fun onCues(cueGroup: CueGroup) {
                shown += cueGroup.cues.map { cue -> cue.text.toString().filter { it !in controls } }
            }
            @Deprecated("Media3's older callback")
            override fun onCues(cues: List<Cue>) = Unit
        }
        val output = CueNormalizingTextOutput(screen, { true }, { "track" }, { false }, { null })
        for (line in lines) {
            val group = CueGroup(listOf(Cue.Builder().setText(line).build()), 0L)
            @Suppress("DEPRECATION")
            output.onCues(group.cues)
            output.onCues(group)
        }
        return shown
    }

    /** In such a track the helper takes a number at the start of a line for a displaced one. */
    @Test
    fun `a number stays with its Latin letter in a displaced track`() {
        val repair = BuiltInRtlCueRepair()
        for (line in listOf(".שלום אבא", "?אבא שלום", "12-שלום", "!שלום")) repair.show(line)
        assertEquals("4K שלום", repair.show("4K שלום"))
    }

    @Test
    fun `Arabic goes by the track alone and English is not touched`() {
        assertEquals(".شكرا", BuiltInRtlCueRepair().show(".شكرا"))
        val english = Cue.Builder().setText(".Hello").build()
        assertSame(english, BuiltInRtlCueRepair().fix(english, "track"))
    }
}

/** The Latin stand-ins are swapped in and out letter by letter: the styling on them has to come along. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PlayerSubtitleBuiltInRtlStylingTest {

    @Test
    fun `italics stay on the words they were on`() {
        val stored = SpannableString("?A Netflix שלום")
        stored.setSpan(StyleSpan(Typeface.ITALIC), 1, 2, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        stored.setSpan(StyleSpan(Typeface.BOLD), 3, 10, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        val shown = BuiltInRtlCueRepair().fix(Cue.Builder().setText(stored).build(), "track").text as Spanned
        val styled = shown.getSpans(0, shown.length, StyleSpan::class.java)
            .associate { it.style to shown.substring(shown.getSpanStart(it), shown.getSpanEnd(it)) }
        assertEquals(mapOf(Typeface.ITALIC to "A", Typeface.BOLD to "Netflix"), styled)
        assertEquals("\u202B\u200FA Netflix שלום?\u202C", shown.toString())
    }
}
