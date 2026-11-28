package dev.brantley.agentbridge.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CommandRouterTest {
    @Test
    fun launchEnglishAndHinglish() {
        assertEquals(
            VoiceAction.Launch("com.google.android.youtube", "youtube"),
            CommandRouter.route("open YouTube"),
        )
        assertEquals(
            VoiceAction.Launch("com.google.android.youtube", "youtube"),
            CommandRouter.route("YouTube kholo"),
        )
        assertEquals(
            VoiceAction.Launch("com.google.android.youtube", "youtube"),
            CommandRouter.route("youtube open karo"),
        )
        assertEquals(
            VoiceAction.Launch("com.UCMobile.intl", "uc browser"),
            CommandRouter.route("UC Browser kholo"),
        )
        assertEquals(
            VoiceAction.Launch("com.google.android.youtube", "youtube"),
            CommandRouter.route("youtube"),
        )
        assertEquals(
            VoiceAction.Launch("com.whatsapp", "whatsapp"),
            CommandRouter.route("Arya WhatsApp kholo"),
        )
    }

    @Test
    fun whatsAppMessageHinglishAndEnglish() {
        assertEquals(
            VoiceAction.WhatsAppMessage(contact = "ali", message = "hello"),
            CommandRouter.route("WhatsApp par Ali ko hello bhejo"),
        )
        assertEquals(
            VoiceAction.WhatsAppMessage(contact = "ali", message = "kal milte hain"),
            CommandRouter.route("WhatsApp pe Ali ko kal milte hain bhej do"),
        )
        assertEquals(
            VoiceAction.WhatsAppMessage(contact = "ali", message = "hello"),
            CommandRouter.route("send WhatsApp to Ali hello"),
        )
    }

    @Test
    fun scheduleMessage() {
        assertEquals(
            VoiceAction.ScheduleMessage(contact = "ali", message = "good morning", whenText = "subah 9 baje"),
            CommandRouter.route("Ali ko subah 9 baje good morning message schedule karo"),
        )
        assertEquals(
            VoiceAction.ScheduleMessage(contact = "ali", message = "happy birthday", whenText = "9 am"),
            CommandRouter.route("schedule a message to Ali at 9 am happy birthday"),
        )
    }

    @Test
    fun keysAndVolume() {
        assertEquals(VoiceAction.PressKey(VoiceAction.PressKey.Key.BACK), CommandRouter.route("back"))
        assertEquals(VoiceAction.PressKey(VoiceAction.PressKey.Key.BACK), CommandRouter.route("wapas jao"))
        assertEquals(VoiceAction.PressKey(VoiceAction.PressKey.Key.HOME), CommandRouter.route("home"))
        assertEquals(VoiceAction.Volume(up = true), CommandRouter.route("volume up"))
        assertEquals(VoiceAction.Volume(up = true), CommandRouter.route("awaz badhao"))
        assertEquals(VoiceAction.Volume(up = false), CommandRouter.route("awaz kam karo"))
    }

    @Test
    fun urlOpens() {
        assertEquals(VoiceAction.OpenUrl("https://google.com"), CommandRouter.route("open google.com"))
    }

    @Test
    fun unknownGoesToRelay() {
        val action = CommandRouter.route("mere liye khana order karo")
        assertTrue(action is VoiceAction.Unknown)
        assertEquals("mere liye khana order karo", (action as VoiceAction.Unknown).transcript)
        assertTrue(CommandRouter.route("") is VoiceAction.Unknown)
        // A payment app is never routed locally — it must go to Muse.
        assertTrue(CommandRouter.route("easypaisa kholo") is VoiceAction.Unknown)
        assertTrue(CommandRouter.route("jazzcash kholo") is VoiceAction.Unknown)
    }

    @Test
    fun devanagariTranscriptRoutesLikeRoman() {
        // The Hindi Vosk model outputs Devanagari; the router maps the
        // command vocabulary back to Roman before matching.
        assertEquals(
            VoiceAction.Launch("com.google.android.youtube", "youtube"),
            CommandRouter.route("यूट्यूब खोलो"),
        )
        assertEquals(
            VoiceAction.WhatsAppMessage(contact = "अली", message = "hello"),
            CommandRouter.route("व्हाट्सएप पर अली को hello भेजो"),
        )
        assertEquals(
            VoiceAction.PressKey(VoiceAction.PressKey.Key.BACK),
            CommandRouter.route("वापस जाओ"),
        )
        assertEquals("youtube kholo", CommandRouter.normalize("यूट्यूब खोलो"))
    }

    @Test
    fun normalizeStripsWakeWordAndPunctuation() {
        assertEquals("youtube kholo", CommandRouter.normalize("Arya, YouTube kholo!"))
        assertEquals("whatsapp par ali ko hello bhejo", CommandRouter.normalize("  WhatsApp   par Ali ko hello bhejo. "))
    }
}
