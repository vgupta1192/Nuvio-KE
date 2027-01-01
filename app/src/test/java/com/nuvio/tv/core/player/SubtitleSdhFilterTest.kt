package com.nuvio.tv.core.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Spec 48 P5: upstream NM 7bb59699a test; the chevron case is dropped (no chevron strip here). */
class SubtitleSdhFilterTest {

    private fun filter(text: String) = SubtitleSdhFilter.filterPlainText(text)

    @Test
    fun linesThatEndInAColonStay() {
        assertEquals("He said:", filter("He said:"))
        assertEquals("Here's what I think:", filter("Here's what I think:"))
        assertEquals("And the winner is:", filter("And the winner is:"))
        assertEquals("You know what he told me:\nnever again.", filter("You know what he told me:\nnever again."))
        assertEquals("John:", filter("John:"))
    }

    @Test
    fun aSentenceWithAColonInsideStaysWhole() {
        assertEquals("Remember this: run.", filter("Remember this: run."))
        assertEquals("He said: \"Get out.\"", filter("He said: \"Get out.\""))
        assertEquals("I'll tell you what: no.", filter("I'll tell you what: no."))
    }

    @Test
    fun capitalLabelsGo() {
        assertNull(filter("JOHN:"))
        assertEquals("Hello.", filter("JOHN: Hello."))
        assertEquals("Once upon a time", filter("NARRATOR: Once upon a time"))
        assertEquals("Get down!", filter("MAN #2: Get down!"))
        assertEquals("Come in.", filter("DR. HOUSE (V.O.): Come in."))
        assertEquals("Ready?", filter("JOHN:\nReady?"))
    }

    @Test
    fun aNameLabelGoesWhenSpeechFollows() {
        assertEquals("Hello", filter("John: Hello"))
        assertEquals("Yes, sir.", filter("Mr. Smith: Yes, sir."))
        assertEquals("Over here.", filter("Officer Brown: Over here."))
    }

    @Test
    fun dialogueDashesKeepTheirDash() {
        assertEquals("- Where are you?\n- Outside.", filter("- JOHN: Where are you?\n- Mary: Outside."))
        // A dashed line whose colon prefix is dialogue keeps the dash and the words (review 2c56d920).
        assertEquals("- He said: run.", filter("- He said: run."))
    }

    @Test
    fun bracketsStillGo() {
        assertNull(filter("[MUSIC]"))
        assertNull(filter("(door creaks)"))
        assertEquals("Hello.", filter("[John]: Hello."))
        assertEquals("Run!", filter("[EXPLOSION] Run!"))
    }

    @Test
    fun theLabelRule() {
        assertTrue(SubtitleSdhFilter.isSpeakerLabel("JOHN", textFollows = false))
        assertTrue(SubtitleSdhFilter.isSpeakerLabel("[john]", textFollows = false))
        assertTrue(SubtitleSdhFilter.isSpeakerLabel("John", textFollows = true))
        assertFalse(SubtitleSdhFilter.isSpeakerLabel("John", textFollows = false))
        assertFalse(SubtitleSdhFilter.isSpeakerLabel("He said", textFollows = true))
        assertFalse(SubtitleSdhFilter.isSpeakerLabel("The One Who Knocks Twice", textFollows = true))
        assertFalse(SubtitleSdhFilter.isSpeakerLabel("10", textFollows = true))
    }

    /** 216/S4: Hebrew lines are wrapped in direction marks, as Arabic ones were. */
    @Test
    fun `sound notes and labels go from a wrapped right-to-left line too`() {
        fun wrapped(line: String) = "\u202B\u200F$line\u202C"
        assertEquals(null, filter(wrapped("[מוזיקה]")))
        assertEquals(wrapped("שלום"), filter(wrapped("[דני]: שלום")))
        assertEquals(wrapped("- שלום"), filter(wrapped("- [דני]: שלום")))
        assertEquals(wrapped("שלום"), filter(wrapped("[דני]:") + "\n" + wrapped("שלום")))
        assertEquals("a zero-width space is no such mark", "\u200B", filter("\u200B"))
        assertEquals("- Hello", filter("- [Dan]: Hello\n  JOHN:\n[music]"))
    }
}
