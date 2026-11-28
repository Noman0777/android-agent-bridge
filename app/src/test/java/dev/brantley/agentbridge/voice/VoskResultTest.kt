package dev.brantley.agentbridge.voice

import org.junit.Assert.assertEquals
import org.junit.Test

class VoskResultTest {
    @Test
    fun parsesFinalText() {
        assertEquals("youtube kholo", VoskResult.finalText("""{"text": "youtube kholo"}"""))
        assertEquals("", VoskResult.finalText("""{"text": ""}"""))
        assertEquals("", VoskResult.finalText("not json"))
        assertEquals("", VoskResult.finalText(""))
    }

    @Test
    fun parsesPartialText() {
        assertEquals("you", VoskResult.partialText("""{"partial": "you"}"""))
        assertEquals("", VoskResult.partialText("""{"partial": ""}"""))
        assertEquals("", VoskResult.partialText("garbage"))
    }

    @Test
    fun pickBestPrefersLongerTranscript() {
        // Hindi model heard more words — take it even though it is Hindi.
        assertEquals(
            "whatsapp par ali ko hello bhejo",
            VoskResult.pickBest("whatsapp ali", "whatsapp par ali ko hello bhejo"),
        )
        assertEquals(
            "youtube kholo",
            VoskResult.pickBest("youtube kholo", "youtube"),
        )
    }

    @Test
    fun pickBestPrefersEnglishOnTie() {
        assertEquals("open youtube", VoskResult.pickBest("open youtube", "youtube kholo"))
    }

    @Test
    fun pickBestHandlesEmptySide() {
        assertEquals("hello", VoskResult.pickBest("", "hello"))
        assertEquals("hello", VoskResult.pickBest("hello", ""))
        assertEquals("", VoskResult.pickBest("", ""))
        assertEquals("hello", VoskResult.pickBest("  hello  ", ""))
    }

    @Test
    fun wordCount() {
        assertEquals(2, VoskResult.wordCount("youtube kholo"))
        assertEquals(0, VoskResult.wordCount(""))
        assertEquals(0, VoskResult.wordCount("   "))
        assertEquals(1, VoskResult.wordCount("arya"))
    }
}
